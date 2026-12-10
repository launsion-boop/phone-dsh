# 協議變更單：P09 三層下沉殼層、雙分段發現頁與服務膠囊長按選單

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261202-p09-recessed-shell-and-discover
contracts: [P09]
status: implemented
breaking: true
version_decision: tokens.json keeps version 1 (compile-time repository UI contract with no wire or persisted payload); dual-end migration to 3-layer recessed shell and a two-segment Discover page while preserving interaction.sheet.cornerRadiusConnector and the 11 interaction.contextMenu surfaces without modifying ui_check.py
base: 846f51a5cbf13b9bab12638591d9b50fad511b8b
contract_revision: spec/ui/v1/tokens.json@spec/ui-p09-page-contracts-refresh
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  - `spec/ui/v1/**`、`examples/probe-app/PhoneDSHProbe/{HomeSpec,NativeShell,ConnectorsPage,BluetoothDevicesPage,ModelProviderSettingsPage}.swift`、`android/lib/src/main/kotlin/com/phonedsh/ui/**` 觸發 `P09`。
  - 現況：舊契約 `interaction.drawer` 仍描述覆蓋在主畫面上方的單層滑出抽屜（320pt、`easeInOut` 280/220ms、0.28 黑色遮罩、0.5 收起門檻），`interaction.sheet` 保留已移除的 `cornerRadiusConnector`（`ConnectorsPage` 舊底部彈層 32pt 圓角），`interaction.contextMenu.surfaces` 固定 11 個站點。
  - 期望：P09 雙端同步遷移至三層下沉式雙側展開殼層（`HomeSpec.shell*` 幾何、`recessedPage`/`recessedCard`/`elevatedChat`/`elevatedEdge`/`chatPeekDim`/`underLayerVeil` 六個語義色、`shellOpen` 340ms / `shellClose` 280ms 曲線、0.36 回拖收起門檻即展開保留門檻 0.64），`ConnectorsPage` 改為雙分段「發現（設備｜工具）」頁並保留 `.presentationCornerRadius(32)` / `cornerRadiusConnector` 契約錨點與既有 11 個 `interaction.contextMenu` 站點（無需更動 `ui_check.py`），並刷新對應頁面結構契約（搭配 P09 checker PR #257）。
- 協調者兼 contract owner／各端 implementer／reviewer-integrator：4-PR UI stack owner & P09 contract maintainer。
- Owning spec 或 code contract、schema、shared fixtures：
  - `spec/ui/v1/README.md`、`spec/ui/v1/interaction.md`
  - `spec/ui/v1/tokens.json`、`spec/ui/v1/schema/tokens.schema.json`
  - `spec/ui/v1/golden/drawer-gesture.golden.json`、`spec/ui/v1/golden/context-menu-items.golden.json`
  - `spec/ui/v1/pages/*.json`、`spec/ui/v1/pages/_spec-required.json`
- 所有受影響的 producer／consumer：
  - Spec checker：`spec/ui/v1/tools/ui_check.py`、`spec/ui/v1/tools/page_structure_check.py`
  - Swift（iOS probe app）：`HomeSpec.swift`、`NativeShell.swift`、`ConnectorsPage.swift`、`BotProductionPage.swift`、`BluetoothDevicesPage.swift`、`ModelProviderSettingsPage.swift`、`SettingsPage.swift`
  - Kotlin（Android `:lib` / `:app`）：`android/lib/build.gradle.kts`（`generateUiTokens`）、`UiTokens.kt`、`HomeMetrics.kt`、`PdshRecessedNavContainer.kt`、`BotPageLayer.kt`、`ConnectorsPage.kt`、`BluetoothDevicesPage.kt`、`ModelProviderSettingsPage.kt`、`SettingsPage.kt`、`HostShell.kt`
  - Rust：不涉及（P09 無 Rust 消費端）。

## 2. 契約 delta

