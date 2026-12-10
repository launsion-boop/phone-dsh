<!-- SPDX-License-Identifier: MIT -->
# Metalio E-Ink 4 Plus — `open-device-v1` ELF 应用扩展组件与参考仿真器

本目录提供面向 **ESP-IDF v5.5+ / v6.x（ESP32-S31）** [CloudZao/Metalio-E-INK4-Plus](https://github.com/CloudZao/Metalio-E-INK4-Plus) `v2.0.89+` 墨水屏固件的 **Metalio ELF 应用扩展组件**（构建于通用可复用组件 [`firmware/components/pdsh_open_device/`](../../firmware/components/pdsh_open_device/) 之上），同时内置可直接在 macOS / Linux 上运行的 **Python 3 TLS 参考仿真器**，便于无真机时完成手机端（iOS / Android）端到端联调与自动化验证。

> **English Summary:** Thin ESP-IDF Metalio ELF-app extension (`pdsh_metalio_open_device`) built on top of the reusable board-agnostic [`pdsh_open_device`](../../firmware/components/pdsh_open_device/) component, plus a runnable Python 3 TLS 1.2+ reference simulator (`sim_server.py`) implementing `spec/device/v1/open-device.md` and `spec/device/v1/metalio-elf-app.md` §3.2 (pinned ECDSA P-256 HTTPS, mDNS `_pdsh-mcp._tcp`, Streamable HTTP `/mcp`, and streaming binary `POST /metalio/apps/upload`).

---

## 目录结构 / Layout

```text
firmware/components/pdsh_open_device/  # 通用可复用 open-device-v1 ESP-IDF 组件（板型无关）
├── CMakeLists.txt
├── idf_component.yml
├── include/
│   ├── pdsh_open_device_identity.h    # NVS "pdsh_id"、P-256 X.509 v3 证书、RFC 7469 SPKI Pin、pdsh-enroll-v1
│   └── pdsh_open_device.h             # mDNS、Pinned HTTPS 中间件、/mcp 分发器与工具/路由注册 API
└── src/
    ├── pdsh_open_device_identity.cc
    └── pdsh_open_device_server.cc

examples/metalio-open-device/          # Metalio E-Ink 4 Plus 精简扩展层与 Python 参考仿真器
├── CMakeLists.txt                     # REQUIRES pdsh_open_device
├── idf_component.yml                  # ESP-IDF Component Manager 清单
├── include/
│   └── pdsh_metalio_open_device.h     # Metalio 对外 C/C++ 头文件 API
├── src/
│   └── pdsh_metalio_server.cc         # 注册 4 个 metalio.* MCP 工具与流式 POST /metalio/apps/upload
├── sim_server.py                      # 可运行的 Python 3 TLS 1.2+ 参考仿真器
├── test_sim_server.py                 # 单元测试与环回 TLS 集成测试
└── README.md                          # 本文档
```

---

## 1. 集成到 Metalio-E-INK4-Plus v2.0.89（ESP32-S31 / ESP-IDF v6.1+）

### 1.1 引入组件 / Add Components

将通用核心组件 `pdsh_open_device` 与 Metalio 扩展组件一同复制到固件仓库的 `components/` 目录（或通过顶层 `CMakeLists.txt` 的 `EXTRA_COMPONENT_DIRS` 引用）：

```bash
cp -R firmware/components/pdsh_open_device \
      /path/to/Metalio-E-INK4-Plus/components/pdsh_open_device
cp -R examples/metalio-open-device \
      /path/to/Metalio-E-INK4-Plus/components/pdsh_metalio_open_device
```

### 1.2 推荐 `sdkconfig` 配置项 / Recommended `sdkconfig` Options

结合 `main/boards/metalio-e-ink4-plus/sdkconfig.defaults`（16 MiB Octal PSRAM + FATFS 挂载于 `/sdcard`），在板级 `sdkconfig.defaults` 中确认开启以下选项：

```ini
# 1. 开启 TLS 服务端与 esp_https_server（TLS 1.2+，IDF v6.x / Mbed TLS 4.x 默认禁用 TLS 1.0/1.1）
CONFIG_MBEDTLS_TLS_SERVER_AND_CLIENT=y
# CONFIG_MBEDTLS_TLS_CLIENT_ONLY is not set
CONFIG_ESP_HTTPS_SERVER_ENABLE=y

# 2. 开启运行时 X.509 证书签发（首次启动生成 ECDSA P-256 自签证书需要 >= 8 KiB 栈空间）
CONFIG_MBEDTLS_X509_CREATE_C=y
CONFIG_MBEDTLS_X509_CRT_WRITE_C=y
CONFIG_ESP_MAIN_TASK_STACK_SIZE=8192

# 3. 支持可选 2752 字节 X-PDSH-Icon-Base64 请求头
CONFIG_HTTPD_MAX_REQ_HDR_LEN=4096
CONFIG_HTTPD_MAX_URI_LEN=1600

# 4. 降低 TLS 单记录缓冲以节省内部 SRAM
CONFIG_MBEDTLS_SSL_IN_CONTENT_LEN=4096
CONFIG_MBEDTLS_SSL_OUT_CONTENT_LEN=4096

# 5. 【ESP32-S31 + ESP-IDF v6.1.1 必配】允许执行加载在 PSRAM 中的 ELF 应用（CONFIG_ELF_LOADER_LOAD_PSRAM=y）
# ESP-IDF v6.1.1 的 ESP32-S31 `cpu_region_protect.c` 在启用 `CONFIG_SPIRAM_PRE_CONFIGURE_MEMORY_PROTECTION=y` 时
# 会把外部 PSRAM（0x50000000-0x51000000）的 PMP 条目 10 锁定为仅 `RW`（无 `X` 执行权限），导致所有 ELF 应用在跳转到
# 入口地址时触发 `Instruction access fault (MCAUSE=0x00000001)` 崩溃重启。关闭此项可保留内部 IRAM/DRAM/ROM/Flash
# 的 PMP 内存保护，同时将外部 PSRAM 窗口配置为 `PMP_NAPOT | RWX`（与 ESP32-P4 一致）。
# CONFIG_SPIRAM_PRE_CONFIGURE_MEMORY_PROTECTION is not set
```

### 1.3 在固件中启动服务与展示配对二维码 / Firmware Usage

在 Wi-Fi 连入局域网且 microSD 卡挂载到 `/sdcard` 之后调用：

```cpp
#include "pdsh_metalio_open_device.h"

void on_wifi_connected_and_sd_ready() {
    pdsh_metalio_config_t cfg = PDSH_METALIO_CONFIG_DEFAULT();
    cfg.port           = 8443;
    cfg.apps_root      = "/sdcard/metalio/e-ink/apps";
    cfg.sd_mount_point = "/sdcard";
    cfg.fw_version     = "2.0.89";
    cfg.display_title  = "Metalio E-Ink 4 Plus";

    ESP_ERROR_CHECK(pdsh_metalio_start(&cfg));

    // 如需挂载额外板级工具（如电量/屏幕刷新），可直接取到底层 pdsh_open_device 句柄注册：
    // pdsh_open_device_handle_t dev = pdsh_metalio_get_open_device_handle();

    // 获取 <= 512 字节的紧凑 pdsh-enroll-v1 JSON，直接编码为 Byte 模式二维码显示在 684x1216 墨水屏上
    // 注意：严禁将 enroll_json 打印到串口日志（内含 Bearer Token）！
    char enroll_json[PDSH_METALIO_ENROLL_JSON_MAX + 1] = {0};
    if (pdsh_metalio_get_enrollment_json(enroll_json, sizeof(enroll_json)) == ESP_OK) {
        render_qr_code_on_epd(enroll_json);
    }
}

// 仅在用户执行「恢复出厂 / 忘记所有已绑定手机」时调用：
// 清除 NVS "pdsh_id" 并重新生成全新 device_id、ECDSA P-256 密钥/证书与 Token，不影响 Wi-Fi 凭证。
void on_user_factory_reset_open_device_identity() {
    ESP_ERROR_CHECK(pdsh_metalio_factory_reset_identity());
}
```

### 1.4 身份持久化与换网策略 / Identity Persistence

由底层 `pdsh_open_device` 统一负责：
- 设备身份存放在独立 NVS 命名空间 **`pdsh_id`**（与 Wi-Fi 凭证 `nvs.net80211` 完全隔离）；
- **更换 Wi-Fi** 时仅清除 `nvs.net80211`，保留 `device_id`、规范主机名 `H = metalio-<last6hexmac>.local`、ECDSA P-256 密钥对/证书与 48 字符 Bearer Token，已绑定手机自动无感重连；
- **恢复出厂** 时调用 `pdsh_metalio_factory_reset_identity()`，生成全新密钥与 Token 并自动重建 HTTPS 与所有已注册路由，旧手机将被 SPKI Pin 或 `401` 拒绝并提示重新扫码绑定。

---

## 2. 二维码注册流程 / Enrollment QR Code Flow (`pdsh-enroll-v1`)

设备将以下紧凑 UTF-8 JSON（≤ 512 字节）以 **Byte 模式** 渲染为二维码显示在墨水屏的「PhoneDSH 无线开发」页面中：

```json
{"v":1,"url":"https://metalio-a1b2c3.local:8443/mcp","pins":["sha256/<44-char-padded-base64>"],"token":"<48-char-ascii>"}
```

1. 手机端（PhoneDSH iOS / Android）扫码或粘贴该 JSON 到「发现 › Metalio 墨水屏（Open-Device HTTPS）」；
2. 手机通过局域网 mDNS 解析 `metalio-a1b2c3.local`（服务 `_pdsh-mcp._tcp.local.`，TXT `profile=pdsh-mcp-1`）；
3. 手机建立 **TLS 1.2+** 连接，发送 SNI = `H`、验证叶证书 **SPKI SHA-256 Pin** + `SAN dNSName == H` + 有效期（`2025-01-01`..`2049-12-31`）+ `EKU serverAuth`（**fail-closed**，不降级到系统 CA 或明文 HTTP）；
4. 证书固定通过后，携带 `Host: H[:port]` 与 `Authorization: Bearer <token>` 调用 `/mcp` 与 `/metalio/apps/upload`。

---

## 3. 协议端点与工具清单 / Endpoints & MCP Tools

所有端点挂载在同一 `pdsh_open_device` Pinned HTTPS 服务上，由共享鉴权中间件统一强制：
- TLS 1.2+，无 HTTP 重定向，`Cache-Control: no-store`
- 禁止 `Origin` 请求头（`403 forbidden`）
- 精确校验 `Host == H`（443 端口）或 `Host == H:port`（`403 forbidden`）
- 常量时间校验 `Authorization: Bearer <token>`（`401 unauthorized`）

### 3.1 `POST /mcp`（Streamable HTTP JSON-RPC 2.0）

支持方法：`initialize`、`notifications/initialized`（HTTP `202`）、`ping`、`tools/list`、`tools/call`。

| MCP 工具名 | 归属层 | 参数 | 返回 JSON（位于 `result.content[0].text`） |
| :--- | :--- | :--- | :--- |
| `device.meta` | `pdsh_open_device` 内置 | `{}` | `pdsh-device-meta/1`：`v=1`, `device_id`, `title`, `chip="esp32s31"`, `fw_version`, `caps=["mcp","metalio_elf_app"]`, 矢量 `logo`（≤ 2048 B，不含 `A/a` 弧指令） |
| `metalio.storage` | `pdsh_metalio_open_device` 注册 | `{}` | `{"mounted":true,"totalBytes":...,"freeBytes":...}` |
| `metalio.list_apps` | `pdsh_metalio_open_device` 注册 | `{}` | `{"apps":[{"name":"...","dir":true,"size":12345,"appId":"...","version":"1.0.0"}]}` |
| `metalio.install_app` | `pdsh_metalio_open_device` 注册 | `{appId, name, nameEn?, version, description?, sha256, elfBase64, iconBase64?}` | 校验 ELF32 LE `ET_DYN` `EM_RISCV(243)` 与 SHA-256，原子写入 `<apps_root>/<name>/<name>.elf` + 原版 `manifest.json`，返回 `{"ok":true,"appId","name","bytes","sha256"}` |
| `metalio.remove_app` | `pdsh_metalio_open_device` 注册 | `{name}` | 校验安全单层目录名，递归删除 `<apps_root>/<name>`，返回 `{"ok":true,"name","deleted":N}` |

### 3.2 `POST /metalio/apps/upload`（零拷贝流式二进制 ELF 安装）

通过 `pdsh_open_device_register_route()` 挂载在同一 Pinned HTTPS 服务上，自动继承 Host/Origin/Bearer 安全中间件。手机端优先使用该流式端点（仅在收到 `404`/`405` 时回退到 MCP `metalio.install_app`）。

**请求头 / Request Headers：**

| Header | 必填 | 说明 |
| :--- | :---: | :--- |
| `Authorization` | 是 | `Bearer <token>` |
| `Content-Type` | 是 | `application/octet-stream` |
| `Content-Length` | 是 | ELF 字节数（`1..4194304`，即 ≤ 4 MiB；不支持 chunked） |
| `X-PDSH-SHA256` | 是 | ELF 完整 SHA-256（64 位小写 hex） |
| `X-PDSH-App-Id` | 是 | `^[a-z][a-z0-9_-]{0,47}$` |
| `X-PDSH-App-Name` | 是 | 应用目录名（RFC 3986 percent-encoded UTF-8 或安全 ASCII，解码后 1–40 字节 FAT32 安全名） |
| `X-PDSH-App-Version` | 是 | `X.Y.Z` 语义版本号 |
| `X-PDSH-App-Name-En` | 否 | 英文名（percent-encoded UTF-8，解码后 ≤ 64 字节，默认同 `App-Name`） |
| `X-PDSH-App-Desc` | 否 | 应用简介（percent-encoded UTF-8，解码后 ≤ 240 字节） |
| `X-PDSH-Icon-Base64` | 否 | 2752 字符 Base64 编码的 2064 字节 `XZIC` v1 128×128 1-bit 图标 |

**响应 / Responses：**
- `200 OK`：`{"ok":true,"appId":"...","name":"...","bytes":N,"sha256":"..."}`
- 错误统一返回 `{"ok":false,"code":"...","message":"..."}`：
  - `400 bad_request` · `401 unauthorized` · `403 forbidden`
  - `409 app_install_busy`（单并发互斥锁保护）
  - `413 app_too_large`（> 4 MiB）
  - `422 invalid_elf` / `checksum_mismatch`（已清理 `.tmp.elf`，旧版本完好）
  - `500 storage_error` · `503 storage_unmounted`

### 3.3 `POST /pair/request` & `POST /pair/poll`（免扫码局域网直连配对，`pdsh-lan-pair-v1`）

遵循 `spec/device/v1/open-device.md` §2.3.1 与 `spec/device/v1/metalio-elf-app.md` §3.3，在同一 TLS 1.2+ HTTPS
服务上提供两个无需 Bearer Token 的配对端点（仍严格校验 `Origin` 缺失、`Host == H[:port]`、
`Content-Type: application/json`、Body ≤ 512 B，单并发 60 秒 TTL）。协议**没有验证码**，只有两步：

- **`POST /pair/request`**：请求 `{"v":1,"clientName":"<1..32 字符>","pairSecret":"<32 小写十六进制>"}`；
  若已有未过期配对返回 `409 pair_busy`，否则把 `pairSecret`、客户端名称与请求来源 IP 存入 RAM，回调
  `on_pair_request(&prompt)` 让墨水屏显示 `clientName (sourceIP)` 与 `[拒绝] [允许]`，并返回
  `200 {"ok":true,"status":"pending","expiresIn":60}`。
- **`POST /pair/poll`**：请求 `{"v":1,"pairSecret":"<32-hex>"}`（常量时间单字段校验）；返回
  `200 {"ok":true,"status":"pending"|"denied"|"expired"}`；用户在屏幕点「允许」调用
  `pdsh_metalio_pair_decide(request_id, true)` 后，仅下一次匹配轮询返回
  `200 {"ok":true,"status":"approved","enrollment":{...}}`，随后会话立即清零销毁（凭据绝不重复发放）。
  未知或已销毁的 `pairSecret` 返回 `404 {"ok":false,"code":"pair_not_found"}`。

C++ 的 `pdsh_metalio_pair_prompt_t` 只携带设备内部使用的 16-hex `request_id`、客户端名称、来源 IP 与 TTL；
`pairSecret` 从不进入屏幕或日志。两条配对路由是唯一 `skip_bearer_auth = true` 的入口，设备不会为此另开
未鉴权的明文 HTTP 端口（80）。

---

## 4. 使用 Python TLS 参考仿真器联调手机端 / Running the Python Simulator

### 4.1 启动本地仿真器 / Start the Simulator

```bash
# 本地临时目录启动（自动生成 ECDSA P-256 证书、SPKI Pin 与 Token，并在终端打印 pdsh-enroll-v1 JSON）
python3 examples/metalio-open-device/sim_server.py --port 8443

# 持久化身份目录 + macOS 局域网 mDNS 广播（把 192.168.1.100 换成你 Mac 的局域网 IP，供真机手机扫码/粘贴联调）
python3 examples/metalio-open-device/sim_server.py \
    --hostname metalio-sim001.local \
    --port 8443 \
    --state-dir /tmp/metalio-sim-state \
    --publish-mdns 192.168.1.100
```

终端输出的 `enroll JSON` 可直接粘贴到 PhoneDSH iOS/Android 的 Metalio 连接框（或生成二维码扫码）完成真机 E2E 测试；安装的 `.elf` 与原版 `v2.0.89` 兼容 `manifest.json` 会直接落在 `--apps-root`（默认 `<state-dir>/apps`）目录中。

### 4.2 运行自动化单元测试 / Run Unit & TLS Tests

```bash
python3 -m unittest discover -s examples/metalio-open-device -p 'test_*.py' -v
```

测试覆盖：
- OpenSSL 独立交叉核对 RFC 7469 SPKI SHA-256 Pin 与 X.509 v3 证书扩展（`CA:FALSE` critical、`serverAuth`、`SAN dNSName`、P-256）；
- 身份持久化与 Factory Reset 密钥/Token 轮换；
- TLS SNI 不匹配拒绝、`Host` 失配（403）、`Origin` 拒绝（403）、Bearer 鉴权失败（401）、Pin 失配客户端 fail-closed；
- MCP `initialize` / `notifications/initialized` / `tools/list` / `device.meta` / `metalio.storage` / `metalio.list_apps` / `metalio.install_app` / `metalio.remove_app`；
- 流式 `POST /metalio/apps/upload` 正常上传（含中文 percent-encoded 应用名与 2752 字符 `XZIC` 图标）、原版 `manifest.json` 字段校验、校验和失配（422）、非法 ELF 头（422）、超 4 MiB（413）、并发互斥（409）与 SD 未挂载（503）。

---

## 5. ELF 应用运行时能力与联网指南 / ELF App Capabilities & Networking (`app_api.h` ABI 1)

PhoneDSH 手机端离线编译器（[`examples/probe-app/FirmwareBuilder/metalio-sdk.js`](../probe-app/FirmwareBuilder/metalio-sdk.js)，iOS 与 Android 共用）内置了与 Metalio `v2.0.89+` 固件完全同步的 `app_api.h` / `app_util.h` / `decimal.h`，对话 Bot（`MetalioAuthoringGuide`）可直接编写并离线编译 **联网型原生 ELF 应用**（如实时天气、RSS/新闻、行情看板、Webhook 与远程 API 客户端）。

- **已支持的托管网络能力**（`XZ_APP_CAP_NETWORK | XZ_APP_CAP_DNS | XZ_APP_CAP_PING | XZ_APP_CAP_FILES`）：
  - **协议**：HTTP/HTTPS（`XZ_APP_NET_HTTP`）、WebSocket/WSS（`XZ_APP_NET_WEBSOCKET`）、TCP（`XZ_APP_NET_TCP`）、TLS（`XZ_APP_NET_TLS`）、定远端 UDP（`XZ_APP_NET_UDP`），每应用最多 4 条并发句柄。
  - **异步轮询模型**：`network_open` / `network_prepare` / `network_resolve` / `network_ping` / `download_start` 均在宿主 PSRAM 工作线程异步执行，ELF 应用通过 `timer_start` 在 UI 线程轮询 `network_get_status` → `network_read` → `network_close`（并在 `set_on_exit` 释放句柄）；使用网络期间宿主默认关闭 30 秒空闲自动断网计时。
  - **下载与音频直链**：`download_start` 可将 HTTP(S) GET 直接流式落盘到应用私有目录；`audio_play` 支持 `XZ_APP_AUDIO_URL` 在线播放。
- **能力边界**：
  - 网络接口仅支持**客户端出站**，不提供监听端口（Server）。
  - **蓝牙 / BLE 未对 ELF 应用开放**（固件内 NimBLE 与串口蓝牙仅用于系统翻页器与蓝牙音频/HID）。
- 完整能力矩阵与结构体校验规则见 [`spec/device/v1/metalio-elf-app.md`](../../spec/device/v1/metalio-elf-app.md) §5。
