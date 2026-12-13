# PC-20261213 Xiaozhi MCP access point (iOS)

```yaml
change: PC-20261213-xiaozhi-mcp-access
contracts: [P07, P18, P09]
status: implemented
breaking: false
base: 17d9791b7e0b171019b0e0e4579ef06bd51faf1d
contract_revision: this record (no spec/ file yet; the P07 owner registers it)
```

Protocol impact: P07 (a new outbound connector to the Xiaozhi cloud, §2–§4); P18 (one Keychain
item and one UserDefaults key, §5); P09 (a new 发现 › 连接器 row and page, §6); P26: none — the
seven tools are served to Xiaozhi only and are not in any Bot's tool catalog; P25: none — no new
event type (a task is an ordinary `chat` user action, §4); P27: the target-side `incoming`
agent-comm row is now written for teammate hand-offs (existing direction and record shape, §4).

## 1. Identification and roles

- **Trigger → now → expected:** the owner wants to tell Xiaozhi "have the R&D Bot change this
  feature" and have a DSH Bot do it, without changing Xiaozhi and without a server of our own. Now
  nothing connects DSH Bot to the Xiaozhi cloud. Expected: paste the console's MCP access-point
  address into the phone, turn a switch on, and Xiaozhi can see the team, hand out work, follow it
  and read the result.
- **Coordinator and contract owner:** Claude (this session). **Implementer:** iOS probe app and
  `Sources/PhoneDSHBot/Xiaozhi`. Android: `target` (port after iOS).
- **Producers/consumers:** Xiaozhi cloud (MCP client, unchanged) ↔ phone (MCP server over an
  outbound WebSocket).

## 2. Connection

- The user copies the agent's dedicated address from the Xiaozhi console (扩展能力 › MCP 接入点),
  `wss://<host>/mcp/?token=<token>`. The token is the credential; the console says it lasts one
  year. When the token is a JWT, the page shows its `exp`.
- Accepted input: the first `wss://` run in the pasted text, up to whitespace or a quote. Rejected:
  empty, no address, any scheme other than `wss`, user info in the URL, no non-empty `token`.
- The phone dials out with URLSession WebSocket. "Online" means the first WebSocket ping got a pong.
- Keepalive: WebSocket ping every 25 s; no pong within 20 s closes and redials.
- Redial: backoff 1 s doubling to 60 s; reset after 60 s online. A refused handshake (HTTP status
  ≠ 101) waits at least 300 s, and the page says the address expired when the status is 401/403.
  Returning to the foreground redials at once.
- The connection exists only while the App runs. iOS suspends it in the background and the Xiaozhi
  console then shows the agent offline. This is the documented prerequisite on the page.

## 3. Wire

One JSON-RPC 2.0 message per text frame (binary frames are read as UTF-8). The cloud is the
client; the phone answers:

| Method | Reply |
| --- | --- |
| `initialize` | `protocolVersion` echoes the request (default `2024-11-05`), `capabilities.tools.listChanged=false`, `serverInfo={name:"DSH Bot",version:<app version>}` |
| `ping` | `{}` |
| `tools/list` | the seven tools of §4, no pagination |
| `tools/call` | `{content:[{type:"text",text}],isError}` |
| any other request | error `-32601` |
| a frame that is not a JSON object | error `-32700`, `id:null` |
| notifications, responses | no reply |

Requests are answered concurrently; a slow tool never holds up a ping or another request.

## 4. Tools

Every text is Chinese and short, because Xiaozhi's voice model reads it back. `bot` is a Bot name
or id. Matching order: exact id or name; then a unique match after lower-casing and dropping spaces,
`·-_「」"'` and a trailing `bot`/`机器人`; then a unique containment match. With one Bot it may be
omitted. A miss or an ambiguous match returns `isError` with the names to choose from.

| Tool | Arguments | Does |
| --- | --- | --- |
| `list_bots` | — | visible Bots: name, main, idle/busy, approvals waiting |
| `assign_task` | `bot`, `task` (required) | hands the task over and returns at once: 已派发 (queued behind a busy turn or started) |
| `check_progress` | `bot` | idle/busy; the last Xiaozhi task with its state (queued/running/done/failed); up to 3 approvals waiting; the latest reply (600 characters) |
| `list_files` | `bot`, `path` | read-only listing of the Bot's workspace: folders first, 60 entries, dot-files counted, not listed |
| `read_file` | `bot`, `path` (required), `start_line`, `max_lines` (default 80, cap 200), `tail_lines` (cap 200) | read-only excerpt, 6000 characters at most; binary refused; files over 2 MiB only through `tail_lines` (last 256 KiB) |
| `answer_approval` | `bot`, `decision` (`allow` default / `always` / `deny`; 允许/同意/拒绝 accepted), `index` (1 = oldest waiting) | answers the Bot's waiting approval exactly as the user's tap: a `BotUIUserAction.approval` through the Bot's chat driver, with the row's `digest`; `always` narrows to once when the approval offers no always-scope |
| `scan_devices` | `kind` (`all` default / `tv` / `ble` / `lan`), `query` | one discovery pass (`BotDeviceDiscoveryRequest`, 4 s): connected devices and nearby candidates, 10 of each |