| 項目 | Before → After／依據條款 |
| --- | --- |
| fields／encoding／number domain／limits／default／null | `colors` 新增 `recessedPage`、`recessedCard`、`elevatedChat`、`elevatedEdge`、`chatPeekDim`、`underLayerVeil`；`motion.curve` 新增 `shellOpen`（`0.20, 0.92, 0.28, 1.0`）與 `shellClose`（`0.25, 0.95, 0.32, 1.0`）；`interaction.drawer` 改錨 `shellSidebarMaxWidth`（288pt）、`closedOverhang` 28pt、`scrimMaxOpacity` 0.16、`closeThreshold` 0.36（保留門檻 0.64）、`shadows.drawer`（`opacity: 0.10, radius: 26, x: -6, y: 4`）；保留 `interaction.sheet.cornerRadiusConnector`（32pt）與 11 個 `interaction.contextMenu.surfaces`。`_whitelist.json` 維持 10 筆，**沒有任何條目被刪除**（見下「whitelist 誠實說明」）。 |
| capability／version／unknown field／unknown method／unknown enum | `tokens.json` 維持 `version: 1`；`additionalProperties: false` 與枚舉強校驗保持不變。 |
| correlation／sequence scope／ordering／terminal outcome | `interaction.push.backOrder` 維持 `sheet,drawer,stack,root`；雙端左側欄與右側「我的／設置」下沉層嚴格互斥，回拖超過 36%（投影位移 `<= 0.64 * maxTravel`）收起回主對話。 |
| error code／retryable／deadline／cancel／late response | 不變。 |
| idempotency／side effect unknown／ACK／durability／recovery | 無磁碟持久化或跨進程 wire 格式變更。 |
| origin／auth／scope／path／redaction／backpressure | 不變。 |
| 條款狀態變化（target → implemented 等） | `implemented`（iOS Discover 的呈現方式仍為彈層，見 §3「平台差異」）。 |

### whitelist 誠實說明（修正前一版變更單的錯誤）

前一版變更單寫「`_whitelist.json` 淨縮減 3 筆已補齊的 iOS-only 條目」與「zero widening」，兩者皆不成立：

- 本系列**沒有**縮減 `_whitelist.json`：本次落地前後都是 **12 筆**（與 `origin/main` 相同），`bluetooth-devices-open-device-panel-ios-only` 仍在檔案中並持續被檢查器配對。
- 那 3 筆之所以「看起來不再需要」，是因為 iOS 把入口挪進了**私有子頁**（`DeveloperFirmwareSettingsPage`、`BluetoothDeviceDetailPage`），`extract_ios_pages.py` 只看頁面主 `struct`，抽不到私有 sibling view 裡的 `NavigationLink`，於是重新生成的頁面契約**少了**這些項目。分歧消失是抽取覆蓋面縮小造成的，**不是** Android 補齊了對應能力——Android 的 `BluetoothDevicesPage.kt` 仍沒有設備面板入口（GAP-20 阻擋 Link tool RPC）。
- 依 AGENTS §2.3（不得以覆蓋範圍縮小換取綠燈），處理方式是**把入口顯式寫回契約**，而不是吃掉 whitelist 條目：`spec/ui/v1/pages/_spec-required.json` 為 `bluetooth-devices` 補上 `设备应用`（`destination: DeviceEntryPage`，provenance `BluetoothDevicesPage.swift:537`），與同一私有子頁的 `连接并发现设备能力`、`停止提醒`、`断开连接` 走同一條 manual 補錄路徑。
- 結果：`page_structure_check.py` 重新報出 `bluetooth-devices missing-action '设备应用'`，`_whitelist.json` 的 `bluetooth-devices-open-device-panel-ios-only` 繼續消音它，分歧持續被追蹤，Android 端一補齊就會因為「whitelist 條目 match 不到任何分歧」而**自動變紅**，逼著刪條目。這才是本專案想要的棘輪方向。

## 3. 相容性與發佈

| Producer → Consumer | 支援／拒絕方式及理由；對應測試 |
| --- | --- |
| old → new | 不適用：P09 tokens 與 golden 在同一倉庫編譯期生成（`generateUiTokens`），無跨版本執行期輸入。 |
| new → old | 不適用：同倉原子提交，舊 schema 欄位於本系列同步移除並由 `ui_check.py` 與 `InteractionTokensTest` 驗證。 |
| new → new | 支援：iOS `NativeShell`/`HomeSpec` 與 Android `PdshRecessedNavContainer`/`BotPageLayer`/`UiTokens` 共享同一份 `tokens.json` 與 golden。 |
| persisted old data → new／rollback | 不適用：本次變更不涉及偏好鍵、WAL 或資料庫格式。 |

- 版本／adapter 決定：`tokens.json` 維持 `version: 1`，由同倉原子更新 iOS、Android 與 `spec/ui/v1` schema/golden，無需 adapter。
- bundle／image／native artifact 更新順序：無 Worker bundle 或原生 FFI 產物依賴。
- `target`／`draft` 條款差異：無。

### 平台差異（尚未對齊，不得對外宣稱已完成）

- **iOS Discover 仍是彈層。** `Bot/BotProductionPage.swift:460-461` 目前是
  `.sheet(isPresented: $showDiscover) { NavigationStack { ConnectorsPage().homeSheetDone() }.homeSheetChrome() }`。
  也就是說「把連接器彈層換成推進的雙分段發現頁」在 **Android 已完成**（`PdshRoute.Discover` 是 `PdshNavHost` 內的正式路由頁，接受 `onBack`／`deviceStatus`／`onOpenDevice`），
  **iOS 尚未**：`ConnectorsPage` 有雙分段與新的探索版面，但仍由 `BotProductionPage` 以 `.sheet` 呈現，只是內容改為 `NavigationStack` 包裝以保住 `.presentationCornerRadius(32)`。
  P09 的 `interaction.sheet.cornerRadiusConnector` 因此仍然有效（不是殘留死欄位），iOS 改為推進式時才需要再動一次變更單。
