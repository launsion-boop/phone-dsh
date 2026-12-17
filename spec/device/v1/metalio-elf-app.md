<!-- SPDX-License-Identifier: MIT -->
# Metalio E-Ink 4 Plus ELF App Bot v1 (`metalio-elf-app-v1`)

Status: `implemented` (Bot core tools, golden catalog/effects, offline LLVM WASI compiler scripts, iOS/Android Probe App UI and LAN transfer clients, and the `examples/metalio-open-device` firmware/simulator reference are wired; Android installs the host and packages the offline compiler in **every build configuration** (DEBUG and release, PC-20261214-metalio-release-builds), iOS in **DEBUG builds only**; physical-device and real-network acceptance is still pending).
Owners: P07 (Metalio v2.0.89 HTTP/WS transfer and `open-device-v1` pinned LAN HTTPS + MCP integration, device Bot key/trigger, §2–§3), P26 (Bot tools and authoring guide, §4–§5), P09 (Discover hardware list entry), P18 (last host / enrollment preference in local app defaults and native secret store).

A phone user runs either the stock unmodified [Metalio-E-INK4-Plus](https://github.com/CloudZao/Metalio-E-INK4-Plus) firmware (`v2.0.89+`, ESP32-S31, 4.7" E-Ink 684×1216, 16 MiB Flash + 16 MiB PSRAM, RISC-V `ilp32f`) or a Metalio firmware implementing [`open-device-v1`](open-device.md) LAN HTTPS + MCP. A dedicated device Bot (`metalio:<id>`) can write C source against `app_api.h` (`XZ_APP_ABI_VERSION == 1`), compile and link it offline on the phone using the bundled LLVM WebAssembly toolchain (`llvm.wasm.gz`, `riscv32` `ilp32f` `ET_DYN` + `.xz.app.icon`), and wirelessly install, list, or remove apps on the device's SD card (`/metalio/e-ink/apps/<name>/`) via either `open-device-v1` pinned LAN HTTPS (§3.2) or the stock firmware's built-in Wi-Fi / AP Web File Transfer service (`ap_transfer`, §3.1).

## 1. Non-goals and security

- **Strict transport endpoint validation and credential isolation.**
  - In **stock v2.0.89 mode** (`host`), `MetalioConnect` accepts only RFC 1918 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, including the stock AP hotspot `192.168.4.1`) and link-local (`169.254.0.0/16`) IPv4 literals (or `http://<private-ipv4>/`). Public IPs, hostnames, custom ports, and loopback (`127.0.0.0/8`) are rejected (`invalid_host`) so the Bot can never target external servers or PhoneDSH's own loopback gateway.
  - **`open-device-v1` enrollment is strictly native App-to-Host only (never an LLM tool argument).** Parsing and persisting `pdsh-enroll-v1` bundles (§3.2) and executing `pdsh-lan-pair-v1` pairing (§3.3) happen exclusively in native phone UI/host code (`MetalioAppBinding.parseEnrollmentBundle`). Enrollment JSON and Bearer tokens MUST NEVER be accepted on `MetalioConnect` or any other LLM tool surface, so secrets never enter LLM context, `tool/call` events, or the WAL. TLS verification is fail-closed against the enrolled SPKI pins; the Bearer token is kept solely in native host-private storage and is **never** logged, echoed in errors, or returned in Bot tool output.
- **Once-only confirmation for device writes and deletes.** Both `MetalioAppInstall` and `MetalioAppRemove` are `destructive` / `ask` with no standing grant (`alwaysScope: "none"`). Preconditions are checked read-only before raising the approval card. Non-user/verifier/maintainer sessions are denied.
- **Strict ELF symbol allowlist.** Compiled `.elf` binaries are validated against `app_runtime_math.def` (the 13 soft-float / 64-bit integer helpers exported by stock v2.0.89) before returning a build result; any unregistered undefined dynamic symbol fails the build immediately.
- **Device text is untrusted.** Directory names, metadata, or error messages reported by the device never enter Bot identity or system instructions. The single exception is device-supplied **skills** ([device-skills.md](device-skills.md) §4–§5): length-bounded, labelled `来源：设备`, fetched only from an enrolled SPKI-pinned `open-device-v1` device, and unable to change tools, approvals or identity.

