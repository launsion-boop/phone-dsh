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
  <strong><a href="#开放硬件接入">开放硬件接入</a></strong> ·
  <a href="#bot-能力">Bot 能力</a> ·
  <a href="#多端架构与协议规范">架构与规范</a> ·
  <a href="#从源码构建">源码构建</a> ·
  <a href="#仓库与社区">仓库与社区</a>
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

## 开放硬件接入

参考 [`xiaozhi-esp32`](https://github.com/78/xiaozhi-esp32) 的 MCP 硬件控制思路，任何设备实现下方公开协议之一，都可以被小智 Bot 自动发现、配对，并生成 1:1 专属设备 Bot，无需单独开发手机 App。

![小智 Bot 开放硬件接入流程](docs/assets/protocols-overview-zh.svg)

### 按硬件选择协议

| 你的硬件 | 协议 | 连接与能力 | 规范与参考代码 |
| :--- | :--- | :--- | :--- |
| Wi-Fi / 局域网设备：ESP32、墨水屏、树莓派、Linux 服务 | **`open-device-v1`** | 局域网 mDNS 自动发现，支持蓝牙配网、扫码或设备屏幕点按配对；自签 HTTPS 通道直接调用 MCP 工具 | [协议规范](spec/device/v1/open-device.md) · [ESP32 组件](firmware/components/pdsh_open_device/) · [Python 示例](examples/lan-mcp-device/) |
| 纯蓝牙自定义硬件：无 Wi-Fi 的 ESP32、nRF52、随身配件 | **`ble-link-v1`** | 蓝牙直连免配 Wi-Fi，支持大载荷工具调用与断线防重放 | [协议规范](spec/device/v1/ble-link.md) · [纯 C 编解码核](firmware/components/pdsh_link_wire/) · [ESP32 固件](firmware/esp32-reference/) |
| 标准蓝牙传感器与寻物器 | **标准 BLE GATT** | 零 JSON 代码，直接读取电量、温湿度、设备信息与触发提醒 | [接入说明](docs/ble-devices.md) · [样例](examples/ble-standard-device/) |
| Android 电视、机顶盒与投影仪 | **无线 ADB** | 同局域网开启网络 ADB，遥控器确认一次即可截屏识图、按键与飞鼠操控 | [接入说明](docs/android-adb.md) |

### 主协议 `open-device-v1` 怎么工作

1. **持久化身份**：设备首次启动生成固定身份、自签叶证书与 `Bearer` Token，切换路由器 Wi-Fi 时保留配对不重绑。
2. **首次配对**：通过蓝牙 Improv 配网、二维码扫码，或设备屏幕点按「允许」三种方式任选其一，把证书指纹与 Token 交给手机。
3. **标准 MCP 服务**：设备在局域网广播 `_pdsh-mcp._tcp`，在 `POST /mcp` 实现标准 MCP 接口与 `device.meta`，返回名称、矢量图标和工具清单；手机校验指纹固定与 Token 后自动生成 1:1 专属设备 Bot。
4. **按需开启扩展**：复用同一条 HTTPS 通道，不另开端口：
   - [`metalio-elf-app-v1`](spec/device/v1/metalio-elf-app.md)：手机离线编译 RISC-V `.elf` 应用并经确认无线装机
   - [`device.skills`](spec/device/v1/device-skills.md)：硬件向专属 Bot 下发版本化编写指南与设备规范
   - [`open-device-ota-v1`](spec/device/v1/open-device-ota.md) 草案：双槽无线固件升级
   - [`open-device-audio-v1`](spec/device/v1/open-device-audio.md) 草案：硬件麦克风接入手机会议录音与实时转写

小智开源固件板子的局域网 Wi-Fi OTA 中继规范见 [`xiaozhi-firmware.md`](spec/device/v1/xiaozhi-firmware.md)。完整字段、错误码与共享测试向量均在 [`spec/device/v1/`](spec/device/v1/)。

### 快速跑通示例

**无硬件先用 Python 模拟**：

```bash
python3 examples/lan-mcp-device/test_discovery.py
python3 examples/lan-mcp-device/test_server.py
```

带屏幕点按配对与 `device.skills` 的模拟服务见 [`examples/metalio-open-device/`](examples/metalio-open-device/)；纯蓝牙参考固件位于 [`firmware/esp32-reference`](firmware/esp32-reference/)：

```bash
cd firmware/esp32-reference && idf.py set-target esp32s3 && idf.py build flash monitor
```

<details>
<summary><b>查看 ESP32 Wi-Fi 最小接入代码</b></summary>

引入 [`firmware/components/pdsh_open_device`](firmware/components/pdsh_open_device/) 组件，支持 ESP-IDF v5.5 / v6.x 与 ESP32-C3 / S3 / S31，自动处理证书、mDNS、HTTPS `/mcp` 与 `device.meta`：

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

    // 在此调用 ledc_set_duty / gpio_set_level 等外设驱动
    cJSON *res = cJSON_CreateObject();
    cJSON_AddBoolToObject(res, "on", on);
    cJSON_AddNumberToObject(res, "brightness", on ? brightness : 0);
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
        .description = "控制台灯开关与亮度 1-100",
        .input_schema_json =
            "{\"type\":\"object\",\"properties\":{"
            "\"on\":{\"type\":\"boolean\",\"title\":\"开关\"},"
            "\"brightness\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100,\"title\":\"亮度\"}"
            "},\"required\":[\"on\"],\"additionalProperties\":false}",
        .handler = handle_lamp_set,
    };
    ESP_ERROR_CHECK(pdsh_open_device_register_tool(dev, &lamp_tool));
    ESP_ERROR_CHECK(pdsh_open_device_start(dev));
}
```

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
- **离线编译装机与设备技能**：内置离线 WebAssembly LLVM RISC-V 工具链，结合 `device.skills` 指南，在手机端直接生成并编译硬件 `.elf` 应用，经确认后无线安装。
- **流式语音对话与会议转写**：支持语音唤醒对话，以及手机麦克风、蓝牙麦克风与外部硬件音频源的会议录音、实时悬浮字幕与纪要整理。
- **办公连接器与远程服务**：按 `P05` 协议内置 IMAPS/SMTPS 邮箱、GitHub、腾讯文档、OAuth 2.1 / Bearer 自定义远程 MCP 及原生 SSH/SCP，详见 [`native-mcp.md`](spec/v1/native-mcp.md) 与 [`docs/native-ssh.md`](docs/native-ssh.md)。
- **电脑远程配对 `pclink-v1`**：通过独立 `P28` 协议在 Mac / PC 终端启动配对并由手机扫码连接，以端到端加密远程操作电脑会话、Shell 与工作区文件，详见 [`spec/pclink/v1/README.md`](spec/pclink/v1/README.md)。
- **手机系统工具与一次性写审批**：受控调用日历、提醒、相册与内置浏览器；只读查询自动执行，发邮件、删文件、装机刷写等写操作必须经过绑定参数 SHA-256 的一次性前台确认卡。

---

## 多端架构与协议规范

小智 Bot 以 [`spec/`](spec/README.md) 作为跨语言协议真源，在 iOS、Android 与 HarmonyOS 原生宿主上对等实现，共用同一份 Worker 镜像、TypeScript 插件树与 Rust 只读加速器 `xz-shell`。

![小智 Bot 系统架构](docs/assets/architecture-zh.svg)

- **凭据与内核隔离**：Web Worker 无法直连外部网络 Socket，也不接触真实密钥。模型 API Key、邮箱授权码、OAuth Token 与硬件 `Bearer` Token 仅保存在 iOS Keychain 或 Android Keystore，由 `127.0.0.1` 宿主网关精确校验目标地址后在出站时注入。
- **内存 VFS 与 WAL 持久化**：文件读写在内存 VFS 完成，每次变更通过有序二进制通道写入宿主 WAL 并原子落盘，进程被杀或掉电后按最后确认点恢复。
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
| **P01 / P02** | [`spec/v1/channel.md`](spec/v1/channel.md) · [`spec/v1/wal.md`](spec/v1/wal.md) | 宿主与 Worker 有序二进制帧、VFS 变更与 WAL 恢复，四端共享黄金向量 |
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

## 仓库与社区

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