- **Trust (owner decision, 2026-12-13):** convenience first. The access-point connection is the
  trust boundary, so Xiaozhi may answer confirmations and scan devices. Writing and deleting files
  stay closed; a Bot does that inside its own turn, under its approvals.

- **Delivery (owner decision, 2026-12-13): exactly the user's typed input.** `assign_task` sends
  `BotUIUserAction.chat(nonce:botID:text:attachments: nil)` through the Bot's own chat driver, the
  same call the chat box makes. Permissions, approvals, queueing behind a busy turn, the durable
  pending-action outbox and the user row in history are therefore the user's; no prompt wrapper,
  no agent turn, no extra row. The only mark is the nonce, `xiaozhi-<uuid>` (request id
  `user-action:xiaozhi-<uuid>`).
- **History:** the message is the ordinary user row. When its `chatActionNonce` starts with
  `xiaozhi-`, the chat draws 「来自 小智」 under the bubble's lower-right corner. Nothing is
  persisted for this beyond the nonce the user action already carries.
- **Progress:** the last task per Bot is kept in memory only. Its state is read from the Bot:
  busy → running; idle with a reply newer than the task → completed, with that reply.
- **Teammate hand-offs** (not Xiaozhi): the receiving Bot's history now shows the message. The
  host appends one `agent.comm` row with direction `incoming` (row id
  `agent-incoming-<requestId>`, role `user`, `fromAgent` = the sender), as the `BotTeamHost`
  contract allows for the target side, drawn with 「来自 <sender name>」 under the bubble.
  Replies and notifications get no row.
- **Workspace:** the root is the native mirror of the Bot's VFS root
  (`<workspace>/materialized/workspace/.dshbot/agents/<safe id>`, the same tree the Files page
  reads). Absolute paths spelled `/dsh/workspace/.dshbot/agents/<id>/…` are accepted. `..` is
  refused. Symlinks are resolved before the containment check. There is no write or delete tool.
- Approvals waiting: `approval.requested` for the Bot with no `approval.decided`, skipping any
  whose `expiresAt` has passed. Busy: the Bot's started unit reports a main turn in progress.

## 5. Persisted settings (P18)

| Store | Key | Value |
| --- | --- | --- |
| Keychain generic password | service `com.tono.phonedsh.xiaozhi-mcp-endpoint.v1`, account `endpoint` | the full address, UTF-8; `AfterFirstUnlockThisDeviceOnly` |
| UserDefaults | `phone-dsh.xiaozhi.mcp-access.enabled.v1` | **retired**: removed at launch; a saved address is connected |

The address is never logged, never in a report, and never shown whole (the page shows host, path and
the token's last four characters). Removing the address deletes the Keychain item and disconnects;
there is no separate switch. Rollback: an older App ignores both keys. An unparsable stored value reads as "no
address".

## 6. UI (P09)

发现 › 连接器 gains 「小智接入」. Its badge reads 设置, 在线 or 离线. The page is one row and
one footer:

- no address: a paste field with 粘贴 (pastes and connects) or 连接;
- an address: status dot and state (小智已连接 / 正在连接 / reason and retry countdown) over the
  masked address and its expiry, with 重试 when waiting and 删除;
- the footer: where to copy the address, or what Xiaozhi can do plus the keep-DSH-Bot-running
  prerequisite.

In a Bot's history a message said to Xiaozhi, or handed over by a teammate, is a message bubble
with 「来自 <name>」 under its lower-right corner.

## 7. Evidence

- `swift test --filter XiaozhiMCP` covers address parsing and masking, JWT expiry,
  initialize/ping/notifications/errors, the seven tool definitions, name matching, assign, progress,
  answer_approval (allow/deny/range/none/bad decision), scan_devices,
  workspace listing/reading, escape refusals (`..`, VFS prefix, symlink), the caps, and the
  connection loop (refused handshake → 300 s wait → online → answers → stop).
- iOS Simulator build. Not yet tested against the real Xiaozhi cloud or on a phone.