## 2. Device Bot (`device-bot.md` §3–§5)

- **Key:** `metalio:<normalized-id>` (per-device key, e.g. `metalio:192.168.1.50` or legacy constant `metalio:eink4plus`).
- **Trigger:** User taps 「Metalio 墨水屏」 in 「发现 › 设备」 and connects to a Metalio E-Ink 4 Plus in Wi-Fi / AP transfer mode (`DeviceBotBinder.ensure`, idempotent).
- **Name:** `Metalio 墨水屏` (or `Metalio 墨水屏 (<label>)` when multiple units exist, passed through `DeviceBotText.name`).
- **Description:** `管理一台运行原版 2.0.89 固件的 Metalio E-Ink 4 Plus（ESP32-S31，4.7 寸墨水屏）：可以通过对话编写 C 语言原生应用、在手机本地编译（RISC-V ilp32f），并通过设备自带的 Wi-Fi / 热点网页传输无线安装、查看或删除应用。安装和删除前都会先问你确认。`
- A `metalio:`-bound Bot lists only the §4 `Metalio*` tools (never `DeviceApp*` or `Xiaozhi*` tools) and receives `MetalioAuthoringGuide` in its persona context, followed by its resolved skills (device kind `metalio-eink4`, [device-skills.md](device-skills.md): built-in `eink-app-design` plus any newer or additional skills the device serves via `device.skills`).

## 3. Device Transports

Metalio E-Ink 4 Plus supports two transports targeting the same on-SD-card ELF app layout (`/metalio/e-ink/apps/<installedName>/<installedName>.elf` + `manifest.json`):

### 3.1 Stock Metalio v2.0.89 Transfer Protocol (`ap_transfer.cc`, port 80)

- Storage probe: `GET /api/storage` → `{"mounted":true,"total":<u64>,"free":<u64>}` (returns `{"mounted":false}` when SD card is absent).
- List directory: `GET /api/files?path=<encoded-path>` → `{"truncated":<bool>,"items":[{"name":"<str>","dir":<bool>,"size":<u64>}]}`. Apps live under `/metalio/e-ink/apps`.
- Create directory: `POST /mkdir` (`application/x-www-form-urlencoded`: `path=<parent>&name=<dirName>`).
- Delete directory/file: `POST /delete` (`application/x-www-form-urlencoded`: `path=<target>&recursive=1`) → `{"deleted":<u32>,"error":"<str>"}`.
- Upload file: WebSocket `ws://<host>/ws/upload`:
  1. Client sends text JSON `{"op":"start","id":"<1..31 lowercase alnum/dash>","path":"<dir>","name":"<filename>","size":<bytes>,"replace":true,"encoding":"identity"}`.
  2. Device replies text JSON `{"event":"ready",...,"chunk":4096}`.
  3. Client streams binary frames of at most `chunk` bytes (4096 B).
  4. Client sends text JSON `{"op":"finish","id":"<same-id>"}`.
  5. Device commits temp file and replies `{"event":"done","state":"done",...}`.
- Installed app layout (v2.0.89 `app_store.cc`):
  - Directory: `/metalio/e-ink/apps/<installedName>/`
  - Binary: `<installedName>.elf` — ELF32 little-endian `ET_DYN` (`e_type == 3`), `EM_RISCV` (`e_machine == 243`), `ilp32f`, with `.xz.app.icon` section (2064-byte `XZIC` v1 128×128 1-bit icon).
  - Manifest: `manifest.json` containing `id` (32 lowercase hex), `appId` (`^[a-z][a-z0-9_-]{0,47}$`), `installedName`, `name`, `nameEn`, `description`, `descriptionEn`, `version` (`X.Y.Z`), `sha256` (64 lowercase hex of `.elf`), `target` (`"esp32s31"`), `abiVersion` (`1`), `size` (byte length of `.elf`), and optional metadata (`summary`, `category`, `provider`, `languages`, `icon`).

