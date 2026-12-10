<!-- SPDX-License-Identifier: MIT -->
# phoneDSH 开放硬件无线 OTA 扩展协议 v1（`open-device-ota-v1`）

- **状态**：`draft`（草案）
- **适用对象**：需要支持手机局域网无线升级固件的 Wi-Fi 开放硬件（[open-device.md](open-device.md) 可选扩展）

---

## 1. 开启条件与能力声明

仅当硬件同时满足以下条件时，手机端启用无线 OTA 能力：
1. 硬件已按 [open-device.md](open-device.md) 建立 Pinned HTTPS LAN MCP 连接；
2. `device.meta` 的 `caps` 包含 **`"ota"`**，且准确返回编译目标 **`chip`** 与当前 **`fw_version`**；
3. 推荐在 `device.meta` 中额外返回可选字段 **`boot_id`**（非负整数 `0..2^32-1`，每次重启单调递增），用于 OTA 重启后确证设备已切入新镜像。

---

## 2. 二进制流上传端点（`POST /ota/upload`）

与 `/mcp` 共用设备同一个 HTTPS Server、SPKI Pin 与 `Authorization: Bearer <token>` 鉴权，挂载独立二进制流路径 **`POST /ota/upload`**：

### 2.1 必需请求头
| Header | 要求 |
| :--- | :--- |
| `Authorization` | `Bearer <token>`（与 `/mcp` 相同） |
| `Content-Type` | `application/octet-stream` |
| `Content-Length` | 固件镜像准确字节数（`> 0`，不得超过非活动 OTA 槽位容量） |
| `X-PDSH-Chip` | 目标芯片型号，必须精确等于设备真实编译目标（与 `device.meta.chip` 一致） |
| `X-PDSH-SHA256` | 固件镜像完整 SHA-256（64 位小写 hex） |

### 2.2 设备端执行顺序
1. 校验 `Authorization` 令牌；
2. 校验必需请求头完整且 `X-PDSH-Chip` 匹配自身真实编译芯片；
3. 校验 `Content-Length` 不超过非活动 OTA 分区容量；
4. 抢占单并发 OTA 写入锁（同时仅允许 1 个 OTA 会话）；
5. 流式接收二进制并写入非活动槽位，同时增量计算 SHA-256；
6. 写毕校验实算 SHA-256 等于 `X-PDSH-SHA256` 且镜像头合法；
7. 提交下次启动槽位标记，返回 `200 OK` 与 `{"ok":true,"rebooting":true}`，延迟约 200 ms 后重启。

---

## 3. 统一错误响应与状态码

所有非 2xx 响应返回 `Content-Type: application/json`，格式为 `{"ok":false,"code":"<code_name>","message":"<short text>"}`：

| HTTP 状态码 | `code` | 含义 |
| :---: | :--- | :--- |
| `400` | `bad_request` | 缺少必需请求头或格式非法 |
| `401` | `unauthorized` | Bearer 鉴权失败 |
| `409` | `chip_mismatch` | 请求芯片与设备真实编译目标不符（跨芯片防刷砖拦截） |
| `409` | `ota_busy` | 已有进行中的 OTA 写入 |
| `413` | `image_too_large` | 镜像超过非活动 OTA 分区容量 |
| `422` | `checksum_mismatch` / `invalid_image` | SHA-256 失配或镜像头校验失败（已中止并丢弃，原槽位完好） |
| `500` | `flash_error` | Flash 擦写或分区切换失败 |

---

## 4. 异常中断与防变砖回滚

- **上传中断**：客户端提前断线或数据流空闲超过 **30 s** 时，设备必须中止本次写入并释放 OTA 锁，不得更改启动槽位；
- **尾部结果未知**：若手机发完全部镜像后未收到 `200` 即断线或超时，手机不会自动重传，待设备重连后通过 `device.meta` 对比 `boot_id` 与 `fw_version` 确认是否已切入新版本；
- **自动回滚自检（防“能开机却失联”）**：
  - 固件必须启用双槽自动回滚（ESP-IDF 为 `ota_0 / ota_1` + `otadata` + `BOOTLOADER_APP_ROLLBACK_ENABLE`，推荐 ≥ 8 MiB Flash）；
  - 新固件首次启动须满足以下全部条件后，才确认新槽位有效（如 `esp_ota_mark_app_valid_cancel_rollback()`）：
    1. **Wi-Fi 联网成功** 或 **BLE 配网广播启动成功**（保证设备仍可被找回，避免路由器临时断电导致好固件被误回滚）；
    2. 联网分支下 HTTPS `/mcp` 与 `/ota/upload` 路由注册成功；
  - 若确认前发生崩溃或看门狗复位，Bootloader 自动回退至上一可用槽位；
  - 新固件若需升级业务配置存储格式，必须在确认有效之后执行并保持向后兼容。
