# PC-20261217-bot-info-compact — Bot 信息页精简，勿扰移到设置页

## 0. 摘要

```yaml
change: PC-20261217-bot-info-compact
contracts: [P09]
status: frozen
breaking: false
version_decision: none — UI 页面布局变更，无 wire、schema 或持久化格式变化
base: 7a2aaab05
contract_revision: spec/ui/v1/pages/bot-info.md@ios/device-pages-unify
```

Protocol impact: P09; P26: none — `ProactiveSettings` 语义、宿主在场计算与 `quiet_defer` 均不变，只改 UI 展示位置；P18: none — `phone-dsh.bot.proactive-settings.v1` 的 key、格式、缺省值与“所有 Bot 共享”语义不变，只换编辑入口。

## 1. 识别与角色

- trigger → 现况 → 期望：用户评审 Bot 信息页。现况：页面同时有在场区、打扰区、左上刷新、设备区四种写法（电视显示 IP）、底部卡片式删除按钮。期望：去掉在场区与刷新；勿扰／安静时段（全局设置）移到 App 设置页；设备区统一为「发现」页的设备行；删除改为底部居中红字。
- 协调者兼 contract owner／iOS／Android implementer／reviewer：同一 agent（本任务）。
- Owning spec：`spec/ui/v1/pages/bot-info.md`；同步说明：`spec/bot/v2/README.md` §3.2、`spec/ui/v1/bot/ui-state.md` §4.12。
- 受影响端：iOS `examples/probe-app/PhoneDSHProbe/Bot/BotInfoPage.swift`、`SettingsPage.swift`；Android `android/lib/.../bot/page/info/**`、Android 设置页。

## 2. 契约 delta

| 项目 | Before → After |
| --- | --- |
| 页面区块 | 在场区（`bot.info.presence*`）→ 移除；打扰区（`bot.info.dnd`、`bot.info.quiet.*`）→ 移到「更多设置」页（`settings.dnd`、`settings.quiet`、`settings.quiet.start/end`） |
| 页头 | 左上刷新 → 移除；名称下设备状态行 → 移除 |
| 设备区 | 各类型各自写法（含 IP:端口）→ 统一设备行：图标、名称、●状态、至多一个「连接」按钮；遥控器／断开进长按菜单 |
| 删除 Bot | 卡片内左对齐红字 → 页面底部居中红字、无底色 |
| 安静时段延后 | 在场区列表 → 例行任务主行（原 Routines 条款已要求） |

自检：不新增第二种表达；不改任何持久化 key 或 schema；移除的 accessibility id 不再被任何一端使用。

## 3. 相容性与发布

| Producer → Consumer | 说明 |
| --- | --- |
| old → new / new → old | 纯 UI；两端读写同一 `ProactiveSettings`，旧版 App 在信息页改的值新版在设置页读到，反之亦然 |
| persisted old data → new／rollback | key 与格式不变；回滚后旧 App 在信息页继续编辑同一份值 |

## 4. 分工与证据

- iOS：`examples/probe-app/PhoneDSHProbe/{Bot/BotInfoPage.swift,SettingsPage.swift}`；`xcodebuild … build`。
- Android：`android/lib/src/main/kotlin/com/phonedsh/ui/bot/page/info/**`、设置页文件及对应测试；`./gradlew :lib:testDebugUnitTest :app:compileDebugKotlin`。
- 规范：`bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree`（与 base 对照，不得新增失败）。
- NOT_RUN：真机后台通知、系统通知限制。

## 5. 修订纪录

| revision | 由谁 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| 1 | 本任务 | 初版（用户评审定稿） | iOS、Android |
| 2 | 本任务 | 用户要求将勿扰与夜间安静从「我的」一级页移入「更多设置」 | iOS、Android |
