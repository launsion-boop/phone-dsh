# PC-20261215-bot-reply-notifications — Bot 回复完成的系统通知

## 0. 摘要

```yaml
change: PC-20261215-bot-reply-notifications
contracts: [P26]
status: contract frozen; implementation in progress
breaking: false
version_decision: no schema/kind/reason/envelope change; production deliveryKinds and a new host-side candidate source
base: b2270a41b
contract_revision: spec/bot/v2/README.md §3.0 + golden/proactive.json (commit of this record)
```

Protocol impact: P26 — 主动提醒的生产装配与候选来源变化（`deliveryKinds` 生产值、turn-reply 候选）。
P18: none — `deliveryKinds` 不持久化，`phone-dsh.bot.proactive-settings.v1` 六成员不变。
P09: none — 不改页面；只读取「当前显示哪个 Bot 聊天」作为宿主前置条件。
P25: none — `proactive.considered` 照旧写入，`data` 形状不变。

## 1. Trigger → 现况 → 期望

- Trigger：用户要求「该 Bot 不在前台（另一个 Bot 在前台，或整个 App 在后台）时，回复完成必须弹通知」。
- 现况：iOS 生产 `deliveryKinds = [routine-result]`，聊天回复不产生候选；Android 生产根本没有装配
  `ProactiveEngine`，也没有系统通知 deliverer（routine-result 在 Android 上同样不弹）。
  iOS 常驻待命任务（PC-20261215-ios-continued-turn-window）让回复能在后台完成，但完成时静默。
- 期望：回复完成且用户没在看该 Bot 的聊天时，弹「XiaoZhi Bot · <Bot 名>」+ 回复开头，点击跳到该行。

## 2. 契约 delta

见 `spec/bot/v2/README.md` §3.0「回合回复候选」。要点：

| 项目 | 规则 |
| --- | --- |
| 生产 `deliveryKinds` | `[routine-result]` → `[task-done, routine-result]`，两端相同 |
| 来源 | 宿主按 Bot 的实时帧观察者；`turn/end` 且 `reason.kind == completed`；取本回合最后一条可见 `assistant/message` 文字 |
| 可见门 | App 前台 **且** 显示该 Bot 聊天 → 不产生候选、不写事件；其它情况都产生 |
| 候选 | `task-done`；`dedupeKey = task-done:reply:<sessionId>:<turn>`；`trigger = turn.end`；title `XiaoZhi Bot · <Bot 名>`；body 折叠空白；`rowId = e-<sessionId>-<seq>` |
| 判定链 | 不变：模式、DND、安静时段、保险丝（同 Bot 15 min 4 次）照常 |
| 投递 | iOS `UNUserNotificationProactiveDelivery`；Android 新增 NotificationManager deliverer + 深链路由 |

共享向量：`golden/proactive.json` `turn-reply-delivers-with-bot-title-and-row-link`（显式 Bot 标题 / 名字为空走缺省标题，
两步都带 rowId 深链）；`settings.valid.production-default.deliveryKinds` 更新。

## 2a. 修订 r2（同日，真机反馈）：来源改为回合执行器的结束结果

真机：硬件语音触发的回合「你好 → 你好，我听着呢。」正常完成并写入 `conversation.assistant_message`，但没有任何
`proactive.considered`——候选从未生成。r1 把来源挂在实时帧（聊天页动画用的流）上，它不是「回复完成」的权威信号。
r2：iOS 由 `BotDSHRemoteRuntime.collectTurn` 在 `turn/end` 时发出进程内 `BotTurnCompletion`（sessionId、turn、status、
最后可见文字与 seq），`BotRuntimeUnit` 在整个生命周期订阅它，与实时帧/UI 无关。Android 的来源本来就在执行回合的
`AppBotChatDriver` 里，语义相同。候选、可见门与判定链不变；每次跳过或判定写一行 `reply-notify` 状态日志。

## 3. 兼容

- old→new / new→old：无 wire、schema、持久化变化。旧版本读到新写的 `proactive.considered`（kind `task-done`、
  trigger `turn.end`）按既有规则处理；保险丝恢复按 kind/botId 重建，不受影响。
- 回滚：生产装配改回 `[routine-result]` 并移除 turn-reply 来源即可；已写事件无需迁移。
- `task.settled` 来源在生产中未接线，故 `task-done` 进入 `deliveryKinds` 只会让 turn-reply 候选投递。

## 4. 风险

- 安静时段（生产缺省 23:00–08:00）与 DND 会挡住回复通知；这是用户设置，有意保留。
- 保险丝：同一 Bot 15 分钟内第 5 条回复不再弹（记 `fuse`）。
- Android 通知权限（API 33+ `POST_NOTIFICATIONS`）未授予时投递失败，记 `delivery-failed`，不消耗保险丝。

## 5. 文件归属

- 契约（coordinator）：`spec/bot/v2/README.md`、`spec/bot/v2/golden/proactive.json`、本文件。
- iOS 实现：`Sources/PhoneDSHBot/Proactive/**`、`examples/probe-app/PhoneDSHProbe/Bot/**`、相关 `Tests/PhoneDSHBotTests/**`。
- Android 实现：`android/bot/src/**/proactive/**`、`android/app/src/**`。

## 6. 验证

- `python3 spec/bot/v2/tools/validate_vectors.py` → PASS（proactive decisions 18 cases / 42 steps）。
- 其余结果见实现提交的交接记录。
