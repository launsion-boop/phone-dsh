<p align="center">
  <img src="docs/assets/logo.png" alt="Phone DSH" width="168">
</p>

<h1 align="center">Phone DSH</h1>

<p align="center">
  <strong>运行在 iPhone 与 Android 手机本地的 AI Agent 运行时与开放硬件接入中枢</strong><br>
  <sub>由 Xiaozhi &amp; Tono AI Team 联合开源 · 零云端中转 · 让 ESP32、蓝牙外设、局域网设备与电视直接接入手机 AI Bot</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755">App Store（iPhone）</a> ·
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest">Android APK / HarmonyOS HAP</a> ·
  <a href="README.en.md">English</a>
</p>

<p align="center">
  <a href="#一产品架构ios--android">产品架构（iOS &amp; Android）</a> ·
  <a href="#二核心能力">核心能力</a> ·
  <a href="#三开放硬件连接协议与发现机制">硬件连接协议与 Bot 发现</a> ·
  <a href="#34-接入案例一esp32-控制案例wi-fi-与-ble-双路径">ESP32 控制案例</a> ·
  <a href="#35-接入案例二客厅-android-电视控制案例">电视控制案例</a> ·
  <a href="#四快速开始">快速开始</a> ·
  <a href="#六社区与交流">交流社区</a>
</p>

<p align="center">
  <img src="docs/assets/screenshot-bot-chat.png" width="256" alt="Phone DSH 对话界面">
  &nbsp;&nbsp;
  <img src="docs/assets/screenshot-bot-info.png" width="256" alt="Phone DSH 助手详情界面">
</p>

> **说明**：本项目为社区开源项目，与 DeepSeek 官方无隶属或背书关系。项目在手机端原样装载官方 DeepSeek Harness（当前锁定版本 [`0.2.2-rc.1`](plugins/dsh-pin.json)，不修改、不拷贝上游源码），通过标准插件与本地回环协议补齐移动端系统能力与开放硬件接入层。吉祥物形象属社区同人创作，不在 MIT 授权范围内（详见 [NOTICE](NOTICE)）。

---

## 项目简介

做一款带 AI 能力的硬件（ESP32 开发板、蓝牙传感器、电子墨水屏、桌面小车），或者想让手机上的 AI 控制家里的电视与局域网设备，传统方案通常绕不开两座大山：**要么每做一款硬件都得重头开发 iOS / Android 双端配网 App 并维护云端中转后台，要么只能把手机做成薄薄一层聊天网页套壳，既管不了手机本地文件，也连不上身边的蓝牙和局域网硬件。**

Phone DSH 的定位很直接：
1. **在手机本地运行完整的 DeepSeek Harness（DSH）Agent 内核**（具备多步工具编排、本地持久工作区、Rust 原生命令行加速、多角色 Bot 协作与安全审批门禁）；
2. **参考 [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) 的 MCP 硬件控制思想，把手机变成随身的本地 MCP Client、发现配网器与原生控制面板**——任何 ESP32、蓝牙外设、树莓派/局域网服务或现成的 Android 电视，只要按本文公开的协议广播并暴露工具，就能被手机上的 Bot 自动发现、安全绑定并用自然语言直接操控，**无需自研手机 App，也无需经过任何云端服务器中转**。

---

## 一、产品架构（iOS & Android）

Phone DSH 采用**「一套跨端协议契约（[`spec/`](spec/README.md)），iOS 与 Android 原生双端对等实现」**的架构。两端共用同一份官方 DSH Worker 运行时镜像、同一套 TypeScript 插件树与同一个 Rust 原生工具核（`xz-shell`），而把文件系统落盘、密钥管理、蓝牙/局域网通信与系统权限交给各自平台的原生宿主。

![Phone DSH 系统架构图](docs/assets/architecture-zh.svg)

### 1.1 四层运行拓扑与数据流

```mermaid
flowchart TB
    subgraph UI["1. 原生交互层（iOS SwiftUI / Android Jetpack Compose）"]
        Chat["多 Bot 流式对话 · 语音输入播报 · 一次性审批确认卡 · 设备连接卡"]
        Panel["JSON Schema 自动原生控制面板 · 60Hz 电视体感飞鼠 · 发现与设置"]
    end

    subgraph Host["2. 原生宿主层（Swift 6 / Kotlin）"]
        WAL["预写日志持久化（WAL）<br/>实时落盘 Worker 内存 VFS 变更"]
        GW["127.0.0.1 本地回环总线与安全出网网关<br/>Keychain / Keystore 凭据隔离与精确域名注入"]
        Life["移动端生命周期控制器<br/>前后台排空恢复 · 内存/温控水位保护 · 工具副作用门禁"]
    end

    subgraph Runtime["3. Agent 执行层"]
        Worker["无界面 Web Worker（WKWebView / Android WebView）<br/>原样运行官方 DSH 0.2.2-rc.1 + Phone 插件树"]
        Rust["Rust 原生只读加速器 xz-shell（C ABI / JNI）<br/>rg 全文搜索 · jaq/jq · tree-sitter · 端侧 WASI LLVM"]
    end

    subgraph Plane["4. 硬件与连接器平面（/mcp/native & Bot MCP 路由）"]
        BLE["蓝牙外设栈<br/>标准 GATT + ble-link-v1 分片工具通道"]
        LAN["局域网开放硬件栈<br/>mDNS 发现 + SPKI 公钥固定 HTTPS MCP"]
        ADB["Android 电视直连栈<br/>手机原生 RSA 认证 TCP/IP ADB"]
        Conn["手机与办公连接器<br/>手机系统工具 · IMAPS/SMTPS 邮箱 · OAuth MCP · 内置浏览器 · SSH · PCLink"]
    end

    UI <--> Host
    Host <-->|"有序二进制帧（VFS/EXEC/JOURNAL）+ 流式 HTTP"| Worker
    Worker <--> Rust
    Host <--> Plane
```

