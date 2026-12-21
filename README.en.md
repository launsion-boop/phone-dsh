<p align="right">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <img src="docs/assets/logo.png" alt="XiaoZhi Bot" width="144">
</p>

<h1 align="center">XiaoZhi Bot</h1>

<p align="center">
  <strong>Local AI Bot &amp; Open Hardware Hub on Your Phone</strong><br>
  <sub>Open-sourced by Xiaozhi &amp; Tono AI Team · Open hardware integration protocols · Multi-Bot workspaces</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755"><img src="https://img.shields.io/badge/App%20Store-iOS-000000?style=for-the-badge&amp;logo=apple&amp;logoColor=white&amp;labelColor=1F2937" alt="App Store iOS"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/Android-APK-16A34A?style=for-the-badge&amp;logo=android&amp;logoColor=white&amp;labelColor=1F2937" alt="Android APK"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/HarmonyOS-HAP-0A59F7?style=for-the-badge&amp;logo=harmonyos&amp;logoColor=white&amp;labelColor=1F2937" alt="HarmonyOS HAP"></a>
  <img src="https://img.shields.io/badge/Google%20Play-Coming%20Soon-94A3B8?style=for-the-badge&amp;logo=googleplay&amp;logoColor=white&amp;labelColor=64748B" alt="Google Play Coming Soon">
</p>

<p align="center">
  <strong><a href="#open-hardware-integration">Open Hardware</a></strong> ·
  <a href="#bot-capabilities">Bot Capabilities</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#build-from-source">Build</a> ·
  <a href="#repository-and-community">Repository</a>
</p>

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-chat.png" width="225" alt="XiaoZhi Bot main chat"><br>
      <sub><b>XiaoZhi Bot Chat</b><br>Hardware control, task steps &amp; next actions</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-devices.png" width="225" alt="Open hardware discovery"><br>
      <sub><b>Open Hardware Discovery</b><br>Open devices · BLE · PC · TV · SSH</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="225" alt="Office and remote connectors"><br>
      <sub><b>Office &amp; Remote Connectors</b><br>Mail · GitHub · Docs · Remote MCP</sub>
    </td>
  </tr>
</table>

---

## Open Hardware Integration

Any supported device implementing a protocol below is automatically discovered and paired by XiaoZhi Bot to create a dedicated Bot, enabling conversational AI control without building a separate mobile app.

![XiaoZhi Bot Open Hardware Integration](docs/assets/protocols-overview-en.svg)

### Choose a Protocol

| Your Hardware | Protocol | Connection & Capabilities | Spec & Reference |
| :--- | :--- | :--- | :--- |
| Wi-Fi / LAN hardware: ESP32, E-Ink boards, Raspberry Pi, Linux services | **`open-device-v1`** | mDNS discovery, BLE setup / QR / on-device tap pairing, self-signed HTTPS MCP tool calls | [Spec](spec/device/v1/open-device.md) · [ESP32 Component](firmware/components/pdsh_open_device/) · [Python Example](examples/lan-mcp-device/) |
| Standard BLE sensors & tags | **Standard BLE GATT** | Zero JSON code; direct battery, temperature/humidity, device info, and alert access | [Guide](docs/ble-devices.md) · [Sample](examples/ble-standard-device/) |
| Android TV, set-top boxes & projectors | **Wireless ADB** | Enable network ADB on LAN and confirm once on TV for vision, remote keys, and air mouse | [Guide](docs/android-adb.md) |

`open-device-v1` is the primary LAN hardware protocol for XiaoZhi Bot. Devices advertise on the local network, pair once via BLE setup, QR code, or an on-device tap, and expose standard MCP tools and metadata over self-signed local HTTPS without losing pairing across Wi-Fi router changes. Full wire fields, security rules, and optional extensions live in [`spec/device/v1/open-device.md`](spec/device/v1/open-device.md) and [`spec/device/v1/`](spec/device/v1/).

---

## Bot Capabilities

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="Multi-Bot and 1:1 Device Bot drawer"><br>
      <sub><b>Multi-Bot &amp; 1:1 Device Bots</b><br>Main assistant, bound devices &amp; live status</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-hardware.png" width="210" alt="Device Bot offline ELF build and write approval"><br>
      <sub><b>Offline Build &amp; Write Approval</b><br>On-device ELF builds with once-only confirmation</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-routines.png" width="210" alt="Scheduled routines and proactive briefing chat"><br>
      <sub><b>Routines &amp; Proactive Briefings</b><br>Night checks, morning digest &amp; checklist</sub>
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

## Architecture

iOS, Android, and HarmonyOS share one protocol suite and local execution core, while the native host owns permissions, storage, and hardware links. See [`docs/architecture.md`](docs/architecture.md) for details.

![XiaoZhi Bot architecture](docs/assets/architecture-en.svg)

<details>
<summary><b>Platform Matrix &amp; Protocol Registry</b></summary>

### Platform Matrix

| Dimension | iOS · Swift 6 | Android · Kotlin + Compose | HarmonyOS · Experimental |
| :--- | :--- | :--- | :--- |
| Targets | iOS 17.0+, SwiftPM `Sources/PhoneDSH*` &amp; [`examples/probe-app`](examples/probe-app/) | API 26+, Gradle `android/` with `:app` &amp; embeddable `com.phonedsh:lib` AAR | `harmony/` ArkTS &amp; Rust host bridge |
| Sandbox Host | Isolated `WKWebView` `WebContent` process with crash recovery | Isolated `Android WebView` locked to `127.0.0.1` CSP | `harmony/web` engine adapter |
| Local Toolchain | Rust `XCFramework` + WASI CPython / jq / LLVM RISC-V | Rust JNI + WASI + on-demand proot Ubuntu 24.04 in [`android/README.md`](android/README.md) | Rust `pdsh_host` ABI adapter |
| Hardware &amp; Net | `CoreBluetooth`, `Network.framework` Bonjour + SPKI Pin, native ADB/SSH | Android BLE GATT, `NsdManager` + SPKI Pin, Kotlin NIO ADB/SSH | Basic host bridge &amp; permissions |

### Protocol Registry

Full registry and shared test vectors live in [`spec/README.md`](spec/README.md):

| Domain | Normative Spec | Scope |
| :--- | :--- | :--- |
| **P01 / P02** | [`spec/v1/channel.md`](spec/v1/channel.md) · [`spec/v1/wal.md`](spec/v1/wal.md) | Host-sandbox binary channel, VFS mutations &amp; WAL recovery |
| **P05** | [`gateway-security.md`](spec/v1/gateway-security.md) · [`native-mcp.md`](spec/v1/native-mcp.md) | Egress allow-list, Keychain secret injection, native &amp; remote MCP |
| **P07** | [`spec/device/v1/`](spec/device/v1/) | `open-device-v1`, `lan-mcp`, `device-bot`, `device-skills`, `metalio-elf-app` |
| **P25 – P27** | [`spec/bot/v1/README.md`](spec/bot/v1/README.md) · [`spec/bot/v2/README.md`](spec/bot/v2/README.md) | Bot event log, tool &amp; approval policies, memory, routines &amp; cards |
| **P28** | [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md) | Phone ↔ Mac / PC pairing &amp; end-to-end encrypted relay |

</details>

---

## Build from Source

<details>
<summary><b>Requirements &amp; Build Commands</b></summary>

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

</details>

---

## Repository and Community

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
