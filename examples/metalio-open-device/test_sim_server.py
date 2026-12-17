# SPDX-License-Identifier: MIT
"""Unit and loopback TLS integration tests for Metalio open-device-v1 sim_server."""

from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import re
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from urllib.parse import quote

import sim_server


def make_valid_metalio_elf(extra_bytes: int = 2048) -> bytes:
    """Build a valid ELF32 little-endian ET_DYN EM_RISCV (243) binary fixture."""
    e_ident = bytes([0x7F, ord("E"), ord("L"), ord("F"), 1, 1, 1, 0]) + b"\x00" * 8
    # e_type=3 (ET_DYN), e_machine=243 (EM_RISCV), e_version=1, e_entry=0, e_phoff=0,
    # e_shoff=0, e_flags=0x2 (EF_RISCV_FLOAT_ABI_SINGLE), e_ehsize=52, ...
    header = e_ident + struct.pack(
        "<HHIIIIIHHHHHH",
        3,    # e_type: ET_DYN
        243,  # e_machine: EM_RISCV
        1,    # e_version
        0,    # e_entry
        0,    # e_phoff
        0,    # e_shoff
        0x2,  # e_flags (ilp32f)
        52,   # e_ehsize
        32,   # e_phentsize
        0,    # e_phnum
        40,   # e_shentsize
        0,    # e_shnum
        0,    # e_shstrndx
    )
    assert len(header) == 52
    return header + (b"\x13\x00\x00\x00" * (extra_bytes // 4))  # RISC-V NOPs


def make_valid_xzic_b64() -> str:
    """Build a valid 2064-byte XZIC v1 (128x128 1-bit) icon and return its 2752-char base64."""
    header = b"XZIC" + struct.pack("<HHHHI", 1, 128, 128, 1, 2048)
    raw = header + (b"\xAA" * 2048)
    assert len(raw) == 2064
    b64 = base64.b64encode(raw).decode("ascii")
    assert len(b64) == 2752
    return b64


def openssl_spki_pin(cert_path: Path) -> str:
    """Compute RFC 7469 SPKI SHA-256 pin independently using OpenSSL CLI."""
    pub = subprocess.run(
        ["openssl", "x509", "-in", str(cert_path), "-pubkey", "-noout"],
        capture_output=True,
        check=True,
    )
    der = subprocess.run(
        ["openssl", "pkey", "-pubin", "-outform", "DER"],
        input=pub.stdout,
        capture_output=True,
        check=True,
    )
    return "sha256/" + base64.b64encode(hashlib.sha256(der.stdout).digest()).decode("ascii")


class PinnedHTTPSConnection(http.client.HTTPSConnection):
    """HTTPS client connecting to 127.0.0.1 while sending custom SNI & verifying leaf SPKI pin."""

    def __init__(self, port: int, sni_hostname: str | None, expected_pin: str | None = None):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        super().__init__("127.0.0.1", port, timeout=5, context=ctx)
        self._sni = sni_hostname
        self._expected_pin = expected_pin

    def connect(self) -> None:
        raw_sock = socket.create_connection((self.host, self.port), self.timeout)
        self.sock = self._context.wrap_socket(raw_sock, server_hostname=self._sni)
        if self._expected_pin is not None:
            der_cert = self.sock.getpeercert(binary_form=True)
            assert der_cert is not None
            pem_cert = ssl.DER_cert_to_PEM_cert(der_cert).encode("ascii")
            actual_pin = sim_server.compute_spki_pin_from_cert_pem(pem_cert)
            if actual_pin != self._expected_pin:
                self.sock.close()
                raise ssl.SSLError(f"tls_pin_mismatch: {actual_pin} != {self._expected_pin}")


class MetalioOpenDeviceSimTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory(prefix="metalio-test-")
        self.state_dir = Path(self.tmpdir.name) / "state"
        self.apps_root = Path(self.tmpdir.name) / "apps"
        self.apps_root.mkdir(parents=True, exist_ok=True)
        self.hostname = "metalio-a1b2c3.local"

        self.identity = sim_server.load_or_create_identity(self.state_dir, hostname=self.hostname)
        self.server = sim_server.MetalioHTTPSServer(
            listen="127.0.0.1",
            port=0,
            identity=self.identity,
            apps_root=self.apps_root,
            fw_version="2.0.89",
            display_title="Metalio E-Ink 4 Plus",
        )
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=3)
        self.tmpdir.cleanup()

    def _host_header(self) -> str:
        return f"{self.hostname}:{self.port}"

    def _request(
        self,
        method: str,
        path: str,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
        *,
        host: str | None = None,
        token: str | None = None,
        sni: str | None = None,
    ) -> tuple[int, bytes]:
        conn = PinnedHTTPSConnection(
            self.port,
            sni_hostname=self.hostname if sni is None else sni,
            expected_pin=self.identity.spki_pin,
        )
        req_headers = {
            "Host": self._host_header() if host is None else host,
            "Authorization": f"Bearer {self.identity.token if token is None else token}",
        }
        if headers:
            req_headers.update(headers)
        try:
            conn.request(method, path, body=body, headers=req_headers)
            resp = conn.getresponse()
            return resp.status, resp.read()
        finally:
            conn.close()

    def _mcp(self, method: str, params: dict | None = None, req_id: int | str | None = 1) -> tuple[int, dict | None]:
        envelope: dict = {"jsonrpc": "2.0", "method": method}
        if req_id is not None:
            envelope["id"] = req_id
        if params is not None:
            envelope["params"] = params
        raw = json.dumps(envelope, separators=(",", ":")).encode("utf-8")
        status, body = self._request(
            "POST",
            "/mcp",
            body=raw,
            headers={"Content-Type": "application/json"},
        )
        return status, (json.loads(body.decode("utf-8")) if body else None)

    def _mcp_tool(self, name: str, arguments: dict | None = None) -> tuple[dict, bool]:
        status, rpc = self._mcp("tools/call", {"name": name, "arguments": arguments or {}}, req_id=42)
        self.assertEqual(status, 200)
        assert rpc is not None
        self.assertIn("result", rpc)
        result = rpc["result"]
        self.assertEqual(len(result["content"]), 1)
        self.assertEqual(result["content"][0]["type"], "text")
        parsed = json.loads(result["content"][0]["text"])
        return parsed, bool(result.get("isError", False))

    # ---------------- 1. Identity, X.509 cert & OpenSSL SPKI pin agreement ----------------

    def test_spki_pin_matches_openssl_and_cert_extensions(self) -> None:
        expected_openssl_pin = openssl_spki_pin(self.identity.cert_path)
        self.assertEqual(self.identity.spki_pin, expected_openssl_pin)
        self.assertRegex(self.identity.spki_pin, r"^sha256/[A-Za-z0-9+/]{43}=$")

        cert_text = subprocess.run(
            ["openssl", "x509", "-in", str(self.identity.cert_path), "-noout", "-text"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        self.assertIn("CA:FALSE", cert_text)
        self.assertIn("TLS Web Server Authentication", cert_text)
        self.assertIn(f"DNS:{self.hostname}", cert_text)
        self.assertIn("prime256v1", cert_text)

        # Enrollment JSON complies with pdsh-enroll-v1 (<= 512 B)
        enroll_raw = self.server.enrollment_json()
        self.assertLessEqual(len(enroll_raw.encode("utf-8")), 512)
        enroll = json.loads(enroll_raw)
        self.assertEqual(enroll["v"], 1)
        self.assertEqual(enroll["url"], f"https://{self.hostname}:{self.port}/mcp")
        self.assertEqual(enroll["pins"], [expected_openssl_pin])
        self.assertTrue(sim_server.is_valid_token(enroll["token"]))

        # Port 443 omits :443 in canonical enrollment URL
        enroll_443 = json.loads(
            sim_server.format_enrollment_json(self.hostname, 443, self.identity.spki_pin, self.identity.token)
        )
        self.assertEqual(enroll_443["url"], f"https://{self.hostname}/mcp")

    def test_identity_persistence_and_factory_reset(self) -> None:
        reloaded = sim_server.load_or_create_identity(self.state_dir, hostname=self.hostname)
        self.assertEqual(reloaded.device_id, self.identity.device_id)
        self.assertEqual(reloaded.spki_pin, self.identity.spki_pin)
        self.assertEqual(reloaded.token, self.identity.token)

        reset = sim_server.load_or_create_identity(self.state_dir, hostname=self.hostname, factory_reset=True)
        self.assertNotEqual(reset.device_id, self.identity.device_id)
        self.assertNotEqual(reset.spki_pin, self.identity.spki_pin)
        self.assertNotEqual(reset.token, self.identity.token)
        self.assertEqual(reset.hostname, self.hostname)

    # ---------------- 2. TLS SNI, Host header, Origin & Bearer auth enforcement ----------------

    def test_sni_host_origin_and_bearer_auth_rejections(self) -> None:
        # Wrong SNI fails TLS handshake
        with self.assertRaises(ssl.SSLError):
            self._request("POST", "/mcp", body=b"{}", sni="wrong-host.local")

        # Missing/wrong Host -> 403
        status, body = self._request("POST", "/mcp", body=b"{}", host=f"evil.local:{self.port}")
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        # Origin header present -> 403
        status, body = self._request(
            "POST",
            "/mcp",
            body=b"{}",
            headers={"Origin": "https://evil.example"},
        )
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        # Invalid Bearer token -> 401 on both /mcp and /metalio/apps/upload
        status, body = self._request("POST", "/mcp", body=b"{}", token="wrong-token-0000000000000000000000000000")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["code"], "unauthorized")

        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=b"abc",
            token="wrong-token-0000000000000000000000000000",
        )
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["code"], "unauthorized")

        # GET on POST-only routes -> 405
        status, _ = self._request("GET", "/mcp")
        self.assertEqual(status, 405)

    # ---------------- 3. MCP initialize / tools/list / device.meta / storage / apps ----------------

    def test_mcp_full_lifecycle(self) -> None:
        # initialize
        status, init_resp = self._mcp("initialize", {"protocolVersion": "2025-06-18"}, req_id=1)
        self.assertEqual(status, 200)
        assert init_resp is not None
        self.assertEqual(init_resp["result"]["protocolVersion"], "2025-06-18")
        self.assertEqual(init_resp["result"]["serverInfo"]["name"], "metalio-open-device")

        # notifications/initialized (no id) -> 202 empty body
        status, notif_resp = self._mcp("notifications/initialized", {}, req_id=None)
        self.assertEqual(status, 202)
        self.assertIsNone(notif_resp)

        # tools/list
        status, list_resp = self._mcp("tools/list", {}, req_id=2)
        self.assertEqual(status, 200)
        assert list_resp is not None
        tool_names = [t["name"] for t in list_resp["result"]["tools"]]
        self.assertEqual(
            tool_names,
            ["device.meta", "metalio.storage", "metalio.list_apps", "metalio.install_app", "metalio.remove_app"],
        )

        # device.meta
        meta, is_err = self._mcp_tool("device.meta")
        self.assertFalse(is_err)
        self.assertEqual(meta["v"], 1)
        self.assertEqual(meta["device_id"], self.identity.device_id)
        self.assertEqual(meta["title"], "Metalio E-Ink 4 Plus")
        self.assertEqual(meta["chip"], "esp32s31")
        self.assertEqual(meta["fw_version"], "2.0.89")
        self.assertEqual(meta["caps"], ["mcp", "metalio_elf_app"])
        logo_bytes = json.dumps(meta["logo"], separators=(",", ":")).encode("utf-8")
        self.assertLessEqual(len(logo_bytes), 2048)
        self.assertEqual(meta["logo"]["type"], "vector")
        for path_obj in meta["logo"]["paths"]:
            # open-device.md §4.3 forbids A/a arc commands
            self.assertNotRegex(path_obj["d"], r"[Aa]")

        # metalio.storage
        storage, is_err = self._mcp_tool("metalio.storage")
        self.assertFalse(is_err)
        self.assertTrue(storage["mounted"])
        self.assertGreater(storage["totalBytes"], 0)
        self.assertGreaterEqual(storage["freeBytes"], 0)

        # metalio.list_apps (initially empty)
        listed, is_err = self._mcp_tool("metalio.list_apps")
        self.assertFalse(is_err)
        self.assertEqual(listed, {"apps": []})

        # metalio.install_app
        elf = make_valid_metalio_elf(1024)
        elf_sha = hashlib.sha256(elf).hexdigest()
        icon_b64 = make_valid_xzic_b64()
        installed, is_err = self._mcp_tool(
            "metalio.install_app",
            {
                "appId": "mcp_demo",
                "name": "McpDemo",
                "nameEn": "MCP Demo",
                "version": "1.2.3",
                "description": "Installed via MCP",
                "sha256": elf_sha,
                "elfBase64": base64.b64encode(elf).decode("ascii"),
                "iconBase64": icon_b64,
            },
        )
        self.assertFalse(is_err)
        self.assertEqual(
            installed,
            {"ok": True, "appId": "mcp_demo", "name": "McpDemo", "bytes": len(elf), "sha256": elf_sha},
        )
        self.assertEqual((self.apps_root / "McpDemo" / "McpDemo.elf").read_bytes(), elf)
        manifest = json.loads((self.apps_root / "McpDemo" / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["appId"], "mcp_demo")
        self.assertEqual(manifest["version"], "1.2.3")
        self.assertEqual(manifest["target"], "esp32s31")
        self.assertEqual(manifest["abiVersion"], 1)
        self.assertEqual(manifest["icon"], icon_b64)

        # metalio.list_apps sees installed app
        listed, is_err = self._mcp_tool("metalio.list_apps")
        self.assertFalse(is_err)
        self.assertEqual(
            listed["apps"],
            [{"name": "McpDemo", "dir": True, "size": len(elf), "appId": "mcp_demo", "version": "1.2.3"}],
        )

        # Unsafe path traversal rejected
        bad_rm, is_err = self._mcp_tool("metalio.remove_app", {"name": "../state"})
        self.assertTrue(is_err)
        self.assertEqual(bad_rm["code"], "bad_request")

        # metalio.remove_app succeeds
        rm_res, is_err = self._mcp_tool("metalio.remove_app", {"name": "McpDemo"})
        self.assertFalse(is_err)
        self.assertTrue(rm_res["ok"])
        self.assertEqual(rm_res["name"], "McpDemo")
        self.assertGreaterEqual(rm_res["deleted"], 3)
        self.assertFalse((self.apps_root / "McpDemo").exists())

        # Removing again fails with app_not_found
        rm_again, is_err = self._mcp_tool("metalio.remove_app", {"name": "McpDemo"})
        self.assertTrue(is_err)
        self.assertEqual(rm_again["code"], "app_not_found")

    # ---------------- 4. Streaming POST /metalio/apps/upload ----------------

    def test_device_skills_listed_only_when_configured_and_parse_on_phone_model(self) -> None:
        # No skills configured: the optional tool is absent (device-skills.md §5).
        _, list_resp = self._mcp("tools/list", {}, req_id=2)
        assert list_resp is not None
        self.assertNotIn("device.skills", [t["name"] for t in list_resp["result"]["tools"]])

        repo = Path(__file__).resolve().parents[2]
        builtin = json.loads((repo / "spec/device/v1/skills/eink-app-design.json").read_text(encoding="utf-8"))
        newer = dict(builtin, version="1.2.0", title="设备版墨水屏美学")
        other = dict(builtin, id="tv-layout", targets=["android-tv"])
        self.server.skills = [newer, other]

        _, list_resp = self._mcp("tools/list", {}, req_id=3)
        assert list_resp is not None
        self.assertEqual([t["name"] for t in list_resp["result"]["tools"]][-1], "device.skills")
        result, is_err = self._mcp_tool("device.skills")
        self.assertFalse(is_err)
        self.assertEqual(result["v"], 1)

        sys.path.insert(0, str(repo / "spec/device/v1/tools"))
        import device_skills_ref as ref  # noqa: PLC0415

        device = ref.parse_device_response(result, "metalio-eink4")
        self.assertEqual([(s["id"], s["version"]) for s in device], [("eink-app-design", "1.2.0")])
        resolved = ref.resolve([ref.parse_skill(builtin)], device, "metalio-eink4")
        self.assertEqual([(s["id"], s["version"], s["source"]) for s in resolved],
                         [("eink-app-design", "1.2.0", "device")])

    def test_binary_upload_success_and_manifest_verification(self) -> None:
        elf = make_valid_metalio_elf(8192)
        elf_sha = hashlib.sha256(elf).hexdigest()
        icon_b64 = make_valid_xzic_b64()
        app_name = "计数器"

        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=elf,
            headers={
                "Content-Type": "application/octet-stream",
                "X-PDSH-SHA256": elf_sha,
                "X-PDSH-App-Id": "eink_counter",
                "X-PDSH-App-Name": quote(app_name, safe=""),
                "X-PDSH-App-Name-En": quote("E-Ink Counter", safe=""),
                "X-PDSH-App-Version": "1.0.0",
                "X-PDSH-App-Desc": quote("简单的墨水屏计数器", safe=""),
                "X-PDSH-Icon-Base64": icon_b64,
            },
        )
        self.assertEqual(status, 200, body)
        resp = json.loads(body.decode("utf-8"))
        self.assertEqual(
            resp,
            {"ok": True, "appId": "eink_counter", "name": app_name, "bytes": len(elf), "sha256": elf_sha},
        )

        app_dir = self.apps_root / app_name
        self.assertTrue((app_dir / f"{app_name}.elf").is_file())
        self.assertEqual((app_dir / f"{app_name}.elf").read_bytes(), elf)
        self.assertFalse((app_dir / ".tmp.elf").exists())

        manifest = json.loads((app_dir / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["id"], elf_sha[:32])
        self.assertEqual(manifest["appId"], "eink_counter")
        self.assertEqual(manifest["installedName"], app_name)
        self.assertEqual(manifest["name"], app_name)
        self.assertEqual(manifest["nameEn"], "E-Ink Counter")
        self.assertEqual(manifest["description"], "简单的墨水屏计数器")
        self.assertEqual(manifest["version"], "1.0.0")
        self.assertEqual(manifest["sha256"], elf_sha)
        self.assertEqual(manifest["target"], "esp32s31")
        self.assertEqual(manifest["abiVersion"], 1)
        self.assertEqual(manifest["size"], len(elf))
        self.assertEqual(manifest["icon"], icon_b64)

    def test_binary_upload_error_paths(self) -> None:
        elf = make_valid_metalio_elf(512)
        valid_sha = hashlib.sha256(elf).hexdigest()
        base_headers = {
            "Content-Type": "application/octet-stream",
            "X-PDSH-SHA256": valid_sha,
            "X-PDSH-App-Id": "err_test",
            "X-PDSH-App-Name": "ErrTest",
            "X-PDSH-App-Version": "0.1.0",
        }

        # 1. Checksum mismatch -> 422 checksum_mismatch, no leftover .tmp.elf
        bad_sha_headers = dict(base_headers, **{"X-PDSH-SHA256": "0" * 64})
        status, body = self._request("POST", "/metalio/apps/upload", body=elf, headers=bad_sha_headers)
        self.assertEqual(status, 422)
        self.assertEqual(json.loads(body)["code"], "checksum_mismatch")
        self.assertFalse((self.apps_root / "ErrTest" / ".tmp.elf").exists())
        self.assertFalse((self.apps_root / "ErrTest" / "ErrTest.elf").exists())

        # 2. Invalid ELF header (wrong machine / non-ELF) -> 422 invalid_elf
        bad_elf = b"NOT_AN_ELF_FILE" + b"\x00" * 100
        bad_elf_headers = dict(base_headers, **{"X-PDSH-SHA256": hashlib.sha256(bad_elf).hexdigest()})
        status, body = self._request("POST", "/metalio/apps/upload", body=bad_elf, headers=bad_elf_headers)
        self.assertEqual(status, 422)
        self.assertEqual(json.loads(body)["code"], "invalid_elf")
        self.assertFalse((self.apps_root / "ErrTest" / ".tmp.elf").exists())

        # 3. Wrong ELF e_machine (e.g. x86 = 3 instead of EM_RISCV = 243) -> 422 invalid_elf
        x86_elf = bytearray(elf)
        struct.pack_into("<H", x86_elf, 18, 3)
        x86_bytes = bytes(x86_elf)
        x86_headers = dict(base_headers, **{"X-PDSH-SHA256": hashlib.sha256(x86_bytes).hexdigest()})
        status, body = self._request("POST", "/metalio/apps/upload", body=x86_bytes, headers=x86_headers)
        self.assertEqual(status, 422)
        self.assertEqual(json.loads(body)["code"], "invalid_elf")

        # 4. Concurrent install mutex held -> 409 app_install_busy
        self.assertTrue(self.server.install_lock.acquire(blocking=False))
        try:
            status, body = self._request("POST", "/metalio/apps/upload", body=elf, headers=base_headers)
            self.assertEqual(status, 409)
            self.assertEqual(json.loads(body)["code"], "app_install_busy")
        finally:
            self.server.install_lock.release()

        # 5. SD unmounted -> 503 storage_unmounted
        self.server.sd_mounted = False
        try:
            status, body = self._request("POST", "/metalio/apps/upload", body=elf, headers=base_headers)
            self.assertEqual(status, 503)
            self.assertEqual(json.loads(body)["code"], "storage_unmounted")
        finally:
            self.server.sd_mounted = True

        # 6. Short ELF (< 52 bytes) -> 422 invalid_elf
        short_elf = b"\x7fELF\x01\x01\x01\x00"
        short_headers = dict(base_headers, **{"X-PDSH-SHA256": hashlib.sha256(short_elf).hexdigest()})
        status, body = self._request("POST", "/metalio/apps/upload", body=short_elf, headers=short_headers)
        self.assertEqual(status, 422)
        self.assertEqual(json.loads(body)["code"], "invalid_elf")

        # 7. Wrong Content-Type & unsafe path name -> 400 bad_request
        wrong_ct = dict(base_headers, **{"Content-Type": "application/json"})
        status, body = self._request("POST", "/metalio/apps/upload", body=elf, headers=wrong_ct)
        self.assertEqual(status, 400)
        self.assertEqual(json.loads(body)["code"], "bad_request")

        bad_name = dict(base_headers, **{"X-PDSH-App-Name": quote("../escape", safe="")})
        status, body = self._request("POST", "/metalio/apps/upload", body=elf, headers=bad_name)
        self.assertEqual(status, 400)
        self.assertEqual(json.loads(body)["code"], "bad_request")

        # 8. Oversized Content-Length (> 4 MiB) -> 413 app_too_large (rejected before body read)
        conn = PinnedHTTPSConnection(self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin)
        try:
            conn.putrequest("POST", "/metalio/apps/upload", skip_host=True)
            conn.putheader("Host", self._host_header())
            conn.putheader("Authorization", f"Bearer {self.identity.token}")
            conn.putheader("Content-Type", "application/octet-stream")
            conn.putheader("Content-Length", str(sim_server.MAX_ELF_BYTES + 1))
            conn.putheader("X-PDSH-SHA256", valid_sha)
            conn.putheader("X-PDSH-App-Id", "too_big")
            conn.putheader("X-PDSH-App-Name", "TooBig")
            conn.putheader("X-PDSH-App-Version", "1.0.0")
            conn.endheaders()
            resp = conn.getresponse()
            self.assertEqual(resp.status, 413)
            self.assertEqual(json.loads(resp.read())["code"], "app_too_large")
        finally:
            conn.close()

        # 9. Client fail-closed pin check rejects wrong pin before sending request
        wrong_pin = "sha256/" + base64.b64encode(b"\x00" * 32).decode("ascii")
        bad_conn = PinnedHTTPSConnection(self.port, sni_hostname=self.hostname, expected_pin=wrong_pin)
        with self.assertRaises(ssl.SSLError):
            bad_conn.connect()

    # ---------------- 5. Round 2 Stress & Fault-Injection Tests ----------------

    def test_concurrent_uploads_race_returns_409_without_corruption(self) -> None:
        elf_a = make_valid_metalio_elf(16384)
        sha_a = hashlib.sha256(elf_a).hexdigest()
        elf_b = make_valid_metalio_elf(8192)
        sha_b = hashlib.sha256(elf_b).hexdigest()

        t1_holding = threading.Event()
        t2_done = threading.Event()
        results: dict[str, tuple[int, dict]] = {}

        def uploader_a() -> None:
            conn = PinnedHTTPSConnection(
                self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
            )
            try:
                conn.putrequest("POST", "/metalio/apps/upload", skip_host=True)
                conn.putheader("Host", self._host_header())
                conn.putheader("Authorization", f"Bearer {self.identity.token}")
                conn.putheader("Content-Type", "application/octet-stream")
                conn.putheader("Content-Length", str(len(elf_a)))
                conn.putheader("X-PDSH-SHA256", sha_a)
                conn.putheader("X-PDSH-App-Id", "race_app_a")
                conn.putheader("X-PDSH-App-Name", "RaceAppA")
                conn.putheader("X-PDSH-App-Version", "1.0.0")
                conn.endheaders()
                # Stream first chunk so server acquires install_lock and waits for remaining bytes.
                conn.send(elf_a[:512])
                deadline = time.monotonic() + 3.0
                while not self.server.install_lock.locked() and time.monotonic() < deadline:
                    time.sleep(0.005)
                t1_holding.set()
                t2_done.wait(timeout=5.0)
                conn.send(elf_a[512:])
                resp = conn.getresponse()
                results["a"] = (resp.status, json.loads(resp.read().decode("utf-8")))
            finally:
                conn.close()

        def uploader_b() -> None:
            self.assertTrue(t1_holding.wait(timeout=3.0))
            status, body = self._request(
                "POST",
                "/metalio/apps/upload",
                body=elf_b,
                headers={
                    "Content-Type": "application/octet-stream",
                    "X-PDSH-SHA256": sha_b,
                    "X-PDSH-App-Id": "race_app_b",
                    "X-PDSH-App-Name": "RaceAppB",
                    "X-PDSH-App-Version": "1.0.0",
                },
            )
            results["b"] = (status, json.loads(body.decode("utf-8")))
            t2_done.set()

        th_a = threading.Thread(target=uploader_a)
        th_b = threading.Thread(target=uploader_b)
        th_a.start()
        th_b.start()
        th_a.join(timeout=10)
        th_b.join(timeout=10)

        self.assertEqual(results["a"][0], 200, results["a"])
        self.assertEqual(results["b"][0], 409, results["b"])
        self.assertEqual(results["b"][1]["code"], "app_install_busy")

        app_a_dir = self.apps_root / "RaceAppA"
        self.assertEqual((app_a_dir / "RaceAppA.elf").read_bytes(), elf_a)
        self.assertFalse((app_a_dir / ".tmp.elf").exists())
        manifest_a = json.loads((app_a_dir / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest_a["sha256"], sha_a)
        self.assertFalse((self.apps_root / "RaceAppB").exists())

    def test_aborted_mid_stream_upload_cleans_up_and_recovers(self) -> None:
        # Pre-install an existing app to verify failed upgrade leaves it uncorrupted.
        keep_elf = make_valid_metalio_elf(2048)
        keep_sha = hashlib.sha256(keep_elf).hexdigest()
        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=keep_elf,
            headers={
                "Content-Type": "application/octet-stream",
                "X-PDSH-SHA256": keep_sha,
                "X-PDSH-App-Id": "keep_me",
                "X-PDSH-App-Name": "KeepMe",
                "X-PDSH-App-Version": "1.0.0",
            },
        )
        self.assertEqual(status, 200, body)

        # Abort mid-stream on brand-new app: send half of Content-Length and abruptly close TCP.
        full_elf = make_valid_metalio_elf(32768)
        full_sha = hashlib.sha256(full_elf).hexdigest()
        conn = PinnedHTTPSConnection(
            self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
        )
        conn.putrequest("POST", "/metalio/apps/upload", skip_host=True)
        conn.putheader("Host", self._host_header())
        conn.putheader("Authorization", f"Bearer {self.identity.token}")
        conn.putheader("Content-Type", "application/octet-stream")
        conn.putheader("Content-Length", str(len(full_elf)))
        conn.putheader("X-PDSH-SHA256", full_sha)
        conn.putheader("X-PDSH-App-Id", "aborted_app")
        conn.putheader("X-PDSH-App-Name", "AbortedApp")
        conn.putheader("X-PDSH-App-Version", "1.0.0")
        conn.endheaders()
        conn.send(full_elf[: len(full_elf) // 2])
        deadline = time.monotonic() + 3.0
        while not self.server.install_lock.locked() and time.monotonic() < deadline:
            time.sleep(0.005)
        conn.close()

        # Server must release install_lock, unlink .tmp.elf, and prune empty ghost folder.
        deadline = time.monotonic() + 3.0
        while self.server.install_lock.locked() and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertFalse(self.server.install_lock.locked())
        self.assertFalse((self.apps_root / "AbortedApp" / ".tmp.elf").exists())
        self.assertFalse((self.apps_root / "AbortedApp").exists())

        # Abort mid-stream while upgrading KeepMe: existing KeepMe.elf & manifest stay intact.
        conn2 = PinnedHTTPSConnection(
            self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
        )
        conn2.putrequest("POST", "/metalio/apps/upload", skip_host=True)
        conn2.putheader("Host", self._host_header())
        conn2.putheader("Authorization", f"Bearer {self.identity.token}")
        conn2.putheader("Content-Type", "application/octet-stream")
        conn2.putheader("Content-Length", str(len(full_elf)))
        conn2.putheader("X-PDSH-SHA256", full_sha)
        conn2.putheader("X-PDSH-App-Id", "keep_me")
        conn2.putheader("X-PDSH-App-Name", "KeepMe")
        conn2.putheader("X-PDSH-App-Version", "2.0.0")
        conn2.endheaders()
        conn2.send(full_elf[: len(full_elf) // 2])
        deadline = time.monotonic() + 3.0
        while not self.server.install_lock.locked() and time.monotonic() < deadline:
            time.sleep(0.005)
        conn2.close()

        deadline = time.monotonic() + 3.0
        while self.server.install_lock.locked() and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertFalse(self.server.install_lock.locked())
        self.assertFalse((self.apps_root / "KeepMe" / ".tmp.elf").exists())
        self.assertEqual((self.apps_root / "KeepMe" / "KeepMe.elf").read_bytes(), keep_elf)

        # Next valid upload immediately succeeds!
        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=full_elf,
            headers={
                "Content-Type": "application/octet-stream",
                "X-PDSH-SHA256": full_sha,
                "X-PDSH-App-Id": "aborted_app",
                "X-PDSH-App-Name": "AbortedApp",
                "X-PDSH-App-Version": "1.0.0",
            },
        )
        self.assertEqual(status, 200, body)
        self.assertEqual((self.apps_root / "AbortedApp" / "AbortedApp.elf").read_bytes(), full_elf)

    def test_exact_4mib_boundary_and_4mib_plus_1_rejection(self) -> None:
        # Exact 4 MiB = 4,194,304 bytes = 52-byte ELF header + 4,194,252 payload bytes.
        exact_4m_elf = make_valid_metalio_elf(sim_server.MAX_ELF_BYTES - 52)
        self.assertEqual(len(exact_4m_elf), sim_server.MAX_ELF_BYTES)
        exact_sha = hashlib.sha256(exact_4m_elf).hexdigest()

        # 1. Binary streaming upload of exact 4 MiB -> 200 OK
        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=exact_4m_elf,
            headers={
                "Content-Type": "application/octet-stream",
                "X-PDSH-SHA256": exact_sha,
                "X-PDSH-App-Id": "max_4m_stream",
                "X-PDSH-App-Name": "Max4MStream",
                "X-PDSH-App-Version": "1.0.0",
            },
        )
        self.assertEqual(status, 200, body)
        resp = json.loads(body.decode("utf-8"))
        self.assertEqual(resp["bytes"], sim_server.MAX_ELF_BYTES)
        self.assertEqual(resp["sha256"], exact_sha)
        self.assertEqual((self.apps_root / "Max4MStream" / "Max4MStream.elf").stat().st_size, sim_server.MAX_ELF_BYTES)
        self.assertFalse((self.apps_root / "Max4MStream" / ".tmp.elf").exists())

        # 2. Binary streaming upload of 4 MiB + 1 byte -> 413 app_too_large (rejected before body)
        conn = PinnedHTTPSConnection(
            self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
        )
        try:
            conn.putrequest("POST", "/metalio/apps/upload", skip_host=True)
            conn.putheader("Host", self._host_header())
            conn.putheader("Authorization", f"Bearer {self.identity.token}")
            conn.putheader("Content-Type", "application/octet-stream")
            conn.putheader("Content-Length", str(sim_server.MAX_ELF_BYTES + 1))
            conn.putheader("X-PDSH-SHA256", exact_sha)
            conn.putheader("X-PDSH-App-Id", "over_4m")
            conn.putheader("X-PDSH-App-Name", "Over4M")
            conn.putheader("X-PDSH-App-Version", "1.0.0")
            conn.endheaders()
            http_resp = conn.getresponse()
            self.assertEqual(http_resp.status, 413)
            self.assertEqual(json.loads(http_resp.read())["code"], "app_too_large")
        finally:
            conn.close()

        # 3. MCP metalio.install_app with exact 4 MiB ELF -> succeeds
        installed, is_err = self._mcp_tool(
            "metalio.install_app",
            {
                "appId": "max_4m_mcp",
                "name": "Max4MMcp",
                "version": "1.0.0",
                "sha256": exact_sha,
                "elfBase64": base64.b64encode(exact_4m_elf).decode("ascii"),
            },
        )
        self.assertFalse(is_err, installed)
        self.assertEqual(installed["bytes"], sim_server.MAX_ELF_BYTES)

        # 4. MCP metalio.install_app with 4 MiB + 1 byte -> app_too_large
        over_elf = exact_4m_elf + b"\x00"
        over_res, is_err = self._mcp_tool(
            "metalio.install_app",
            {
                "appId": "over_4m_mcp",
                "name": "Over4MMcp",
                "version": "1.0.0",
                "sha256": hashlib.sha256(over_elf).hexdigest(),
                "elfBase64": base64.b64encode(over_elf).decode("ascii"),
            },
        )
        self.assertTrue(is_err)
        self.assertEqual(over_res["code"], "app_too_large")

    def test_30_rapid_concurrent_mcp_requests(self) -> None:
        tools = ["device.meta", "metalio.storage", "metalio.list_apps"]

        def run_one(idx: int) -> tuple[int, str, dict, bool]:
            tool_name = tools[idx % len(tools)]
            status, rpc = self._mcp(
                "tools/call",
                {"name": tool_name, "arguments": {}},
                req_id=f"stress-{idx}",
            )
            self.assertEqual(status, 200)
            assert rpc is not None
            self.assertEqual(rpc["id"], f"stress-{idx}")
            result = rpc["result"]
            payload = json.loads(result["content"][0]["text"])
            return idx, tool_name, payload, bool(result.get("isError", False))

        with ThreadPoolExecutor(max_workers=10) as pool:
            outcomes = list(pool.map(run_one, range(30)))

        self.assertEqual(len(outcomes), 30)
        for _idx, tool_name, payload, is_err in outcomes:
            self.assertFalse(is_err, (tool_name, payload))
            if tool_name == "device.meta":
                self.assertEqual(payload["v"], 1)
                self.assertEqual(payload["device_id"], self.identity.device_id)
            elif tool_name == "metalio.storage":
                self.assertTrue(payload["mounted"])
            elif tool_name == "metalio.list_apps":
                self.assertIsInstance(payload["apps"], list)

    def test_corrupt_manifest_does_not_break_list_apps(self) -> None:
        # Install one valid app
        elf = make_valid_metalio_elf(1024)
        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=elf,
            headers={
                "Content-Type": "application/octet-stream",
                "X-PDSH-SHA256": hashlib.sha256(elf).hexdigest(),
                "X-PDSH-App-Id": "good_app",
                "X-PDSH-App-Name": "GoodApp",
                "X-PDSH-App-Version": "1.0.0",
            },
        )
        self.assertEqual(status, 200, body)

        # Create folders with corrupt JSON, non-object JSON array, invalid UTF-8, and missing manifest
        bad_json_dir = self.apps_root / "BadJsonApp"
        bad_json_dir.mkdir()
        (bad_json_dir / "manifest.json").write_text("{corrupt", encoding="utf-8")

        arr_json_dir = self.apps_root / "ArrayJsonApp"
        arr_json_dir.mkdir()
        (arr_json_dir / "manifest.json").write_text("[1,2,3]", encoding="utf-8")

        bad_utf8_dir = self.apps_root / "BadUtf8App"
        bad_utf8_dir.mkdir()
        (bad_utf8_dir / "manifest.json").write_bytes(b"\xff\xfe\x00not-utf8")

        no_manifest_dir = self.apps_root / "NoManifestApp"
        no_manifest_dir.mkdir()
        (no_manifest_dir / "NoManifestApp.elf").write_bytes(elf)

        listed, is_err = self._mcp_tool("metalio.list_apps")
        self.assertFalse(is_err, listed)
        by_name = {item["name"]: item for item in listed["apps"]}
        self.assertEqual(
            set(by_name.keys()),
            {"GoodApp", "BadJsonApp", "ArrayJsonApp", "BadUtf8App", "NoManifestApp"},
        )
        self.assertEqual(by_name["GoodApp"]["appId"], "good_app")
        self.assertEqual(by_name["GoodApp"]["version"], "1.0.0")
        self.assertEqual(by_name["GoodApp"]["size"], len(elf))
        for broken in ("BadJsonApp", "ArrayJsonApp", "BadUtf8App", "NoManifestApp"):
            self.assertNotIn("appId", by_name[broken])
            self.assertNotIn("version", by_name[broken])
        self.assertEqual(by_name["NoManifestApp"]["size"], len(elf))

    def test_live_factory_reset_rotates_identity_and_rejects_old_pin_and_token(self) -> None:
        old_id = self.identity
        meta_before, is_err = self._mcp_tool("device.meta")
        self.assertFalse(is_err)
        self.assertEqual(meta_before["device_id"], old_id.device_id)

        # Rotate live on the running server
        new_id = self.server.factory_reset_identity(self.state_dir)
        self.assertNotEqual(new_id.device_id, old_id.device_id)
        self.assertNotEqual(new_id.spki_pin, old_id.spki_pin)
        self.assertNotEqual(new_id.token, old_id.token)
        self.assertEqual(new_id.spki_pin, openssl_spki_pin(new_id.cert_path))

        # 1. Old SPKI pin MUST fail closed at TLS handshake
        old_pin_conn = PinnedHTTPSConnection(
            self.port, sni_hostname=self.hostname, expected_pin=old_id.spki_pin
        )
        with self.assertRaises(ssl.SSLError):
            old_pin_conn.connect()

        # 2. Switch test client pin to new_id, but send OLD Bearer token -> 401 unauthorized
        self.identity = new_id
        status, body = self._request(
            "POST",
            "/mcp",
            body=b'{"jsonrpc":"2.0","id":1,"method":"ping"}',
            token=old_id.token,
        )
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["code"], "unauthorized")

        status, body = self._request(
            "POST",
            "/metalio/apps/upload",
            body=b"abc",
            token=old_id.token,
        )
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["code"], "unauthorized")

        # 3. New pin + new token succeeds and reports new device_id
        meta_after, is_err = self._mcp_tool("device.meta")
        self.assertFalse(is_err)
        self.assertEqual(meta_after["device_id"], new_id.device_id)

    def test_protocol_edge_cases_and_identity_self_heal(self) -> None:
        # 1. Chunked Transfer-Encoding rejected (400) on /mcp and /metalio/apps/upload
        for path in ("/mcp", "/metalio/apps/upload"):
            conn = PinnedHTTPSConnection(
                self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
            )
            try:
                conn.putrequest("POST", path, skip_host=True)
                conn.putheader("Host", self._host_header())
                conn.putheader("Authorization", f"Bearer {self.identity.token}")
                conn.putheader("Content-Type", "application/octet-stream" if "upload" in path else "application/json")
                conn.putheader("Transfer-Encoding", "chunked")
                conn.endheaders()
                resp = conn.getresponse()
                self.assertEqual(resp.status, 400, path)
                self.assertEqual(json.loads(resp.read())["code"], "bad_request")
            finally:
                conn.close()

        # 2. Oversized /mcp body -> 413 payload_too_large (rejected before body read)
        conn = PinnedHTTPSConnection(
            self.port, sni_hostname=self.hostname, expected_pin=self.identity.spki_pin
        )
        try:
            conn.putrequest("POST", "/mcp", skip_host=True)
            conn.putheader("Host", self._host_header())
            conn.putheader("Authorization", f"Bearer {self.identity.token}")
            conn.putheader("Content-Type", "application/json")
            conn.putheader("Content-Length", str(sim_server.MAX_MCP_BODY_BYTES + 1))
            conn.endheaders()
            resp = conn.getresponse()
            self.assertEqual(resp.status, 413)
            self.assertEqual(json.loads(resp.read())["code"], "payload_too_large")
        finally:
            conn.close()

        # 3. Empty Origin header -> 403 forbidden
        status, body = self._request("POST", "/mcp", body=b"{}", headers={"Origin": ""})
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        # 4. JSON-RPC batch, malformed JSON, null/bool/float id -> 400 bad_request
        for bad_payload in (
            b'[{"jsonrpc":"2.0","id":1,"method":"ping"}]',
            b"{not-valid-json",
            b'{"jsonrpc":"2.0","id":null,"method":"ping"}',
            b'{"jsonrpc":"2.0","id":true,"method":"ping"}',
            b'{"jsonrpc":"2.0","id":1.5,"method":"ping"}',
        ):
            status, body = self._request(
                "POST", "/mcp", body=bad_payload, headers={"Content-Type": "application/json"}
            )
            self.assertEqual(status, 400, bad_payload)
            self.assertEqual(json.loads(body)["code"], "bad_request")

        # 5. Mcp-Session-Id: valid accepted, malformed/oversized rejected
        ping_body = b'{"jsonrpc":"2.0","id":9,"method":"ping"}'
        status, body = self._request(
            "POST",
            "/mcp",
            body=ping_body,
            headers={"Content-Type": "application/json", "Mcp-Session-Id": "sess-123_ABC"},
        )
        self.assertEqual(status, 200, body)

        for bad_sess in ("", "has space", "x" * 129):
            status, body = self._request(
                "POST",
                "/mcp",
                body=ping_body,
                headers={"Content-Type": "application/json", "Mcp-Session-Id": bad_sess},
            )
            self.assertEqual(status, 400, repr(bad_sess))
            self.assertEqual(json.loads(body)["code"], "bad_request")

        # 6. Malformed ELF32 headers (bad e_version, bad e_ehsize, out-of-bounds PH/SH tables) -> 422
        base_elf = make_valid_metalio_elf(512)
        corrupted_variants = []
        # Bad e_version = 2
        v1 = bytearray(base_elf)
        struct.pack_into("<I", v1, 20, 2)
        corrupted_variants.append(("bad_version", bytes(v1)))
        # Bad e_ehsize = 64
        v2 = bytearray(base_elf)
        struct.pack_into("<H", v2, 40, 64)
        corrupted_variants.append(("bad_ehsize", bytes(v2)))
        # Out-of-bounds e_phoff + e_phnum * 32 > file_size
        v3 = bytearray(base_elf)
        struct.pack_into("<I", v3, 28, len(base_elf) - 16)
        struct.pack_into("<H", v3, 44, 2)
        corrupted_variants.append(("oob_phdr", bytes(v3)))
        # Out-of-bounds e_shoff + e_shnum * 40 > file_size
        v4 = bytearray(base_elf)
        struct.pack_into("<I", v4, 32, len(base_elf) - 10)
        struct.pack_into("<H", v4, 48, 1)
        corrupted_variants.append(("oob_shdr", bytes(v4)))
        # Invalid e_shstrndx >= e_shnum
        v5 = bytearray(base_elf)
        struct.pack_into("<I", v5, 32, 64)
        struct.pack_into("<H", v5, 48, 2)
        struct.pack_into("<H", v5, 50, 5)
        corrupted_variants.append(("bad_shstrndx", bytes(v5)))

        for label, bad_bytes in corrupted_variants:
            status, body = self._request(
                "POST",
                "/metalio/apps/upload",
                body=bad_bytes,
                headers={
                    "Content-Type": "application/octet-stream",
                    "X-PDSH-SHA256": hashlib.sha256(bad_bytes).hexdigest(),
                    "X-PDSH-App-Id": "bad_elf",
                    "X-PDSH-App-Name": "BadElf",
                    "X-PDSH-App-Version": "1.0.0",
                },
            )
            self.assertEqual(status, 422, (label, body))
            self.assertEqual(json.loads(body)["code"], "invalid_elf", label)
            self.assertFalse((self.apps_root / "BadElf").exists(), label)

        # 7. Self-healing identity store on partial/corrupt/mismatched state files
        with tempfile.TemporaryDirectory(prefix="metalio-heal-") as heal_tmp:
            heal_dir = Path(heal_tmp)
            id1 = sim_server.load_or_create_identity(heal_dir, hostname="metalio-112233.local")
            # Corrupt identity.json -> must self-heal without crashing
            (heal_dir / "identity.json").write_text("{corrupt", encoding="utf-8")
            id2 = sim_server.load_or_create_identity(heal_dir, hostname="metalio-112233.local")
            self.assertNotEqual(id2.device_id, id1.device_id)
            self.assertEqual(id2.spki_pin, openssl_spki_pin(id2.cert_path))

            # Simulate power-loss mismatch: overwrite cert with another key's cert
            with tempfile.TemporaryDirectory(prefix="metalio-other-") as other_tmp:
                other_id = sim_server.load_or_create_identity(Path(other_tmp), hostname="metalio-112233.local")
                (heal_dir / "device.cert.pem").write_bytes(other_id.cert_path.read_bytes())
            id3 = sim_server.load_or_create_identity(heal_dir, hostname="metalio-112233.local")
            self.assertNotEqual(id3.device_id, id2.device_id)
            self.assertEqual(id3.spki_pin, openssl_spki_pin(id3.cert_path))

    # ---------------- 6. Direct LAN Pairing (`pdsh-lan-pair-v1`, spec §2.3.1) ----------------

    def _pair_request(
        self,
        path: str,
        payload: dict | bytes,
        *,
        host: str | None = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, bytes]:
        """Send an unauthenticated HTTPS POST to a pairing endpoint (no Authorization header)."""
        conn = PinnedHTTPSConnection(
            self.port,
            sni_hostname=self.hostname,
            expected_pin=self.identity.spki_pin,
        )
        raw = (
            payload
            if isinstance(payload, bytes)
            else json.dumps(payload, separators=(",", ":")).encode("utf-8")
        )
        req_headers = {
            "Host": self._host_header() if host is None else host,
            "Content-Type": "application/json",
        }
        if headers:
            req_headers.update(headers)
        try:
            conn.request("POST", path, body=raw, headers=req_headers)
            resp = conn.getresponse()
            return resp.status, resp.read()
        finally:
            conn.close()

    def test_lan_pair_pair_secret_and_client_name_sanitization(self) -> None:
        self.assertTrue(sim_server.is_valid_pair_secret("0123456789abcdef0123456789abcdef"))
        for bad in (None, "0123456789ABCDEF0123456789ABCDEF", "0" * 31, "0" * 33, 1234):
            self.assertFalse(sim_server.is_valid_pair_secret(bad), bad)

        # Client name sanitization: strip control chars, cap to 32 UTF-8 bytes, fallback "Phone"
        self.assertEqual(sim_server.sanitize_client_name(None), "Phone")
        self.assertEqual(sim_server.sanitize_client_name("   \r\n\t  "), "Phone")
        self.assertEqual(sim_server.sanitize_client_name("iPhone\x00\x07 16 Pro\n"), "iPhone 16 Pro")
        long_zh = "我的超级无敌长名称手机设备测试字符串"
        sanitized_zh = sim_server.sanitize_client_name(long_zh)
        self.assertLessEqual(len(sanitized_zh.encode("utf-8")), 32)
        self.assertGreater(len(sanitized_zh), 0)

    def test_lan_pair_approved_single_use_and_immediate_mcp_access(self) -> None:
        prompts: list[dict] = []
        self.server.on_pair_request = prompts.append

        pair_secret = "0123456789abcdef0123456789abcdef"
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "iPhone 16 Pro", "pairSecret": pair_secret},
        )
        self.assertEqual(status, 200, body)
        req_resp = json.loads(body.decode("utf-8"))
        self.assertEqual(req_resp, {"ok": True, "status": "pending", "expiresIn": 60})

        # The device screen shows the client name and the request source IP; no code exists.
        self.assertEqual(len(prompts), 1)
        self.assertEqual(prompts[0]["client_name"], "iPhone 16 Pro")
        self.assertEqual(prompts[0]["source_ip"], "127.0.0.1")
        self.assertEqual(prompts[0]["expires_sec"], 60)

        # Concurrent pairing request rejected with 409 pair_busy
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "Other Phone", "pairSecret": "a" * 32},
        )
        self.assertEqual(status, 409, body)
        self.assertEqual(json.loads(body)["code"], "pair_busy")

        # Unknown pairSecret returns 404 pair_not_found without disrupting the active session
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": "f" * 32},
        )
        self.assertEqual(status, 404, body)
        self.assertEqual(json.loads(body)["code"], "pair_not_found")

        # Poll with the real pairSecret while still waiting returns "pending"
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body), {"ok": True, "status": "pending"})

        # User approves on the device screen
        self.assertTrue(self.server.decide_pair(True))
        # Second decide call on the already-decided session returns False
        self.assertFalse(self.server.decide_pair(True))

        # First poll delivers the enrollment bundle ONCE
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
        )
        self.assertEqual(status, 200, body)
        poll_resp = json.loads(body.decode("utf-8"))
        self.assertTrue(poll_resp["ok"])
        self.assertEqual(poll_resp["status"], "approved")
        enrollment = poll_resp["enrollment"]
        self.assertEqual(enrollment["v"], 1)
        self.assertEqual(enrollment["url"], f"https://{self.hostname}:{self.port}/mcp")
        self.assertEqual(enrollment["pins"], [self.identity.spki_pin])
        self.assertTrue(sim_server.is_valid_token(enrollment["token"]))

        # Second poll MUST NOT deliver credentials again -> 404 pair_not_found
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
        )
        self.assertEqual(status, 404, body)
        self.assertEqual(json.loads(body)["code"], "pair_not_found")

        # Verify the delivered enrollment works immediately on POST /mcp
        conn = PinnedHTTPSConnection(
            self.port,
            sni_hostname=self.hostname,
            expected_pin=enrollment["pins"][0],
        )
        try:
            mcp_body = json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 99,
                    "method": "tools/call",
                    "params": {"name": "device.meta", "arguments": {}},
                },
                separators=(",", ":"),
            ).encode("utf-8")
            conn.request(
                "POST",
                "/mcp",
                body=mcp_body,
                headers={
                    "Host": self._host_header(),
                    "Authorization": f"Bearer {enrollment['token']}",
                    "Content-Type": "application/json",
                },
            )
            resp = conn.getresponse()
            self.assertEqual(resp.status, 200)
            rpc = json.loads(resp.read().decode("utf-8"))
            meta = json.loads(rpc["result"]["content"][0]["text"])
            self.assertEqual(meta["device_id"], self.identity.device_id)
            self.assertEqual(meta["chip"], "esp32s31")
        finally:
            conn.close()

    def test_lan_pair_denied_expired_and_security_rejections(self) -> None:
        dismissed: list[None] = []

        def on_dismiss() -> None:
            dismissed.append(None)

        self.server.on_pair_dismiss = on_dismiss

        # 1. Denied flow
        pair_secret = "11223344556677889900aabbccddeeff"
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "Pixel 9", "pairSecret": pair_secret},
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body)["status"], "pending")

        self.assertTrue(self.server.decide_pair(False))
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body), {"ok": True, "status": "denied"})
        # Session is cleared after returning denied
        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
        )
        self.assertEqual(status, 404, body)
        self.assertEqual(json.loads(body)["code"], "pair_not_found")

        # 2. Expired flow triggers on_pair_dismiss
        self.server.pair_ttl_seconds = 0.05
        try:
            status, body = self._pair_request(
                "/pair/request",
                {"v": 1, "clientName": "Slow Phone", "pairSecret": pair_secret},
            )
            self.assertEqual(status, 200, body)
            time.sleep(0.08)
            status, body = self._pair_request(
                "/pair/poll",
                {"v": 1, "pairSecret": pair_secret},
            )
            self.assertEqual(status, 200, body)
            self.assertEqual(json.loads(body), {"ok": True, "status": "expired"})
            self.assertEqual(dismissed, [None])
        finally:
            self.server.pair_ttl_seconds = float(sim_server.PAIR_TTL_SECONDS)

        # 3. Wrong Host -> 403 forbidden
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "Evil", "pairSecret": pair_secret},
            host=f"evil.local:{self.port}",
        )
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        status, body = self._pair_request(
            "/pair/poll",
            {"v": 1, "pairSecret": pair_secret},
            host=f"evil.local:{self.port}",
        )
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        # 4. Origin header -> 403 forbidden
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "Browser", "pairSecret": pair_secret},
            headers={"Origin": "https://evil.example"},
        )
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["code"], "forbidden")

        # 5. Wrong Content-Type -> 400 bad_request
        status, body = self._pair_request(
            "/pair/request",
            {"v": 1, "clientName": "Phone", "pairSecret": pair_secret},
            headers={"Content-Type": "text/plain"},
        )
        self.assertEqual(status, 400)
        self.assertEqual(json.loads(body)["code"], "bad_request")

        # 6. Oversized body (> 512 B) -> 413 payload_too_large
        status, body = self._pair_request(
            "/pair/request",
            b'{"v":1,"pairSecret":"' + b"a" * 32 + b'","clientName":"' + b"x" * 500 + b'"}',
        )
        self.assertEqual(status, 413)
        self.assertEqual(json.loads(body)["code"], "payload_too_large")

        # 7. Invalid version / malformed pairSecret / extra member -> 400 bad_request
        for bad_req in (
            {"v": 2, "clientName": "Phone", "pairSecret": pair_secret},
            {"v": True, "clientName": "Phone", "pairSecret": pair_secret},
            {"v": 1, "clientName": "Phone", "pairSecret": "NOT_HEX"},
            {"v": 1, "clientName": "Phone", "pairSecret": "A" * 32},
            {"v": 1, "clientName": "Phone", "pairSecret": pair_secret, "extra": 1},
            {"v": 1, "clientName": "Phone"},
        ):
            status, body = self._pair_request("/pair/request", bad_req)
            self.assertEqual(status, 400, bad_req)
            self.assertEqual(json.loads(body)["code"], "bad_request")

        # 8. GET on pairing endpoints -> 405 method_not_allowed
        for path in ("/pair/request", "/pair/poll"):
            status, _ = self._request("GET", path)
            self.assertEqual(status, 405, path)

if __name__ == "__main__":
    unittest.main()
