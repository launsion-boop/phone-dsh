# PC-20261215-bot-fish-settled-idle — 回合结束后头像回到 idle

## 0. 摘要

```yaml
change: PC-20261215-bot-fish-settled-idle
contracts: [P09]
status: contract frozen and implemented on both ends
breaking: false
version_decision: no schema change; §4.7 step 6 rule + vectors
base: 816645026
contract_revision: spec/ui/v1/bot/ui-state.md §4.7 + golden/ui-state-vectors.json (this commit)
```

Protocol impact: P09 — Bot UI-state fish-lifecycle projection (§4.7 step 6) changes its result.
P26: none — notifications do not read the fish state.

## 1. Trigger → 现况 → 期望

- Trigger：用户反馈「没有对话时头像还是歪的」。真机截图：回合已结束、header phase 为 idle，头像却保持
  `listening`（歪头）姿态。
- 现况：用户消息把导演基态设为 `listening`，只有 `turn/end` 事件才回到 `idle`。语音触发的回合或已结束的
  live 回合，`turn/end` 不一定进入持久事件流，于是不运行时仍返回过期的回合态；向量
  `line-suppressed-after-final` 甚至把「已结束、header idle」的头像定为 `working`。
- 期望：不运行时，回合态（thinking、streaming、speaking、listening、working、loading）一律落回 `idle`；
  头像在 idle 下保持竖直（引擎的 upright 规则）。

## 2. 契约 delta

§4.7 第 6 步：`otherwise base` → 「回合态 base → `idle`；其它 base 原样」。优先级 1–5 不变（审批、未过期
one-shot、运行、idleSleeping 照旧优先）。

向量：新增 `priority-settled-listening-to-idle`、`priority-settled-speaking-to-idle`；
`line-suppressed-after-final` 期望 `fishState`/`header.fishState` 由 `working` 改为 `idle`（它描述的正是本缺陷）。

## 3. 兼容

纯函数、不持久化、无 wire。旧版本只会继续显示过期姿态；回滚即恢复旧第 6 步与旧向量。

## 4. 实现

- iOS：`Sources/PhoneDSHBot/UI/BotUIProjection.swift` `BotFishLifecycleProjection.turnPhaseStates`。
- Android：`android/lib/.../bot/state/BotFishProjection.kt` `TURN_PHASE_STATES`。
- Checker：`spec/ui/v1/bot/tools/check_bot_ui.py` `TURN_PHASE_FISH`。
