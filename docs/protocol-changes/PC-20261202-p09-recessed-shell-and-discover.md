# 協議變更單：P09 三層下沉殼層、雙分段發現頁與服務膠囊長按選單

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261202-p09-recessed-shell-and-discover
contracts: [P09]
status: implemented
breaking: true
version_decision: tokens.json keeps version 1 (compile-time repository UI contract with no wire or persisted payload); atomic dual-end migration to 3-layer recessed shell, pushed dual-tab Discover (retiring interaction.sheet.cornerRadiusConnector), and 13 contextMenu surfaces
base: 39453eb9
contract_revision: spec/ui/v1/tokens.json@pr/cross-platform-ui
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  - `spec/ui/v1/**`、`examples/probe-app/PhoneDSHProbe/{HomeSpec,NativeShell,ConnectorsPage,ModelProviderSettingsPage}.swift`、`android/lib/src/main/kotlin/com/phonedsh/ui/**` 觸發 `P09`。
  - 現況：舊契約 `interaction.drawer` 仍描述覆蓋在主畫面上方的單層滑出抽屜（320pt、`easeInOut` 280/220ms、0.28 黑色遮罩、0.5 收起門檻），`interaction.sheet` 保留已移除的 `cornerRadiusConnector`（`ConnectorsPage` 舊底部彈層 32pt 圓角），`interaction.contextMenu.surfaces` 固定 11 個站點。
  - 期望：P09 雙端同步遷移至三層下沉式雙側展開殼層（`HomeSpec.shell*` 幾何、`recessedPage`/`recessedCard`/`elevatedChat`/`elevatedEdge`/`chatPeekDim`/`underLayerVeil` 六個語義色、`shellOpen` 340ms / `shellClose` 280ms 曲線、0.36 回拖收起門檻即展開保留門檻 0.64），`ConnectorsPage` 改為 push 雙分段「發現（設備｜工具）」頁並退役 `cornerRadiusConnector`，同時登記 `ModelProviderSettingsPage` 內建／自訂服務膠囊兩個 `.contextMenu` 刪除站點（共 13 個站點）。
- 協調者兼 contract owner／各端 implementer／reviewer-integrator：PR #249 coordinator & P09 UI contract fixer。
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
| fields／encoding／number domain／limits／default／null | `colors` 新增 `recessedPage`、`recessedCard`、`elevatedChat`、`elevatedEdge`、`chatPeekDim`、`underLayerVeil`；`motion.curve` 新增 `shellOpen`（`0.20, 0.92, 0.28, 1.0`）與 `shellClose`（`0.25, 0.95, 0.32, 1.0`）；`interaction.drawer` 改錨 `shellSidebarMaxWidth`（288pt）、`closedOverhang` 28pt、`scrimMaxOpacity` 0.16、`closeThreshold` 0.36（保留門檻 0.64）、`shadows.drawer`（`opacity: 0.10, radius: 26, x: -6, y: 4`）；`interaction.sheet` 移除退役欄位 `cornerRadiusConnector`；`interaction.contextMenu.surfaces` 由 11 增至 13（新增 `providerPresetPill`、`providerCustomPill` 及條件 `hasSavedProfile`）。 |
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
| r1 | P09 owner | 凍結三層下沉殼層、`ConnectorsPage` 雙分段發現頁（退役 `cornerRadiusConnector`）與 13 個長按選單站點 | iOS probe app、Android `:lib` / `:app`、`spec/ui/v1` checkers |
