<p align="right">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="docs/assets/logo.png" alt="小智 Bot" width="144">
</p>

<h1 align="center">小智 Bot</h1>

<p align="center">
  <strong>运行在 iPhone、Android 与 HarmonyOS 上的本地 AI Bot 与开放硬件控制中枢</strong><br>
  <sub>由 Xiaozhi &amp; Tono AI Team 联合开源 · 开放硬件接入协议 · 多角色本地 Bot</sub>
</p>

<p align="center">
  <a href="https://apps.apple.com/app/phone-dsh/id6828310755"><img src="https://img.shields.io/badge/App%20Store-iOS-000000?style=for-the-badge&amp;logo=apple&amp;logoColor=white&amp;labelColor=1F2937" alt="App Store iOS"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/Android-APK-16A34A?style=for-the-badge&amp;logo=android&amp;logoColor=white&amp;labelColor=1F2937" alt="Android APK"></a>
  <a href="https://github.com/launsion-boop/phone-dsh/releases/latest"><img src="https://img.shields.io/badge/HarmonyOS-HAP-0A59F7?style=for-the-badge&amp;logo=harmonyos&amp;logoColor=white&amp;labelColor=1F2937" alt="HarmonyOS HAP"></a>
  <img src="https://img.shields.io/badge/Google%20Play-%E5%8D%B3%E5%B0%86%E4%B8%8A%E7%BA%BF-94A3B8?style=for-the-badge&amp;logo=googleplay&amp;logoColor=white&amp;labelColor=64748B" alt="Google Play 即将上线">
</p>

<p align="center">
  <strong><a href="#开放硬件接入协议">开放硬件接入协议</a></strong> ·
  <a href="#open-device-v1-配对与服务端契约">open-device-v1</a> ·
  <a href="#ble-link-v1-与标准-ble-gatt">ble-link-v1</a> ·
  <a href="#硬件扩展协议">扩展协议</a> ·
  <a href="#硬件接入示例">接入示例</a> ·
  <a href="#bot-能力">Bot 能力</a> ·
  <a href="#多端架构与协议规范">架构与规范</a> ·
  <a href="#从源码构建">源码构建</a>
</p>

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-chat.png" width="225" alt="小智 Bot 主对话界面"><br>
      <sub><b>小智 Bot 对话</b><br>本地工作区与多轮执行</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-devices.png" width="225" alt="开放硬件发现界面"><br>
      <sub><b>开放硬件发现</b><br>按公开签名过滤附近设备</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-discover-connectors.png" width="225" alt="办公与远程连接器界面"><br>
      <sub><b>办公与远程连接器</b><br>邮箱 · GitHub · 腾讯文档 · MCP</sub>
    </td>
  </tr>
</table>

> 社区开源项目，与 DeepSeek 官方无隶属或背书关系。Bot 对话引擎原样装载 DeepSeek Harness `0.2.2-rc.1`，锁定信息见 [`plugins/dsh-pin.json`](plugins/dsh-pin.json)，不修改上游源码。部分吉祥物与美术资源不适用 MIT 许可，详见 [NOTICE](NOTICE)。

---

## 开放硬件接入协议

参考 [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) 的 MCP 硬件控制思路，任何硬件只要实现下方任一公开协议，即可被小智 Bot 发现、校验凭据并绑定为 1:1 专属设备 Bot。完整协议文本、JSON Schema 与共享测试向量见 [`spec/`](spec/README.md)。

![小智 Bot 开放硬件接入协议](docs/assets/protocols-overview-zh.svg)

### 硬件协议一览

发现引擎只展示匹配以下受支持签名的设备，自动忽略周边无关蓝牙广播与网段主机：

