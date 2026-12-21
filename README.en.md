<p align="right">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <img src="docs/assets/logo.png" alt="XiaoZhi Bot" width="144">
</p>

<h1 align="center">XiaoZhi Bot</h1>

<p align="center">
  <strong>Local AI Bot &amp; Open Hardware Hub for iOS, Android, and HarmonyOS</strong><br>
  <sub>Open-sourced by Xiaozhi &amp; Tono AI Team · Open hardware integration protocols · Multi-Bot workspaces</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755"><img src="https://img.shields.io/badge/App%20Store-iOS-000000?style=for-the-badge&amp;logo=apple&amp;logoColor=white&amp;labelColor=1F2937" alt="App Store iOS"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/Android-APK-16A34A?style=for-the-badge&amp;logo=android&amp;logoColor=white&amp;labelColor=1F2937" alt="Android APK"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/HarmonyOS-HAP-0A59F7?style=for-the-badge&amp;logo=harmonyos&amp;logoColor=white&amp;labelColor=1F2937" alt="HarmonyOS HAP"></a>
  <img src="https://img.shields.io/badge/Google%20Play-Coming%20Soon-94A3B8?style=for-the-badge&amp;logo=googleplay&amp;logoColor=white&amp;labelColor=64748B" alt="Google Play Coming Soon">
</p>

<p align="center">
  <strong><a href="#open-hardware-protocols">Open Hardware Protocols</a></strong> ·
  <a href="#open-device-v1-pairing-and-server-contract">open-device-v1</a> ·
  <a href="#ble-link-v1-and-standard-ble-gatt">ble-link-v1</a> ·
  <a href="#optional-hardware-extensions">Extensions</a> ·
  <a href="#hardware-examples">Examples</a> ·
  <a href="#bot-capabilities">Bot Capabilities</a> ·
  <a href="#architecture-and-protocol-baseline">Architecture</a> ·
  <a href="#build-from-source">Build</a>
</p>

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-chat.png" width="225" alt="XiaoZhi Bot chat"><br>
      <sub><b>XiaoZhi Bot Chat</b><br>Local workspace &amp; multi-turn execution</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-devices.png" width="225" alt="Open hardware discovery"><br>
      <sub><b>Open Hardware Discovery</b><br>Exact protocol signature filtering</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="225" alt="Office and remote connectors"><br>
      <sub><b>Office &amp; Remote Connectors</b><br>Mail · GitHub · Docs · Remote MCP</sub>
    </td>
  </tr>
</table>

> Independent open-source project not affiliated with or endorsed by DeepSeek. Bot turns run unmodified DeepSeek Harness `0.2.2-rc.1` pinned in [`plugins/dsh-pin.json`](plugins/dsh-pin.json). Selected mascot and artwork assets are excluded from the MIT license; see [NOTICE](NOTICE).

---

## Open Hardware Protocols

Inspired by [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) MCP hardware control, any device implementing one of the public protocols below is discovered, verified, and bound into a dedicated 1:1 Device Bot. Normative specs, JSON Schemas, and shared golden vectors live in [`spec/`](spec/README.md).

![XiaoZhi Bot Open Hardware Protocols](docs/assets/protocols-overview-en.svg)

### Hardware Protocol Matrix

Discovery surfaces only devices matching a supported signature and filters out unrelated BLE and LAN traffic:

| Target Hardware | Protocol & Status | Discovery Signature / Entry | Security & Trust Model | Spec & Reference |
| :--- | :--- | :--- | :--- | :--- |
| Wi-Fi hardware & LAN services: ESP32-C3/S3/S31, E-Ink boards, Raspberry Pi, Linux services | **`open-device-v1`**<br>`lan-mcp-v1`<br>`implemented` | mDNS **`_pdsh-mcp._tcp.local.`**<br>SRV → canonical `H:<port>`<br>TXT: **`profile=pdsh-mcp-1`** | Self-signed ECDSA P-256 TLS 1.2+ **fail-closed SPKI pinning** + `Bearer` token; Improv BLE `0x4677`, QR, or `pdsh-lan-pair-v1` tap-to-pair | [`open-device.md`](spec/device/v1/open-device.md) · [`lan-mcp.md`](spec/device/v1/lan-mcp.md)<br>[`pdsh_open_device`](firmware/components/pdsh_open_device/) · [`lan-mcp-device`](examples/lan-mcp-device/) |
| Pure BLE custom-tool hardware: no-Wi-Fi ESP32, nRF52, battery nodes, wearables | **`ble-link-v1`**<br>`implemented` | BLE **PDSH Link Service**:<br>`6e400100-7f1b-4c5a-9a1e-786c696e6b00`<br>without `0x4677` | Bonded encrypted BLE + `HELLO` caps negotiation + 4096 B 3-phase RPC + 16-slot NVS idempotent receipts | [`ble-link.md`](spec/device/v1/ble-link.md) · [`tonolink-board.md`](spec/device/v1/tonolink-board.md)<br>[`pdsh_link_wire`](firmware/components/pdsh_link_wire/) · [`esp32-reference`](firmware/esp32-reference/) |
| Standard BLE sensors & tags | **Standard BLE GATT**<br>`implemented` | GATT Services: `0x180F` Battery, `0x181A` Env, `0x180A` Device Info, `0x1802` Alert | System BLE + per-device Read and Alert switches inside the app | [`docs/ble-devices.md`](docs/ble-devices.md)<br>[`ble-standard-device`](examples/ble-standard-device/) |
| Android TV, set-top boxes & projectors | **Wireless TCP/IP ADB**<br>`implemented` | LAN **`TCP 5555`** combined with Bonjour `_androidtvremote2._tcp` / `_googlecast._tcp` and bounded subnet probe | On-phone RSA keypair handshake + one-time TV remote confirmation | [`docs/android-adb.md`](docs/android-adb.md) |

