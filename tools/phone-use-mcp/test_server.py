"""Exercise the real stdio process and Python client using synthetic ADB and loopback phones."""
import json
import sys
from pathlib import Path


def fake_adb(directory: Path, args: list[str]):
    if args == ["devices"]:
        print("List of devices attached")
        print((directory / "devices").read_text())
        return
    assert args[0] == "-s" and args[1] in ("one", "two")
    serial = args[1]
    package = "io.github.miaiplus.pc" if (directory / "standalone").exists() else "io.github.miaiplus"
    remote = f"localabstract:{package}.phone_use"
    mapping = directory / f"{serial}.mapping"
    port = (directory / serial).read_text()
    if args[2:] == ["exec-out", "dumpsys", "window", "windows"]:
        queue = directory / f"{serial}.windows"
        frames = json.loads(queue.read_text())
        print(frames.pop(0))
        queue.write_text(json.dumps(frames))
    elif args[2:] == ["forward", "tcp:0", remote]:
        assert not mapping.exists()
        mapping.write_text(f"{serial} tcp:{port} {remote}")
        print(port)
    elif args[2:] == ["forward", "--list"]:
        print(mapping.read_text())
    elif args[2:] == ["forward", "--remove", f"tcp:{port}"]:
        assert mapping.read_text() == f"{serial} tcp:{port} {remote}"
        mapping.unlink()
    else:
        raise AssertionError("unexpected ADB command")


# The subprocess ADB stub runs with -S and needs no site packages.
if __name__ == "__main__" and sys.argv[1:2] == ["adb"]:
    fake_adb(Path(sys.argv[2]), sys.argv[3:])
    sys.exit(0)

import asyncio
import base64
import hashlib
import os
import secrets
import subprocess
import tempfile
import unittest
import uuid
from datetime import timedelta
from importlib import import_module
from unittest.mock import AsyncMock, patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from miaiplus_phone_use import PhoneError, PhoneUse
from miaiplus_phone_use.identity import IdentityStore
from miaiplus_phone_use.transport import Adb, WindowBlocked, check_windows
from miaiplus_phone_use.wire import Channel, MAX_REPLY, MAX_REQUEST


ROOT = Path(__file__).resolve().parent
PRIVATE_INPUT = "PRIVATE_TEST_TEXT_MUST_NOT_BE_ECHOED"
APPS = "插件示例 = com.example.fixture\n"
# Synthetic 1x1 JPEG with a comment large enough to cross asyncio's default 64 KiB line limit in Base64.
PIXEL = base64.b64decode("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcp"
                         "LDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAAAP/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AP//Z")
COMMENT = b"\xff\xfe" + (60002).to_bytes(2, "big") + b"x" * 60000
JPEG = base64.b64encode(PIXEL[:20] + COMMENT + PIXEL[20:]).decode()


def window(index, display=0, *, secure=False, visible=True):
    flags = "LAYOUT_IN_SCREEN SECURE" if secure else "LAYOUT_IN_SCREEN"
    return (f"  Window #{index} Window{{cafe u0 {PRIVATE_INPUT}}}:\n"
            f"    mDisplayId={display} rootTaskId=99\n"
            f"    mAttrs={{(0,0)(fillxfill)\n"
            f"      fl={flags} LAYOUT_INSET_DECOR SPLIT_TOUCH HARDWARE_ACCELERATED\n"
            f"      pfl=TRUSTED_OVERLAY}}\n"
            f"    mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false\n"
            f"    isVisible={str(visible).lower()}\n")


def public_key(key):
    return key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def display_digest(data):
    digest = hashlib.sha256(data).hexdigest().upper()
    return " ".join(digest[i:i + 4] for i in (0, 4, 8))


