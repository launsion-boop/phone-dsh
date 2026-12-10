<!-- SPDX-License-Identifier: MIT -->

# Built-in Web Browser and Native MCP `browser_*` Tools

## 0. 摘要（機器可讀，保持這個格式）

```yaml
change: PC-20261209-browser-mcp
contracts: [P05, P09, P16, P26, P27]
status: implemented
breaking: false
version_decision: additive 20 browser_* tools on existing /mcp/native endpoint; retain JSON-RPC 2.0, P09 page-structure/1, P16 Worker profile, and P26/P27 Bot tool forwarding
base: 39453eb9603048a31f96fce4d443446c3188f84d
contract_revision: spec/v1/native-mcp.md@browser-mcp-v1.2
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：
  - 現況：Agent 只能透過無狀態 `web_search` / `web_fetch` 讀取公開網頁，無法在保留使用者登入 Cookie 的隔離瀏覽器環境中進行互動式瀏覽、DOM 快照檢索、表單填寫或人工交接（如登入、2FA、CAPTCHA）。
  - 期望：在既有 `/mcp/native` 端點（及轉發至該端點的 Bot MCP listener）上以裝飾器鏈方式新增 20 個 `browser_*` 原生工具（`BrowserMCPServer` / `BrowserMcpServer`），驅動預設隱藏、持久會話的隔離原生 WebView（iOS `WKWebView`、Android System `WebView`），並在雙端「我的」設定頁提供「Agent 浏览器」入口及對話內 `browser_handoff` 互動交接卡片。
- 協調者兼 contract owner／各端 implementer／reviewer-integrator：同一變更單協調 P05、P09、P16、P26、P27 契約與 iOS / Android / Worker 三端對齊。
- Owning spec 或 code contract、schema、shared fixtures：
  - P05：[spec/v1/native-mcp.md](../../spec/v1/native-mcp.md)（新增 `Built-in browser tools` 節）
  - P09：[spec/ui/v1/pages/settings.json](../../spec/ui/v1/pages/settings.json)（「我的」常用分組新增 `Agent 浏览器` 行，iOS 與 Android 對齊，並同步重抽同檔子頁 `archived-sessions.json` / `conversation-settings.json` / `font-size-settings.json` / `licenses.json` / `permission-defaults.json` 行號）
  - P16 / P26：`plugins/bot-runtime/src/{identity-bridge,approval-gate}.ts`、`plugins/bot-runtime/prompts/system-prompt*.md`、`plugins/profile/phone.worker.cordis.patch.yml`
  - P27：iOS `BotChatPage.swift` / `RootView.swift` 與 Android `HostShell.kt` 顯示非侵入式 `BrowserHandoffChatCard`（不新增持久化 `BotRow` schema 變體）
- 所有受影響的 producer／consumer：
  - Swift：[`BrowserMCPServer.swift`](../../Sources/PhoneDSHLoopback/BrowserMCPServer.swift)、[`AppBrowserController.swift`](../../examples/probe-app/PhoneDSHProbe/AppBrowserController.swift)、[`BrowserPage.swift`](../../examples/probe-app/PhoneDSHProbe/BrowserPage.swift)、`IPhoneAgentHost.swift`、`RootView.swift`、`SettingsPage.swift`、`BotChatPage.swift`
  - Kotlin：[`BrowserMcpServer.kt`](../../android/net/src/main/kotlin/com/phonedsh/browser/BrowserMcpServer.kt)、[`AndroidBrowserHost.kt`](../../android/app/src/main/kotlin/com/phonedsh/probe/browser/AndroidBrowserHost.kt)、[`BuiltInBrowserOverlay.kt`](../../android/app/src/main/kotlin/com/phonedsh/probe/browser/BuiltInBrowserOverlay.kt)、`MailAndDocsConnectorHosts.kt`（`NativeMcpChain`）、`HostShell.kt`、`PdshNavHost.kt`、`SettingsPage.kt`、`PdshIcons.kt`
  - TypeScript（Worker Bot runtime）：`plugins/bot-runtime/src/{identity-bridge,approval-gate}.ts`（對 `mcp__phone__browser_*` 實施三級結構審批：唯讀/導航自動放行、顯式 URL 工具按站點記住授權、無 URL 互動工具在 Worker 側禁記住永久授權並忽略偽造 `host`，待原生宿主綁定活動分頁站點與 TOCTOU 複檢）及系統提示詞同步
  - Rust：不適用（不涉及 P01/P02 binary wire 或 WAL）

## 2. 契約 delta

| 項目 | Before → After／依據條款 |
| --- | --- |
| fields／encoding／number domain／limits／default／null | 在 `/mcp/native` 的 `tools/list` 追加 20 個 `browser_*` 工具描述，並在 `initialize.result.instructions` 附加使用規範；單次請求上限 64 KiB；`browser_snapshot` 文字上限 `maxTextChars` 200..32000（預設 8000）、元素上限 `maxElements` 1..200（預設 80）；`browser_screenshot` 回傳標準 MCP `image`（JPEG base64）+ metadata `text` content blocks。 |
| capability／version／unknown field／unknown method／unknown enum | 純增量工具集（additive）；非 `browser_*` 的 `tools/call` 與未知方法原樣委派給 `fallback`（Mail / TencentDocs / iPhoneAgent / BLE / ADB 行為完全不變）；各工具 `inputSchema` 設 `additionalProperties: false`。 |
| correlation／sequence scope／ordering／terminal outcome | JSON-RPC `id` 一對一對應；`BrowserMCPServer` / `BrowserMcpServer` 內部單飛序列化執行，併發第二個 `browser_*` 呼叫立即回傳 `isError: true`、`status: "busy"`。 |
| error code／retryable／deadline／cancel／late response | 錯誤統一回傳 `isError: true` 與 JSON text `{"status": "<code>", "error": "<message>"}`（`invalid_arguments`、`blocked_url`、`password_field_blocked`、`busy`、`navigation_timeout`、`navigation_failed`、`wait_timeout`、`fetch_failed`、`eval_failed`、`tab_not_found`、`cancelled`）；支援 `notifications/cancelled` 按 `requestId` 取消進行中的瀏覽器操作與 `browser_handoff` 等待，宿主停止時 `cancelPendingOperations()` 一併清理。 |
| idempotency／side effect unknown／ACK／durability／recovery | 瀏覽器 Cookie 與網站儲存由系統獨立 WebView 儲存管理，不寫入 Worker VFS / WAL；`browser_handoff` 回傳明確終態 `completed` \| `cancelled` \| `timeout`。 |
| origin／auth／scope／path／redaction／backpressure | 沿用 `/mcp/native` 既有 loopback Bearer token 與 D14 admission；內置瀏覽器 WebView **不掛載任何宿主 JS bridge**、關閉 `file://` 與 `content://` 存取；`BrowserURLPolicy` / `BrowserUrlPolicy` 在工具參數與 WebView 導航攔截雙層阻斷非 `http(s)` 協議（`about:blank` 與 `browser_fetch` 同源相對路徑除外）以及所有回環／未指定位址（`localhost`、`*.localhost`、`127.0.0.0/8`、`0.0.0.0`、`::1`、`::ffff:127.*`，含八進位／十六進位／十進位整數 IPv4 表示），防止外部網頁觸及宿主 loopback 服務；密碼欄位在 `browser_snapshot` 中遮罩為 `••••••`。 |
| 條款狀態變化（target → implemented 等） | `spec/v1/native-mcp.md` 新增 `Built-in browser tools` 節，狀態為 `implemented`（iOS 與 Android 雙端落地）。 |

