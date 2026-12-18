<!-- SPDX-License-Identifier: MIT -->

# BotChatPage / Bot 卡片页面（target）

契约：P09、P27。上游：dsh-bot `bf4075b0a2e8092b04b726c59a7b085d5a37e6f6` 的 `FEISHU-CARD-SYSTEM.md`、`CARD-UX-AUDIT.md`、`displayContract.js`、`cardPayloads.cjs`、卡片组件、Transcript、Composer、ActivityLine 和 FishDirector。目标实现路径：`examples/probe-app/PhoneDSHProbe/Bot/**`；当前不声明已有页面或运行时证据。

## 1. 页面与 session

- 首屏为单栏主 Bot 对话。顶栏采用 Grok 式：左侧是 44pt 圆形「打开 Bot 列表」入口（`bot.drawer.open`，与 DSH 页左上角会话抽屉按钮同款样式/位置，见 `bot-drawer.md`）；屏幕水平居中的头像胶囊（32pt 实时小智头像 + 17pt semibold Bot 名，不带任何角标、圆点或小图标；头像不加底色圆盘，在 32pt 框内上移 5.3pt，让半身像可见外框的中心落在胶囊中线上；左、上、下边距同为 6pt），点按打开 `BotInfoPage`（id `bot.info.open`）；右侧是与 DSH 页共享的 92×44「连接设备 + …」胶囊（`bot.connect-device`、`bot.header.menu`），连接设备打开与 DSH 页相同的 `NativeDeviceConnectionPage`。Bot 设置入口只在「…」菜单内：菜单顶部是不可点的「跟进中 N · 需要你处理 M」说明行，下面是 Bot 信息与设置、记忆、例行任务、审批记录；Bot 页的「…」不显示运行中圆点。名字过长按尾部截断，不能与右侧胶囊重叠。主 Bot 的头像胶囊与空状态头像带皇冠；头部、空状态和侧边栏行共享同一 `reaction:`。整屏只有头部这一个运行中的头像，composer 上方不再放头像或状态行。
- 头部状态生命周期（`BotHeaderPresence`）：头像的状态、动效档和下方状态行由同一个值决定，一起变化。按优先级：⓪ problem——刚发生的失败（实时更新失败、历史加载失败、动作失败、附件未附加，或页面打开期间新到的 host error notice）在状态行显示这一句，用安静的危险色（不扫光、不呼吸），多段用「；」连接、单行尾部省略；约 6s 后自动淡出，失败持续（如实时更新反复失败）则一直显示到恢复后 6s，下一次发送立即清除；头像保持自身 lifecycle（失败已由 FishDirector 播放 sad），动效档 `.standard`；① working——回合运行中（与状态行同一显示条件，从点发送起），状态行显示本回合活动，头像用 App 端 `.lively` 动效档（30fps 上限）并按活动类别选 `BotFishWorkStyle`；host 还没给事件时头像若仍是 idle/sleeping/standby/waking/done 则显示 thinking；回合内有待审批时头像为 alerting、状态行固定「等你确认」。② waitingForYou——没有回合在跑但仍有待审批：状态行静止显示「等你确认」（多项为「N 项等你确认」），头像 alerting、`.standard` 动效。③ idle——不显示状态行，头像按原生命周期、`.standard` 动效。未回答的提问/下一步卡片不占用头部（卡片本身已在消息流里）。等你确认类的状态行不做高光和呼吸，只有 Bot 在做事时才有。名字右侧不再显示红色「!」、三点或铅笔，胶囊不显示提示圆点；不新增点击目标，整颗胶囊仍打开 Bot 信息。
- 大肥鱼头像是 dsh-bot 分层渲染器的 SwiftUI/Canvas 移植，由当前 Bot 的真实运行时事件驱动（`BotFishLifecycle` 全部状态，见 §4）；不是按状态切整张静态 PNG。素材授权已明确；使用 `public/assets/fish` 同构的 512×512 RGBA PNG/JSON，`bot/fish` 渲染器在 Swift 中执行模型、弹簧、表情 sprite 与装饰，不运行 JavaScript。主 Bot 的皇冠身份由真实 principal 决定，不能按名称伪造。`FishAction` 工具调用只生成该 Bot 的一次性 `BotFishReaction`，叠加在 lifecycle 之上；它不出现在过程行或回合工具列表。agent-comm 行的小头像使用对方 Bot 的外观，对方是主 Bot 时带皇冠。
- 空状态在消息区可用高度内垂直、水平居中：96pt 实时大肥鱼（可戳）、标题「嗨，我是 {name}」15/22 semibold、正文 13/18 次要色居中，间距 12。id `bot.chat.empty`。
- 首装预置 Bot 开场与未配置凭证提醒气泡（PC-20261217-bot-onboarding-setup）：
  - 首次安装初始化默认主 Bot（`main`，默认名「小智 Bot」）与预置 `device-hub`（「我的设备」）Bot 时，同样入队一次性 `onboarding` 延迟开场项（仅首次创建触发，不打扰已有老用户）；
  - 移除原先硬编码在空状态里的独立「连接你的设备」卡片（不再显示 `bot.chat.welcome.device_card*`）；改为在 `BotOnboarding` 开场提示中要求主 Bot 与设备管家在尚未绑定硬件设备时，把「连接附近设备」（选项值「帮我扫描附近可以连接的设备」）作为 `show_next_steps` 开场建议卡片的其中一项（现有建议卡片样式保持不变），点选后直接触发 `DiscoverDevices` 输出原生 `device_connect` 卡片；顶栏右侧共享设备按钮（`bot.connect-device`）仍可随时一键打开「发现 → 设备」面板；
  - 当 Bot 处于空对话态且当前无可用模型凭证（未登录 Tono 账号且未填写模型 API Key）时，宿主暂停唤醒 `onboarding`（保持 pending，不发送注定失败的开场回合），在消息流内渲染一条浅灰圆角对话提醒气泡（id `bot.chat.onboarding.setup_bubble`），内含线性图标圆点功能跳转列表：「登录账号」（id `bot.chat.onboarding.setup.login`，打开 Tono 账号登录页）与「配置 API Key」（id `bot.chat.onboarding.setup.apikey`，打开模型服务设置页），不额外在底部叠加重复登录横幅；完成登录或填完密钥返回聊天页后，提醒气泡自动收起并立即自动唤醒排队中的 `onboarding` 开场回合。