### 1.2 核心架构设计

- **Agent 内核与凭据彻底隔离**：官方 DSH 运行在独立的无界面 Web Worker 中，负责提示词组装、多步推理、`bash`/`git` 与内存 VFS 编排；**Worker 无法直接打开外部网络 Socket，也接触不到任何真实密钥**。模型 API Key、邮箱授权码、OAuth Token 与硬件配对 Token 全部保存在系统 **iOS Keychain / Android Keystore** 中，仅在请求经 `127.0.0.1` 宿主网关校验目标 `scheme + host + port + path` 合法后，由原生层在出站瞬间注入。
- **内存级读写 + WAL 级掉电不丢数据**：Worker 在内存中高速读写工作区文件，每次变更通过本地二进制通道实时写入原生宿主的预写日志（WAL）并原子落盘。即使手机切后台被系统回收内存或意外断电，重启后也能按最后确认点精确恢复会话与文件树。
- **Rust 原生命令行加速（`xz-shell`）**：双端共用 [`shell/`](shell/README.md) 下的 Rust 核心，按只读挂载表沙箱提供毫秒级 `rg`（正则搜索）、`jq/jaq`（JSON 处理）与 `tree-sitter`（代码语法树查询），所有执行均有输出上限并支持中途立即取消。

![设备连接平面架构图](docs/assets/device-plane-zh.svg)

### 1.3 iOS 与 Android 双端实现对比

两端不是简单的代码移植，而是针对各自操作系统的沙箱、进程模型与硬件 API 做了原生适配，同时对外暴露完全一致的协议行为：

| 维度 | iOS 端（Swift 6 / iOS 17.0+） | Android 端（Kotlin / API 26+，Android 8.0+） |
| :--- | :--- | :--- |
| **工程与集成形态** | SwiftPM 模块群 `Sources/PhoneDSH*` + [`examples/probe-app`](examples/probe-app/)（SwiftUI 宿主 App） | Gradle 多模块 `android/`：示例 APK（`:app`）+ 可直接嵌入第三方应用的 Compose AAR（`com.phonedsh:lib`） |
| **Worker 隔离承载** | `WKWebView` 独立 `WebContent` 系统进程（`PhoneDSHEngine`）；支持 WebContent 被系统 Jetsam 回收后无感重建热恢复 | 独立 `Android WebView`（`android/engine`）；通过严格 `Content-Security-Policy` 与拦截器锁死仅允许 `127.0.0.1` 回环通信 |
| **本地编译与容器能力** | iOS 沙箱禁止 `fork/exec`，通过 **Rust C ABI（`XCFramework`）+ 端侧 WASI 工具链（离线 LLVM RISC-V 编译器等）** 在进程内完成本地分析与固件/应用编译 | 除共用 **Rust JNI（`android/shell`）+ WASI** 外，额外支持经用户按次授权拉起一次性 **proot Ubuntu 24.04** 容器执行完整 Linux 原生工具链（见 [`android/README.md`](android/README.md)） |
| **蓝牙（BLE）栈** | `CoreBluetooth`（`Sources/PhoneDSHBLE`），支持系统已连 HID 外设检索、在场广播识别重连与 ATT Read Long | Android BLE GATT（`android/domain` + `android/app`），内置扫描节流、GAP 名称回退、MTU 协商与权限引导 |
| **局域网发现与安全传输** | `Network.framework`（Bonjour DNS-SD 浏览、自定义 `sec_protocol_options` SPKI 公钥指纹校验、原生 TCP/IP ADB 与 SSH） | `NsdManager` mDNS 解析 + 自定义 `X509TrustManager` SPKI 指纹固定 + `wlan*` 绑定子网探测 + Kotlin NIO ADB/SSH |
| **前后台生命周期管理** | 切后台触发 20 秒窗口安全排空在途 WAL 与连接，回前台快速唤醒恢复会话 | 分级前台服务权限适配与休眠唤醒后本地 MCP 监听端口自动自愈恢复 |

---

## 二、核心能力

1. **多角色 Bot 协作与独立持久工作区**
   - 开箱内置默认主助手 **「大肥鱼」**，可自由创建多个自定义 Bot；每个 Bot 拥有独立的文件目录、对话历史、长期记忆与定时例行任务（Routine），支持多 Bot 之间异步委派子任务与留言通知。
2. **对话式硬件发现与 1:1 专属设备 Bot**
   - 侧边栏预置 **「我的设备」Bot（`device-hub`）**。无需翻找配网菜单，直接在对话里打字或语音说 *「看看附近有什么设备」*、*「连一下客厅电视」*，Bot 自动调用 `DiscoverDevices` 并行扫描蓝牙、局域网开放硬件与电视，在聊天流中弹出原生 **`device_connect` 连接卡片**。
   - 每绑定一台硬件自动生成一个 **1:1 专属设备 Bot**。该硬件的工具集、连接状态与上下文严格隔离在自己的 Bot 内，家里有多台电视或多块 ESP32 板子也不会互相串台。
