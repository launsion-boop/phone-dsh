# `/mcp/native` 的长 `tools/call`：同一条 SSE／keepalive 规则（P05，GAP-36 的 iOS 一半）

```yaml
change: PC-20261210-native-mcp-long-call-sse
contracts: [P05]
status: implemented
breaking: false
version_decision: No new route, JSON-RPC method, header, environment variable or wire frame. `/mcp/native` answers a qualifying single `tools/call` in MCP Streamable HTTP's SSE form with keepalive comments, using the rule and cases already frozen in spec/bot/v1/mcp-endpoint.md §2 and spec/v1/golden/mcp-long-call/cases.json. Every other request keeps its JSON answer byte for byte; the 60 s idle limits are unchanged.
base: dd9300ca8
contract_revision: spec/bot/v1/mcp-endpoint.md §2 "Long tool calls" + spec/v1/golden/mcp-long-call/cases.json; spec/v1/native-mcp.md iPhone agent tool; spec/README.md GAP-36 @ this commit
```

Protocol impact: P05; P09: none — no page, copy or UI fact changes; P03: none — the tool execution and its receipt are untouched, only the HTTP answer form changes and `Task.checkCancellation` now propagates on three existing 5 ms polling loops; P04: none — the Worker bridge and `postMessage` surface are untouched; P12: none — no FFI/JNI/package changes

P05 — the iOS `/mcp/native` route now answers a long `tools/call` with SSE keepalives instead of one buffered JSON body, which is exactly what [bot/v1/mcp-endpoint.md](../bot/v1/mcp-endpoint.md) §2 already requires of the Bot listener. GAP-36 stays open for the Android host, which still returns one buffered body.

## 1. 识别与角色

- **Trigger → 现况 → 期望.** iOS 上一条只经 `/mcp/native`（不经 Bot listener）的原生工具调用运行超过 60 s 时，链路上的两个空闲限（host 出口对 loopback 的 60 s `-1001`、Worker llm-bridge 的 `PDSH_DELIVERY_TIMEOUT`）先到，模型把成功的调用读成超时。期望：与 Bot listener 相同的规则——5 s 内没答完就转 SSE 并发 `: keepalive`，结果到达时作为一个 `event: message` 帧送出。
- **Roles.** 单一 agent 兼 coordinator／contract owner／implementer／reviewer（AGENTS.md §3）。
- **Ends.** Producer：iOS `Sources/PhoneDSHLoopback/LoopbackServer.swift` 的 `/mcp/native` 路由 ＋ `NativeMCPStreaming`（`Sources/PhoneDSHLoopback/NativeMCP.swift`）。Consumer：MCP Streamable HTTP 客户端（MCP SDK `StreamableHTTPClientTransport` 本就接受 POST 的 SSE 响应）；中转的 host 出口与 llm-bridge 不改，只按到达字节计空闲。Android `NativeMcpServing` 不在本次变更内。

## 2. Delta

| 项 | Before → After |
| --- | --- |
| `POST /mcp/native`，单个非批量 JSON-RPC `tools/call` 带 `id`，`Accept` 显式含 `text/event-stream`（`q=0`、`*/*`、`text/*` 不算），5 s 内未答完 | 等结束后一次 JSON → 5 s 时先回 `200 text/event-stream`（`Cache-Control: no-store`、`Connection: close`，无 `Content-Length`），每 15 s 一行 `: keepalive`，最终帧为 `event: message` + 一行 `data:`（JSON-RPC 响应压成单行），然后关闭连接。 |
| 5 s 内完成 | 不变：`200 application/json`，原 body。 |
| 其他方法、若干批量请求、无 `id`、`Accept` 不含 `text/event-stream` | 不变：原缓冲 JSON 路径。 |
| 客户端在流中断开 | 新增：HTTP peer 立即视为关闭（取消读/写与 keepalive），工具执行不被取消——收据仍是权威，`LoopbackServer.stop()` 仍会 `cancelPendingOperations()`。 |
| 决策表 | 与 `spec/v1/golden/mcp-long-call/cases.json` 同一份向量（`streamsLongCall`），不另立第二套规则。 |
| 总时限 | 不变：Worker 的 `toolCallTimeoutMs` 130 s，60 s 空闲限不变。 |

同时修的三处稳定性问题（同一 P05 出口，无契约变化）：`HTTPTransport` 的读路径改成一个串行化的在途 `receive`（≤64 KiB 预读缓冲 + peer-close 观察者），保证 SSE 期间观察断开不会偷走管线里下一个 keep-alive 请求的字节；`ChannelServer.flushSatisfiedBarriers` 循环到没有新的可满足屏障为止，`waitUntilAcked`／`requires_mseq` 的 5 ms 轮询改为 `try await Task.sleep` 并响应取消；`roundTripSamplesMillis` 上限 256 个样本。

## 3. 相容性

| Producer → Consumer | 行为 |
| --- | --- |
| 新 iOS host → 现有 MCP 客户端 | MCP SDK 本就接受 POST 的 SSE 响应；`: keepalive` 是 SSE 注释，解析器忽略；关闭 `Connection: close` 告诉客户端流结束。 |
| 新 iOS host → 不接受 SSE 的客户端 | 仍是 JSON，和以前一样会在长调用上超时（不改变既有失败面）。 |
| 旧 host 客户端 → 新 iOS host | 无变化。 |
| Android host | 未变，仍一个缓冲 JSON body；GAP-36 对它保持 open。 |
| 中途断开 | 调用继续跑完，回执仍是权威；不重放。 |

## 4. 证据

- `swift test --test-product PhoneDSHLoopbackTests` → 145 passed / 0 failed（新增 `NativeMCPSSETests` 与 `LoopbackStabilityRegressionTests`：决策表、`eventFrame` 单行 data、快调用仍 JSON、慢调用 = SSE 头 + ≥1 个 keepalive + 恰好一个 message 事件、客户端断开不阻塞后续请求、管线 keep-alive 两个请求都存活、屏障重入不丢早先未满足的屏障、`waitUntilAcked` 立即响应取消、RTT 样本上限 256）。
- `swift test --test-product PhoneDSHTests` → 620 passed / 1 skipped；`swift test --test-product PhoneDSHControllerTests` → 194 passed。
- `swift build` 与 `swift build -c release` → Build complete（Release 不编译 DEBUG 桥，零代价）。
- 未验证：真机上一次超过 60 s 的 `/mcp/native` 调用（本机只覆盖帧格式与空闲计时器语义）；Android 端 `/mcp/native`；掉电／进程被杀。

## 5. 修订纪录

| revision | 由谁 | 原因 | 通知 |
| --- | --- | --- | --- |
| 1 | chadyi | 初版：iOS `/mcp/native` 复用 Bot listener 已冻结的 SSE 规则与向量；GAP-36 对 Android 保持 open | Android `NativeMcpServing` 实现方；Worker 不变 |