- 对话式设备连接卡（`cardType: "device_connect"`）：由 `DiscoverDevices` 宿主工具触发并在消息流内渲染（遵守同一 86% 内容宽度与紧凑表面规格），同卡展示真实活跃连接的「已连接设备」（带 `online` 在线圆点；已绑定设备提供「去对话」切至对应设备 Bot）与「附近新发现设备」（提供「连接」按钮，按 `connectRoute` 直达对应原生配网/连接页）；始终提供客户端本地「重新扫描」入口（不消耗模型回合，扫描结果以 append-only `device_connect.refresh` 事件落盘并就地更新卡片）；无新发现设备或缺少蓝牙扫描权限时在卡内展示精简排查项（含 `permission_required` 权限引导、开蓝牙 / 同 Wi-Fi / 「手动输入 IP」入口），不显示冗余解释副标题。伴随的 `fallbackText` 兜底文本仅在卡片实际渲染时于 UI 层隐藏，确保回滚旧版不出现空白回合。
- 引擎未就緒不是等待畫面：頁面直接顯示階段 A 已持久化的 roster、主對話 rows 與 held inbox 內容（含 device-task-result、connectorUpdate），不顯示「Bot 運行時還沒有準備好／請先啟動引擎」等待文案；引擎由編排者靜默啟動時不寫 Booting 或任何啟動狀態行。詳細 seam 規則見 [ui-state.md §1.1](../bot/ui-state.md)。
- 每个 Bot 只有一条连续主对话；无新建对话、对话列表、回滚和删除单条。向上滚动调用 `history(before:)`。
- 用户消息可带附件：输入框左侧「+」选择照片或文件，生成 chip；发送时先写入该 Bot 的 DSH 工作区，用户行在正文气泡内显示附件卡片（名字、大小、类型）。附件是消息内容的一部分，不是新会话或新页面。
- 运行中 composer 可用，消息走 steering；用户消息优先于 Task 并发。停止就地取消当前回合，丢弃迟到输出。
- 后台 routine/Task 只投影卡片，不暴露过程 session。隐藏回合不显示用户行和模型散文。
- 待审批不在 composer 上方重复提示；审批操作只在消息流里的审批卡片内完成，头部 alerting 与侧边栏「N 项待审批」状态保留。长按消息提供复制、查看来源、分享（系统分享面板，内容为该消息的纯文本）；最近一条 Agent 回答在没有回合进行时另有「重新生成」：把它前面那条用户消息原样作为一条新的普通 `chat` 消息重发（与「重试」同一路径，不新增 wire 字段）。桌面 hover 不搬到手机。PC-20261215-bot-message-actions，Android 先行。
- 现有 DSH 多 session 工作台保持独立，不重构成 Bot 主对话。

### 2026-11-14 银灰单行活动进展补充

用户确认的顶部补充覆盖原文字呼吸/sweep的冲突描述；头像胶囊、两侧入口及真实
`BotHeaderPresence` / `BotActivityLineState` 数据和时序保持原行为。
头像下方仍只有一条被动活动消息：13/18 单行、居中、长文本尾部省略、不可点击，
不添加底色卡片、耗时第二行、展开按钮、阶段列表或模拟百分比。
顶间距从 4pt 缩为 0pt，使活动消息更贴近头像；保留现有正文预留区与渐隐遮挡保护，
状态切换不能推移正文或覆盖可读消息。

正常活动采用组件私有银灰色配对（浅色约 #69717C、深色约 #B8BEC7），不用绿色；
文字扫光保留始终可读的底字，亮银高光局部经过，不能让整行周期性消失。
文字左侧固定约 5pt 的银灰亮点，间距约 7–8pt，不随长文本压扁；此亮点属于
活动行而不是头像胶囊的徽标。活动中可有轻量亮点呼吸与约 2s 的重复扫光，
文案变化用约 0.2–0.3s 的短距离滑入/淡入，不能靠虚构文案变化模拟进展。
等待确认、失败、页面不活跃以及系统减少动态时，停下重复动画；减少动态/不活跃
也取消切换位移动效。失败可保留现有危险语义色，正常与成功不使用绿色。
移出页面后不保留无意义的无限动画工作；VoiceOver/TalkBack只朗读一次真实消息，
亮点和扫光副本不单独朗读。iOS 与 Android 同步实现，不新增外部或持久化字段。

