<p align="center">
  <img src="docs/assets/logo.png" alt="Phone DSH · XiaoZhi Bot" width="144">
</p>

<h1 align="center">Phone DSH · XiaoZhi Bot</h1>

<p align="center">
  <strong>Local DeepSeek Harness Runtime &amp; Open Hardware Integration Hub for iOS, Android &amp; HarmonyOS</strong><br>
  <sub>Jointly open-sourced by Xiaozhi &amp; Tono AI Team · Zero Cloud Relay · Connect ESP32, BLE Peripherals, E-Ink Devices, Android TVs &amp; PCs Directly to On-Phone AI Bots</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755">App Store (iPhone)</a> ·
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest">Android APK / HarmonyOS HAP</a> ·
  <a href="README.md">简体中文</a>
</p>

<p align="center">
  <strong><a href="#1-open-integration-protocols-core">Open Integration Protocols</a></strong> ·
  <a href="#12-open-device-v1-lan-https-mcp--three-pairing-flows">open-device-v1 (LAN)</a> ·
  <a href="#13-ble-link-v1-pure-ble-tool-rpc--standard-gatt">ble-link-v1 (BLE)</a> ·
  <a href="#14-optional-open-device-extensions">Hardware Extensions</a> ·
  <a href="#2-core-capabilities">Capabilities</a> ·
  <a href="#3-architecture--cross-platform-protocol-baseline">Architecture</a> ·
  <a href="#4-quick-start">Quick Start</a>
</p>

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-bot-chat.png" width="205" alt="XiaoZhi Bot main chat"><br>
      <sub><b>XiaoZhi Bot Chat</b><br>Local DSH runtime &amp; quick setup</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-discover-devices.png" width="205" alt="Unified hardware discovery"><br>
      <sub><b>Unified Hardware Discovery</b><br>Xiaozhi Link / E-Ink / BLE / TV / PC</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="205" alt="Office and MCP connectors"><br>
      <sub><b>Office &amp; MCP Connectors</b><br>Mail / GitHub / Docs / Custom MCP</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-pc-pairing.png" width="205" alt="PCLink computer QR pairing"><br>
      <sub><b>PCLink Computer Bridge</b><br>One-liner + QR E2E encrypted link</sub>
    </td>
  </tr>
</table>

> **Unofficial community project.** Phone DSH is not affiliated with, sponsored by, or endorsed by DeepSeek. It loads the official DeepSeek Harness unmodified (currently pinned at [`0.2.2-rc.1`](plugins/dsh-pin.json) with zero upstream source patches) and provides native mobile hosting, durable workspaces, and open hardware integration contracts. Certain mascot/artwork assets are excluded from the MIT license; see [NOTICE](NOTICE).

---

## Why Phone DSH?

Building AI hardware (ESP32 boards, BLE sensors, E-Ink displays, desktop robots) or controlling home TVs and computers from a phone AI usually forces an unpleasant trade-off: **either build and maintain custom iOS/Android companion apps and cloud relays for every device, or settle for a thin chat wrapper that cannot access local files or nearby hardware.**

Phone DSH solves both with one open stack:
1. **Your phone becomes a universal local MCP client & hardware hub**: inspired by [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32), any device that advertises one of the open signatures below automatically gets **native discovery cards, secure pairing, custom vector icons, zero-UI native control panels, and a 1:1 isolated Device Bot — with zero custom companion app and zero cloud relay**.
2. **Your phone runs the full DeepSeek Harness runtime locally**: unmodified DSH inside an isolated Web Worker paired with a crash-recoverable WAL workspace, Rust read-only accelerators (`xz-shell`), an offline WASI LLVM compiler, multi-Bot collaboration, and once-only approval gates for sensitive writes.

---

## 1. Open Integration Protocols (Core)

> **For hardware, embedded, IoT, and tool developers:** this is the primary integration index. Implement any protocol below to plug directly into Phone DSH's discovery engine and Bots. All normative specs, JSON Schemas, and shared golden vectors live under [`spec/`](spec/README.md).

![Phone DSH Open Integration Protocols Overview](docs/assets/protocols-overview-en.svg)

### 1.1 Protocol Selection Matrix

Phone DSH's discovery engine **only surfaces devices matching a supported protocol signature**, filtering out unrelated BLE and LAN noise:

