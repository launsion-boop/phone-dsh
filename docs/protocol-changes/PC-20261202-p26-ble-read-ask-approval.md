<!-- SPDX-License-Identifier: MIT -->

# P26: Honour `ask` policy on `read`-mutability Bot tool effects

## 0. 摘要

```yaml
change: PC-20261202-p26-ble-read-ask-approval
contracts: [P26]
status: implemented
breaking: false
base: 39453eb9
contract_revision: spec/bot/v1/mcp-endpoint.md@PC-20261202-p26-ble-read-ask-approval
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  - `spec/bot/v1/README.md` §2（line 69）與 `spec/bot/v1/golden/tool-effects.phone.json` 凍結原生 BLE 工具（`ble_devices`、`ble_read`、`ble_link_tools`、`ble_link_result`）與設備發現工具（`bluetooth.scan`、`network.browse`）為 `mutability: "read", policy: "ask"`。
  - 然而 `spec/bot/v1/mcp-endpoint.md` §8.4 原先用簡寫 `A read/UI/auto effect yields no card; a write/ask or unknown effect yields one`，而 Swift `BotMCPRuntime.effectsForApproval` 與 Kotlin `BotApprovalCoordinator.effectsForApproval` 皆判斷 `effect.mutability == .read || effect.ui || effect.policy == .auto`，導致所有 `read + ask` 工具在 `/approval` 直接回傳 `"auto-policy"`、跳過用戶審批卡。
  - 期望：所有既有的內部／記憶／例行唯讀工具（`ReadMemory`、`RecallMemory`、`SortMemories`、`AwaitTask`、`ListRoutines`、`DeviceAppList`、`XiaozhiFirmwareStatus`）本身即登記為 `policy: "auto"`；是否跳過審批卡只由 `ui` 與 `policy == auto` 決定，`read + ask` 必須進入審批卡流程。
- 協調者兼 contract owner／implementer／reviewer-integrator：單一任務兼任，兩端同提交對齊。
- Owning spec、schema、shared fixtures：
  - `spec/bot/v1/mcp-endpoint.md` §8.4
  - `spec/bot/v1/README.md` §2、`spec/bot/v1/golden/tool-effects.phone.json`（已為 `read + ask`，無需修改 schema 或 golden）
- 受影響的實作端：
  - Swift：`Sources/PhoneDSHBot/MCP/BotMCPRuntime.swift`（`effectsForApproval`）
  - Kotlin：`android/bot/src/main/kotlin/com/phonedsh/bot/authz/BotApprovalCoordinator.kt`（`effectsForApproval`）
  - TypeScript：`plugins/bot-runtime/` 在 `approval-gate.ts` 中已對非 `auto` 工具發送 `/approval`，無需改動 wire 格式。

## 2. 契約 delta

| 項目 | Before → After／依據條款 |
| --- | --- |
| fields／encoding／number domain／limits／default／null | 無新增或修改 wire 欄位、JSON Schema 或錯誤碼。 |
| capability／version／unknown field／unknown method／unknown enum | 無變更；未知工具維持 `tool.unclassified`（`write + ask, known: false`）。 |
| correlation／sequence scope／ordering／terminal outcome | `mcp-endpoint.md` §8.4：`A UI or auto effect yields no card; an ask or unknown effect yields one`；`read + ask`（如 `ble_devices`、`ble_read`、`ble_link_tools`、`ble_link_result`、`bluetooth.scan`、`network.browse`）不再被 `mutability == read` 短路為空 effect 集合。 |
| error code／retryable／deadline／cancel／late response | 不變（300,000 ms 互動審批卡、24 h 持久待辦、`/identity/cancel` 連動關閉）。 |
| idempotency／side effect unknown／ACK／durability／recovery | `read + ask` 效果無 `grantResource` 且非 `external-send`，故 `canUseStandingGrant == false`，卡片 `alwaysScope` 為 `"none"`，每次互動決策皆為單次授權（`scope: "once"`）。 |
| origin／auth／scope／path／redaction／backpressure | 收緊宿主端誤放行的 `read + ask` 審批缺口，與 `spec/bot/v1/README.md` §2 原文一致。 |
| 條款狀態變化 | `implemented`（Swift 與 Kotlin `:bot` 同步更新並附單元測試）。 |

自檢（對照 `spec/README.md` §5.1）：未新增第二種表達、未新增欄位或枚舉、未刪除或重用任何名稱；修正規範內部的簡寫歧義，使 `/approval` 行為符合已凍結的 `tool-effects.phone.json` `policy: "ask"` 語義。

## 3. 相容性與發佈

| Producer → Consumer | 支援／拒絕方式及理由；對應測試 |
| --- | --- |
| old Worker → new Host | 支援：`plugins/bot-runtime` 對 `ble_*` 已發起 `/identity/register` 與 `/approval`（`alwaysScope: "until"`），新 Host 依 §8.4 接受 `alwaysScope: "until"` 並建立單次審批卡。 |
| new Worker → old Host | 支援（wire 完全相同）；舊 Host 會誤回 `"auto-policy"`，故 App 宿主與 Worker bundle 隨同一版本發佈。 |
| new Worker → new Host | 支援：全部 6 個 `ble_*` 工具皆觸發互動審批卡，允許後回傳 `allowed`（`scope: "once"`），拒絕後回傳 `approval denied`。 |
| persisted old data → new／rollback | 支援：SQLite 事件日誌（`approval.requested`／`approval.decided`）與 `BotGrantStore` 結構完全未變；回滾不影響既有事件與持久授權。 |

- 版本／adapter 決定：保留 P26 v1 契約版本，不加版本號或額外標頭。

## 4. 分工與證據

- Swift：`Sources/PhoneDSHBot/MCP/BotMCPRuntime.swift`、`Tests/PhoneDSHBotTests/Authz/BotDeviceToolProviderTests.swift`（驗證全部 6 個 `ble_*` 工具呼叫 `runtime.approve` 均產生待決審批卡而非 `"auto-policy"`）。
- Kotlin：`android/bot/src/main/kotlin/com/phonedsh/bot/authz/BotApprovalCoordinator.kt`、`android/bot/src/test/kotlin/com/phonedsh/bot/authz/BotApprovalCoordinatorTest.kt`（驗證 `ble_*` `read + ask` 呼叫 `coordinator.approve` 同樣產生互動審批卡）。
- 驗收命令：
  - `bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree`
  - `swift test --filter PhoneDSHBotTests`
  - `(cd android && ./gradlew --configure-on-demand --max-workers=2 -g /tmp/gradle-wt-247 :bot:test)`
- 剩餘風險與未驗證範圍：未包含實體 iPhone／Android 真機與實體 BLE 外設端到端點擊測試（真機與空口行為仍由既有 GAP-29／GAP-38 追蹤）。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| `PC-20261202-p26-ble-read-ask-approval` | P26 coordinator | 修正 `mcp-endpoint.md` §8.4 簡寫導致 `read + ask` 工具在 Swift／Kotlin 雙端繞過審批卡的問題 | Swift `PhoneDSHBot`、Kotlin `android:bot` |