## 2. 手机尺寸换算

结构、内容模型、空状态、超限处理和交互照 DSH Bot；视觉值只取 phoneDSH `tokens.json`，不复制桌面 CSS 色值或新增第二套 token；卡片表面本轮明确收紧为 16pt 圆角与 12pt 内距。用户最新明确要求：所有消息卡片必须比此前紧凑，不能呈现为全宽大窗口。卡片标题最多 2 行、摘要最多 2 行；超过时显示「展开」，展开后完整显示，不得用无上限的长文本撑开卡片。

| DSH Bot 桌面语义 | phoneDSH 手机规则 |
| --- | --- |
| 卡片宽 `min(100%,560px,100%-82px)` | 与同一 assistant 回复气泡共享唯一 `BotContentWidth`：列宽的 86%，左对齐；卡片宽度不得超过该回复气泡，内容较窄时按内容宽度、不强行撑满；同一左右 `HomeSpec.contentInset`，不额外增加 16pt 外边距，不使用全屏/居中模态窗口 |
| 产出卡 r22 | `radius.bubble`（24） |
| 工作卡 r18 | 卡片表面 r16（本轮从 `radius.listCard` 18 收紧） |
| 行内提示 r14 | `radius.card`（12） |
| 卡片内距 16、密集 14 | 卡片表面统一 12pt 内距；外边距只能来自共享回复列，不重复扣除 |
| 标题 15/500 | 卡片标题 15/22 semibold，不使用更大的页面标题 |
| 正文 14/20 | 卡片正文和列表行 14/20；主要回答正文仍用 `typography.body` |
| 密集/辅助 13、备注 12 | eyebrow / meta 12/18，仍取 `typography.caption` 层级 |
| 主、次、文字三按钮层级 | `colors.primaryButton` + `colors.primaryButtonInk`、`colors.sessionSelector` + `colors.sessionPrimary`、透明底 + `colors.sessionSecondary`；触控目标至少 44pt，主要操作按手机视觉动线置于上方 |
| 交互卡片结算 | question/steps/approval/带发送按钮的 checklist 在用户操作被接受、宿主写回 answered/已决定、发送勾选结果或之后出现下一条用户消息时，收起为一行 `BotCardGlyph` + `botCardRow(weight: .medium)` + `botCardMeta()` 的灰色摘要，不显示按钮；`.pending`/发送中保留 loading，`.failed` 保留完整卡片；动画 0.25s easeInOut，reduce motion 关闭 |
| 成功/进行中/警告/失败/失效 | `colors.sessionSuccess` / `colors.sessionAccent` / `colors.sessionWarning` / `colors.sessionDanger` / `colors.sessionTertiary`；每卡最多两个语义色 |
| 描边和表面 | `colors.sessionBorderL1/L2`、`colors.surface` / `colors.sessionSelector`；浅色和深色必须使用同一角色 |

桌面 32px 按钮、28px 密集行、40px 选项行在手机上统一提升到至少 44pt 的可点击区域；视觉图标可以更小，但命中区域不得缩小。question/steps 的选项视觉行高为 44 而非 52，行间 4，选项默认透明，不为每项再套一层厚底卡；recommended 才使用轻 tint、细边和推荐徽标。关闭图形可以紧凑，但命中区仍为 44。

document 卡只显示一个用户可读的类型名（文档、Markdown、PDF、表格、代码或文件库），不得拼成「文档 · Document」这类中英重复；标题与文件名保持真实值。所有卡片高度由实际内容决定，不设置大面积固定高度或用空白撑开。标题最多 2 行、摘要最多 2 行，超过时提供「展开/收起」；超过 4 个步骤/条目默认折叠，长文档在卡片内局部展开；预览是用户主动打开后的独立行为，不能在 transcript 中直接弹出大窗口。notice（error/denied）不进入 Bot 消息流：失败只在头部状态行显示（见头部状态生命周期 problem），拒绝已由审批卡收起行「已拒绝」表达；Task/routine、审批、progress、checklist、link、attachment、document 与 question/steps 都受同一 86% Bot 内容宽度约束。

会话纪元切换时追加一条 info notice（单个紧凑行）：说明被抹除的内容已从旧会话日志移除、对话已接续到新会话。`tone` 只是视觉提示，不是可见性开关：error/denial 用危险色，info 用中性色，任何非空 notice 文本都必须渲染；不得因 `tone=info` 把接续 notice 丢弃。notice 不得包含被抹除的文本或旧 session id；旧纪元中未命中的行仍按时间与新纪元拼接显示，墓碑行不显示。

### 2026-11-14 用户确认的卡片展示修订

