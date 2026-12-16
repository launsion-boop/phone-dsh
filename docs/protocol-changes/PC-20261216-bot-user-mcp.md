<!-- SPDX-License-Identifier: MIT -->

# Bot 会话可以使用用户配置的 MCP 服务器（P26）

```yaml
change: PC-20261216-bot-user-mcp
contracts: [P26]
status: implemented
breaking: false
version_decision: Additive P26 revision of the Bot tool-surface narrowing (PC-20261111-bot-phone-preset). No wire field, schema, event, Remote method, env var or storage shape changes; the only new surface is an in-process, non-enumerable ownership mark on ToolDefinition objects inside one Worker bundle.
base: 0052441171c162920755b1bd6fec1d6cd0ca11b4
contract_revision: spec/bot/v1/README.md@bot-user-mcp-v1 (§2.8 “已有会话与全局工具行的兼容”)
```

Protocol impact: P26; P13: none — `phone/mcp*` Remote methods and `McpServerView` unchanged;
P10/P11: none — no plugin `protocol.ts`/`types.ts` shape changed (the mark lives in a new
`user-tool-mark.ts`, not on the wire); P05: none — egress admission unchanged (private-LAN
literals were already admitted by PC-20261216-private-lan-egress); P06: none — no host event;
P16: none — no Worker URL parameter, `PDSH_*` env or global.

## 1. 识别与角色

- **Trigger → 现况 → 期望.** 用户在「设置 → MCP」添加 `bani`（`http://172.19.5.164:8767/mcp`），
  设置页连接测试通过（initialize + tools/list 200），`mcp.json` 记录 `enabled: true`，
  但 Bot 会话的模型工具面里没有任何 `mcp__bani__*`，Bot 只能回答“配置在、工具没加载”。
  根因：`narrowBotToolSurface` 的允许谓词只认 `PHONE_NATIVE_TOOLS` 与 `mcp__phone__`，
  `phone-mcp` 挂载在全局 ToolRuntime 的用户 MCP 工具因此被 `tools.restrict` 隐藏、被
  guard 拒绝执行。期望：用户启用的 MCP 服务器工具在 Bot 会话里可见可执行，其余 workbench
  行仍被隐藏。
- **角色.** 本单元兼任 coordinator / contract owner / implementer / reviewer（同一 Worker
  bundle 内两个插件，单人小改动）。
- **Owning contract.** P26：`spec/bot/v1/README.md` §2.8。无 schema/golden（该条款原本也
  没有，回归由 Worker 插件测试承担）。

## 2. 契约 delta

| 项目 | Before → After |
| --- | --- |
| Bot 工具面允许集 | native + `mcp__phone__` → native + `mcp__phone__` + 带用户 MCP 标记的定义 |
| 归属判定 | 无 → `phone-mcp` 在挂载 fiber 的 `tools.register` 代理里给定义加不可枚举属性 `Symbol.for('phone-dsh/user-mcp-tool') = serverName`；Bot 谓词读该标记。不按 `mcp__<server>__` 前缀判断（server 名可含 `__`，且其他全局 `mcp__*` 行不应放行）。 |
| guard | 按名字判定 → 按 `tools.get(name, agent)` 的定义 + 名字判定（同一谓词） |
| 审批/脱敏 | 不变：`mcp__*`（非 `mcp__phone__`）已经走 Bot 审批门 `tool-call`、`redact.ts` 外部结果分类与 `BotRecordService.externalTool`。 |

## 3. 兼容性

| 组合 | 行为 |
| --- | --- |
| 新 Worker（两个插件同包） | 用户 MCP 工具在新建与恢复的 Bot 会话中可见；晚到挂载经 `tools/change` 保持可见可执行。 |
| 部分更新（不可能） | 两个插件同属一个 Worker bundle，随 App 一起发布；不存在新 bot-runtime + 旧 phone-mcp 的生产组合。若出现，结果只是退回旧行为（工具被隐藏），不会更宽。 |
| old data → new | `mcp.json` 不变；已存在的会话在下一次 resume / `tools/change` 时收敛到新面，无需重建会话。 |
| rollback | 回到旧 Worker：用户 MCP 工具重新被隐藏；无数据迁移。 |
| Android / HarmonyOS | 不运行该 Worker 的 Bot 收窄；无需跟进。 |

## 4. 测试与证据

- `plugins/tests/bot-preset-narrowing.test.ts`：带标记的 `mcp__bani__beni_status` 可见且可执行；
  不带标记的 `mcp__foreign__probe` 不可见且执行被拒；`subagent`/`skill`/`list_mcp_resources`
  仍隐藏；会话启动后才挂载的带标记工具可见可执行、不带标记的晚到行仍被拒。把谓词改回旧
  实现时该用例失败（已验证）。
- `plugins/tests/phone-mcp.test.ts`：真实 MCP fixture 挂载后的 `mcp__local__echo/ping` 定义带
  `serverName = local` 标记。
- 未验证：真机上 Bot 对 Beni 机器人的真实调用（依赖用户局域网服务与模型回合）。