自檢（對照 spec/README.md §5.1）：未新增第二種 envelope；不修改任何既有工具 schema 或錯誤碼；所有新增工具屬 additive catalog；無持久化 WAL / BotRow schema 變更。

## 3. 相容性與發佈

| Producer → Consumer | 支援／拒絕方式及理由；對應測試 |
| --- | --- |
| old → new | 舊 Worker 不認識 `browser_*`，仍正常呼叫既有 `android_*`、`ble_*`、`mail_*` 工具；`BrowserMCPServer` / `BrowserMcpServer` 原樣轉發至 `fallback`（`BrowserMCPTests`、`BrowserMcpServerTest`）。 |
| new → old | 新 Worker 以 `tools/list` 動態發現工具；舊宿主未廣告 `browser_*` 時模型不會呼叫，系統提示詞亦明示「當工具列表中提供內置瀏覽器工具時」才使用。 |
| new → new | Worker 與 Bot runtime 透過 `/mcp/native` 及 Bot MCP listener 發現並呼叫 20 個 `browser_*` 工具；Worker 與雙端宿主對 `mcp__phone__browser_*` 共享審批表（僅 `browser_clear_data` 每次彈確認卡，其餘 19 個瀏覽器工具直接執行；密碼框保護與 URL 策略維持不變）（`bot-identity-approval.test.ts`、`BrowserMCPTests`、`BrowserMcpServerTest`）。 |
| persisted old data → new／rollback | 不適用：不新增或修改任何 `UserDefaults`、SQLite `BotDomainStore` 或 WAL 持久化記錄；回滾舊版 App 不影響既有資料。 |