本节覆盖上文冲突的旧视觉约束；不改变顶部头像/活动行，顶部新方案另行评审。
以 `docs/previews/bot-cards-compare.html` 第 07 版为视觉参考，不使用 Tono 设计规范。
选择/建议使用蓝色、文档紫色、任务绿色、授权琥珀色，保留深浅色与减少动态支持；
图标固定等比，不因文本和窄屏挤压。现有 86% 最大内容宽度、44pt 命中区和结算语义保留。
question/steps 的「建议」标签统一放右侧箭头前；steps 仅显示简短动作选项，省略
prompt/help/description 的重复解释；question 的真实问题/帮助与拒绝选项仍保留。
生成端遵守 cards.md §2 的非动作过滤，不能仅在 UI 藏掉已分配 ID 的选项。

PDF、Markdown、HTML、TXT 等可预览文档统一使用标题、真实摘要、默认可见的有限正文/
目录预览及底部文件名/格式入口；点击整卡走既有预览动作。没有提取结果时显示真实
「暂无内容预览」占位，不能生成假正文/目录；文件访问边界、MIME/路径校验、打开能力
与失败反馈保持原实现。不新增 wire 字段，不承诺新增格式解析器已存在。

审批按钮顺序为「允许一次」「始终允许」「拒绝」，只有「始终允许」为高亮。
`decision` 仍为 once/always/deny 的原枚举，不扩大授权范围：`alwaysScope=until`
说明对同一既有授权范围持续有效；`session` 明示仅本次对话有效（按钮可统一文案，
回执仍逐字区分本次对话）；其余值（`none`、缺省或未识别值）统一按一次性审批渲染，不显示「始终允许」（不留一个永远点不了的灰按钮），按钮顺序为「拒绝」（左侧中性次按钮）「允许」（右侧主强调色按钮），
并说明每次都会先问，不绕过宿主限制。注：对所有一次性审批卡（包括高风险/破坏性操作或未能验证站点来源的浏览器操作）统一高亮右侧主按钮「允许」，是刻意采用的交互决策，旨在保持确认卡片主次操作视觉一致与单步清晰度，同时严格禁止持久化或会话级持续授权。

当宿主的效果带 `actionClass` 时，「始终允许」只覆盖这个动作类，卡片在按钮下方显示
「「总是允许」只覆盖同类操作：<类名>」（id `bot.approval.class-scope`；`exec:delete` →
「删除文件或目录」，`exec:git-reset` →「丢弃 Git 未提交改动」）。没有类的效果沿用旧文案；
`exec:unknown` 不带类，卡片退回 `none`，只给一次性许可。同一轮已经排队的同类审批在按下
「始终允许」后由宿主自动按 `allowOnce` 结束，不重复弹卡。

## 3. 卡片清单

P0 第一版必须实现：question、steps（含 recommended）、task、attachment、document、progress（cardKey 就地更新）、checklist、link、approval、automation routine 运行卡、agent-comm（Bot 间通讯）行、error/denial/info notice（解析与 fail-closed 规则保留；denial 不进入 Bot 消息流；**回合失败的 error notice 留在消息流里**，按下文「失败回合行」渲染，同时仍在头部状态行短暂提示；会话纪元 info notice 仍按下文规则渲染。PC-20261215-bot-failed-turn-inline-retry，Android 先行）。

失败回合行（id `bot.turn.failed`）：回合以失败结束（`turn/end` 的 `reason.kind` 不是 completed/aborted）时，在该回合用户消息下方显示一行——危险色图标 + 「回复失败」13pt medium + 「 · 原因」13pt 次要色（单行尾部省略，点按展开全文）+ 行尾「重试」次要按钮（`bot.turn.failed.retry`，点击区 ≥ iOS 44pt / Android 48dp）。「重试」把该回合的用户消息原样作为一条新的普通 `chat` 消息重发（与输入框发送走同一路径，不新增 wire 字段），发出后该行收起为「已重试」；只有最近一个失败回合显示「重试」，之后若已有更新的用户消息，较早的失败行只保留文字。失败行出现时朗读「回复失败」与原因。401 类提示（「API Key 无效或已被覆盖…」）显示为原因的一部分，并在「重试」旁提供「去设置」。

P1 仅登记为 target：table、callout、info、payload、library。第一版不渲染、不注册工具、不进 persona。canvas、product、gift 不实现。

agent-comm 行与 `bot-drawer.md` §5 及 `spec/bot/v1/README.md` §1.1 使用同一行语义：发送方 `outbound`/`inbound`、目标 `incoming`/`reply` 都显示为一行，小头像使用对方 Bot 的外观（对方是主 Bot 时带皇冠），并共享同一 `reaction:`；失败方向显示错误，不伪造成功。它不进入过程行或回合工具列表。

question/steps 选项为整行可点并支持 recommended，提交时只使用宿主写入卡片的 `optionID`；**没有“其他”选项、卡内输入框或自定义答案提交控件**。仅 question 支持关闭：关闭写 durable `card.dismissed`，不产生模型可见回合，宿主在下一次用户回合开头以 held 项告知模型视为不回答；关闭动作被接受后卡片收起为一行「已关闭」，动作失败则保留完整卡片可重试。steps 不提供关闭按钮，`cardDismiss` 对 steps 返回 rejected。用户需要自由回答时直接在 composer 输入，作为普通 `chat` 消息，而不是 `cardAnswer.customText`。审批为拒绝/允许一次/总是允许三选项加 alwaysScope（`alwaysScope=session` 时按钮与回执显示「本次对话都允许」，`until` 时显示「总是允许」），拒绝使用中性文字按钮，禁止把否定语义染红；决定后的卡片回执必须与用户按下的按钮一一对应（「已允许一次」/「本次对话都允许」/「已总是允许」），不能把会话授权显示成一次性允许。checklist 本地勾选和回传行为沿上游；link 仅打开 HTTP/HTTPS 且经系统安全外部打开策略。