---

### `open-device-v1` Pairing and Server Contract

1. **Persistent Identity & Self-Signed Leaf Certificate**:
   - Store a fixed lowercase UUID v4 `device_id`, canonical hostname `H` such as `pdsh-a1b2c3.local`, a 32–128 byte printable ASCII `token`, and an **ECDSA P-256 X.509 v3 self-signed leaf certificate** with `SAN dNSName == H`, `BasicConstraints = CA:FALSE`, and validity `2025-01-01` through `2049-12-31` for RTC-less MCUs.
   - Keep the certificate and `token` across Wi-Fi router changes so paired phones reconnect directly; regenerate only on factory reset.
2. **Three Initial Trust Flows**: all three deliver a closed JSON enrollment bundle `pdsh-enroll-v1` within 512 bytes:
   ```json
   {"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"<32-to-128-printable-ascii>"}
   ```
   - **BLE + Wi-Fi**: advertise Improv Wi-Fi `0x4677`, confirm with a physical button press, then serve the bundle once over encrypted companion characteristic `5DBD7001-9E78-42D4-854F-DE5EBBFFA363` with a 60-second expiry.
   - **Wi-Fi with Display or Label**: encode the JSON bundle as a QR code for phone scanning.
   - **On-Device Tap `pdsh-lan-pair-v1`**: phone calls `POST /pair/request` over TLS with an ephemeral 128-bit `pairSecret`; user taps **Allow** on the device screen; phone polls `POST /pair/poll` once and verifies the live TLS leaf SPKI matches `candidatePin`.
3. **`POST /mcp` JSON-RPC 2.0 Gates**:
   - Reject any request containing an `Origin` header with `403 Forbidden` to block browser DNS Rebinding.
   - Enforce TLS 1.2+, `SNI == H`, `Host == H[:port]`, and constant-time `Authorization: Bearer <token>`, returning `401` on failure.
   - Implement `initialize`, `notifications/initialized`, `ping`, `tools/list` up to 64 tools, and `tools/call`.
4. **`device.meta` & 1:1 Device Bot**:
   - `device.meta` returns `title`, `chip`, `fw_version`, `caps`, and an optional 24×24 vector `logo`; see [`open-device.md` §4](spec/device/v1/open-device.md).
   - Closed JSON Schemas from `tools/list` are mounted into the bound 1:1 Device Bot; see [`device-bot.md`](spec/device/v1/device-bot.md).

---

### `ble-link-v1` and Standard BLE GATT

Standard BLE GATT peripherals need no JSON or MCP code and connect directly via `ble_devices`, `ble_read`, and `ble_alert`:

| Capability | Service UUID | Characteristic UUID | Encoding |
| :--- | :---: | :---: | :--- |
| Battery Level | `0x180F` | `0x2A19` | `uint8` from `0..100%` |
| Temperature & Humidity | `0x181A` | `0x2A6E` / `0x2A6F` | Little-endian `sint16` in `0.01 °C` / `uint16` in `0.01%` |
| Manufacturer & Model | `0x180A` | `0x2A29` / `0x2A24` | UTF-8 strings |
| Immediate Alert | `0x1802` | `0x2A06` | Single byte: `0` off, `1` mild, `2` high |

Custom BLE tool peripherals implement `ble-link-v1` with the reusable C codec in [`firmware/components/pdsh_link_wire`](firmware/components/pdsh_link_wire/):

