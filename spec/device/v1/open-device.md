<!-- SPDX-License-Identifier: MIT -->
# phoneDSH 开放硬件接入协议 v1（`open-device-v1`）

- **状态**：`implemented`（契约已冻结：注册包 `pdsh-enroll-v1`、局域网直连配对 `pdsh-lan-pair-v1` 与核心 HTTPS/SPKI/MCP 通道。参考实现位于 `firmware/components/pdsh_open_device`、`examples/metalio-open-device` 模拟器与 iOS/Android 客户端；真实硬件与真实局域网端到端验收尚未完成，标记为 `provisional` 的 UUID 仍待定稿后冻结）
- **适用对象**：ESP32 及其他 MCU / 嵌入式硬件开发者
- **关联规范**：[ble-link.md](ble-link.md)（纯蓝牙工具传输）、[lan-mcp.md](lan-mcp.md)（局域网 HTTPS MCP）、[device-panel.md](device-panel.md)（原生面板 Schema 映射）、[open-device-ota.md](open-device-ota.md)（可选无线 OTA 扩展）、[open-device-audio.md](open-device-audio.md)（可选音频采集扩展）、[metalio-elf-app.md](metalio-elf-app.md)（可选 Metalio ELF 应用安装扩展）
- **共享向量**：[schema/open-device-enrollment.schema.json](schema/open-device-enrollment.schema.json)、[schema/open-device-lan-pair-request.schema.json](schema/open-device-lan-pair-request.schema.json)、[schema/open-device-lan-pair-poll.schema.json](schema/open-device-lan-pair-poll.schema.json)、[schema/open-device-lan-pair-response.schema.json](schema/open-device-lan-pair-response.schema.json)、[golden/open-device-enrollment.json](golden/open-device-enrollment.json)、[golden/open-device-lan-pair.json](golden/open-device-lan-pair.json)

---

## 1. 接入模式概览

硬件按自身无线能力，只需在以下 **两种核心模式** 中二选一（支持蓝牙+Wi-Fi 的硬件可按需同时支持）：

| 模式 | 适用硬件 | 固件需实现的协议 | 在手机端获得的能力 |
| :--- | :--- | :--- | :--- |
| **纯蓝牙模式（BLE）** | 无 Wi-Fi / 低功耗蓝牙外设（如 ESP32-C3 省电节点、nRF52） | [ble-link.md](ble-link.md) + `tools/list` + `device.meta` | 发现卡片 + 自定义标题与矢量 Logo + 原生控制面板 + 专属 AI 助手（**零配网步骤**） |
| **Wi-Fi 局域网模式（LAN）** | 联网 AI 硬件（ESP32-C3/S3、ESP32-S2、Linux 单板机等） | mDNS `_pdsh-mcp._tcp` + HTTPS `/mcp` + `tools/list` + `device.meta`（带蓝牙的板子增加 Improv 配网） | 一键配网/扫码绑定 + 自定义标题与矢量 Logo + 原生控制面板 + 专属 AI 助手 + 可选 [无线 OTA](open-device-ota.md) |

*其他边缘形态（如免配对只读传感器 BTHome v2、多应用开发板 `device_app`）见各自扩展说明，不属于本核心协议必选项。*

---

## 2. 发现、配网与信任建立

手机端根据硬件广播内容自动分流：

| 硬件广播 / 入口 | 手机行为 |
| :--- | :--- |
| 广播 **BLE Link Service**，且**不广播** Improv (`0x4677`) | 识别为**纯蓝牙硬件** → 直接蓝牙建连 → `tools/list` + `device.meta` |
| 广播 **Improv (`0x4677`)** | 识别为**带蓝牙的 Wi-Fi 硬件** → 物理按键授权 → BLE 配网并读取注册包 → 切换局域网 HTTPS `/mcp` |
| 局域网 mDNS **`_pdsh-mcp._tcp`** | 识别为**已入网 Wi-Fi 硬件** → 已绑定则直连；无蓝牙的纯 Wi-Fi 硬件通过二维码完成注册 |

