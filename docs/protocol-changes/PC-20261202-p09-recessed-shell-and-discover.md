# 協議變更單：P09 三層下沉殼層、雙分段發現頁與服務膠囊長按選單

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261202-p09-recessed-shell-and-discover
contracts: [P09]
status: implemented
breaking: true
version_decision: tokens.json keeps version 1 (compile-time repository UI contract with no wire or persisted payload); dual-end migration to 3-layer recessed shell and pushed dual-tab Discover while preserving interaction.sheet.cornerRadiusConnector and the 11 interaction.contextMenu surfaces without modifying ui_check.py
base: 39453eb96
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
| r2 | P09 owner | 按 per-PR green 規則拆層落地：#262 落地 tokens／schema／golden／interaction.md 與 recessed shell 對應的 Android token 消費端，以及 #262 已改動頁面的契約；#263（Settings Plan A／模型服務）、#264（雙分段發現頁／連接器拆分）各自同步自身頁面契約、`interaction.sheet.pageDetents` 與 `_whitelist.json` 收縮；#265 只保留剩餘頁面契約刷新。每層 `phone-p0-conformance` 不新增失敗。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r3 | P09 owner | 基於單一 P09 checker 權威（PR #257 @ `d6b80ae24`）收斂全部 56 個頁面契約與 Bot 字串錨點，補齊全部 14 處 Android↔iOS 結構與無標題區塊分歧，收縮 `_whitelist.json` 3 筆，達成 `phone-p0-conformance` 全綠（`page-structure: ok (5 known, 0 new, 0 stale; 9 whitelisted)`、`ui_check: ok`、`check_bot_ui: ok`），並附上逐頁契約變更清冊。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |

## 6. 逐頁 P09 契約變更清冊（對照 PR #257 @ `d6b80ae24`）

共更新 41 份頁面契約 JSON（另有 `_spec-required.json` 補齊藍牙詳情錨點、`_whitelist.json` 淨刪 3 筆已對齊的 iOS-only 條目），區分為實質 UI 變更與單純錨點刷新：

### 6.1 新增頁面契約（2 頁）

| 頁面 | 層級 | 變更摘要 |
| --- | --- | --- |
| `mail-connector` | #262 / #264 | 拆分獨立頁契約（2 sections、3 labelled actions；錯誤訊息歸入表單 footer、`取消` 雙端對齊） |
| `mcp-connector` | #262 / #264 | 拆分獨立頁契約（1 section、2 labelled actions；錯誤訊息歸入帳號 footer、`取消` 雙端對齊） |

### 6.2 實質 UI 與結構契約更新（11 頁）

| 頁面 | 層級 | 變更摘要 |
| --- | --- | --- |
| `android-adb-settings` | #264 | 精簡移除舊「連接準備」「應用與 APK」區塊，改以探索卡片與手動設定收斂 |
| `bluetooth-devices` | #264 | 重設為「我的設備 / 發現的設備 / 其他附近設備」列表 + 詳情推入頁；新增「藍牙狀態」區塊標題對齊雙端 |
| `connectors` | #264 | 改為雙分段發現頁（設備｜工具），新增「智能硬件 / 更多設備 / 接入提示」與 DEBUG USB 固件入口；保留 `.presentationCornerRadius(32)` 錨點 |
| `daily-brief` | #262 | 新增資訊來源彈層補齊工具列 `取消`（✕）按鈕（雙端對齊） |
| `gmail-connector` | #264 | 明確呈現 `讓 DSH 讀寫 Gmail` 授權區塊與按鈕 |
| `model-provider-settings` | #263 | 重構為單頁服務切換膠囊（含 `+ 自定義`）+ 連線資訊 + 模型列表（含模型 ID 校驗）+ 能力編輯 sheet；`保存` / `完成` 雙端對齊，儲存/錯誤提示歸入模型 footer |
| `permission-defaults` | #263 | 區塊標題收斂為「默認權限」，範圍說明置於雙端 footer |
| `settings-about` | #262 | 品牌名稱與標題由 `Phone DSH` / `關於` 統一為 `DSH Bot` / `關於 DSH Bot` |
| `settings` | #263 | Settings Plan A 資訊架構重組為「模型與智能體 / 設備與連接 / 自動化與數據 / 權限與安全 / 通用與關於 / 開發者（僅 DEBUG）」，移除 2 筆已對齊的 DEBUG whitelist |
| `web-search-settings` | #263 | 移除重複的「還要知道」說明區塊 |
| `xiaozhi-firmware` | #264 | 補齊 Android 實作，說明文案由「這台 iPhone」泛化為「這台手機」，`trustNote` 歸入 `固件源碼與構建` footer |

### 6.3 純錨點 / 雙語包裝刷新（28 頁，無區塊或按鈕增減）

`archived-sessions`、`chat`、`chat-preferences`、`connected-computer`、`conversation-settings`、`device-panel`、`egress-allow-list`、`files`、`font-size-settings`、`git-hub-agent-settings`、`home-drawer`、`licenses`、`mcp-editor`、`mcp-settings`、`native-agent-presets`、`native-automation`、`native-configuration`、`native-device-connection`、`native-settings-document`、`native-workbench`、`pc-pairing`、`phone-permissions`、`preview-surface`、`runtime-details`、`sessions`、`ssh-settings`、`vision-settings`、`workspace-folders`。