需要交互的四类卡片——question、steps、approval、带「把勾选结果发给 Bot」的 checklist——在以下任一情况发生后，从完整卡片收起为一行灰色摘要（id `bot.card.settled`：无卡片底、无描边、无按钮；12pt 语义色图标 + 13pt medium 次要色主文字 + 「 · 说明」13pt 三级色，单行尾部省略，最小高 28、左右 4）：用户操作被接受；宿主写回 answered、superseded 或已决定；发送勾选结果被接受；**checklist** 位于最后一条用户文字之前且用户未操作（被下一条消息略过）——question/steps 不再使用这条本地规则，其过期只由宿主的 durable `status:"superseded"` 决定。动作进行中（`.pending`，沿用现有 loading，选项行显示 spinner + 「正在送出…」，并立即插入 `local-<nonce>` 选择回显）和动作失败（`.failed`）保持完整卡片；失败后可重试，回显回滚。收起使用 0.25s easeInOut 动画，reduce motion 时不做动画。文案逐字为：question/steps 已选择「已选择：<选项 label>」，拿不到 label 时「已送出」，说明用卡片的问题或 prompt，steps 没有 prompt 时说明「建议下一步」；question/steps 被更新的提问卡取代「已过期，用最新那张」，说明同上；被本地或 durable 关闭「已关闭」；planner 拒绝（`card_expired`/`already_answered`/`answer_in_flight`/`card_dismissed`/`unknown_card`/`unknown_option`）在卡片上显示对应人话（「这张卡片已经过期，用最新那张」「已经选过了」「正在送出，稍等」「这张卡片已经关闭」「这张卡片已失效」），不写入 `runtimeNotice`；approval 保持已决定行；不再有「发消息自动拒绝」的收起态，待决定审批保持完整卡片；checklist 已发送「已发送勾选结果」、说明「<标题> · 已完成 x/y」，被略过「已略过」、说明相同。收起动画结束后若卡片收起集合变化，消息流再滚到底一次，避免内容变短后底部留白。

审批仍待决定时用户发送下一条消息**不自动拒绝**：待决定审批保持 `pending`，仍计入 `pendingApprovalCount` / `needsAttentionCount`，直到用户显式点选、宿主记录 durable 过期或被新事件取代；聊天发送与审批决定互不阻塞，连续发送仍可用。旧「发送即拒绝」路径与「已略过，视为拒绝」文案退役（PC-20261116-bot-approval-not-auto-denied）；卡片是否收起仍统一由 `BotChatModel.settlement(for:)` 判断，`mutedCardIDs` 只覆盖 checklist。

所有卡片先验证 `body.type`、`cardType` 和必需数据。未登记或数据不足时不渲染，不用空白卡或猜测默认值补齐。

Task 卡在标题下显示独立验证结论（`body.verification`，P26 §2.8）：`verdict=passed` 显示「验证通过」success，`failed` 显示「验证未通过」danger，`uncertain` 显示「验证不确定」warning；摘要最多 3 行，另显示依据的 `record://` 条数。验证行是已有 Task 卡的附加行，不新增卡片类型，也不把 Task 状态和验证结论合并成一个标签；没有 `verification` 时保持原样。accessibility id 为 `bot.task.verification`。

## 4. 最新基线的表现与接线

**iOS 当前活动区域**以 [activity-evidence](../bot/ios/activity-evidence.md) 和
[activity-ui-v2](../../../../docs/protocol-changes/PC-20261116-bot-activity-legibility-motion.md)
为准：底部不可点击气泡、16pt 可缩放文字、正常 38pt 固定活动槽、轻量文字过渡；等待／回复
只画三个点。下面旧的居中 `bot.activity.line`、13/18 与轮换条款为历史实现，不再描述当前
iOS 聊天页。Android 不在本次改动范围。

