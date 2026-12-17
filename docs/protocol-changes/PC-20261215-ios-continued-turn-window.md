# PC-20261215-ios-continued-turn-window — iOS 回合进度窗（BGContinuedProcessingTask）

## 0. 摘要

```yaml
change: PC-20261215-ios-continued-turn-window
contracts: [P08]
status: implemented (not device-verified)
breaking: false
version_decision: no wire/schema change; platform whitelist entry platform.fgs-turn-notification gains its iOS baseline
base: 8b81f7b9a
contract_revision: spec/platform/whitelist.json (working tree, uncommitted)
```

Protocol impact: P08 — iOS 后台驻留路径新增首选通道；静音音频保活（ios-audio-session.md）语义不变，
退为兜底。P18: none — 不新增持久化键。P01–P06: none — 不触及 wire、WAL、桥或 host 事件。

## 1. Trigger → 现况 → 期望

- Trigger：用户要求在 iOS App 中使用 Apple 官方的连续后台任务（`BGContinuedProcessingTask`，iOS 26），
  在锁屏与灵动岛显示进度，作为上架主力的后台保活方式。
- 现况：`platform.fgs-turn-notification` 已声明「iOS 的后台回合可见性由 BGContinuedProcessing 的进度呈现
  承担」，但 baseline 为 not-applicable，仓库没有实现；后台回合只靠静音音频保活。SDK 的
  `ContinuedProcessingDrainWindow` 仅用于 20 s drain 窗口，不变。
- 期望：Probe App 在回合于前台开始时提交一个连续处理任务，覆盖整段回合；进度只按真实信号推进。

## 2. 契约 delta

| 项目 | 规则 |
| --- | --- |
| 标识符族 | `<bundle>.continued-processing.turn.*`，列入 Info.plist `BGTaskSchedulerPermittedIdentifiers`；与 drain 族分开 |
| 提交时机 | 仅当 `applicationState == .active` 且有回合（聊天或 Bot）在跑；`strategy = .fail`（不能立即运行就放弃，不排队） |
| 任务数量 | 一段连续回合只用一个任务；后台不再提交新任务（iOS 不允许）；被拒或过期后直到所有回合结束前不重试 |
| 进度 | 每 20 s 一拍；本拍有新 harness 事件或宿主状态为 `running` 才推进 1 单位；`completed = n`，`total = n + 30`（已用时长指示，不预估剩余）；无信号不推进，约 60 s 后由 iOS 过期 |
| 副标题 | 「已运行 N 分钟 · M 个事件」，均为真实计数 |
| 结束 | 最后一个回合结束 → 进度填满、`setTaskCompleted(success: true)`；若在后台，按既有路径 park 空闲宿主 |
| 过期 | 用户在系统 UI 停止或停滞过期 → 任务失败结束；若在后台，按后台进入路径 park（运行中回合被 drain/取消） |
| 驻留判定 | `executionEligible` 把运行中的窗口视同常驻保活 |
| 兜底 | 窗口未运行（iOS < 26、提交被拒、过期后）时，后台进入仍走静音音频保活/park，行为同前 |
| 启动处理器 | 只把系统任务挂到等待中的窗口，不做工具工作；无匹配窗口时立即成功完成 |

## 2a. 修订 r2（同日，用户要求）：常驻待命

用户反馈：任务可能只在 App 处于后台时到达（Bot 例程、排队投递、远端任务），仅在回合期间持有窗口会让空闲宿主一进后台就被 park。

| 项目 | r1 → r2 |
| --- | --- |
| 提交条件 | 前台 + 有回合在跑 → 前台 + 引擎在线（`host != nil && !parked`），与回合无关 |
| 结束条件 | 最后一个回合结束 → 引擎停止或 park、iOS 过期、用户在系统 UI 停止；回合边界不结束 |
| 重新提交 | 所有回合结束后 → 下次回到前台（过期/被拒后抑制，`scenePhase == .active` 解除） |
| 文案 | 执行中：「XiaoZhi Bot 正在执行任务 / 已运行 N 分钟 · M 个事件」；待命：「XiaoZhi Bot 后台待命中 / 已在线 N 分钟，可随时接收任务」（`NativeText`） |
| 进度 | 不变：宿主 `running` 或新事件才推进；宿主 backoff/failed 时停滞并由 iOS 过期 |
| 触发重同步 | 回合状态、宿主状态事件、`host` / `parked` 变化、回到前台 |