3. **零前端代码的硬件原生控制面板 + 手机端离线编译装机**
   - **自动原生面板**：根据硬件 `tools/list` 返回的 JSON Schema，手机自动生成原生开关（Toggle）、数值滑块（Slider）与枚举选择器（Picker），无需写一行移动端 UI 代码。
   - **端侧离线编译硬件应用**：手机内置离线 WebAssembly LLVM RISC-V 编译链与 MicroPython 设备脚本沙箱，支持一句话让 Bot 写出 C 或 Python 硬件程序，在手机本地离线编译打包，经你点按确认后无线装入墨水屏或 ESP32 开发板。
4. **流式语音对话、硬件音频采集与会议实时字幕**
   - 支持流式语音输入与语音播报（ASR / TTS）、小智Link 硬件按键唤醒对话，以及从蓝牙 / 局域网硬件接收 Ogg/Opus 音频流进行**会议录音、实时悬浮字幕转写与结构化纪要生成**。
5. **手机系统原生工具、轻办公连接器与前台审批门禁**
   - **手机与电脑协同**：受控调用手机系统能力（日程、提醒、剪贴板、位置、相机/相册多模态识图、内置受控浏览器 MCP、无障碍屏幕辅助操控），支持扫码配对 **PCLink** 操控 Mac/PC 工作区及 **SSH/SCP** 管理远程主机。
   - **办公连接器**：内置原生 **IMAPS / SMTPS 邮箱客户端**（QQ、163/126/yeah、Gmail 等，原生兼容 GBK/GB18030）与 **Host 托管 OAuth 2.1（PKCE）的远程 MCP 连接器**（如腾讯文档等）。
   - **安全分级门禁**：只读查询自动执行；发邮件、刷写硬件固件/安装应用、删除文件、外发网络写请求等高敏操作，强制弹出**一次性前台审批卡**（绑定参数 SHA-256 摘要，防篡改、防断线重放）。

---

## 三、开放硬件连接协议与发现机制

> **本节是面向硬件、嵌入式与物联网开发者的接入指南。**  
> 只要你的设备（ESP32、nRF52、STM32、树莓派、NAS/局域网服务或智能家电）按本节公开的广播签名与接口接入，就能直接被 Phone DSH 的「发现页」和 Bot 自动搜到、配对并接管控制。完整规范文档位于 [`spec/device/v1/`](spec/device/v1/)。

### 3.1 接入路径总览：你的设备该走哪条协议？

Phone DSH 的发现引擎**只展示明确匹配受支持协议的硬件**（自动过滤周围无关的杂乱蓝牙和网段主机）。请按设备硬件形态选择下表中的任一协议，并确保广播了对应的**发现签名**：

| 设备类型 | 推荐协议 | **怎么让手机和 Bot 发现你？（精确广播签名）** | 配对与安全机制 | 适用场景与规范 |
| :--- | :--- | :--- | :--- | :--- |
| **已联网 Wi-Fi 硬件 / 局域网服务**<br>（ESP32-C3/S3/S31、树莓派、Linux/Python/Go 服务、墨水屏） | **局域网 HTTPS MCP**<br>`open-device-v1`<br>`lan-mcp-v1` | 发布 mDNS 服务 **`_pdsh-mcp._tcp.local.`**<br>SRV 指向 `<主机名>.local:<端口>`（如 `8443`）<br>TXT 记录含 **`profile=pdsh-mcp-1`** | 自签 ECDSA P-256 TLS 1.2+ 证书 **SPKI 公钥指纹固定** + `Bearer` Token（支持屏幕 6 位验证码免扫码配对 / 二维码） | 高带宽工具调用、传文件/图片、无线装应用、OTA<br>规范：[`lan-mcp.md`](spec/device/v1/lan-mcp.md) |
| **未配网的 Wi-Fi + BLE 双模硬件**<br>（新出厂 ESP32 开发板） | **Improv BLE 配网 + 注册包伴随特征** | 蓝牙广播标准 **Improv Wi-Fi Service**：<br>`00004677-0000-1000-8000-00805f9b34fb`（`0x4677`） | 物理按键确认 → BLE 下发路由器密码 → 从加密特征 `5DBD7001-9E78-42D4-854F-DE5EBBFFA363` 一次性读取 TLS 注册包后切入局域网 | 新设备首次零门槛上电配网即绑定 |
| **纯蓝牙自定义工具硬件**<br>（无 Wi-Fi 的 ESP32、nRF52、电池节点、随身配件） | **纯蓝牙分片工具协议**<br>`ble-link-v1` | 蓝牙广播 **PDSH Link Service UUID**：<br>`6e400100-7f1b-4c5a-9a1e-786c696e6b00`<br>（不广播 `0x4677`；广播名以 `PDSH` / `PhoneAgent` / `TonoLink` 开头时置顶免折叠） | BLE 加密绑定链路 + `HELLO` 双向协商扩展能力位 + NVS 16 槽写操作幂等回执 | **零配网即连**、户外/移动低功耗控制<br>规范：[`ble-link.md`](spec/device/v1/ble-link.md) |
| **标准蓝牙传感器 / 防丢提醒器**<br>（现成 BLE 外设或极简单片机） | **标准 BLE GATT** | 暴露标准 GATT Service：<br>电量 `0x180F` · 环境温湿度 `0x181A`<br>设备信息 `0x180A` · 即时提醒 `0x1802` | 系统蓝牙连接 + App 内逐设备开启「允许读取 / 允许提醒」开关 | 免 JSON/MCP 解析，几十行 GATT 即可被 Agent 读取或触发蜂鸣闪光<br>说明：[`docs/ble-devices.md`](docs/ble-devices.md) |
| **Android 电视 / 机顶盒 / 投影仪** | **局域网无线 ADB** | 同局域网开启 **TCP/IP ADB（端口 `5555`）**；iOS 端同时自动合并 `_androidtvremote2._tcp` / `_googlecast._tcp` Bonjour 广播与常见电视端口探测 | 手机本机生成 RSA 密钥对直连 `host:5555`，电视弹窗由用户用遥控器点「允许」 | **零改固件、免装受控 App** 操控家里现有电视<br>说明：[`docs/android-adb.md`](docs/android-adb.md) |

