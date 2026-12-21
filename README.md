<p align="center">
  <img src="docs/assets/logo.png" alt="Phone DSH · XiaoZhi Bot" width="144">
</p>

<h1 align="center">Phone DSH · 小智 Bot</h1>

<p align="center">
  <strong>运行在 iPhone / Android / HarmonyOS 手机本地的 DeepSeek Harness 运行时与开放硬件接入中枢</strong><br>
  <sub>由 Xiaozhi &amp; Tono AI Team 联合开源 · 零云端中转 · 用一套公开协议让 ESP32、蓝牙外设、墨水屏、Android 电视与电脑直连手机 AI Bot</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755">App Store（iPhone）</a> ·
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest">Android APK / HarmonyOS HAP</a> ·
  <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong><a href="#一开放接入协议总览核心">开放接入协议总览</a></strong> ·
  <a href="#12-open-device-v1局域网-https-mcp-与三种配对方式">open-device-v1（LAN）</a> ·
  <a href="#13-ble-link-v1-纯蓝牙工具协议与标准-gatt">ble-link-v1（BLE）</a> ·
  <a href="#14-硬件扩展协议端侧编译--设备技能--ota--音频">硬件扩展协议</a> ·
  <a href="#15-接入实战esp32--android-电视--电脑-pclink--无硬件模拟">接入实战</a> ·
  <a href="#二核心产品能力">产品能力</a> ·
  <a href="#三系统架构与跨端协议基线">系统架构</a> ·
  <a href="#四快速开始">快速开始</a>
</p>

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-bot-chat.png" width="205" alt="小智 Bot 主对话界面"><br>
      <sub><b>小智 Bot 主对话</b><br>本地 DSH 运行时与引导</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-discover-devices.png" width="205" alt="开放硬件统一发现界面"><br>
      <sub><b>开放硬件统一发现</b><br>小智 Link / 墨水屏 / BLE / 电视 / PC</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="205" alt="办公与 MCP 连接器界面"><br>
      <sub><b>办公与 MCP 连接器</b><br>邮箱 / GitHub / 腾讯文档 / 自定义 MCP</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshot-pc-pairing.png" width="205" alt="PCLink 电脑扫码配对界面"><br>
      <sub><b>PCLink 电脑协同</b><br>一行命令 + 扫码端到端加密直连</sub>
    </td>
  </tr>
</table>

> **声明**：本项目为社区开源项目，与 DeepSeek 官方无隶属或背书关系。项目在手机端原样装载官方 DeepSeek Harness（当前锁定版本 [`0.2.2-rc.1`](plugins/dsh-pin.json)，不修改、不拷贝上游源码），通过标准插件、本地回环协议与开放硬件契约补齐移动端系统与外设能力。部分吉祥物与美术资源不在 MIT 授权范围内，详见 [NOTICE](NOTICE)。

---

## 为什么做 Phone DSH？

做一款带 AI 能力的硬件（ESP32、蓝牙传感器、电子墨水屏、桌面机器人），或者想让手机上的 AI 直接控制客厅电视与电脑，通常绕不开两座大山：**要么每做一款硬件都得重头写 iOS / Android 双端配网 App 并维护云端中转后台；要么只能做一层薄薄的聊天套壳，既管不了手机本地文件，也连不上身边的蓝牙与局域网设备。**

Phone DSH 把这两件事合成一套开放体系：
1. **手机即开放硬件的通用 MCP Client 与控制中枢**：参考 [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) 的 MCP 硬件控制思路，任何硬件只需按下方公开协议广播并暴露工具，即可自动获得**手机发现卡片、安全绑定、矢量图标、零前端代码原生控制面板与 1:1 专属 AI Bot**，**无需自研 App、无需云端中转**；
2. **手机即完整的本地 Agent 运行时**：在 iPhone / Android / HarmonyOS 沙箱内原样运行官方 DeepSeek Harness 内核，叠加 WAL 掉电恢复工作区、Rust 只读加速器（`xz-shell`）、端侧 WASI LLVM 编译链、多角色 Bot 协作与高危操作一次性审批门禁。

---

## 一、开放接入协议总览（核心）

