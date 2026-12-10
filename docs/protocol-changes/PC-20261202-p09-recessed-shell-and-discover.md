# 協議變更單：P09 三層下沉殼層、雙分段發現頁與服務膠囊長按選單

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261202-p09-recessed-shell-and-discover
contracts: [P09]
status: implemented
breaking: true
version_decision: tokens.json keeps version 1 (compile-time repository UI contract with no wire or persisted payload); dual-end migration to 3-layer recessed shell and pushed dual-tab Discover while preserving interaction.sheet.cornerRadiusConnector and the 11 interaction.contextMenu surfaces without modifying ui_check.py
base: c1e408e5e
contract_revision: spec/ui/v1/tokens.json@spec/ui-p09-page-contracts-refresh
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  - `spec/ui/v1/**`、`examples/probe-app/PhoneDSHProbe/{HomeSpec,NativeShell,ConnectorsPage,ModelProviderSettingsPage}.swift`、`android/lib/src/main/kotlin/com/phonedsh/ui/**` 觸發 `P09`。
  - 現況：舊契約 `interaction.drawer` 仍描述覆蓋在主畫面上方的單層滑出抽屜（320pt、`easeInOut` 280/220ms、0.28 黑色遮罩、0.5 收起門檻），`interaction.sheet` 保留已移除的 `cornerRadiusConnector`（`ConnectorsPage` 舊底部彈層 32pt 圓角），`interaction.contextMenu.surfaces` 固定 11 個站點。
  - 期望：P09 雙端同步遷移至三層下沉式雙側展開殼層（`HomeSpec.shell*` 幾何、`recessedPage`/`recessedCard`/`elevatedChat`/`elevatedEdge`/`chatPeekDim`/`underLayerVeil` 六個語義色、`shellOpen` 340ms / `shellClose` 280ms 曲線、0.36 回拖收起門檻即展開保留門檻 0.64），`ConnectorsPage` 改為雙分段「發現（設備｜工具）」頁並保留 `.presentationCornerRadius(32)` / `cornerRadiusConnector` 契約錨點與既有 11 個 `interaction.contextMenu` 站點（無需更動 `ui_check.py`），並刷新全部 56 個頁面結構契約（搭配 P09 checker PR #257）。
- 協調者兼 contract owner／各端 implementer／reviewer-integrator：4-PR UI stack owner & P09 contract maintainer。
- Owning spec 或 code contract、schema、shared fixtures：
  - `spec/ui/v1/README.md`、`spec/ui/v1/interaction.md`
  - `spec/ui/v1/tokens.json`、`spec/ui/v1/schema/tokens.schema.json`
  - `spec/ui/v1/golden/drawer-gesture.golden.json`、`spec/ui/v1/golden/context-menu-items.golden.json`
  - `spec/ui/v1/pages/*.json`
- 所有受影響的 producer／consumer：
  - Spec checker：`spec/ui/v1/tools/ui_check.py`、`spec/ui/v1/tools/page_structure_check.py`
  - Swift（iOS probe app）：`HomeSpec.swift`、`NativeShell.swift`、`ConnectorsPage.swift`、`ModelProviderSettingsPage.swift`、`SettingsPage.swift`
  - Kotlin（Android `:lib` / `:app`）：`android/lib/build.gradle.kts`（`generateUiTokens`）、`UiTokens.kt`、`HomeMetrics.kt`、`PdshRecessedNavContainer.kt`、`BotPageLayer.kt`、`ConnectorsPage.kt`、`ModelProviderSettingsPage.kt`、`SettingsPage.kt`、`HostShell.kt`
  - Rust：不涉及（P09 無 Rust 消費端）。

## 2. 契約 delta

| 項目 | Before → After／依據條款 |
| --- | --- |
| fields／encoding／number domain／limits／default／null | `colors` 新增 `recessedPage`、`recessedCard`、`elevatedChat`、`elevatedEdge`、`chatPeekDim`、`underLayerVeil`；`motion.curve` 新增 `shellOpen`（`0.20, 0.92, 0.28, 1.0`）與 `shellClose`（`0.25, 0.95, 0.32, 1.0`）；`interaction.drawer` 改錨 `shellSidebarMaxWidth`（288pt）、`closedOverhang` 28pt、`scrimMaxOpacity` 0.16、`closeThreshold` 0.36（保留門檻 0.64）、`shadows.drawer`（`opacity: 0.10, radius: 26, x: -6, y: 4`）；保留 `interaction.sheet.cornerRadiusConnector`（32pt）與 11 個 `interaction.contextMenu.surfaces`；`_whitelist.json` 淨縮減 3 筆已補齊的 iOS-only 條目。 |
| capability／version／unknown field／unknown method／unknown enum | `tokens.json` 維持 `version: 1`；`additionalProperties: false` 與枚舉強校驗保持不變。 |
| correlation／sequence scope／ordering／terminal outcome | `interaction.push.backOrder` 維持 `sheet,drawer,stack,root`；雙端左側欄與右側「我的／設置」下沉層嚴格互斥，回拖超過 36%（投影位移 `<= 0.64 * maxTravel`）收起回主對話。 |
| error code／retryable／deadline／cancel／late response | 不變。 |
| idempotency／side effect unknown／ACK／durability／recovery | 無磁碟持久化或跨進程 wire 格式變更。 |
| origin／auth／scope／path／redaction／backpressure | 不變。 |
| 條款狀態變化（target → implemented 等） | `implemented`。 |