---

### 3.2 局域网设备怎么接入？（Wi-Fi ESP32 / 树莓派 / 任意局域网设备）

任何连入局域网的硬件或服务，只需满足以下 **4 步最小接入清单**，就能成为一台标准的 Phone DSH 开放硬件：

```mermaid
sequenceDiagram
    autonumber
    participant Dev as 你的局域网硬件 (MCP Server)<br/>mDNS + HTTPS :8443/mcp
    participant Phone as Phone DSH 原生宿主<br/>发现 · 配对 · 安全网关
    participant Bot as 专属设备 Bot<br/>DSH Agent

    Dev->>Phone: 1. mDNS 广播 _pdsh-mcp._tcp.local. (TXT: profile=pdsh-mcp-1)
    Note over Phone: 用户打开「发现 → 设备」或对「我的设备」Bot 说“附近有哪些设备”<br/>自动调用 DiscoverDevices 并在对话中弹出 device_connect 连接卡
    Phone->>Dev: 2. 首次配对：屏幕 6 位验证码核对 / Improv BLE / 二维码<br/>保存 {url, pins: ["sha256/..."], token} 到系统 Keychain/Keystore
    Phone->>Dev: 3. POST /mcp → initialize + tools/list + tools/call("device.meta")
    Dev-->>Phone: 返回设备标题、芯片类型、矢量图标与全部工具 JSON Schema
    Phone-->>Bot: 自动创建 1:1 专属设备 Bot + 渲染原生开关/滑块控制面板
    Bot->>Phone: 4. 用户自然语言下达指令 → 模型生成工具调用
    Phone->>Dev: POST /mcp (校验 SPKI 证书指纹 + Authorization: Bearer <token>)<br/>tools/call {name, arguments}
    Dev-->>Bot: 执行硬件动作并返回 JSON 结果
```

#### ① 准备设备持久身份与自签证书（免公网 CA）
- 设备首次启动时在本地非易失存储（如 ESP32 NVS `pdsh_id` 分区或 Linux `/var/lib/pdsh-device`）生成固定的小写 UUID v4 `device_id`、规范主机名（如 `pdsh-a1b2c3.local`，仅含小写字母/数字/连字符）、32–128 位随机可见 ASCII `token`，以及一张 **ECDSA P-256 自签 X.509 v3 叶证书**（有效期建议 `2025-01-01` 至 `2049-12-31` 以兼容无 RTC 电池的单片机，`SubjectAltName` 必填精确 `dNSName = pdsh-a1b2c3.local`，`BasicConstraints = CA:FALSE`）。
- 计算证书公钥（DER `SubjectPublicKeyInfo`）的 SHA-256 Base64 指纹，组装配对注册包 `pdsh-enroll-v1`（≤ 512 字节紧凑 JSON）：
  ```json
  {"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"r9K2mP8xQ4vL7nZ3wC6fJ1hB5tY0dG8s"}
  ```
  > **换网重连原则**：日常切换路由器 Wi-Fi 时保留这套身份与证书不擦除，之前配对过的手机在新的局域网里通过 mDNS 找到同一主机名后即可直接免重新配对重连；仅在「恢复出厂设置」时重新生成。

#### ② 启动 `POST /mcp` 服务并校验安全头
监听 `https://<主机名>:8443/mcp`（TLS 1.2+），对每个请求执行三条简单明确的门禁：
1. **拒绝浏览器跨域**：若请求带有 `Origin` 头，直接回 `403 Forbidden`（防止恶意网页通过 DNS Rebinding 偷调局域网硬件）；
2. **校验 `Host` 与 `Authorization`**：核对 `Host` 头匹配本机主机名，并用常时间比较校验 `Authorization: Bearer <token>`（不匹配回 `401 Unauthorized`）；
3. **实现 5 个标准 JSON-RPC 2.0 方法**：`initialize`、`notifications/initialized`（返回 `202 Accepted` 或空成功对象）、`ping`、`tools/list`（≤ 64 个工具）和 `tools/call`。

#### ③ 实现 `device.meta` 与 `tools/list`（自动点亮专属图标与原生控制面板）
- 当 `tools/call` 调用内置只读工具 **`device.meta`**（参数 `{}`）时，返回硬件显示标题（`title` 将直接成为手机发现卡片标题与专属 Bot 的名字）、芯片型号、能力集以及可选的 24×24 矢量图标：
  ```json
  {
    "v": 1,
    "device_id": "ce6ec956-1111-4222-8333-123456789abc",
    "title": "书桌智能台灯",
    "chip": "esp32c3",
    "fw_version": "1.0.0",
    "caps": ["mcp"],
    "logo": {
      "type": "vector",
      "viewbox": 24,
      "bg": "#111827",
      "paths": [{ "d": "M9 21h6M12 3a6 6 0 0 1 4 10.5V17H8v-3.5A6 6 0 0 1 12 3z", "stroke": "#FBBF24", "stroke_width": 2 }]
    }
  }
  ```