| 适用硬件 | 协议标识与状态 | 发现签名与入口 | 安全与信任边界 | 规范与参考代码 |
| :--- | :--- | :--- | :--- | :--- |
| Wi-Fi 硬件与局域网服务：ESP32-C3/S3/S31、墨水屏、树莓派、Linux 服务 | **`open-device-v1`**<br>`lan-mcp-v1`<br>`implemented` | mDNS **`_pdsh-mcp._tcp.local.`**<br>SRV 指向规范主机名 `H:<port>`<br>TXT 含 **`profile=pdsh-mcp-1`** | 自签 ECDSA P-256 TLS 1.2+ **SPKI 公钥指纹固定** + `Bearer` Token；支持 Improv BLE `0x4677`、二维码或 `pdsh-lan-pair-v1` 本机点按配对 | [`open-device.md`](spec/device/v1/open-device.md) · [`lan-mcp.md`](spec/device/v1/lan-mcp.md)<br>[`pdsh_open_device`](firmware/components/pdsh_open_device/) · [`lan-mcp-device`](examples/lan-mcp-device/) |
| 纯蓝牙自定义工具硬件：无 Wi-Fi 的 ESP32、nRF52、电池节点、随身外设 | **`ble-link-v1`**<br>`implemented` | BLE 广播 **PDSH Link Service**：<br>`6e400100-7f1b-4c5a-9a1e-786c696e6b00`<br>不广播 `0x4677` | BLE 加密绑定 + `HELLO` 扩展协商 + 4096 B 三阶段分片 RPC + NVS 16 槽写操作幂等回执 | [`ble-link.md`](spec/device/v1/ble-link.md) · [`tonolink-board.md`](spec/device/v1/tonolink-board.md)<br>[`pdsh_link_wire`](firmware/components/pdsh_link_wire/) · [`esp32-reference`](firmware/esp32-reference/) |
| 标准蓝牙传感器与寻物器 | **标准 BLE GATT**<br>`implemented` | GATT Service：`0x180F` 电量、`0x181A` 温湿度、`0x180A` 设备信息、`0x1802` 提醒 | 系统蓝牙连接 + App 内按设备开关「允许读取 / 允许提醒」 | [`docs/ble-devices.md`](docs/ble-devices.md)<br>[`ble-standard-device`](examples/ble-standard-device/) |
| Android 电视、机顶盒与投影仪 | **无线 TCP/IP ADB**<br>`implemented` | 局域网 **`TCP 5555`**，结合 Bonjour `_androidtvremote2._tcp` / `_googlecast._tcp` 与有界子网探测 | 手机本机生成 RSA 密钥对握手 + 电视遥控器一次确认 | [`docs/android-adb.md`](docs/android-adb.md) |

---

### `open-device-v1` 配对与服务端契约

```mermaid
sequenceDiagram
    autonumber
    participant Dev as 局域网硬件 / 服务
    participant Host as 小智 Bot 原生宿主
    participant Bot as 1:1 专属设备 Bot

    Dev->>Host: mDNS 广播 _pdsh-mcp._tcp.local. · TXT profile=pdsh-mcp-1
    Note over Dev,Host: 首次信任交付三选一：<br/>1. Improv BLE 0x4677 + 加密特征读取注册包<br/>2. 扫码读取 pdsh-enroll-v1 二维码<br/>3. 本机点按配对 POST /pair/request -> /pair/poll
    Host->>Dev: POST /mcp · SPKI Pin 校验 + Bearer Token -> initialize / tools/list / device.meta
    Dev-->>Host: 返回设备标题、芯片、24x24 矢量 Logo、工具 Schema 与可选 device.skills
    Host-->>Bot: 创建 1:1 专属设备 Bot 并注入设备工具集
    Bot->>Host: 对话触发工具调用 · 写操作需前台一次确认
    Host->>Dev: POST /mcp tools/call
    Dev-->>Bot: 返回执行结果 JSON
```

1. **持久化身份与自签叶证书**：
   - 首次启动在非易失存储生成固定小写 UUID v4 `device_id`、规范主机名 `H` 如 `pdsh-a1b2c3.local`、32–128 字节随机可见 ASCII `token`，以及 **ECDSA P-256 X.509 v3 自签叶证书**，要求 `SAN dNSName == H`、`BasicConstraints = CA:FALSE`、有效期覆盖 `2025-01-01` 至 `2049-12-31` 以适配无 RTC 芯片。
   - 切换 Wi-Fi 路由器时保留证书与 `token`，已绑手机可在新局域网直接重连；仅恢复出厂时重新生成。
2. **三种首次信任交付方式**：三者统一输出不超过 512 字节的封闭 JSON 注册包 `pdsh-enroll-v1`：
   ```json
   {"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"<32-to-128-printable-ascii>"}
   ```
   - **BLE + Wi-Fi 设备**：广播 Improv Wi-Fi `0x4677`，短按实体键完成配网后，由手机加密读取伴随特征 `5DBD7001-9E78-42D4-854F-DE5EBBFFA363`，读取一次或满 60 秒即清零锁定。
   - **纯 Wi-Fi 带屏或机身贴码设备**：将上述 JSON 编码为二维码供手机扫码。
   - **带屏按键免扫码配对 `pdsh-lan-pair-v1`**：手机向同一 HTTPS 端口发送 `POST /pair/request` 并携带 128-bit 临时随机数 `pairSecret`，设备屏幕弹出客户端名称与来源 IP 的确认提示，用户点按「允许」后手机轮询 `POST /pair/poll` 一次性获取注册包，并校验当前 TLS 叶证书 `candidatePin` 一致。