- **GATT Service**: Primary Service `6e400100-7f1b-4c5a-9a1e-786c696e6b00` with `ctl_rx` `...0101`, `ctl_tx` `...0102`, and reserved `audio_up` `...0103`.
- **Framing & Negotiation**: `op:u8 | req_id:u16 LE | len:u16 LE | payload ≤ 505 B | crc16_ccitt_false:u16 LE`, fragmented to `ATT_MTU`; `HELLO` `bit10` and `HELLO_ACK` `bit20` plus `"PDSH"` trailer negotiate up to 4096 B JSON RPCs.
- **Disconnect-Safe Idempotency**: writes run `0x54 UPLOAD` → `0x55 COMMIT` carrying `request_id` and 64-bit `idem_key` → `0x56 RESULT`; receipts persist in 16 NVS slots before actuator writes so reconnects never replay side effects.

---

### Optional Hardware Extensions

All extensions reuse the same SPKI-pinned HTTPS server and Bearer authentication on `open-device-v1` without plaintext ports:

| Extension | Status | Declaration & Route | Purpose | Spec |
| :--- | :---: | :--- | :--- | :--- |
| **`metalio-elf-app-v1`** | `implemented` | `caps: ["metalio_elf_app"]`<br>`POST /metalio/apps/upload` + `metalio.*` | Compile RISC-V `.elf` apps offline on phone via WASI LLVM and install wirelessly to SD card after approval | [`metalio-elf-app.md`](spec/device/v1/metalio-elf-app.md) |
| **`pdsh-device-skill/1`** | `implemented` | `device.skills` in `tools/list` | Deliver versioned hardware authoring skills to the bound Device Bot without elevating approval boundaries | [`device-skills.md`](spec/device/v1/device-skills.md) |
| **`open-device-ota-v1`** | `draft` | `caps: ["ota"]`<br>`POST /ota/upload` | Stream `X-PDSH-Chip` and `X-PDSH-SHA256` verified firmware into the inactive OTA slot with automatic rollback | [`open-device-ota.md`](spec/device/v1/open-device-ota.md) |
| **`open-device-audio-v1`** | `draft` | `caps: ["audio_in"]`<br>`GET /audio/stream` or Omi BLE `19B10000-...` | Pipe RFC 7845 Ogg Opus / L16 or BLE audio streams from external mics into on-phone meeting recording and live captions | [`open-device-audio.md`](spec/device/v1/open-device-audio.md) |

