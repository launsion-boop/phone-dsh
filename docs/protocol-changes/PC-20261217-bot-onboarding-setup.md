# PC-20261217-bot-onboarding-setup — 首装预置 Bot 接通 Onboarding、未配置凭证圆点跳转气泡与移除独立设备欢迎卡

## 0. 摘要

```yaml
change: PC-20261217-bot-onboarding-setup
contracts: [P09]
status: frozen
breaking: false
version_decision: none — UI 空状态与开场引导调整，无 wire、schema 或持久化键变更
base: 7a2aaab05
contract_revision: spec/ui/v1/pages/bot-chat.md@ios/device-pages-unify
```

Protocol impact: P09; P26: none — 仅更新默认主 Bot 名称常量（「小智」→「小智 Bot」）与 `BotOnboarding` 开场提示文案，不改 schema、wire、版本或持久化格式；P18: none — 不新增持久化设置键。

## 1. 识别与角色

- trigger → 现况 → 期望：用户评审首装体验。现况：新装默认主 Bot 与预置「我的设备」未触发新 Bot Onboarding，空状态独立硬编码了一张突兀的「连接你的设备」大卡片；未登录/未配 Key 时无法跑开场。期望：移除独立「连接你的设备」卡片，首装首次创建主 Bot（「小智 Bot」）与「我的设备」同样入队一次性 Onboarding，把「连接附近设备」并入现有 `show_next_steps` 开场建议卡的一项；未登录且未配模型 Key 时暂停唤醒 Onboarding，在消息流里显示一条浅灰对话提醒气泡 + 圆点线性图标跳转列表（登录账号 / 配置 API Key），配好返回后自动收起并触发开场。
- Owning spec：`spec/ui/v1/pages/bot-chat.md`。
- 受影响端：Swift `Sources/PhoneDSHBot/{Profile/BotProfile.swift,Wake/BotOnboarding.swift}`、iOS `examples/probe-app/PhoneDSHProbe/Bot/{BotChatPage.swift,BotRuntimeComposition.swift,BotRuntimeUnit.swift}`；Kotlin `android/bot/.../{profile/BotProfile.kt,wake/BotOnboarding.kt}`、Android `android/app/.../{bot/AppBotProfileStore.kt,bot/AppBotRuntime.kt,HostShell.kt}`、`android/lib/.../{bot/page/chat/BotChatPage.kt,bot/page/chat/BotCardView.kt,nav/PdshNavHost.kt}`。

## 2. 契约 delta

| 项目 | Before → After |
| --- | --- |
| 默认主 Bot 名称 | `小智` → `小智 Bot`（历史 `大肥鱼` 及未显式改名的 `小智` 读为 `小智 Bot`） |
| 首装预置 Bot Onboarding | 仅手动新建 / 设备 Bot 入队 → 首次创建的 `main` 与 `device-hub` 同样入队一次性 `onboarding` |
| 独立设备欢迎卡 | `BotDeviceWelcomeCard`（`bot.chat.welcome.device_card*`）→ 移除；由 `BotOnboarding` 提示模型在未绑定设备时把「连接附近设备」放进现有 `show_next_steps` 卡片的一项 |
| 未配置模型凭证空状态 | 底部登录横幅 + 独立设备卡 → 暂停唤醒 `onboarding`，消息流内显示浅灰提醒气泡 `bot.chat.onboarding.setup_bubble`（圆点跳转项 `bot.chat.onboarding.setup.login`、`bot.chat.onboarding.setup.apikey`），配置完成后自动收起并唤醒 `onboarding` |

## 3. 相容性与发布

- 持久化与旧数据：无新 key；`BotOnboarding` 保持 `version = 1`，已完成过开场的 Bot 不会重复触发。已有用户显式改过名的主 Bot 保持原名。
- 回滚：纯客户端与文案变更，回滚旧版无兼容问题。

## 4. 修订纪录

| revision | 由谁 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| 1 | 本任务 | 用户评审定稿（圆点功能跳转列表 + 保留现有开场建议卡样式） | iOS、Android |