## 3. 相容性與發佈

| Producer → Consumer | 支援／拒絕方式及理由；對應測試 |
| --- | --- |
| old → new | 不適用：P09 tokens 與 golden 在同一倉庫編譯期生成（`generateUiTokens`），無跨版本執行期輸入。 |
| new → old | 不適用：同倉原子提交，舊 schema 欄位於本 PR 同步移除並由 `ui_check.py` 與 `InteractionTokensTest` 驗證。 |
| new → new | 支援：iOS `NativeShell`/`HomeSpec` 與 Android `PdshRecessedNavContainer`/`BotPageLayer`/`UiTokens` 共享同一份 `tokens.json` 與 golden。 |
| persisted old data → new／rollback | 不適用：本次變更不涉及偏好鍵、WAL 或資料庫格式。 |

- 版本／adapter 決定：`tokens.json` 維持 `version: 1`，由同倉原子更新 iOS、Android 與 `spec/ui/v1` schema/golden，無需 adapter。
- bundle／image／native artifact 更新順序：無 Worker bundle 或原生 FFI 產物依賴。
- `target`／`draft` 條款差異：無。

## 4. 分工與證據

- 獨占路徑：`spec/ui/v1/**`、`docs/protocol-changes/PC-20261202-p09-recessed-shell-and-discover.md`、`examples/probe-app/**`、`android/lib/**`。
- 共享 fixtures：`spec/ui/v1/tokens.json`、`spec/ui/v1/golden/drawer-gesture.golden.json`、`spec/ui/v1/golden/context-menu-items.golden.json`、`spec/ui/v1/golden/push-back.golden.json`。
- 驗收命令：
  - `python3 spec/ui/v1/bot/tools/check_bot_ui.py --root .`
  - `bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree`
  - `:lib:testDebugUnitTest`、`:app:compileDebugKotlin`
- 剩餘風險：真機手勢速度投影 `velocityProjection` 仍維持 `needsDeviceMeasure: true`，待 iOS 真機錄屏量測後收斂。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| r1 | P09 owner | 凍結三層下沉殼層、`ConnectorsPage` 雙分段發現頁與 P09 頁面契約刷新（保留 `cornerRadiusConnector` 與 11 個 `contextMenu` 站點，不修改 `ui_check.py`，搭配 checker PR #257） | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r4 | P09 owner | `origin/main` 於本 PR 進行期間被重寫（#276–#283／#259 以新 SHA 落地），本層重定基底到 `c1e408e5e` 並以合併後的 iOS 來源重生成 6 個漂移頁面契約（`chat`、`connectors`、`daily-brief`、`gmail-connector`、`mcp-settings`、`native-automation`），`ui_check.py` 的 `cornerRadiusConnector` 錨點同時被修好；`android-adb-settings`、`ssh-settings`、`device-apps`、`device-panel` 4 個契約仍過期，其 Android 頁面屬 #258／#274／#272，重生會首次把裝置頁與 Android 比較並要求逐節 parity 決定，故登記為 GAP-52 由各頁實作方處理；`interaction.sheet` 的 14 vs 13 站點計數同屬 #259 的契約缺口（基線上相同），本記錄不宣稱擁有。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r3 | P09 owner | 本 PR 收斂為純核心範圍：#276–#280 已併入 `origin/main`，本層重定基底並只保留三層下沉殼層、抽屜手勢／motion 曲線、液態玻璃對話 chrome 與 P09 契約／token 同步；雙分段發現頁與 Settings Plan A 的頁面契約由各自 PR 帶入，本記錄不再宣稱擁有。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r2 | P09 owner | 按 per-PR green 規則拆層落地：#262 落地 tokens／schema／golden／interaction.md 與 recessed shell 對應的 Android token 消費端，以及 #262 已改動頁面的契約；#263（Settings Plan A／模型服務）、#264（雙分段發現頁／連接器拆分）各自同步自身頁面契約、`interaction.sheet.pageDetents` 與 `_whitelist.json` 收縮；#265 只保留剩餘頁面契約刷新。每層 `phone-p0-conformance` 不新增失敗。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