- 在 `tools/list` 中为每个工具提供闭合 JSON Schema（`"type": "object", "additionalProperties": false`）。手机端不仅把工具注入专属 Bot 供大模型调用，还会按以下规则**自动渲染原生触控控件**（详见 [`device-panel.md`](spec/device/v1/device-panel.md)）：
  - `{"type": "boolean", "title": "开关"}` → **原生开关（Toggle）**
  - `{"type": "integer" | "number", "minimum": 1, "maximum": 100, "title": "亮度"}` → **原生滑块（Slider）**
  - `{"type": "string", "enum": ["warm", "neutral", "cool"], "title": "色温"}` → **原生选择器（Picker）**

---

### 3.3 蓝牙（BLE）设备怎么接入？

不带 Wi-Fi 的蓝牙硬件有**「极简标准 GATT」**和**「完整 MCP 级 `ble-link-v1` 工具通道」**两种接入方式：

#### 方式 1：极简标准 GATT（适合传感器 / 电量监测 / 寻物提醒器，无需写任何 JSON 解析）
只需在 BLE 外设固件中注册以下标准蓝牙 SIG Service 与 Characteristic（带 `Read` 属性，`0x1802` 为 `Write Without Response`），手机扫描连接后即可在详情页开启授权，由 Agent 通过 `ble_devices` / `ble_read` / `ble_alert` 读取实时数值或触发提醒：

| 能力 | Service UUID | Characteristic UUID | 数据编码格式 |
| :--- | :---: | :---: | :--- |
| **电池电量**（`battery`） | `0x180F` | `0x2A19` | `uint8`，`0..100`（单位 `%`） |
| **环境温度**（`temperature`） | `0x181A` | `0x2A6E` | 小端 `sint16`，精度 `0.01 °C`（如 `2534` 表示 `25.34 °C`） |
| **环境湿度**（`humidity`） | `0x181A` | `0x2A6F` | 小端 `uint16`，精度 `0.01 %`（`0..10000`） |
| **厂商与型号**（`manufacturer` / `model`） | `0x180A` | `0x2A29` / `0x2A24` | UTF-8 字符串 |
| **蜂鸣/闪光提醒**（`alert`） | `0x1802` | `0x2A06` | 单字节写入：`0` 停止 / `1` 轻度提醒 / `2` 强提醒 |

#### 方式 2：`ble-link-v1` 工具协议（适合需要自定义工具、多参数控制与专属 Bot 的蓝牙硬件）
完整兼容 `xiaozhi-link` 帧头，在其之上扩展了最高 4096 字节的 JSON 工具 RPC（完整线格式见 [`ble-link.md`](spec/device/v1/ble-link.md)，纯 C 编解码核可直接复用 [`firmware/components/pdsh_link_wire`](firmware/components/pdsh_link_wire/)）：

1. **GATT 服务表与广播**：
   - Primary Service UUID：`6e400100-7f1b-4c5a-9a1e-786c696e6b00`（放入广播 128-bit UUID 列表，且不广播 `0x4677`）
   - `ctl_rx`（手机 → 设备写入）：`6e400101-7f1b-4c5a-9a1e-786c696e6b00`
   - `ctl_tx`（设备 → 手机 Notify）：`6e400102-7f1b-4c5a-9a1e-786c696e6b00`
   - `audio_up`（Notify，兼容保留）：`6e400103-7f1b-4c5a-9a1e-786c696e6b00`
2. **帧信封与扩展握手**：
   - 每条控制消息为 `op:u8 | req_id:u16 LE | payload_len:u16 LE | payload(≤505B) | crc16_ccitt_false:u16 LE`，按当前 `ATT_MTU` 自动切成 `seg_header:u8 | fragment` 分段收发。
   - 手机发送 `HELLO`（`proto_ver=0x0102`，`app_caps` 置 `bit10` 声明 `PDSH_TOOLS`）；设备在 `HELLO_ACK` 中将 `dev_caps` 置 `bit20`，并在原 25 字节尾部追加 8 字节标签：ASCII `"PDSH"` + `u16 LE(1)` + `u16 LE(4096)`，完成工具扩展协商。
3. **三阶段分片 RPC 与断线防重放**：
   - 大于单包上限的 JSON 请求通过 `0x54 UPLOAD`（分片上传）→ `0x55 COMMIT`（触发执行）→ `0x56 RESULT`（按偏移读取结果）传输：
     ```json
     // 手机 COMMIT 的逻辑调用载荷
     {"request_id":"ce6ec956-1111-4222-8333-123456789abc","name":"light.set","args":{"on":true},"idem_key":"<64位SHA256幂等键>"}

     // 设备返回的逻辑结果载荷
     {"request_id":"ce6ec956-1111-4222-8333-123456789abc","status":"completed","result":{"on":true,"state_revision":1,"boot_id":12,"state_source":"gpio_level"}}
     ```
   - 设备在翻转真实 GPIO 前先将 `request_id + idem_key` 记入 NVS；若蓝牙中途断线重连，手机只发 `0x56 RESULT` 查询那次请求的结局，**绝不盲目重复触发硬件动作**。用户连接一次后，手机会自动记住该板子并生成 1:1 专属设备 Bot，掉线后只要设备重新在场广播便会自动重连。

---

### 3.4 接入案例一：ESP32 控制案例（Wi-Fi 与 BLE 双路径）

本仓库直接附带了生产可用的 ESP-IDF 组件与参考工程（支持 ESP-IDF v5.5 / v6.x，覆盖 ESP32-C3 / S3 / S31）：

