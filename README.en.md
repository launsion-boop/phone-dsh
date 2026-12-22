<p align="right">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <img src="docs/assets/logo.png" alt="XiaoZhi Bot" width="144">
</p>

<h1 align="center">XiaoZhi Bot</h1>

<p align="center">
  <strong>Local AI Bot &amp; Open Hardware Hub on Your Phone</strong><br>
  <sub>Open-sourced by Xiaozhi &amp; Tono AI Team</sub>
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

| Your Device | Protocol &amp; Device Effort | Capabilities &amp; Limits | Start Here |
| :--- | :--- | :--- | :--- |
| **ESP32, E-Ink, Raspberry Pi, Linux** | **`open-device-v1`**<br>Add component or expose `/mcp` | Custom MCP tools plus optional [device skills](spec/device/v1/device-skills.md) and [offline `.elf` install](spec/device/v1/metalio-elf-app.md); requires LAN and self-signed HTTPS | [Spec](spec/device/v1/open-device.md) · [ESP32 Component](firmware/components/pdsh_open_device/) · [Python Example](examples/lan-mcp-device/) · [E-Ink Simulator](examples/metalio-open-device/) |
| **BLE Sensors** | **Standard BLE GATT**<br>Zero firmware changes | Read battery, temperature, humidity, device info, and trigger alerts; standard GATT only, no custom tools | [Guide](docs/ble-devices.md) · [Virtual Fixture](examples/ble-standard-device/) |
| **Android TV, Boxes &amp; Projectors** | **Wireless ADB**<br>Zero code, enable network ADB | Screen vision, remote keys, and air mouse control; requires LAN TCP 5555 | [Guide](docs/android-adb.md) |

Full wire fields, JSON Schemas, and shared test vectors live in [`spec/device/v1/`](spec/device/v1/).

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

---

## Repository and Community

- **Contributing & License**: see [`CONTRIBUTING.md`](CONTRIBUTING.md); source is under [MIT](LICENSE), with third-party notices and excluded assets in [NOTICE](NOTICE), [plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md), and [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md).
- **Community**: QQ Group `714985308`