### 2.1 纯蓝牙模式（无 Wi-Fi）

1. **广播**：仅广播 [ble-link.md](ble-link.md) 的 Link Service UUID，不广播 Improv (`0x4677`)；
2. **建连与身份**：使用加密 bonded BLE 链路，按 [ble-link.md](ble-link.md) 握手并协商 `PDSH_TOOLS`；在非易失存储中保持稳定随机 `device_id`（无需主机名、TLS 证书与注册包）；
3. **控制与展示**：通过 BLE Link RPC 响应 `tools/list` 与只读 `device.meta`。

### 2.2 Wi-Fi 局域网发现（mDNS / DNS-SD）

连入路由器后，发布标准 DNS-SD 服务 **`_pdsh-mcp._tcp.local.`**：
- **SRV 记录**：指向规范主机名 `H`（如 `pdsh-a1b2c3.local`，仅 ASCII 小写字母/数字/连字符，详见 [lan-mcp.md](lan-mcp.md)）与 HTTPS 端口；
- **TXT 记录**：仅需包含 **`profile=pdsh-mcp-1`**（大小写敏感、不可重复），无需额外自定义 TXT 键。

### 2.3 BLE 配网与注册包交付（`pdsh-enroll-v1`，仅 Wi-Fi 硬件）

注册包用于向手机安全交付设备 HTTPS 地址、证书公钥指纹与鉴权令牌。**唯一格式**为紧凑 UTF-8 JSON 封闭对象（≤ 512 字节）：

```json
{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],"token":"<32-to-128-ascii>"}
```

| 字段 | 要求 |
| :--- | :--- |
| `v` | 固定整数 `1` |
| `url` | 规范 HTTPS 地址 `https://H[:port]/mcp`（443 省略端口；不使用 IP 字面量） |
| `pins` | 1–2 个互不相同的 RFC 7469 `sha256/<44-char padded Base64>` SPKI 指纹 |
| `token` | 32–128 字节可打印 ASCII（`0x21..0x7E`，无空白），作为 `Authorization: Bearer <token>` |

#### 交付方式（按硬件是否有蓝牙二选一）

1. **有蓝牙 + Wi-Fi 的硬件（统一走 BLE 配网通道）**：
   - 未入网或触发换网时启动标准 **Improv Wi-Fi** 服务（UUID `00004677-0000-1000-8000-00805f9b34fb` / `0x4677`），初始状态为 `0x01 Authorization Required`，经用户短按物理键切为 `0x02 Authorized` 后接收 Wi-Fi 凭证；
   - 配网态下并行暴露一个伴随 GATT 服务交付注册包：
     - Service UUID（`provisional`）：`5DBD7000-9E78-42D4-854F-DE5EBBFFA363`
     - Characteristic `enrollment_bundle`（`provisional`）：`5DBD7001-9E78-42D4-854F-DE5EBBFFA363`
     - 属性：`Read`，要求 **BLE 链路已加密**（未加密回 `ATT_ERR_INSUFFICIENT_ENC` / `0x0F`），走标准 **ATT Read Long** 读取；
     - 仅在本次连接已过物理按键授权（`0x02`）且联网成功（`0x04`）后开放 **60 秒**；完整读取一次、超时或断线后立即清零锁定（后续读回 `ATT_ERR_READ_NOT_PERMITTED` / `0x02`），退出配网模式。
2. **只有 Wi-Fi、没有蓝牙的硬件（走二维码）**：
   - 将上述紧凑 JSON 直接编码为 QR Code（Byte 模式，UTF-8），展示在设备屏幕、管理页或机身标签上，供手机扫码录入。
3. **带屏幕/按键、无扫码条件的硬件（走局域网直连配对）**：
   - 见 §2.3.1；用户只在设备本机点一次「允许」，手机即在同一 HTTPS 连接上取得同一个 `pdsh-enroll-v1` 对象。

### 2.3.1 局域网直连配对（`pdsh-lan-pair-v1`，可选第三种交付方式）