#### 方案 A：ESP32 Wi-Fi 局域网接入与对话调光（基于 `pdsh_open_device`）
组件 `firmware/components/pdsh_open_device` 已内置 NVS 证书身份生成、mDNS `_pdsh-mcp._tcp` 广播、TLS 1.2+ `/mcp` 服务、`Origin`/`Bearer` 校验与 `device.meta` 应答。在固件连上 Wi-Fi 后，30 余行 C 代码即可把一块 ESP32 变成带原生调光面板和专属 AI 助手的智能台灯：

```c
#include "pdsh_open_device.h"

// 1. 工具执行回调：接收大模型或原生面板发来的 JSON 参数，驱动 GPIO / LEDC PWM
static esp_err_t handle_lamp_set(const cJSON *args, void *user_ctx, cJSON **out_result,
                                 char *err_code, size_t err_code_cap,
                                 char *err_msg, size_t err_msg_cap) {
    (void)user_ctx;
    const cJSON *on_item = cJSON_GetObjectItemCaseSensitive(args, "on");
    if (!cJSON_IsBool(on_item)) {
        snprintf(err_code, err_code_cap, "bad_request");
        snprintf(err_msg, err_msg_cap, "missing boolean 'on'");
        return ESP_ERR_INVALID_ARG;
    }

    bool on = cJSON_IsTrue(on_item);
    const cJSON *bri_item = cJSON_GetObjectItemCaseSensitive(args, "brightness");
    int brightness = cJSON_IsNumber(bri_item) ? bri_item->valueint : 80;
    const cJSON *mode_item = cJSON_GetObjectItemCaseSensitive(args, "mode");
    const char *mode = cJSON_IsString(mode_item) ? mode_item->valuestring : "neutral";

    // 在此调用你的硬件驱动，例如 ledc_set_duty(...) / gpio_set_level(...)

    cJSON *res = cJSON_CreateObject();
    cJSON_AddBoolToObject(res, "on", on);
    cJSON_AddNumberToObject(res, "brightness", on ? brightness : 0);
    cJSON_AddStringToObject(res, "mode", mode);
    *out_result = res; // 组件自动封装为 MCP JSON-RPC 响应并释放 cJSON
    return ESP_OK;
}

// 2. Wi-Fi 拿到 IP 后调用：注册工具并一键开启 HTTPS /mcp + mDNS 广播
void start_esp32_lamp_server(void) {
    pdsh_open_device_config_t cfg = PDSH_OPEN_DEVICE_CONFIG_DEFAULT();
    cfg.chip          = "esp32c3";
    cfg.display_title = "书桌智能台灯";
    cfg.fw_version    = "1.0.0";

    pdsh_open_device_handle_t dev = NULL;
    ESP_ERROR_CHECK(pdsh_open_device_create(&cfg, &dev));

    static const pdsh_open_device_tool_t lamp_tool = {
        .name        = "lamp.set",
        .description = "控制书桌台灯的电源开关、亮度百分比(1-100)与色温模式(warm/neutral/cool)",
        .input_schema_json =
            "{\"type\":\"object\",\"properties\":{"
            "\"on\":{\"type\":\"boolean\",\"title\":\"电源开关\"},"
            "\"brightness\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100,\"title\":\"亮度\"},"
            "\"mode\":{\"type\":\"string\",\"enum\":[\"warm\",\"neutral\",\"cool\"],\"title\":\"色温\"}"
            "},\"required\":[\"on\"],\"additionalProperties\":false}",
        .handler     = handle_lamp_set,
        .user_ctx    = NULL,
    };
    ESP_ERROR_CHECK(pdsh_open_device_register_tool(dev, &lamp_tool));
    ESP_ERROR_CHECK(pdsh_open_device_start(dev));
}
```

**端到端运行效果**：
- **自动发现与绑定**：ESP32 上电后广播 `_pdsh-mcp._tcp`。你在手机「我的设备」Bot 里说一句 *「帮我看看附近有什么新硬件」*，聊天窗立刻弹出 `书桌智能台灯` 连接卡；配对完成后侧边栏自动创建 **「书桌智能台灯」专属 Bot**。
- **双模操控**：点开设备面板，**电源开关、1–100 亮度滑块、三档色温选择器**已自动生成；或者直接对它说 *「我要看书了，把灯开到 85% 中性光」*、*「每晚 23:30 自动把台灯调成 15% 暖黄光」*，Bot 自动调用 `lamp.set` 或结合定时例行任务执行。
- **进阶端侧编译案例（ESP32-S31 RISC-V 墨水屏）**：在墨水屏设备上同样复用 `pdsh_open_device` 注册应用管理 MCP 工具与 `/metalio/apps/upload` 二进制路由，即可实现**局域网 6 位验证码免扫码配对 + 对 Bot 说「写一个番茄钟应用装到墨水屏上」→ 手机本地 WASI LLVM 约 90ms 离线编译出 RISC-V `.elf` → 用户在确认卡点「允许」后无线写入设备 SD 卡即刻运行**。

#### 方案 B：ESP32 纯蓝牙无 Wi-Fi 接入与控制（[`firmware/esp32-reference`](firmware/esp32-reference/)）
在没有路由器的场景下，直接编译刷入仓库内置的 NimBLE 参考工程：
```bash
cd firmware/esp32-reference
idf.py set-target esp32s3   # 或 esp32c3
idf.py build flash monitor
```
固件启动后广播 `6e400100-7f1b-4c5a-9a1e-786c696e6b00` 并通过 `tools/list` 暴露板载灯光控制 `light.set` / `light.get` 与受控局域网转发 `home.http`。在手机「发现 → 设备 → 蓝牙设备」中点一下「连接」，无需任何配网动作即可生成专属 Bot 并开始语音/文字控制。

---

### 3.5 接入案例二：客厅 Android 电视控制案例

