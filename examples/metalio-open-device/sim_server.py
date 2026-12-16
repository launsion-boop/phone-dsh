#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Runnable Python 3 TLS reference server for Metalio E-Ink 4 Plus (open-device-v1).

Implements the exact pinned LAN HTTPS + MCP & streaming ELF upload contract of
`spec/device/v1/open-device.md` and `spec/device/v1/metalio-elf-app.md` §3.2 so
iOS/Android PhoneDSH clients can perform end-to-end testing without physical
ESP32-S31 hardware.
"""

from __future__ import annotations

import argparse
import base64
import datetime
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import signal
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable
from urllib.parse import unquote_to_bytes

MAX_ELF_BYTES = 4 * 1024 * 1024
MAX_MCP_BODY_BYTES = 6 * 1024 * 1024
MAX_PAIR_BODY_BYTES = 512
PAIR_TTL_SECONDS = 60
MAX_CLIENT_NAME_BYTES = 32
STREAM_CHUNK_BYTES = 4096
XZIC_BYTES = 2064
XZIC_BASE64_LEN = 2752
MAX_ENROLL_JSON_BYTES = 512
MAX_APP_NAME_EN_BYTES = 64
MAX_APP_DESC_BYTES = 240
TLS_HANDSHAKE_TIMEOUT_S = 5

SUPPORTED_MCP_VERSIONS = {"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"}
DEFAULT_MCP_VERSION = "2025-06-18"

APP_ID_RE = re.compile(r"^[a-z][a-z0-9_-]{0,47}$")
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
PAIR_SECRET_RE = re.compile(r"^[0-9a-f]{32}$")
FORBIDDEN_NAME_CHARS = set('/\\:*?"<>|')

METALIO_VECTOR_LOGO = {
    "type": "vector",
    "viewbox": 24,
    "bg": "#111827",
    "paths": [
        {"d": "M5 3H19V21H5Z", "fill": "#F3F4F6"},
        {"d": "M7 6H17V16H7Z", "fill": "#1F2937"},
        {"d": "M9 9H15M9 12H13", "stroke": "#E5E7EB", "stroke_width": 1.5},
        {"d": "M10 18.5H14", "stroke": "#6B7280", "stroke_width": 1.5},
    ],
}


# ---------------- Validators (matching ESP32 firmware & Swift/Kotlin SDK) ----------------


def canonical_hostname(raw: str) -> str | None:
    """Apply lan-mcp.md `lan-names-v2` canonicalization to a hostname."""
    if not isinstance(raw, str):
        return None
    try:
        raw_bytes = raw.encode("ascii")
    except UnicodeEncodeError:
        return None
    if not raw_bytes or len(raw_bytes) > 254:
        return None
    text = raw[:-1] if raw.endswith(".") else raw
    text = text.lower()
    if not 1 <= len(text) <= 253:
        return None
    labels = text.split(".")
    for label in labels:
        if not 1 <= len(label) <= 63:
            return None
        if label.startswith("-") or label.endswith("-"):
            return None
        if label.startswith("xn--"):
            return None
        if not all(("a" <= ch <= "z") or ("0" <= ch <= "9") or ch == "-" for ch in label):
            return None
    last = labels[-1]
    if last.isdigit() or (last.startswith("0x") and all(c in "0123456789abcdef" for c in last[2:])):
        return None
    return text


def is_valid_app_id(value: Any) -> bool:
    return isinstance(value, str) and bool(APP_ID_RE.fullmatch(value))


def is_valid_version(value: Any) -> bool:
    if not isinstance(value, str) or len(value.encode("utf-8")) > 20:
        return False
    parts = value.split(".")
    if len(parts) != 3:
        return False
    for part in parts:
        if not (1 <= len(part) <= 6) or not part.isascii() or not part.isdigit():
            return False
        if len(part) > 1 and part.startswith("0"):
            return False
    return True


def is_valid_sha256_hex(value: Any) -> bool:
    return isinstance(value, str) and bool(SHA256_HEX_RE.fullmatch(value))


def is_valid_app_name(value: Any, max_bytes: int = 40) -> bool:
    if not isinstance(value, str):
        return False
    if not value or value != value.strip():
        return False
    if len(value.encode("utf-8")) > max_bytes:
        return False
    if value.startswith(".") or value.endswith("."):
        return False
    for ch in value:
        code = ord(ch)
        if code < 0x20 or code == 0x7F or ch in FORBIDDEN_NAME_CHARS:
            return False
    return True


def is_valid_token(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    if not (32 <= len(value) <= 128):
        return False
    return all(0x21 <= ord(ch) <= 0x7E for ch in value)


def is_valid_mcp_session_id(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    if not (1 <= len(value) <= 128):
        return False
    return all(0x21 <= ord(ch) <= 0x7E for ch in value)


def is_valid_pair_secret(value: Any) -> bool:
    return isinstance(value, str) and bool(PAIR_SECRET_RE.fullmatch(value))


def sanitize_client_name(raw: Any) -> str:
    """Sanitize `clientName` to 1..32 safe UTF-8 bytes without control chars; fallback 'Phone'."""
    if not isinstance(raw, str) or not raw:
        return "Phone"
    out_chars: list[str] = []
    used_bytes = 0
    for ch in raw:
        code = ord(ch)
        if code < 0x20 or code == 0x7F:
            continue
        encoded_len = len(ch.encode("utf-8"))
        if used_bytes + encoded_len > MAX_CLIENT_NAME_BYTES:
            break
        out_chars.append(ch)
        used_bytes += encoded_len
    cleaned = "".join(out_chars).strip(" ")
    return cleaned if cleaned else "Phone"


@dataclass
class PairSession:
    pair_secret: str
    client_name: str
    source_ip: str
    status: str  # "pending" | "approved" | "denied"
    expires_at: float


def percent_decode_utf8(raw: str) -> str | None:
    """Strictly decode RFC 3986 percent-encoded UTF-8 (rejects bad % escapes, NUL, invalid UTF-8)."""
    if re.search(r"%(?![0-9A-Fa-f]{2})", raw):
        return None
    data = unquote_to_bytes(raw)
    if b"\x00" in data:
        return None
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def is_valid_metalio_elf_header(data: bytes, total_size: int | None = None) -> bool:
    """Validate ELF32 LE ET_DYN (3) EM_RISCV (243) header, version, ehsize, and PH/SH table bounds."""
    if len(data) < 52:
        return False
    file_size = len(data) if total_size is None else total_size
    if file_size < 52 or file_size > MAX_ELF_BYTES:
        return False
    if data[0:4] != b"\x7fELF":
        return False
    if data[4] != 1 or data[5] != 1 or data[6] != 1:  # ELFCLASS32, ELFDATA2LSB, EV_CURRENT
        return False
    (
        e_type,
        e_machine,
        e_version,
        _e_entry,
        e_phoff,
        e_shoff,
        _e_flags,
        e_ehsize,
        e_phentsize,
        e_phnum,
        e_shentsize,
        e_shnum,
        e_shstrndx,
    ) = struct.unpack_from("<HHIIIIIHHHHHH", data, 16)
    if e_type != 3 or e_machine != 243 or e_version != 1 or e_ehsize != 52:
        return False
    if e_phnum > 0:
        if e_phentsize != 32 or e_phoff < 52 or e_phoff + e_phentsize * e_phnum > file_size:
            return False
    elif e_phoff > file_size:
        return False
    if e_shnum > 0:
        if e_shentsize != 40 or e_shoff < 52 or e_shoff + e_shentsize * e_shnum > file_size:
            return False
        if e_shstrndx not in (0, 0xFFFF) and e_shstrndx >= e_shnum:
            return False
    elif e_shoff > file_size:
        return False
    return True


def is_valid_icon_base64(value: Any) -> bool:
    """Validate optional 2752-char base64 XZIC v1 128x128 1-bit icon."""
    if not isinstance(value, str) or len(value) != XZIC_BASE64_LEN:
        return False
    try:
        raw = base64.b64decode(value, validate=True)
    except (ValueError, TypeError):
        return False
    if len(raw) != XZIC_BYTES:
        return False
    if raw[0:4] != b"XZIC":
        return False
    ver, width, height, bpp, payload_len = struct.unpack_from("<HHHHI", raw, 4)
    return ver == 1 and width == 128 and height == 128 and bpp == 1 and payload_len == 2048


def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, val in pairs:
        if key in obj:
            raise ValueError("duplicate JSON member")
        obj[key] = val
    return obj


# ---------------- Identity, ECDSA P-256 X.509 v3 cert & RFC 7469 SPKI pin ----------------


@dataclass
class DeviceIdentity:
    device_id: str
    hostname: str
    token: str
    spki_pin: str
    key_path: Path
    cert_path: Path


def compute_spki_pin_from_cert_pem(cert_pem: bytes) -> str:
    """Compute RFC 7469 `sha256/<44-char-padded-b64>` from leaf DER SubjectPublicKeyInfo."""
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization

        cert = x509.load_pem_x509_certificate(cert_pem)
        spki_der = cert.public_key().public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )
    except ImportError:
        pub = subprocess.run(
            ["openssl", "x509", "-pubkey", "-noout"],
            input=cert_pem,
            capture_output=True,
            check=True,
        )
        der = subprocess.run(
            ["openssl", "pkey", "-pubin", "-outform", "DER"],
            input=pub.stdout,
            capture_output=True,
            check=True,
        )
        spki_der = der.stdout

    digest = hashlib.sha256(spki_der).digest()
    return "sha256/" + base64.b64encode(digest).decode("ascii")


def generate_p256_cert_and_key(hostname: str, key_path: Path, cert_path: Path) -> str:
    """Generate ECDSA P-256 keypair + self-signed X.509 v3 cert per open-device.md §2.4.

    Returns the computed RFC 7469 SPKI SHA-256 pin.
    """
    canonical = canonical_hostname(hostname)
    if canonical is None:
        raise ValueError(f"invalid canonical hostname: {hostname!r}")

    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

        private_key = ec.generate_private_key(ec.SECP256R1())
        subject = issuer = x509.Name(
            [
                x509.NameAttribute(NameOID.COMMON_NAME, canonical),
                x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Metalio"),
            ]
        )
        serial = int.from_bytes(secrets.token_bytes(16), "big") & ((1 << 127) - 1)
        if serial == 0:
            serial = 1

        not_before = datetime.datetime(2025, 1, 1, 0, 0, 0, tzinfo=datetime.timezone.utc)
        not_after = datetime.datetime(2049, 12, 31, 23, 59, 59, tzinfo=datetime.timezone.utc)

        cert = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(issuer)
            .public_key(private_key.public_key())
            .serial_number(serial)
            .not_valid_before(not_before)
            .not_valid_after(not_after)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    content_commitment=False,
                    key_encipherment=False,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=False,
                    crl_sign=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=False,
            )
            .add_extension(
                x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
                critical=False,
            )
            .add_extension(
                x509.SubjectAlternativeName([x509.DNSName(canonical)]),
                critical=False,
            )
            .sign(private_key, hashes.SHA256())
        )

        key_pem = private_key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.PKCS8,
            encryption_algorithm=serialization.NoEncryption(),
        )
        cert_pem = cert.public_bytes(serialization.Encoding.PEM)

        write_file_atomic(key_path, key_pem, mode=0o600)
        write_file_atomic(cert_path, cert_pem)
        return compute_spki_pin_from_cert_pem(cert_pem)
    except ImportError:
        # Fallback using OpenSSL CLI if python `cryptography` is unavailable.
        with tempfile.NamedTemporaryFile("w", suffix=".cnf", delete=False) as cfg:
            cfg.write(
                f"""[req]