### 3.2 Open-Device v1 LAN HTTPS + MCP Profile (`open-device-v1`)

Metalio firmware implementing [open-device.md](open-device.md) advertises `_pdsh-mcp._tcp.local.` (TXT `profile=pdsh-mcp-1`) and serves pinned HTTPS on `https://H[:port]` for both JSON-RPC 2.0 MCP (`/mcp`) and binary streaming ELF installation (`/metalio/apps/upload`).

#### Enrollment bundle (`pdsh-enroll-v1`)
Closed UTF-8 JSON object (≤ 512 bytes), delivered via on-screen QR code or BLE enrollment characteristic:

```json
{"v":1,"url":"https://H[:port]/mcp","pins":["sha256/<44-char-b64>"],"token":"<32..128-ascii>"}
```

- `v`: integer `1` (closed object: keys MUST be exactly `v`, `url`, `pins`, `token`).
- `url`: canonical `https://H[:port]/mcp` where `H == canon(H)` per [lan-mcp.md](lan-mcp.md) (`lan-names-v2`: ASCII lowercase LDH, no trailing dot, no `xn--` A-label, no IP literal / numeric / `0x` hex final label), path is exact `/mcp`, no userinfo/query/fragment, port `443` MUST be omitted, and any explicit port is `1..65535` without leading zeros.
- `pins`: array of 1–2 distinct RFC 7469 `sha256/<44-char RFC 4648 §4 padded Base64>` SPKI SHA-256 fingerprints (32-byte digest).
- `token`: 32–128 printable ASCII bytes (`0x21..0x7E`, no whitespace).

#### Pinned TLS 1.2+ & authentication
- Minimum TLS 1.2; phone validates leaf certificate DER `SubjectPublicKeyInfo` SHA-256 against the enrolled `pins`, enforces TLS `SNI == H`, HTTP `Host == H` (port 443) or `Host == H:port` (non-443), exact SAN `dNSName == H` (no wildcards, no Subject CN), certificate validity period, and `id-kp-serverAuth` EKU when EKU is present.
- **Fail-closed:** pin, name, validity, or SNI failure aborts the connection immediately without OS-trust fallback, trust-all bypass, user "trust anyway" prompt, HTTP redirects, or sending the Bearer token.
- Every authenticated request carries `Authorization: Bearer <token>` (verified in constant time on firmware; `401` on failure). The phone persists `token` only in native host-private secure storage (Keychain / Android `SecureStore`) and **never** logs it, persists it in the Worker registry, echoes it in errors, or returns it in Bot tool output.

#### Firmware MCP tools (`POST /mcp`)
Streamable HTTP JSON-RPC 2.0 (`initialize`, `notifications/initialized`, `tools/list`, `tools/call`). Each `tools/call` returns compact JSON in `result.content = [{"type":"text","text":"<compact JSON>"}]`:

| Tool | Arguments | Result JSON |
| :--- | :--- | :--- |
| `device.meta` | `{}` | `pdsh-device-meta/1` with `v: 1`, `device_id` (lowercase UUID), `title`, `chip: "esp32s31"`, `fw_version`, `caps: ["mcp", "metalio_elf_app"]`, optional `logo` ([open-device.md](open-device.md) §4.2–§4.3) |
| `metalio.storage` | `{}` | `{"mounted":<bool>,"totalBytes":<u64>,"freeBytes":<u64>}` |
| `metalio.list_apps` | `{}` | `{"apps":[{"name":"<str>","dir":<bool>,"size":<u64>,"appId":"<opt>","version":"<opt>"}]}` |
| `metalio.install_app` | `{"appId","name","nameEn"?,"version","description"?,"sha256","elfBase64","iconBase64"?}` | Validates metadata, ELF32 LE `ET_DYN` `EM_RISCV(243)` header, and SHA-256; atomically commits `<apps_root>/<name>/<name>.elf` + v2.0.89-compatible `manifest.json`; returns `{"ok":true,"appId":"...","name":"...","bytes":<N>,"sha256":"..."}` |
| `metalio.remove_app` | `{"name"}` | Validates safe single path component `name`; recursively removes `<apps_root>/<name>`; returns `{"ok":true,"name":"...","deleted":<N>}` |
| `device.skills` *(optional)* | `{}` | `{"v":1,"skills":[…]}` — device-supplied Bot skills ([device-skills.md](device-skills.md) §5); listed in `tools/list` only when the firmware has skills |

