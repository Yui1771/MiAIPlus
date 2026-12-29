"""Phone Use v2 mutual authentication and encrypted, length-prefixed JSON frames."""
import asyncio
import base64
import hashlib
import json
import re
import secrets
import uuid
from collections.abc import Callable

from cryptography.exceptions import InvalidSignature, InvalidTag, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

MAX_REQUEST = 64 * 1024
MAX_REPLY = 12 * 1024 * 1024
MAX_HANDSHAKE = 4096
TAG_BYTES = 16
PAIR_SECONDS = 90
STANDALONE_PACKAGE = "io.github.miaiplus.pc"
PairingPrompt = Callable[[str, str, str], None]
PAIR_ERRORS = {
    "pairing_denied": "手机已拒绝配对。",
    "pairing_busy": "手机正在处理其他配对请求，请稍后重试。",
    "pairing_timeout": "配对超时，请重新配对。",
    "device_locked": "请先解锁手机。",
}


class PhoneError(Exception):
    """A diagnostic safe to return to the MCP client."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def pairing_required(package: str, *, changed: bool = False) -> PhoneError:
    command = "python server.py --pair"
    if package == STANDALONE_PACKAGE:
        command += " --standalone"
    reason = "手机身份已变化，请先确认设备。" if changed else ""
    return PhoneError("phone_key_changed" if changed else "pairing_required",
                      f"{reason}请在电脑脚本目录运行 {command}，多台设备时追加 --serial SERIAL，并在手机上核对配对码。")


def encode(value: dict) -> bytes:
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")


def decode(data: bytes) -> dict:
    response = json.loads(data.decode("utf-8"))
    if not isinstance(response, dict):
        raise ValueError("Expected a JSON object")
    return response


def public_der(key: ec.EllipticCurvePublicKey) -> bytes:
    return key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def read_key(encoded: str) -> ec.EllipticCurvePublicKey:
    if not isinstance(encoded, str) or not re.fullmatch(r"[0-9a-f]{182}", encoded):
        raise ValueError("Invalid public key encoding")
    data = bytes.fromhex(encoded)
    key = serialization.load_der_public_key(data)
    if (not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1)
            or public_der(key) != data):
        raise ValueError("Expected a P-256 SubjectPublicKeyInfo")
    return key


def display_hash(data: bytes) -> str:
    digest = hashlib.sha256(data).hexdigest()[:12].upper()
    return f"{digest[:4]} {digest[4:8]} {digest[8:]}"


def traffic_key(secret: bytes, transcript: bytes, direction: bytes) -> AESGCM:
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=hashlib.sha256(transcript).digest(),
               info=direction).derive(secret)
    return AESGCM(key)


class Channel:
    """One connection owns at most one Phone Use session. Disconnect cancels it."""

    def __init__(self):
        self.writer = None
        self.reader = None
        self.cancelled = False
        self.sdk = None
        self.sent = 0
        self.received = 0

    async def open(self, port: int):
        if self.cancelled:
            return
        # readline rejects a full handshake buffer without LF. Encrypted frames
        # use readexactly with their own authenticated-connection length bound.
        self.reader, self.writer = await asyncio.wait_for(
            asyncio.open_connection("127.0.0.1", port, limit=MAX_HANDSHAKE - 1), 5)
        if self.cancelled:
            self.writer.close()

    async def read_handshake(self, seconds: float) -> dict:
        line = await asyncio.wait_for(self.reader.readline(), seconds)
        if not line.endswith(b"\n"):
            raise ConnectionError("Handshake interrupted")
        return decode(line)

    async def authenticate(self, package: str, signer: ec.EllipticCurvePrivateKey,
                           pin: bytes | None, show_code: PairingPrompt | None) -> bytes:
        try:
            challenge = await self.read_handshake(5)
            if (challenge.keys() != {"v", "sdk", "nonce", "key", "ephemeral"}
                    or type(challenge["v"]) is not int or challenge["v"] != 2
                    or type(challenge["sdk"]) is not int or not 33 <= challenge["sdk"] <= 2_147_483_647
                    or not isinstance(challenge["nonce"], str) or not re.fullmatch(r"[0-9a-f]{64}", challenge["nonce"])):
                raise ValueError("Invalid challenge")
            phone = read_key(challenge["key"])
            peer = read_key(challenge["ephemeral"])
        except (ValueError, RecursionError, UnsupportedAlgorithm):
            raise PhoneError("bad_challenge", "手机端握手异常，请确认双方均使用控屏协议 v2。") from None

        pair = show_code is not None
        phone_der = public_der(phone)
        if not pair and pin is not None and pin != phone_der:
            # Older identity pins are retained for compatibility, but ADB
            # authorization now permits a fresh phone without an app pairing step.
            pin = None

        nonce = secrets.token_hex(32)
        pc_der = public_der(signer.public_key())
        ephemeral = ec.generate_private_key(ec.SECP256R1())
        ephemeral_hex = public_der(ephemeral.public_key()).hex()
        transcript = ":".join((
            "miaiplus-v2", package, str(challenge["sdk"]), challenge["nonce"], nonce,
            challenge["key"], pc_der.hex(), challenge["ephemeral"], ephemeral_hex, "pair" if pair else "connect",
        )).encode("utf-8")
        signature = signer.sign(b"pc:" + transcript, ec.ECDSA(hashes.SHA256()))
        self.writer.write(encode({"nonce": nonce, "key": pc_der.hex(), "ephemeral": ephemeral_hex,
                                  "pair": pair, "proof": signature.hex()}) + b"\n")
        await asyncio.wait_for(self.writer.drain(), 5)
        if show_code is not None:
            show_code(display_hash(b"code:" + transcript), display_hash(pc_der), display_hash(phone_der))
        try:
            response = await self.read_handshake(PAIR_SECONDS if pair else 5)
            if response.keys() == {"error"}:
                code = response["error"]
                if code == "pairing_required":
                    raise pairing_required(package)
                if isinstance(code, str) and code in PAIR_ERRORS:
                    raise PhoneError(code, PAIR_ERRORS[code])
            proof = response.get("proof")
            if (response.keys() != {"proof"} or not isinstance(proof, str)
                    or not re.fullmatch(r"(?:[0-9a-f]{2}){8,72}", proof)):
                raise ValueError("Invalid proof")
            phone.verify(bytes.fromhex(proof), b"phone:" + transcript, ec.ECDSA(hashes.SHA256()))
        except asyncio.TimeoutError:
            if pair:
                raise PhoneError("pairing_timeout", PAIR_ERRORS["pairing_timeout"]) from None
            raise
        except (ValueError, RecursionError, InvalidSignature):
            raise PhoneError("authentication_failed", "手机身份验证失败，请检查配对和电脑控屏状态。") from None

        if not pair:
            secret = ephemeral.exchange(ec.ECDH(), peer)
            self.outbound = traffic_key(secret, transcript, b"pc")
            self.inbound = traffic_key(secret, transcript, b"phone")
            self.sdk = challenge["sdk"]
        return phone_der

    @property
    def closed(self) -> bool:
        return (self.writer is None or self.writer.is_closing()
                or self.reader.at_eof() or self.reader.exception() is not None)

    def close(self):
        self.cancelled = True
        if self.writer is not None:
            self.writer.close()

    async def exchange(self, payload: bytes) -> dict:
        ciphertext = self.outbound.encrypt(self.sent.to_bytes(12, "big"), payload, None)
        self.sent += 1
        self.writer.write(len(ciphertext).to_bytes(4, "big") + ciphertext)
        await self.writer.drain()
        size = int.from_bytes(await self.reader.readexactly(4), "big")
        if not TAG_BYTES < size <= MAX_REPLY + TAG_BYTES:
            raise ValueError("Invalid frame length")
        ciphertext = await self.reader.readexactly(size)
        try:
            reply = self.inbound.decrypt(self.received.to_bytes(12, "big"), ciphertext, None)
        except InvalidTag:
            raise ValueError("Invalid frame authentication tag") from None
        self.received += 1
        return decode(reply)

    async def request(self, op: str, arguments: dict, timeout: float) -> tuple[dict, bytes | None]:
        request_id = str(uuid.uuid4())
        try:
            payload = encode({**arguments, "op": op, "id": request_id})
        except (ValueError, TypeError, RecursionError):
            raise PhoneError("invalid_request", "请求必须是有效的 UTF-8 JSON。") from None
        if len(payload) > MAX_REQUEST:
            raise PhoneError("request_too_large", "请求超过 64 KiB，请缩短任务或输入。")
        # Once written, even an EOF/timeout is an unknown outcome. Never retry here.
        response = await asyncio.wait_for(self.exchange(payload), timeout)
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
