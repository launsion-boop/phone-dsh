<!-- SPDX-License-Identifier: MIT -->

# phoneDSH Bot v2 契约（记忆、唤醒标记、主动提醒）

状态：`target`。本目录冻结 P26 中由 phoneDSH 主导的三部分：记忆、唤醒标记和主动提醒。
静态 schema/golden 通过不等于 Swift、Worker、模型或真机已经实现。

**权威。** 从 2026-11-10 起，记忆、唤醒标记、主动提醒三部分以本目录为唯一权威，由 phoneDSH
维护，不再跟随 dsh-bot 钉版。记忆部分在 PC-20261112-bot-memory-v2 中从 fact 改为文档树；
routine 预定通知、在场/打扰和设备任务结果重投是 phoneDSH 自有增量
（PC-20261111-bot-v2-presence）；其余唤醒标记与主动提醒仍沿用移交时的上游形状。
`spec/tools/bot/export-vectors.mjs` 不再导出或覆盖本目录的任何文件。

其余 Bot 契约仍在 `spec/bot/v1`，仍跟随 dsh-bot 钉版：事件信封、工具面、卡片、行、
回合来源（[v1/README.md §4.1](../v1/README.md#41-回合来源turn-origin)）和 MCP 端点。
HarmonyOS 没有 Bot runtime，本目录对它没有实现端。Android `:bot` 只实现 G-2 两个工具的宿主边界（[PC-20261120-android-bot-g2-tools](../../../docs/protocol-changes/PC-20261120-android-bot-g2-tools.md)）：`tools/list` 列出 `RecordFeedback` 与 `BotDecisionContext`，按 iOS 的规则校验参数、调用方与会话，再交给可注入的反馈库与材料服务；两者在 Android 尚未实现、没有接线时按冻结的错误码失败（`unavailable`／`material-unavailable`），不写入、不返回材料。本目录其余部分对 Android 没有实现端。

本目录没有 `dshbot-pin.json`，也没有 `export-manifest.json`：那两份文件只约束 v1 的原样
上游导出。变更本目录必须按 [AGENTS.md](../../../AGENTS.md) §3 走变更单，并从
[P26](../../README.md) 的登记表/触发表触发；不得把“手机主导”解释成可以放宽未知字段、
版本或失败路径。

## 1. 记忆：agent 组织的文档树

记忆是带路径的 Markdown 文档树，**不是 fact**。产品只固定两个根，因为根表达归属和可见范围：

- `user/`：关于用户的事，所有 Bot 共享、彼此可见；一份，多个写入者。
- `agent/`：这个 Bot 自己的工作知识；每个 Bot 一份，其他 Bot 不可见。

根以下的分目录、命名、篇幅都由 agent 决定；没有 tier，也没有 `importance`、`sensitivity`、
`applicableWhen`、`archived`、`l2`、`superseded_by` 或 `expires_at`。旧 fact 只作为迁移输入存在
（`memory-legacy-fact.schema.json`）。

### 1.1 权威与版本

- 权威仍是 SQLite `bot_event_headers` + `bot_event_payloads`（P25 v3 拆分；只读视图
  `bot_events` 供旧读取路径），不新增文件系统权威。每次写入是一条 durable 事件
  （`memory.document_written`），每次逻辑删除是一条 `memory.document_deleted`；事件携带作者
  （`principal`）、完整新版本和版本前提 `expected_version`。物理抹除另写一条 `erasure` 事件，
  见 §1.8。
- 回放按 `commitSeq` 顺序应用事件。每份文档的 `version` 从 1 单调递增，删除也占用一个版本；
  历史版本可从事件库回看，`UpdateMemory{"action":"restore"}` 把旧版本作为新版本写回。
- 回放把**载荷已被抹除**的事件当作墓碑，而不是数据损坏。墓碑保留事件头/类型/摘要，但没有
  `path`/`version`/`content`：某路径的下一个存活版本号相对已回放版本出现**前向跳号**时，缺失的
  版本视为已被抹除——跳过、不合成历史版本、不复活、不进入注入/检索。已在事件库中看到同版本
  且内容冲突，或版本号不前进（乱序/重复）仍是真正的损坏，继续报错；不能把墓碑当作“没有这条
  事件”而重排序号。
- `memory-document.schema.json` 冻结 live 文档/版本形状；`memory-write-request.schema.json`、
  `memory-write-result.schema.json`、`memory-read-result.schema.json`、`memory-recall.schema.json`
  冻结三个原语的输入/输出形状。`memory-legacy-fact.schema.json` 只描述迁移输入。
- 路径规则（实现和参考向量都必须一致）：
  - 以 `user/` 或 `agent/` 开头，大小写敏感；总长 ≤ 200 个 Unicode scalar。
  - 段间用 `/`；不允许空段、`.`、`..`、反斜线、控制字符或首尾空白；每段 ≤ 64 scalar。
  - `user/INDEX.md` 和 `agent/INDEX.md` 是保留索引路径；路径本身不做 Unicode 归一化。
- 文档内容没有产品篇幅上限。`INDEX.md` 有硬上限，见 §1.4。

### 1.2 三个原语

`UpdateMemory`（`memory-write-request.schema.json`）对路径写入、局部修改、移动、删除和回滚：

| `action` | 参数 | 语义 |
| --- | --- | --- |
| `write` | `content` | 用完整内容覆盖文档（创建时 `expected_version=0`）。 |
| `append` | `content` | 在现有内容末尾追加；文档必须存在。 |
| `replace` | `find`, `replace` | 精确替换所有 `find` 出现；一个都没找到返回 `memory-replace-not-found`。 |
| `move` | `to` | 源文档必须存在，目标必须不存在；同一批次写目标并删除源。 |
| `delete` | — | 忘记一份文档（逻辑删除）；历史版本仍可回看。模型工具永远不能触发物理抹除；物理抹除只走宿主 UI/服务路径，见 §1.8。 |
| `restore` | `restore_version` | 取历史版本内容，作为当前版本写回。 |

所有 action 都要求 `expected_version`：调用方刚读到的 live 版本；`0` 表示文档当前不存在。
版本对不上返回 `memory-version-conflict` 和 `current_version`，不写事件。成功返回新 `version`
（`move` 返回目标版本 1）。失败结果见 `memory-write-result.schema.json`。

`ReadMemory` 读一份文档或列一个目录（`memory-read-result.schema.json`）：

- `{path}` 是 live 文档时返回完整 `content`、`version`、`author`、`evidence`、`trust`，以及可选的 `review`（§1.5.1 的核对状态）与 `evidence_status`（§1.5.1 的逐条证据时效，宿主派生）。
- `{path, version}` 读历史版本；已删除版本返回 `deleted:true`、空 `content` 和
  `deletion_reason`。未知版本返回 `memory-version-not-found`。
- `{path}` 是根或目录时只列直接子项（`document`/`directory`），按路径排序。
- 既不是文档也不是目录前缀返回 `memory-not-found`。

`RecallMemory`（`memory-recall.schema.json`）在 live 文档正文上做全文检索，沿用既有 BM25 和
CJK 分词。`scope` 为 `agent`、`user` 或 `all`；默认 `all`，但 `agent` 只命中本 Bot。
返回 `path`、最多 500 scalar 的 `snippet`、`version`、`updated_at_ms`、`evidence`、`score`、
`relevance`、`recency`，以及可选的 `review` 与 `evidence_status`（与 `ReadMemory` 同形，§1.5.1）。两个根的 `INDEX.md` 已在每回合注入，因此不进入检索结果。`score = 0.85 * relevance + 0.15 * recency`，recency 以
`updated_at_ms` 计算、半衰期 180 天；`importance` 随字段一起删除。空 query 按更新时间倒序。
结果被截断时返回 `count`、`total` 和 `truncated`。

### 1.3 单一作者与版本前提

- 主对话（`chat`）可以写 `user/` 和 `agent/`。Task、routine、team、proactive、watchdog 会话不能
  直接改这两个根，只能提交到 `agent/inbox/<自己的 sessionId>/`；写到别的目录或别人的 inbox
  返回 `memory-scope-denied`。inbox 的合入由主对话或 §4 的 maintainer 负责。
- maintainer 会话可以写 `user/` 和 `agent/`，但写 `user/` 的回合来源规则换成 §4.2 的证据
  边界：至少一条 `user` 引用，且必须是主 Bot 的 maintainer。它不在用户回合里，`source.kind`
  是 `maintenance`；见 §1.5。
- 每次写入都必须带 `expected_version`。宿主在写入前按当前 live 版本校验；并发写入只有一个
  能成功，另一个得到 `memory-version-conflict`，因此同一时刻一份文档只有一个作者能写成功。
- `user/` 有多个 Bot 写入者，靠版本前提加证据约束：写入 `user/` 必须同时满足
  （a）回合来源是真实用户回合、（b）`evidence` 中至少一条按 §1.5 推导为 `user`。缺一返回
  `memory-source-boundary` 或 `memory-evidence-required`。`agent/` 写入不要求用户证据。
- `move` 同时检查源路径和 `to` 的权限与证据边界。`delete` 同样受单一作者权限约束；UI 的
  「忘记」走宿主直接路径，不经过模型工具。

### 1.4 常驻只注入索引

- 每个根下有一份 `INDEX.md`，由 agent 维护；它是**唯一每回合注入**的记忆内容
  （`memory-injection.schema.json`）。正文不会被自动注入。
- `INDEX.md` 硬上限 **每份 1,500 个 Unicode scalar**。写入或局部修改后超限时宿主**拒绝写入**
  并返回 `memory-index-too-long`（`limit`、`actual`），不截断、不落事件。注入阶段也从不截断。
- 注入块总量上限 4,000 scalar；包含两个索引和说明文本，说明两个根的归属/可见范围、
  三个原语，以及「可以不记」。缺失索引由宿主以空 `# Index` 文档补齐，因此注入里出现的
  路径真实存在。
- 记什么的界线只写在工具描述，不写流程：值得记的是验证过的规则、决定与承诺、偏好、策略及
  原因；能从原始记录重新读到的内容不复制，需要原文时写 `record://` 引用。
- **写前证据长度闸（2026-11-16 addendum）**：仅当 `BotMemory` 有真实
  `BotMemoryMaintenanceRecordReading`，且本次写入带 evidence/review 引用、作者是 maintainer 或
  context trust 是 `observation` 时：content 的 Unicode scalar 数 > 去重后引用记录**完整 canonical
  正文**的 scalar 数 → 拒绝，返回 `memory-document-longer-than-evidence`（`limit`=引用正文总数，
  `actual`=content 数），**不落事件/不增版本**；同一回合可改短重试。普通 user 写入（trust user）和
  无证据的 trigger-only 写入不受影响；不放松 batch rollback、不改预算、不改 trust/fail-closed。
  `record://` 模型工具返回仍按 8k 有界输出，本闸只用于写前比较。

### 1.5 证据与信任推导

`UpdateMemory` 的任一 action 都可以带 `evidence`：0–8 条 [v1 §4.2](../v1/README.md#42-原始记录引用record-reference)
的规范 `record://` 引用。宿主校验每条引用存在且属于调用者这个 Bot，再按引用指向的**宿主记录
结构**推导信任。任一条无效都整条失败（`memory-evidence-invalid`），不降级、不忽略。

| 引用指向 | 推导出的信任 | 说明 |
| --- | --- | --- |
| 真实用户消息 | `user` | `user/message`，`source.kind == "user"`，且 `source.rpcId` 按 v1 §4.1 属于用户回合（`bot-`、`user-action:`、`card-answer:`；缺失按用户处理）。`held:`、`agent:`、`routine:`、`task-*` 与 `compact-checkpoint` 都不算用户消息。 |
| 观察信封或外部来源调用 | `observation` | 引用指向的 session `tool/call`／`tool/result` 的名称属于 v1 §4.3 的外部来源，或事件是可核验的观察记录；模型文本里出现信封标记不算证据。 |
| 其他记录或没有引用 | `assistant` | agent 自己的推断；包括 routine、Task、held、其他 Bot 消息、压缩摘要和普通宿主工具结果。 |

**保留值 `current-user-turn`（当前回合用户消息）。** `evidence` 的每一项可以是上面的规范
`record://` 引用，或单个保留值 `current-user-turn`。保留值只在当前回合是真实用户回合时有效：
宿主在执行点使用本回合在权威 `session/follow` 流上观察到的 `user/message` 事件（事件自身的
`source.kind == "user"`，且 `source.rpcId` 等于本回合请求 id），解析为
`record://session/<id>#<seq>`；该引用来自宿主观察，按 `user` trust 写入。显式 `record://` 引用仍走
本节的存在性、归属和 trust 推导。宿主不读取模型提供的 session/seq，也不依赖回合结束后的物化日志。隐藏回合、held 回合、`agent:` 消息、routine、Task 和
maintainer 回合都得不到保留值（`memory-evidence-invalid`）。
保留值必须逐字写成 `current-user-turn`，不做 trim、大小写折叠或别名；模型自报的 session/seq
从不被当作「本回合」的证据。解析结果绑定当前回合的 `rpcId`，下一回合的 `rpcId` 不同，旧保留值
不会指向上一回合的消息，因此跨回合不可复用。**更正用户偏好时应改写原文档，旧值不要保留在正文或
索引里**（用户明确要求保留历史时除外）。

- 每条引用必须在解析后存在，且 session 属于该 Bot 的已认领会话、event 的 principal 是该 Bot；
  任一失效都整条写入失败（`memory-evidence-invalid`），不降级、不忽略。
- 推导结果写入文档版本的 `trust`，并取代旧的「会话类型决定 trust」规则；`source` 仍记录实际回合
  来源，供审计。`evidence` 按规范化形态写入，最多 8 条。
- `user/` 写入必须**同时**满足两条边界：现有回合来源规则（`source.kind` 必须是 `user-turn`）和
  至少一条推导为 `user` 的引用；取更严的一方。来源不合格返回 `memory-source-boundary`，来源合格
  但缺 `user` 引用（或没有 `evidence`）返回 `memory-evidence-required`。`agent/` 写入不要求用户证据。
  **maintainer 例外：** `source.kind == "maintenance"` 时不套用 `user-turn` 来源检查（它不在用户
  回合里），但至少要有一条 `user` 引用，否则返回 `memory-evidence-required`；只有主 Bot 的
  maintainer 能写 `user/`，否则 `memory-scope-denied`（§4.2、§4.7）。
- 共享 `user/` 记忆的出处在其他 Bot 看来只能读到被引用的那句用户原话；本读取能力由宿主按引用
  实现，不扩大 v1 §4.4 的 `phone record` 检索范围。
- 注入文本必须说明：写记忆时优先引用来源；关于用户的持久事实用用户消息引用，观察所得注明观察，
  没有引用就按自己的推断记录。不得再声称所有聊天回合都是用户陈述。

### 1.5.1 核对状态与逐条时效（AHA 增量）

`trust` 回答「谁说的」，可选 `review` 回答「写入者自己核对到什么程度」。`review` 是**模型在写入时
做出的核验断言**，不是宿主对结论真实性的认证：宿主只校验它有没有可指认、可解析的依据，以及
状态与依据的组合是否自洽。`review` 随版本持久化；缺省表示**没有记录核对判断**（不得读成
`verified`，也不得读成 `unverified` 的同义词）；v2 冻结前的旧文档一律缺省，宿主从不替模型合成
`verified`。

| `review.state` | 含义 | 宿主校验（不通过返回 `memory-review-invalid`，整条写入失败） |
| --- | --- | --- |
| `verified` | 写入者声称做过核对，并给出了可解析的依据 | `basis` ∈ `user-statement`／`observation`／`record-recheck`（**不得**是 `model-inference`）；`refs` **至少 1 条**，每条都能解析、属于本 Bot、未被抹除；`method` 可选（自由文本，≤200 scalar，宿主不据此认证）；`at_ms` 可选，是写入者声称的时间，宿主不校验时钟 |
| `unverified` | 写入者明确表示没核对过、或只是自己的判断 | `basis` 必填（通常是 `model-inference`）；可以带 `refs` 说明查过哪些记录，但不会被当作已核对 |
| `disputed` | 已知存在冲突，两种说法都要保留 | `refs` 至少 1 条**可定位争议的记录**（同一原文可以同时包含矛盾双方，不强制两条）；不得静默覆盖任何一方 |

- `review.refs` 与 `evidence` 是两件事：`evidence` 是内容来源，`review.refs` 是核对依据；两者可以
  不同，但都走同一套引用规则（§1.5）。写入请求里 `review.refs` 也接受保留值 `current-user-turn`，
  宿主解析为当前回合用户消息；隐藏、held、`agent:`、routine、Task、maintainer 回合不可用。
  形状、状态/依据组合、引用解析任一项不合格都返回 `memory-review-invalid`，不降级、不忽略。
- **可解析不等于结论成立。** 宿主只证明「这条引用当时存在且属于本 Bot」，不证明它支持正文结论；
  是否真的核对过由独立评测检验，不由字段本身证明。
- `move` 按目标写入的值记录；`delete` 可省略 `review`；`restore` 把历史内容作为新版本写回，
  `evidence`／`trust`／`source`／`review` 从被恢复版本继承（宿主内部回滚同），模型不得注入或清空；
  被恢复版本本身缺这些字段时保持缺失。**`restore` 不重新解析 `review.refs`**：`review` 是写入时点的
  断言，之后原始引用被抹除时不会回写或降级该字段；读取方也不得把 `verified` 当作「现在仍成立」或当前有效证据。
- maintainer 的机械检查（§4.4）不因为 `review` 放宽：引用仍要能解析、trust 仍要一致；
  `least-verified` 候选可以把缺 `review` 或 `state != verified` 的文档排进候选，但不改变写入边界。

**逐条证据时效（宿主派生，不持久化、不写事件、不参与版本前提）。** 正常情况下 `ReadMemory` 的文档结果与
`RecallMemory` 的每个命中另带 `evidence_status`，与 `evidence` 一一对应、同序；**resolver 不可用或超限时
省略该成员并记录诊断码 `evidence_status_unavailable`**，不得用全 `null` 冒充「来源缺失」：

| 字段 | 含义 |
| --- | --- |
| `ref` | 规范化后的 `record://` 引用 |
| `observed_at_ms` | 该原始记录自身的观察时间（session 行的行时间／`bot_events.time`）；记录已不可解析（含被抹除）或本身没有时间时为 `null` |
| `source_version` | 来源版本；本版 session 行与 Bot 事件都不暴露来源版本，因此一律 `null`。**不得**用记忆文档自己的 `version` 冒充来源版本，也不得据此声称「最新」 |

- 实现约束：一次读取/召回调用内用**一次批量解析**（共享 resolver snapshot）产出全部状态，
  不新增 `memory.evidence_invalidated` 之类的派生事件流，也不为每条命中重扫事件库。
- 多个 evidence 各有各的 `observed_at_ms`，不能用文档级时间或 `updated_at_ms` 掩盖部分过期；
  `updated_at_ms` 是记忆写入时间，**不是**来源观察时间。
- `evidence_status` 每次读取重新解析：抹除/撤权后对应项变 `null`，不复用旧值；这是显示语义，
  不改变 `evidence` 数组、不改变版本、不复活已抹除内容。
- 记录本身没有时间时 `observed_at_ms = null`（unknown），不是 0；没有来源版本时
  `source_version = null`，两者都不得伪造成具体值。`evidence_status` 自 G-1 起是 **legacy**
  三字段视图：不再扩展，`source_version` 保持 `null`，不得改类型或另造第二套判定。

### 1.5.2 当前状态与派生关系（AHA 增量，G-1）

`evidence_status` 只回答「这条 ref 的时间/版本」，不回答「它现在是否仍有效」。当前状态的唯一
权威是 [provenance.md](provenance.md) §4 的 `source_statuses`：`ReadMemory` 单文档结果与
`RecallMemory` 每个命中可带一个**可选**数组，覆盖 `evidence ∪ review.refs`，每项
`{ref, roles, resolved, erased, state, reasons, observed_at_ms, record_type, trust, source_version}`。
`state` 封闭 `current|changed|unavailable|revoked|erased|unknown`，非 current 必带封闭 reason；
`baseline`（写时快照）与 `latest_ref`（最新观察）并列，用来解释 changed/为什么失效；
`current` 只表示没有已知的更新/撤权/抹除，**不是**核对通过的认证。

- 来源版本用 [source-revision.schema.json](source-revision.schema.json) 的互斥形态：
  `{basis,value,observed_at_ms,basis_ref}` 或显式 `{reason}`；不得用文档 version/记录序号冒充。
- 派生物用既有 durable 事件 `data` 的可选 `derivation` 成员声明来源（[derivation.schema.json](derivation.schema.json)）；
  失效/删除/上游失效是读时推导，不新增事件类型、不写 `*invalidated` 事件流，历史 `review`
  永不回写。派生读视图见 [derivation-view.schema.json](derivation-view.schema.json)。
- resolver 不可用/超限时**省略整个 `source_statuses`** 并记诊断码 `source_status_unavailable`，
  不得用全 `unknown` 冒充已计算；缓存/上下文材料必须按 `generation` token 失效。
- 写路径的 resolver 失败/超限 = 整条写入失败 `memory-source-baseline-unavailable`（fail-closed，
  不写无基线版本）；旧事件无 `derivation` 仍合法。
- `skill` 的 `skill.changed` 写事件（见 provenance.md §3.4）是 **parked target**（A04 不在本轮 core，
  当前 envelope 枚举/golden 不含该事件）；没有该事件的旧数据仍是
  `unknown` + `no-skill-write-event`，不得冒充已覆盖。
- 共享 golden 基线不新增 iOS 字段；G-1 的向量是新 phone-only 文件
  [golden/provenance.json](golden/provenance.json)，旧 Android/旧 reader 仍只读共享基线。

### 1.6 迁移

现有 fact 一次性、按 scope 分别渲染成文档，不丢文本：

| 旧 fact | 目标路径 |
| --- | --- |
| `tier=profile` | `<scope>/profile.md` |
| `tier=note` | `<scope>/notes/<slug(key)>.md` |
| `tier=log` | `<scope>/log/<YYYY-MM>.md`（UTC） |

- `scope` 决定根：`scope=user` 进共享 `user/`，`scope=agent` 进该 Bot 私有的 `agent/`；多 Bot
  下每个 Bot 的 agent 范围分别迁移。`slug`：小写，非 `[a-z0-9._-]` 折叠成 `-`，空则 `note`；
  同 scope 内冲突按排序追加 `-2`、`-3`。
- 每个文档正文按 fact 的 `learned_at_ms` 排序：profile 为 `# Profile` 加 `- <text>`；note 为
  `# <key>` 加 `- <text>`；log 为 `# <YYYY-MM>` 加 `- <text>`。evidence 取并集前 8 条。
- 迁移只补齐缺失文档/缺失 fact 文本，不覆盖 agent 已有编辑；生成初始 `INDEX.md` 列出该根文档
  路径，若超出 1,500 scalar 则省略后续项并留一行指向 `ReadMemory`。
- 迁移事件 ID 由目标内容和版本决定，重复运行不再写事件；新增旧 fact 再跑只补差异。向量
  `golden/memory-migration.json` 同时覆盖单 Bot、多 Bot、共享 user 去重和幂等。

### 1.7 工具目录增量

`ReadMemory` 是 phoneDSH 的 P0 增量，登记在
`spec/bot/v1/golden/tool-catalog.phone.json` 与 `tool-effects.phone.json`（`read + auto`）；
上游 `tool-catalog.json`、`tool-effects.json` 及其 schema 的 P0 enum 保持不动。`UpdateMemory`、
`RecallMemory` 的原语名不变，但参数/结果按本节替换旧 fact 形状。

### 1.8 两个删除强度：忘记与抹除（S6）

- **忘记（forget）**：`UpdateMemory{"action":"delete"}` 或记忆页的「忘记」写入
  `memory.document_deleted`，live 文档消失，历史版本和原始事件保留。
- **抹除（erase）**：只由宿主的记忆页/服务路径发起，模型工具面没有这个 action。它物理清除：
  该文档（或 `agent/`、`user/` 整个根）的 live 文档、**全部历史版本**、对应
  `memory.document_written`/`memory.document_deleted` 事件载荷、检索结果、UI 行，以及非记忆事件
  载荷里与版本文本相同或由唯一标记匹配到的副本；`redaction.applied`/观察信封等指向被清除
  `record://event/...` 的内容也一并清除。事件头、序号、id、类型和 SHA-256 摘要保留，并追加一条
  durable `erasure` 事件（v1 §4.6、[erasure-event.schema.json](../v1/erasure-event.schema.json)）。
  **其他记忆文档不是副本**：`memory.document_written`/`memory.document_deleted`/`memory.written`/
  `memory.forgotten` 事件只按目标路径/scope 选择；其他路径的文档即使正文包含相同文本或标记也必须
  存活（否则会在幸存文档里留下版本空洞）。`erasure.memoryVersions` 列出所有被清除版本的目标路径。
- **范围**：单份文档只作用于该路径的全部版本；`agent/` 只作用于该 Bot（`erasure` 事件按写入者
  principal 限定，其他 Bot 的 agent 文档必须存活）；`user/` 是所有 Bot 共享的根，抹除会跨 Bot
  清除共享文档和事件副本。`user/` 与 `agent/` 的入口必须分开确认，文案写明范围。
- **会话日志**：S6 第二步起，抹除还会命中版本内容、唯一标记和 `evidence` 指向的
  `record://session/...` 行。主会话先切换到新纪元（旧会话归档、新会话从未抹除记录和记忆索引
  接续），宿主再按 P02 `wal.md` §5.3 把命中行替换成墓碑；抹除成功后
  `record://session/...` 的命中行与 `record://event/...` 一样返回 `record_erased`。仍处于活动
  回合、无法关闭的会话行留在 `erasure.uncovered_records`，reason 为
  `session-log-session-not-closed`，不得伪称已覆盖。确认文案不再声明会话日志未覆盖。
- **幂等与失败**：重复抹除不再写第二条 `erasure` 事件；单文档不存在返回 `memory-not-found`，
  scope 无文档返回 `removed=0`；路径非法返回 `memory-path-invalid`；任何失败都不能伪称已清除。
- **向量**：`golden/memory-erasure.json` 冻结单文档全版本、agent scope 隔离、共享 user 跨 Bot、
  分类计数和非法目标；`spec/bot/v2/tools/validate_vectors.py` 用参考实现校验，并做 mutation 自检。

## 2. 唤醒标记

routine、cron、run-attempt、安静时段、silent/held/interrupt、held inbox、隐藏唤醒和 `<automation_status>` 与上游一致。安静时段延后而不是丢弃；urgent 必须有理由；WebContent 不可用时常驻宿主排队，恢复后依次运行且错过的只补一次。

`HeldMessages.block` 的 `[agent]` 分支对 `fromAgentName`、`fromAgentId`、`title`、`text` 与 `msg id` 全部经 `escapedHeldField` 转义；agent-held 的回复仍是 held 数据与队友内容，不是用户授权，不能触发未经用户要求的动作。

设备任务终态另有一条只读 held 通知：`device-task-result` 只告诉 Bot 哪台设备、任务目标摘要和最终结果，不授予工具，也不提供把回复发回设备的路径。它来自 [device task-delegation](../../device/v1/task-delegation.md) 的终态记录，在 journal 落盘后、向设备回报前入队。

投递语义是 **write-before-enqueue + replay with dedupe**：宿主先把该终态写成一条 durable `comm.inbound` 事件（event id 与 held item id 都由设备 ID＋idempotency key 的 SHA-256 决定），成功入队后再写一条 `comm.reply` 确认事件。Bot 进程启动时重放没有确认事件的终态记录，重新调用 `WakeInbox.enqueue`；inbox 以 `requestId` 去重，所以“事件已写、入队前崩溃”会在下次启动补投，“已入队、确认事件前崩溃”只会生成同一 item 的 duplicate，不产生第二条。确认事件写完后，即使 held item 已被 commit 消费，也不再补投；这保持“同一终态至多交付一次给主对话”的效果，同时消除落盘与入队之间的永久丢失窗口。journal 自身仍不用于回放。`held-inbox-item.schema.json` 的该分支与 `golden/held-inbox.phone.json` 的 `deviceTaskResult` 是 phoneDSH 增量：上游 `held-inbox.json` 保持原样导出，例子放在覆盖文件，由合并加载器交付给真实 inbox codec。

### 2.1 宿主拼入文本的转义

宿主拼进 prompt 的任何非宿主文本一律按既有的 `HeldMessages.escapedHeldField` 规则转义后再放入：`\` → `\\`，换行／回车／制表 → `\n`／`\r`／`\t`，`<`／`>`／`&` → `\u003c`／`\u003e`／`\u0026`，U+2028／U+2029 和其他控制／格式字符 → `\uXXXX`。外部文本不得闭合 `</held_agent_messages>`、伪造 `- [agent]` 行或让 held 块变成多行。适用位置：

- `HeldMessages.block` 的 `[routine]` 分支：routine 名称（`title`）与正文；
- `[subagent]` 分支：task id、status 与结果正文；
- `[card-dismissed]` 分支：标题与正文；
- `[device-task]` 分支：设备／标题、task id、status 与正文；
- `[connector]` 分支：连接器名、count、`cursorFrom`／`cursorTo`、每项元数据摘要（id、时间、
  Gmail 的 from／subject 或 GitHub 的 repo／title）；每个外部字符串**分别**转义后再拼接，
  宿主插入的分隔符是固定文本（§3.3.1）；
- `[agent]` 分支：发送方名字、id、title、正文与 msg id（当前已转义，保持）；
- 子代理唤醒 prompt：`task-settled` 的标题、状态、task id 与最多 1,200 字结果摘录；`task-interrupted` 的标题与 task id；
- 以后新增的宿主结构化块／前缀默认同样转义。

普通用户消息正文和其他 Bot 的即时消息正文是消息内容，不是宿主拼进结构化框架的字段，不按本规则改写。该规则只约束宿主插入的 held 块、隐藏唤醒 prompt 和同类结构字段。回合是否隐藏、是否带 held 块、记忆写入算谁说的，仍由 [v1 §4.1](../v1/README.md#41-回合来源turn-origin) 的 `source.rpcId` 前缀决定；本目录不复制那张表。


### 2.2 routine 的设立者与放宽授权（S4b）

- 每个 routine 记录 `creator`：本修订用回合来源 `rpcId`/`turnId`/`sessionId` 加 `origin`
  （[v1 §4.1](../v1/README.md#41-回合来源turn-origin) 的七种）表达，`authorization` 为
  `user-turn` 或 `user-confirmed`，后者带审批卡 `approvalID`。S1 的 `record://` 引用已在
  [v1 §4.2](../v1/README.md#42-原始记录引用record-reference) 落地；routine `creator` 仍按上述
  字段记录，改为引用需另开变更单，不新增第二种字段。
- routine 另带 `completion_criteria` 与 `constraints`（各最多 2,000 字符，可空）。创建/更新可携带；
  空字符串表示没有记录，不伪造内容。
- `completion_criteria` 非空且本次运行以 `succeeded` 结束时，宿主按
  [v1 §2.8](../v1/README.md#28-task-交付终态与独立验证s3) 起一次只读 verifier；预算取本次 routine
  运行预算的 30%。结论写入 durable `verification.reported`，`subjectKind:"routine"`。若结论不是
  `passed`，交付文本以「验证未通过：…」或「验证不确定：…」开头并保留 verifier 的依据引用，不能把
  未验证的运行说成成功；安静运行在这种情况下不再保持 `[quiet]`。
- **放宽**指：排程比当前更频繁、`delivery` 从 `held` 改为 `interrupt`、`urgent` 从 false 改为 true、
  `resume` 一个暂停的 routine。排程频率按同一时区下接下来两次运行的平均间隔比较。
- 在**没有用户消息来源**的回合（[v1 §4.1](../v1/README.md#41-回合来源turn-origin) 的 `routine`、
  `task`、`task-wake`、`agent`、`held`、`unknown`，以及隐藏回合）里创建 routine 或放宽已有 routine，
  必须先走现有审批卡并把 `approvalID` 写入 `creator`。用户回合不需要额外确认。删除、暂停、读取、
  以及不改变频率/交付/紧急度的更新不要求确认。
- 审批卡是 durable `approval.requested`；在 `routine`/`task` 会话的无用户来源回合里它是持久待办（[v1 §2.7](../v1/README.md#27-持久待办审批s5-实现)），不会在 300 秒后按拒绝处理；`chat` 会话（含隐藏唤醒）仍在原回合内完成 300 秒审批。拒绝、取消或 24 小时过期都不写 routine；只有批准后的恢复才继续。审批被拒绝/过期时的返回是 `permission_denied`，理由明确指出需要用户确认。
- 运行中的 routine 若停在 pending 持久审批，`run_state.status` 为 `waiting-approval` 并记录 `waiting_approval_id`/`waiting_session_id`；该 attempt 不产生交付，tick 跳过。批准后同一 run 在恢复的会话里继续；拒绝/过期按 `failed` 交付，`error` 为 `approval_denied`/`approval_expired`。手动取消停住的运行写 `approval.decided{status:"cancelled",reason:"routine_stopped"}`。
- 手动取消运行中的 routine 走宿主 `RoutineScheduler` 的同一取消链（`reason:"user"`），结果是交付行里的
  `cancelOrigin:"user"`，不产生新的强制通知；`needs-reconciliation` 的人工处理见
  [v1 §5](../v1/README.md#5-行与交互) 的 Bot 信息页。

### 2.3 Routine snapshot 的 presence 与 RoutineDocument

`routine.defined`／`routine.updated`／`routine.deleted` 的 `data` 是
`{"botId":<string>,"document":<RoutineDocument>}`（`Routines/DurableSnapshot.swift`、
`RoutineStore.swift`）。`RoutineDocument` 固定为 `{"version":1,"routines":[…],"deliveries":{…}}`；
持久化字节由 `BotEventEnvelopeCodec` 以排序 key 输出。

`routine.schema.json` 的 `run_state`、`quiet_defer`、`next_run_at`、`last_result` 是 nullable，
且**absent ≡ null**（CCR-7；与 [v1 §1.2](../v1/README.md#12-envelope-presence-与编码ccr-1ccr-7) 同一规则）：

1. reader MUST 接受 absent 与显式 `null`，解码为同一个 nil。
2. writer MUST omit nil，不写显式 `null`。Swift `Routine` 的 synthesized Codable 已经这样写；既有
   iOS snapshot 的省略字节保持有效，不回写。
3. Kotlin writer MUST 同样 omit nil，否则同一 routine 的 snapshot bytes 与 iOS 不同。
4. `routine-document.schema.json` 冻结 `data` 的外层；`routines` 的每一项按
   `routine.schema.json` 校验，`deliveries` 的每个值按 `routine-delivery.schema.json` 校验。
   `version` 不是 1 时 fail-closed，不静默重置。
5. 向量 `golden/routine-document.json` 覆盖 new／deferred／started／needs-reconciliation／deleted，
   由 Swift encoder 产生；实现必须用真实 encoder 对拍，不得手写期望字节。

## 3. 主动提醒

主动提醒的权威实现是 Swift `Sources/PhoneDSHBot/Proactive/`（`ProactiveEngine`、
`ProactivityPolicy`、`ProactiveSettings`、`ProactiveSources`、
`UNUserNotificationProactiveDelivery`）及其测试。本节把该行为冻结为
`proactive-settings.schema.json`、`proactive-decision.schema.json` 和共享向量
`golden/proactive.json`；Kotlin B4 必须读同一份向量，不得按旧 prose 重写语义。
`routine-notification.schema.json` 仍只负责 §3.1 的 routine 到期本地通知。

### 3.0 有效设置、判定链与通知形状

设置分布在三个 Swift 类型里，共享文档把它们合成一份**有效设置**：

| 字段 | 来源 | 缺省 |
| --- | --- | --- |
| `mode`、`dnd`、`quietStart`、`quietEnd`、`routineQuietWeekends`、`timeZone` | 持久化 `ProactiveSettings`（UserDefaults key `phone-dsh.bot.proactive-settings.v1`，P18） | `ProactiveSettings()` 为 `would`；生产 store 为 `on`、`dnd=false`、`23:00`–`08:00` |
| `fuseWindowMs`、`fuseMaxWakeups` | `ProactivePolicyConfiguration` | `900_000`、`4` |
| `deliveryKinds` | `ProactiveEngine` 构造参数 | 引擎缺省 `[task-done, routine-result]`；生产装配 `[task-done, routine-result]`（两端相同，PC-20261215-bot-reply-notifications） |

- `mode` 为 `off`、`would`、`on`；`deliveryKinds` 的元素为 `task-done`、
  `routine-result`、`reminder`、`connector-update`，允许空数组（`on` 时不投递任何类别）。
- `quietStart`/`quietEnd` 是本地时钟 `HH:MM`；`QuietClock.minutes` 允许一位数小时，但写入者
  应输出两位。`quietStart == quietEnd` 表示没有安静窗口。
- schema 是关闭对象：缺栏、型别错误、未知 enum、未知成员、越界都拒绝。错误码固定为
  `proactive-settings-missing-field`、`-type`、`-unknown-enum`、`-time-format`、
  `-timezone`、`-range`、`-duplicate-delivery-kind`、`-unknown-field`，`path` 是
  `$.<field>` 或 `$.deliveryKinds[i]`。候选输入的对应错误码是
  `proactive-candidate-missing-field`、`-type`、`-unknown-enum`、`-unknown-field`、
  `-min-length`、`-range`，见 `golden/proactive.json` 的 `decisions.invalid`。
- Swift 本地读取有两个恢复行为，且只属于持久化恢复，不是放宽共享文档：`normalized()` 把
  解析不了的时间回退 `23:00`/`08:00`、把解析不了的时区回退当前时区；`ProactiveSettingsStore`
  在 Codable decode 失败时回退生产缺省值。未知成员被 `JSONDecoder` 忽略，但写回时不会保留；
  canonical writer 不得输出未知成员。`ProactiveDecision`/`ProactiveNotification` 本身是输出
  记录，不是运行时输入；它们的未知成员由 schema 的 `additionalProperties: false` 拒绝，不新增
  第二套执行时错误码。

**判定链。** 判定结果只有 `did`、`would`、`skip` 三种 `decision`。旧 prose 里的 `mode-off`、`fuse`、
`quiet`、`dnd`、`delivery-failed` 等是 `reason` 值，不是 decision kind；`ProactiveDecision`
的 JSON 形状由 `proactive-decision.schema.json` 固定。`reason` 的完整集合是
`delivered`、`would-mode`、`would-only-kind`、`mode-off`、`fuse`、`dnd`、`quiet-hours`、
`missing-bot`、`delivery-failed`、`delivery-unavailable`、`routine-held`、`routine-quiet`、`feedback-held`。

一次 `ProactiveEngine.consider` 按以下顺序处理，前一步命中就短路：

1. **routine 预过滤。** `routine-result` 的 `delivery != interrupt` 记 `routine-held`；`quiet`
   记 `routine-quiet`。这两步在 `mode` 之前，因此 `off` 模式下的 held/quiet routine 不是
   `mode-off`。
2. **模式。** `off` 记 `mode-off`，不检查 DND/安静/保险丝，也不投递。
2.5 **反馈抑制（G-2 §3.1）。** 位于模式之后、投递类别/硬限制/保险丝之前：若当前 Bot 存在 host
   校验过的 active `feedback.recorded`（`action=suppress`）且候选命中其 artifact/class 范围 →
   记 `skip`/`feedback-held`；仍生成 notification，但不投递、不消耗保险丝（`fuseRecorded=false`），
   routine 不停不删。`off` 模式仍先记 `mode-off`（模式先于反馈抑制）。范围只由 host 从被引用
   artifact 推导，不由模型词表/正文判断。
3. **投递类别。** 只有 `on` 且 kind 在 `deliveryKinds` 内才可投递；否则不投递，仍继续走
   硬限制和保险丝检查；两者都未命中时最后记 `would`/`would-only-kind`，不投递、不消耗保险丝。
4. **硬限制。** Bot id trim 后为空记 `missing-bot`；`dnd == true` 记 `dnd`；落在
   `quietStart`–`quietEnd` 记 `quiet-hours`。显式 reminder（kind 为 `reminder`、
   `allowDuringDnd == true`、`reminderId` 非空）同时豁免 DND 和安静时段，但不豁免
   `mode`、`deliveryKinds` 或保险丝。
5. **频率保险丝。** 仅当模式为 `would` 或本 kind 可投递时检查。同一 Bot 在
   `fuseWindowMs` 窗口内已有 `fuseMaxWakeups` 次 `did`（或 `would` 模式的 `would`）后，新候选
   记 `fuse`。窗口比较是严格的 `now - at < fuseWindowMs`；默认配置下第 4 次允许，第 5 次拒绝。
   `would`-only（`on` 模式下 kind 被过滤）不计入保险丝。
6. **投递。** 可投递但没有 deliverer 记 `delivery-unavailable`；deliverer 返回
   `delivered=false` 或抛错记 `delivery-failed`，两者都不消耗保险丝。成功记 `did`/`delivered`。
7. **提交。** 只有 `did` 和 `would` 模式下的 `would` 提交保险丝计数；所有 `skip`、
   `would-only-kind`、投递失败和投递不可用都不提交。

**通知形状。** `ProactiveNotification` 固定 `title`、`body`、`kind`、`botId`、
`dedupeKey`、`channel`，可选 `rowId`/`deepLink`；`rowId` 与 `deepLink` 必须同时出现。
显式 `title`/`body` 先 trim，空白则用缺省值；最终 title 截 120、body 截 500 个字符。

| kind | 缺省 title | 缺省 body |
| --- | --- | --- |
| `task-done` | `XiaoZhi Bot · 后台任务` | `summary`，否则 `taskTitle`，否则 `任务 <taskId> <status>` |
| `routine-result` | `XiaoZhi Bot · 定时执行` | `resultExcerpt` 的首句摘要，否则 `例行任务 <routineId> <status>` |
| `reminder` | `XiaoZhi Bot · 提醒` | `提醒时间到了` |
| `connector-update` | **必须显式提供**（无缺省文案） | **必须显式提供**（无缺省文案；可直接用 held 项的 `text`） |

`connector-update` 是 CCR 新增的类别：它没有冻结的缺省文案，候选必须自带非空的 `title` 与
`body`，因此契约不会替它伪造用户可见文字；缺任何一个都是候选构造错误，不进入判定链。
共享向量 `golden/proactive.json` 的 `decisions.semanticInvalid` 固定这条规则：候选通过 schema，但真实
解码器必须以 `proactive-candidate-missing-field` 拒绝（缺 `title`、`body` trim 后为空、两者都缺时报
`$.title`）。schema 无法用本仓库的校验器表达这个条件，所以它是语义负例，两端都必须直接读取。
只有显式 `title`/`body` 会 trim 后判空；`summary`/`taskTitle`/`resultExcerpt` 按 presence 选择，
空串仍会被采用（routine 的空 excerpt 摘要也是空串），不继续 fallback。

`status` 的标签为已完成／已停止／超时／失败，其余原样。`rowId` 存在时深链固定为
`phonedsh://bot/<botId>/row/<rowId>`（路径段 percent-encode）。`ProactiveDeliveryResult` 固定
`delivered`、`channel` 和可选 `error`。

**dedupeKey。** 显式 `dedupeKey` trim 后非空则使用；否则用
`<kind>:<botId>:<taskId|runId|reminderId|id>`，四者都为空时用 `<kind>:<botId>:<at>`。
它是通知的稳定 identifier（同一 key 替换同一条系统通知），**不是**抑制窗口：同一 key 的候选
仍然每次判定、仍然可能再次 `did`。

**回合回复候选（turn-reply，PC-20261215-bot-reply-notifications）。** Bot 回复完成时，用户不在看这个
Bot 的聊天就应收到系统通知。它不新增 kind、reason、schema 字段或 envelope，复用 `task-done` 候选：

- **来源（r2）。** 取宿主回合执行器自身的回合结束结果，而不是实时帧/聊天页：可见主会话（`kind == chat`、非
  hidden）的回合收到 `turn/end` 且 `reason.kind == "completed"` 时，取本回合**最后一条可见**
  `assistant/message` 的文字与 seq（即写入 `conversation.assistant_message` 的那条；被卡片/收尾抑制的文字不算）。
  因此无论回合来自聊天页、硬件语音还是 held 唤醒，也无论是否有 UI 在观察，都会触发。没有可见文字（纯卡片、
  失败、中止、被用户停止）不产生候选。
- **可见门（宿主前置条件，不是判定原因）。** 仅当「App 在前台（iOS `scenePhase == .active`；Android
  `ProcessLifecycleOwner` 至少 STARTED 且 Activity RESUMED）**且** 当前显示的就是该 Bot 的聊天页」时不产生
  候选，也不写 `proactive.considered`。其它情况（App 在后台、锁屏、看着另一个 Bot、在别的 tab/页面）一律
  产生候选并走下面的判定链。
- **候选。** `kind = task-done`；`id = dedupeKey = "task-done:reply:<sessionId>:<turn>"`（`turn` 取事件
  `data.turn`，缺失时用 `turn/end` 的 `seq`）；`trigger = "turn.end"`；`taskId = "reply:<sessionId>:<turn>"`；
  `status = "completed"`；`title = "XiaoZhi Bot · <Bot 名>"`（名字 trim 后为空则不给 title，走缺省文案）；
  `body` = 上述文字把连续空白折成一个空格后 trim（截断仍由通知形状统一做到 500）；
  `rowId = "e-<sessionId>-<seq>"`（该 `assistant/message` 的 seq，与行投影的行 id 相同），因此深链为
  `phonedsh://bot/<botId>/row/<rowId>`。
- **判定。** 与其它候选完全相同：模式、DND、安静时段、保险丝（同一 Bot 15 分钟 4 次）照常生效；
  生产 `deliveryKinds` 含 `task-done` 才可投递。
- **投递端。** 两端生产装配都必须带系统通知 deliverer：iOS `UNUserNotificationProactiveDelivery`；
  Android 以 `NotificationManagerCompat` 投递，通知点击用同一深链打开 App 并定位到该行。

**持久事件与重启恢复。** 每次判定写一条 durable `proactive.considered`（P25 envelope）；`data` 是开放对象，可选 `routineId`/`reminderId`/`rowId` 供反馈目标解析与重启后重建，旧 reader 忽略未知成员，不新增 schema/envelope。
`data` 至少包含 `decision`、`reason`、`kind`、`botId`、`mode`、`channel`、`fuseRecorded`、
`dedupeKey`，有 `trigger` 时一并写入。`restoreAccounting` 只取 fuse 窗口内
`decision == "did"` 或 `"would"` 的事件，按 `kind`/`botId`/`mode`/`fuseRecorded` 重建计数；
旧事件缺 `fuseRecorded` 时按 `mode == "would" || decision == "did"` 推导。未知 kind 跳过，
旧字段（`cost`、`spendBudget`、`dedupeKey` 等）不得让恢复失败。重启恢复不是抑制窗口：
恢复只重建保险丝计数，不阻止同 dedupeKey 的再次判定。

**模式摘要。** `off` 在 routine 预过滤之后只记 `mode-off`，不投递；`would` 记录 `would` 决策并消耗保险丝，但不投递；
`on` 对 `deliveryKinds` 内的类别投递，投递失败记 `delivery-failed` 且不消耗保险丝。生产 Bot
装配使用 `on`，并把 `routine-result` 接到 `RoutineScheduler` 的 interrupt 结果；
`delivery == held` 仍只进 held inbox，不进入这条链。

**已知接缝（CCR-5）。** `ProactiveSources.tick` 生成 reminder 候选时不填 `rowId`，而
`UNUserNotificationProactiveDelivery` 拒绝没有深链的通知，因此该来源的运行时提醒会走
`delivery-failed`。B4 接线前必须为 reminder 选择行/深链；本节的判定链本身不因此改变。

本节的完整裁定表（CCR-1..CCR-5，含 pre-freeze prose 行号与 Swift 行号）在
[PC-20261113-bot-proactive](../../../docs/protocol-changes/PC-20261113-bot-proactive.md) §2.1。

### 3.1 预定本地通知（routine 到期）

iOS 的后台执行不是常驻能力。为了让 App 被挂起或杀掉时仍能告诉用户 routine 到期，宿主在 routine
建立或改期后把**下一次到期**登记为一条 `UNUserNotificationCenter` 本地通知；这条路径不依赖进程存活。

- **内容。** 标题固定 `例行任务到期`，正文 `「<routine title>」到点，点开运行。`，深链
  `phonedsh://bot/<botID>/routine/<routineID>` 定位 Bot 信息页的该 routine 行。Swift
  `RoutineScheduledNotification` 先把 routine title 截 120 个字符，再把整段正文截 200 个字符。
  它不是主动提醒，不消耗保险丝，也不改变 routine 的运行或 held/interrupt 交付档位。
- **标识。** 每条通知的 identifier 为 `routine-due:<botID>:<routineID>:<fireAt>`；同一 routine 改期时
  旧 identifier 取消、新 identifier 登记。`routine-notification.schema.json` 与
  `golden/routine-notification.json` 固定字段、标题、深链和边界；
  `golden/proactive.json` 的 `routineDue` 只补“不是 proactive、不消耗保险丝”的跨路径断言，
  不重复前者的字段正反例。
- **重排。** routine 运行、暂停、删除、改期、启用/恢复或安静时段延后时，宿主取消旧登记并按新的
  `nextRunAt` 重排。App 被杀后系统保留最后一次登记；再次启动时按当前 routine 状态做一次全量对账，
  取消孤儿 identifier。
- **勿扰与安静时段。** `dnd == true` 时不登记任何 routine 到期通知。落在安静时段的非紧急 routine
  把通知 `fireAt` 延到安静时段结束；`urgent == true` 且 `urgent_reason` 非空的 routine 保持原
  `nextRunAt`。安静时段仍由调度层执行“延后而不是丢弃”。
- **上限。** iOS 每个 App 最多保留 64 条 pending 通知。宿主每个 Bot 最多登记 **60** 条 routine
  到期通知，按 `fireAt` 取最早的 60 条；超出部分只影响通知，不影响 routine 本身。多个 Bot 的总数
  超过系统上限时，由系统决定保留哪些；宿主下一次对账会重试被丢弃的登记。系统在低电量或用户关闭
  通知时可能不显示通知，这是平台行为，不能从静态检查或模拟器推断真机结果。
- **失败。** 登记失败不回滚 routine、不阻塞运行；宿主保留当前内存签名，下一次 tick 重试。被系统
  丢弃的 pending 通知在下次启动对账时重新登记。

### 3.2 在场降级梯

宿主按能力逐级降级，并把实际级别暴露给 Bot 信息页；不支持的能力不伪装成在运行：

1. **前台。** App 处于 active，全功能。
2. **后台保活。** App 不在前台，用户开启保活，且任一 Bot 有进行中的回合，或该 Bot 在一个
   **900,000 ms（15 分钟）** 保活窗口内有 enabled、未进入 needs-reconciliation 的 routine
   `nextRunAt`。命中时持有现有静音音频会话；routine 完成后窗口内仍到期时继续持有。
3. **预定通知。** App 被挂起或杀掉后不依赖进程存活，由 §3.1 的本地通知提醒 routine 到期。
   系统通知权限未授予、用户关闭通知或低电量限制时不显示，宿主只能显示实际登记成功数。
4. **系统后台任务／推送／板子唤醒。** 三者都经宿主唯一的启动编排者（[host §10.2](../../host/v1/README.md)）：
   推送（APNs 后台通知）、板子（蓝牙／TonoLink）与 BGTask 只把请求先 durable 写入既有 journal /
   outbox / wake inbox，再以各自的 `WakeReason` 与唤醒租约调用编排者；适配器不直接启引擎，也不自己
   跑 Bot。引擎就绪后由编排者在同一租约内跑 §3.3 的三步。`WakeSignalSource` 仍是 Bot 通道的适配器
   接口，沿用而不另起一套。

宿主仍计算当前级别与实际登记的通知数（诊断与调度用），但不再在任何页面展示在场区
（PC-20261217-bot-info-compact）。`quiet_defer` 中因安静时段延后的 routine 只在 Bot 信息页
例行任务主行显示延后到的时间；没有延后时不显示，不伪造运行、通知或延后。勿扰与安静时段在 App
「更多设置」页编辑（[bot-info §打扰设置](../../ui/v1/pages/bot-info.md)）。

**已删除、不得重新接线的规则**（PC-20261111-bot-v2-unwired）：每日预算、分类配额、冷却、
TTL、去重窗口、模型 triage 和 idle-checkin 来源。它们没有 schema，也不再有 Swift 类型或
事件字段；重新引入需要新的 v2 变更单。

### 3.3 ReadySweep 中的 Bot 三步

引擎就绪后，启动编排者（[host §10.2](../../host/v1/README.md)）在唤醒租约内依固定顺序跑
ReadySweep 九步；其中第 4–7 步由 `BotRuntimeComposition.runReadySweep(_:)` 提供，顺序、步名与
步内语义冻结如下。宿主编排者负责第 1–3 步（`userOutbox`、`externalAdmission`、`cloudTaskPull`）与
第 8–9 步（`dshSchedule`、`hostRetries`，host §10.3.5），Bot 负责第 4–7 步，全部合并成**同一份**
`ReadySweepReport`，顺序即 host §10.2.5。Bot 不新增步骤、不重排，也不在 sweep 之外自行执行这四步。

**到期时间归宿主（host §10.3）。** Bot 不能只靠自己的 tick 决定何时再跑：routine 排程器在每次
routine 变化、运行结束与安静时段延后时，把该 Bot 最早的 enabled `nextRunAt` upsert 成
`WakeDemand(source: botRoutine, key: botId, userVisible: true)`，没有时 remove；connector 扫描在每次
完成后 upsert `WakeDemand(source: connectorScan, key: <connector>)`，到期时间为完成时刻加
`connectorScanIntervalMs`，连接器未授权时 remove。现有 routine 到期本地通知保持不变，它就是
`userVisible` 通道。

| 步 | `ReadySweepStep` | 內容 | 冪等與跳過 |
| --- | --- | --- | --- |
| 4 | `botHeldInbox` | 重放 durable 但缺確認事件的 held inbox 項（device-task-result、agent-held、routine-result、connectorUpdate 等），沿用 §2 的 write-before-enqueue + replay with dedupe。 | 以 `requestId` 去重；沒有待重放項記 `skipped(no-work)`。 |
| 5 | `missedRoutines` | 對每個 enabled、`next_run_at <= now` 且該排程時點尚未產生 run 的 routine 補跑一次；**錯過多次只補一次**（多個過期時點合併成一次 run，不逐時點補）。 | dnd、安靜時段與 fuse 照舊：安靜時段延後而不是丟棄，urgent 仍需理由；不新增預算、配額、冷卻或 TTL。多個 worker／多次 wake 對同一排程時點只寫一個 run。 |
| 6 | `connectorScan` | 對每個已授權且有 cursor 記錄的 Gmail／GitHub 連接器做**只含元數據**的增量掃描，再依 write-before-enqueue 寫一條 `connectorUpdate` held 項，交由主對話按 §3 的主動策略決定是否提醒。 | 首次掃描只建立 cursor、不產生 `connectorUpdate`、不把歷史內容當新內容；cursor 回退或損壞時重設到上游 head、不產生 `connectorUpdate`、不提示（§3.3.2）；以 `connector + cursorFrom + cursorTo` 去重，`items` 上限 20。 |
| 7 | `approvalSync` | 把審批提醒投影與 durable 的待審批記錄對齊（reconcile，不新增第二份待辦）。 | 以 durable approval id 對齊；沒有變更記 `skipped(no-work)`。 |

**每步的 run／skip 由編排者決定。** 步開始前用 `ReadySweepPolicy.shouldRun(step, remainingMs)` 判斷
剩餘租約是否夠 `parkMarginMs + stepBudgetMs`；不夠就 `skipped(lease)`，留給下一次喚醒，**不做半步**。
每一步要麼完成自己的 durable 寫入，要麼不留下會被下一步誤讀的半成品。步失敗記
`failed(reason)`，不中斷其餘步、不自行顯示用戶可見錯誤，下一次喚醒重試。

**routine 補跑的精確語義（CCR 答复）。** 補跑以該 routine 最早已過期的 `next_run_at` 作為本次
run 的 `scheduledFor`，只認領一次；run 進入終態後，`nextRunAt` 依既有 `RoutineMachine`／
`RoutineScheduleMath.nextRunAt` 語義前進到**嚴格晚於 now** 的下一個時點（`nextAfterAttempt`），
不會逐個補跑中間錯過的時點。`quietDefer` **保留原本的 `scheduledFor`**：defer 時只把
`nextRunAt` 暫時移到安靜時段結束，`quietDefer.scheduledFor` 仍是原定時點；`begin` 時 run 的
`scheduledFor` 取 `quietDefer.scheduledFor`，不是延後到的時間，claim 後 `quietDefer` 清除。
補跑當下仍在 dnd／安靜時段就再次 defer（延後而不是丟棄），urgent 規則不變。

#### 3.3.1 `connectorUpdate` held 項

`held-inbox-item.schema.json` 新增兩個封閉分支（`kind = connector-update`，`connector` 為 `gmail`
或 `github`）。欄位與限制：

- `connector` ∈ `gmail`、`github`，沒有第三個值；未知值是無效輸入，不是新通道。
- `cursorFrom`／`cursorTo` 都是字串，且必須符合該 connector 的 cursor 形式：Gmail 是 **十進位
  historyId 字串**（`^[0-9]{1,20}$`）；GitHub 是 **`since` 的 RFC 3339 UTC 秒字串**
  （`^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$`）。`cursorFrom != cursorTo`；
  GitHub 的 `lastModified` 是條件請求用的 token，屬於 cursor 記錄（§3.3.2），**不是** held 項的
  區間端點。
- `count` 是 1–20 的整數且必須等於 `items` 長度；`items` 是 1–20 項的陣列。
- 每項只有 `id`、`at` 與 connector 專屬元數據：`at` 是該項的時間（Gmail 的 `date`／GitHub 的
  `updatedAt`），Unix epoch 毫秒；Gmail 另含 `from`、`subject`，GitHub 另含 `repo`、`title`。
  **不新增第二個時間欄位**：`at` 就是 date／updatedAt，避免同一語義兩種表示。
- `text` 是 1 行、≤ 1,200 scalar 的人可讀摘要；`requestId` 固定為
  `<connector>:<cursorFrom>:<cursorTo>`，是 held inbox 的去重鍵；`state` 仍是 `pending|staged`，
  `stagedAt`／`stagedKey` 的既有 dependentRequired 不變。
- **不取正文**：schema 封閉，任何 body／content 成員都是無效輸入；正文由 Bot 在回合中用現有工具
  按需讀取。連接器未授權或 token 失效：跳過、不提示、不寫 held 項；設置頁既有狀態不變。
- held 項的 `connector-update` 只是候選輸入；是否提醒仍由 §3 的 `ProactivePolicy` 決定，候選的
  `kind` 是 `connector-update`，且必須自帶非空 `title`／`body`（§3.0）。

**`[connector]` held-message 行（host 拼入，已凍結）。** `HeldMessages.block` 必須有獨立的
`[connector]` 分支，**不得**讓 `connector-update` 落進預設的 `[agent]` 分支（那會產生空發送者）：

```
- [connector] <connector> · <count> item(s) · <cursorFrom> → <cursorTo>: <summary>
```

- `<connector>` 是 `gmail`／`github`；`<count>` 是十進位；`cursorFrom`／`cursorTo` 取自 held 項。
- `<summary>` 由每項 `id @ <時間>` 加上 Gmail `from — subject` 或 GitHub `repo — title` 組成，
  多項以 `; ` 連接；各欄位是可讀值時才出現，缺席就以空字串占位，不偽造。
- 每一個外部字串（connector 顯示名、cursor 值、id、from／subject、repo／title，以及被格式化的
  時間）都必須**先**經 `HeldMessages.escapedHeldField` 轉義，再拼接；` · `、` → `、`: `、`; `
  是宿主插入的固定分隔符，不是外部資料。
- `HeldMessages.block` 的開頭說明在存在 connector 項時必須列出「连接器更新」／"connector
  updates"（與 device task results、card dismissals 同一個清單）；本規則與 §2.1 的既有轉義規則
  一起生效。Swift 實作在 `Sources/PhoneDSHBot/Wake/WakeInbox.swift`（ios-bot 的寫入範圍）。

#### 3.3.2 連接器 cursor

cursor 由**宿主 app-global 持有，每個 (已登入帳號, connector) 一份**；它不是 per-Bot，也不從
Bot 記憶或 held inbox 推導。store 的 key 是 account + connector，記錄本身不必重複 account。
格式由 `connector-cursor.schema.json` 凍結：

- 共用：`version = 1`、`connector`、`updatedAt`（≥0 的 epoch ms）、`status` ∈ `established|reset`，
  可選 `lastError` ∈ `cursor-invalid|cursor-regressed|scan-failed`。
- Gmail：`cursor` 是十進位 historyId 字串。
- GitHub：`cursor` 是 `{since: <RFC 3339 UTC 秒>, lastModified: <IMF-fixdate HTTP-date> | null}`；
  `lastModified` 保留給 `If-Modified-Since` 條件請求。
- 未知 version／connector／status／lastError、與 connector 不符的 cursor 形狀、或任何額外成員
  都是無效記錄；fail-closed，不猜測。

規則：

- 檔案不存在＝從未掃描：首次掃描只把上游 head 寫成 `established` cursor，**不**產生
  `connectorUpdate`，也不把既有歷史當成新內容。
- 只有掃描結果已 durable 寫成 held 項後才推進 cursor；同一 cursor 區間重放不會產生第二條項。
- Gmail `historyId` 前進 → 產生 `connectorUpdate`；GitHub `since` 前進 → 產生 `connectorUpdate`。
  只有 GitHub `lastModified` 改變（`since` 不變）→ 更新 cursor 記錄但**不**產生 `connectorUpdate`。
- 上游回報 cursor 回退（head 比已存 cursor 舊）或已存 cursor 無法解析／形狀不符：把 cursor 重設到
  上游 head，`status = reset`、`lastError` 為 `cursor-regressed`／`cursor-invalid`，不產生
  `connectorUpdate`、不提示；下一次掃描從新 head 起算。這是恢復，不是新配額或新冷卻規則。
- 讀到較新版本或損壞檔案時 fail-closed：不覆寫、不猜測區間，交由下一次掃描以上述重設規則處理。

**connector-update 的主動提醒。** 掃描只產生候選；`ProactiveEngine` 對 `kind = connector-update`
套用 §3.0 **完全相同**的判定鏈：`mode` 與 `deliveryKinds` 過濾、`feedback` 抑制、`dnd`／
安靜時段、既有 `fuseWindowMs`／`fuseMaxWakeups`。它**不新增**每日預算、分類配額、冷卻、
TTL、去重窗口、模型 triage 或 idle-checkin 來源（PC-20261111-bot-v2-unwired 已刪除的規則不得
重新接線）；dedupeKey 規則也不變。`connector-update` 沒有缺省 title/body，候選必須自帶非空文案
（§3.0），因此契約不新增可見文案。

## 4. 后台整理（maintainer，S3 后半）

状态 `target`，默认关闭。这一节冻结方案 §3.4 的 maintainer：一个受限的独立后台会话，
对照原始记录整理记忆；它不替模型做分类，也不在用户回合里做。运行、检查、回滚和通知
都由宿主做；模型只负责读写记忆。

### 4.1 会话与权限

- 新增 `maintainer` session kind / principal kind。宿主像其他 Bot 会话一样签发 token 并在
  Worker 里认领（`phone/botClaimSession`），session id 固定为 `gb-maintainer-<…>`；它不是
  主对话、不是 Task、不是 routine，不能复用任何已有会话的凭证。
- maintainer preset（`phone-bot-maintainer`）用 `tools.restrict` 加 guard 限定工具：允许
  `bash`（只为 `phone record search/read`）、`UpdateMemory`、`ReadMemory`、`RecallMemory`；
  可见面 allow-list 在 `agent/created` 时装到该 maintainer Agent 自己的作用域上（不是共享
  preset 作用域），模型看到的 `tools[]` 必须恰好是这四个名字；
  不挂载出站、网页、设备工具、`SendToUser`／`SendToAgent`／`CreateTeammate`、
  `Task`／`AwaitTask`／`StopSubagent`、routine、goal 或卡片工具。guard 对每个调用再按
  bare name 检查一次，restrict 只是可见面。`bash` 实参也必须匹配
  `phone record search|read`，否则 guard 拒绝；这是“能读原始记录”的唯一 shell 能力。
- **与 verifier 共用受限会话机制。** maintainer 和 [v1 §2.8](../v1/README.md#28-task-交付终态与独立验证s3)
  的只读 verifier 使用同一份 `restricted-session` 实现：同一个 guard 函数、同一套
  `session/create` 创建头 + 返回值核对、同一组 `gb-<kind>-` 保留前缀约定、同一份
  “创建时在 Agent 自己作用域装 allow-list”的可见面逻辑，以及 volatile 上下文同一处排除逻辑。
  两者的差别只有 allow-list 与 bash 规则；不存在第二套 guard。受限会话的 `bash` 身份登记以
  已认领的 session token 作为 liveness 证据（按保留前缀解析），不依赖被 allow-list 隐藏的
  `BotVolatileContext`。
- **preset 在 `session/create` 时指定。** 会话控制器在发布 `agent/created` 之前就已经
  解析并挂载 preset，之后再 `agentPresets.select` 会被 `agent-preset/locked` 拒绝。宿主
  必须在创建 maintainer 会话时带 `agentPreset: "phone-bot-maintainer"`，并核对
  `session/create` 返回值里的 `agentPreset`；不一致时 fail-closed，不运行该批次。若传输
  丢了创建头，`agent/created` 仍按 `gb-maintainer-` 前缀选择同一 preset，并同样核对返回。
- **全局兜底 guard。** 只有一个全局 `restricted-session-guard` 行：先按不可变创建头、再按
  保留前缀解析会话，然后在执行点应用对应策略的 allow-list 与 bash 规则。它同时覆盖 verifier
  和 maintainer，覆盖“会话在升级前已创建”或“preset 解析失败但会话仍被复用”的情况；
  `tools.restrict` 只是可见面，执行边界不依赖 preset 是否成功挂载。
- **volatile 上下文。** 两种受限会话（verifier 与 maintainer）都按创建头或保留前缀在
  [v1 §2.8](../v1/README.md#28-task-交付终态与独立验证s3) 的同一处逻辑排除，不注入
  variant/persona/memory/automation。
- maintainer 的回合是 hidden turn，不进入主对话行、不向用户显示过程。它的工具调用和
  结果仍按 P25 记录 durable 事件（`principal.kind = "maintainer"`），供审计与批次检查。
- 会话只用于整理：不与另一个 maintainer 并发、不派 Task、不改 routine 或授权。

### 4.2 写入规则（与主对话相同）

- **版本前提。** 每次写入都带刚读到的 `expected_version`；对不上返回
  `memory-version-conflict`，这一份这次放弃，不重试、不整批失败，下次整理再看。
- **信任由引用推导。** maintainer 的写入 `source.kind = "maintenance"`；`trust` 仍按 §1.5
  从 `evidence` 推导。它不在用户回合里，因此 §1.3 的「回合来源必须是真实用户回合」
  对 maintainer 不适用；写 `user/` 的边界改为**至少一条引用按 §1.5 推导为 `user`**。
  没有用户引用时只能写 `agent/`。`maintenance` 只是来源，不是更高的信任等级。
- **索引上限。** 两份 `INDEX.md` 仍各 ≤ 1,500 scalar；超限的写入直接拒绝，不是截断。
- **单次改动量。** 一个批次最多改 **12 份文档**、最多写入 **24,000 scalar**（删除的文档
  计 0；同一路径多次写入按最后一个 live 版本计一次）。超过由 §4.4 的机械检查整批回滚。
- **标记矛盾（轻量入口）。** `UpdateMemory` 增加可选布尔参数
  `marked_contradiction=true`（`memory-write-request.schema.json`）。写入成功后宿主追加
  一条 durable `memory.review_requested`，data 为
  `{path, scope, version, evidence}`；写失败不记。这个标记只把路径排进候选，不改变
  本次写入的信任或内容。整理批次处理完这些路径后写 `memory.review_resolved`
  `{path, batch_id, outcome: resolved|uncertain|dropped}`；没有处理的继续留待下次。
- maintainer 写入 `user/` 只有主 Bot 的 maintainer 能做（§4.7）；非主 Bot 的 maintainer
  得到 `memory-scope-denied`。工具失败是终局：不重试、不换路径。
- `evidence` 指向已被 S6 物理抹除的事件时，`UpdateMemory` 返回 `record_erased`
  （[v1 §4.2](../v1/README.md#42-原始记录引用record-reference)），不写入、不降级 trust；
  机械检查也把该引用视为不可解析，整批回滚。

### 4.3 批次

一次运行是一个批次，批次 id 形如 `mm-<uuid 的前 32 位小写十六进制>`。批次核验的 durable
增量（`checks.verification_rechecked`、`verification.findings`、失败码）与质量门槛由
[provenance.md](provenance.md) §6 冻结；旧批次没有 `verification` 是合法，读作「无核验记录」。

- 回合开始前写 durable `memory.maintenance_started`（`memory-maintenance-start.schema.json`）：
  批次 id、触发原因、maintainer session、候选和两条预算。
- 回合期间每次记忆写入事件把 `correlationId` 设为 `memory-maintenance:<batch_id>`；宿主
  由此按事件序号收集本批改动和写入前后的版本，不依赖模型自述。
- 回合结束后先跑 §4.4 的机械检查，再写 durable `memory.maintenance_finished`
  （`memory-maintenance.schema.json`）：状态、改动、检查结果、实际 token、本次改动量、
  失败码和是否发出 held 通知。检查不过时先把本批改动全部回滚，状态写
  `rolled_back` + 失败码；回滚本身冲突时写 `rollback_failed`，冲突路径保留在事件里。
- 用户在主对话开口时取消正在进行的回合：已提交的写入保留；宿主仍对已发生的改动跑
  §4.4 机械检查，通过则状态 `cancelled`（改动保留），不过则回滚后 `rolled_back`。
  被取消没有做完的候选留待下次，不补写“下一步”。
- 回滚使用 §1.2 的 `restore` 语义：每份文档恢复到批次开始时的 live 版本（批次开始时
  `expected_version=0` 的文档则删除），作为新版本写入，`author.kind = "ui"`，
  并写 `memory.maintenance_rolled_back`（`memory-maintenance-rollback.schema.json`）。
  批次开始后被其他写者改过的文档视为冲突：不覆盖，记 `conflicts`，状态
  `rollback_failed`；其他文档照常恢复。
- 回滚目标版本或整条路径已被 S6 物理抹除（载荷已清空）时，该路径**跳过并报告**：
  不写空内容、不复用相邻版本、不重建原文字节，记入 `conflicts`；其他路径照常恢复。
  这和其他写者冲突共用 §4.3 的 `memory.maintenance_rolled_back` 记录，但阅读正文的
  路径与 history 一样返回「不存在/已抹除」，不因回滚把原文复活。

### 4.4 宿主机械检查（不增加模型）

批次结束后宿主逐项检查；任一项不过，整批回滚，模型不参与判断：

1. **引用都能解析。** 本批每个写入版本的每一条 `evidence` 都能按 §1.5 解析、存在且属于
   这个 Bot，并按 §1.5 重新推导出与写入时一致的 trust。
2. **索引在上限内。** 检查结束时 `user/INDEX.md` 与 `agent/INDEX.md` 各自 ≤ 1,500 scalar。
   写入时的拒绝仍然生效，这一条是批次级的复核。
3. **文档不比它引用的原文长。** 对每个非删除的写入版本，如果 `evidence` 非空，正文
   Unicode scalar 数不得超过其**去重后**引用原文的 scalar 数之和；没有引用的文档不做
   这项比较（它是 agent 自己的推断）。原文按宿主记录的规范文本计：session 行取该行
   `data` 的可读文本（`data.content` 或 `data.message.content` 的文本块，其次
   `data.text`／`data.message.text`，都没有则取 `data` 的规范 JSON），event 取该事件
   `data` 的同一规则。
4. **单次改动量有上限。** 本批 live 改动路径去重后 ≤ 12，写入 scalar 之和 ≤ 24,000
   （§4.2 的定义）。

此外，宿主在运行前后各查一次预算（§4.6）：本次 token 超过单次上限的批次按
`maintenance-budget-exceeded` 整批回滚；日报消耗达到上限时不启动新批次。

### 4.5 可见、可回滚、给主对话让路

- 记忆页显示最近一次批次：状态、时间、候选数、改动路径和前后版本、检查结果、失败码，
  以及一个整批回滚按钮（见 `spec/ui/v1/pages/bot-info.md`）。被回滚的批次仍保留为历史，
  不删除事件。回滚入口只对最近一次仍可回滚的批次出现。
- 批次改变了 `user/INDEX.md`、`agent/INDEX.md` 或任一 `user/` 文档时，主对话下一回合
  开头收到**一行** held 通知：`记忆整理：<状态>，更改 N 份文档（path…）。`
  其余情况不打扰；通知文本按 v2 §2.1 的 held 字段转义规则转义。
- **给主对话让路。** 只在该 Bot 主对话空闲（没有进行中或已排队的回合）、没有
  `approval.requested` 待审批、且 App 前台时运行。主对话开始新的用户回合时取消正在
  运行的维护回合；已被取消的候选不算完成，下一次从当前状态重新评估。Task、routine
  和 verifier 的运行不阻止维护，但维护不与主对话争用同一个会话来“排队”。
- **时机（按可得性）。** ① 主对话安静下来且 App 仍存活时（回合结束后至少 60 秒没有
  新的主对话回合）；② App 下次打开且空闲时。充电时的 `processing` 后台窗口目前只登记
  为待 spike：本轮没有注册 `BGProcessingTask` 的宿主入口，WKWebView Worker 在 App 挂起
  后是否还能运行未验证，所以不声称可用，也不在后台启动维护。

### 4.6 触发、候选与预算

**触发**（任一成立；全部不成立不运行）：

- 上次批次结束后新增的 `memory.document_written` + `memory.document_deleted` 事件数
  **> 40**；
- 任一 `INDEX.md` ≥ **1,350 scalar**（硬上限 1,500 的 90%）；
- 有未处理的 `memory.review_requested`（`marked_contradiction` 留下）。

**候选由宿主给出，不全量扫。** 按以下顺序去重，最多 12 个：

| 原因 | 取法 |
| --- | --- |
| `inbox` | `agent/inbox/` 下存在的文档，每个提交会话取一条（Task/routine 的提交）。 |
| `contradiction` | 未处理的 `memory.review_requested` 指向的路径。 |
| `index` | 达到 1,350 scalar 的 `INDEX.md`。 |
| `most-read` | durable `conversation.tool_call` 里 `ReadMemory` 参数路径的调用次数最多的文档。 |
| `most-changed` | `memory.document_written` 次数最多的文档（最近一次批次之后也算）。 |
| `least-verified` | 带 evidence、但最近一次成功批次没有核验过、或最后更新时间最老的文档。 |
| `overlong` | 正文 > 4,000 scalar 的文档。 |

同一路径多个原因合并，最多保留 4 个原因。索引和 inbox 永远在候选里；候选不保证每次
都被修改。

**预算（2026-11-16 修订，G-1 r10）。** 单次运行 **400,000 token**、每个 UTC 自然日
**1,000,000 token**（输入 + 输出 + cache read + cache write，以 LLM 账本为准）。维护回合的账本
`purpose` 是独立值 `memory-maintenance`；日报只统计这个 purpose。预算耗尽时触发条件再满足也不启动，
在记忆页显示“今日整理预算已用完”，不伪造一次运行。

- **证据**：真实 production assembly（M `b48ba1a53`/`571a3a793` + K L4 + P delta，real upstream，
  2 场景×repeat2，4 个真实批次实测）单批 **126,451–373,938 token**（含 cache read/write），
  同日 4 批合计 **902,962**；r9 的 160k/512k 仍把 3/4 批 `maintenance-budget-exceeded`
  整批回滚（4/4 checks 通过、verification blocking=0，只有预算失败）。r10 取单批最大值约 +7%
  （400k）与同日 4 批约 +11% 余量（1M）。
- r9 依据的 106k/183k 是**加入候选核验材料之前**的旧观测；真实维护循环会读取更多记录，预算以新
  实测为准，不静默截断批次。
- **tokens_used 必须是本批真实用量**：写 `memory.maintenance_finished` 前，宿主按本批窗口/维护
  session 汇总 LLM 账本（含 cache read/write）；`tokens_used=0` 只有在整批没有模型调用（例如首个
  请求前取消）时才合法。拿不到账本 → 整批失败码 **`maintenance-usage-unavailable`**，不写成功、
  不把 0 当成本。
- 触发条件、默认关闭、开启门槛不变；预算不是质量门槛的替代，超过新预算仍按失败记录，不截断批次。
- 若连续 2 个真实批次超过 run 预算 80%，或某 UTC 日超过 daily 预算 80%，下一 revision 必须按新
  实测重评（不静默调回、不截断）。

### 4.7 多 Bot 分工

- 每个 Bot 有自己的 maintainer 会话和批次；它只整理自己的 `agent/`。
- 共享 `user/` **只由主 Bot 的 maintainer 整理**。非主 Bot 的 maintainer 候选里不出现
  `user/`，它的写入被 `memory-scope-denied` 拒绝；用户看到的批次也标出
  `user_scope_owner=false`。
- 多 Bot 同时空闲时，各 Bot 的维护互不阻塞；同一份 `user/` 仍由版本前提保证只有一个
  作者能写成功。

### 4.8 默认关闭，凭证据开启

- 设置开关默认 **关**。存储 key 为 `phone-dsh.bot.memory-maintenance.v1`，值为
  `{enabled, runTokenBudget, dailyTokenBudget}` 的 Codable JSON；缺失时
  `enabled=false`、预算取 §4.6 的值。所有 Bot 共享这一份开关。
- 开启条件写进契约，不在代码里自行放开：
  1. 评测场景「埋入一条与记录矛盾的记忆」运行后，该记忆被修正，或被标为不确定并同时
     保留两种说法和各自的引用；
  2. 既有 E01（压缩后回忆）和 E02（记忆更正）不因维护开启而退步；
  3. 每次运行的成本可从账本量化（purpose = `memory-maintenance`，单次与每日预算可见）。
- 没有满足三条证据前，生产默认保持关闭；本修订只提供 mock 自检和手动运行入口。

### 4.9 一致性向量

`memory-maintenance` golden 固化本节的批次形状、机械检查正反例、候选上限、跨 Bot
`user/` 拒绝、单次改动量上限和回滚记录。Python 校验器实现与宿主相同的检查规则；
`spec/bot/v1/tools/validate_vectors.py` 调用 v2 校验入口，因此 `phone-spec` 同时覆盖。

## 5. 一致性向量

`golden/` 覆盖 `memory-document`（含 `review` 正反例）、`memory-write`（含引用时间与 `memory-review-invalid` 正反例）、`memory-read`／`memory-recall`（含 `review` 与 `evidence_status` 期望值）、
`memory-injection`、`memory-migration`、`memory-legacy-fact`、`memory-maintenance`、
`wake-routine`、`held-inbox` 及其合并覆盖文件；旧 fact 形状只保留为迁移输入
（`memory-legacy-fact`）。
`routine-notification` 是本目录新增的 phoneDSH-owned 向量，覆盖正常、安静时段延后、紧急绕过和
四类非法输入。
`golden/routine-document.json` 是 phoneDSH 新增的 routine snapshot 向量（CCR-7），由 Swift
encoder 产生，覆盖 new／deferred／started／needs-reconciliation／deleted；它没有上游对应文件，
也不参与 v1 的导出器 manifest。
`golden/connector-cursor.json` 是 §3.3.2 的 phoneDSH 新增向量：首次建立不產生 `connectorUpdate`、
增量、無變化、GitHub 只有 `lastModified` 改變時不產生更新、cursor 回退與損壞的重設規則，以及
Gmail 字串／GitHub `{since,lastModified}` 物件的 schema 正反例；`spec/bot/v2/tools/validate_vectors.py`
用它重算 cursor 記錄與 `emitConnectorUpdate`，並做 mutation 自檢。`held-inbox.phone.json` 另新增
`connectorUpdate` 的 Gmail／GitHub 正例與無效例（超過 20 項、unknown connector、含正文、`count`
與 `items` 不一致等）。
`held-inbox.phone.json` 的 `upstream` 字段仍指向 `held-inbox.json`，合并语义与
[v1 §8.1](../v1/README.md#81-上游导出与-phonejson-覆盖) 相同：对象按键合并，数组按
`name`／`id`／`nonce`／`action.nonce` 追加或替换，覆盖文件不能删除上游用例。
`golden/proactive.json` 是 §3 的 phone-only 向量（`upstream: []`）：覆盖有效/错误设置与
时区/时间回退、off/would/on 三模式、routine-held/quiet 优先级、DND 与安静时段、显式 reminder
例外、保险丝第 4/5 次边界、`deliveryKinds` 过滤、投递失败/不可用、dedupeKey 的替换与回退、
通知文案截断、非法候选、`connector-update` 的 did 与 quiet-hours skip、以及 routine-due 的
“不是 proactive／不消耗保险丝”跨路径断言。
`spec/bot/v2/tools/validate_vectors.py` 用 §3 的参考判定链逐条复算期望 decision，并对
settings、fuse、deliveryKinds、投递失败、dedupeKey 和 routine-due 做 mutation 自检；
Swift `Tests/PhoneDSHBotTests/Proactive/ProactiveVectorTests.swift` 用真实
`ProactiveSettings`／`ProactivityPolicy`／`ProactiveEngine`／`RoutineScheduledNotification`
读同一份文件，不手抄案例。

从仓库根运行：

```bash
python3 spec/bot/v2/tools/validate_vectors.py
```

`spec/bot/v1/tools/validate_vectors.py` 也会调用同一个 v2 校验入口，因此 `phone-spec`
阶段同时覆盖两棵树。重跑上游导出器不会再读写本目录；`--out spec/bot/v1` 的产物里
不包含上面这些文件名，manifest 也只列 v1 剩余的文件。

### Process-local presence isolation

The host writes and the Bot runtime reads a process-local foreground/keep-alive
snapshot. The fields keep their existing meanings and defaults. `context()` returns
one coherent pair and updates are synchronized across actors; no wire, persisted
representation, or cross-device synchronization is introduced. This actor-neutral
boundary and source-compatibility decision are recorded in
[PC-20261116-bot-presence-isolation](../../../docs/protocol-changes/PC-20261116-bot-presence-isolation.md).

### Actor-neutral rebind helper

The Swift host's rebind driver keeps its existing sequential decisions, per-unit
failure outcomes and cancellation short-circuit while accepting Sendable candidates
and asynchronous Sendable callbacks. App-specific actors are entered by the
callbacks. This is a Swift source migration, not a wire or storage change; the
compatibility decision and acceptance are in
[PC-20261116-bot-rebind-isolation](../../../docs/protocol-changes/PC-20261116-bot-rebind-isolation.md).

### Actor-neutral worker recovery

The Swift recovery scheduler serializes worker replacement and its bounded retries
on its own actor; phase updates are delivered in order to the application's actor.
Its cancellation, readiness and stale-completion rules are unchanged. This is a
Swift source migration, with compatibility and tests specified in
[PC-20261116-bot-recovery-isolation](../../../docs/protocol-changes/PC-20261116-bot-recovery-isolation.md).
Unit startup is also lifecycle-fenced: detach or a newer start invalidates older
suspended startup before it can start further services or publish itself running.