- 版本／adapter 決定：依據 `spec/v1/native-mcp.md` additive tool family 規則，維持既有 `/mcp/native` 路徑與 JSON-RPC 2.0 契約。
- bundle／image／native artifact 更新順序：宿主先行或與 Worker bundle 同次更新皆相容；Bot 長時間 `browser_handoff` 透過既有 Bot MCP listener SSE keepalive 維持連線（直接呼叫 `/mcp/native` 的超長等待仍受既有 GAP-36 約束）。
- `target`／`draft` 條款差異：HarmonyOS 尚未實作內置瀏覽器工具（不在本次變更範圍）。

## 4. 分工與證據

- 各端路徑與驗收命令：
  - Spec & Gates：`spec/v1/native-mcp.md`、`spec/README.md`、`spec/registry.json`、`spec/ui/v1/pages/settings.json`、`docs/protocol-changes/PC-20261209-browser-mcp.md` → `bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree`
  - iOS Loopback & Probe App：`Sources/PhoneDSHLoopback/BrowserMCPServer.swift`、`Tests/PhoneDSHLoopbackTests/BrowserMCPTests.swift`、`examples/probe-app/PhoneDSHProbe/**` → `swift test --filter BrowserMCPTests` + `xcodebuild ... -scheme PhoneDSHProbe -destination 'generic/platform=iOS Simulator' build`
  - Android `:net`、`:lib`、`:app`：`android/net/**/browser/**`、`android/lib/**`、`android/app/**` → `(cd android && ./gradlew :net:test --tests "*Browser*" :app:compileDebugKotlin)`
  - Worker Bot runtime：`plugins/bot-runtime/**`、`plugins/profile/phone.worker.cordis.patch.yml`、`plugins/tests/bot-identity-approval.test.ts`
- 真實 producer／consumer 測試：`BrowserMCPTests`（Swift）與 `BrowserMcpServerTest`（Kotlin）涵蓋 `tools/list` 20 工具註冊、`fallback` 透傳、十進位／十六進位／IPv6 回環位址阻斷、相對路徑 `browser_fetch`、MCP `image` 截圖區塊，以及 `browser_handoff` 阻塞完成與 `notifications/cancelled` 取消。
- 剩餘風險與未驗證範圍：真機長時第三方登入流程與直接 `/mcp/native`（非 Bot listener）超過 60 秒的連線保持（受既有 GAP-36 追蹤）。

## 5. 修訂紀錄

| revision | 由誰 | 原因（含收到的 CONTRACT CHANGE REQUEST） | 通知了哪些端 |
| --- | --- | --- | --- |
| `browser-mcp-v1` | coordinator | 初次凍結並落實雙端內置瀏覽器與 `/mcp/native` `browser_*` 工具集 | Swift、Kotlin、Worker TS |
| `browser-mcp-v1.1` | coordinator | 依評審修復 IPv6 回環解析與共享 golden (`spec/v1/golden/native-mcp/browser-url-policy.json`)、移除 `browser_*` 豁免改採三級 Bot 審批 (`spec/bot/v1/golden/tool-effects.phone.json`)、`browser_fill` 拒絕密碼框並引導 `browser_handoff`、Android DNS rebinding 複檢與 iOS 限制說明、雙端檔案拆分、可配置搜尋引擎與雙端 UI 無障礙／多語／接管橫幅補齊 | Swift、Kotlin、Worker TS |
| `browser-mcp-v1.2` | coordinator | 依第二輪評審 A.2 修復跨站永久授權漏洞：移除 `extractBrowserHost` 對模型傳入 `host` 參數的信任；對不帶 URL 的互動工具在原生 App 審批層綁定活動分頁宿主並複檢 `tab_host_changed` | Swift、Kotlin、Worker TS |
| `browser-mcp-v1.3` | coordinator | 依產品決策簡化瀏覽器審批策略：僅保留 `browser_clear_data` 每次彈確認卡（`policy: ask`、`alwaysScope: none`），其餘 19 個 `browser_*` 瀏覽與頁面操作工具改為 `policy: auto` 直接執行，同步移除原生活動分頁宿主綁定與 `tab_host_changed` 檢查；保留密碼框遮罩／拒填與 URL 回環阻斷策略 | Swift、Kotlin、Worker TS |
