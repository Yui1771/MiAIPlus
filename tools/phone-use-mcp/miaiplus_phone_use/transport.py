"""Create and release a private ADB forward for each Phone Use connection."""
import asyncio
import re
import subprocess

from cryptography.exceptions import UnsupportedAlgorithm

from .identity import IdentityStore
from .wire import STANDALONE_PACKAGE, Channel, PairingPrompt, PhoneError, pairing_required


class WindowBlocked(PhoneError):
    """Never include a window title, dump or unverified observation in this diagnostic."""

    def __init__(self, secure: bool = False):
        if secure:
            super().__init__("secure_window", "检测到安全窗口，控屏会话已结束。请在手机上核对结果，勿重放动作。")
        else:
            super().__init__("window_check_failed", "无法确认 Android 13 窗口安全状态，控屏会话已结束。请在手机上核对结果。")


def check_windows(dump: str, display_id: int):
    # Android 13 WindowState.dump emits the layout flags before isVisible.
    # Inspect every visible window on this display, including overlays, not just focus.
    if "\ufffd" in dump or "\x00" in dump or "DUMP TIMEOUT" in dump or "DUMP FAILED" in dump:
        raise WindowBlocked()
    visible = False
    for block in re.split(r"(?m)^[ \t]*Window[ \t]*#", dump)[1:]:
        header, _, body = block.partition("\n")
        if not re.fullmatch(r"[0-9]+ Window\{.+\}:", header.rstrip()):
            raise WindowBlocked()
        # The final window can be followed by an unrelated summary containing repeated fields.
        state = re.search(r"(?m)^[ \t]*isVisible=([^\r\n]*)", body)
        if not state or state[1].strip() not in ("true", "false"):
            raise WindowBlocked()
        attributes = body[:state.start()]
        ids = re.findall(r"(?m)^[ \t]*mDisplayId=(\S*)", attributes)
        flags = re.findall(r"(?m)^[ \t]*fl=([^\r\n]*)", attributes)
        if len(ids) != 1 or not re.fullmatch(r"0|[1-9][0-9]*", ids[0]) or not flags:
            raise WindowBlocked()
        if ids[0] != str(display_id) or state[1].strip() == "false":
            continue
        visible = True
        for field in flags:
            # LayoutParams can include more than one set of flags for different rotations.
            for flag in field.rstrip(" }").split():
                if flag in ("SECURE", "FLAG_SECURE"):
                    raise WindowBlocked(secure=True)
                if not re.fullmatch(r"[A-Z][A-Z0-9_]*", flag):
                    raise WindowBlocked()
    if not visible:
        raise WindowBlocked()


class Adb:
    def __init__(self, executable: str, standalone: bool = False):
        self.executable = executable
        self.package = STANDALONE_PACKAGE if standalone else "io.github.miaiplus"
        self.remote = f"localabstract:{self.package}.phone_use"
        self.pending = set()

    async def run(self, *args: str) -> str:
        # Commands are fixed argv, never shell text or model-generated commands.
        def execute():
            return subprocess.run(
                [self.executable, *args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL, timeout=5, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )

        try:
            result = await asyncio.to_thread(execute)
        except FileNotFoundError:
            raise PhoneError("adb_missing", "找不到 adb，请检查 PATH 或 --adb。") from None
        except (OSError, subprocess.TimeoutExpired):
            raise PhoneError("adb_unavailable", "请检查 ADB 连接和设备授权。") from None
        if result.returncode:
            raise PhoneError("adb_failed", "ADB 请求失败，请检查设备状态。")
        return result.stdout.decode("utf-8", "replace").strip()

    async def devices(self) -> dict[str, str]:
        rows = (await self.run("devices")).splitlines()
        devices = {}
        for row in rows:
            serial, tab, state = row.partition("\t")
            if tab and serial and state:
                devices[serial] = state.split()[0]
        return devices

    async def check_display(self, serial: str, display_id: int):
        try:
            dump = await self.run("-s", serial, "exec-out", "dumpsys", "window", "windows")
        except PhoneError:
            raise WindowBlocked() from None
        check_windows(dump, display_id)

    async def release(self, serial: str, port: int):
        # A disconnected phone or a restarted ADB server may have freed/reassigned the port.
        local = f"tcp:{port}"
        for attempt in range(2):
            try:
                forwards = await self.run("-s", serial, "forward", "--list")
                if any(line.split() == [serial, local, self.remote] for line in forwards.splitlines()):
                    await self.run("-s", serial, "forward", "--remove", local)
                return
            except PhoneError:
                if attempt:
                    raise PhoneError("forward_cleanup_failed", f"无法确认临时 ADB 转发 {local} 已释放。") from None

    async def connect(self, serial: str, *, show_code: PairingPrompt | None = None):
        pairing = show_code is not None
        try:
            store = IdentityStore(serial, self.package)
            # ADB authorization is the trust boundary. Keep a per-user signing
            # identity for the encrypted handshake, but do not require a second
            # app-level pairing record before connecting.
            pin = None if pairing else store.phone_key()
            signer = store.signer(create=True)
        except (OSError, ValueError, TypeError, UnsupportedAlgorithm):
            raise PhoneError("identity_unavailable", "请检查当前用户的电脑控屏密钥文件及其访问权限。") from None
        if signer is None:
            raise pairing_required(self.package)
        channel = Channel()
        # Shield only the short setup/cleanup transaction. The ADB listener is
        # gone before any pairing prompt, and cancellation closes the stream.
        setup = asyncio.create_task(self._connect(serial, channel))
        self.pending.add(setup)
        setup.add_done_callback(self.pending.discard)
        try:
            await asyncio.shield(setup)
            phone_key = await channel.authenticate(self.package, signer, pin, show_code)
            if pairing:
                channel.close()
                try:
                    store.pin_phone(phone_key)
                except OSError:
                    raise PhoneError("identity_unavailable", "无法保存手机公钥，请检查当前用户的目录权限并重新配对。") from None
            return channel
        except asyncio.CancelledError:
            channel.close()

            def discard(task):
                channel.close()
                if not task.cancelled():
                    task.exception()  # Consume a late connection error.

            setup.add_done_callback(discard)
            raise
        except (OSError, asyncio.TimeoutError):
            channel.close()
            raise PhoneError("bridge_disabled", f"请检查 {self.package}，并在「插件 → 电脑控屏」开启「允许电脑控屏」。") from None
        except Exception:
            channel.close()
            raise

    async def _connect(self, serial: str, channel: Channel):
        port = await self.run("-s", serial, "forward", "tcp:0", self.remote)
        if not re.fullmatch(r"[0-9]{1,5}", port) or not 1 <= int(port) <= 65535:
            raise PhoneError("forward_failed", "请检查 adb 是否支持动态端口转发。")
        try:
            await channel.open(int(port))
        finally:
            # Remove just the listener. Our accepted TCP stream remains connected.
            await self.release(serial, int(port))