#### Binary streaming endpoint (`POST /metalio/apps/upload`)
Mounted on the same pinned HTTPS server (same SPKI pin, `Host` check, and `Authorization: Bearer <token>`):

| Header | Required | Specification |
| :--- | :---: | :--- |
| `Authorization` | Yes | `Bearer <token>` |
| `Content-Type` | Yes | `application/octet-stream` |
| `Content-Length` | Yes | Exact `.elf` byte length (`1..4194304`, max 4 MiB) |
| `X-PDSH-SHA256` | Yes | 64 lowercase hex SHA-256 of the raw `.elf` body |
| `X-PDSH-App-Id` | Yes | `^[a-z][a-z0-9_-]{0,47}$` |
| `X-PDSH-App-Name` | Yes | RFC 3986 percent-encoded UTF-8 (or safe ASCII) app name; decoded 1–40 UTF-8 bytes, safe single FAT32 directory name |
| `X-PDSH-App-Version` | Yes | `X.Y.Z` |
| `X-PDSH-App-Name-En` | No | RFC 3986 percent-encoded UTF-8 (or safe ASCII), decoded ≤ 64 bytes |
| `X-PDSH-App-Desc` | No | RFC 3986 percent-encoded UTF-8 (or safe ASCII), decoded ≤ 240 bytes |
| `X-PDSH-Icon-Base64` | No | Standard Base64 of the 2064-byte `XZIC` v1 icon (2752 chars) |

- Firmware acquires a single-concurrency install mutex (`409` `app_install_busy`), streams the body into `<apps_root>/<name>/.tmp.elf` while incrementally computing SHA-256 and checking the ELF32 LE `ET_DYN` `EM_RISCV(243)` header, verifies SHA-256 matches `X-PDSH-SHA256` (`422` `checksum_mismatch` / `invalid_elf`), atomically renames `.tmp.elf` → `<name>.elf`, and writes v2.0.89-compatible `manifest.json`.
- **Success (`200 OK`, `application/json`)**: `{"ok":true,"appId":"...","name":"...","bytes":<N>,"sha256":"..."}`.
- **Errors (`application/json`)**: `{"ok":false,"code":"<code_name>","message":"<short text>"}` (`400 bad_request`, `401 unauthorized`, `409 app_install_busy`, `413 app_too_large`, `422 checksum_mismatch` / `invalid_elf`, `500 storage_error`, `503 storage_unmounted`).
- **Client fallback rule**: phone clients prefer `POST /metalio/apps/upload` and fall back to MCP `POST /mcp` `tools/call` `metalio.install_app` **only** when `/metalio/apps/upload` returns HTTP `404` or `405` (never on auth, pin, busy, or checksum errors).

### 3.3 Direct LAN Pairing (`pdsh-lan-pair-v1`, No-QR Enrollment)