风险：Apple 将连续处理任务定位为用户发起、有明确完成点的工作；无限期待命可能在 App Store 审核或系统配额上受限，且电量开销需真机测量。被系统终止时宿主照旧 park，恢复保证仍来自 WAL。

## 2b. 修订 r3（同日，真机实验后用户选定）：固定总量进度

独立实验 App（BGCP Lab，iPhone19,4）对比 det20 / fixed 等进度写法：
- 「要继续在后台运行此任务吗？」与进度写法无关（0% 也会问），只在锁屏、任务已运行约 4–5 分钟后出现一次；点「继续」后 1 h 53 min 内不再出现，进程从未挂起（1320 次 5 s 心跳，最大间隔 6 s）。
- 未验证：首次询问一直无人应答时系统是否终止任务。

改动：`total = 100000` 固定，每拍（有真实信号时）`completed += 1`；进度条停在约 0%，不再暗示「即将完成」。其余（20 s 一拍、无信号不推进）不变。

## 2c. 修订 r4（同日，用户要求）：副标题提醒勿点「停止」

系统 UI 的「停止」按钮无法隐藏或改名，误点会结束任务并让引擎离线。副标题改为（语气放软）：执行与待命统一为「上滑收起，小智保持运行」（英文 "Swipe up to collapse, XiaoZhi keeps running"；不再显示时长）（`NativeText`，英文同义）。事件计数不再显示；进度规则不变。

## 3. 兼容

- 旧数据/旧版本：无持久化与 wire 变化；回滚 = 删除 `ContinuedTurnWindow.swift`、ChatModel 接线与 plist 一行。
- iOS 17–25：`#available(iOS 26)` 之外完全是旧路径。
- Android：`platform.fgs-turn-notification` 的 Android 端（回合 FGS 常驻通知）不变；两端都遵守「无进度信号不伪造进度」。

## 4. 已知限制与风险

- 宿主 `running` 作为存活信号：模型长时间无输出时进度仍会推进（宿主确实在跑）；宿主进入 backoff/parked/failed 时停止推进。
- 系统对连续处理任务的配额、并发上限与「电话/语音通话中断」行为未在真机验证。
- 文案按 i18n README §9 走 `NativeText(中, en)`，标题与副标题每拍按当前语言刷新；品牌名两种语言都是 XiaoZhi Bot。
- 只有回合在跑时才提交；空闲进入后台不会出现锁屏/灵动岛进度（无信号不伪造）。提交与系统启动都会写入状态日志，便于真机核对。

## 5. 验证

- `python3 spec/platform/tools/platform_check.py` → 34 条目，0 failures（repo-file 31 / not-applicable 3）
- `python3 spec/platform/tools/test_platform_check.py` → 1 failure，`test_clean_tree_passes`，HEAD 同样失败
  （`device-panel.md`、`mcp-endpoint.md` spec_ref 缺失，与本变更无关）；变异测试改用另一条 not-applicable 条目，仍有效
- `python3 spec/tools/cross_check.py` → 8/8 ok
- iOS 真机（iPhone19,4）：r2 初版每次提交都记录 `registration refused`——注册了字面通配符 `….turn.*`。改为每次提交前动态注册具体标识符后，日志：`standby task submitted` → `task launched` → 进入后台不再 park（2026-12-15T09:34Z）。
- 已知同类风险（未修，另立）：SDK `ContinuedProcessingDrainWindow` 同样注册字面通配符，真机上很可能一直被拒并回退 `beginBackgroundTask`。
- 未验证：90 分钟过夜运行、来电/语音通话打断、锁屏与灵动岛呈现。