3. **`POST /mcp` JSON-RPC 2.0 服务端与安全门禁**：
   - 携带 `Origin` 请求头一律返回 `403 Forbidden`，防止浏览器 DNS Rebinding。
   - 校验 TLS 1.2+、`SNI == H`、`Host == H[:port]` 与常时间比对 `Authorization: Bearer <token>`，鉴权失败返回 `401`。
   - 实现 5 个标准方法：`initialize`、`notifications/initialized`、`ping`、`tools/list` 最多 64 个工具、`tools/call`。
4. **`device.meta` 与 1:1 专属设备 Bot**：
   - `device.meta` 返回设备 `title`、`chip`、`fw_version`、`caps` 及可选 24×24 矢量 `logo`，详见 [`open-device.md` §4](spec/device/v1/open-device.md)。
   - `tools/list` 每个工具声明闭合 JSON Schema，绑定后自动注入对应 1:1 设备 Bot，详见 [`device-bot.md`](spec/device/v1/device-bot.md)。

---

### `ble-link-v1` 与标准 BLE GATT

标准 BLE GATT 面向无需 JSON 或 MCP 解析的简单传感器与外设，固件暴露下表 SIG 特征后，手机直接通过 `ble_devices`、`ble_read` 与 `ble_alert` 访问：

| 能力 | Service UUID | Characteristic UUID | 数据编码 |
| :--- | :---: | :---: | :--- |
| 电池电量 | `0x180F` | `0x2A19` | `uint8`，范围 `0..100%` |
| 环境温湿度 | `0x181A` | `0x2A6E` / `0x2A6F` | 小端 `sint16` 单位 `0.01 °C` / `uint16` 单位 `0.01%` |
| 厂商与型号 | `0x180A` | `0x2A29` / `0x2A24` | UTF-8 字符串 |
| 即时提醒 | `0x1802` | `0x2A06` | 单字节写入：`0` 停、`1` 轻度、`2` 强提醒 |

纯蓝牙自定义工具硬件实现 `ble-link-v1`，可复用 [`firmware/components/pdsh_link_wire`](firmware/components/pdsh_link_wire/) 纯 C 编解码核：

- **GATT 服务**：Primary Service `6e400100-7f1b-4c5a-9a1e-786c696e6b00`，包含 `ctl_rx` `...0101`、`ctl_tx` `...0102` 及保留特征 `audio_up` `...0103`。
- **分片与能力协商**：帧格式为 `op:u8 | req_id:u16 LE | len:u16 LE | payload ≤ 505 B | crc16_ccitt_false:u16 LE`，按 `ATT_MTU` 自动分片；`HELLO` `bit10` 与 `HELLO_ACK` `bit20` 加 `"PDSH"` 尾标签协商最大 4096 B JSON RPC。
- **断线防重放**：写操作走 `0x54 UPLOAD` → `0x55 COMMIT` 携带 `request_id` 与 64 位 `idem_key` → `0x56 RESULT`；固件操作外设前写入 NVS 回执槽，重连后只查回执不重复执行。

---

### 硬件扩展协议

扩展能力全部复用 `open-device-v1` 的同一个 SPKI-pinned HTTPS 服务与 Bearer 鉴权，不新增明文端口：

| 扩展协议 | 状态 | 能力声明与路由 | 用途 | 规范 |
| :--- | :---: | :--- | :--- | :--- |
| **`metalio-elf-app-v1`** | `implemented` | `caps: ["metalio_elf_app"]`<br>`POST /metalio/apps/upload` + `metalio.*` | Bot 编写 C 源码，手机离线 WASI LLVM 编译 RISC-V `.elf`，经审批确认无线写入设备 SD 卡 | [`metalio-elf-app.md`](spec/device/v1/metalio-elf-app.md) |
| **`pdsh-device-skill/1`** | `implemented` | `tools/list` 暴露 `device.skills` | 设备向专属 Bot 下发版本化编写指南与硬件规范，同 ID 高版本覆盖且不越权放宽审批边界 | [`device-skills.md`](spec/device/v1/device-skills.md) |
| **`open-device-ota-v1`** | `draft` | `caps: ["ota"]`<br>`POST /ota/upload` | 携带 `X-PDSH-Chip` 与 `X-PDSH-SHA256` 流式写入非活动分区，配合双槽自动回滚 | [`open-device-ota.md`](spec/device/v1/open-device-ota.md) |
| **`open-device-audio-v1`** | `draft` | `caps: ["audio_in"]`<br>`GET /audio/stream` 或 Omi BLE `19B10000-...` | 以 RFC 7845 Ogg Opus / L16 或 BLE 音频流将硬件麦克风接入手机会议录音与实时转写 | [`open-device-audio.md`](spec/device/v1/open-device-audio.md) |