- Bot 色彩：用户气泡和推荐卡表面使用真实 Bot 色彩，但必须满足 phoneDSH 深浅色与对比度 token；不能把桌面任意色值直接用于正文或背景。推荐色不能掩盖文字层级或失败语义。
- 状态行：头部头像胶囊正下方、水平居中只保留一条运行指示（id `bot.activity.line`），不带头像（动效由上方头部大肥鱼承担）；13/18 medium 次要色单行，左右各留 24pt，过长尾部省略，带从左到右的柔和高光（1.6s），文字不变时在 70%–100% 不透明度之间 1.4s 往返呼吸。状态行叠在消息流顶部、不占布局：下方垫一层页面底色到透明的渐变，消息流内容顶部常驻多留 14pt，所以状态行出现或消失时消息不移动。从点「发送」后（本地用户行已追加、host 尚未开始这一轮）起显示；这一轮开始（`runningTurnID` 被设置或 live 被创建）、发送失败、或附件导入后没有内容而移除本地行时结束等待，120s 内没有开始任何回合则自动隐藏；回合运行中（`runningTurnID != nil` 或 live 尚未结束且未被压住）持续显示，正文流式输出和待审批都不隐藏；用户停止或收到最终回复后状态行立即隐藏并一直压到 `turn/end`，已流出的文字保留到 durable 行接管，不随状态行一起清除，下一次发送或新回合开始时重新显示；整行不拦截触摸。文字按工具类别生成：`BotActivityPhrases` 把 Bot 可调用的 DSH 内置工具和 `mcp__phone__*` 工具映射到 `BotActivity.category`（thinking/reading/searching/browsing/running/writing/memory/messaging/reviewing/waiting/replying/generic）和一句中文动作短语，能带目标时只附人能读懂的目标（文件名、搜索词、网站域名、任务标题、Bot 名字、例行任务标题、设备显示名；沿用现有 target 42 字规则），格式为「 · 目标」；内部 ID（job/agent/task/routine/device/request 等）、安卓包名/权限和审批 `action` 不进入目标，没有人类可读值就不加目标；工具参数里有 `description`/`summary`/`label` 时优先显示模型写的这句——去首尾空白和句末标点，超过 20 个字符截断加「…」，类别仍按工具名判断。最后一个 `tool/call` 已有对应 `tool/result`、且之后没有新工具或流式输出时，类别为 reviewing、显示「看看结果」类短语（可带该工具目标），不再卡在上一条；`step/start` 后尚未出现新工具时回到 thinking；未知工具显示 generic 的「处理中」，不显示原始工具名；原始工具名只保留在 accessibility identifier，不进入可见文案；隐藏工具（`FishAction`）不产生状态行。待审批时类别固定为 waiting、文字固定「等你确认」且不轮换；正文正在流出（`pendingDelta`、`streamingText` 或尚未提交的 live buffer 非空）时类别为 replying，通用短语池为「正在回复…」「组织语言…」「写回复中…」，已提交成段的文字不算；waiting/replying 优先于工厂给出的活动，工厂没有活动时（刚发送、host 还没给事件）回退 thinking。子样式按类别选择 `BotFishWorkStyle`：reading、memory → `reading`；searching、browsing → `searching`；running → `running`；writing → `writing`；thinking、reviewing、messaging、waiting、replying、generic → `generic`；它只在 `.lively` 且 lifecycle 为 working 时生效，不是新的 lifecycle 状态。每条活动至少显示 800ms，期间到来的新活动只保留最新一条（latest-wins），到时再切换；只有 thinking/reviewing/generic/replying 且没有模型 description 时才按 2.4s 轮换该类别的通用短语（waiting 固定一句不轮换），每次进入新活动随机起点；具体工具短语和模型 description 不轮换。同一活动持续超过 60s，在末尾追加「 · N 分钟」，按分钟刷新。文字变化时旧文字上移 8pt 淡出、新文字从下方 8pt 上移淡入，同时带 2pt 模糊过渡，使用 spring(response 0.42, damping 0.9)，新旧文字在同一居中框内，宽度变化不左右跳；整行出现/消失为淡入淡出加 6pt 上下位移，0.25s；reduce motion 时以上动画全部关闭。状态来自当前 turn 的实时事件与 `BotRuntimePresentationFactory`/`BotFishDirector`；子样式只映射活动类别，不另写 lifecycle 状态映射，也不生成消息行。
- 「需要登录」提示：当前选中的模型服务是 Tono 云端（`https://pdsh.tonoai.cn`），Tono 账号已退出、且这个服务没有保存密钥时，消息流与活动气泡带之间显示一张提示卡（id `bot.signin.banner`）：标题按账号状态为「还没登录 Tono 账号，消息发不出去」「Tono 账号已退出，消息暂时发不出去」（会话被服务端结束）或「Tono 账号需要重新验证，消息暂时发不出去」（满 180 天），右侧「去登录」（id `bot.signin.open`）以 sheet 打开 Tono 账号页。登录成功、保存了密钥或换成别的模型服务后提示立即消失；账号状态未知时（启动时）不显示。已登录但续期失败只能在发请求时得知，不在这里提示。这时按发送不会把消息交给 Bot：草稿和附件原样保留，键盘收起，直接以同一个 sheet 打开 Tono 账号页；sheet 底部有「不想登录？用自己的模型服务和密钥」（id `signin.own-key`），在 sheet 内打开模型服务设置，用户可以不登录、改用自己的服务和密钥（[tono-account.md §4](../../../v1/tono-account.md)），所选服务的主机在引擎以它启动时自动进入网关白名单，不需要手动添加。关闭 sheet 时如果已经登录且不再需要登录，保留的草稿自动发出一次，不用再按一次发送；换成自己的服务要等引擎重启后才生效，所以这时草稿留在输入框，不自动发送。DSH 标签页（本机引擎）用同一条规则和同一个 sheet：发送被同样拦下，空白页在这种情况下显示「还差一步：登录 Tono 账号」、主按钮「去登录」（id `chat.empty.signin`）和次按钮「用自己的密钥」（id `chat.empty.own-key`，打开模型服务设置）；其它需要配置的情况仍是「还差一步:配好模型服务」。判断用发送那一刻本地保存的账号记录与当前模型服务，和提示卡同一条规则。已登录但续期失败的回合仍照常发出，失败时显示回合失败的消息行（文案见 [projection.md §4.8](../../../bot/v1/projection.md)）。
- 小智固件进度条（仅 DEBUG，仅绑定 `xiaozhi:` 键的设备 Bot）：消息流与活动气泡带之间的一张进度卡（id `bot.xiaozhi.progress`），显示手机上的编译进度和小智下载/安装固件的进度，规则见 [xiaozhi-firmware.md §9](../../../device/v1/xiaozhi-firmware.md)；没有进行中或刚结束的编译/刷入时不占位；其他 Bot 的页面不变。它不是工具行，也不是状态行。
- Bot 消息流只显示用户消息、Agent 文字回答、卡片与审批行、agent-comm 行；空白或只有换行的回复片段不渲染气泡（避免开头一闪的空气泡）；不显示工具行、思考行或回合过程行，运行进度只通过 `bot.activity.line` 表达，回合结束后也不保留可展开的过程行。回到最新（id `bot.scroll.latest`）：用户把消息流向上滚离底部超过约一屏时，输入区右上方出现一个圆形「↓」按钮（`PdshIconButton` filled，点击区 ≥ iOS 44pt / Android 48dp，朗读「回到最新」）；点击平滑滚到最新（减少动态时直接跳转）；回到底部附近后自动隐藏；离开底部期间有新消息到达时按钮带一个小圆点。输入区（composerDock）高度变化时消息流滚到最新，状态行出现或消失不触发滚动；发送后等本地回显布局完成、经同一个合并滚动入口再滚一次，卡片收起为灰色摘要后的补滚也走该入口，保证最新内容不被输入框挤到下面；用户已离开尾部时以上自动滚动不抢回位置。
- 输入区：Grok 式白色胶囊，最小高 52、圆角 26、细描边 + 浮动阴影；左右内边距各 8，左侧 36pt 圆形「+」、中间输入框、右侧 36pt 圆形发送/停止，三者在单行时垂直居中，多行增长时「+」与按钮贴底 8pt。占位「向 {name} 提问」始终单行，超出宽度时尾部省略（Bot 名过长不换行）；输入的文字多行增长上限约 5 行。右侧按钮按状态切换但发送 id 不变：
  - 空闲且有文字 → 黑底白色 `arrow.up` 发送（id `bot.composer.send`）；空闲无文字 → 同一位置置灰禁用；
  - 运行中且输入为空 → 停止（id `bot.composer.stop`）；
  - 运行中且有文字 → 发送，文字并入当前回合（id `bot.composer.send`，accessibilityLabel「发送并 steering」）；不会排队。
  - 输入胶囊下方不显示回合、排队或停止说明文字；按钮行为和 accessibilityLabel 不变。
  TextField 文本与按钮中心对齐；多行 TextField 的回车只换行，不直接发送。**没有麦克风、语音模式或语音入口。**
