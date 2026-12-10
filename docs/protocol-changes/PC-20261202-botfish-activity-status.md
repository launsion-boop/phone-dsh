<!-- SPDX-License-Identifier: MIT -->
# 協議變更單：Bot 底部活動氣泡精簡與 write/edit 活動短語接入

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261202-botfish-activity-status
contracts: [P09, P16, P26, P27]
status: implemented
breaking: false
base: 39453eb9603048a31f96fce4d443446c3188f84d
contract_revision: activity-evidence-v3.7
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  1. `write`／`edit` 先前未在 Bot 作用域工具 schema 宣告 `activity` 欄位，導致寫改檔案時只能回退到 `在写文件 · <basename>`／`在改文件 · <basename>`，無法顯示任務級動賓短語（如 `撰写架构设计`）。
  2. 底部輸入框上方的活動狀態區在等待回應與流式回覆階段無具體任務短語時不需要顯示佔位點或底部大肥魚動畫；僅在有真實工具／任務短語、`等你确认` 或錯誤提示時渲染乾淨的 Bot 活動氣泡，並採用 2.2s 無縫非對稱彗星流光（WCAG AA 對比度 ≥ 4.5:1）與靜態等寬數字 ` · N 分钟` 計時後綴。
  3. Android 端補齊底部預留高度的 `BotActivityBubbleBand` 與 `BotActivityReducer` 實時事件歸約，與 iOS 保持一致。
- 協調者兼 contract owner／各端 implementer／reviewer-integrator：PR #250 author & fixer。
- Owning spec 或 code contract、schema、shared fixtures：
  - `spec/ui/v1/bot/ios/activity-evidence.md`（`activity-evidence-v3.7`）
  - `plugins/bot-runtime/ACTIVITY-SOURCES.md`
  - `spec/ui/v1/bot/strings.json`（更新既有 `BotChatPage.swift:1387` 行錨點）
- 所有受影響的 producer／consumer：
  - Worker / TS：`plugins/bot-runtime/src/{activity-intent,identity-bridge,approval-gate}.ts`、`plugins/bot-runtime/prompts/system-prompt{,.zh-CN}.md`、`plugins/profile/phone.worker.cordis.patch.yml`
  - iOS：`examples/probe-app/PhoneDSHProbe/Bot/{BotActivityBubble,BotActivityLine,BotActivityPhrases,BotRuntimePresentation}.swift`
  - Android：`android/lib/src/main/kotlin/com/phonedsh/ui/bot/{page/chat/{BotActivityLine,BotChatMetrics,BotChatPage,BotChatTags},state/BotActivityReducer}.kt`、`android/app/src/main/kotlin/com/phonedsh/probe/bot/AppBotChatDriver.kt`
  - Rust：不受影響（不觸及 P01/P02/P12）。

## 2. 契約 delta

| 項目 | Before → After／依據條款 |
| --- | --- |
| fields／encoding／number domain／limits／default／null | Bot 作用域工具 wrapper 將 `activity`（`string`, `minLength: 1`, `maxLength: 19`）從 5 個原生讀搜工具（必填）擴展至 7 個（新增精確工具名 `write`、`edit`，且在 schema 中維持**可選**，避免核心寫改工具因缺少短語而失敗；缺失時回退到同步驟公開文本或 `在写文件 · <basename>`／`在改文件 · <basename>`）。DSH `tool/call.arguments` 原樣保留供 UI 投影；執行前與 `/identity/register`、`/approval` 計算 `argsDigest` 前由 `stripActivity`／`dispatchArguments` 剝除。**凡是後續從日誌 `tool/call` 重新計算 `argsDigest` 的消費者（如宿主重放、記憶證據核驗等）都必須遵循同一規則先剝除頂層 `activity` 鍵。** 無新增 wire／持久化欄位。 |
| capability／version／unknown field／unknown method／unknown enum | 無新能力或新枚舉；舊調用不含 `activity` 時沿用既有同步驟公開文本／`basename` 回退。 |
| correlation／sequence scope／ordering／terminal outcome | 不變；`write`／`edit` 的 `/identity/register` 與 `/approval` 均對剝除 `activity` 後的規範化參數計算 `argsDigest`，與宿主 `BotMCPHandler`／`BotIdentityRegistrationService` 完全一致。 |
| error code／retryable／deadline／cancel／late response | 不變。 |
| idempotency／side effect unknown／ACK／durability／recovery | 不變；重試時即使模型改寫 `activity` 文案，同一檔案寫改參數的 `argsDigest` 仍保持穩定。 |
| origin／auth／scope／path／redaction／backpressure | 僅精確裸名 `read`、`write`、`edit`、`glob`、`grep`、`web_search`、`web_fetch` 消費 `activity`；命名空間工具（如 `mcp__other__write`）不消費該欄位。 |
| 條款狀態變化（target → implemented 等） | `activity-evidence-v3.7`：`implemented`（iOS + Android + Worker unit/UI tests）。 |

## 3. 相容性與發佈

| Producer → Consumer | 支援／拒絕方式及理由；對應測試 |
| --- | --- |
| old → new | 舊日誌或不含 `activity` 的 `write`／`edit` `tool/call` 正常執行並回退到同步驟公開文本或 `在写文件 · <basename>`／`在改文件 · <basename>`（`bot-activity-intent.test.ts`、`BotActivityLineTests`、`BotActivityReducerTest`）。 |
| new → old | 新 `tool/call.arguments` 內的 `activity` 被舊端未知鍵忽略並走 `file_path` 回退；`/identity/register` 與 `/approval` 已剝除 `activity`，舊宿主同樣接受。 |
| new → new | `write`／`edit` 顯示模型填寫的任務短語；通用思考／回覆佔位詞隱藏底部氣泡（不渲染底部大肥魚或圓點），具體短語以 2.2s 無縫流光與 WCAG AA 對比度顯示。 |
| persisted old data → new／rollback | 持久化 SQLite 事件、DSH session log 與快照形狀零變更，可無損升級與回滾。 |

## 4. 分工與證據

- 驗收命令與結果見 PR #250 handoff evidence（`check_fish.py`、`check_bot_ui.py`、`phone-spec`、`phone-p0-conformance`、`phone-cross-tree`、`phone-plugins`、`phone-hygiene`、`phone-license`、`phone-no-dsh-patch`、`swift test --filter PhoneDSHBotTests`、`xcodebuild` Probe 與 `BotActivityEvidenceTests`、Gradle `:lib:testDebugUnitTest :bot:testDebugUnitTest :app:compileDebugKotlin`）。
- 剩餘風險：真機光感與真實模型長對話表現仍需在真機驗收，不以模擬器／單元測試代替真機結論。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| `activity-evidence-v3.7` | coordinator / fixer | 擴展 `write`/`edit` 可選 `activity`（含日誌重算 `argsDigest` 剝離約定）、統一雙端佔位詞抑制與 2.2s WCAG AA 流光，並依用戶最新要求移除輸入框上方的大肥魚 Loading 動畫 | Worker TS、iOS、Android |