带屏幕或按键的硬件可以让用户在**设备本机**点一次「允许」完成注册包交付。协议只有两步，不包含验证码、承诺—揭示或其他多轮握手：

1. **发起（`POST /pair/request`）**：手机向同一 HTTPS 服务器（TLS 1.2+、`Host == H[:port]`、无重定向）POST 封闭 JSON 对象：

   ```json
   {"v":1,"clientName":"Alice 的 iPhone","pairSecret":"0123456789abcdef0123456789abcdef"}
   ```

   - `v`：固定整数 `1`；`clientName`：1–32 个 UTF-8 字符（不含控制符）；`pairSecret`：32 个小写十六进制字符（128 位 CSPRNG 随机数）。
   - 设备校验后写入 **RAM-only** 会话（`pairSecret`、`clientName`、请求来源 IP，默认 60 秒 TTL）。同一时刻只允许一个配对会话；已有未过期会话时返回 `409 {"ok":false,"code":"pair_busy","message":"..."}`。
   - 设备在屏幕上显示 `clientName (sourceIP)` 与 `[拒绝] [允许]` 两个按钮，并返回 `200 {"ok":true,"status":"pending","expiresIn":60}`。
2. **轮询（`POST /pair/poll`）**：手机用同一 `pairSecret` 轮询（建议约 1.2 秒一次）：

   ```json
   {"v":1,"pairSecret":"0123456789abcdef0123456789abcdef"}
   ```

   | 结果 | 响应（`200`，除非另行注明） | 会话处置 |
   | :--- | :--- | :--- |
   | 等待用户点按 | `{"ok":true,"status":"pending"}` | 保留至 TTL |
   | 用户点「拒绝」 | `{"ok":true,"status":"denied"}` | 立即删除 |
   | 超时 | `{"ok":true,"status":"expired"}` | 立即删除 |
   | 用户点「允许」 | `{"ok":true,"status":"approved","enrollment":<pdsh-enroll-v1 对象>}` | **仅发放一次**，随后立即删除 |
   | `pairSecret` 不匹配 / 会话已删除 | `404 {"ok":false,"code":"pair_not_found","message":"..."}` | 无 |

   `enrollment` 必须逐字段符合 §2.3 的 `pdsh-enroll-v1` 封闭对象与 [schema/open-device-enrollment.schema.json](schema/open-device-enrollment.schema.json)。

约束：

- `pairSecret` 只存在于手机内存与设备 RAM，不得写入日志、`device.meta`、MCP 工具输出或任何持久化存储。
- 两条配对路由是唯一允许不带 `Authorization` 的入口（实现对应 `skip_bearer_auth`）；`/mcp`、`/metalio/apps/upload` 等其他路由仍强制 `Authorization: Bearer <token>`。**设备不得为此另开未鉴权的明文 HTTP 端口（80）**。
- 手机在发起配对的 TLS 握手中校验精确 SAN `dNSName == H`、证书有效期与 `id-kp-serverAuth`（存在 EKU 时），并把叶证书 SPKI 指纹作为 `candidatePin` **仅在内存中**保存。收到 `approved` 后，注册包的 `pins` 必须包含 `candidatePin`，且 `url` 的 `(host, port)` 必须与本次轮询端点一致，否则整次配对失败。只有通过该检查后，手机才把 `pins` 与 `token` 写入宿主私有安全存储（iOS Keychain / Android `SecureStore`）。
- 设备重启、换 Wi-Fi、恢复出厂或任一配对步骤超时都会销毁内存会话；重复使用旧 `pairSecret` 只能得到 `404 pair_not_found`。

### 2.4 自签叶证书模板（仅 Wi-Fi 硬件）

为兼容无 RTC 电池的 MCU（出厂时钟可能为 1970 年）并通过手机端 TLS 校验，首次生成的自签叶证书须满足：

