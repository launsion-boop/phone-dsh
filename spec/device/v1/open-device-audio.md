<!-- SPDX-License-Identifier: MIT -->
# phoneDSH 开放硬件音频采集扩展协议 v1（`open-device-audio-v1`）

- **状态**：`draft`（草案）
- **适用对象**：带有麦克风、希望直接接入 phoneDSH 通用录音／实时字幕／离线转写与纪要能力的开放硬件（[open-device.md](open-device.md) 可选扩展）
- **关联规范**：[open-device.md](open-device.md)、[ble-link.md](ble-link.md)、[lan-mcp.md](lan-mcp.md)、[open-device-ota.md](open-device-ota.md)

---

## 1. 设计原则（只复用成熟标准，不造轮子）

phoneDSH 的会议录音、实时字幕、离线广播电平均衡与纪要管线对音源完全解耦，覆盖三类设备：

| 设备形态 | 音频传输标准 | 固件是否需要实现自定义协议 |
| :--- | :--- | :---: |
| **手机内置麦 / 蓝牙耳机 / 蓝牙麦 / USB-C 麦** | 操作系统原生音频路由（iOS `AVAudioSession` + `AVAudioEngine`；Android `AudioManager` + `AudioRecord`；涵盖 Classic HFP / LE Audio / AirPods / 有线麦） | **无需任何协议** |
| **Wi-Fi 局域网开放硬件**（`open-device-v1` LAN） | 同端口 Pinned HTTPS **`GET /audio/stream`**（HTTP/1.1 Chunked）承载 **RFC 7845 Ogg Opus**（推荐）或 **RFC 2586 `audio/L16`** | **零自定义帧头**（标准 HTTP + RFC 音频流） |
| **纯 BLE 开放硬件**（`open-device-v1` BLE，无 Wi-Fi / 无 HFP） | 业界开源 **Omi BLE Audio GATT 服务**（`19B10000-E8F2-537E-4F6C-D104768A1214`，Opus / PCM16） | **直接复用 Omi 开源生态标准** |

*既有专有 TonoLink 硬件的 `rec_*` + `0xA5 0x52`（硬件按键启动、标重点与离线环形缓冲 `rec_pull` 补帧）作为独立增强适配器继续保留，不与本规范冲突。*

---

## 2. 能力声明（`device.meta`）

带麦克风的 `open-device-v1` 硬件在 `device.meta` 的 `caps` 中声明 **`"audio_in"`**：

```json
{
  "v": 1,
  "device_id": "ce6ec956-1111-4222-8333-123456789abc",
  "title": "桌面会议麦 S3",
  "chip": "esp32s3",
  "fw_version": "1.0.0",
  "caps": ["mcp", "audio_in"],
  "audio_in": {
    "sample_rate": 16000,
    "channels": 1,
    "codecs": ["opus", "l16"]
  }
}
```

- `caps` 含 `"audio_in"` 即表示该硬件具备实时音频上行能力，手机端自动将其列为可用录音音源；
- 可选对象 `audio_in` 用于向手机端提示采样率（默认 `16000`）、声道数（默认 `1`，单声道）及支持的编码列表（`opus` / `l16`）；省略时手机端按默认值与响应头／GATT Codec 特征自动协商；
- 独立运行的标准 Omi BLE 外设即使未实现 BLE Link `device.meta`，只要广播或暴露 GATT Service `19B10000-E8F2-537E-4F6C-D104768A1214`，手机端也可直接识别为通用蓝牙录音外设。

---

## 3. Wi-Fi 局域网音频流（`GET /audio/stream`）

与 `/mcp`、`/ota/upload` 共用同一个 Pinned HTTPS Server、SPKI Pin、`Host` 校验与 `Authorization: Bearer <token>` 鉴权，不新开端口、不定义私有二进制包头。

### 3.1 请求约定

- **方法与路径**：`GET /audio/stream`（支持可选查询参数 `?codec=opus` 或 `?codec=l16` 表示客户端偏好，设备可忽略并按自身能力返回实际 `Content-Type`）；
- **必需请求头**：
  - `Host`：精确匹配规范主机名 `H[:port]`；
  - `Authorization: Bearer <token>`：与 `/mcp` 相同；
  - `Accept`：可选，例如 `audio/ogg, audio/L16;q=0.8`。

### 3.2 成功响应（HTTP `200 OK`，`Transfer-Encoding: chunked`）

设备收到合法请求后立即抢占单并发麦克风锁，返回 `200 OK` 并持续以 HTTP/1.1 Chunked 推送音频字节，**仅允许以下两种标准媒体类型**：

| 优先级 | `Content-Type` | 标准 | 适用硬件 | 说明 |
| :---: | :--- | :--- | :--- | :--- |
| **1（推荐）** | `audio/ogg; codecs=opus`（或 `audio/ogg`） | **RFC 7845** | ESP32-S3 / Linux SBC / 带 Opus 编码器 MCU | 标准 Ogg Opus 流（`OpusHead` + `OpusTags` + 音频页），建议 16 kHz 单声道 20–60 ms 帧、16–32 kbps，可直接用 `curl ... > out.opus` 调试 |
| **2（兜底）** | `audio/L16; rate=16000; channels=1`（或 `audio/pcm; rate=16000; channels=1; endian=little`） | **RFC 2586** | 无 PSRAM / 无 Opus 编码器的低算力 MCU（如 ESP32-C3） | 16-bit 有符号线性 PCM；**`audio/L16` 按 RFC 2586 为网络字节序（Big-Endian）**，`audio/pcm; ...; endian=little` 为 Little-Endian；手机端本地实时编码为 Ogg Opus 落盘并推送字幕 |