> **面向硬件、嵌入式、IoT 与工具开发者**：本节是 Phone DSH 最核心的开放接入契约入口。只要你的设备、局域网服务或电脑满足下表中的任一协议签名，即可直接接入手机 App 与小智 Bot。所有跨语言规范、JSON Schema 与共享黄金测试向量均托管于 [`spec/`](spec/README.md)。

![Phone DSH 开放接入协议全景图](docs/assets/protocols-overview-zh.svg)

### 1.1 一张表选定你的接入协议

发现引擎**仅展示明确匹配受支持协议的设备**（自动过滤周边杂乱蓝牙与网段主机）。按设备形态任选一条接入路径：

| 接入对象 | 协议标识 | **精确发现签名 / 入口** | 安全与信任边界 | 接入后自动获得的能力 | 规范与参考实现 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Wi-Fi 硬件 / 局域网服务**<br>（ESP32-C3/S3/S31、墨水屏、树莓派、Linux/Python/Go 服务） | **`open-device-v1`**<br>`lan-mcp-v1`<br>（`implemented`） | mDNS **`_pdsh-mcp._tcp.local.`**<br>SRV 指向规范主机名 `H:<port>`<br>TXT 含 **`profile=pdsh-mcp-1`** | 自签 ECDSA P-256 TLS 1.2+ **SPKI 公钥指纹固定** + `Bearer` Token；支持 **Improv BLE (`0x4677`) / 二维码 / 本机两步点按配对 (`pdsh-lan-pair-v1`)** | 发现卡片 + 自定义矢量 Logo + Schema 原生控制面板 + 1:1 专属设备 Bot + 可选扩展（应用安装/技能/OTA/音频） | 规范：[`open-device.md`](spec/device/v1/open-device.md) · [`lan-mcp.md`](spec/device/v1/lan-mcp.md)<br>参考：[`pdsh_open_device`](firmware/components/pdsh_open_device/) · [`lan-mcp-device`](examples/lan-mcp-device/) |
| **纯蓝牙自定义工具硬件**<br>（无 Wi-Fi 的 ESP32、nRF52、电池节点、随身配件） | **`ble-link-v1`**<br>（`implemented`） | BLE 广播 **PDSH Link Service**：<br>`6e400100-7f1b-4c5a-9a1e-786c696e6b00`<br>（不广播 `0x4677`） | BLE 加密绑定 + `HELLO` 扩展协商（`bit10`/`bit20`）+ 4096 B 三阶段分片 RPC + NVS 16 槽写操作幂等回执 | **零配网步骤即连** + 原生面板 + 1:1 专属设备 Bot + 掉线重连不重放动作 | 规范：[`ble-link.md`](spec/device/v1/ble-link.md) · [`tonolink-board.md`](spec/device/v1/tonolink-board.md)<br>参考：[`pdsh_link_wire`](firmware/components/pdsh_link_wire/) · [`esp32-reference`](firmware/esp32-reference/) |
| **标准蓝牙传感器 / 寻物器**<br>（现成外设或极简单片机） | **标准 BLE GATT**<br>（`implemented`） | GATT Service：<br>`0x180F` 电量 · `0x181A` 温湿度<br>`0x180A` 设备信息 · `0x1802` 提醒 | 系统蓝牙连接 + App 内逐设备开启「允许读取 / 允许提醒」 | **免写任何 JSON / MCP 解析**，直接通过 `ble_devices` / `ble_read` / `ble_alert` 读写 | 说明：[`docs/ble-devices.md`](docs/ble-devices.md)<br>样例：[`ble-standard-device`](examples/ble-standard-device/) |
| **Android 电视 / 机顶盒 / 投影仪** | **无线 TCP/IP ADB**<br>（`implemented`） | 局域网 **`TCP 5555`**；同步融合 Bonjour（`_androidtvremote2._tcp` / `_googlecast._tcp`）与子网有界探测 | 手机本机生成 RSA 密钥对握手 + 电视遥控器一次确认 | **零改固件、免装受控 App**；`android_*` 工具 + 多模态看屏操控 + 60Hz 体感飞鼠 | 说明：[`docs/android-adb.md`](docs/android-adb.md) |
| **Mac / PC 工作区协同** | **`pclink-v1`**<br>（`P28`，冻结契约） | 电脑终端运行一行命令启动插件，手机扫码或输入配对码 | `pair.auth` 屏幕单次秘钥认证 + 端到端加密（E2E）防中继窃听与篡改 | 手机远程操控电脑 DSH 会话、Shell、工作区文件与前台审批 | 规范：[`spec/pclink/v1/README.md`](spec/pclink/v1/README.md) |
| **小智固件生态板子** | **`xiaozhi-firmware-v1`**<br>（iOS DEBUG） | 局域网 Wi-Fi OTA 中继（`http://<手机IP>:8781/xiaozhi/ota/`） | 同局域网私有地址白名单，仅通过小智原生 OTA 协议下发 | 免改小智固件、免数据线；手机端拉取修改源码、离线编译并无线刷机 | 规范：[`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md) |
| **远程 MCP / 邮箱 / SSH** | **Native & Remote MCP**<br>（`P05`） | `https://.../mcp`（OAuth 2.1 PKCE / Bearer）、IMAPS/SMTPS、原生 SSH/SCP | 凭据全部驻留系统 Keychain / Keystore，宿主精确校验 `scheme+host+port+path` 后注入 | 腾讯文档、GitHub、QQ/网易/Gmail 邮箱与远程 Linux 主机统一接入 Bot | 规范：[`native-mcp.md`](spec/v1/native-mcp.md) · [`docs/native-ssh.md`](docs/native-ssh.md) |

---

### 1.2 `open-device-v1`：局域网 HTTPS MCP 与三种配对方式

任何联网设备（ESP32 / 墨水屏 / 树莓派 / 局域网服务）只需完成以下 **4 步最小契约**，即可原生融入 Phone DSH：

```mermaid
sequenceDiagram
    autonumber
    participant Dev as 局域网硬件 / 服务
    participant Host as Phone DSH 原生宿主
    participant Bot as 1:1 专属设备 Bot

    Dev->>Host: mDNS 广播 _pdsh-mcp._tcp.local. (TXT: profile=pdsh-mcp-1)
    Note over Dev,Host: 首次信任建立（三选一）：<br/>① Improv BLE (0x4677) + 伴随加密特征读取注册包<br/>② 扫码读取 pdsh-enroll-v1 二维码<br/>③ 两步本机点按配对 POST /pair/request → /pair/poll
    Host->>Dev: POST /mcp（SPKI Pin 强校验 + Bearer Token）→ initialize / tools/list / device.meta
    Dev-->>Host: 返回设备标题、芯片、24×24 矢量 Logo、工具 Schema 与可选 device.skills
    Host-->>Bot: 自动生成 1:1 专属设备 Bot 与原生触控面板
    Bot->>Host: 用户自然语言指令触发工具调用（写操作弹出一次性前台审批）
    Host->>Dev: POST /mcp tools/call
    Dev-->>Bot: 返回执行结果 JSON
```

1. **持久化身份与自签叶证书（免公网 CA）**：
   - 首次启动在非易失存储生成固定小写 UUID v4 `device_id`、规范主机名 `H`（如 `pdsh-a1b2c3.local`，仅小写字母/数字/连字符）、32–128 字节随机 ASCII `token`，以及 **ECDSA P-256 X.509 v3 自签叶证书**（`SAN dNSName == H`、`BasicConstraints = CA:FALSE`、有效期建议 `2025-01-01` 至 `2049-12-31` 以兼容无 RTC 单片机）。
   - **换网保留身份**：切换路由器 Wi-Fi 时保留证书与 `token`，已绑手机可在新局域网无感重连；仅恢复出厂时重生成。
2. **三种信任交付方式（统一输出 `pdsh-enroll-v1` 注册包，≤ 512 字节封闭 JSON）**：
   ```json
   {"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"<32-to-128-printable-ascii>"}
   ```
   - **有 BLE + Wi-Fi**：广播 Improv Wi-Fi（`0x4677`）→ 短按实体键配网 → 加密读取伴随特征 `5DBD7001-9E78-42D4-854F-DE5EBBFFA363`（读取一次或 60 秒后清零锁定）。
   - **纯 Wi-Fi 有屏/标签**：将上述紧凑 JSON 生成二维码供手机扫码。
   - **带屏/按键免扫码（`pdsh-lan-pair-v1`）**：手机向同一 HTTPS 端口发 `POST /pair/request`（携带 128-bit 内存随机数 `pairSecret`），设备屏幕弹出 `客户端名 (来源IP) [拒绝] [允许]`，用户本机点一次「允许」后手机轮询 `POST /pair/poll` 一次性获取注册包并校验 TLS 叶证书 `candidatePin` 匹配。
3. **承载 `POST /mcp`（JSON-RPC 2.0）与三条强制门禁**：
   - 带 `Origin` 头一律返回 `403 Forbidden`（阻断浏览器 DNS Rebinding）；
   - 校验 `SNI == H`、`Host == H[:port]` 与常时间比较 `Authorization: Bearer <token>`（失败回 `401`）；
   - 实现 5 个标准方法：`initialize`、`notifications/initialized`、`ping`、`tools/list`（≤ 64 个工具）与 `tools/call`。
4. **实现 `device.meta` 与工具 Schema → 自动获得图标与零代码原生面板**：
   - `device.meta` 返回设备 `title`、`chip`、`fw_version`、`caps` 与可选 24×24 矢量 `logo`（[`open-device.md` §4](spec/device/v1/open-device.md)）；
   - `tools/list` 中每个参数按闭合 JSON Schema 自动映射为原生控件（[`device-panel.md`](spec/device/v1/device-panel.md)）：
     - `{"type": "boolean"}` → **原生开关（Toggle）**
     - `{"type": "integer" | "number", "minimum": ..., "maximum": ...}` → **原生滑块（Slider）**
     - `{"type": "string", "enum": [...]}` → **原生选择器（Picker）**

---

### 1.3 `ble-link-v1` 纯蓝牙工具协议与标准 GATT

- **极简标准 BLE GATT（零 JSON 解析）**：固件仅暴露以下标准 SIG 特征，即可被手机直接读取或触发提醒：

  | 能力 | Service UUID | Characteristic UUID | 编码格式 |
  | :--- | :---: | :---: | :--- |
  | **电池电量** | `0x180F` | `0x2A19` | `uint8`（`0..100%`） |
  | **环境温湿度** | `0x181A` | `0x2A6E` / `0x2A6F` | 小端 `sint16`（`0.01 °C`）/ `uint16`（`0.01%`） |
  | **厂商与型号** | `0x180A` | `0x2A29` / `0x2A24` | UTF-8 字符串 |
  | **即时提醒** | `0x1802` | `0x2A06` | 单字节写入：`0` 停 / `1` 轻度 / `2` 强提醒 |

- **`ble-link-v1` 完整蓝牙工具通道**（纯 C 编解码核见 [`firmware/components/pdsh_link_wire`](firmware/components/pdsh_link_wire/)）：
  - **GATT 服务**：Primary Service `6e400100-7f1b-4c5a-9a1e-786c696e6b00`（不广播 `0x4677`），配 `ctl_rx` (`...0101`)、`ctl_tx` (`...0102`) 与兼容保留的 `audio_up` (`...0103`)。
  - **帧与协商**：`op:u8 | req_id:u16 LE | len:u16 LE | payload(≤505B) | crc16_ccitt_false:u16 LE`，按 `ATT_MTU` 自动分片；`HELLO`（`bit10`）/ `HELLO_ACK`（`bit20` + `"PDSH"` 扩展尾标签）协商最大 4096 B JSON RPC。
  - **断线防重放**：`0x54 UPLOAD` → `0x55 COMMIT`（带 `request_id` + 64 位 `idem_key`）→ `0x56 RESULT`；固件写 GPIO 前先落 NVS，蓝牙重连后只查回执绝不重复执行。

---

### 1.4 硬件扩展协议（端侧编译 · 设备技能 · OTA · 音频）

所有扩展均直接复用 `open-device-v1` 的同一个 Pinned HTTPS 服务器与 Bearer 鉴权，**不另开明文端口、不造私有二进制协议**：

| 扩展协议 | 状态 | 能力声明 / 路由 | 解决什么问题 | 规范 |
| :--- | :---: | :--- | :--- | :--- |
| **Metalio ELF 应用装机**<br>`metalio-elf-app-v1` | `implemented` | `caps: ["metalio_elf_app"]`<br>`POST /metalio/apps/upload` + `metalio.*` 工具 | 一句话让 Bot 写 C 源码 → 手机离线 WASI LLVM 编译 RISC-V `.elf` → 经审批卡确认后无线装入墨水屏 SD 卡 | [`metalio-elf-app.md`](spec/device/v1/metalio-elf-app.md) |
| **设备版本化技能**<br>`pdsh-device-skill/1` | `implemented` | `tools/list` 暴露 `device.skills` | 硬件向专属设备 Bot 注入屏幕尺寸、设计规范与编写技巧（同 ID 高版本胜出，无法越权修改审批与安全边界） | [`device-skills.md`](spec/device/v1/device-skills.md) |
| **无线双槽 OTA**<br>`open-device-ota-v1` | `draft` | `caps: ["ota"]` + `POST /ota/upload` | 携带 `X-PDSH-Chip` 与 `X-PDSH-SHA256` 流式写入非活动槽，配合双槽自动回滚防刷砖 | [`open-device-ota.md`](spec/device/v1/open-device-ota.md) |
| **开放硬件音频流**<br>`open-device-audio-v1` | `draft` | `caps: ["audio_in"]` + `GET /audio/stream`（RFC 7845 Ogg Opus / L16）或兼容 Omi BLE `19B10000-...` | 带麦硬件直接接入手机会议录音、实时悬浮字幕转写与结构化纪要管线 | [`open-device-audio.md`](spec/device/v1/open-device-audio.md) |

---

### 1.5 接入实战：ESP32 · Android 电视 · 电脑 PCLink · 无硬件模拟

<details open>
<summary><b>案例 A：ESP32 Wi-Fi（30 行 C 代码接入台灯）与纯蓝牙参考固件</b></summary>

使用内置组件 [`firmware/components/pdsh_open_device`](firmware/components/pdsh_open_device/)（支持 ESP-IDF v5.5 / v6.x，覆盖 ESP32-C3 / S3 / S31），自动完成 NVS 证书生成、mDNS 广播、TLS `/mcp` 与 `device.meta` 应答：

```c
#include "pdsh_open_device.h"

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
    int brightness = cJSON_IsNumber(cJSON_GetObjectItemCaseSensitive(args, "brightness"))
        ? cJSON_GetObjectItemCaseSensitive(args, "brightness")->valueint : 80;
    const cJSON *mode_item = cJSON_GetObjectItemCaseSensitive(args, "mode");
    const char *mode = cJSON_IsString(mode_item) ? mode_item->valuestring : "neutral";

    // 在此驱动硬件，例如 ledc_set_duty(...) / gpio_set_level(...)
    cJSON *res = cJSON_CreateObject();
    cJSON_AddBoolToObject(res, "on", on);
    cJSON_AddNumberToObject(res, "brightness", on ? brightness : 0);
    cJSON_AddStringToObject(res, "mode", mode);
    *out_result = res;
    return ESP_OK;
}

void start_esp32_lamp_server(void) {
    pdsh_open_device_config_t cfg = PDSH_OPEN_DEVICE_CONFIG_DEFAULT();
    cfg.chip = "esp32c3";
    cfg.display_title = "书桌智能台灯";
    cfg.fw_version = "1.0.0";

    pdsh_open_device_handle_t dev = NULL;
    ESP_ERROR_CHECK(pdsh_open_device_create(&cfg, &dev));

    static const pdsh_open_device_tool_t lamp_tool = {
        .name = "lamp.set",
        .description = "控制书桌台灯开关、亮度(1-100)与色温(warm/neutral/cool)",
        .input_schema_json =
            "{\"type\":\"object\",\"properties\":{"
            "\"on\":{\"type\":\"boolean\",\"title\":\"电源开关\"},"
            "\"brightness\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100,\"title\":\"亮度\"},"
            "\"mode\":{\"type\":\"string\",\"enum\":[\"warm\",\"neutral\",\"cool\"],\"title\":\"色温\"}"
            "},\"required\":[\"on\"],\"additionalProperties\":false}",
        .handler = handle_lamp_set,
    };
    ESP_ERROR_CHECK(pdsh_open_device_register_tool(dev, &lamp_tool));
    ESP_ERROR_CHECK(pdsh_open_device_start(dev));
}
```

无 Wi-Fi 场景可直接刷入纯蓝牙 NimBLE 参考固件 [`firmware/esp32-reference`](firmware/esp32-reference/)：
```bash
cd firmware/esp32-reference && idf.py set-target esp32s3 && idf.py build flash monitor
```

</details>

<details>
<summary><b>案例 B：客厅 Android 电视零改固件控制（无线 ADB + 视觉闭环 + 体感飞鼠）</b></summary>

开启电视「网络 ADB 调试（`TCP 5555`）」后，在「发现 → 设备 → Android 电视」或对话中说 *「连一下客厅电视」*，手机以原生 Socket 完成 RSA 握手、电视遥控器一次确认即生成专属电视 Bot：

| 自然语言指令 | 底层原生 MCP 工具链 | 实际效果 |
| :--- | :--- | :--- |
| *「截张屏看看电视现在播什么」* | `android_screenshot` → 多模态识图 | 抓取电视 PNG 画面识别当前内容或弹窗 |
| *「打开哔哩哔哩」「暂停」「音量调小」* | `android_launch_app` / `android_key` | 拉起应用或下发 `HOME` / `BACK` / `MEDIA_PLAY_PAUSE` / `VOLUME_*` |
| *「关掉升级弹窗，再搜 航拍中国」* | `android_ui_dump` → `android_tap` → `android_input_text` | 解析无障碍控件树精准点击并输入文本 |
| 网页或非标界面自由选点 | 顶栏一键切出 **60Hz 体感飞鼠 / 触控板** | 手机陀螺仪低延迟控光标 + 方向键映射 |

</details>

<details>
<summary><b>案例 C：30 秒无硬件体验（Python 模拟开放硬件）&amp; 电脑 PCLink</b></summary>

- **Python 局域网 MCP 模拟硬件**（完整实现 `_pdsh-mcp._tcp`、TLS SPKI Pin、Bearer 鉴权与 `light.set`）：
  ```bash
  python3 examples/lan-mcp-device/test_discovery.py
  python3 examples/lan-mcp-device/test_server.py
  ```
- **Metalio `open-device-v1` + `pdsh-lan-pair-v1` + `device.skills` 模拟器**：参见 [`examples/metalio-open-device/`](examples/metalio-open-device/)。
- **电脑 PCLink**：在 Mac / PC 终端安装并配对（详见 [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md)），手机在「发现 → 电脑 (Mac / PC)」扫码即可端到端加密接入电脑 DSH。

</details>

---

## 二、核心产品能力

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-welcome.png" width="210" alt="小智 Bot 欢迎引导"><br>
      <sub><b>3D 小智形象与首次唤醒</b><br>多造型配色与实时动作反馈</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="多 Bot 侧边抽屉"><br>
      <sub><b>多角色 Bot 与「我的设备」中枢</b><br>独立工作区、记忆与定时任务</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-info.png" width="210" alt="自定义 Bot 造型与配色"><br>
      <sub><b>自由创建与个性化 Bot</b><br>角色、权限、记忆与例行任务独立管理</sub>
    </td>
  </tr>
</table>

1. **多角色 Bot 协作与独立持久工作区**：内置主助手 **「小智 Bot」** 与硬件中枢 **「我的设备」**，支持自由创建自定义 Bot；每个 Bot 拥有独立工作目录、对话历史、长期记忆与定时例行任务（Routine），支持多 Bot 间异步派活与结果回传。
2. **对话式硬件发现 + 1:1 专属设备 Bot**：直接语音或文字说 *「看看附近有什么设备」*，自动触发并行发现并弹出原生连接卡；每台设备绑定为独立 1:1 设备 Bot，多台同类设备互不串台。
3. **手机端离线编译硬件应用与技能注入**：内置离线 WebAssembly LLVM RISC-V 工具链与 `device.skills` 版本化技能体系，一句话生成并编译硬件程序，经审批确认无线装机。
4. **流式语音对话、会议录音与实时字幕**：支持语音唤醒对话与多音源（手机麦 / 蓝牙麦 / TonoLink / `open-device-audio`）会议录音、实时悬浮字幕与结构化纪要。
5. **手机系统能力、内置浏览器与高危操作审批门禁**：受控调用日程、提醒、相册识图、内置受控 Agent 浏览器 MCP 与办公连接器（IMAPS/SMTPS 邮箱、GitHub、腾讯文档等）；只读查询自动执行，发邮件、删文件、装机刷写等写操作强制弹出绑定参数 SHA-256 的**一次性前台确认卡**。

---

## 三、系统架构与跨端协议基线

Phone DSH 采用 **「一套跨语言权威协议契约（[`spec/`](spec/README.md)），iOS / Android / HarmonyOS 原生宿主对等实现」** 的架构：多端共享同一份官方 DSH Worker 运行时镜像、同一套 TypeScript 插件树与同一个 Rust 原生工具核（`xz-shell`），将持久化、凭据安全、硬件通信与系统生命周期完全留在原生宿主。

![Phone DSH 系统架构图](docs/assets/architecture-zh.svg)

![硬件接入与 1:1 设备会话平面](docs/assets/device-plane-zh.svg)

### 3.1 核心工程与安全设计

- **Agent 内核与真实密钥彻底隔离**：官方 DSH 运行在无界面 Web Worker 中，无法自建外部网络 Socket，也接触不到任何真实密钥。模型 API Key、邮箱授权码、OAuth Token 与硬件 `Bearer` Token 仅驻留 **iOS Keychain / Android Keystore**，经 `127.0.0.1` 宿主网关精确校验目标 `scheme + host + port + path` 后在出站瞬间注入。
- **内存级读写 + WAL 掉电可恢复**：Worker 在内存 VFS 高速读写文件，每次写操作带单调递增 `mseq` 通过有序二进制通道写入宿主 WAL 并原子落盘，进程被杀或掉电后按最后确认点无损恢复。
- **Rust 原生只读加速器（`xz-shell`）**：共享 [`shell/`](shell/README.md) Rust 工作区，在路径沙箱内提供毫秒级 `rg`、`jaq/jq` 与 `tree-sitter` 查询，输出有界且可随时取消。

### 3.2 多端实现矩阵

| 维度 | iOS（Swift 6 / iOS 17.0+） | Android（Kotlin + Compose / API 26+） | HarmonyOS（实验适配） |
| :--- | :--- | :--- | :--- |
| **工程形态** | SwiftPM 模块群 `Sources/PhoneDSH*` + [`examples/probe-app`](examples/probe-app/) | Gradle 多模块 `android/`（`:app` 示例 APK + 可嵌入第三方应用的 `com.phonedsh:lib` AAR） | `harmony/`（ArkTS + Rust host partial 适配） |
| **Worker 承载** | `WKWebView` 独立 `WebContent` 进程，支持 Jetsam 回收后热恢复 | 独立 `Android WebView`（严格 CSP 锁死 `127.0.0.1` 回环） | `harmony/web` 引擎适配 |
| **本地编译与扩展** | Rust `XCFramework` + 端侧 WASI（CPython / jq / 离线 LLVM RISC-V） | Rust JNI + WASI + 按次授权的 **proot Ubuntu 24.04** 容器（[`android/README.md`](android/README.md)） | Rust `pdsh_host` ABI 适配 |
| **硬件与网络栈** | `CoreBluetooth`、`Network.framework`（Bonjour + SPKI Pin）、原生 ADB/SSH | Android BLE GATT、`NsdManager` + `X509TrustManager` SPKI Pin、Kotlin NIO ADB/SSH | 基础宿主桥接与权限适配 |

### 3.3 核心跨端协议注册表速查

所有跨进程、跨语言与持久化边界均登记于 **[`spec/README.md`](spec/README.md)**（任何变更须遵循先冻结契约与黄金向量、双端同步实现的协作规则）：

| 协议域 | 权威规范与向量 | 覆盖边界 |
| :--- | :--- | :--- |
| **P01 / P02** | [`spec/v1/channel.md`](spec/v1/channel.md) · [`spec/v1/wal.md`](spec/v1/wal.md) | 宿主 ↔ Worker 有序二进制帧、VFS 变更与 WAL 恢复（Swift / TS / Rust / Kotlin 共享黄金向量） |
| **P05** | [`gateway-security.md`](spec/v1/gateway-security.md) · [`native-mcp.md`](spec/v1/native-mcp.md) | 回环出网白名单、凭据范围注入、原生与远程 MCP 路由、云端语音与账号凭据 |
| **P07** | [`spec/device/v1/`](spec/device/v1/) | `open-device-v1`、`lan-mcp`、`ble-link`、`device-panel`、`device-bot`、`device-skills`、`metalio-elf-app`、`tonolink-board` |
| **P25 – P27** | [`spec/bot/v1/README.md`](spec/bot/v1/README.md) · [`spec/bot/v2/README.md`](spec/bot/v2/README.md) | Bot 事件日志与副作用账本、工具面与审批策略、记忆/唤醒/例行任务、行投影与交互卡片 |
| **P28** | [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md) | 手机 ↔ Mac/PC 中继认证、扫码配对与端到端加密通道 |

---

## 四、快速开始

### 4.1 依赖要求

| 依赖项 | 版本要求 |
| :--- | :--- |
| **公共依赖** | Node.js ≥ 24.9、npm、pnpm；锁定的官方 DSH 检出（[`plugins/dsh-pin.json`](plugins/dsh-pin.json)，`0.2.2-rc.1`）；修改 [`shell/`](shell/README.md) 时需 Rust stable |
| **iOS 端** | macOS + Xcode 26+、Swift 6.3+、XcodeGen（`brew install xcodegen`），iOS 17.0+ |
| **Android 端** | JDK 17+、Android SDK（API 26–35）；重编 Rust JNI 时需 Android NDK |

### 4.2 检出并构建锁定版本的官方 DSH（双端共用）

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

### 4.3 构建 iOS / Android 客户端与运行门禁

```bash
# 1. 打包双端共用的 Worker 运行时镜像（不提交进 Git）
bash scripts/ci/build-web-dist.sh --source "$PDSH_DSH_CHECKOUT" --store /tmp/phone-dsh-pnpm-store
examples/probe-app/scripts/copy-bundle-assets.sh --checkout "$PDSH_DSH_CHECKOUT" --force

# 2. 构建 iOS 模拟器（真机签名请在 project.yml 中替换 DEVELOPMENT_TEAM 与 Bundle ID）
(cd examples/probe-app && xcodegen generate && \
  xcodebuild -scheme PhoneDSHProbe -destination 'generic/platform=iOS Simulator' build CODE_SIGNING_ALLOWED=NO)

# 3. 构建 Android Debug APK
(cd android && ./gradlew :app:assembleDebug)

# 4. 运行跨端协议黄金向量与门禁检查
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-spec,phone-plugins,phone-sdk,phone-no-dsh-patch
```

---

## 五、仓库结构、安全与社区

```text
phone-dsh/
├── spec/                  # 跨语言权威协议契约、JSON Schema 与共享黄金测试向量（核心入口）
├── firmware/              # 嵌入式参考实现：pdsh_open_device、pdsh_link_wire 纯 C 核、ESP32 参考工程
├── Sources/PhoneDSH*      # iOS/macOS Swift 6 宿主模块群（Host/Log/Gateway/Engine/Bot/BLE/LAN/ADB/SSH/Mail/PCLink/Shell）
├── android/               # Android Kotlin + Compose 工程（:app, :lib AAR, :bot, :dsh, :engine, :net, :domain, :core, :shell）
├── plugins/               # Worker 侧 TypeScript 插件树、Bot 运行时与镜像打包器（含 dsh-pin.json）
├── shell/                 # Rust 原生只读加速器 xz-shell（rg / jaq / tree-sitter / C ABI & JNI）
├── examples/              # iOS Probe App、Python 局域网 MCP / Metalio 模拟硬件、BLE 标准外设样例
├── Tests/                 # Swift 单元测试与跨端黄金向量回归套件
└── docs/                  # 系统架构详解、硬件与连接器文档、协议变更单（protocol-changes/）
```

- **本地优先与零遥测**：仓库不含任何行为统计或遥测上报代码；工作区与 WAL 仅保存在手机本地沙箱中；请求仅直连你自行配置的模型服务商或显式授权绑定的硬件与 MCP 服务。安全漏洞请通过 GitHub **Security → Report a vulnerability** 私密提交。
- **贡献与开源许可**：协作规则见 [`CONTRIBUTING.md`](CONTRIBUTING.md)；项目以 **[MIT License](LICENSE)** 开源（© 2026 Xiaozhi & Tono AI Team），第三方许可声明见 [NOTICE](NOTICE)、[plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md) 与 [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md)。
- **交流社区（QQ 群：`714985308`）**：欢迎 ESP32 / 小智生态 / 自定义蓝牙与局域网硬件 / 移动端 Agent 开发者加入交流硬件协议接入与双端开发。

<p align="center">
  <img src="docs/assets/qq-group-714985308.png" alt="Phone DSH 交流 QQ 群 714985308" width="260">
</p>
