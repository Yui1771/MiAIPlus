"""Per-user PC signing key and per-device, per-package phone public keys."""
import ctypes
import hashlib
import os
import stat
import tempfile
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec


def _dpapi(data: bytes, *, protect: bool) -> bytes:
    """Use the current Windows user's DPAPI credentials. Never prompt or use machine scope."""
    from ctypes import wintypes

    class Blob(ctypes.Structure):
        _fields_ = [("size", wintypes.DWORD), ("data", ctypes.c_void_p)]

    crypt32 = ctypes.WinDLL("crypt32", use_last_error=True)
    transform = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    transform.argtypes = [ctypes.POINTER(Blob), ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                          ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(Blob)]
    transform.restype = wintypes.BOOL
    free = ctypes.WinDLL("kernel32").LocalFree
    free.argtypes = [ctypes.c_void_p]
    free.restype = ctypes.c_void_p
    buffer = ctypes.create_string_buffer(data)
    source = Blob(len(data), ctypes.addressof(buffer))
    output = Blob()
    ui_forbidden = 1
    if not transform(ctypes.byref(source), None, None, None, None, ui_forbidden, ctypes.byref(output)):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return ctypes.string_at(output.data, output.size)
    finally:
        free(output.data)


def _check_permissions(path: Path, *, directory: bool = False):
    metadata = path.lstat()
    expected_type = stat.S_ISDIR if directory else stat.S_ISREG
    if not expected_type(metadata.st_mode):
        raise PermissionError("Unexpected identity path type")
    if os.name == "posix" and (metadata.st_uid != os.getuid() or metadata.st_mode & 0o077):
        raise PermissionError("Phone Use credentials must be private to the current user")


def _save(path: Path, data: bytes, *, replace: bool):
    # Publish only fully written files. Concurrent first pairings must all use
    # the same signing key, while independent phones can update their own pins.
    stream = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    temporary = Path(stream.name)
    try:
        with stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        if replace:
            os.replace(temporary, path)
        else:
            try:
                os.link(temporary, path)
            except FileExistsError:
                pass  # Another Agent published the signing key first.
    finally:
        temporary.unlink(missing_ok=True)


class IdentityStore:
    def __init__(self, serial: str, package: str):
        if os.name == "nt":
            base = os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local"
            directory = Path(base) / "MiAIPlus" / "PhoneUse"
        else:
            base = os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
            directory = Path(base) / "miaiplus" / "phone-use"
        if not directory.is_absolute():
            raise PermissionError("An absolute configuration path is required")
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        _check_permissions(directory, directory=True)
        name = hashlib.sha256(f"{serial}\0{package}".encode()).hexdigest()
        self.pin = directory / f"{name}.pin"
        self.key = directory / "identity.key"

    def phone_key(self) -> bytes | None:
        try:
            _check_permissions(self.pin)
            return self.pin.read_bytes()
        except FileNotFoundError:
            return None

    def pin_phone(self, public_key: bytes):
        _save(self.pin, public_key, replace=True)

    def signer(self, *, create: bool) -> ec.EllipticCurvePrivateKey | None:
        try:
            _check_permissions(self.key)
        except FileNotFoundError:
            if not create:
                return None
            key = ec.generate_private_key(ec.SECP256R1())
            data = key.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8,
                                     serialization.NoEncryption())
            if os.name == "nt":
                data = _dpapi(data, protect=True)
            _save(self.key, data, replace=False)
            _check_permissions(self.key)
        data = self.key.read_bytes()
        if os.name == "nt":
            data = _dpapi(data, protect=False)
        key = serialization.load_der_private_key(data, password=None)
        if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
            raise ValueError("Invalid Phone Use signing key")
        return key