### 3.3 生命周期与错误处理

- **开始与停止**：打开 `GET /audio/stream` 即启动麦克风采集；客户端主动关闭 HTTP 连接（停止录音）或底层 TCP 断开后，设备须在 **≤ 2 s** 内停止 I2S/ADC 采集并释放麦克风锁；
- **非 2xx 错误响应**：统一返回 `Content-Type: application/json`、`{"ok":false,"code":"<code_name>","message":"<short text>"}`（与 [open-device-ota.md](open-device-ota.md) 一致）：

| HTTP 状态码 | `code` | 含义 |
| :---: | :--- | :--- |
| `400` | `bad_request` | `Host` 不匹配或查询参数非法 |
| `401` | `unauthorized` | Bearer 鉴权失败 |
| `409` | `audio_busy` | 已有进行中的音频采集连接（单并发独占） |
| `503` | `mic_unavailable` | 麦克风硬件不可用或初始化失败 |

---

## 4. 纯 BLE 音频流（兼容 Omi BLE Audio GATT）

针对仅支持 BLE、不支持 Classic BT HFP 或 Wi-Fi 的低功耗外设（如 ESP32-C3/S3、nRF52840 挂坠／徽章），直接复用开源 **Omi BLE Audio Service**（无需重复定义私有 UUID）：

| 项目 | UUID | 属性 | 说明 |
| :--- | :--- | :--- | :--- |
| **Audio Service** | `19B10000-E8F2-537E-4F6C-D104768A1214` | Primary Service | 通用 BLE 音频采集服务 |
| **Audio Data** | `19B10001-E8F2-537E-4F6C-D104768A1214` | `Notify` | 持续推送分片音频帧；手机开启 Notify 即开始，关闭即停止 |
| **Codec Type** | `19B10002-E8F2-537E-4F6C-D104768A1214` | `Read` | 1 字节无符号整数，标明当前音频编码格式 |

### 4.1 Codec Type 枚举（1 字节 `uint8`）

| 值 | 编码格式 | 采样率 / 位深 / 声道 | 手机端行为 |
| :---: | :--- | :--- | :--- |
| `20`（推荐） | **Opus** | 16 kHz / 16-bit / mono（裸 Opus 帧） | 直接校验 TOC 并写入 Ogg Opus + 推送实时字幕 |
| `0` | **PCM16** | 16 kHz / 16-bit LE / mono | 手机端按 20 ms 分块编码为 Opus 写入 + 推送字幕 |
| `1` | **PCM8** | 8 kHz / 16-bit LE / mono | 手机端重采样至 16 kHz 并编码为 Opus |
| `10` | **μ-law (16 kHz)** | 16 kHz / 8-bit G.711 μ-law / mono | 手机端解 μ-law 至 PCM16 后编码为 Opus |
| `11` | **μ-law (8 kHz)** | 8 kHz / 8-bit G.711 μ-law / mono | 手机端解 μ-law + 重采样至 16 kHz 后编码为 Opus |

### 4.2 Audio Data 分片头（3 字节）

每条 `19B10001` BLE Notification 均以固定 **3 字节小端头** 开头，紧跟音频载荷（适配任意 ATT MTU 23–247）：

```text
+--------------------+-------------------+------------------------+
| packet_id (u16 LE) | frag_index (u8)   | payload (1..MTU-6 B)   |
+--------------------+-------------------+------------------------+
  bytes 0..1           byte 2              bytes 3..N
```

- `packet_id`：单调递增的音频包序号（`0..65535` 回绕），属于同一 Opus 帧的所有分片共享相同 `packet_id`；
- `frag_index`：该包内的分片序号，从 `0` 开始连续递增（`0, 1, 2, ...`）；
- **重组规则**：
  - 收到新的 `packet_id` 且 `frag_index == 0` 时，若上一 `packet_id` 已有连续分片（从 `0` 起无缺口），则立即交付上一完整帧；
  - 若同一 `packet_id` 出现 `frag_index` 跳跃（丢片），丢弃该残缺帧，不阻断后续帧；
  - 未分片的单包（`frag_index == 0` 且下一通知 `packet_id` 变化）即交付单帧。

---

## 5. 隐私、安全与兼容边界

1. **显式触发**：手机端仅在用户主动发起录音时连接 `GET /audio/stream` 或订阅 `19B10001` Notify；停止录音时立即断开／退订；
2. **传输加密**：LAN 音频流强制与 `/mcp` 共享 TLS 1.2+ 与 SPKI Pin + Bearer Token；BLE 音频外设与 `ble-link.md` 共存时保持加密 bonded 链路；
3. **手机端统一后处理**：无论音频来自手机内置麦、蓝牙耳机、Omi BLE 硬件还是 LAN 开放硬件，均落盘为同一套标准 RFC 7845 `.opus` 文件并复用同一套实时字幕、离线零相位广播电平均衡与纪要生成管线；
4. **旧固件兼容**：未声明 `"audio_in"` 且不暴露 `19B10000` 服务的旧设备不受任何影响，手机端不发起任何音频探测请求。