class FakePhone:
    def __init__(self):
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.pc = None
        self.package = "io.github.miaiplus"
        self.sdk = 35
        self.default_display = "foreground"
        self.display_id = 0
        self.calls = []
        self.nonces = set()
        self.ephemerals = set()
        self.owner = None
        self.mode = "ready"
        self.waiting = asyncio.Event()
        self.approval = asyncio.Event()
        self.closed = asyncio.Event()
        self.pair_codes = []
        self.failures = []

    def challenge(self, ephemeral):
        return {"v": 2, "sdk": self.sdk, "nonce": secrets.token_hex(32), "key": public_key(self.key).hex(),
                "ephemeral": public_key(ephemeral).hex()}

    async def handshake(self, reader, writer):
        ephemeral = ec.generate_private_key(ec.SECP256R1())
        challenge = self.challenge(ephemeral)
        if self.mode == "missing_sdk":
            del challenge["sdk"]
        if self.mode == "altered_sdk":
            challenge["sdk"] = 35
        writer.write(json.dumps(challenge).encode() + b"\n")
        line = await reader.readline()
        if not line:
            return
        assert len(line) <= 4096
        auth = json.loads(line)
        assert auth.keys() == {"key", "ephemeral", "pair", "nonce", "proof"}
        for field in ("key", "ephemeral", "nonce", "proof"):
            assert bytes.fromhex(auth[field]).hex() == auth[field]
        assert len(auth["nonce"]) == 64 and auth["nonce"] not in self.nonces
        assert len(auth["ephemeral"]) == 182 and auth["ephemeral"] not in self.ephemerals
        assert type(auth["pair"]) is bool
        self.nonces.add(auth["nonce"])
        self.ephemerals.add(auth["ephemeral"])
        pc = bytes.fromhex(auth["key"])
        assert len(pc) == 91
        purpose = "pair" if auth["pair"] else "connect"
        transcript = (f"miaiplus-v2:{self.package}:{challenge['sdk']}:{challenge['nonce']}:{auth['nonce']}:"
                      f"{challenge['key']}:{auth['key']}:{challenge['ephemeral']}:{auth['ephemeral']}:{purpose}").encode()
        signing_key = serialization.load_der_public_key(pc)
        signing_key.verify(bytes.fromhex(auth["proof"]), b"pc:" + transcript, ec.ECDSA(hashes.SHA256()))
        if auth["pair"]:
            self.pair_codes.append(display_digest(b"code:" + transcript))
            self.waiting.set()
            if self.mode == "await_approval":
                await self.approval.wait()
        elif pc != self.pc:
            writer.write(b'{"error":"pairing_required"}\n')
            return
        if self.mode in ("pairing_denied", "pairing_busy", "pairing_timeout", "device_locked", PRIVATE_INPUT):
            writer.write(json.dumps({"error": self.mode}).encode() + b"\n")
            return
        if self.mode == "altered_sdk":
            transcript = transcript.replace(b":35:", b":33:")
        key = ephemeral if self.mode == "untrusted" else self.key
        signature = key.sign(b"phone:" + transcript, ec.ECDSA(hashes.SHA256()))
        writer.write(json.dumps({"proof": signature.hex()}).encode() + b"\n")
        if auth["pair"]:
            self.pc = pc
            return
        peer = serialization.load_der_public_key(bytes.fromhex(auth["ephemeral"]))
        secret = ephemeral.exchange(ec.ECDH(), peer)

        def cipher(direction):
            return AESGCM(HKDF(hashes.SHA256(), 32, hashlib.sha256(transcript).digest(), direction).derive(secret))

        return cipher(b"pc"), cipher(b"phone")

    async def handle(self, reader, writer):
        self.closed.clear()
        session = str(uuid.uuid4())
        try:
            if self.mode == "restarting":
                self.mode = "ready"
                return
            if self.mode in ("stalled_handshake", "oversize_handshake"):
                if self.mode == "oversize_handshake":
                    writer.write(b"x" * 4096)  # No LF. Do not wait for the entire 12 MiB response limit.
                self.waiting.set()
                assert await reader.read() == b""
                return
            keys = await self.handshake(reader, writer)
            if keys is None:
                return
            incoming, outgoing = keys
            display = "foreground"
            revision = 0
            counter = 0
            while True:
                size = int.from_bytes(await reader.readexactly(4), "big")
                assert 16 < size <= 65536 + 16
                ciphertext = await reader.readexactly(size)
                assert PRIVATE_INPUT.encode() not in ciphertext
                nonce = counter.to_bytes(12, "big")
                payload = incoming.decrypt(nonce, ciphertext, None)
                assert not payload.endswith(b"\n")
                request = json.loads(payload)
                assert "serial" not in request
                self.calls.append(request)
                op = request["op"]
                reply = {"id": request["id"], "ok": True}
                if self.mode == "waiting" and op not in ("status", "start"):
                    self.waiting.set()
                    await reader.read()
                    return
                if self.mode == "disconnect":
                    return
                if self.mode == "truncated":
                    writer.write((100).to_bytes(4, "big") + b"short")
                    return
                if self.mode in ("oversize", "undersize"):
                    length = MAX_REPLY + 17 if self.mode == "oversize" else 16
                    writer.write(length.to_bytes(4, "big"))
                    await reader.read()
                    return
                if self.mode in ("stopped", "invalid_request"):
                    reply.update(ok=False, error=self.mode, message="fixture error")
                elif op == "status":
                    reply["result"] = {"version": 2, "enabled": True, "foreground": True, "default_display": self.default_display,
                                       "background": True, "busy": bool(self.owner), "accessibility": True, "max_steps": 30}
                elif op == "start" and self.owner:
                    reply.update(ok=False, error="busy", message="fixture busy")
                elif op in ("finish", "cancel"):
                    assert request["session"] == self.owner == session
                    self.owner = None
                    reply["result"] = {"status": op}
                else:
                    if op == "start":
                        self.owner = session
                        display = request.get("display", self.default_display)
                    else:
                        assert request["session"] == self.owner == session
                    revision += 1
                    result = {"display": display, "display_id": self.display_id}
                    if self.mode == "changed_display":
                        result["display"] = "foreground" if display == "background" else "background"
                    reply["result"] = result
                    if request.get("mode") != "image":
                        result["nodes"] = [{"text": "插件", "target": f"target-{revision}"}]
                    result.update(session=session, observation_id=revision, status="initial" if op == "start" else "executed")
                    if op == "start":
                        # Simulate older installations that always include their app list.
                        result["available_apps"] = APPS
                    if self.mode == "ambiguous" and op == "action":
                        result["nodes"].append({"text": "插件", "target": f"other-{revision}", "checked": False})
                        result.update(status="selector_ambiguous", detail="choose one", candidates=result["nodes"])
                    if request.get("mode", "both") in ("both", "image"):
                        reply["image"] = JPEG
                    if "wait_for" in request:
                        result["wait_matched"] = True
                if self.mode == "wrong_id":
                    reply["id"] = "stale"
                if self.mode == "reused_nonce":
                    nonce = bytes(12)
                encrypted = outgoing.encrypt(nonce, json.dumps(reply).encode(), None)
                if self.mode == "tampered":
                    encrypted = bytes([encrypted[0] ^ 1]) + encrypted[1:]
                writer.write(len(encrypted).to_bytes(4, "big") + encrypted)
                await writer.drain()
                counter += 1
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        except Exception as error:
            self.failures.append(error)
        finally:
            if self.owner == session:
                self.owner = None
            writer.close()
            self.closed.set()


class PhoneTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.config = {"LOCALAPPDATA": str(self.root), "XDG_CONFIG_HOME": str(self.root)}
        environment = patch.dict(os.environ, self.config)
        environment.start()
        self.addCleanup(environment.stop)
        self.adb = self.root / ("fake adb.cmd" if os.name == "nt" else "fake adb")
        script = f'"{sys.executable}" -S -B "{Path(__file__).resolve()}" adb "{self.root}"'
        if os.name == "nt":
            self.adb.write_text(f"@echo off\n{script} %*\n", encoding="utf-8")
        else:
            self.adb.write_text(f'#!/bin/sh\nexec {script} "$@"\n', encoding="utf-8")
            self.adb.chmod(0o700)
        self.one, self.two = FakePhone(), FakePhone()
        for serial, phone in [("one", self.one), ("two", self.two)]:
            self.addCleanup(self.assertEqual, phone.failures, [])
            store = IdentityStore(serial, phone.package)
            self.assertTrue(store.key.is_relative_to(self.root))
            signer = store.signer(create=True)
            store.pin_phone(public_key(phone.key))
            phone.pc = public_key(signer)
            self.secret = signer.private_numbers().private_value.to_bytes(32, "big").hex()
            server = await asyncio.start_server(phone.handle, "127.0.0.1", 0)
            self.addCleanup(server.close)
            port = server.sockets[0].getsockname()[1]
            (self.root / serial).write_text(str(port))
        (self.root / "devices").write_text("one\tdevice\ntwo\tdevice\nthree\toffline")

    async def start_server(self, version="2025-11-25", *flags):
        self.process = await asyncio.create_subprocess_exec(
            sys.executable, ROOT / "server.py", "--adb", self.adb, *flags,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, limit=2 * MAX_REPLY,
        )
        self.addAsyncCleanup(self.shutdown)
        await self.send(0, "initialize", {"protocolVersion": version, "capabilities": {},
                                          "clientInfo": {"name": "fixture", "version": "1"}})
        self.assertEqual((await self.read())["result"]["protocolVersion"], version)
        await self.send(None, "notifications/initialized", {})

    async def shutdown(self):
        if self.process.stdin.is_closing():
            return
        self.process.stdin.close()
        _, errors = await asyncio.wait_for(self.process.communicate(), 25)
        self.assertNotIn(self.secret.encode(), errors)
        self.assertNotIn(PRIVATE_INPUT.encode(), errors)
        self.assertEqual(self.process.returncode, 0, errors.decode(errors="replace"))
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def send(self, request_id, method, params):
        rpc = {"jsonrpc": "2.0", "method": method, "params": params}
        if request_id is not None:
            rpc["id"] = request_id
        self.process.stdin.write(json.dumps(rpc).encode() + b"\n")
        await self.process.stdin.drain()

    async def read(self):
        line = await asyncio.wait_for(self.process.stdout.readline(), 45)
        self.assertNotIn(self.secret.encode(), line)
        self.assertNotIn(PRIVATE_INPUT.encode(), line)
        return json.loads(line)

    async def call(self, tool, **arguments):
        await self.send(7, "tools/call", {"name": tool, "arguments": arguments})
        response = await self.read()
        self.assertEqual(response["id"], 7)
        result = response["result"]
        data = json.loads(result["content"][0]["text"])
        self.assertEqual(data, result["structuredContent"])
        self.assertEqual(list(data), list(result["structuredContent"]))
        if "nodes" in data:
            self.assertEqual(list(data)[:3], ["session", "observation_id", "status"])
            self.assertEqual(list(data)[-1], "nodes")
        self.assertEqual(result["isError"], "error" in result["structuredContent"])
        return result["structuredContent"], result["content"][1:]

    async def test_user_identity_is_private_atomic_and_shared_between_agents(self):
        directory = self.root / "first-use"
        with patch.dict(os.environ, {"LOCALAPPDATA": str(directory), "XDG_CONFIG_HOME": str(directory)}):
            stores = [IdentityStore(f"phone-{i}", self.one.package) for i in range(8)]
            self.assertIsNone(stores[0].signer(create=False))
            signers = await asyncio.gather(*(asyncio.to_thread(store.signer, create=True) for store in stores))
            self.assertEqual(len({public_key(key) for key in signers}), 1)
            await asyncio.gather(*(asyncio.to_thread(store.pin_phone, public_key(self.one.key)) for store in stores))
            key = stores[0].key
            self.assertEqual(set(key.parent.iterdir()), {key, *(store.pin for store in stores)})
            if os.name == "nt":
                scalar = signers[0].private_numbers().private_value.to_bytes(32, "big")
                self.assertNotIn(scalar, key.read_bytes())
            else:
                self.assertEqual(key.parent.stat().st_mode & 0o777, 0o700)
                self.assertEqual(key.stat().st_mode & 0o777, 0o600)
                self.assertEqual(stores[0].pin.stat().st_mode & 0o777, 0o600)
                key.chmod(0o644)
                with self.assertRaises(PermissionError):
                    stores[0].signer(create=True)
                key.chmod(0o600)
            key.write_bytes(b"invalid")
            with self.assertRaises(PhoneError) as failed:
                await Adb(str(self.adb)).connect("one", show_code=self.fail)
            self.assertEqual(failed.exception.code, "identity_unavailable")
            self.assertEqual(key.read_bytes(), b"invalid")

    async def test_interactive_pair_flushes_comparison_before_approval_and_enables_running_mcp(self):
        (self.root / "standalone").touch()
        self.one.package = "io.github.miaiplus.pc"
        store = IdentityStore("one", self.one.package)
        await self.start_server("2025-11-25", "--serial", "one", "--standalone")
        result, _ = await self.call("phone_start", goal="unpaired")
        self.assertEqual(result["error"], "pairing_required")
        self.assertIn("python server.py --pair --standalone", result["message"])
        short_option = await asyncio.create_subprocess_exec(
            sys.executable, "-B", ROOT / "server.py", "--adb", self.adb, "--pa", "--serial", "one", "--standalone",
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        await asyncio.wait_for(short_option.communicate(), 45)
        self.assertEqual(short_option.returncode, 2)
        self.assertFalse(self.one.nonces)
        self.one.mode = "await_approval"
        process = await asyncio.create_subprocess_exec(
            sys.executable, "-B", ROOT / "server.py", "--adb", self.adb, "--pair", "--serial", "one", "--standalone",
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            env={**os.environ, "PYTHONIOENCODING": "ascii"},
        )
        try:
            line = await asyncio.wait_for(process.stdout.readline(), 45)
            await asyncio.wait_for(self.one.waiting.wait(), 5)
            self.assertEqual(line.decode().strip(), f"配对码 {self.one.pair_codes[0]}")
            self.assertIsNone(store.phone_key())
            self.assertFalse(list(self.root.glob("*.mapping")))
            self.assertFalse(self.one.calls)
            self.assertIsNone(process.returncode)
        finally:
            self.one.approval.set()
            output, errors = await asyncio.wait_for(process.communicate(), 15)
        self.assertEqual(process.returncode, 0, errors.decode(errors="replace"))
        self.assertIn(display_digest(self.one.pc), output.decode())
        self.assertIn(display_digest(public_key(self.one.key)), output.decode())
        self.assertNotIn(self.secret.encode(), output + errors)
        self.assertIn("配对成功", output.decode())
        self.assertEqual(self.one.calls, [])
        self.assertEqual(store.phone_key(), public_key(self.one.key))
        self.assertIsNone(IdentityStore("two", self.one.package).phone_key())
        self.one.mode = "ready"
        result, _ = await self.call("phone_devices")
        self.assertEqual(result["devices"][0]["bridge"]["version"], 2)
        self.assertEqual(len(self.one.pair_codes), 1)

    async def test_pin_rotation_needs_explicit_pair_and_authenticated_approval(self):
        store = IdentityStore("one", self.one.package)
        original = store.phone_key()
        self.one.key = ec.generate_private_key(ec.SECP256R1())
        shown = []
        async with PhoneUse(adb=self.adb, serial="one") as client:
            with self.assertRaises(PhoneError) as changed:
                await client.call("start", goal="new identity")
            self.assertEqual(changed.exception.code, "phone_key_changed")
            self.assertIn("python server.py --pair", str(changed.exception))
            self.assertNotIn("--standalone", str(changed.exception))
            self.assertFalse(self.one.nonces)
            for mode in ("pairing_denied", "pairing_busy", "device_locked", "pairing_timeout", "untrusted", PRIVATE_INPUT):
                self.one.mode = mode
                with self.assertRaises(PhoneError) as rejected:
                    await client.adb.connect("one", show_code=lambda code, pc, phone: shown.append(code))
                expected = "authentication_failed" if mode in ("untrusted", PRIVATE_INPUT) else mode
                self.assertEqual(rejected.exception.code, expected)
                self.assertNotIn(PRIVATE_INPUT, str(rejected.exception))
                self.assertEqual(store.phone_key(), original)
            self.one.mode = "ready"
            await client.adb.connect("one", show_code=lambda code, pc, phone: shown.append(code))
            self.assertEqual(shown, self.one.pair_codes)
            self.assertEqual(len(set(shown)), len(shown))
            self.assertEqual(store.phone_key(), public_key(self.one.key))
            self.assertEqual(self.one.calls, [])
            # Revocation at the phone cannot trigger an interactive prompt via MCP.
            self.one.pc = None
            with self.assertRaises(PhoneError) as revoked:
                await client.call("start", goal="revoked")
            self.assertEqual(revoked.exception.code, "pairing_required")
            self.assertEqual(shown, self.one.pair_codes)
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_pair_timeout_keeps_existing_pin_and_closes_without_commands(self):
        store = IdentityStore("one", self.one.package)
        old = store.phone_key()
        self.one.key = ec.generate_private_key(ec.SECP256R1())
        self.one.mode = "await_approval"
        try:
            with patch("miaiplus_phone_use.wire.PAIR_SECONDS", 0.1):
                with self.assertRaises(PhoneError) as timeout:
                    await Adb(str(self.adb)).connect("one", show_code=lambda *_: None)
            self.assertEqual(timeout.exception.code, "pairing_timeout")
        finally:
            self.one.approval.set()
        await asyncio.wait_for(self.one.closed.wait(), 5)
        self.assertEqual(store.phone_key(), old)
        self.assertFalse(self.one.calls)
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_default_display_selected_by_phone_then_bound_until_end_of_session(self):
        self.one.default_display = "background"
        await self.start_server("2025-11-25", "--serial", "one")
        await self.send("tools", "tools/list", {})
        schemas = {item["name"]: item["inputSchema"] for item in (await self.read())["result"]["tools"]}
        self.assertNotIn("default", schemas["phone_start"]["properties"]["display"])
        devices, _ = await self.call("phone_devices")
        self.assertEqual(devices["devices"][0]["bridge"]["default_display"], "background")
        first, _ = await self.call("phone_start", goal="phone default", mode="tree")
        self.assertNotIn("display", self.one.calls[-1])
        self.assertEqual(first["display"], "background")
        self.one.mode = "changed_display"
        failed, _ = await self.call("phone_observe", session=first["session"])
        self.assertEqual(failed["error"], "session_lost")
        self.one.mode = "ready"
        second, _ = await self.call("phone_start", goal="override", display="foreground")
        self.assertEqual(second["display"], "foreground")
        await self.call("phone_finish", session=second["session"])
        self.one.default_display = "other"
        invalid, _ = await self.call("phone_start", goal="invalid default")
        self.assertEqual(invalid["error"], "session_lost")

    async def test_wrong_gcm_counter_ends_session_without_action_replay(self):
        async with PhoneUse(adb=self.adb, serial="one") as client:
            first, _ = await client.call("start", goal="nonce")
            self.one.mode = "reused_nonce"
            with self.assertRaises(PhoneError) as failed:
                await client.call("action", session=first["session"], observation_id=1, action="home")
            self.assertEqual(failed.exception.code, "session_lost")
            with self.assertRaises(PhoneError):
                await client.call("observe", session=first["session"])
        self.assertEqual([call["op"] for call in self.one.calls], ["start", "action"])

    async def test_missing_sdk_rejected_without_sending_proof_or_phone_command(self):
        self.one.mode = "missing_sdk"
        async with PhoneUse(adb=self.adb, serial="one") as client:
            with self.assertRaises(PhoneError) as failure:
                await client.call("start", goal="require SDK")
            self.assertEqual(failure.exception.code, "bad_challenge")
        await asyncio.wait_for(self.one.closed.wait(), 5)
        self.assertFalse(self.one.nonces)
        self.assertEqual(self.one.calls, [])
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_sdk_value_is_validated_and_authenticated_before_any_phone_command(self):
        signer = IdentityStore("one", self.one.package).signer(create=False)
        invalid = [{"sdk": sdk} for sdk in (None, True, False, -1, 0, 32, 33.0, "33", [], {}, 2**31)]
        invalid.extend([{"v": 1}, {"v": 2.0}, {"nonce": "A" * 64}, {"nonce": "a" * 62},
                        {"key": "ab" * 91}, {"ephemeral": "ab" * 90}, {"extra": True},
                        {"key": public_key(ec.generate_private_key(ec.SECP384R1())).hex()}])
        for fields in invalid:
            channel = Channel()
            challenge = self.one.challenge(ec.generate_private_key(ec.SECP256R1()))
            channel.read_handshake = AsyncMock(return_value={**challenge, **fields})
            with self.assertRaises(PhoneError) as failure:
                await channel.authenticate(self.one.package, signer, public_key(self.one.key), None)
            self.assertEqual(failure.exception.code, "bad_challenge")
        self.one.sdk = 33
        self.one.mode = "altered_sdk"
        async with PhoneUse(adb=self.adb, serial="one") as client:
            with self.assertRaises(PhoneError) as failure:
                await client.call("start", goal="SDK binding")
            self.assertEqual(failure.exception.code, "authentication_failed")
        self.assertEqual(self.one.calls, [])
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_android13_stdio_filters_observations_before_output_and_artifacts(self):
        self.one.sdk, self.one.display_id = 33, 7
        self.two.sdk = 35
        safe = window(0, secure=True) + window(1, 7, secure=True, visible=False) + window(2, 7)
        protected = safe + window(3, 7, secure=True)
        queue = self.root / "one.windows"
        queue.write_text(json.dumps([safe, safe, protected, protected]))
        output = self.root / "artifacts"
        await self.start_server("2025-11-25", "--artifacts", output)
        devices, _ = await self.call("phone_devices", serial="one")
        self.assertTrue(devices["devices"][0]["bridge"]["enabled"])
        # A different device on API 35 must work without any dumpsys support.
        newer, _ = await self.call("phone_start", serial="two", goal="newer Android", mode="tree")
        start, _ = await self.call("phone_start", serial="one", display="background", goal="guard", mode="tree")
        self.assertEqual(start["display_id"], 7)
        saved = set(output.rglob("*"))
        result, images = await self.call("phone_action", session=start["session"], observation_id=1, action="back")
        self.assertEqual(result["error"], "secure_window")
        self.assertEqual(set(result), {"error", "message"})
        self.assertEqual(images, [])
        await asyncio.wait_for(self.one.closed.wait(), 5)
        result, images = await self.call("phone_start", serial="one", display="background", goal="blocked start")
        self.assertEqual(result["error"], "secure_window")
        self.assertEqual(images, [])
        self.assertEqual(set(output.rglob("*")), saved)
        self.assertEqual(json.loads(queue.read_text()), [])
        self.assertEqual([call["op"] for call in self.one.calls], ["status", "start", "action", "start"])
        await self.call("phone_finish", session=newer["session"])

    async def test_android13_rechecks_before_action_and_rejects_unverified_observe(self):
        self.one.sdk = 33
        queue = self.root / "one.windows"
        queue.write_text(json.dumps([window(0), window(0, secure=True), window(0), PRIVATE_INPUT]))
        async with PhoneUse(adb=self.adb, serial="one") as client:
            start, _ = await client.call("start", goal="guard")
            with self.assertRaises(PhoneError) as failure:
                await client.call("action", session=start["session"], observation_id=1, action="home")
            self.assertEqual(failure.exception.code, "secure_window")
            with self.assertRaises(PhoneError) as failure:
                await client.call("observe", session=start["session"])
            self.assertEqual(failure.exception.code, "session_lost")
            start, _ = await client.call("start", goal="bad window metadata")
            with self.assertRaises(PhoneError) as failure:
                await client.call("observe", session=start["session"], mode="tree")
            self.assertEqual(failure.exception.code, "window_check_failed")
            self.assertNotIn(PRIVATE_INPUT, str(failure.exception))
        self.assertEqual([call["op"] for call in self.one.calls], ["start", "start", "observe"])
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_android13_cancellation_during_window_check_sends_no_action(self):
        self.one.sdk = 33
        checked, release = asyncio.Event(), asyncio.Event()

        async def hold(serial, display_id):
            self.assertEqual((serial, display_id), ("one", 0))
            checked.set()
            await release.wait()

        async with PhoneUse(adb=self.adb, serial="one") as client:
            (self.root / "one.windows").write_text(json.dumps([window(0)]))
            start, _ = await client.call("start", goal="cancel during guard")
            client.adb.check_display = hold
            pending = asyncio.create_task(client.call("action", session=start["session"], observation_id=1, action="back"))
            await asyncio.wait_for(checked.wait(), 3)
            await client.call("cancel", session=start["session"])
            release.set()
            with self.assertRaises(WindowBlocked):
                await pending
        self.assertEqual([call["op"] for call in self.one.calls], ["start"])

    async def test_android13_unavailable_metadata_or_reassigned_display_cannot_release_content(self):
        adb = Adb(str(self.adb))
        adb.run = AsyncMock(side_effect=PhoneError("adb_failed", PRIVATE_INPUT))
        with self.assertRaises(WindowBlocked) as failure:
            await adb.check_display("one", 7)
        self.assertNotIn(PRIVATE_INPUT, str(failure.exception))
        adb.run.assert_awaited_once_with("-s", "one", "exec-out", "dumpsys", "window", "windows")

        self.one.sdk, self.one.display_id = 33, 7
        queue = self.root / "one.windows"
        queue.write_text(json.dumps([window(0, 7), window(0, 8)]))
        async with PhoneUse(adb=self.adb, serial="one") as client:
            start, _ = await client.call("start", display="background", goal="bound display")
            self.one.display_id = 8
            with self.assertRaises(WindowBlocked):
                await client.call("observe", session=start["session"])
        self.assertEqual(json.loads(queue.read_text()), [window(0, 8)])
        self.assertFalse(list(self.root.glob("*.mapping")))

    def test_android13_unknown_window_formats_and_missing_target_fail_closed(self):
        check_windows("WINDOW MANAGER WINDOWS (dumpsys window windows)\n" + window(0), 0)
        for invalid in (
            "", "Permission Denial", window(0, 1), window(0, visible=False), window(0) + "  Window #1 broken",
            window(0).replace("isVisible=true", "isVisible=unknown"), window(0).replace("fl=", "unknown="),
            window(0).replace("mDisplayId=0", "mDisplayId=?"), window(0).replace("isVisible=true", ""),
            window(0) + "DUMP TIMEOUT", window(0).replace("LAYOUT_IN_SCREEN", "0x2000"),
        ):
            with self.assertRaises(WindowBlocked) as failure:
                check_windows(invalid, 0)
            self.assertEqual(failure.exception.code, "window_check_failed")

    async def test_legacy_stdio_schema_errors_are_structured_private_and_never_dispatched(self):
        await self.start_server("2024-11-05", "--serial", "one")
        await self.send("tools", "tools/list", {})
        schemas = {item["name"]: item["inputSchema"] for item in (await self.read())["result"]["tools"]}
        include_apps = schemas["phone_start"]["properties"]["include_apps"]
        self.assertEqual(include_apps["type"], "boolean")
        self.assertIs(include_apps["default"], False)
        for schema in schemas.values():
            self.assertEqual(schema["type"], "object")
            self.assertFalse(schema["additionalProperties"])
            self.assertFalse(schema.keys() & {"anyOf", "oneOf", "allOf"})
        await self.send("bad", "tools/call", {"name": "phone_start", "arguments": PRIVATE_INPUT})
        self.assertEqual((await self.read())["error"]["code"], -32602)
        for goal in (" ", "MIAIPLUS:{}", PRIVATE_INPUT * 200, "📱" * 2001):
            result, _ = await self.call("phone_start", goal=goal)
            self.assertEqual(result["error"], "invalid_request")
        result, _ = await self.call("phone_start", goal="test", include_apps="false")
        self.assertEqual(result["error"], "invalid_request")
        for arguments in (
            {"action": "type", "text": PRIVATE_INPUT * 300}, {"action": "type"},
            {"action": "tap", "target": "item", "selector": {"text": PRIVATE_INPUT}},
            {"action": "tap", "selector": {"text": " "}}, {"action": "swipe", "start": [1, 1]},
            {"action": "tap", "coordinate_space": "normalized", "element": [1001, 0]},
            {"action": "back", "wait_for": {"timeout_ms": 10}}, {"action": "launch", "app": " "},
            {"action": "wait", "duration_ms": 99}, {"action": "home", "op": "finish"},
        ):
            with self.subTest(action=arguments["action"]):
                result, _ = await self.call("phone_action", session="fake", observation_id=1, **arguments)
                self.assertEqual(result["error"], "invalid_request")
        self.assertEqual(self.one.calls, [])

    async def test_sdk_client_outside_project_receives_structured_content_and_native_image(self):
        # The ADB stub also starts this file with -S, so only the MCP client imports the SDK.
        mcp = await asyncio.to_thread(import_module, "mcp")
        params = mcp.StdioServerParameters(command=sys.executable, cwd=self.root, env=self.config, args=[
            "-B", str(ROOT / "server.py"), "--adb", str(self.adb), "--serial", "one",
        ])
        async with mcp.stdio_client(params) as streams:
            async with mcp.ClientSession(*streams, read_timeout_seconds=timedelta(seconds=30)) as client:
                await client.initialize()
                self.assertEqual(len((await client.list_tools()).tools), 6)
                initial = await client.call_tool("phone_start", {"goal": "确认插件入口"})
                self.assertFalse(initial.isError)
                self.assertEqual(initial.structuredContent, json.loads(initial.content[0].text))
                self.assertEqual(initial.content[1].mimeType, "image/jpeg")
                self.assertEqual(initial.content[1].data, JPEG)
                result = await client.call_tool("phone_finish", {"session": initial.structuredContent["session"]})
                self.assertFalse(result.isError)
        self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_competing_agent_cannot_preempt_pending_action_and_stdio_eof_releases_owner(self):
        await self.start_server("2025-03-26", "--serial", "one")
        owner, _ = await self.call("phone_start", goal="owner")
        self.one.mode = "waiting"
        action = {"session": owner["session"], "observation_id": 1, "action": "back"}
        await self.send("pending", "tools/call", {"name": "phone_action", "arguments": action})
        await asyncio.wait_for(self.one.waiting.wait(), 5)
        busy, _ = await self.call("phone_action", **action)
        self.assertEqual(busy["error"], "busy")
        async with PhoneUse(adb=self.adb, serial="one") as peer:
            listing, _ = await peer.call("devices")
            self.assertTrue(listing["devices"][0]["bridge"]["busy"])
            with self.assertRaises(PhoneError) as rejected:
                await peer.call("start", goal="competing agent")
            self.assertEqual(rejected.exception.code, "busy")
            with self.assertRaises(PhoneError) as rejected:
                await peer.call("cancel", session=owner["session"])
            self.assertEqual(rejected.exception.code, "session_lost")
            self.assertEqual(self.one.owner, owner["session"])
            await self.shutdown()
            self.assertIsNone(self.one.owner)
            self.one.mode = "ready"
            fresh, _ = await peer.call("start", goal="new owner")
            self.assertNotEqual(fresh["session"], owner["session"])
        self.assertEqual([x["op"] for x in self.one.calls], ["start", "action", "status", "start", "start"])

    async def test_stdio_timeout_invalidates_session_and_never_replays_mutation(self):
        await self.start_server("2025-11-25", "--serial", "one", "--timeout", "0.5")
        start, _ = await self.call("phone_start", goal="timeout")
        self.one.mode = "waiting"
        action = {"session": start["session"], "observation_id": 1, "action": "type", "text": PRIVATE_INPUT}
        for expected in ("timeout", "session_lost"):
            failed, _ = await self.call("phone_action", **action)
            self.assertEqual(failed["error"], expected)
        await asyncio.wait_for(self.one.closed.wait(), 5)
        self.assertEqual([x["op"] for x in self.one.calls], ["start", "action"])

    async def test_stdio_cancel_during_handshake_aborts_before_phone_command(self):
        await self.start_server("2025-11-25", "--serial", "one")
        self.one.mode = "stalled_handshake"
        await self.send(8, "tools/call", {"name": "phone_start", "arguments": {"goal": "cancel"}})
        await asyncio.wait_for(self.one.waiting.wait(), 15)
        await self.send(None, "notifications/cancelled", {"requestId": 8})
        self.assertIn("error", await self.read())
        await asyncio.wait_for(self.one.closed.wait(), 3)
        await self.shutdown()
        self.assertEqual(self.one.calls, [])

    async def test_stdio_mcp_multidevice_actions_and_artifacts(self):
        output = self.root / "artifacts"
        await self.start_server("2025-11-25", "--artifacts", output)
        await self.send(1, "tools/list", {})
        names = {item["name"] for item in (await self.read())["result"]["tools"]}
        self.assertEqual(names, {f"phone_{op}" for op in ("devices", "start", "observe", "action", "finish", "cancel")})
        listing, _ = await self.call("phone_devices")
        self.assertTrue(listing["devices"][0]["bridge"]["accessibility"])
        self.assertEqual(listing["devices"][2]["state"], "offline")
        ambiguous, _ = await self.call("phone_start", goal="choose device")
        self.assertEqual(ambiguous["error"], "select_device")
        start, images = await self.call("phone_start", serial="one", goal="private goal", display="background")
        self.assertNotIn("available_apps", start)
        self.assertEqual(images, [{"type": "image", "data": JPEG, "mimeType": "image/jpeg"}])
        self.assertEqual(Path(start["artifacts"]["image"]).read_bytes(), base64.b64decode(JPEG))
        self.assertFalse(list(self.root.glob("*.mapping")))
        second, _ = await self.call("phone_start", serial="two", goal="parallel", include_apps=True)
        self.assertIs(self.two.calls[-1]["include_apps"], True)
        self.assertEqual(second["available_apps"], APPS)
        session = start["session"]
        await self.send(6, "tools/call", {"name": "phone_action", "arguments": {
            "session": session, "observation_id": 1, "action": "tap", "target": "target-1", "approve": True,
        }})
        self.assertTrue((await self.read())["result"]["isError"])
        selected, images = await self.call("phone_action", session=session, observation_id=1, action="tap",
                                           selector={"text": "插件"}, wait_for={"text": "MCP 插件"}, mode="tree")
        self.assertTrue(selected["wait_matched"])
        self.assertEqual(images, [])
        self.assertEqual(self.one.calls[-1]["selector"], {"text": "插件"})
        stale, _ = await self.call("phone_action", session=session, observation_id=1, action="tap", target="target-1")
        self.assertEqual(stale["error"], "stale_observation")
        self.assertEqual(len(self.one.calls), 3)
        self.one.mode = "ambiguous"
        ambiguous, _ = await self.call("phone_action", session=session, observation_id=2, action="tap",
                                       selector={"text": "插件"}, mode="auto")
        self.assertEqual(list(ambiguous)[:4], ["session", "observation_id", "status", "detail"])
        self.assertEqual(list(ambiguous)[-2:], ["candidates", "nodes"])
        self.assertIs(ambiguous["candidates"][1]["checked"], False)
        self.one.mode = "ready"
        refreshed, _ = await self.call("phone_observe", session=session, mode="auto")
        self.assertEqual(refreshed["observation_id"], 4)
        await self.call("phone_finish", session=session)
        await self.call("phone_cancel", session=second["session"])
        self.assertEqual([x["op"] for x in self.two.calls], ["status", "start", "cancel"])
        self.assertEqual(len(list(output.iterdir())), 2)
        for record in output.glob("*/*.json"):
            content = record.read_text(encoding="utf-8")
            for private in ("private goal", "插件", "com.example.fixture", session, self.secret):
                self.assertNotIn(private, content)

    async def test_standalone_stdio_cancel_notice_and_exit_release_only_owned_connections(self):
        (self.root / "standalone").touch()
        self.one.package = "io.github.miaiplus.pc"
        IdentityStore("one", self.one.package).pin_phone(public_key(self.one.key))
        await self.start_server("2025-06-18", "--serial", "one", "--standalone")
        wrong, _ = await self.call("phone_start", serial="two", goal="wrong")
        self.assertEqual(wrong["error"], "serial_mismatch")
        start, _ = await self.call("phone_start", goal="cancel")
        self.one.mode = "waiting"
        await self.send(2, "tools/call", {"name": "phone_observe", "arguments": {"session": start["session"]}})
        await asyncio.wait_for(self.one.waiting.wait(), 5)
        await self.send(None, "notifications/cancelled", {"requestId": 2})
        self.assertIn("error", await self.read())
        await asyncio.wait_for(self.one.closed.wait(), 5)
        self.one.mode = "ready"
        fresh, _ = await self.call("phone_start", goal="exit")
        self.assertIn("session", fresh, fresh)
        self.assertNotEqual(start["session"], fresh["session"])
        await self.shutdown()
        await asyncio.wait_for(self.one.closed.wait(), 5)
        self.assertEqual(self.two.calls, [])

    async def test_python_no_replay_after_disconnect_and_new_session_on_reinstall(self):
        async with PhoneUse(adb=self.adb, serial="one") as client:
            with self.assertRaises(PhoneError) as rejected:
                await client.call("start", goal="invalid", include_apps=1)
            self.assertEqual(rejected.exception.code, "invalid_request")
            start, _ = await client.call("start", goal="first", include_apps=False)
            self.assertNotIn("available_apps", start)
            self.one.mode = "disconnect"
            with self.assertRaises(PhoneError) as failed:
                await client.call("action", session=start["session"], observation_id=1, action="back")
            self.assertEqual(failed.exception.code, "session_lost")
            self.one.mode = "restarting"
            fresh, _ = await client.call("start", goal="new session", include_apps=True)
            self.assertEqual(fresh["available_apps"], APPS)
            with self.assertRaises(PhoneError):
                await client.call("cancel", session=start["session"])
            self.assertNotEqual(start["session"], fresh["session"])
            self.assertEqual([x["op"] for x in self.one.calls], ["start", "action", "start"])
        await asyncio.wait_for(self.one.closed.wait(), 5)

    async def test_python_concurrent_cancel_timeout_and_recoverable_errors(self):
        async with PhoneUse(adb=self.adb, serial="one", timeout=1) as client:
            start, _ = await client.call("start", goal="safety")
            session = start["session"]
            with self.assertRaises(PhoneError) as large:
                await client.call("action", session=session, observation_id=1, action="type", text="x" * MAX_REQUEST)
            self.assertEqual(large.exception.code, "request_too_large")
            self.assertEqual(len(self.one.calls), 1)
            for mode in ("invalid_request", "waiting"):
                self.one.mode = mode
                with self.assertRaises(PhoneError) as failed:
                    await client.call("observe", session=session)
                self.assertEqual(failed.exception.code, "timeout" if mode == "waiting" else mode)
            self.one.waiting.clear()
            self.one.mode = "ready"
            start, _ = await client.call("start", goal="cancel")
            session = start["session"]
            self.one.mode = "waiting"
            waiting = asyncio.create_task(client.call("observe", session=session))
            await asyncio.wait_for(self.one.waiting.wait(), 3)
            with self.assertRaises(PhoneError) as busy:
                await client.call("action", session=session, observation_id=1, action="back")
            self.assertEqual(busy.exception.code, "busy")
            response, _ = await client.call("cancel", session=session)
            self.assertEqual(response["status"], "cancellation_requested")
            with self.assertRaises(PhoneError):
                await waiting

    async def test_untrusted_or_invalid_replies_close_socket_and_cleanup_forward(self):
        (self.root / "devices").write_text("one\tdevice")
        async with PhoneUse(adb=self.adb) as client:
            for mode in ("untrusted", "oversize_handshake", "oversize", "undersize", "truncated", "tampered", "wrong_id",
                         "changed_display", "stopped"):
                with self.subTest(mode=mode):
                    self.one.mode = mode
                    with self.assertRaises(PhoneError) as rejected:
                        await client.call("start", goal="handshake", display="foreground")
                    if mode == "oversize_handshake":
                        self.assertEqual(rejected.exception.code, "bad_challenge")
                    if mode in ("untrusted", "oversize_handshake"):
                        self.assertEqual(self.one.calls, [])
                    self.assertFalse(list(self.root.glob("*.mapping")))

    async def test_exit_during_setup_drains_just_the_owned_forward(self):
        async with PhoneUse(adb=self.adb, serial="one") as client:
            client.adb.devices = AsyncMock(return_value={"one": "device"})
            run = client.adb.run
            allocated = asyncio.Event()
            release = asyncio.Event()

            async def hold_port(*args):
                result = await run(*args)
                if "tcp:0" in args:
                    allocated.set()
                    await release.wait()
                return result

            client.adb.run = hold_port
            pending = asyncio.create_task(client.call("start", goal="cancel setup"))
            await asyncio.wait_for(allocated.wait(), 20)
            pending.cancel()
            try:
                with self.assertRaises(asyncio.CancelledError):
                    await asyncio.wait_for(pending, 3)
            finally:
                release.set()
        self.assertFalse(list(self.root.glob("*.mapping")))
        self.assertFalse(self.one.nonces)
        self.assertEqual(self.one.calls, [])

    async def test_forward_ownership_rechecked_after_adb_error(self):
        adb = Adb(str(self.adb))
        adb.run = AsyncMock(side_effect=[PhoneError("adb_failed", "fixture"),
                                         f"two tcp:7000 {adb.remote}\none tcp:7000 localabstract:foreign"])
        await adb.release("one", 7000)
        self.assertEqual(adb.run.await_count, 2)
        for call in adb.run.await_args_list:
            self.assertEqual(call.args, ("-s", "one", "forward", "--list"))

    async def test_forward_distinguishes_adb_outage_from_disabled_bridge(self):
        adb = Adb(str(self.adb))
        for code in ("adb_missing", "adb_unavailable", "adb_failed"):
            adb.run = AsyncMock(side_effect=PhoneError(code, "fixture"))
            with self.assertRaises(PhoneError) as failed:
                await adb.connect("one")
            self.assertEqual(failed.exception.code, code)
        self.one.mode = "restarting"
        async with PhoneUse(adb=self.adb, serial="one") as client:
            listing, _ = await client.call("devices")
            self.assertEqual(listing["devices"][0]["bridge"]["error"], "bridge_disabled")
            self.assertIn("插件 → 电脑控屏", listing["devices"][0]["bridge"]["message"])

    async def test_standalone_package_and_socket_never_fall_back(self):
        (self.root / "standalone").touch()
        self.one.package = "io.github.miaiplus.pc"
        async with PhoneUse(adb=self.adb, serial="one", standalone=True) as standalone:
            listing, _ = await standalone.call("devices")
            self.assertEqual(listing["devices"][0]["bridge"]["error"], "pairing_required")
            self.assertFalse(self.one.nonces)
            IdentityStore("one", self.one.package).pin_phone(public_key(self.one.key))
            self.one.mode = "restarting"
            listing, _ = await standalone.call("devices")
            self.assertEqual(listing["devices"][0]["bridge"]["error"], "bridge_disabled")
            self.assertIn("插件 → 电脑控屏", listing["devices"][0]["bridge"]["message"])
            listing, _ = await standalone.call("devices")
            self.assertTrue(listing["devices"][0]["bridge"]["enabled"])
            self.assertEqual([call["op"] for call in self.one.calls], ["status"])
            self.one.pc = None
            listing, _ = await standalone.call("devices")
            self.assertIn("python server.py --pair --standalone", listing["devices"][0]["bridge"]["message"])

    async def test_artifact_error_does_not_replay_action_or_end_session(self):
        existing_file = self.root / "occupied"
        existing_file.write_text("keep")
        async with PhoneUse(adb=self.adb, serial="one", artifacts=existing_file) as client:
            start, _ = await client.call("start", goal="observe")
            session = start["session"]
            action, _ = await client.call("action", session=session, observation_id=1, action="back")
            self.assertIn("artifact_error", action)
            self.assertEqual(action["status"], "executed")
            await client.call("finish", session=session)
        self.assertEqual([x["op"] for x in self.one.calls], ["start", "action", "finish"])
        self.assertEqual(existing_file.read_text(), "keep")


if __name__ == "__main__":
    unittest.main()