家里的 Android 电视、机顶盒或投影仪**无需改固件、无需在电视上预装受控 App，也不需要电脑运行 `adb server` 中转**——Phone DSH 在 iOS（`Sources/PhoneDSHADB`）和 Android（`android/net`）客户端内均用原生 Socket 实现了带 RSA 认证的 **TCP/IP ADB 协议栈（`shell_v2`）**。

#### 1. 接入准备（仅首次一次）
将手机与电视接入同一局域网 Wi-Fi，在电视「设置 → 开发者选项 / 账号与安全」中打开 **ADB 调试 / 网络 ADB**（监听 `TCP 5555`；若部分电视系统未提供网络调试开关，首次用电脑执行一次 `adb tcpip 5555` 即可，之后完全脱离电脑）。

#### 2. Bot 是如何发现并绑定电视的？
1. **对话触发扫描**：在「我的设备」或主助手对话中直接说：**「连接一下客厅的电视」**（也可从 **「发现 → 设备 → Android 电视」** 进入）。
2. **多源融合探测（有界前台扫描，最长 8 秒，无需特殊组播权限）**：
   - **Bonjour 服务识别（iOS）**：并行解析 `_androidtvremote2._tcp`、`_googlecast._tcp`、`_airplay._tcp`、`_roku-rcp._tcp` 广播锁定电视主机；
   - **子网电视端口快扫（iOS & Android）**：在当前 Wi-Fi 子网对 `5555`（ADB）及常见电视特征端口（`6095`/`6091`/`8009`/`6466` 等，最高 64 并发、单连接 400ms 超时）做有界探测，优先将开放 `5555` 的电视排在 `device_connect` 卡片首位；若路由器开启了 AP 隔离，也支持直接输入 `电视IP:5555`。
3. **RSA 握手与遥控器一次授权**：点击连接卡上的 **「连接」** 后，手机携带本机专属 RSA 公钥向 `电视IP:5555` 发起 ADB `CNXN` / `AUTH` 握手。电视屏幕弹出「允许调试吗？」提示框，用电视遥控器勾选「一律允许」并点确定（手机端最长等待 90 秒自动完成重试确认），随即自动生成独立的 **「Android 电视」专属 Bot**（多台电视可分别绑定生成多个 Bot）。

#### 3. 绑定后的自然语言操控与视觉闭环
进入电视专属 Bot 后，大模型会自动编排底层原生 `android_*` MCP 工具，既能当语音遥控器，也能**截屏看懂电视当前画面做多步操作**：

| 对电视 Bot 说的自然语言指令 | 底层自动执行的原生 MCP 工具链 | 实际控制效果 |
| :--- | :--- | :--- |
| *「看看电视连上了没，是什么型号和分辨率」* | `android_connect` / `android_status` | 校验连接并读取电视品牌型号、Android 系统版本与屏幕像素尺寸 |
| *「截张屏看看电视现在画面上在播什么」* | `android_screenshot` → 多模态视觉模型 | 原生抓取电视屏幕 PNG 画面交给视觉模型识别节目内容或弹窗状态 |
| *「打开哔哩哔哩」「回主页」「暂停」「音量调小两格」* | `android_launch_app` / `android_key` | 按包名直接拉起电视应用，或下发 `HOME`、`BACK`、`DPAD_*`、`MEDIA_PLAY_PAUSE`、`VOLUME_DOWN`、`MUTE` |
| *「把画面上那个系统升级弹窗关掉，再去搜索框输入 航拍中国」* | `android_ui_dump` / `android_screenshot` → `android_tap` → `android_input_text` | 拉取当前无障碍界面控件树定位「稍后/关闭」按钮坐标精准点击，再点击搜索框填入文本 |
| 遇到需要自由移动光标点击的网页或非标界面 | 顶栏一键打开原生 **60Hz 体感飞鼠 / 触控遥控面板** | 利用手机陀螺仪姿态与触控板驱动低延迟光标、方向键与物理音量键映射 |

> 完整发现规则、协议边界与安全说明见 [`docs/android-adb.md`](docs/android-adb.md)。

---

## 四、快速开始

### 4.1 没有硬件在手？30 秒在电脑上启动虚拟局域网硬件联调

仓库提供了纯 Python 编写的局域网 MCP 参考硬件桩 [`examples/lan-mcp-device`](examples/lan-mcp-device/README.md)，完整实现了 `_pdsh-mcp._tcp` Bonjour 服务发布、TLS 证书与 Bearer 鉴权以及幂等灯光工具 `light.set` / `light.get`：

```bash
# 运行内置的 mDNS 发现、证书鉴权与真实 MCP 工具调用自测
python3 examples/lan-mcp-device/test_discovery.py
python3 examples/lan-mcp-device/test_server.py
```

### 4.2 从源码构建 iOS 与 Android 客户端

| 依赖项 | 版本要求 |
| :--- | :--- |
| **公共依赖** | Node.js ≥ 24.9、npm、pnpm；锁定的官方 DSH 仓库检出（[`plugins/dsh-pin.json`](plugins/dsh-pin.json)，`0.2.2-rc.1`）；修改 [`shell/`](shell/README.md) 时需 Rust stable |
| **iOS 端** | macOS + Xcode 26+、Swift 6.3+、XcodeGen（`brew install xcodegen`），iOS 17.0+ |
| **Android 端** | JDK 17+、Android SDK（API 26–35）；重编 Rust JNI 库时需 Android NDK |

#### 1. 检出并构建锁定版本的官方 DSH（双端共用）

