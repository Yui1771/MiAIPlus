"""Authenticated JSON lines over an ADB forward owned by this process."""
import asyncio
import base64
import hmac
import json
import re
import secrets
import subprocess
import uuid

MAX_REQUEST = 64 * 1024
MAX_REPLY = 12 * 1024 * 1024
HEX_32 = re.compile(r"[0-9a-f]{64}")


class PhoneError(Exception):
    """A diagnostic safe to return to the MCP client."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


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
        self.package = "io.github.miaiplus.pc" if standalone else "io.github.miaiplus"
        self.entry = "首页 → 电脑控屏" if standalone else "首页 → 运行状态 → 电脑控屏"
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

    async def connect(self, serial: str):
        try:
            key = await self.run("-s", serial, "exec-out", "run-as", self.package,
                                 "cat", "files/pc-phone-use.key")
        except PhoneError as error:
            if error.code != "adb_failed":
                raise
            key = ""
        if not HEX_32.fullmatch(key):
            raise PhoneError("bridge_disabled", f"请检查 Debug 安装包 {self.package}，并在「{self.entry}」开启「允许电脑控屏」。")
        channel = Channel()
        # Let the short setup/cleanup transaction finish if an MCP request is
        # cancelled while ADB allocates a port. It carries no Phone Use command.
        setup = asyncio.create_task(self._connect(serial, channel, bytes.fromhex(key)))
        self.pending.add(setup)
        setup.add_done_callback(self.pending.discard)
        try:
            await asyncio.shield(setup)
            return channel
        except asyncio.CancelledError:
            channel.close()  # Interrupt a stalled challenge immediately, even while cleanup is shielded.

            def discard(task):
                channel.close()
                if not task.cancelled():
                    task.exception()  # Consume a late connection error.

            setup.add_done_callback(discard)
            raise
        except Exception:
            channel.close()
            raise

    async def _connect(self, serial: str, channel, key: bytes):
        port = await self.run("-s", serial, "forward", "tcp:0", self.remote)
        if not re.fullmatch(r"[0-9]{1,5}", port) or not 1 <= int(port) <= 65535:
            raise PhoneError("forward_failed", "请检查 adb 是否支持动态端口转发。")
        try:
            await channel.open(int(port), key)
        finally:
            # Remove just the listener. Our accepted TCP stream remains connected.
            await self.release(serial, int(port))


def encode(value: dict) -> bytes:
    line = json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
    return line.encode("utf-8")


async def read_object(reader: asyncio.StreamReader, limit: int = MAX_REPLY) -> dict:
    if limit == MAX_REPLY:
        line = await reader.readline()
    else:
        # The peer is not authenticated yet. Reject a full challenge buffer even
        # if the sender withholds the newline, without buffering a JPEG-size line.
        line = bytearray()
        while len(line) < limit:
            byte = await reader.read(1)
            if not byte:
                raise ConnectionError("Phone Use connection closed")
            line.extend(byte)
            if byte == b"\n":
                break
        else:
            raise ValueError("oversize handshake")
    if not line.endswith(b"\n"):
        raise ConnectionError("Phone Use connection closed")
    if len(line) > limit:
        raise ValueError("oversize response")
    response = json.loads(line.decode("utf-8"))
    if not isinstance(response, dict):
        raise ValueError("invalid response")
    return response


class Channel:
    """One connection owns at most one Phone Use session. Disconnect cancels it."""

    def __init__(self):
        self.writer = None
        self.reader = None
        self.cancelled = False
        self.sdk = None

    async def open(self, port: int, key: bytes):
        if self.cancelled:
            return
        self.reader, self.writer = await asyncio.wait_for(
            asyncio.open_connection("127.0.0.1", port, limit=MAX_REPLY), 5)
        if self.cancelled:
            self.writer.close()
            return
        try:
            challenge = await asyncio.wait_for(read_object(self.reader, 512), 5)
            await asyncio.wait_for(self.authenticate(key, challenge), 5)
        except (ValueError, RecursionError):
            raise PhoneError("bad_challenge", "手机端握手数据格式或长度异常。") from None

    async def authenticate(self, key: bytes, challenge: dict):
        nonce = challenge.get("nonce")
        sdk = challenge.get("sdk")
        if (type(challenge.get("v")) is not int or challenge["v"] != 1
                or type(sdk) is not int or not 33 <= sdk <= 2_147_483_647
                or not isinstance(nonce, str) or not HEX_32.fullmatch(nonce)):
            raise PhoneError("bad_challenge", "手机端协议或握手数据不兼容。")
        client_nonce = secrets.token_hex(32)
        transcript = f"{nonce}:{client_nonce}:{sdk}"

        def proof(role: str) -> str:
            return hmac.digest(key, f"{role}:{transcript}".encode(), "sha256").hex()

        self.writer.write(encode({"nonce": client_nonce, "proof": proof("pc")}))
        await self.writer.drain()
        remote = (await read_object(self.reader, 512)).get("proof")
        if (not isinstance(remote, str) or not HEX_32.fullmatch(remote)
                or not hmac.compare_digest(remote, proof("phone"))):
            raise PhoneError("authentication_failed", "手机端认证失败，请检查配对和 PC 控屏状态。")
        self.sdk = sdk

    @property
    def closed(self) -> bool:
        return (self.writer is None or self.writer.is_closing()
                or self.reader.at_eof() or self.reader.exception() is not None)

    def close(self):
        self.cancelled = True
        if self.writer is not None:
            self.writer.close()

    async def exchange(self, line: bytes) -> dict:
        self.writer.write(line)
        await self.writer.drain()
        return await read_object(self.reader)

    async def request(self, op: str, arguments: dict, timeout: float) -> tuple[dict, bytes | None]:
        request_id = str(uuid.uuid4())
        try:
            line = encode({**arguments, "op": op, "id": request_id})
        except (ValueError, TypeError, RecursionError):
            raise PhoneError("invalid_request", "请求必须是有效的 UTF-8 JSON。") from None
        if len(line) > MAX_REQUEST:
            raise PhoneError("request_too_large", "请求超过 64 KiB，请缩短任务或输入。")
        # Once written, even an EOF/timeout is an unknown outcome. Never retry here.
        response = await asyncio.wait_for(self.exchange(line), timeout)
        if self.writer.is_closing():
            raise ConnectionError("cancelled during response")
        if response.get("id") != request_id:
            raise ValueError("wrong response id")
        if response.get("ok") is False:
            if not isinstance(response.get("error"), str) or not isinstance(response.get("message"), str):
                raise ValueError("invalid error")
            raise PhoneError(response["error"], response["message"])
        if response.get("ok") is not True or not isinstance(response.get("result"), dict):
            raise ValueError("invalid result")
        image = None
        if "image" in response:
            if not isinstance(response["image"], str):
                raise ValueError("invalid image")
            image = base64.b64decode(response["image"], validate=True)
            if not image.startswith(b"\xff\xd8") or not image.endswith(b"\xff\xd9"):
                raise ValueError("expected JPEG")
        return response["result"], image
