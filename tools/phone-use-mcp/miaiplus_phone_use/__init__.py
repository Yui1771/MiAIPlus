"""Bind each MCP Phone Use session to its original device and connection."""
import asyncio
import json
import math
import time
import uuid
from pathlib import Path

from .transport import Adb, PhoneError, WindowBlocked


RECOVERABLE = {"invalid_request", "request_too_large", "stale_observation", "busy"}
RECONNECT_SECONDS = 8
CONTROL_FIELDS = ("session", "observation_id", "status", "wait_matched", "detail")


class Artifacts:
    """Optional, private per-run output. Never use device data as a file name."""

    def __init__(self, root: Path):
        self.directory = root / (time.strftime("%Y%m%d-%H%M%S-") + uuid.uuid4().hex)
        self.sequence = 0

    def save(self, op: str, result: dict, image: bytes | None):
        # Record execution facts only. Goal, typed text, node contents, session and keys stay out of JSON.
        fields = ("status", "observation_id", "display", "steps", "max_steps", "wait_matched", "error")
        summary = {key: result[key] for key in fields if key in result}
        summary["operation"] = op
        self.sequence += 1
        name = f"{self.sequence:04d}-{op}"
        paths = {}
        try:
            if self.sequence == 1:
                self.directory.mkdir(mode=0o700, parents=True)
            if image is not None:
                screenshot = self.directory / f"{name}.jpg"
                with screenshot.open("xb") as stream:
                    stream.write(image)
                paths["image"] = str(screenshot)
            record = self.directory / f"{name}.json"
            with record.open("x", encoding="utf-8") as stream:
                json.dump(summary, stream, ensure_ascii=False)
            paths["record"] = str(record)
        except OSError:
            # A disk error must not turn a completed tap into a retryable tool failure.
            result["artifact_error"] = "保存测试记录失败，请检查 --artifacts 目录及剩余空间。"
        if paths:
            result["artifacts"] = paths


class Device:
    def __init__(self, adb: Adb, serial: str, timeout: float, artifacts: Path | None):
        self.adb = adb
        self.serial = serial
        self.timeout = timeout
        self.output_root = artifacts
        self.output = None
        self.channel = None
        self.session = None
        self.observation_id = 0
        self.display = None
        self.display_id = None
        self.busy = False

    def close(self):
        channel, self.channel = self.channel, None
        self.session = None
        self.observation_id = 0
        self.display_id = None
        self.output = None
        if channel:
            channel.close()

    async def connect(self, wait: bool):
        # Only retry connection setup, before sending any command. An APK update
        # can temporarily remove the socket while the app restarts.
        deadline = time.monotonic() + (RECONNECT_SECONDS if wait else 0)
        while True:
            try:
                self.channel = await self.adb.connect(self.serial)
                return
            except PhoneError as error:
                if error.code not in {"bridge_disabled", "adb_failed", "adb_unavailable"}:
                    raise
                failure = error
            except (OSError, asyncio.TimeoutError):
                failure = PhoneError("unavailable", "手机端连接失败，请检查 MiAIPlus 的电脑控屏状态。")
            if time.monotonic() >= deadline:
                raise failure
            await asyncio.sleep(0.5)

    def accept_observation(self, op: str, arguments: dict, result: dict):
        session = result.get("session")
        observation = result.get("observation_id")
        if not isinstance(session, str) or not session or (self.session and self.session != session):
            raise ValueError("unexpected session")
        if type(observation) is not int or observation <= self.observation_id:
            raise ValueError("outdated observation")
        if op == "start":
            self.display = arguments.get("display", result.get("display"))
            if self.display not in ("foreground", "background"):
                raise ValueError("unknown display")
            if self.output_root:
                self.output = Artifacts(self.output_root)
        if result.get("display") != self.display:
            raise ValueError("unexpected display")
        self.session = session
        self.observation_id = observation

    async def check_display(self, display_id: int | None):
        if type(display_id) is not int or display_id < 0:
            raise WindowBlocked()
        if self.display_id is not None and self.display_id != display_id:
            raise WindowBlocked()
        await self.adb.check_display(self.serial, display_id)
        if self.channel.closed:  # A cancellation or disconnect during dumpsys invalidates this check.
            raise WindowBlocked()
        self.display_id = display_id

    async def execute(self, op: str, arguments: dict) -> tuple[dict, bytes | None]:
        # All access runs in the server event loop. Never enqueue a second action
        # for an observation while the first one is outstanding.
        if self.busy:
            if op == "cancel" and self.session == arguments.get("session"):
                self.channel.close()
                return {"status": "cancellation_requested", "serial": self.serial}, None
            raise PhoneError("busy", "设备正忙，请等待当前请求完成或取消本会话。")
        if op == "start" and self.session and not self.channel.closed:
            raise PhoneError("busy", "该设备已有会话，请先结束或取消。")
        if op == "action" and arguments["observation_id"] != self.observation_id:
            raise PhoneError("stale_observation", "旧观察已失效，使用 phone_observe 后重新规划。")

        self.busy = True
        keep = False
        try:
            if op in ("start", "status"):
                self.close()
                await self.connect(wait=op == "start")
            elif self.channel.closed:
                raise PhoneError("session_lost", "连接已断开，请建立新会话，依据新观察继续。")

            if op == "action" and self.channel.sdk == 33:
                await self.check_display(self.display_id)
            result, image = await self.channel.request(op, arguments, self.timeout)
            if op == "status":
                return result, None
            if op in ("start", "observe", "action"):
                if self.channel.sdk == 33:
                    display_id = result.get("display_id")
                    if (result.get("display") == "foreground") != (display_id == 0):
                        raise WindowBlocked()
                    await self.check_display(display_id)
                self.accept_observation(op, arguments, result)
                if arguments.get("include_apps") is not True:
                    result.pop("available_apps", None)
                keep = True
            if self.output:
                self.output.save(op, result, image)
            # Clients may truncate long tool results. Keep the next call's inputs,
            # diagnostics and selector candidates ahead of the full node tree.
            header = {key: result[key] for key in CONTROL_FIELDS if key in result}
            bulk = {key: result.pop(key) for key in ("candidates", "available_apps", "nodes") if key in result}
            return {**header, **result, "serial": self.serial, **bulk}, image
        except WindowBlocked:
            # Do not even create an artifact record for an unverified frame.
            raise
        except PhoneError as error:
            keep = self.session is not None and error.code in RECOVERABLE
            if self.output:
                self.output.save(op, {"error": error.code}, None)
            raise
        except (OSError, ValueError, RecursionError, asyncio.TimeoutError, asyncio.IncompleteReadError) as error:
            code = "timeout" if isinstance(error, asyncio.TimeoutError) else "session_lost"
            if self.output:
                self.output.save(op, {"error": code}, None)
            raise PhoneError(code, "手机请求超时、断开或响应异常，执行结果未知。请重新观察，勿重放动作。") from None
        finally:
            if not keep:
                self.close()
            self.busy = False