```bash
export PDSH_DSH_CHECKOUT="$PWD/../deepseek-harness"
git clone https://github.com/deepseek-ai/deepseek-harness "$PDSH_DSH_CHECKOUT"
git -C "$PDSH_DSH_CHECKOUT" checkout 66491b05e3f05ad35bcdd4f6cd7ed26041d9e3db
(cd "$PDSH_DSH_CHECKOUT" && export CI=true LEFTHOOK=0 && pnpm install --frozen-lockfile && pnpm build)

mkdir -p "$HOME/.config/phone-dsh"
echo "$PDSH_DSH_CHECKOUT" > "$HOME/.config/phone-dsh/dsh-checkout"
(cd plugins && npm ci)
node plugins/scripts/dsh-checkout.mjs --verify
```

#### 2. 构建 iOS 客户端（`PhoneDSHProbe`）

```bash
# 打包 Worker 运行时镜像（不提交进 Git，缺失时宿主会拒绝启动）
bash scripts/ci/build-web-dist.sh --source "$PDSH_DSH_CHECKOUT" --store /tmp/phone-dsh-pnpm-store
examples/probe-app/scripts/copy-bundle-assets.sh --checkout "$PDSH_DSH_CHECKOUT" --force

# 生成 Xcode 工程并编译模拟器（真机安装请在 project.yml 中配置你自己的 DEVELOPMENT_TEAM 与 Bundle ID）
cd examples/probe-app
xcodegen generate
xcodebuild -scheme PhoneDSHProbe -destination 'generic/platform=iOS Simulator' build CODE_SIGNING_ALLOWED=NO
```

#### 3. 构建 Android 客户端

```bash
cd android
./gradlew :app:assembleDebug
```

#### 4. 运行跨端协议与测试门禁

```bash
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-spec,phone-plugins,phone-sdk,phone-no-dsh-patch
bash scripts/ci/check.sh          # 全量协议黄金向量、跨树一致性与单测门禁
```

---

## 五、仓库结构与规范索引

```text
phone-dsh/
├── Sources/PhoneDSH*      # iOS/macOS Swift 6 宿主模块群（Host/Log/Gateway/Engine/Bot/BLE/LAN/ADB/SSH/Mail/PCLink/Shell）
├── Tests/                 # Swift 模块测试与跨端黄金向量回归套件
├── android/               # Android Kotlin + Compose 工程（:app, :lib, :bot, :dsh, :engine, :net, :domain, :core, :shell）
├── plugins/               # Worker 侧 TypeScript 插件树、Bot 运行时与镜像打包器（含 dsh-pin.json）
├── shell/                 # Rust 原生只读加速器 xz-shell（rg / jaq / tree-sitter / C ABI & JNI）
├── firmware/              # 嵌入式参考实现：pdsh_link_wire 纯 C 协议核、pdsh_open_device 组件、ESP32 参考固件
├── examples/              # iOS Probe App、Python 局域网 MCP 模拟硬件、BLE 标准外设与硬件扩展样例
├── spec/                  # 跨语言权威协议契约、JSON Schema 与共享黄金测试向量
└── docs/                  # 架构详解、硬件与连接器文档、协议变更单（protocol-changes/）
```

- **架构与核心协议**：[系统架构详解 `docs/architecture.md`](docs/architecture.md) · [跨端协议基线注册表 `spec/README.md`](spec/README.md) · [宿主-Worker v1 契约](spec/v1/README.md)
- **硬件接入协议**：[局域网 HTTPS MCP `lan-mcp.md`](spec/device/v1/lan-mcp.md) · [纯蓝牙工具协议 `ble-link.md`](spec/device/v1/ble-link.md) · [原生面板映射 `device-panel.md`](spec/device/v1/device-panel.md) · [设备专属 Bot `device-bot.md`](spec/device/v1/device-bot.md)
- **外设与构建文档**：[Android 电视 ADB 直连 `docs/android-adb.md`](docs/android-adb.md) · [标准 BLE 外设 `docs/ble-devices.md`](docs/ble-devices.md) · [原生 SSH 主机 `docs/native-ssh.md`](docs/native-ssh.md) · [Android 构建与 AAR 集成 `android/README.md`](android/README.md) · [贡献指南 `CONTRIBUTING.md`](CONTRIBUTING.md)

---

## 安全、贡献与开源许可

- **本地优先与零遥测**：仓库不含任何行为统计或遥测上报代码；工作区、WAL 日志与会话数据仅保存在手机本地沙箱中；提示词与工具数据仅直连你自行配置的模型服务商或你显式授权绑定的本地硬件 / MCP 服务。安全漏洞请通过 GitHub **Security → Report a vulnerability** 私密提交。
- **跨端协作规范**：涉及 [`spec/`](spec/README.md) 登记的跨语言协议边界变更时，必须先冻结契约与共享黄金向量并同步更新生产者与消费者两端（详见 [`CONTRIBUTING.md`](CONTRIBUTING.md)）。
- **开源协议**：**[MIT License](LICENSE)**（© 2026 Xiaozhi & Tono AI Team）。第三方开源声明见 [NOTICE](NOTICE)、[plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md) 与 [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md)。

---

## 六、社区与交流

欢迎正在折腾 **ESP32 / 小智生态 / 自定义蓝牙与局域网硬件 / 移动端 Agent** 的朋友加入社区，交流新硬件接入、固件适配与 iOS/Android 开发经验：

- **项目交流 QQ 群：`714985308`**（搜索群号或扫码加入）

<p align="center">
  <img src="docs/assets/qq-group-714985308.png" alt="Phone DSH 交流 QQ 群 714985308" width="280">
</p>