| 证书字段 | 规范值 |
| :--- | :--- |
| 格式与算法 | X.509 v3；ECDSA P-256（`secp256r1`）+ `ecdsa-with-SHA256`（须用硬件真随机数熵源） |
| 有效期 | `notBefore = 2025-01-01T00:00:00Z`（UTCTime `250101000000Z`）；`notAfter = 2049-12-31T23:59:59Z`（UTCTime `491231235959Z`） |
| `SubjectAltName` | 必须包含精确 ASCII `dNSName = H`（不使用通配符） |
| `BasicConstraints` | `CA:FALSE`（critical） |
| `ExtendedKeyUsage` | 若携带，须包含 `id-kp-serverAuth`（`1.3.6.1.5.5.7.3.1`） |
| SPKI Pin 算法 | 对叶证书 DER `SubjectPublicKeyInfo` 做 SHA-256，标准填充 Base64 编码后加前缀 `sha256/` |

### 2.5 身份持久化行为契约

- **更换 Wi-Fi**：设备应仅更换网络凭证、**保留原有身份（`device_id`、主机名 `H`、证书密钥与 `token`）**，使已绑定手机无感重连；
- **恢复出厂**：清除原有身份并重新生成全新的 `device_id`、密钥对与 `token`；旧手机将被证书 Pin 或 `401` 拒绝并提示重新绑定。

---

## 3. 工具控制通道与基本边界

- **纯蓝牙模式**：按 [ble-link.md](ble-link.md) 承载 `tools/list` 与工具调用（单条 JSON RPC ≤ 4096 B，含写操作幂等回执）；
- **Wi-Fi 模式**：在 `https://H[:port]/mcp` 提供 Streamable HTTP JSON-RPC 2.0 服务（ESP-IDF 可直接引入 `espressif/mcp-c-sdk`）。强制 TLS 1.2+、校验 `SNI == H` 与 HTTP `Host`、所有请求验证 `Authorization: Bearer <token>`，不发 HTTP 重定向；
- **基本边界**：未鉴权连接空闲超时 ≤ 5 s；`device.meta` 响应体上限 BLE ≤ 4096 B / LAN ≤ 32 KiB；`tools/list` 工具总数 ≤ 64 个。
- **可选 `device.skills`**：设备可在 `tools/list` 中列出 `device.skills`，向绑定的设备 Bot 提供带版本号的编写技能；格式、与 App 内置技能的版本取舍和信任边界见 [device-skills.md](device-skills.md)。不要为此在 `device.meta.caps` 中新增取值（`caps` 是封闭集合）。

---

## 4. 设备标题与自定义硬件 Logo（`device.meta`）

### 4.1 调用方式与封装

手机建连鉴权后，调用只读工具 **`device.meta`**（参数 `{}`）。未实现该工具的旧固件不受影响，手机按默认名称与首字母徽章展示。

- **纯蓝牙（BLE Link）**：放在逻辑结果的 `result` 字段：`{"request_id":"<uuid>","status":"completed","result":{ /* pdsh-device-meta/1 */ }}`；
- **Wi-Fi（LAN MCP `tools/call`）**：在 `result.content` 中返回唯一文本项 `[{"type":"text","text":"<compact JSON>"}]`。

### 4.2 元数据格式（封闭对象）

```json
{
  "v": 1,
  "device_id": "ce6ec956-1111-4222-8333-123456789abc",
  "title": "桌面机械臂 S3",
  "chip": "esp32s3",
  "fw_version": "1.2.0",
  "caps": ["mcp"],
  "logo": {
    "type": "vector",
    "viewbox": 24,
    "bg": "#111827",
    "paths": [
      { "d": "M12 2L4 7v10l8 5 8-5V7z", "fill": "#22D3EE" },
      { "d": "M12 7v10", "stroke": "#FFFFFF", "stroke_width": 2 }
    ]
  }
}
```

