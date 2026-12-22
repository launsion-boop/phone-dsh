<p align="right">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="docs/assets/logo.png" alt="小智 Bot" width="144">
</p>

<h1 align="center">小智 Bot</h1>

<p align="center">
  <strong>运行在手机上的本地 AI Bot 与开放硬件控制中枢</strong><br>
  <sub>由 Xiaozhi &amp; Tono AI Team 联合开源</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755"><img src="https://img.shields.io/badge/App%20Store-iOS-000000?style=for-the-badge&amp;logo=apple&amp;logoColor=white&amp;labelColor=1F2937" alt="App Store iOS"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/Android-APK-16A34A?style=for-the-badge&amp;logo=android&amp;logoColor=white&amp;labelColor=1F2937" alt="Android APK"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/HarmonyOS-HAP-0A59F7?style=for-the-badge&amp;logo=harmonyos&amp;logoColor=white&amp;labelColor=1F2937" alt="HarmonyOS HAP"></a>
  <img src="https://img.shields.io/badge/Google%20Play-%E5%8D%B3%E5%B0%86%E4%B8%8A%E7%BA%BF-94A3B8?style=for-the-badge&amp;logo=googleplay&amp;logoColor=white&amp;labelColor=64748B" alt="Google Play 即将上线">
</p>

<p align="center">
  <strong><a href="#开放硬件接入">开放硬件接入</a></strong> ·
  <a href="#bot-能力">Bot 能力</a> ·
  <a href="#系统架构">系统架构</a> ·
  <a href="#仓库与社区">仓库与社区</a>
</p>

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-chat.png" width="225" alt="小智 Bot 主对话界面"><br>
      <sub><b>小智 Bot 对话</b><br>硬件控制、任务追踪与下一步建议</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-devices.png" width="225" alt="开放硬件发现界面"><br>
      <sub><b>开放硬件发现</b><br>开放硬件 · 蓝牙 · 电脑 · 电视 · SSH</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="225" alt="办公与远程连接器界面"><br>
      <sub><b>办公与远程连接器</b><br>邮箱 · GitHub · 腾讯文档 · MCP</sub>
    </td>
  </tr>
</table>

---

## 开放硬件接入

任意支持的设备采用下方协议，小智 Bot 均可自动发现配对，并生成对应专属 Bot，无需单独开发手机 App，即可实现智能对话控制。

![小智 Bot 开放硬件接入流程](docs/assets/protocols-overview-zh.svg)

### 按硬件选择协议

| 你的设备 | 协议与硬件侧改动 | 能力与边界 | 开始接入 |
| :--- | :--- | :--- | :--- |
| **ESP32、墨水屏、树莓派、Linux** | **`open-device-v1`**<br>接组件或实现 `/mcp` 接口 | 自定义任意 MCP 工具，可选 [设备技能](spec/device/v1/device-skills.md) 与 [离线编装 `.elf`](spec/device/v1/metalio-elf-app.md)；需支持局域网与自签 HTTPS | [协议规范](spec/device/v1/open-device.md) · [ESP32 组件](firmware/components/pdsh_open_device/) · [Python 示例](examples/lan-mcp-device/) · [墨水屏模拟](examples/metalio-open-device/) |
| **蓝牙传感器** | **标准 BLE GATT**<br>零固件改动 | 读电量、温湿度、设备信息与发提醒；仅标准 GATT，不支持自定义工具 | [接入说明](docs/ble-devices.md) · [虚拟外设](examples/ble-standard-device/) |
| **Android 电视、盒子、投影仪** | **无线 ADB**<br>零开发，开网络调试 | 截屏识图、遥控按键与飞鼠操控；需同局域网开 TCP 5555 | [接入说明](docs/android-adb.md) |

完整协议字段、JSON Schema 与共享测试向量见 [`spec/device/v1/`](spec/device/v1/)。

---

## Bot 能力

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="多角色 Bot 与 1:1 设备 Bot 列表"><br>
      <sub><b>多角色与 1:1 设备 Bot</b><br>主助手、绑定硬件与实时状态</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-hardware.png" width="210" alt="设备 Bot 离线编译与一次性写审批界面"><br>
      <sub><b>离线编译与写操作确认</b><br>手机编译 ELF 应用，安装前逐次审批</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-routines.png" width="210" alt="定时例行任务与主动汇报界面"><br>
      <sub><b>定时例行任务与主动汇报</b><br>夜间巡检、晨间简报与待办清单</sub>
    </td>
  </tr>
</table>

- **多角色 Bot 与独立工作区**：内置主助手「小智 Bot」与硬件中枢「我的设备」，支持新建自定义 Bot。每个 Bot 独立持有文件目录、对话记录、长期记忆与定时例行任务，支持 Bot 间异步派发任务。
- **对话式硬件发现与 1:1 设备 Bot**：在对话中要求扫描附近设备即可并行触发 BLE、局域网开放硬件与 Android 电视发现；每台绑定硬件对应一个独立设备 Bot，多台同类设备互不串台。
- **离线编译装机与设备技能**：内置离线 WebAssembly LLVM RISC-V 工具链，结合 `device.skills` 指南，在手机端直接生成并编译硬件 `.elf` 应用，经确认后无线安装。
- **流式语音对话与会议转写**：支持语音唤醒对话，以及手机麦克风、蓝牙麦克风与外部硬件音频源的会议录音、实时悬浮字幕与纪要整理。
- **办公连接器与远程服务**：按 `P05` 协议内置 IMAPS/SMTPS 邮箱、GitHub、腾讯文档、OAuth 2.1 / Bearer 自定义远程 MCP 及原生 SSH/SCP，详见 [`native-mcp.md`](spec/v1/native-mcp.md) 与 [`docs/native-ssh.md`](docs/native-ssh.md)。
- **电脑远程配对 `pclink-v1`**：通过独立 `P28` 协议在 Mac / PC 终端启动配对并由手机扫码连接，以端到端加密远程操作电脑会话、Shell 与工作区文件，详见 [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md)。
- **手机系统工具与一次性写审批**：受控调用日历、提醒、相册与内置浏览器；只读查询自动执行，发邮件、删文件、装机刷写等写操作必须经过绑定参数 SHA-256 的一次性前台确认卡。

---

## 系统架构

iOS、Android 与 HarmonyOS 共用同一套跨端协议和本地执行核，系统权限、本地存储与硬件通信由原生层直接托管，详细设计见 [`docs/architecture.md`](docs/architecture.md)。

![小智 Bot 系统架构](docs/assets/architecture-zh.svg)

---

## 仓库与社区

- **贡献与许可**：协作流程见 [`CONTRIBUTING.md`](CONTRIBUTING.md)；代码以 [MIT License](LICENSE) 开源，第三方许可与排除资源见 [NOTICE](NOTICE)、[plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md) 与 [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md)。
- **交流社区**：QQ 群 `714985308`
