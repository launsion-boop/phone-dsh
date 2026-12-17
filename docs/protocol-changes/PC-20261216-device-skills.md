# 協議變更單：設備 Bot 技能（`pdsh-device-skill/1`）

## 0. 摘要

```yaml
change: PC-20261216-device-skills
contracts: [P26, P07]
status: implemented
breaking: false
version_decision: 新增可選能力；skill 物件自帶 `version`，回應封包 `v: 1`；不新增 device.meta caps 取值
base: bac51c20f
contract_revision: spec/device/v1/device-skills.md@PC-20261216-device-skills
```

## 1. 識別與角色

- trigger → 現況 → 期望：使用者要求「硬體連上時，給對應的硬體 Bot 加技能；技能可由硬體提供，App 也內置一些；同名衝突時比版本取新的」，並寫一個讓墨水屏應用好看、顯示效果好的技能（Metalio E-INK4）。現況：Metalio Bot 只有一份靜態 `MetalioAuthoringGuide`，[metalio-elf-app.md §1](../../spec/device/v1/metalio-elf-app.md) 規定設備文字不得進入系統指令；無技能概念。期望：見 [device-skills.md](../../spec/device/v1/device-skills.md)。
- 協調者兼 contract owner、兩端 implementer、reviewer：同一 agent（單人小任務，三個角色的輸出都在本單與提交中）。
- Owning spec：`spec/device/v1/device-skills.md`、`schema/device-skill.schema.json`、`golden/device-skills.json`、`skills/*.json`（內置技能唯一權威）、`tools/device_skills_ref.py`（參考模型）。
- Producer／consumer：
  - 技能物件與渲染：Swift `Sources/PhoneDSHBot/DeviceSkills/`，Kotlin `android/bot/.../deviceskills/`（兩端都是 consumer＋renderer）。
  - `device.skills` producer：`examples/metalio-open-device/sim_server.py`（模擬器）；`--skills-dir` 時才列出並回應 `device.skills`（不帶時工具清單與舊版相同）；C++ 參考韌體 `examples/metalio-open-device/src` 未提供技能（工具不列出即「無技能」，屬合法行為）。
  - `device.skills` consumer：iOS `MetalioOpenDeviceClient`／`MetalioTransferModel`，Android `MetalioOpenDeviceClient`／`AndroidMetalioTransfer…`。

## 2. 契約 delta

| 項目 | Before → After |
| --- | --- |
| fields／limits | 新增 skill 物件（id、version、title、summary、targets、body），長度以 Unicode scalar 計，無 trim／正規化；回應 `{"v":1,"skills":[≤8]}`，回應文字 ≤ 64 KiB |
| capability／unknown | 不新增 `device.meta.caps`（封閉集合，舊手機會整份拒絕 meta）；以 `tools/list` 是否含 `device.skills` 判斷。skill 物件未知欄位忽略；回應 `v ≠ 1`（含 `1.0`、`true`）整份不用 |
| 衝突取捨 | 同 id 比 `MAJOR.MINOR.PATCH` 數值；大者勝；完全相同時內置勝 |
| persona | 在所有既有 persona 裝飾之後附加「【已加載技能】」區塊，預算 11,700 scalar（與 authoring guide 相同），放不下的技能跳過 |
| 信任 | 放寬 metalio-elf-app §1：設備技能正文可進入 persona，但只來自已注冊並 SPKI 固定的 open-device-v1 設備、有長度上限、標明「來源：設備」、不得改變工具、確認、身份 |
| 錯誤／重試 | 取技能失敗一律視為「無設備技能」，不影響連線結果，不重試 |
| 持久化 | 無（只在記憶體中按設備快取；重啟後到下次連線前只有內置技能），不新增 P18 鍵 |
| 其他 | 修正 `MetalioAuthoringGuide` 錯誤的「24–48px 字號」為上游實際支援的 25/30px |

自檢：無第二種表達（內置與設備用同一物件格式）；新欄位皆有缺省；舊訊息未收緊；沒有刪除或重用名稱。

## 3. 相容性與發佈

| Producer → Consumer | 行為 |
| --- | --- |
| 舊韌體 → 新 App | `tools/list` 無 `device.skills` → 只用內置技能 |
| 新韌體 → 舊 App | 舊 App 不呼叫 `device.skills`，`device.meta` 未變 → 無影響 |
| 新 → 新 | 依 §3 取捨，golden `resolution` 案例 |
| 原版 2.0.89 傳輸模式 | 無技能通道 → 只用內置技能 |
| 舊資料／回滾 | 無持久化資料；回滾後技能區塊消失，Bot 仍有 authoring guide |

## 4. 分工與證據

- 共享 fixtures：`spec/device/v1/golden/device-skills.json`（33 條校驗、13 條回應解析、8 條取捨、6 條渲染含預算邊界）。
- 驗收命令與結果見提交說明與交付報告。
- 剩餘風險：未在真機 Metalio 上驗證；C++ 參考韌體未實作 `device.skills`；技能快取不持久化。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| r1 | 協調者 | 初版 | iOS、Android、模擬器 |
| r2 | 協調者 | 內置 `eink-app-design` 升至 1.1.0：依真機 Metalio（v2.0.89）宿主實作補上「label 無內邊距、文字不垂直居中，置中黑底文字用 button」、七段數碼實心相連並按列寬封頂、頁腳貼底、以線分區、台曆頁模板；契約格式不變 | iOS、Android（內嵌副本重新生成） |