| 字段 | 必填 | 格式与约束 | 说明 |
| :--- | :---: | :--- | :--- |
| `v` | 是 | 整数 `1` | 元数据版本号 |
| `device_id` | 是 | 小写 UUID（36 字节 `8-4-4-4-12`） | 持久化的稳定硬件 ID，跨重启/换 Wi-Fi 不变；双模硬件两通道须返回相同值用于去重 |
| `title` | 是 | UTF-8 字符串，1–40 字符（不含控制符） | **硬件显示标题**，同步用于发现卡片、控制面板顶部与 AI 助手默认名称 |
| `chip` | 是 | 枚举：`esp32` / `esp32s2` / `esp32s3` / `esp32s31` / `esp32c3` / `esp32c6` / `esp32h2` / `esp32p4` / `rp2040` / `nrf52` / `stm32` / `generic` | 硬件芯片型号 |
| `fw_version` | 是 | ASCII `^[0-9A-Za-z._+-]{1,32}$` | 固件版本号 |
| `caps` | 是 | 去重数组，元素取自 `mcp` / `ble_link` / `ota` / `audio_in` / `device_app` / `metalio_elf_app` | 开启的能力集合（声明 `"ota"` 见 [open-device-ota.md](open-device-ota.md)；声明 `"audio_in"` 见 [open-device-audio.md](open-device-audio.md)；声明 `"metalio_elf_app"` 见 [metalio-elf-app.md](metalio-elf-app.md)） |
| `logo` | 否 | 见 §4.3 | 自定义硬件 Logo；缺省或校验失败时自动降级 |

### 4.3 自定义硬件 Logo（`logo` 对象）

BLE 与 Wi-Fi 完全共用同一套轻量定义，仅支持以下两种形式：

#### 方式 1：`vector`（受限矢量标，任意分辨率无损清晰）
```json
{
  "type": "vector",
  "viewbox": 24,
  "bg": "#111827",
  "paths": [
    { "d": "M12 2L4 7v10l8 5 8-5V7z", "fill": "#22D3EE" },
    { "d": "M12 7v10", "stroke": "#FFFFFF", "stroke_width": 2 }
  ]
}
```
- **体积上限**：整个 `logo` 对象序列化后 UTF-8 字节数 **≤ 2048 字节**；
- `viewbox`（必填）：正方形画布边长，整数 `16..1024`（坐标空间 `0 0 viewbox viewbox`，推荐 `24`、`64` 或 `100`）；
- `bg`（可选，`^#[0-9A-Fa-f]{6}$`）：底板色；缺省由手机端自适应浅/深色主题；
- `paths`（必填）：`1..16` 条绘图路径，按数组顺序叠加绘制；每条为封闭对象：
  - `d`（必填）：纯几何 Path 字符串，允许命令 **`M m L l H h V v C c S s Q q T t Z z`**（不含椭圆弧 `A/a`，导出工具可将弧线转为贝塞尔 `C`）、数字、正负号、小数点、`e/E`、逗号与空格；单条路径 ≤ `128` 个命令，坐标绝对值 ≤ `viewbox * 4`；
  - `fill`（可选，`^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$`）：填充色；
  - `stroke`（可选，`^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$`）：描边色；
  - `stroke_width`（可选，有限正数，`(0, viewbox / 2]`，缺省 `1`）：描边宽度（仅 `stroke` 存在时生效，圆头圆角）；
  - 每条路径须至少提供 `fill` 或 `stroke` 之一。

#### 方式 2：`preset`（内置图标）
```json
{ "type": "preset", "name": "robot" }
```
- 可选值：`espressif`、`robot`、`sensor`、`light`、`display`、`audio`、`switch`、`board`、`generic`。

**展示降级与缓存**：按 `vector` → `preset` → `title` 首字母徽章顺序降级，校验失败不影响连接与控制；手机端随元数据本地缓存，忘记设备时一并清除。

---

## 5. 自动生成原生控制面板

只要 `tools/list` 中工具的 `inputSchema` 满足以下 JSON Schema 子集（详规见 [device-panel.md](device-panel.md) §2），手机端即自动渲染原生控件：

| 属性 Schema | 手机渲染控件 | 要求 |
| :--- | :--- | :--- |
| `{"type": "boolean"}` | 开关（Toggle） | 可附加 `title`（1–20 字符显示名） |
| `{"type": "integer", "minimum": a, "maximum": b}` | 整数滑块（Slider） | `a < b`，整数 |
| `{"type": "number", "minimum": a, "maximum": b}` | 浮点滑块（Slider） | `a < b`，有限数 |
| `{"type": "string", "enum": [...]}` | 选择器（Picker） | 1–32 个互不相同选项，每项 1–64 字符 |
| 无属性 `{}` | 触发按钮 | 点击发送 `{}` |