Metalio devices with an E-Ink screen and a front button use the closed 2-step pairing protocol frozen in
[open-device.md §2.3.1](open-device.md#231-局域网直连配对pdsh-lan-pair-v1可选第三种交付方式) to deliver the
`pdsh-enroll-v1` bundle without a QR code or typing. Nothing in this profile changes the wire format: the two
routes, the `pairSecret`, the on-screen `clientName (sourceIP)` prompt, the `pending`/`denied`/`expired`/`approved`
states, the single-use `approved` response, and the RAM-only session all come from that section.

Metalio-specific behaviour:

- The E-Ink confirmation page shows the sanitized `clientName` (1–32 characters, control characters removed,
  default `PhoneDSH`) followed by the request source IP in parentheses, and exactly two buttons: `拒绝` and `允许`.
  It disappears on decision, on TTL expiry, or when a newer request replaces it.
- `POST /pair/request` and `POST /pair/poll` are mounted on the same pinned HTTPS server as `/mcp` and
  `POST /metalio/apps/upload` (`Host == H[:port]`, TLS 1.2+, no redirects). Both are the only routes registered
  with `skip_bearer_auth`; the device never opens a second, unauthenticated cleartext HTTP listener.
- The approved `enrollment` is exactly the `pdsh-enroll-v1` object from §3.2; the device deletes the pairing
  session before the response body is fully sent, so a second poll with the same `pairSecret` returns
  `404 pair_not_found`.
- The phone persists the delivered `pins` and `token` only after verifying that `pins` contains the
  `candidatePin` observed during the pairing TLS handshake and that the `url` endpoint equals the polled
  `(host, port)`; the token then lives only in Keychain (`dev.phone-dsh.open-device.token.v1`) or Android
  `SecureStore`, never in app defaults, logs, Bot tool output, or the model context.
- Shared vectors: [schema/open-device-lan-pair-request.schema.json](schema/open-device-lan-pair-request.schema.json),
  [schema/open-device-lan-pair-poll.schema.json](schema/open-device-lan-pair-poll.schema.json),
  [schema/open-device-lan-pair-response.schema.json](schema/open-device-lan-pair-response.schema.json),
  [golden/open-device-lan-pair.json](golden/open-device-lan-pair.json).

## 4. Bot tools (P26)

Listed in the all-callers `tools/list` whenever the app installed the Metalio ELF app host (Android: every build; iOS: DEBUG builds; `MetalioAppBuild` requires staged `llvm.wasm.gz` and returns `build_failed` when the pack is absent), and in the per-caller `tools/list` only for a Bot bound to a `metalio:` key. The Worker caller catalog (`plugins/bot-runtime/src/caller-catalog.ts`) hides them for every other identified caller. All five are App-owned (`AUTO_TOOLS` in `plugins/bot-runtime/src/approval-gate.ts`). Names, descriptions, and schemas are frozen in `spec/bot/v1/golden/tool-catalog.phone.json` (`metalioElfApp`); effects in `tool-effects.phone.json`.

### 4.1 `MetalioConnect { host? }`
Connects to a Metalio E-Ink 4 Plus over stock v2.0.89+ Wi-Fi/hotspot file transfer or reconnects an already-enrolled native session:
- `host` (optional): stock v2.0.89 private LAN IPv4 or `http://<private-ipv4>/`. When `host` is omitted the host passes `nil` to the transport: an already-enrolled `open-device-v1` session (or the last active stock host) is reconnected first, and the stock hotspot `"192.168.4.1"` is used only when no enrolled session exists.
- Unknown properties (including any enrollment JSON or Bearer token) are rejected fail-closed (`additionalProperties: false` → `invalid_arguments`) without echoing argument values; `open-device-v1` pairing and QR enrollment are strictly native App-to-Host flows (§1, §3.2–§3.3) and are never invoked via LLM tool parameters.

Verifies SD card storage and returns currently installed apps along with `transport` (`"stock"` or `"open-device-v1"`), never including any Bearer token. Effect: `write` / `auto`, operation `device.metalio.connect`. Rationale for `mutability: write, policy: auto`: mutability is `write` because connecting updates the active session's bound device target, while policy is `auto` because `host` is fail-closed to RFC 1918 / link-local IPv4 port 80 stock HTTP probes (or reconnecting an existing session-bound device) — blocking public IPs, DNS hostnames, custom ports, and loopback `127.0.0.0/8` (no arbitrary external SSRF) and performing zero flash/SD mutations (all installs and removals still require explicit once-only approval via `MetalioAppInstall` / `MetalioAppRemove`).

### 4.2 `MetalioAppBuild { source?, iconPbm? }`
Compiles and links C source (`int app_main(int argc, char** argv)` against `app_api.h`, omit `source` for the built-in starter app) into a Metalio ESP32-S31 (`riscv32 ilp32f ET_DYN`) `.elf` locally on the phone using `llvm.wasm.gz`, verifies imported symbols against `app_runtime_math.def`, and embeds a 128×128 `XZIC` icon in `.xz.app.icon`. Maximum `source` size: 262,144 bytes. Returns `{ok:true, elfSha256, bytes, compileMs, linkMs, totalMs}` on success, or `{ok:false, error:{code:"build_failed", message:"<clang/lld diagnostics>"}}`. Effect: `read` / `auto`, operation `device.metalio.build`.

### 4.3 `MetalioAppList {}`
Reads SD card storage and lists installed apps under `/metalio/e-ink/apps` on the connected Metalio device. Fails with `not_connected` when no device is connected yet. Effect: `read` / `auto`, operation `device.metalio.list`.

### 4.4 `MetalioAppInstall { elfSha256, appId, name, nameEn?, version?, description? }`
Wirelessly installs an ELF app compiled earlier in this app session (`elfSha256`, 64 lowercase hex) into `/metalio/e-ink/apps/<name>/` on the connected Metalio E-Ink 4 Plus over Wi-Fi / AP transfer. Pre-checks connection and build existence, raises a once-only confirmation card naming the host IP, app name, `appId`, binary size, and first 12 hex of `elfSha256`, and only after explicit approval creates the directory and uploads `<name>.elf` + `manifest.json`. Effect: `destructive` / `ask`, operation `device.metalio.install`.

### 4.5 `MetalioAppRemove { name }`
Deletes an installed app folder `/metalio/e-ink/apps/<name>` on the connected Metalio E-Ink 4 Plus over Wi-Fi / AP transfer. Pre-checks connection and verifies the app directory exists before raising a once-only confirmation card; only after explicit approval posts `/delete` with `recursive=1`. Effect: `destructive` / `ask`, operation `device.metalio.remove`.

### 4.6 Error codes
`not_bound`, `not_connected`, `invalid_host`, `invalid_arguments`, `no_build`, `app_not_found`, `busy`, `build_failed`, `connect_failed`, `install_failed`, `remove_failed`, `approval_denied`, `permission_denied`.

## 5. ELF App Runtime Capabilities (`app_api.h` ABI 1)

The phone's offline LLVM WASI compiler bundles the exact upstream `v2.0.89+` freestanding headers (`app_api.h`, `app_util.h`, `decimal.h`) in `examples/probe-app/FirmwareBuilder/metalio-sdk.js` (shared by both iOS and Android builds). ELF apps run freestanding C (`int app_main(int argc, char** argv)`) with no libc imports beyond `app_runtime_math.def`; every platform capability is accessed through `const xz_app_api_t* app = (const xz_app_api_t*)argv[0]` after checking `app->abi_version == XZ_APP_ABI_VERSION`, `XZ_APP_HAS_FIELD(app, member)`, `app->capabilities & XZ_APP_CAP_*`, and non-null function pointers.

### 5.1 Supported managed capabilities on Metalio E-Ink 4 Plus (`v2.0.89+`)

| Capability group | `XZ_APP_CAP_*` flags | Key `xz_app_api_t` entry points | Notes / limits |
| :--- | :--- | :--- | :--- |
| UI, drawing & display | `WIDGETS`, `DRAWING`, `IMAGE`, `IMAGE_TONE`, `IMAGE_PIXELS`, `ORIENTATION`, `STATUS_BAR`, `FULL_REFRESH`, `SCREEN_CHANGE` | `label`, `button`, `container`, `input`, `keyboard`, `progress`, `drawing`/`draw`, `image*`, `set_orientation`, `set_status_bar_visible` | All callbacks run on the UI thread and must return quickly without blocking. |
| Time, timers & sensors | `TIME`, `TIMER`, `ACCELERATION`, `VIBRATION`, `KEEP_AWAKE`, `BACK`, `EXIT`, `NOTICE` | `get_local_time`, `monotonic_ms`, `timer_start`/`timer_cancel`, `set_acceleration`/`get_acceleration`, `vibrate`, `set_on_back`, `set_on_exit` | Up to 8 managed foreground timers (`200 ms..24 h`). |
| Storage & files | `STORAGE`, `FILES` | `storage_read`/`write`/`remove`; `file_start`/`file_get_status`/`file_get_data`/`file_get_entry`/`file_get_sd_path`/`file_close` | Private KV storage: ≤ 32 keys, ≤ 16 KiB/key. Managed files scoped to app directory: ≤ 64 KiB per read/write chunk, 1 active file task per app. |
| Audio & media | `AUDIO`, `RECORDING`, `CAMERA` | `audio_get_caps`/`play`/`pause`/`stop`/`set_volume`/`get_status`, `record_*`, `camera_*` | `audio_play` supports ELF asset (`XZ_APP_AUDIO_ASSET`), SD path (`XZ_APP_AUDIO_SD`), and streaming HTTP(S) URL (`XZ_APP_AUDIO_URL`). |
| Managed networking | `NETWORK`, `DNS`, `PING`, `FILES` (`download_start`) | `network_open`, `network_send`, `network_get_status`, `network_read`, `network_get_header`, `network_close`, `network_set_idle_timer`, `network_prepare`, `network_resolve`, `network_ping`, `network_get_diagnostics`, `download_start` | Outbound client only (no listening server sockets); see §5.2. |
| Bluetooth / BLE | *(none)* | *(not exposed to ELF apps)* | Firmware BLE stack is reserved for system peripherals (BLE page turners & audio/HID). ELF apps cannot scan, advertise, or connect over Bluetooth/BLE. |

### 5.2 Managed networking contract (`XZ_APP_CAP_NETWORK`)

- **Protocols (`xz_app_net_protocol_t`)**: `XZ_APP_NET_HTTP` (HTTP/HTTPS), `XZ_APP_NET_WEBSOCKET` (WS/WSS), `XZ_APP_NET_TCP`, `XZ_APP_NET_TLS`, `XZ_APP_NET_UDP`.
- **Concurrency & lifecycle**: Up to **4** concurrent network handles per app. `network_open` / `network_prepare` / `network_resolve` / `network_ping` / `download_start` run asynchronously in PSRAM-backed firmware worker tasks; the ELF app polls `network_get_status` (after setting `status.struct_size = sizeof(status)`) from a managed timer, drains queued chunks/messages via `network_read`, and MUST call `network_close` once terminal (`XZ_APP_NET_COMPLETE` / `CLOSED` / `ERROR`) and inside `set_on_exit`.
- **Config validation (`xz_app_net_config_t`)**:
  - `struct_size >= sizeof(xz_app_net_config_t)`, `timeout_ms` in `1000..60000` (`download_start` allows up to `INT_MAX`), `receive_buffer_size > 0` (WS ≤ 65,535; UDP ≤ 65,507).
  - HTTP/WS: `address` is a full `http(s)://` or `ws(s)://` URL (≤ 1,024 bytes, no spaces/`#`/`@`), `port` MUST be `0`, up to 8 custom headers (forbidding `Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, `Upgrade`, `Sec-WebSocket-*`). HTTP `method` is one of `GET`/`POST`/`PUT`/`PATCH`/`DELETE`/`HEAD`; when `body_length > 0`, `send_buffer_size >= body_length`.
  - TCP/TLS/UDP: `address` is a hostname or IPv4 literal (≤ 253 bytes), `port` in `1..65535`, and `method`, `header_count`, `body_length`, `response_size_limit` MUST be `0`.
  - TLS trust: `ca_pem == NULL` uses the firmware's system CA bundle; optional custom PEM root up to 8,192 bytes.
- **Response headers & power policy**: `network_get_header` exposes up to 8 host-captured HTTP headers (`content-type`, `content-length`, `etag`, `last-modified`, `location`, `retry-after`, `content-range`, `accept-ranges`). Starting network work automatically brings up Wi-Fi and disables the default 30 s idle-network sleep timer until the app exits or calls `network_set_idle_timer(host, 1)`.
