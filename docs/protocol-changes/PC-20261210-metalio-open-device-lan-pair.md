# Open-device 局域网直连配对（2-step on-device tap）— 契约变更单

```yaml
change: PC-20261210-metalio-open-device-lan-pair
contracts: [P07, P18]
status: implemented
breaking: false
version_decision: 不新增协议版本：`pdsh-lan-pair-v1` 与 `pdsh-enroll-v1` 均为 `open-device-v1` 的可选子协议，本次冻结首个 revision；`pdsh-enroll-v1` 的对象格式不变。
base: dd60cd29caa2fc2336fe80e74f7fe5c0138ed9b7
contract_revision: spec/device/v1/open-device.md@PC-20261210-metalio-open-device-lan-pair
```

Protocol impact: P07（`open-device-v1`、`pdsh-enroll-v1`、`pdsh-lan-pair-v1`、`metalio-elf-app-v1` 的设备端/手机端边界）；
P18（SPKI 指纹、Bearer token 与 Metalio 连接偏好的持久化键）；P26：none — Bot 工具面、工具 schema 与 effects 均在本次冻结的 `spec/bot/v1/golden/{tool-catalog,tool-effects}.phone.json` 既有 `metalioElfApp` 段落内，未新增工具或字段；
P09：none — Metalio 连接页只消费本单冻结的配对状态，页面契约由 P09 owner 的 `spec/ui/v1/pages/metalio-connect.json` 单独登记。

## 1. 识别与角色

- **Trigger。** 旧草案在 `pdsh-lan-pair-v1` 里用 `clientNonce`/`deviceNonce` 计算 6 位 SAS，并把该码称为
  「MITM-resistant」。6 位码只有 20 位熵、没有承诺—揭示，且手机在配对握手中接受任意自签证书作为候选 pin，
  该声称不成立；同时手机端与固件/模拟器两端各写了一份 SAS 实现，评审在多轮中均将其判为阻塞项。
- **现况 → 期望。** 删除 SAS 与「MITM-resistant」声称，改为只有两步的**设备本机点按「允许」**协议：
  手机以随机 128 位 `pairSecret` 发起，设备在墨水屏显示 `clientName (sourceIP)` 与 `[拒绝] [允许]`，
  手机用同一 `pairSecret` 轮询，用户点「允许」后设备只在这一次轮询响应里发放一次 `{pins, token}`。
- **角色。** 协调者兼 contract owner：本任务协调者；implementer：iOS/Android（#253）、ESP32 固件与模拟器（#267）；
  reviewer-integrator：按 `AGENTS.md` §3.4 在同一 head 上复核。
- **Owning contract。** [spec/device/v1/open-device.md](../../spec/device/v1/open-device.md) §2.3（`pdsh-enroll-v1`）与
  §2.3.1（`pdsh-lan-pair-v1`）；Metalio 专属行为在 [spec/device/v1/metalio-elf-app.md](../../spec/device/v1/metalio-elf-app.md) §3.3。
- **共享 schema／fixtures。**
  `spec/device/v1/schema/open-device-enrollment.schema.json`、
  `spec/device/v1/schema/open-device-lan-pair-request.schema.json`、
  `spec/device/v1/schema/open-device-lan-pair-poll.schema.json`、
  `spec/device/v1/schema/open-device-lan-pair-response.schema.json`、
  `spec/device/v1/golden/open-device-enrollment.json`、
  `spec/device/v1/golden/open-device-lan-pair.json`；
  平台无关校验器 `spec/device/v1/tools/check_open_device_vectors.py`。
- **受影响的 producer／consumer。**
  - 手机端（consumer + producer）：`Sources/PhoneDSHLAN/OpenDeviceLanPair.swift`、
    `Sources/PhoneDSHLAN/OpenDeviceEnrollment.swift`、`examples/probe-app/PhoneDSHProbe/MetalioOpenDeviceClient.swift`；
    `android/app/src/main/kotlin/com/phonedsh/probe/opendevice/{OpenDeviceLanPair,OpenDeviceLanClient}.kt`、
    `android/app/src/main/kotlin/com/phonedsh/probe/metalio/MetalioOpenDeviceClient.kt`。
  - 设备端（producer）：`examples/metalio-open-device/{sim_server.py,src/pdsh_metalio_server.cc}`、
    `firmware/components/pdsh_open_device/**` 的配对路由注册说明与 `firmware/esp32c3-open-device-poc/**`。
  - Bot 工具宿主：`Sources/PhoneDSHBot/Metalio/**` 与 `android/bot/src/main/kotlin/com/phonedsh/bot/metalio/**`
    不再各自解析注册包，只保留注入式传输 seam。

## 2. 契约 delta