- 根对象要求：`type: "object"`、`additionalProperties: false`、`properties` ≤ 16 个；复杂工具在面板标为“仅 AI 助手可用”；
- **双模去重**：同板同时提供 BLE Link 与 LAN MCP 时，只要 `device.meta.device_id` 一致，手机自动合并为单卡片与单 AI 助手（优先走 LAN，不可达回落 BLE）。

---

## 6. 硬件接入自检清单

- [ ] **模式分流**：纯蓝牙硬件仅广播 BLE Link，不广播 Improv `0x4677`；带蓝牙的 Wi-Fi 硬件经 Improv + 伴随特征完成配网与注册；无蓝牙纯 Wi-Fi 硬件提供注册包二维码；
- [ ] **局域网直连配对（可选）**：`POST /pair/request` 接收 `{v:1,clientName,pairSecret}` 并在屏幕显示 `clientName (sourceIP)` 与 `[拒绝] [允许]`；`POST /pair/poll` 按同一 `pairSecret` 返回 `pending`/`denied`/`expired`/`approved`，`approved` 仅发放一次且立即销毁会话；不新开明文 HTTP 端口；
- [ ] **mDNS 与证书（Wi-Fi）**：发布 `_pdsh-mcp._tcp.local.`（TXT `profile=pdsh-mcp-1`）；自签 P-256 证书包含 `2025–2049` 有效期、精确 `SAN dNSName = H`、`CA:FALSE`、`serverAuth`；
- [ ] **标题与 Logo**：`device.meta` 返回稳定 `device_id`、`title` 与 `chip`；`vector` Logo ≤ 2048 B、1–16 条合法几何路径（不含 `A/a`）；
- [ ] **原生面板**：`tools/list` 工具的 `inputSchema` 满足 §5 规则；
- [ ] **身份持久**：换 Wi-Fi 不变 `device_id` / 证书 / `token`；恢复出厂后生成全新身份与密钥。

---

## 附录：ESP32（ESP-IDF）开发要点提示

- **内存与 TLS 裁剪**：Wi-Fi 硬件完成 BLE 配网写入凭证后建议软重启，正常联网启动跳过蓝牙初始化并调用 `esp_bt_mem_release(ESP_BT_MODE_BLE)`（可回收 ~40–65 KiB 内部 SRAM）；同时建议在 `sdkconfig` 将 `CONFIG_MBEDTLS_SSL_IN_CONTENT_LEN` / `OUT_CONTENT_LEN` 设为 `4096`，无 PSRAM 的 ESP32-C3 亦可留出充足堆余量；
- **运行时签发证书主栈大小**：在启动任务内调用 mbedTLS 生成 ECDSA P-256 自签证书时，ESP-IDF 默认 `3584 B` 主任务栈会触发栈保护异常，需配置 `CONFIG_ESP_MAIN_TASK_STACK_SIZE=8192`（或移至独立大栈任务执行）；
- **存储隔离**：建议将 Wi-Fi 凭证（`nvs.net80211`）、设备身份（`pdsh_id`）与业务参数（`pdsh_app`）分命名空间存放，换 Wi-Fi 时只清 `nvs.net80211`；
- **`espressif/mcp-c-sdk` 对接 HTTPS**：截至 `v2.2.x`，该组件内置 HTTP Transport 仅支持明文 `httpd_start()`。推荐关闭 `CONFIG_MCP_TRANSPORT_HTTP_SERVER=n` 与 `CONFIG_MCP_TRANSPORT_HTTP_CLIENT=n`，仅复用其 MCP 引擎，在自建 `esp_https_server` 的 `POST /mcp` 回调中直接调用 `esp_mcp_mgr_req_handle()`（同时共用该服务器承载可选 `/ota/upload`）。