- **藍牙設備面板入口仍只有 iOS。** 見 §2「whitelist 誠實說明」。

## 4. 分工與證據

- 獨占路徑：`spec/ui/v1/**`、`docs/protocol-changes/PC-20261202-p09-recessed-shell-and-discover.md`、`examples/probe-app/**`、`android/lib/**`。
- 共享 fixtures：`spec/ui/v1/tokens.json`、`spec/ui/v1/golden/drawer-gesture.golden.json`、`spec/ui/v1/golden/context-menu-items.golden.json`、`spec/ui/v1/golden/push-back.golden.json`。
- 驗收命令：
  - `python3 spec/ui/v1/bot/tools/check_bot_ui.py --root .`
  - `python3 spec/ui/v1/tools/ui_check.py --root .`
  - `python3 spec/ui/v1/tools/extract_ios_pages.py --root . --check`
  - `python3 spec/ui/v1/tools/page_structure_check.py --root . --baseline spec/ui/v1/pages/_baseline.json`
  - `bash scripts/ci/check.sh --only phone-cross-tree,phone-license,phone-no-dsh-patch`
  - `:lib:testDebugUnitTest`、`:app:compileDebugKotlin`
- 剩餘風險：真機手勢速度投影 `velocityProjection` 仍維持 `needsDeviceMeasure: true`，待 iOS 真機錄屏量測後收斂。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| r1 | P09 owner | 凍結三層下沉殼層、`ConnectorsPage` 雙分段發現頁與 P09 頁面契約刷新（保留 `cornerRadiusConnector` 與 11 個 `contextMenu` 站點，不修改 `ui_check.py`，搭配 checker PR #257） | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r2 | P09 owner | 按 per-PR green 規則拆層落地：#262 落地 tokens／schema／golden／interaction.md 與 recessed shell 對應的 Android token 消費端，以及 #262 已改動頁面的契約；#263（Settings Plan A／模型服務）、#264（雙分段發現頁／連接器拆分）各自同步自身頁面契約；剩餘頁面契約刷新留給後續層。每層 `phone-p0-conformance` 不新增失敗 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r3 | P09 owner | 基於單一 P09 checker 權威（PR #257 @ `d6b80ae24`）收斂頁面契約與 Bot 字串錨點，補齊 Android↔iOS 結構與無標題區塊分歧，`phone-p0-conformance` 全綠，並附上逐頁契約變更清冊 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r4 | P09 owner | 依 vaca22 複審修正本變更單的不實陳述（刪除「`_whitelist.json` 淨縮減 3 筆」與「zero widening」，改為記錄 3 筆 iOS-only 條目仍在追蹤、Android 尚未對齊），補記 iOS Discover 仍由 `BotProductionPage.swift` 以 `.sheet` 呈現；同時把 #264 拆成兩條分支（`feat/ui-dual-tab-discover-and-connectors` 與 `feat/ui-bluetooth-devices-redesign`），`bluetooth-devices` 的設備面板入口改由 `_spec-required.json` 手動補錄，`_whitelist.json` 條目保留 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r5 | P09 owner | `origin/main` 已併入收斂後的 #262（`82492fa85`），本層重定基底到該提交並重生成本層實際動到的頁面契約（`chat-preferences`、`conversation-settings`、`font-size-settings`、`licenses`、`permission-defaults`、`settings`、`ssh-settings`、`workspace-folders`、`android-adb-settings`、`bluetooth-devices`）；`_whitelist.json` 仍是 12 筆，與 `origin/main` 相同（`settings-board-firmware-ios-only`、`settings-firmware-builder-ios-only`、`bluetooth-devices-open-device-panel-ios-only` 全部保留）；`device-apps`、`device-panel` 兩份契約與 `origin/main` 一樣仍過期，屬其他頁面實作方（#272／#274），本記錄不宣稱擁有。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
| r6 | P09 owner | `origin/main` 於本系列複審期間再前進到 `846f51a5c`（#284 契約凍結、#253 Metalio 開機裝置 LAN 配對、#267 ESP32-C3 PoC），本層重定基底到該提交：雙分段「發現（設備｜工具）」頁保留 Metalio 入口，Android 由 `PdshNavHost.metalioDiscoverRow` → `ConnectorsPage(metalioDiscoverRow = …)` 放進 **設備** 分段（`item(key = "metalio_hardware")`，在「智能硬件」之前），iOS 以 `MetalioDiscoverShortcut()` 放在 `DevicePanelShortcuts()` 之後、同樣屬於 **設備** 分段；全部 `#253` 回呼（`MetalioConnectHost`、`onOpenBotChat`、`metalioConnectOpen`）與 `metalio-connect` 頁面契約不變。`_whitelist.json` 仍為 12 筆。 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |

## 6. 逐頁 P09 契約變更清冊（對照 PR #257 @ `d6b80ae24`）

頁面契約更新分佈在兩條分支：`feat/ui-dual-tab-discover-and-connectors`（發現頁／連接器）與 `feat/ui-bluetooth-devices-redesign`（藍牙）。另有 `_spec-required.json` 補齊藍牙詳情頁 4 個私有子頁錨點。**`_whitelist.json` 沒有任何增刪。**

### 6.1 新增頁面契約（2 頁）

| 頁面 | 層級 | 變更摘要 |
| --- | --- | --- |
| `mail-connector` | #262 / 連接器分支 | 拆分獨立頁契約（2 sections、3 labelled actions；錯誤訊息歸入表單 footer、`取消` 雙端對齊） |
| `mcp-connector` | #262 / 連接器分支 | 拆分獨立頁契約（1 section、2 labelled actions；錯誤訊息歸入帳號 footer、`取消` 雙端對齊） |

### 6.2 實質 UI 與結構契約更新（11 頁）

| 頁面 | 層級 | 變更摘要 |
| --- | --- | --- |
| `android-adb-settings` | 連接器分支 | 精簡移除舊「連接準備」「應用與 APK」區塊，改以探索卡片與手動設定收斂（風險／ASCII／TLS 說明依產品決定保持精簡，不恢復） |
| `bluetooth-devices` | 藍牙分支 | 重設為「我的設備 / 發現的設備 / 其他附近設備」列表 + 詳情推入頁；新增「藍牙狀態」區塊標題對齊雙端；詳情頁 4 個控制以 `_spec-required.json` 手動補錄，其中 `设备应用` 仍只有 iOS |
| `connectors` | 連接器分支 | 改為雙分段發現頁（設備｜工具），新增「智能硬件 / 更多設備 / 接入提示」與 DEBUG USB 固件入口；保留 `.presentationCornerRadius(32)` 錨點 |
| `daily-brief` | #262 | 新增資訊來源彈層補齊工具列 `取消`（✕）按鈕（雙端對齊） |
| `gmail-connector` | 連接器分支 | 明確呈現 `讓 DSH 讀寫 Gmail` 授權區塊與按鈕 |
| `model-provider-settings` | #263 | 重構為單頁服務切換膠囊（含 `+ 自定義`）+ 連線資訊 + 模型列表（含模型 ID 校驗）+ 能力編輯 sheet；`保存` / `完成` 雙端對齊，儲存/錯誤提示歸入模型 footer |
| `permission-defaults` | #263 | 區塊標題收斂為「默認權限」，範圍說明置於雙端 footer |
| `settings-about` | #262 | 品牌名稱與標題由 `Phone DSH` / `關於` 統一為 `DSH Bot` / `關於 DSH Bot` |
| `settings` | #263 | Settings Plan A 資訊架構重組為「模型與智能體 / 設備與連接 / 自動化與數據 / 權限與安全 / 通用與關於 / 開發者（僅 DEBUG）」 |
| `web-search-settings` | #263 | 移除重複的「還要知道」說明區塊 |
| `xiaozhi-firmware` | #264 | 補齊 Android 實作，說明文案由「這台 iPhone」泛化為「這台手機」，`trustNote` 歸入「固件源碼與構建」footer |

### 6.3 純錨點 / 雙語包裝刷新（無區塊或按鈕增減）

`android-adb-settings`、`archived-sessions`、`chat`、`chat-preferences`、`connected-computer`、`connectors`、`conversation-settings`、`device-panel`、`egress-allow-list`、`files`、`font-size-settings`、`git-hub-agent-settings`、`gmail-connector`、`home-drawer`、`licenses`、`mcp-editor`、`mcp-settings`、`native-agent-presets`、`native-automation`、`native-configuration`、`native-device-connection`、`native-settings-document`、`native-workbench`、`pc-pairing`、`phone-permissions`、`preview-surface`、`runtime-details`、`sessions`、`ssh-settings`、`vision-settings`、`workspace-folders` 中的錨點與 `pdshText` 包裝（`tokens.json` 只有 `cornerRadiusConnector` 的 `source` 由 `ConnectorsPage.swift:145` 前移到 `:347`，值仍是 32pt）。