class PhoneUse:
    """Async Python client. Use as a context manager to close all owned sessions."""

    def __init__(self, *, adb: str = "adb", serial: str | None = None, standalone: bool = False,
                 timeout: float = 150, artifacts: Path | str | None = None):
        if not math.isfinite(timeout) or timeout <= 0:
            raise ValueError("timeout must be a positive finite value")
        self.adb = Adb(adb, standalone)
        self.serial = serial
        self.timeout = timeout
        self.artifacts = Path(artifacts).expanduser().resolve() if artifacts else None
        self.devices = {}
        self.operations = set()
        self.closed = False

    async def inspect(self, serial: str, state: str) -> dict:
        row = {"serial": serial, "state": state}
        if state == "device":
            # An MCP status refresh must not interrupt a pending confirmation or a running action.
            probe = Device(self.adb, serial, 5, None)
            try:
                row["bridge"], _ = await probe.execute("status", {})
            except PhoneError as error:
                row["bridge"] = {"error": error.code, "message": str(error)}
        return row

    async def select(self, serial: str | None) -> Device:
        connected = await self.adb.devices()
        if not serial:
            if len(connected) != 1:
                raise PhoneError("select_device", "请用 phone_devices 查看设备，再指定 serial。")
            serial = next(iter(connected))
        deadline = time.monotonic() + RECONNECT_SECONDS
        while connected.get(serial) != "device":
            if serial not in self.devices or time.monotonic() >= deadline:
                raise PhoneError("device_offline", "未找到指定的已授权在线设备。")
            await asyncio.sleep(0.5)
            connected = await self.adb.devices()
        if serial not in self.devices:
            self.devices[serial] = Device(self.adb, serial, self.timeout, self.artifacts)
        return self.devices[serial]

    async def call(self, op: str, **arguments) -> tuple[dict, bytes | None]:
        """Return (result, JPEG bytes or None). Errors raise PhoneError with an error code."""
        if self.closed:
            raise PhoneError("closed", "客户端已关闭。")
        task = asyncio.create_task(self._call(op.removeprefix("phone_"), arguments))
        self.operations.add(task)
        try:
            return await task
        finally:
            self.operations.discard(task)

    async def _call(self, op: str, arguments: dict) -> tuple[dict, bytes | None]:
        if op not in ("devices", "start", "observe", "action", "finish", "cancel"):
            raise PhoneError("unknown_tool", "未知的手机工具。")
        if "include_apps" in arguments and (op != "start" or type(arguments["include_apps"]) is not bool):
            raise PhoneError("invalid_request", "include_apps 仅用于 phone_start，必须为布尔值。")
        if op in ("devices", "start"):
            serial = arguments.pop("serial", self.serial)
            if serial is not None and (not isinstance(serial, str) or not serial.strip()):
                raise PhoneError("invalid_request", "serial 必须是非空 ADB 序列号。")
            if self.serial and serial != self.serial:
                raise PhoneError("serial_mismatch", "设备选择与 --serial 不符。")
            if op == "devices":
                connected = await self.adb.devices()
                if serial:
                    connected = {serial: connected.get(serial, "disconnected")}
                rows = await asyncio.gather(*(self.inspect(name, state) for name, state in connected.items()))
                return {"devices": rows}, None
            device = await self.select(serial)
        else:
            # Never switch to a newly connected phone, even if it is now the only one.
            session = arguments.get("session")
            if (not isinstance(session, str) or not session or "serial" in arguments
                    or (op == "action" and type(arguments.get("observation_id")) is not int)):
                raise PhoneError("invalid_request", "续调需要 session，动作需提供最新 observation_id。")
            owners = [device for device in self.devices.values() if device.session == session]
            if len(owners) != 1:
                raise PhoneError("session_lost", "会话已失效，请建立新会话。")
            device = owners[0]
        return await device.execute(op, arguments)

    async def close(self):
        self.closed = True
        for task in self.operations:
            task.cancel()
        await asyncio.gather(*self.operations, return_exceptions=True)
        for device in self.devices.values():
            device.close()
        if self.adb.pending:
            await asyncio.gather(*self.adb.pending, return_exceptions=True)

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_):
        await self.close()