The iOS DEBUG LAN Wi-Fi OTA relay spec for upstream Xiaozhi firmware boards is documented in [`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md).

---

### Hardware Examples

- **ESP32 Wi-Fi component**: [`firmware/components/pdsh_open_device`](firmware/components/pdsh_open_device/) handles NVS identity, mDNS, TLS `/mcp`, and `device.meta` on ESP-IDF v5.5 / v6.x for ESP32-C3 / S3 / S31.
- **Pure BLE ESP32 reference**:
  ```bash
  cd firmware/esp32-reference && idf.py set-target esp32s3 && idf.py build flash monitor
  ```
- **Python mock open devices**:
  ```bash
  python3 examples/lan-mcp-device/test_discovery.py
  python3 examples/lan-mcp-device/test_server.py
  ```
  See [`examples/metalio-open-device/`](examples/metalio-open-device/) for the `pdsh-lan-pair-v1` and `device.skills` mock server.

---

## Bot Capabilities

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-welcome.png" width="210" alt="XiaoZhi Bot welcome screen"><br>
      <sub><b>3D Bot &amp; Voice Wake</b><br>Customizable styles &amp; live state reactions</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="Multi-Bot drawer"><br>
      <sub><b>Multi-Bot Drawer</b><br>Built-in XiaoZhi Bot &amp; My Devices</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-info.png" width="210" alt="Bot customization"><br>
      <sub><b>Custom Bot Settings</b><br>Scoped memory, permissions &amp; routines</sub>
    </td>
  </tr>
</table>

- **Multi-Bot Workspaces**: ships with **XiaoZhi Bot** and **My Devices**, plus custom user Bots. Each Bot holds its own directory, chat history, memory, and scheduled routines, and can delegate asynchronous tasks to peer Bots.
- **Conversational Hardware Control & 1:1 Device Bots**: ask in chat to scan nearby BLE, LAN open devices, and Android TVs simultaneously. Each paired unit binds to an isolated 1:1 Device Bot so multiple units never collide.
- **Offline WASI LLVM Builds & Device Skills**: load versioned `device.skills` guides and compile/install RISC-V `.elf` hardware apps offline on the phone after confirmation.
- **Voice Chat & Meeting Transcription**: streaming voice conversations plus multi-source meeting recording, live floating captions, and summaries from phone, Bluetooth, or external hardware mics.
- **Office & Remote Connectors**: built-in `P05` support for IMAPS/SMTPS mail, GitHub, Tencent Docs, OAuth 2.1 / Bearer remote MCP servers, and native SSH/SCP; see [`native-mcp.md`](spec/v1/native-mcp.md) and [`docs/native-ssh.md`](docs/native-ssh.md).
- **Computer Pairing `pclink-v1`**: separate `P28` contract for pairing Mac / PC terminals via QR code over an end-to-end encrypted relay to run desktop sessions, shell commands, and workspace edits; see [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md).
- **Phone Tools & Once-Only Write Approvals**: controlled access to calendar, reminders, photos, and the built-in browser; read queries execute automatically while writes require a SHA-256-bound once-only foreground confirmation card.

---

## Architecture and Protocol Baseline

XiaoZhi Bot maintains one cross-language contract tree under [`spec/`](spec/README.md) implemented across iOS, Android, and experimental HarmonyOS hosts, sharing the same Worker bundle, TypeScript plugins, and Rust read-only accelerator `xz-shell`.

![XiaoZhi Bot architecture](docs/assets/architecture-en.svg)

![Hardware and 1:1 device session plane](docs/assets/device-plane-en.svg)

- **Credential Isolation**: the Web Worker cannot open raw external sockets and never receives real keys. API keys, mail secrets, OAuth tokens, and hardware `Bearer` tokens remain in Keychain or Keystore and are injected by the `127.0.0.1` loopback gateway only on exact `scheme + host + port + path` matches.
- **In-Memory VFS + WAL Recovery**: file mutations run in memory and stream with monotonic `mseq` over an ordered binary channel to the host WAL with atomic durability so OS kills or power loss recover cleanly.
- **Rust Read-Only Accelerator `xz-shell`**: [`shell/`](shell/README.md) provides path-sandboxed `rg`, `jaq`/`jq`, and `tree-sitter` over C ABI on Apple and JNI on Android with bounded output and cancellation.
- **Protocol Registry**: [`spec/README.md`](spec/README.md) tracks `P01` Channel, `P02` WAL, `P05` Gateway & Native MCP, `P07` Open Hardware & Device Protocols, `P25–P27` Bot EventLog / Tools / Rows, and `P28` PCLink.

---

## Build from Source

Requirements: Node.js ≥ 24.9, pnpm, pinned upstream DSH checkout [`plugins/dsh-pin.json`](plugins/dsh-pin.json); Xcode 26+ & XcodeGen for iOS 17+; JDK 17+ & Android SDK API 26–35 for Android.

```bash
# 1. Fetch & build pinned upstream DeepSeek Harness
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

# 5. Run cross-platform protocol gates
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-spec,phone-plugins,phone-sdk,phone-no-dsh-patch
```

---

## Repository Map, Security & Community

| Zone | Path | Contents |
| :--- | :--- | :--- |
| Contracts | [`spec/`](spec/README.md) | Cross-language specs, JSON Schemas & shared golden vectors |
| Firmware | [`firmware/`](firmware/) | ESP-IDF `pdsh_open_device` component, `pdsh_link_wire` C codec & ESP32 reference |
| iOS Host | [`Sources/`](Sources/), [`examples/probe-app/`](examples/probe-app/) | Swift 6 SDK modules, SwiftUI app & XCTest suites in `Tests/` |
| Android Host | [`android/`](android/README.md) | Kotlin + Jetpack Compose host, `:app` APK, embeddable `com.phonedsh:lib` AAR & JNI |
| Worker & Rust | [`plugins/`](plugins/), [`shell/`](shell/README.md) | TypeScript plugin tree, packer & Rust `xz-shell` |
| Examples & Docs | [`examples/`](examples/), [`docs/`](docs/architecture.md) | Python LAN MCP / Metalio mock servers, BLE samples & architecture docs |

- **Local Data & Zero Telemetry**: workspaces, WAL logs, and credentials stay on-device; requests go only to configured model providers or explicitly bound hardware and MCP endpoints. Report vulnerabilities privately via GitHub **Security → Report a vulnerability**.
- **License**: [MIT](LICENSE); third-party notices and excluded assets in [NOTICE](NOTICE), [plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md), and [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md). Contributions follow [`CONTRIBUTING.md`](CONTRIBUTING.md).
- **Community**: QQ Group `714985308`

<p align="center">
  <img src="docs/assets/qq-group-714985308.png" alt="XiaoZhi Bot QQ group 714985308" width="260">
</p>