distinguished_name = dn
x509_extensions = v3_ext
prompt = no

[dn]
CN = {canonical}
O = Metalio

[v3_ext]
basicConstraints = critical, CA:FALSE
keyUsage = digitalSignature
extendedKeyUsage = serverAuth
subjectAltName = DNS:{canonical}
"""
            )
            cfg_path = cfg.name
        tmp_key = key_path.parent / f".tmp.{key_path.name}"
        tmp_cert = cert_path.parent / f".tmp.{cert_path.name}"
        try:
            subprocess.run(
                ["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", str(tmp_key)],
                check=True,
                capture_output=True,
            )
            os.chmod(tmp_key, 0o600)
            subprocess.run(
                [
                    "openssl",
                    "req",
                    "-new",
                    "-x509",
                    "-key",
                    str(tmp_key),
                    "-out",
                    str(tmp_cert),
                    "-days",
                    "8000",
                    "-sha256",
                    "-config",
                    cfg_path,
                    "-extensions",
                    "v3_ext",
                ],
                check=True,
                capture_output=True,
            )
            os.replace(tmp_key, key_path)
            os.replace(tmp_cert, cert_path)
        except Exception:
            for p in (tmp_key, tmp_cert):
                if p.exists():
                    p.unlink()
            raise
        finally:
            os.unlink(cfg_path)
        return compute_spki_pin_from_cert_pem(cert_path.read_bytes())


def _verify_cert_and_key_pair(cert_path: Path, key_path: Path) -> bool:
    """Verify certificate and private key parse cleanly and cryptographically match."""
    try:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(str(cert_path), str(key_path))
        return True
    except (ssl.SSLError, OSError):
        return False


def load_or_create_identity(
    state_dir: Path,
    hostname: str | None = None,
    factory_reset: bool = False,
) -> DeviceIdentity:
    """Persist or recreate open-device-v1 identity in `state_dir` (self-heals partial/corrupt files)."""
    state_dir.mkdir(parents=True, exist_ok=True)
    meta_path = state_dir / "identity.json"
    key_path = state_dir / "device.key.pem"
    cert_path = state_dir / "device.cert.pem"

    if factory_reset:
        for p in (meta_path, key_path, cert_path):
            if p.exists():
                p.unlink()

    if meta_path.exists() and key_path.exists() and cert_path.exists():
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            if isinstance(meta, dict):
                saved_id = meta.get("device_id")
                saved_host = canonical_hostname(meta.get("hostname", ""))
                wanted_host = canonical_hostname(hostname) if hostname else saved_host
                if (
                    isinstance(saved_id, str)
                    and UUID_RE.fullmatch(saved_id)
                    and saved_host
                    and saved_host == wanted_host
                    and is_valid_token(meta.get("token", ""))
                    and _verify_cert_and_key_pair(cert_path, key_path)
                ):
                    pin = compute_spki_pin_from_cert_pem(cert_path.read_bytes())
                    return DeviceIdentity(
                        device_id=saved_id,
                        hostname=saved_host,
                        token=meta["token"],
                        spki_pin=pin,
                        key_path=key_path,
                        cert_path=cert_path,
                    )
        except (OSError, ValueError, KeyError, subprocess.CalledProcessError):
            pass

    # Clean up any partial or corrupt identity artifacts before self-healing regeneration.
    for p in (meta_path, key_path, cert_path):
        if p.exists():
            p.unlink()

    if hostname is None:
        suffix = secrets.token_hex(3)
        canonical = f"metalio-{suffix}.local"
    else:
        canonical = canonical_hostname(hostname)
        if canonical is None:
            raise ValueError(f"invalid hostname: {hostname!r}")

    device_id = str(uuid.uuid4())
    token = secrets.token_urlsafe(36)  # 48 printable ASCII chars in 0x21..0x7E
    pin = generate_p256_cert_and_key(canonical, key_path, cert_path)

    meta_bytes = json.dumps(
        {"device_id": device_id, "hostname": canonical, "token": token},
        separators=(",", ":"),
    ).encode("utf-8")
    write_file_atomic(meta_path, meta_bytes, mode=0o600)

    return DeviceIdentity(
        device_id=device_id,
        hostname=canonical,
        token=token,
        spki_pin=pin,
        key_path=key_path,
        cert_path=cert_path,
    )


def format_enrollment_json(hostname: str, port: int, spki_pin: str, token: str) -> str:
    """Format compact `pdsh-enroll-v1` JSON (<= 512 B)."""
    url = f"https://{hostname}/mcp" if port == 443 else f"https://{hostname}:{port}/mcp"
    payload = {"v": 1, "url": url, "pins": [spki_pin], "token": token}
    text = json.dumps(payload, separators=(",", ":"))
    if len(text.encode("utf-8")) > MAX_ENROLL_JSON_BYTES:
        raise ValueError("enrollment JSON exceeds 512 bytes")
    return text


# ---------------- Stock v2.0.89 manifest & atomic SD card operations ----------------


def build_stock_manifest(
    *,
    app_id: str,
    name: str,
    name_en: str,
    version: str,
    description: str,
    sha256_hex: str,
    elf_bytes: int,
    icon_b64: str | None = None,
) -> dict[str, Any]:
    manifest: dict[str, Any] = {
        "id": sha256_hex[:32],
        "appId": app_id,
        "installedName": name,
        "name": name,
        "nameEn": name_en or name,
        "description": description,
        "descriptionEn": description,
        "summary": description,
        "summaryEn": description,
        "category": "工具",
        "categoryEn": "Tools",
        "languages": "zh,en",
        "provider": "Phone DSH",
        "version": version,
        "sha256": sha256_hex,
        "target": "esp32s31",
        "abiVersion": 1,
        "size": elf_bytes,
    }
    if icon_b64:
        manifest["icon"] = icon_b64
    return manifest


def write_file_atomic(target: Path, data: bytes, *, mode: int | None = None) -> None:
    tmp = target.parent / f".tmp.{target.name}"
    try:
        with open(tmp, "wb") as fp:
            fp.write(data)
            fp.flush()
            os.fsync(fp.fileno())
        if mode is not None:
            os.chmod(tmp, mode)
        os.replace(tmp, target)
    except Exception:
        if tmp.exists():
            tmp.unlink()
        raise


def _try_rmdir_empty(path: Path) -> None:
    """Best-effort prune an empty newly-created directory without affecting an existing app."""
    try:
        path.rmdir()
    except OSError:
        pass


DEVICE_SKILLS_TOOL: dict[str, Any] = {
    "name": "device.skills",
    "description": "Return device-supplied Bot skills (spec/device/v1/device-skills.md §5).",
    "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
}


def load_skills_dir(path: Path) -> list[dict[str, Any]]:
    """Reads every `*.json` skill object in `path` (sorted). The phone validates them."""
    return [json.loads(p.read_text(encoding="utf-8")) for p in sorted(path.glob("*.json"))]


def mcp_tools_list(with_skills: bool = False) -> list[dict[str, Any]]:
    return _base_tools() + ([DEVICE_SKILLS_TOOL] if with_skills else [])


def _base_tools() -> list[dict[str, Any]]:
    return [
        {
            "name": "device.meta",
            "description": "Return open-device-v1 device metadata, capabilities, and vector logo.",
            "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        },
        {
            "name": "metalio.storage",
            "description": "Return microSD card mount status, total bytes, and free bytes.",
            "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        },
        {
            "name": "metalio.list_apps",
            "description": "List installed Metalio ELF apps under the SD card apps directory.",
            "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        },
        {
            "name": "metalio.install_app",
            "description": "Install a compiled ESP32-S31 RISC-V ET_DYN ELF app and manifest.json atomically.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "appId": {"type": "string"},
                    "name": {"type": "string"},
                    "nameEn": {"type": "string"},
                    "version": {"type": "string"},
                    "description": {"type": "string"},
                    "sha256": {"type": "string"},
                    "elfBase64": {"type": "string"},
                    "iconBase64": {"type": "string"},
                },
                "required": ["appId", "name", "version", "sha256", "elfBase64"],
                "additionalProperties": False,
            },
        },
        {
            "name": "metalio.remove_app",
            "description": "Recursively remove an installed Metalio app directory.",
            "inputSchema": {
                "type": "object",
                "properties": {"name": {"type": "string"}},
                "required": ["name"],
                "additionalProperties": False,
            },
        },
    ]


def srv_skills_listed(server: Any) -> bool:
    return getattr(server, "skills", None) is not None


# ---------------- HTTPS Request Handler ----------------


class MetalioRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self) -> None:
        self._handshake_ok = True
        self.request.settimeout(TLS_HANDSHAKE_TIMEOUT_S)
        if isinstance(self.request, ssl.SSLSocket):
            try:
                self.request.do_handshake()
            except (ssl.SSLError, ConnectionResetError, BrokenPipeError, TimeoutError, OSError):
                self._handshake_ok = False
        super().setup()

    def handle(self) -> None:
        if not getattr(self, "_handshake_ok", True):
            self.close_connection = True
            return
        try:
            super().handle()
        except (ssl.SSLError, ConnectionResetError, BrokenPipeError, TimeoutError):
            self.close_connection = True

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        # Security: never log Authorization tokens, arguments, or device data.
        return

    def send_json(self, status: int, obj: Any | None = None) -> None:
        body = json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8") if obj is not None else b""
        try:
            self.send_response(status)
            if obj is not None:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            if body:
                self.wfile.write(body)
        except (ssl.SSLError, ConnectionResetError, BrokenPipeError, TimeoutError):
            pass
        self.close_connection = True

    def send_error_json(self, status: int, code: str, message: str) -> None:
        self.send_json(status, {"ok": False, "code": code, "message": message})

    def rpc_result(self, req_id: str | int, result: dict[str, Any]) -> None:
        self.send_json(200, {"jsonrpc": "2.0", "id": req_id, "result": result})

    def rpc_error(self, req_id: str | int, code: int, message: str) -> None:
        self.send_json(200, {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}})

    def tool_ok(self, req_id: str | int, payload: dict[str, Any]) -> None:
        text = json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
        self.rpc_result(
            req_id,
            {
                "content": [{"type": "text", "text": text}],
                "structuredContent": payload,
                "isError": False,
            },
        )

    def tool_error(self, req_id: str | int, code: str, message: str) -> None:
        payload = {"ok": False, "code": code, "message": message}
        text = json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
        self.rpc_result(
            req_id,
            {
                "content": [{"type": "text", "text": text}],
                "structuredContent": payload,
                "isError": True,
            },
        )

    def check_security(self, *, require_bearer: bool = True) -> DeviceIdentity | None:
        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]
        if self.headers.get_all("Origin", []):
            self.send_error_json(403, "forbidden", "Origin header not allowed")
            return None

        identity = srv.get_identity()
        expected_host = identity.hostname if srv.server_port == 443 else f"{identity.hostname}:{srv.server_port}"
        hosts = self.headers.get_all("Host", [])
        if len(hosts) != 1 or hosts[0].lower() != expected_host.lower():
            self.send_error_json(403, "forbidden", "Host header mismatch")
            return None

        if not require_bearer:
            return identity

        auth_headers = self.headers.get_all("Authorization", [])
        expected_auth = "Bearer " + identity.token
        if len(auth_headers) != 1 or not hmac.compare_digest(auth_headers[0], expected_auth):
            self.send_error_json(401, "unauthorized", "missing or invalid Bearer token")
            return None
        return identity

    def do_GET(self) -> None:
        if self.path in ("/mcp", "/metalio/apps/upload", "/pair/request", "/pair/poll"):
            self.send_error_json(405, "method_not_allowed", "use POST")
        else:
            self.send_error_json(404, "not_found", "unknown endpoint")

    def do_POST(self) -> None:
        self.connection.settimeout(10)
        if self.path == "/mcp":
            self._handle_mcp()
        elif self.path == "/metalio/apps/upload":
            self._handle_binary_upload()
        elif self.path == "/pair/request":
            self._handle_pair_request()
        elif self.path == "/pair/poll":
            self._handle_pair_poll()
        else:
            self.send_error_json(404, "not_found", "unknown endpoint")

    def _parse_content_length(self, max_bytes: int, too_large_code: str = "app_too_large") -> int | None:
        if self.headers.get_all("Transfer-Encoding", []):
            self.send_error_json(400, "bad_request", "Transfer-Encoding not supported")
            return None
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or not lengths[0].isdigit():
            self.send_error_json(400, "bad_request", "missing or invalid Content-Length")
            return None
        size = int(lengths[0])
        if size <= 0:
            self.send_error_json(400, "bad_request", "Content-Length must be > 0")
            return None
        if size > max_bytes:
            self.send_error_json(413, too_large_code, f"body exceeds {max_bytes} bytes")
            return None
        return size

    def _handle_mcp(self) -> None:
        identity = self.check_security()
        if identity is None:
            return
        sess_headers = self.headers.get_all("Mcp-Session-Id", [])
        if sess_headers:
            if len(sess_headers) != 1 or not is_valid_mcp_session_id(sess_headers[0]):
                self.send_error_json(400, "bad_request", "invalid Mcp-Session-Id")
                return
        size = self._parse_content_length(MAX_MCP_BODY_BYTES, too_large_code="payload_too_large")
        if size is None:
            return
        try:
            raw = self.rfile.read(size)
        except TimeoutError:
            self.send_error_json(408, "bad_request", "request body timed out")
            return
        except (ssl.SSLError, ConnectionError):
            self.close_connection = True
            return
        if len(raw) != size:
            self.send_error_json(400, "bad_request", "incomplete request body")
            return
        try:
            message = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        except (ValueError, UnicodeDecodeError):
            self.send_error_json(400, "bad_request", "invalid JSON")
            return

        if not isinstance(message, dict) or message.get("jsonrpc") != "2.0" or not isinstance(message.get("method"), str):
            self.send_error_json(400, "bad_request", "invalid JSON-RPC 2.0 envelope")
            return

        method = message["method"]
        if "id" not in message:
            self.send_json(202, None)
            return

        req_id = message["id"]
        if isinstance(req_id, bool) or not isinstance(req_id, (str, int)):
            self.send_error_json(400, "bad_request", "invalid JSON-RPC id")
            return

        params = message.get("params", {})
        if not isinstance(params, dict):
            self.rpc_error(req_id, -32602, "params must be an object")
            return

        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]

        if method == "initialize":
            ver = params.get("protocolVersion")
            negotiated = ver if isinstance(ver, str) and ver in SUPPORTED_MCP_VERSIONS else DEFAULT_MCP_VERSION
            self.rpc_result(
                req_id,
                {
                    "protocolVersion": negotiated,
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {"name": "metalio-open-device", "version": srv.fw_version},
                },
            )
            return

        if method == "ping":
            self.rpc_result(req_id, {})
            return

        if method == "tools/list":
            self.rpc_result(req_id, {"tools": mcp_tools_list(with_skills=srv_skills_listed(self.server))})
            return

        if method == "tools/call":
            tool_name = params.get("name")
            tool_args = params.get("arguments", {})
            if not isinstance(tool_name, str) or not isinstance(tool_args, dict):
                self.rpc_error(req_id, -32602, "invalid tools/call parameters")
                return
            self._dispatch_tool(req_id, tool_name, tool_args, identity)
            return

        self.rpc_error(req_id, -32601, "method not found")

    def _dispatch_tool(
        self, req_id: str | int, name: str, args: dict[str, Any], identity: DeviceIdentity
    ) -> None:
        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]

        if name == "device.skills" and srv.skills is not None:
            if args:
                self.tool_error(req_id, "bad_request", "unexpected arguments")
                return
            self.tool_ok(req_id, {"v": 1, "skills": srv.skills})
            return

        if name == "device.meta":
            if args:
                self.tool_error(req_id, "bad_request", "unexpected arguments")
                return
            meta = {
                "v": 1,
                "device_id": identity.device_id,
                "title": srv.display_title,
                "chip": "esp32s31",
                "fw_version": srv.fw_version,
                "caps": ["mcp", "metalio_elf_app"],
                "logo": METALIO_VECTOR_LOGO,
            }
            self.tool_ok(req_id, meta)
            return

        if name == "metalio.storage":
            if args:
                self.tool_error(req_id, "bad_request", "unexpected arguments")
                return
            if not srv.sd_mounted:
                self.tool_ok(req_id, {"mounted": False, "totalBytes": 0, "freeBytes": 0})
                return
            srv.apps_root.mkdir(parents=True, exist_ok=True)
            st = os.statvfs(srv.apps_root)
            self.tool_ok(
                req_id,
                {
                    "mounted": True,
                    "totalBytes": st.f_blocks * st.f_frsize,
                    "freeBytes": st.f_bavail * st.f_frsize,
                },
            )
            return

        if name == "metalio.list_apps":
            if args:
                self.tool_error(req_id, "bad_request", "unexpected arguments")
                return
            apps: list[dict[str, Any]] = []
            if srv.sd_mounted and srv.apps_root.is_dir():
                for entry in sorted(srv.apps_root.iterdir(), key=lambda p: p.name):
                    if entry.name.startswith(".") or not entry.is_dir():
                        continue
                    elf_path = entry / f"{entry.name}.elf"
                    size = elf_path.stat().st_size if elf_path.is_file() else 0
                    item: dict[str, Any] = {"name": entry.name, "dir": True, "size": size}
                    manifest_path = entry / "manifest.json"
                    if manifest_path.is_file():
                        try:
                            m = json.loads(manifest_path.read_text(encoding="utf-8"))
                            if isinstance(m, dict):
                                if isinstance(m.get("appId"), str):
                                    item["appId"] = m["appId"]
                                if isinstance(m.get("version"), str):
                                    item["version"] = m["version"]
                        except (OSError, ValueError):
                            pass
                    apps.append(item)
            self.tool_ok(req_id, {"apps": apps})
            return

        if name == "metalio.install_app":
            self._tool_install_app(req_id, args)
            return

        if name == "metalio.remove_app":
            if set(args.keys()) - {"name"}:
                self.tool_error(req_id, "bad_request", "unexpected arguments")
                return
            app_name = args.get("name")
            if not is_valid_app_name(app_name):
                self.tool_error(req_id, "bad_request", "invalid app name")
                return
            if not srv.sd_mounted:
                self.tool_error(req_id, "storage_unmounted", "SD card not mounted")
                return
            if not srv.install_lock.acquire(blocking=False):
                self.tool_error(req_id, "app_install_busy", "another app operation is in progress")
                return
            try:
                target_dir = srv.apps_root / app_name
                if not target_dir.is_dir():
                    self.tool_error(req_id, "app_not_found", "app directory not found")
                    return
                deleted = sum(1 for _ in target_dir.rglob("*")) + 1
                shutil.rmtree(target_dir)
            except OSError as exc:
                self.tool_error(req_id, "storage_error", f"failed removing app: {exc}")
                return
            finally:
                srv.install_lock.release()
            self.tool_ok(req_id, {"ok": True, "name": app_name, "deleted": deleted})
            return

        self.tool_error(req_id, "unknown_tool", f"unknown tool: {name}")

    def _tool_install_app(self, req_id: str | int, args: dict[str, Any]) -> None:
        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]
        app_id = args.get("appId")
        app_name = args.get("name")
        name_en = args.get("nameEn")
        version = args.get("version")
        description = args.get("description", "")
        expected_sha = args.get("sha256")
        elf_b64 = args.get("elfBase64")
        icon_b64 = args.get("iconBase64")

        if not is_valid_app_id(app_id):
            self.tool_error(req_id, "bad_request", "invalid appId")
            return
        if not is_valid_app_name(app_name):
            self.tool_error(req_id, "bad_request", "invalid app name")
            return
        if not is_valid_version(version):
            self.tool_error(req_id, "bad_request", "invalid version")
            return
        if not is_valid_sha256_hex(expected_sha):
            self.tool_error(req_id, "bad_request", "invalid sha256")
            return
        if not isinstance(elf_b64, str) or not elf_b64:
            self.tool_error(req_id, "bad_request", "missing elfBase64")
            return
        if name_en is not None and (
            not isinstance(name_en, str) or len(name_en.encode("utf-8")) > MAX_APP_NAME_EN_BYTES
        ):
            self.tool_error(req_id, "bad_request", "invalid nameEn")
            return
        if not isinstance(description, str) or len(description.encode("utf-8")) > MAX_APP_DESC_BYTES:
            self.tool_error(req_id, "bad_request", "invalid description")
            return
        if icon_b64 is not None and not is_valid_icon_base64(icon_b64):
            self.tool_error(req_id, "bad_request", "invalid iconBase64")
            return
        if not srv.sd_mounted:
            self.tool_error(req_id, "storage_unmounted", "SD card not mounted")
            return

        try:
            elf_bytes = base64.b64decode(elf_b64, validate=True)
        except (ValueError, TypeError):
            self.tool_error(req_id, "bad_request", "invalid elfBase64 encoding")
            return

        if len(elf_bytes) == 0 or len(elf_bytes) > MAX_ELF_BYTES:
            self.tool_error(req_id, "app_too_large", "ELF binary exceeds 4 MiB limit")
            return
        if not is_valid_metalio_elf_header(elf_bytes, total_size=len(elf_bytes)):
            self.tool_error(req_id, "invalid_elf", "expected ELF32 LE ET_DYN EM_RISCV(243)")
            return

        actual_sha = hashlib.sha256(elf_bytes).hexdigest()
        if actual_sha != expected_sha:
            self.tool_error(req_id, "checksum_mismatch", "ELF SHA-256 mismatch")
            return

        if not srv.install_lock.acquire(blocking=False):
            self.tool_error(req_id, "app_install_busy", "another app install is in progress")
            return
        try:
            app_dir = srv.apps_root / app_name
            app_dir.mkdir(parents=True, exist_ok=True)
            write_file_atomic(app_dir / f"{app_name}.elf", elf_bytes)
            manifest = build_stock_manifest(
                app_id=app_id,
                name=app_name,
                name_en=name_en or app_name,
                version=version,
                description=description,
                sha256_hex=actual_sha,
                elf_bytes=len(elf_bytes),
                icon_b64=icon_b64,
            )
            manifest_bytes = json.dumps(manifest, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            write_file_atomic(app_dir / "manifest.json", manifest_bytes)
        except OSError as exc:
            self.tool_error(req_id, "storage_error", f"storage write failed: {exc}")
            return
        finally:
            srv.install_lock.release()

        self.tool_ok(
            req_id,
            {
                "ok": True,
                "appId": app_id,
                "name": app_name,
                "bytes": len(elf_bytes),
                "sha256": actual_sha,
            },
        )

    def _handle_binary_upload(self) -> None:
        if self.check_security() is None:
            return

        ctype = self.headers.get("Content-Type", "")
        if ctype.lower() != "application/octet-stream":
            self.send_error_json(400, "bad_request", "Content-Type must be application/octet-stream")
            return

        size = self._parse_content_length(MAX_ELF_BYTES, too_large_code="app_too_large")
        if size is None:
            return

        expected_sha = self.headers.get("X-PDSH-SHA256", "")
        app_id = self.headers.get("X-PDSH-App-Id", "")
        raw_name = self.headers.get("X-PDSH-App-Name")
        app_version = self.headers.get("X-PDSH-App-Version", "")

        if not is_valid_sha256_hex(expected_sha):
            self.send_error_json(400, "bad_request", "invalid or missing X-PDSH-SHA256")
            return
        if not is_valid_app_id(app_id):
            self.send_error_json(400, "bad_request", "invalid or missing X-PDSH-App-Id")
            return
        if raw_name is None:
            self.send_error_json(400, "bad_request", "missing X-PDSH-App-Name")
            return
        app_name = percent_decode_utf8(raw_name)
        if not is_valid_app_name(app_name):
            self.send_error_json(400, "bad_request", "invalid X-PDSH-App-Name")
            return
        if not is_valid_version(app_version):
            self.send_error_json(400, "bad_request", "invalid or missing X-PDSH-App-Version")
            return

        raw_name_en = self.headers.get("X-PDSH-App-Name-En")
        if raw_name_en is not None:
            app_name_en = percent_decode_utf8(raw_name_en)
            if app_name_en is None or len(app_name_en.encode("utf-8")) > MAX_APP_NAME_EN_BYTES:
                self.send_error_json(400, "bad_request", "invalid X-PDSH-App-Name-En")
                return
        else:
            app_name_en = app_name

        raw_desc = self.headers.get("X-PDSH-App-Desc")
        if raw_desc is not None:
            app_desc = percent_decode_utf8(raw_desc)
            if app_desc is None or len(app_desc.encode("utf-8")) > MAX_APP_DESC_BYTES:
                self.send_error_json(400, "bad_request", "invalid X-PDSH-App-Desc")
                return
        else:
            app_desc = ""

        icon_b64 = self.headers.get("X-PDSH-Icon-Base64")
        if icon_b64 is not None and not is_valid_icon_base64(icon_b64):
            self.send_error_json(400, "bad_request", "invalid X-PDSH-Icon-Base64")
            return

        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]
        if not srv.sd_mounted:
            self.send_error_json(503, "storage_unmounted", "SD card not mounted")
            return

        if not srv.install_lock.acquire(blocking=False):
            self.send_error_json(409, "app_install_busy", "another app install is in progress")
            return

        app_dir = srv.apps_root / app_name
        tmp_elf = app_dir / ".tmp.elf"
        final_elf = app_dir / f"{app_name}.elf"
        cleanup_failed = True
        try:
            app_dir.mkdir(parents=True, exist_ok=True)
            hasher = hashlib.sha256()
            header_buf = bytearray()
            hdr_checked = False
            remaining = size
            written = 0

            with open(tmp_elf, "wb") as fp:
                while remaining > 0:
                    try:
                        chunk = self.rfile.read(min(STREAM_CHUNK_BYTES, remaining))
                    except TimeoutError:
                        fp.close()
                        if tmp_elf.exists():
                            tmp_elf.unlink()
                        _try_rmdir_empty(app_dir)
                        self.send_error_json(408, "bad_request", "upload stream timed out")
                        return
                    except (ssl.SSLError, ConnectionError):
                        fp.close()
                        if tmp_elf.exists():
                            tmp_elf.unlink()
                        _try_rmdir_empty(app_dir)
                        self.close_connection = True
                        return
                    if not chunk:
                        fp.close()
                        if tmp_elf.exists():
                            tmp_elf.unlink()
                        _try_rmdir_empty(app_dir)
                        self.send_error_json(400, "bad_request", "upload stream interrupted")
                        return

                    if len(header_buf) < 52:
                        header_buf.extend(chunk[: 52 - len(header_buf)])
                        if len(header_buf) == 52:
                            hdr_checked = True
                            if not is_valid_metalio_elf_header(bytes(header_buf), total_size=size):
                                fp.close()
                                if tmp_elf.exists():
                                    tmp_elf.unlink()
                                _try_rmdir_empty(app_dir)
                                self.send_error_json(
                                    422,
                                    "invalid_elf",
                                    "expected ELF32 LE ET_DYN EM_RISCV(243)",
                                )
                                return

                    hasher.update(chunk)
                    fp.write(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)

                fp.flush()
                os.fsync(fp.fileno())

            if not hdr_checked:
                if tmp_elf.exists():
                    tmp_elf.unlink()
                _try_rmdir_empty(app_dir)
                self.send_error_json(422, "invalid_elf", "ELF binary shorter than 52-byte header")
                return

            actual_sha = hasher.hexdigest()
            if actual_sha != expected_sha:
                if tmp_elf.exists():
                    tmp_elf.unlink()
                _try_rmdir_empty(app_dir)
                self.send_error_json(422, "checksum_mismatch", "SHA-256 checksum mismatch")
                return

            os.replace(tmp_elf, final_elf)

            manifest = build_stock_manifest(
                app_id=app_id,
                name=app_name,
                name_en=app_name_en,
                version=app_version,
                description=app_desc,
                sha256_hex=actual_sha,
                elf_bytes=written,
                icon_b64=icon_b64,
            )
            manifest_bytes = json.dumps(manifest, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            write_file_atomic(app_dir / "manifest.json", manifest_bytes)
            cleanup_failed = False
        except OSError as exc:
            if tmp_elf.exists():
                tmp_elf.unlink()
            _try_rmdir_empty(app_dir)
            self.send_error_json(500, "storage_error", f"storage error: {exc}")
            return
        finally:
            if cleanup_failed:
                if tmp_elf.exists():
                    try:
                        tmp_elf.unlink()
                    except OSError:
                        pass
                _try_rmdir_empty(app_dir)
            srv.install_lock.release()

        self.send_json(
            200,
            {
                "ok": True,
                "appId": app_id,
                "name": app_name,
                "bytes": written,
                "sha256": actual_sha,
            },
        )

    def _read_pair_json(self) -> dict[str, Any] | None:
        ctype_raw = self.headers.get("Content-Type", "")
        media_type = ctype_raw.split(";", 1)[0].strip().lower()
        if media_type != "application/json":
            self.send_error_json(400, "bad_request", "Content-Type must be application/json")
            return None

        size = self._parse_content_length(MAX_PAIR_BODY_BYTES, too_large_code="payload_too_large")
        if size is None:
            return None
        try:
            raw = self.rfile.read(size)
        except TimeoutError:
            self.send_error_json(408, "bad_request", "request body timed out")
            return None
        except (ssl.SSLError, ConnectionError):
            self.close_connection = True
            return None
        if len(raw) != size:
            self.send_error_json(400, "bad_request", "incomplete request body")
            return None
        if b"\x00" in raw:
            self.send_error_json(400, "bad_request", "invalid JSON")
            return None
        try:
            parsed = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        except (ValueError, UnicodeDecodeError):
            self.send_error_json(400, "bad_request", "invalid JSON")
            return None
        if not isinstance(parsed, dict):
            self.send_error_json(400, "bad_request", "JSON object required")
            return None
        return parsed

    def _handle_pair_request(self) -> None:
        identity = self.check_security(require_bearer=False)
        if identity is None:
            return
        body = self._read_pair_json()
        if body is None:
            return

        version = body.get("v")
        if type(version) is not int or version != 1:
            self.send_error_json(400, "bad_request", "unsupported pairing protocol version")
            return
        if set(body.keys()) != {"v", "clientName", "pairSecret"}:
            self.send_error_json(400, "bad_request", "exactly v, clientName and pairSecret are required")
            return

        pair_secret = body.get("pairSecret")
        if not is_valid_pair_secret(pair_secret):
            self.send_error_json(400, "bad_request", "pairSecret must be 32 lowercase hex chars")
            return

        raw_name = body.get("clientName")
        if not isinstance(raw_name, str):
            self.send_error_json(400, "bad_request", "clientName must be a string")
            return
        client_name = sanitize_client_name(raw_name)
        source_ip = str(self.client_address[0])

        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]
        expired = False
        now = time.monotonic()
        ttl = srv.pair_ttl_seconds
        with srv._pair_lock:
            existing = srv._pair_session
            if existing is not None:
                if now >= existing.expires_at:
                    expired = True
                    srv._pair_session = None
                else:
                    self.send_error_json(409, "pair_busy", "another pairing request is active")
                    return
            session = PairSession(
                pair_secret=pair_secret,
                client_name=client_name,
                source_ip=source_ip,
                status="pending",
                expires_at=now + ttl,
            )
            srv._pair_session = session

        if expired and srv.on_pair_dismiss is not None:
            srv.on_pair_dismiss()
        if srv.on_pair_request is not None:
            srv.on_pair_request(
                {
                    "client_name": client_name,
                    "source_ip": source_ip,
                    "expires_sec": int(ttl),
                }
            )

        self.send_json(200, {"ok": True, "status": "pending", "expiresIn": int(ttl)})

    def _handle_pair_poll(self) -> None:
        if self.check_security(require_bearer=False) is None:
            return
        body = self._read_pair_json()
        if body is None:
            return

        if set(body.keys()) != {"v", "pairSecret"} or body.get("v") != 1 or type(body.get("v")) is not int:
            self.send_error_json(400, "bad_request", "exactly v=1 and pairSecret are required")
            return
        pair_secret = body.get("pairSecret")
        if not is_valid_pair_secret(pair_secret):
            self.send_error_json(400, "bad_request", "pairSecret must be 32 lowercase hex chars")
            return

        srv: MetalioHTTPSServer = self.server  # type: ignore[assignment]
        expired = False
        result_status = "expired"
        now = time.monotonic()
        with srv._pair_lock:
            session = srv._pair_session
            if session is None:
                self.send_error_json(404, "pair_not_found", "pairing session not found")
                return
            if now >= session.expires_at:
                expired = True
                srv._pair_session = None
                result_status = "expired"
            elif not hmac.compare_digest(pair_secret, session.pair_secret):
                # Unknown secret: the contract maps this to 404 pair_not_found.
                self.send_error_json(404, "pair_not_found", "pairing session not found")
                return
            else:
                result_status = session.status
                if result_status in ("approved", "denied"):
                    # Immediately delete the session so credentials are NEVER delivered twice.
                    srv._pair_session = None

        if expired and srv.on_pair_dismiss is not None:
            srv.on_pair_dismiss()

        if result_status == "approved":
            enrollment = json.loads(srv.enrollment_json())
            self.send_json(200, {"ok": True, "status": "approved", "enrollment": enrollment})
            return

        self.send_json(200, {"ok": True, "status": result_status})


def sni_guard(hostname: str):
    """Reject TLS handshakes whose SNI is absent or does not match `hostname`."""
    expected = hostname.lower()

    def _callback(_sock: ssl.SSLSocket, server_name: str | None, _ctx: ssl.SSLContext) -> int | None:
        if server_name is None or server_name.lower() != expected:
            return ssl.ALERT_DESCRIPTION_UNRECOGNIZED_NAME
        return None

    return _callback


def _build_ssl_context(identity: DeviceIdentity) -> ssl.SSLContext:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(str(identity.cert_path), str(identity.key_path))
    context.sni_callback = sni_guard(identity.hostname)
    return context


class MetalioHTTPSServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 64

    def __init__(
        self,
        listen: str,
        port: int,
        identity: DeviceIdentity,
        apps_root: Path,
        fw_version: str = "2.0.89",
        display_title: str = "Metalio E-Ink 4 Plus",
        sd_mounted: bool = True,
    ) -> None:
        self._identity_lock = threading.RLock()
        self.identity = identity
        self._ssl_context = _build_ssl_context(identity)
        self.apps_root = apps_root
        self.fw_version = fw_version
        self.display_title = display_title
        self.sd_mounted = sd_mounted
        # device-skills.md §5: `None` means the firmware has no skills and does not list the tool.
        self.skills: list[dict[str, Any]] | None = None
        self.install_lock = threading.Lock()
        self._pair_lock = threading.Lock()
        self._pair_session: PairSession | None = None
        self.pair_ttl_seconds: float = float(PAIR_TTL_SECONDS)
        self.on_pair_request: Callable[[dict[str, Any]], None] | None = None
        self.on_pair_dismiss: Callable[[], None] | None = None

        super().__init__((listen, port), MetalioRequestHandler)

    def get_request(self) -> tuple[Any, Any]:
        conn, addr = super().get_request()
        with self._identity_lock:
            ctx = self._ssl_context
        try:
            ssl_conn = ctx.wrap_socket(conn, server_side=True, do_handshake_on_connect=False)
        except Exception:
            conn.close()
            raise
        return ssl_conn, addr

    def get_identity(self) -> DeviceIdentity:
        with self._identity_lock:
            return self.identity

    def factory_reset_identity(self, state_dir: Path) -> DeviceIdentity:
        """Rotate device_id, ECDSA P-256 cert/pin, and Bearer token live on the running server."""
        dismissed = False
        with self._pair_lock:
            if self._pair_session is not None:
                dismissed = True
                self._pair_session = None
        if dismissed and self.on_pair_dismiss is not None:
            self.on_pair_dismiss()
        with self._identity_lock:
            hostname = self.identity.hostname
            new_id = load_or_create_identity(state_dir, hostname=hostname, factory_reset=True)
            new_ctx = _build_ssl_context(new_id)
            self.identity = new_id
            self._ssl_context = new_ctx
            return new_id

    def decide_pair(self, approved: bool) -> bool:
        """Record the user's on-device decision for the single active session (thread-safe)."""
        now = time.monotonic()
        with self._pair_lock:
            session = self._pair_session
            if session is None:
                return False
            if now >= session.expires_at:
                self._pair_session = None
                return False
            if session.status != "pending":
                return False
            session.status = "approved" if approved else "denied"
            return True

    def get_active_pair(self) -> PairSession | None:
        with self._pair_lock:
            return self._pair_session

    def enrollment_json(self) -> str:
        identity = self.get_identity()
        return format_enrollment_json(
            identity.hostname,
            self.server_port,
            identity.spki_pin,
            identity.token,
        )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hostname", help="Canonical mDNS hostname H (default: metalio-<random6>.local)")
    parser.add_argument("--port", type=int, default=8443, help="TLS listen port (default: 8443)")
    parser.add_argument("--listen", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--state-dir", help="Persistent identity directory (default: temp dir)")
    parser.add_argument("--apps-root", help="Directory simulating /sdcard/metalio/e-ink/apps (default: <state-dir>/apps)")
    parser.add_argument("--fw-version", default="2.0.89", help="Firmware version reported in device.meta")
    parser.add_argument("--title", default="Metalio E-Ink 4 Plus", help="Display title reported in device.meta")
    parser.add_argument("--factory-reset", action="store_true", help="Erase identity in --state-dir and regenerate")
    parser.add_argument(
        "--skills-dir",
        help="Directory of skill JSON files served via the optional `device.skills` MCP tool "
        "(spec/device/v1/device-skills.md §5); omitted = tool not listed",
    )
    parser.add_argument(
        "--publish-mdns",
        metavar="IP",
        help="Optional macOS `dns-sd -P` LAN IP to advertise `_pdsh-mcp._tcp` for real phone E2E testing",
    )
    args = parser.parse_args()

    temp_root: tempfile.TemporaryDirectory[str] | None = None
    if args.state_dir:
        state_dir = Path(args.state_dir)
    else:
        temp_root = tempfile.TemporaryDirectory(prefix="metalio-sim-")
        state_dir = Path(temp_root.name)

    apps_root = Path(args.apps_root) if args.apps_root else (state_dir / "apps")
    apps_root.mkdir(parents=True, exist_ok=True)

    identity = load_or_create_identity(state_dir, hostname=args.hostname, factory_reset=args.factory_reset)
    server = MetalioHTTPSServer(
        listen=args.listen,
        port=args.port,
        identity=identity,
        apps_root=apps_root,
        fw_version=args.fw_version,
        display_title=args.title,
    )
    if args.skills_dir:
        server.skills = load_skills_dir(Path(args.skills_dir))

    mdns_proc: subprocess.Popen[str] | None = None
    if args.publish_mdns:
        mdns_proc = subprocess.Popen(
            [
                "dns-sd",
                "-P",
                args.title,
                "_pdsh-mcp._tcp",
                "local.",
                str(server.server_port),
                identity.hostname,
                args.publish_mdns,
                "profile=pdsh-mcp-1",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            text=True,
        )

    def _stop(_sig: int, _frame: Any) -> None:
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, _stop)

    print(f"Metalio open-device-v1 HTTPS simulator listening on {args.listen}:{server.server_port}", flush=True)
    print(f"  device_id : {identity.device_id}", flush=True)
    print(f"  hostname  : {identity.hostname}", flush=True)
    print(f"  spki_pin  : {identity.spki_pin}", flush=True)
    print(f"  apps_root : {apps_root}", flush=True)
    print("  enroll JSON (paste into PhoneDSH or render as QR code):", flush=True)
    print(server.enrollment_json(), flush=True)

    try:
        server.serve_forever()
    except (KeyboardInterrupt, SystemExit):
        pass
    finally:
        if mdns_proc is not None and mdns_proc.poll() is None:
            mdns_proc.terminate()
            mdns_proc.wait(timeout=3)
        server.server_close()
        if temp_root is not None:
            temp_root.cleanup()


if __name__ == "__main__":
    main()
