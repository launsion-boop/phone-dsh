# 協議變更單：Metalio ELF 應用工具在 Android release 構建中啟用

## 0. 摘要

```yaml
change: PC-20261214-metalio-release-builds
contracts: [P07, P26]
status: implemented
breaking: false
version_decision: none — 工具名稱、schema、effects 與 caller 可見規則不變，只放寬「哪些構建安裝宿主」
base: 17d9791b7
contract_revision: working tree @ 17d9791b7 (spec/device/v1/metalio-elf-app.md, spec/README.md P07 row, spec/registry.json, spec/bot/v1/golden/tool-catalog.phone.json metalioElfApp.note)
```

## 1. 識別與角色

- 具體 trigger → 現況 → 期望：真機（Android release APK）上，已配對並切換到「Metalio 墨水屏」Bot 後，
  模型拿不到任何 `metalio_*` 工具（宿主只在 DEBUG 安裝，離線 LLVM 編譯包也只打進 debug APK），
  於是退回 Android/ADB 工具並向用戶索要 IP／端口。期望：Android release 構建與 DEBUG 一樣安裝 Metalio ELF
  應用宿主並打包離線編譯包，Bot 可直接連接、編譯、安裝。
- 協調者兼 contract owner、兩端 implementer、reviewer-integrator：同一代理（用戶明確要求「功能必須完整」）。
- Owning spec：`spec/device/v1/metalio-elf-app.md` §Status 與 §4；golden：`spec/bot/v1/golden/tool-catalog.phone.json`（`metalioElfApp`，只改 note）。
- 受影響端：Android `:app`（`AppBotRuntime`、`app/build.gradle.kts` 資產打包）。iOS 端**有意保持不變**（用戶指定本次只做 Android）：
  iOS 繼續只在 DEBUG 安裝宿主；契約按平台分別寫明，兩端互不依賴構建類型，Worker 端無差異。
  iOS 跟進時需同時放開 `BotRuntimeComposition` 的 attach、兩處 SDK 標頭物化、`MetalioAppWiring.swift` 與 `FirmwareBuilderPage.swift` 中的編譯引擎（頁面本身仍留 DEBUG）。Worker 端 `caller-catalog.ts`／`approval-gate.ts` 不依構建類型，不變。

## 2. 契約 delta

| 項目 | Before → After |
| --- | --- |
| 宿主安裝條件 | 僅 DEBUG → Android 所有構建（DEBUG 與 release）；iOS 仍僅 DEBUG |
| 離線編譯包 | 僅 debug APK 打包 `assets/firmware-builder.zip`（`pack<Variant>FirmwareBuilder`，609738fb9） → 所有 Android 變體；iOS 不變；包缺失時 `MetalioAppBuild` 回 `build_failed`（既有行為） |
| 工具名稱／schema／effects／caller 可見性 | 不變 |
| Xiaozhi 固件、MetaPass 固件工具與 FirmwareBuilderPage 頁面 | 不變，仍僅 DEBUG |

自檢：無新欄位、無第二種表達、無新錯誤碼；只放寬安裝條件。

## 3. 相容性與發佈

| Producer → Consumer | 說明 |
| --- | --- |
| old → new | 舊 release App 不列 Metalio 工具；Worker 端照舊對其他 caller 隱藏，無影響 |
| new → old | 工具名與 schema 與 DEBUG 已出貨的一致，Worker 已認識 |
| new → new | Android release 與 DEBUG 行為相同；iOS release 仍不列工具（已記錄的平台差異） |
| persisted old data → new／rollback | 只讀既有 `metalio:` 綁定與 pinned 憑據；回滾只會再次隱藏工具 |

- release APK 體積增加約 32 MB（離線 LLVM 編譯包）。

## 4. 分工與證據

見 PR／任務交接記錄（§3.5 格式）。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| 1 | coordinator | 用戶要求 release 構建完整支援 Metalio | iOS、Android |
| 2 | coordinator | 用戶指定只做 Android；iOS 保持 DEBUG，契約按平台分寫 | Android（iOS 記錄為有意保留） |
