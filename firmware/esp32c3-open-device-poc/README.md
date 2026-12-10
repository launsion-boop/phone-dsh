# ESP32-C3 `open-device-v1` 参考 PoC（无 PSRAM 真机验证）

本工程用于在无 PSRAM 的 ESP32-C3（QFN32，8 MiB Flash）上验证 [`spec/device/v1/open-device.md`](../../spec/device/v1/open-device.md) 与 [`spec/device/v1/open-device-ota.md`](../../spec/device/v1/open-device-ota.md) 的 Wi-Fi 完整链路：

- **配网态**：Improv BLE (`0x4677`) + Companion Enrollment GATT (`5DBD7000-...` / `5DBD7001-...`)
- **联网态**：跳过 BLE 初始化并调用 `esp_bt_mem_release(ESP_BT_MODE_BLE)` → mDNS `_pdsh-mcp._tcp` (`profile=pdsh-mcp-1`) → 4 KiB 缓冲 Pinned HTTPS (`/mcp` + `/ota/upload`) + 官方 `espressif/mcp-c-sdk 2.2.0`

## 关键实现要点（ESP-IDF v6.2 / `mcp-c-sdk 2.2.0`）

1. **复用 `mcp-c-sdk` 引擎对接 HTTPS**（[main/pdsh_https_mcp.c](main/pdsh_https_mcp.c)）：
   - `mcp-c-sdk 2.2.0` 内置 HTTP Transport 仅支持明文 `httpd_start()`。
   - 在 [sdkconfig.defaults](sdkconfig.defaults) 中关闭 `CONFIG_MCP_TRANSPORT_HTTP_SERVER=n` 与 `CONFIG_MCP_TRANSPORT_HTTP_CLIENT=n`，注册一个极简空 `esp_mcp_transport_t`（注意 `esp_mcp_mgr_init` 校验 8 个函数指针非空，且 `create_config` 必须输出非 `NULL` 占位指针，否则报 `ESP_ERR_NO_MEM`）。
   - 在自建 `esp_https_server` 的 `POST /mcp` handler 中校验 `Host` 与 `Authorization: Bearer <token>` 后直接调用 `esp_mcp_mgr_req_handle()`。
2. **主任务栈与 TLS 缓冲裁剪**（[sdkconfig.defaults](sdkconfig.defaults)）：
   - 运行时签发 ECDSA P-256 自签证书需设置 `CONFIG_ESP_MAIN_TASK_STACK_SIZE=8192`（默认 `3584 B` 会栈溢出）。
   - 设置 `CONFIG_MBEDTLS_SSL_IN_CONTENT_LEN=4096`、`CONFIG_MBEDTLS_SSL_OUT_CONTENT_LEN=4096`、`CONFIG_MBEDTLS_DYNAMIC_BUFFER=y`。
   - 仅保留 ECDSA P-256 / ECDHE 套件，关闭 RSA 密钥交换与服务端未用算法。

## 构建

```bash
source ~/esp/esp-idf/export.sh
cd firmware/esp32c3-open-device-poc
idf.py set-target esp32c3
idf.py build
```

## ESP32-C3（无 PSRAM）真机实测摘要

- 固件体积：`1,283,152 B`（1.22 MiB），静态 DRAM `131,100 B`（40.8%）
- 联网空载（mDNS + HTTPS + MCP + OTA）：`free = 173,276 B`
- 单路 TLS 1.2 (`ECDHE-ECDSA-AES256-GCM-SHA384`) + MCP 全序列：`free = 157,860 B`，`min_free = 136,188 B`
- 双路并发 TLS 1.2 + 并发 MCP：`free = 144,504 B`，`min_free = 135,628 B`

## 配对方式 / Enrollment

本 PoC 没有墨水屏或按键确认 UI，因此只使用 `firmware/components/pdsh_open_device` 的注册包通道：
Improv 配网 + 伴随特征（或二维码）交付 `pdsh-enroll-v1`。它不注册 `POST /pair/request` /
`POST /pair/poll`，也不开放任何未鉴权的明文 HTTP 端口（80）；需要「设备本机点允许」的
`pdsh-lan-pair-v1` 参考实现见 `examples/metalio-open-device`（§3.3）。