| 项目 | Before → After／依据条款 |
| --- | --- |
| `POST /pair/request` body | `{v,clientName,clientNonce}` → `{v,clientName,pairSecret}`；`pairSecret` 为 32 个小写十六进制字符（128 位 CSPRNG），每次会话新生成，仅在手机内存与设备 RAM 中存在（open-device.md §2.3.1） |
| `POST /pair/request` 响应 | `{ok,pairId,deviceNonce,expiresIn}` → `{ok,status:"pending",expiresIn}`；`pairId`/`deviceNonce` 删除 |
| `POST /pair/poll` body | `{pairId,clientNonce}` → `{v,pairSecret}` |
| `POST /pair/poll` 响应 | `pending`/`denied`/`expired` 不变；`approved` 仍是一次性 `{ok,status,enrollment}`，但会话键改为 `pairSecret`，不再有 SAS 绑定 |
| 屏幕确认 | `clientName + 6 位码（XXX XXX）` → `clientName (sourceIP)` + `[拒绝] [允许]` |
| 手机侧校验 | SAS 比对 → 配对 TLS 握手的 `candidatePin` 必须包含在 `enrollment.pins` 中，且 `enrollment.url` 的 `(host,port)` 必须等于轮询端点 |
| 错误码 | 新增 `404 pair_not_found`（未知/已销毁 `pairSecret`），保留 `409 pair_busy` |
| 明文端口 | 明确规定设备不得为配对另开未鉴权明文 HTTP 端口（80）；两条配对路由是唯一 `skip_bearer_auth` 入口 |
| 条款状态 | `open-device-v1`、`metalio-elf-app-v1`、`pdsh-enroll-v1`、`pdsh-lan-pair-v1` 由 `draft`/`target` 冻结为 `implemented`（真机/实网验收仍未完成） |
| 删除的声称 | 全部删除 `pdsh-lan-pair-v1` 的「MITM-resistant」「SAS 绑定证书指纹可阻止中间人」表述；不再提供 6 位码或任何验证码 |

自检：没有新增第二种表达（`enrollment` 仍是唯一的 `pdsh-enroll-v1` 对象，由同一 schema 校验）；
`pairSecret` 是必填而非可选；对端都读的既有 `approved` 响应只收紧了一次性发放语义，没有放宽；
不新增 enum 之外的未知值规则；未重用已删除的 `pairId`/`deviceNonce`/`sasCode` 名称。

## 3. 兼容性与发版

| Producer → Consumer | 支持／拒绝方式及理由；对应测试 |
| --- | --- |
| old phone → new device | 旧手机发送 `clientNonce`：设备按封闭对象校验，缺少 `pairSecret` → `400 bad_request`；旧客户端因此明确失败，不会得到凭据 |
| new phone → old device | 旧固件不识别 `/pair/request` → `404`/`405`；手机提示固件需升级或改用扫码绑定（Metalio §3.3） |
| new phone → new device | 共享 golden 正反例由 Swift/Kotlin 真实编解码器与 Python 校验器共同执行 |
| persisted old data → new／rollback | 手机持久层键名不变（SPKI 指纹 + Keychain/SecureStore token）；旧 App 回滚后只读取已存凭据，不读 `pairSecret`（它从不持久化） |

- 版本决定：不升 `open-device-v1`，因为握手变化只发生在可选的配对子协议内部，且新子协议首次冻结即以此格式为准；
  `pdsh-enroll-v1` 对象未变，已登记的 URL + pins + token 继续有效。
- 设备端先从「未鉴权配对入口」切换到新格式，再发布手机端；模拟器与 ESP32 参考实现按同一 golden 更新。
- 本次实作与仍保留差异：真实硬件上的 TLS 握手、按键/墨水屏确认与超时、真实局域网 mDNS 尚未验收。

## 4. 分工与证据

- **iOS/Android（#253）**：`Sources/PhoneDSHLAN/**`、`examples/probe-app/PhoneDSHProbe/**`、`Sources/PhoneDSHBot/Metalio/**`、
  `android/app/src/main/kotlin/com/phonedsh/probe/{opendevice,metalio}/**`、`android/bot/**`；
  验收：`swift test --test-product PhoneDSHLANTests`、`swift test --test-product PhoneDSHBotTests --filter "Metalio|OpenDevice"`、
  `:app:testDebugUnitTest --tests "*Metalio*"`。
- **ESP32 固件与模拟器（#267）**：`firmware/components/pdsh_open_device/**`、`firmware/esp32c3-open-device-poc/**`、
  `examples/metalio-open-device/**`；验收：`python3 -m unittest discover -s examples/metalio-open-device`。
- **平台无关**：`python3 spec/device/v1/tools/check_open_device_vectors.py`（66 例，含重复成员、非法端口、
  非规范主机、截断 pin、超长 token、未知状态与 approved 缺失注册包）。
- **共享 fixtures**：`spec/device/v1/golden/open-device-enrollment.json`（24 例）与
  `spec/device/v1/golden/open-device-lan-pair.json`（request 15、poll 8、response 19）。
- **剩余风险**：无真机/实网证据；设备屏幕是否能在 60 秒内完成点按取决于具体硬件；`pairSecret` 的熵完全依赖两端 CSPRNG。

## 5. 修订纪录

| revision | 由谁 | 原因（含收到的 CONTRACT CHANGE REQUEST） | 通知了哪些端 |
| --- | --- | --- | --- |
| PC-20261210-metalio-open-device-lan-pair | 本任务协调者 | 删除错误 SAS/「MITM-resistant」设计，冻结 2-step on-device tap 协议与共享 schema/golden | iOS/Android（#253）、ESP32 固件与模拟器（#267） |
