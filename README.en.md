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
  <strong><a href="#open-hardware-integration">Open Hardware</a></strong> ·
  <a href="#bot-capabilities">Bot Capabilities</a> ·
  <a href="#architecture-and-protocol-baseline">Architecture</a> ·
  <a href="#build-from-source">Build</a> ·
  <a href="#repository-and-community">Repository</a>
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

## Open Hardware Integration

Inspired by [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) MCP hardware control, any device implementing one of the public protocols below is automatically discovered, paired, and bound to its own 1:1 Device Bot with no custom mobile companion app.

![XiaoZhi Bot Open Hardware Integration](docs/assets/protocols-overview-en.svg)

### Choose a Protocol

| Your Hardware | Protocol | Connection & Capabilities | Spec & Reference |
| :--- | :--- | :--- | :--- |
| Wi-Fi / LAN hardware: ESP32, E-Ink boards, Raspberry Pi, Linux services | **`open-device-v1`** | mDNS discovery, BLE setup / QR / on-device tap pairing, self-signed HTTPS MCP tool calls | [Spec](spec/device/v1/open-device.md) · [ESP32 Component](firmware/components/pdsh_open_device/) · [Python Example](examples/lan-mcp-device/) |
| Pure BLE custom hardware: no-Wi-Fi ESP32, nRF52, wearables | **`ble-link-v1`** | Direct BLE without Wi-Fi setup, large-payload tool RPC and disconnect-safe idempotency | [Spec](spec/device/v1/ble-link.md) · [C Codec](firmware/components/pdsh_link_wire/) · [ESP32 Firmware](firmware/esp32-reference/) |
| Standard BLE sensors & tags | **Standard BLE GATT** | Zero JSON code; direct battery, temperature/humidity, device info, and alert access | [Guide](docs/ble-devices.md) · [Sample](examples/ble-standard-device/) |
| Android TV, set-top boxes & projectors | **Wireless ADB** | Enable network ADB on LAN and confirm once on TV for vision, remote keys, and air mouse | [Guide](docs/android-adb.md) |

### How `open-device-v1` Works

1. **Persistent Identity**: generate a fixed device ID, self-signed leaf certificate, and `Bearer` token once on first boot, keeping them across Wi-Fi router changes.
2. **Initial Pairing**: hand the certificate fingerprint and token to the phone via BLE Improv setup, a QR code, or tapping **Allow** on the device screen.
3. **Standard MCP Endpoint**: advertise `_pdsh-mcp._tcp` over mDNS and serve MCP plus `device.meta` at `POST /mcp` to return the display title, vector icon, and tool list. The phone pins the certificate and creates an isolated 1:1 Device Bot.
4. **Optional Extensions**: mount on the same HTTPS endpoint with no extra ports:
   - [`metalio-elf-app-v1`](spec/device/v1/metalio-elf-app.md): compile RISC-V `.elf` apps offline on the phone and install wirelessly after approval
   - [`device.skills`](spec/device/v1/device-skills.md): deliver versioned hardware authoring guides to the bound Device Bot
   - [`open-device-ota-v1`](spec/device/v1/open-device-ota.md) draft: dual-slot wireless firmware updates
   - [`open-device-audio-v1`](spec/device/v1/open-device-audio.md) draft: stream external hardware mics into meeting recording and live captions

The LAN Wi-Fi OTA relay spec for upstream Xiaozhi firmware boards is in [`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md). Full wire formats, error codes, and shared test vectors live in [`spec/device/v1/`](spec/device/v1/).

### Try It Quickly

Run the Python mock open device with no hardware required:

```bash
python3 examples/lan-mcp-device/test_discovery.py
python3 examples/lan-mcp-device/test_server.py
```

See [`examples/metalio-open-device/`](examples/metalio-open-device/) for on-device tap pairing and `device.skills`, or flash the pure BLE ESP32 reference firmware:

```bash
cd firmware/esp32-reference && idf.py set-target esp32s3 && idf.py build flash monitor
```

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

- **Credential Isolation**: the Web Worker cannot open raw external sockets and never receives real keys. API keys, mail secrets, OAuth tokens, and hardware `Bearer` tokens remain in Keychain or Keystore and are injected by the `127.0.0.1` loopback gateway only on exact target matches.
- **In-Memory VFS + WAL Recovery**: file mutations run in memory and stream over an ordered binary channel to the host WAL with atomic durability so OS kills or power loss recover cleanly.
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