- 附件：胶囊左侧 36pt「+」（id `bot.composer.attach`）打开「照片」（`PhotosPicker`，多选）与「文件」（`fileImporter`，`.data`，多选）。选中后在胶囊上方显示横向 chip（类型图标 + 文件名 + 大小/类型 + 移除 ×，id `bot.composer.attachment.<index>`）；每条最多 10 个、单个 ≤ 25 MiB，超限当场提示且不加入。有附件时无文字也可发送；运行中（steering）同样可带附件。发送时先经 `BotAttachmentImporting` 写入该 Bot 的 DSH 工作区，失败的逐个提示「附件「名」未附加：原因」（显示在头部状态行），不阻止其余附件和文字。用户行在正文下方显示附件卡片（名字、大小、类型），复用同一紧凑卡片语言。输入框上方不再显示 runtimeNotice 红字提示，失败统一走头部状态行；steering 提示保持原功能并与胶囊样式协调。
- 简洁回复：persona 与 runtime context 必须保留最新简洁回复预算和明确 next-step 文案，不允许为了显示卡片强凑选项；卡片是否提供由 Agent 根据真实下一步价值决定。
- 头像状态：`turn_started → thinking`、`model.delta → speaking/thinking`、工具调用 → working、审批/Watchdog → alerting、成功 → celebrate、失败/拒绝 → sad、turn_end → idle 的优先级、one-shot TTL 和去重沿最新 FishDirector。待审批时 UI 覆盖为 alerting；空闲 60s 进入 sleeping，用户任何输入、发送或点按页面唤醒。状态只来自当前 Bot 的真实事件，不能由 UI 自报或虚构。头部大肥鱼在回合运行中额外使用 App 端 `.lively` 动作档：thinking 头部约 ±6° 慢摆、眼睛上望来回看，三个点按约 0.12s 错开依次上下跳动；working 为点头 + 身体约 ±5.5–7° 左右摆 + 周期性压缩回弹，并可按 App 端 `BotFishWorkStyle` 选择 `generic` / `reading` / `searching` / `running` / `writing`——它只是渲染子样式，不是新的 lifecycle 状态，不进入 `spec/bot/v1/fish-director.schema.json`；streaming/speaking 有嘴型动作和约 ±10° 头部摆动；celebrate/done 为约 1.2s 的开心小跳。所有状态按 3–5s 周期眨眼（0.26s），状态切换用约 320ms 稳定的弹簧过渡；reduce motion、低电量模式、`botFishPaused` 或不可见时仍冻结为单帧。
- 头像资产采用 `BotFish/` 的分层 PNG（body 为灰度，按当前 Bot 资料的颜色 LUT 着色；发型取 `BotFish/base` 或 `BotFish/hair/<style>` 图层）与 `expressive/{eyes,mouths}.png` 3×4 表情 sprite；36/60/120pt 使用同一 anchor。所有头像由 `BotProfileStore` 的 `BotFishAppearance`（颜色 + 发型）渲染，默认 `blue/long`；没有资料时回退 `.classic`。P0 生命周期所需 idle/thinking/streaming/working/sleeping/alerting/listening/speaking/happy/sad 必须有资源；其他状态按实际事件接入。设置页等静态位置使用 `still: true` 冻结在 650ms 姿态。头像只做圆形裁切，不加白色底盘、描边或投影，直接叠在宿主表面上。只有 Bot 页头部的运行中头像使用 `.lively`；抽屉、空状态、个人页等其余位置保持 `.standard`，尺寸、帧率与动作不变。