| Target Device / Service | Protocol | **Exact Discovery Signature / Entry** | Security & Trust Model | Automatic Capabilities on Phone | Spec & Reference |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Wi-Fi Hardware / LAN Services**<br>(ESP32-C3/S3/S31, E-Ink, Raspberry Pi, Linux/Python/Go) | **`open-device-v1`**<br>`lan-mcp-v1`<br>(`implemented`) | mDNS **`_pdsh-mcp._tcp.local.`**<br>SRV → canonical `H:<port>`<br>TXT: **`profile=pdsh-mcp-1`** | Self-signed ECDSA P-256 TLS 1.2+ **fail-closed SPKI pinning** + `Bearer` token; **Improv BLE (`0x4677`) / QR / 2-step tap pairing (`pdsh-lan-pair-v1`)** | Discovery card + custom vector logo + auto native UI panel + 1:1 Device Bot + optional extensions (ELF apps / skills / OTA / audio) | [`open-device.md`](spec/device/v1/open-device.md) · [`lan-mcp.md`](spec/device/v1/lan-mcp.md)<br>[`pdsh_open_device`](firmware/components/pdsh_open_device/) · [`lan-mcp-device`](examples/lan-mcp-device/) |
| **Pure BLE Tool Hardware**<br>(No-Wi-Fi ESP32, nRF52, battery nodes, wearables) | **`ble-link-v1`**<br>(`implemented`) | BLE **PDSH Link Service**:<br>`6e400100-7f1b-4c5a-9a1e-786c696e6b00`<br>(without `0x4677`) | Bonded encrypted BLE + `HELLO` caps negotiation (`bit10`/`bit20`) + 4096 B 3-phase RPC + 16-slot NVS idempotent receipts | **Zero Wi-Fi provisioning** + native panel + 1:1 Device Bot + disconnect-safe idempotency | [`ble-link.md`](spec/device/v1/ble-link.md) · [`tonolink-board.md`](spec/device/v1/tonolink-board.md)<br>[`pdsh_link_wire`](firmware/components/pdsh_link_wire/) · [`esp32-reference`](firmware/esp32-reference/) |
| **Standard BLE Sensors & Tags** | **Standard BLE GATT**<br>(`implemented`) | `0x180F` Battery · `0x181A` Env<br>`0x180A` Device Info · `0x1802` Alert | System BLE + per-device Read / Alert toggles inside the app | **Zero JSON / MCP code** — exposed directly via `ble_devices` / `ble_read` / `ble_alert` | [`docs/ble-devices.md`](docs/ble-devices.md)<br>[`ble-standard-device`](examples/ble-standard-device/) |
| **Android TV / Set-Top Box / Projector** | **Wireless TCP/IP ADB**<br>(`implemented`) | LAN **`TCP 5555`** + Bonjour (`_androidtvremote2._tcp`, `_googlecast._tcp`) & bounded subnet probe | On-phone RSA keypair + one-time TV remote prompt | **Stock firmware, no companion app**; `android_*` tools + screenshot vision loop + 60 Hz gyro air mouse | [`docs/android-adb.md`](docs/android-adb.md) |
| **Mac / PC Workspace** | **`pclink-v1`**<br>(`P28`, frozen spec) | One-line terminal installer + QR / manual pairing code | Single-use screen secret (`pair.auth`) + end-to-end encrypted relay | Drive PC DSH sessions, shell, files & approvals directly from your phone | [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md) |
| **Xiaozhi Firmware Boards** | **`xiaozhi-firmware-v1`**<br>(iOS DEBUG) | LAN Wi-Fi OTA relay (`http://<phone-ip>:8781/xiaozhi/ota/`) | Private LAN peer allow-list; uses upstream Xiaozhi OTA format unmodified | Edit, compile offline on phone, and OTA-flash boards wirelessly | [`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md) |
| **Remote MCP / Mail / SSH** | **Native & Remote MCP**<br>(`P05`) | `https://.../mcp` (OAuth 2.1 PKCE / Bearer), IMAPS/SMTPS, native SSH/SCP | Secrets stored exclusively in Keychain / Keystore, injected per exact `scheme+host+port+path` | Connect GitHub, cloud docs, mailboxes & Linux hosts into any Bot | [`native-mcp.md`](spec/v1/native-mcp.md) · [`docs/native-ssh.md`](docs/native-ssh.md) |

---

### 1.2 `open-device-v1`: LAN HTTPS MCP & Three Pairing Flows

Any networked device needs just **4 minimal steps** to become a first-class open device:

1. **Persistent Identity & Self-Signed Leaf Certificate (no public CA)**:
   - Persist a lowercase UUID v4 `device_id`, canonical hostname `H` (e.g. `pdsh-a1b2c3.local`), a 32–128 byte printable ASCII `token`, and an **ECDSA P-256 X.509 v3 self-signed leaf certificate** (`SAN dNSName == H`, `CA:FALSE`, validity `2025-01-01`–`2049-12-31` for RTC-less MCUs). Keep this identity across Wi-Fi router changes so paired phones reconnect seamlessly.
2. **Deliver the Compact Enrollment Bundle (`pdsh-enroll-v1`, ≤ 512 B closed JSON)**:
   ```json
   {"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"<32-to-128-printable-ascii>"}
   ```
   - **BLE + Wi-Fi**: Improv Wi-Fi (`0x4677`) button auth + encrypted companion characteristic `5DBD7001-9E78-42D4-854F-DE5EBBFFA363` (one-shot read, 60 s window).
   - **Wi-Fi Only**: Render the JSON as a QR code on-screen or on the enclosure.
   - **Zero-QR On-Device Tap (`pdsh-lan-pair-v1`)**: Phone sends `POST /pair/request` with an ephemeral 128-bit `pairSecret` over TLS → user taps **Allow** on the device screen → `POST /pair/poll` returns the enrollment bundle once while the phone verifies the live TLS leaf SPKI pin matches.
3. **Serve `POST /mcp` (Streamable HTTP JSON-RPC 2.0)**:
   - Reject any request carrying an `Origin` header (`403 Forbidden` against DNS Rebinding).
   - Enforce TLS 1.2+, `SNI == H`, `Host == H[:port]`, and constant-time `Authorization: Bearer <token>`.
   - Implement `initialize`, `notifications/initialized`, `ping`, `tools/list` (≤ 64 tools), and `tools/call`.
4. **Return `device.meta` & Closed JSON Schemas → Instant Native UI**:
   - `device.meta` supplies the display `title`, `chip`, `fw_version`, `caps`, and optional 24×24 vector `logo`.
   - `tools/list` schemas automatically render native controls ([`device-panel.md`](spec/device/v1/device-panel.md)): `boolean` → **Toggle**, `integer`/`number` with bounds → **Slider**, `string` with `enum` → **Picker**.

---

### 1.3 `ble-link-v1` Pure BLE Tool RPC & Standard GATT

- **Standard BLE GATT (zero JSON)**: expose Battery (`0x180F`/`0x2A19`), Environment (`0x181A`/`0x2A6E` & `0x2A6F`), Device Info (`0x180A`), or Immediate Alert (`0x1802`/`0x2A06`) to connect directly via `ble_devices` / `ble_read` / `ble_alert`.
- **`ble-link-v1` Fragmented RPC** (reusable C core in [`firmware/components/pdsh_link_wire`](firmware/components/pdsh_link_wire/)): advertise `6e400100-7f1b-4c5a-9a1e-786c696e6b00` (without `0x4677`), negotiate `PDSH_TOOLS` in `HELLO`/`HELLO_ACK`, and execute up to 4096 B JSON RPCs over `0x54 UPLOAD` → `0x55 COMMIT` → `0x56 RESULT` with NVS-backed idempotent receipts so BLE drops never replay actuator writes.

---

### 1.4 Optional Open-Device Extensions

All extensions mount on the same SPKI-pinned HTTPS server (or standard Omi BLE audio GATT) with zero plaintext ports:

| Extension | Status | Declaration / Route | Purpose | Spec |
| :--- | :---: | :--- | :--- | :--- |
| **Metalio ELF App Install** (`metalio-elf-app-v1`) | `implemented` | `caps: ["metalio_elf_app"]`, `POST /metalio/apps/upload` | Compile RISC-V `.elf` apps offline on phone via WASI LLVM and wirelessly install to SD card with approval | [`metalio-elf-app.md`](spec/device/v1/metalio-elf-app.md) |
| **Versioned Device Skills** (`pdsh-device-skill/1`) | `implemented` | `device.skills` tool in `tools/list` | Deliver versioned hardware authoring guidance to the bound Device Bot without elevating permissions | [`device-skills.md`](spec/device/v1/device-skills.md) |
| **Dual-Slot Wireless OTA** (`open-device-ota-v1`) | `draft` | `caps: ["ota"]`, `POST /ota/upload` | Stream SHA-256 & chip-verified firmware into inactive OTA slot with automatic rollback safety | [`open-device-ota.md`](spec/device/v1/open-device-ota.md) |
| **Open Hardware Audio** (`open-device-audio-v1`) | `draft` | `caps: ["audio_in"]`, `GET /audio/stream` (RFC 7845 Ogg Opus / L16) or Omi BLE `19B10000-...` | Pipe external hardware mics into on-phone meeting recording, live captions & summaries | [`open-device-audio.md`](spec/device/v1/open-device-audio.md) |

---

## 2. Core Capabilities

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-welcome.png" width="210" alt="XiaoZhi Bot welcome screen"><br>
      <sub><b>Interactive 3D Bot Companion</b><br>Customizable styles &amp; live reactions</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="Multi-Bot drawer"><br>
      <sub><b>Multi-Bot &amp; "My Devices" Hub</b><br>Isolated workspaces, memory &amp; routines</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-info.png" width="210" alt="Bot appearance customization"><br>
      <sub><b>Custom Personas &amp; Permissions</b><br>Per-Bot memory, schedules &amp; audit logs</sub>
    </td>
  </tr>
</table>

- **Multi-Bot Collaboration & Durable Workspaces**: ships with **XiaoZhi Bot** and **My Devices** (`device-hub`), plus unlimited user Bots with isolated files, memory, scheduled routines, and inter-Bot task delegation.
- **Conversational Discovery & 1:1 Isolated Device Bots**: ask *"find nearby devices"* in chat to scan BLE, LAN open devices, and Android TVs simultaneously; every bound unit gets its own isolated Device Bot.
- **On-Device WASI LLVM Builds & Native Control Panels**: generate native UI controls from JSON Schema and compile/install hardware apps offline on the phone.
- **Voice, Meeting Captions & Office Connectors**: streaming voice I/O, multi-source meeting recording & live transcription, native IMAPS/SMTPS mail, OAuth 2.1 remote MCP, controlled built-in Agent Browser, and SHA-256-bound once-only approval cards for sensitive writes.

---

## 3. Architecture & Cross-Platform Protocol Baseline

Phone DSH pairs **one platform-independent contract tree ([`spec/`](spec/README.md))** with native hosts on **iOS (Swift 6)**, **Android (Kotlin + Compose, including embeddable `com.phonedsh:lib` AAR)**, and experimental **HarmonyOS**. All platforms share the pinned official DSH Worker image (`0.2.2-rc.1`), TypeScript plugins, and the Rust read-only accelerator workspace (`shell/`).

![Phone DSH architecture](docs/assets/architecture-en.svg)

![Hardware and 1:1 device session plane](docs/assets/device-plane-en.svg)

- **Strict Credential Isolation**: the Web Worker cannot open raw external sockets and never sees API keys, mail secrets, OAuth tokens, or device Bearer tokens. Credentials stay in Keychain / Keystore and are injected by the native loopback gateway (`127.0.0.1`) only for exact `scheme + host + port + path` matches.
- **In-Memory VFS + Crash-Recoverable WAL**: every mutation carries a monotonic `mseq` persisted to the host WAL (`F_FULLFSYNC` + atomic epoch manifests) so OS jetsam kills or power loss recover cleanly.
- **Rust Read-Only Accelerators (`xz-shell`)**: path-sandboxed `rg`, `jaq`/`jq`, and `tree-sitter` exposed via C ABI (`XCFramework`) on Apple and JNI on Android, bounded in output and cancellable mid-flight.
- **Protocol Registry**: see [`spec/README.md`](spec/README.md) for the authoritative registry covering `P01` Channel, `P02` WAL, `P05` Gateway & Native MCP, `P07` Open Hardware & Device Protocols, `P25–P27` Bot EventLog/Tools/Rows, and `P28` PCLink.

---

## 4. Quick Start

### Try Without Hardware (30 s Python Mock Device)

```bash
python3 examples/lan-mcp-device/test_discovery.py
python3 examples/lan-mcp-device/test_server.py
```

### Build from Source (iOS & Android)

Requirements: Node.js ≥ 24.9, pnpm, pinned DSH checkout ([`plugins/dsh-pin.json`](plugins/dsh-pin.json)); Xcode 26+ & XcodeGen for iOS 17+; JDK 17+ & Android SDK (API 26–35) for Android.

```bash
# 1. Fetch & build the pinned unmodified DSH checkout
export PDSH_DSH_CHECKOUT="$PWD/../deepseek-harness"
git clone https://github.com/deepseek-ai/deepseek-harness "$PDSH_DSH_CHECKOUT"
git -C "$PDSH_DSH_CHECKOUT" checkout 66491b05e3f05ad35bcdd4f6cd7ed26041d9e3db
(cd "$PDSH_DSH_CHECKOUT" && export CI=true LEFTHOOK=0 && pnpm install --frozen-lockfile && pnpm build)
mkdir -p "$HOME/.config/phone-dsh" && echo "$PDSH_DSH_CHECKOUT" > "$HOME/.config/phone-dsh/dsh-checkout"
(cd plugins && npm ci) && node plugins/scripts/dsh-checkout.mjs --verify

# 2. Pack the shared Worker bundle
bash scripts/ci/build-web-dist.sh --source "$PDSH_DSH_CHECKOUT" --store /tmp/phone-dsh-pnpm-store
examples/probe-app/scripts/copy-bundle-assets.sh --checkout "$PDSH_DSH_CHECKOUT" --force

# 3. Build iOS Simulator app
(cd examples/probe-app && xcodegen generate && \
  xcodebuild -scheme PhoneDSHProbe -destination 'generic/platform=iOS Simulator' build CODE_SIGNING_ALLOWED=NO)

# 4. Build Android Debug APK
(cd android && ./gradlew :app:assembleDebug)

# 5. Run cross-platform protocol & golden-vector gates
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-spec,phone-plugins,phone-sdk,phone-no-dsh-patch
```

---

## 5. Repository Map, Security & Community

| Zone | Path | Contents |
| :--- | :--- | :--- |
| **Contracts** | [`spec/`](spec/README.md) | Normative cross-language specs, JSON Schemas & golden vectors (`v1/`, `device/v1/`, `bot/v1..v2/`, `pclink/v1/`) |
| **Firmware** | [`firmware/`](firmware/) | Reusable ESP-IDF `pdsh_open_device` component, `pdsh_link_wire` C codec & ESP32 reference firmware |
| **iOS Host** | [`Sources/PhoneDSH*`](Sources/), [`examples/probe-app/`](examples/probe-app/) | Swift 6 SDK modules, SwiftUI app & XCTest suites (`Tests/`) |
| **Android Host** | [`android/`](android/README.md) | Kotlin + Jetpack Compose host, example APK, publishable `com.phonedsh:lib` AAR & JNI bridge |
| **Worker & Rust** | [`plugins/`](plugins/), [`shell/`](shell/README.md) | Unmodified DSH plugin layer, packer & Rust `xz-shell` (`rg` / `jaq` / `tree-sitter`) |
| **Examples & Docs** | [`examples/`](examples/), [`docs/`](docs/architecture.md) | Python LAN MCP & Metalio open-device simulators, BLE samples & architecture docs |

- **Local-First & Zero Telemetry**: workspaces, WAL logs, and credentials remain strictly on-device; requests go only to your configured model provider or explicitly paired hardware/MCP endpoints. Report vulnerabilities privately via GitHub **Security → Report a vulnerability**.
- **Contributing & License**: see [`CONTRIBUTING.md`](CONTRIBUTING.md). Licensed under **[MIT](LICENSE)** (© 2026 Xiaozhi & Tono AI Team); third-party notices in [NOTICE](NOTICE), [plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md), and [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md).
- **Community QQ Group**: **`714985308`**

<p align="center">
  <img src="docs/assets/qq-group-714985308.png" alt="Phone DSH community QQ group 714985308" width="260">
</p>