针对小智开源固件板子的局域网 Wi-Fi OTA 中继协议处于 iOS DEBUG 阶段，规范见 [`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md)。

---

### 硬件接入示例

<details open>
<summary><b>ESP32 Wi-Fi 最小工具服务端与纯蓝牙参考固件</b></summary>

引入 [`firmware/components/pdsh_open_device`](firmware/components/pdsh_open_device/) 组件，支持 ESP-IDF v5.5 / v6.x 与 ESP32-C3 / S3 / S31，自动完成 NVS 证书生成、mDNS 广播、TLS `/mcp` 鉴权与 `device.meta` 应答：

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

    // 在此调用 ledc_set_duty / gpio_set_level 等外设驱动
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
        .description = "控制台灯开关、亮度 1-100 与色温 warm/neutral/cool",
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

纯蓝牙参考固件位于 [`firmware/esp32-reference`](firmware/esp32-reference/)：

```bash
cd firmware/esp32-reference && idf.py set-target esp32s3 && idf.py build flash monitor
```

</details>

<details>
<summary><b>Python 局域网模拟硬件</b></summary>

无实体硬件时，可用仓库自带的 Python 模拟服务验证 `_pdsh-mcp._tcp` 发现、TLS SPKI Pin、Bearer 鉴权与工具调用：

```bash
python3 examples/lan-mcp-device/test_discovery.py
python3 examples/lan-mcp-device/test_server.py
```

Metalio `open-device-v1`、`pdsh-lan-pair-v1` 与 `device.skills` 模拟器见 [`examples/metalio-open-device/`](examples/metalio-open-device/)。

</details>

<details>
<summary><b>Android 电视无线 ADB 工具集</b></summary>

电视开启网络 ADB 调试 `TCP 5555` 后，手机通过原生 Socket 完成 RSA 握手、遥控器一次确认即生成专属电视 Bot：

| 场景 | 调用工具 | 行为 |
| :--- | :--- | :--- |
| 查看当前画面 | `android_screenshot` | 抓取电视 PNG 截屏供多模态模型识别画面或弹窗 |
| 打开应用与遥控按键 | `android_launch_app` / `android_key` | 拉起应用或下发 `HOME`、`BACK`、`MEDIA_PLAY_PAUSE`、`VOLUME_*` |
| 弹窗关闭与文本搜索 | `android_ui_dump` → `android_tap` → `android_input_text` | 解析无障碍控件树精准点击并输入文字 |
| 非标页面指针操控 | 顶栏 60Hz 体感飞鼠与触控板 | 手机陀螺仪控光标加方向键映射 |

</details>

---

## Bot 能力

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-welcome.png" width="210" alt="小智 Bot 欢迎界面"><br>
      <sub><b>3D 形象与语音唤醒</b><br>多造型配色与状态动作反馈</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-drawer.png" width="210" alt="多 Bot 侧边抽屉"><br>
      <sub><b>多角色 Bot 列表</b><br>内置「小智 Bot」与「我的设备」</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/assets/screenshot-bot-info.png" width="210" alt="Bot 定制界面"><br>
      <sub><b>自定义角色与配置</b><br>独立记忆、权限与定时例行任务</sub>
    </td>
  </tr>
</table>

- **多角色 Bot 与独立工作区**：内置主助手「小智 Bot」与硬件中枢「我的设备」，支持新建自定义 Bot。每个 Bot 独立持有文件目录、对话记录、长期记忆与定时例行任务，支持 Bot 间异步派发任务。
- **对话式硬件发现与 1:1 设备 Bot**：在对话中要求扫描附近设备即可并行触发 BLE、局域网开放硬件与 Android 电视发现；每台绑定硬件对应一个独立设备 Bot，多台同类设备互不串台。
- **离线编译装机与设备技能**：内置离线 WebAssembly LLVM RISC-V 工具链，结合 `device.skills` 版本化指南，在手机端直接生成并编译硬件 `.elf` 应用，经确认后无线安装。
- **流式语音对话与会议转写**：支持语音唤醒对话，以及手机麦克风、蓝牙麦克风与外部硬件音频源的会议录音、实时悬浮字幕与纪要整理。
- **办公连接器与远程服务**：按 `P05` 协议内置 IMAPS/SMTPS 邮箱、GitHub、腾讯文档、OAuth 2.1 / Bearer 自定义远程 MCP 及原生 SSH/SCP，详见 [`native-mcp.md`](spec/v1/native-mcp.md) 与 [`docs/native-ssh.md`](docs/native-ssh.md)。
- **电脑远程配对 `pclink-v1`**：通过独立 `P28` 协议在 Mac / PC 终端启动配对并由手机扫码连接，以端到端加密远程操作电脑会话、Shell 与工作区文件，详见 [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md)。
- **手机系统工具与一次性写审批**：受控调用日历、提醒、相册与内置浏览器；只读查询自动执行，发邮件、删文件、装机刷写等写操作必须经过绑定参数 SHA-256 的一次性前台确认卡。

---

## 多端架构与协议规范

小智 Bot 以 [`spec/`](spec/README.md) 作为跨语言协议真源，在 iOS、Android 与 HarmonyOS 原生宿主上对等实现，共用同一份 Worker 镜像、TypeScript 插件树与 Rust 只读加速器 `xz-shell`。

![小智 Bot 系统架构](docs/assets/architecture-zh.svg)

![硬件接入与 1:1 设备会话平面](docs/assets/device-plane-zh.svg)

- **凭据与内核隔离**：Web Worker 无法直连外部网络 Socket，也不接触真实密钥。模型 API Key、邮箱授权码、OAuth Token 与硬件 `Bearer` Token 仅保存在 iOS Keychain 或 Android Keystore，由 `127.0.0.1` 宿主网关精确校验 `scheme + host + port + path` 后在出站时注入。
- **内存 VFS 与 WAL 持久化**：文件读写在内存 VFS 完成，每次变更带单调递增 `mseq` 通过有序二进制通道写入宿主 WAL 并原子落盘，进程被杀或掉电后按最后确认点恢复。
- **Rust 原生只读加速器 `xz-shell`**：共享 [`shell/`](shell/README.md) 工作区，在路径沙箱内提供 `rg`、`jaq`/`jq` 与 `tree-sitter` 查询，输出有界并支持中途取消。

### 多端实现

| 维度 | iOS · Swift 6 | Android · Kotlin + Compose | HarmonyOS · 实验适配 |
| :--- | :--- | :--- | :--- |
| 系统与工程 | iOS 17.0+，SwiftPM 模块 `Sources/PhoneDSH*` 与 [`examples/probe-app`](examples/probe-app/) | API 26+，Gradle 多模块 `android/`，含 `:app` 示例与可嵌入 `com.phonedsh:lib` AAR | `harmony/` ArkTS 与 Rust host 适配 |
| Worker 承载 | `WKWebView` 独立 `WebContent` 进程，支持 Jetsam 后恢复 | 独立 `Android WebView`，严格 CSP 锁定 `127.0.0.1` | `harmony/web` 引擎适配 |
| 本地工具链 | Rust `XCFramework` + 端侧 WASI CPython / jq / LLVM RISC-V | Rust JNI + WASI + 按次授权 proot Ubuntu 24.04，见 [`android/README.md`](android/README.md) | Rust `pdsh_host` ABI 适配 |
| 硬件与网络栈 | `CoreBluetooth`、`Network.framework` Bonjour + SPKI Pin、原生 ADB/SSH | Android BLE GATT、`NsdManager` + `X509TrustManager` SPKI Pin、Kotlin NIO ADB/SSH | 基础宿主桥接与权限适配 |

### 跨端协议注册表

| 协议域 | 权威规范 | 覆盖边界 |
| :--- | :--- | :--- |
| **P01 / P02** | [`spec/v1/channel.md`](spec/v1/channel.md) · [`spec/v1/wal.md`](spec/v1/wal.md) | 宿主与 Worker 有序二进制帧、VFS 变更与 WAL 恢复，Swift / TS / Rust / Kotlin 共享黄金向量 |
| **P05** | [`gateway-security.md`](spec/v1/gateway-security.md) · [`native-mcp.md`](spec/v1/native-mcp.md) | 回环出网白名单、凭据范围注入、原生与远程 MCP、云端语音与账号凭据 |
| **P07** | [`spec/device/v1/`](spec/device/v1/) | `open-device-v1`、`lan-mcp`、`ble-link`、`device-bot`、`device-skills`、`metalio-elf-app`、`tonolink-board` |
| **P25 – P27** | [`spec/bot/v1/README.md`](spec/bot/v1/README.md) · [`spec/bot/v2/README.md`](spec/bot/v2/README.md) | Bot 事件日志与副作用账本、工具面与审批策略、记忆、唤醒、例行任务、行投影与交互卡片 |
| **P28** | [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md) | 手机与 Mac / PC 配对认证及端到端加密通道 |

---

## 从源码构建

### 环境依赖

| 平台 | 要求 |
| :--- | :--- |
| 公共依赖 | Node.js ≥ 24.9、npm、pnpm；锁定的上游 DSH 检出 [`plugins/dsh-pin.json`](plugins/dsh-pin.json) `0.2.2-rc.1`；改动 [`shell/`](shell/README.md) 时需 Rust stable |
| iOS | macOS、Xcode 26+、Swift 6.3+、XcodeGen，目标 iOS 17.0+ |
| Android | JDK 17+、Android SDK API 26–35；重编 Rust JNI 时需 Android NDK |

### 检出上游依赖并构建

```bash
# 1. 检出并构建锁定的上游 DeepSeek Harness
export PDSH_DSH_CHECKOUT="$PWD/../deepseek-harness"
git clone https://github.com/deepseek-ai/deepseek-harness "$PDSH_DSH_CHECKOUT"
git -C "$PDSH_DSH_CHECKOUT" checkout 66491b05e3f05ad35bcdd4f6cd7ed26041d9e3db
(cd "$PDSH_DSH_CHECKOUT" && export CI=true LEFTHOOK=0 && pnpm install --frozen-lockfile && pnpm build)

mkdir -p "$HOME/.config/phone-dsh"
echo "$PDSH_DSH_CHECKOUT" > "$HOME/.config/phone-dsh/dsh-checkout"
(cd plugins && npm ci)
node plugins/scripts/dsh-checkout.mjs --verify

# 2. 打包双端共用的 Worker 运行时镜像
bash scripts/ci/build-web-dist.sh --source "$PDSH_DSH_CHECKOUT" --store /tmp/phone-dsh-pnpm-store
examples/probe-app/scripts/copy-bundle-assets.sh --checkout "$PDSH_DSH_CHECKOUT" --force

# 3. 构建 iOS 模拟器
(cd examples/probe-app && xcodegen generate && \
  xcodebuild -scheme PhoneDSHProbe -destination 'generic/platform=iOS Simulator' build CODE_SIGNING_ALLOWED=NO)

# 4. 构建 Android Debug APK
(cd android && ./gradlew :app:assembleDebug)

# 5. 运行跨端协议与门禁检查
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-spec,phone-plugins,phone-sdk,phone-no-dsh-patch
```

---

## 仓库目录、安全与社区

```text
phone-dsh/
├── spec/                  # 跨语言协议规范、JSON Schema 与共享黄金测试向量
├── firmware/              # 嵌入式组件 pdsh_open_device、pdsh_link_wire 纯 C 核与 ESP32 参考工程
├── Sources/PhoneDSH*      # iOS/macOS Swift 6 宿主模块群
├── android/               # Android Kotlin + Compose 工程，含 :app 与 :lib AAR
├── plugins/               # Worker 侧 TypeScript 插件树、Bot 运行时与打包脚本
├── shell/                 # Rust 原生只读加速器 xz-shell
├── examples/              # iOS Probe App、Python 局域网 MCP / Metalio 模拟硬件、BLE 标准外设样例
├── Tests/                 # Swift 单元测试与跨端黄金向量回归套件
└── docs/                  # 架构文档、硬件与连接器说明、协议变更记录
```

- **本地数据与零遥测**：仓库不含行为统计或遥测上报代码；工作区与 WAL 仅存放在手机本地沙箱；网络请求只发往用户自行配置的模型服务商或显式授权绑定的硬件与 MCP 服务。安全漏洞请通过 GitHub **Security → Report a vulnerability** 提交。
- **贡献与许可**：协作流程见 [`CONTRIBUTING.md`](CONTRIBUTING.md)；代码以 [MIT License](LICENSE) 开源，第三方许可与排除资源见 [NOTICE](NOTICE)、[plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md) 与 [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md)。
- **交流社区**：QQ 群 `714985308`

<p align="center">
  <img src="docs/assets/qq-group-714985308.png" alt="小智 Bot 交流 QQ 群 714985308" width="260">
</p>