## 5. 验收

每种 P0 卡片在浅色和深色模拟器截图，逐项对照上游内容模型、空状态、超限、按钮层级和交互。覆盖窄屏、长标题、动态字体、44pt 命中区、卡片关闭/选择、重复点击、迟到结果和 progress 同 key 更新。交互卡片的收起另需在浅色和深色验证：已选择、已略过、已关闭、审批已决定、勾选已发送；确认收起后只有一行摘要且没有按钮，并确认 reduce motion 下无动画。另需覆盖真实鱼头像的 idle/working/alerting/celebrate/sad、活动行显隐和推荐色对比度。模拟器结果不得写成真机结果。

## 6. Grok 式改版结构与 id

| 区域 | 结构 | accessibility id |
| --- | --- | --- |
| 左侧抽屉入口 | 44pt 圆形白色按钮，两条黑 Capsule 线，16pt 左边距；点按按 `selectedTab` 打开 Bot 列表抽屉 | `bot.drawer.open` |
| 居中 Bot 胶囊 | 屏幕水平居中：左侧占位与右侧 92pt 共享胶囊等宽，胶囊在两者之间居中，不能与右侧胶囊重叠，过长时名字单行截断。32pt `BotFishView`（主 Bot 皇冠，可带 `reaction:`；头像 lifecycle 与动效档由 `BotHeaderPresence` 与下方状态行同一生命周期驱动）或硬件头像，+ 17pt semibold 名字，44pt 高白色 Capsule；名字右侧和胶囊上不再有活动小图标或提示圆点。硬件 Bot 的胶囊只显示短名：取名字中第一个 `-` `(` `（` `·` `_` `/` 之前的部分（去空白，空则用全名），不带型号/序列后缀；抽屉、信息页等其余位置仍用完整名字 | `bot.info.open` |
| 右侧共享胶囊 | 与 DSH 页同一 `HeaderActionPill`：连接设备（在线 6pt 圆点）+「…」菜单 | `bot.connect-device`、`bot.header.menu` |
| 空状态 | 96pt 动态大肥鱼，标题 15/22 semibold，正文 13/18，间距 12，可用高度居中 | `bot.chat.empty` |
| 工作状态行 | 13/18 居中单行文字，位于头部头像胶囊正下方，叠在消息流顶部（不带头像，运行中头部大肥鱼切到 `.lively`）；从点发送到回合结束都显示；停止或最终回复后立即隐藏、已流出的文字保留；待审批固定「等你确认」，正文流出显示 replying，其余用工具类别短语；模型 description 优先并截 20 字；800ms latest-wins；只有通用短语 2.4s 轮换、60s 后追加「 · N 分钟」；切换上滑淡入淡出带轻微模糊、静止时呼吸 + shimmer | `bot.activity.line` |
| 输入胶囊 | 最小高 52、r26、白色、细描边、浮动阴影；左/右 8，左侧「+」、右侧单按钮三态（空闲发送·置灰 / 运行中空输入停止 / 运行中带文字发送并入当前回合），单行居中、多行贴底 8pt | `bot.composer.input`、`bot.composer.attach`、`bot.composer.send`、`bot.composer.stop` |
| 附件 chip / 用户行附件卡片 | 胶囊上方横向 chip（图标 + 名 + 大小/类型 + ×），最多 10 个；用户行气泡内附件卡片（图标 + 名 + 大小/类型） | `bot.composer.attachment.<index>`、`bot.composer.attachment.notice`、`bot.message.attachment` |

「…」菜单内的记忆、例行任务、审批记录打开与 `BotInfoPage` 数据区相同的三个目标页面；菜单不新增页面或数据源。DSH 页只因共享胶囊抽取而改变源文件组织，外观、行为与既有 accessibility id（`chat.connect-device` 等）保持不变。
