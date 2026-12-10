# Native Android MCP endpoint

The optional `PhoneDSHConfiguration.nativeMCP` serves `/mcp/native` directly on
the existing authenticated origin. This additive HTTP endpoint changes no
binary channel frames. `PDSH_PHONE_MCP_URL` and `PDSH_PHONE_MCP_TOKEN` select
the existing official `mcp-phone` Worker plugin. Only this exact same-origin
path bypasses `/v1/http`; authorization and `X-PDSH-Idempotency-Key` are preserved.

The native environment has one owner. When the App runs the Bot runtime, the Bot
MCP listener is the Worker's only `phone` server and `PhoneDSHHost` must keep the
App-supplied Bot URL instead of replacing it with `/mcp/native`. The Bot server
forwards non-Bot `tools/list` and `tools/call` in-process to the same native MCP
handler, so the Worker sees both tool families under one namespace (see
[bot/v1/mcp-endpoint.md](../bot/v1/mcp-endpoint.md)). `/mcp/native` remains
available for direct callers. Only a native-only configuration (no App-supplied
`PDSH_PHONE_MCP_URL`) keeps the legacy `/mcp/native` Worker environment.

The native server accepts single JSON-RPC POST requests (`initialize`, `ping`,
`tools/list`, `tools/call`) and notifications (`initialized`, `cancelled`).
Notifications receive empty 202 responses; GET receives 405 (no SSE stream).
Tool calls are rejected with 503 when admission is closed; cancellation remains
available while draining. Host shutdown cancels and settles pending native work.

`PhoneDSHADB` serializes Android operations and uses a dedicated persistent
receipt store, rather than the exec ledger, keyed by the journal's opaque
`X-PDSH-Idempotency-Key` header. It synchronizes an intent before device dispatch,
replays completed results and refuses unresolved/evicted outcomes without
repeating side effects. The fingerprint binds tool name, arguments and native
endpoint. JSON-RPC IDs are used only for response correlation and cancellation.
The existing tool journal remains the Worker/session recovery authority.
This is crash recovery, not an atomic transaction with the Android device.

The HTTP golden example is [golden/native-mcp/tap.json](golden/native-mcp/tap.json).
Package management vectors are [golden/native-mcp/package-management.json](golden/native-mcp/package-management.json).
The tool catalog contains 26 Android tools. Application mutations use the
current foreground Android user unless an explicit numeric `userId` is supplied.
`android_install_apk` requires `source=workspace|device` and an absolute `apkPath`.
Workspace paths are confined to `/dsh/workspace`, with no symlinks; their required
SHA-256 must match the copied host bytes before any ADB connection is opened.
This content check rejects stale materialization without claiming a WAL barrier.
Workspace files are regular APK/ZIP files, 4 bytes–128 MiB. Their bytes bypass
JSON and stream as shell_v2 stdin into `pm install -S <size> -`, with ADB WRTE
backpressure, a final close-stdin frame and a 120-second execution deadline.
The JSON request remains limited to 16 KiB. Remote-device paths never resolve
against the iPhone workspace. Install, uninstall and clear require both a zero
exit status and the package manager's `Success` acknowledgement.
See [Android ADB](../../docs/android-adb.md) for limits and tools.

`android_connect` accepts `host` and optional integer `port` (default 5555),
validates and persists an enabled target before checking model/OS/display. It
works while control is disabled, is serialized with other operations and uses
the same receipt rules. Failed connection checks retain the saved target.

Host status: the iOS host (`Sources/PhoneDSHADB`) and the Android host
(`android/net/src/main/kotlin/com/phonedsh/adb`, mounted by `WebViewEngine` behind
the loopback token gate and D14 admission) serve the same 26 Android tools, the
same receipt rules and the same `initialize` answer. `tap.json`, `connect.json`
and `package-management.json` run through both servers. The Android host does
not advertise accelerator `adb`, so the Worker file transfer bridge below and
`file-transfer.json` are iOS-only; the tool descriptions and `instructions`
still name the iPhone and that bridge (open request in
[PC-20261108-android-adb-host](../../docs/protocol-changes/PC-20261108-android-adb-host.md)).

## Worker ADB file transfer bridge

The host advertises accelerator `adb`. Worker commands `adb push LOCAL REMOTE`
and `adb pull REMOTE [LOCAL]` dispatch `argv=["adb","--pdsh-v1",
"push"|"pull",absoluteLocalPath,absoluteAndroidPath]` over the normal
revision-fenced, journaled exec bridge. Pull stdout uses the existing SCP NDJSON
file/data/end records; the Worker owns committing the destination via VFS/WAL.
Push reads a regular non-symlink workspace file and sends bytes as shell_v2
stdin into a temporary sibling, then renames it only after the byte count check.
Workspace transfers are bounded by the host device file budget, at most
128 MiB/120 seconds. `/dsh/transfers/NAME` uses the separate native on-disk store
under Documents/adb-transfers, up to 1 GiB/3600 seconds. The native transfer route
streams FileHandle input/output in bounded shell_v2 frames and returns only a
completion message, without SCP records or VFS writes. Native pulls commit a
sibling temporary file by rename only after success and fsync; failure removes
the partial. Pull without a local operand defaults to the native store.
Only individual regular files are supported. No native writes to the derived
workspace and no automatic side-effect retries are permitted.

`adb stat /dsh/transfers/NAME` dispatches
`argv=["adb","--pdsh-v1","stat",absoluteLocalPath]`. Its stdout is JSON:
`{"status":"running","path":"..."}` while a native transfer owns the path,
or `{"status":"saved","path":"...","size":N}` for a committed regular file.
Missing files return nonzero. Status does not require an Android connection.
Concurrent native transfers to the same local path are rejected before dispatch.
The app sets the independent Worker shell backstop to 3600000 ms; caller
timeouts/abort signals remain authoritative. Normal action replies summarize
the result and location; raw logs and repeated failure explanations are omitted
unless requested.

## BLE tools (implemented on iOS)

The existing authenticated native MCP endpoint may additionally expose `ble_devices`, `ble_read`, `ble_alert`, `ble_link_tools`, `ble_link_call` and `ble_link_result`. These are additive tool names; older servers do not advertise them. Device scans and connection require user action; per-tool grants follow [BLE Link](../device/v1/ble-link.md) rule 6 (the iOS app trusts a board the user connected: its tools are allowed until the user revokes one). The Link call and result semantics, bounded frames, per-connection grants and side-effect journal rules are defined by [BLE Link](../device/v1/ble-link.md). An Immediate Alert write has no execution acknowledgement and is reported as submitted, never applied. Uncertain effects must not be automatically replayed. Android tools remain available on the same endpoint.

`ble_link_tools` returns one JSON object. `tools` is the device's advertised tool list. When the device has a
negotiated Link, the object also carries two additive members for the
[device panel descriptor](../device/v1/device-panel.md): `device_id`, the Link device ID exactly as the device
returned it (the value a descriptor's `device_id` must equal), and `panel_path`, the workspace-relative path the
host suggests for that descriptor, `device-panels/<name>.json`. `<name>` is the Link device ID when it is 1–64
ASCII letters, digits, `_` or `-`; otherwise the first 16 lowercase hex characters of its UTF-8 SHA-256, so
device-supplied text never becomes a path component. Both members are absent without a negotiated Link; a
consumer that does not know them ignores them. The path is a naming convention only: adoption evaluates the
file's content. The tool's description tells the model the descriptor shape and that only the user can adopt it.

Status: implemented by the iOS host (`Sources/PhoneDSHBLE/DeviceMCPServer.swift`), verified by
`golden/native-mcp/ble-devices.json`, `BLEDeviceMCPTests` and `DeviceMCPNativeRegressionTests`; the
Android host does not serve these tools. The composed server answers `tools/call` for `ble_*` names and
cancel notifications for its own BLE requests; every other request is delegated unchanged to the Android
tool server, so the Android tool names, order, descriptions, schemas, errors and loopback admission are
identical to an endpoint without BLE tools. The BLE tools are listed after the Android tools. `initialize`
reports `serverInfo` `{"name":"phone-dsh-devices","version":"1.1.0"}` with the same protocol versions and
capabilities; clients must not key behaviour on `serverInfo`. Device tasks and identity proof are not
exposed here (see [task delegation](../device/v1/task-delegation.md), `target`).

The [device panel](../device/v1/device-panel.md) (`target`) is a second caller of the same Link tools from native
UI. It adds no tool, argument or result to this endpoint and does not change the catalog above. Panel calls and
`ble_link_call` share one admission point per device ([BLE Link](../device/v1/ble-link.md) "Link 调用准入", `target`);
panel calls are not reported to the agent.

## iPhone agent tool (implemented on iOS)

The same endpoint may additionally list `iphone_agent_run`, after the BLE tools. It is
additive; older servers do not advertise it. Input is `{"task": string}` (1–8192 UTF-8
bytes, no other keys). It runs one UI-Venus task on this iPhone through a TonoLink
board ([tonolink-board.md](../device/v1/tonolink-board.md)) and returns the model's
answer, `finished`, the executed steps and seconds as JSON text. These diagnostic fields
remain available to the tool consumer but are not user-facing task summary material. After a
task, the calling model must report the answer or concrete blocker in one short sentence;
omit step counts, durations, `finished`, model self-assessment and UI navigation details.
`isError` is true with
`status` `invalid_arguments`, `journal_key_required`, `idempotency_conflict`, `busy`,
`outcome_unknown`, `timeout_outcome_unknown` or `cancelled_outcome_unknown`, always with `automatic_retry: false`.

The call requires the existing idempotency key (`X-PDSH-Idempotency-Key`). A receipt keyed
by its SHA-256 is written before the phone is touched; a repeat of a finished key returns
the stored result, a different task under the same key is `idempotency_conflict`, and an
interrupted run is `outcome_unknown` and is never replayed. One task runs at a time.
`initialize` appends the tool's usage note to `instructions`; `serverInfo` is unchanged.
LED and other board tools stay on `ble_link_call` (BLE Link profile).

With the Bot runtime the Bot listener forwards `iphone_agent_run` like every other native
tool, to the same server instance (`PhoneNativeMCP.server`), so both paths share one receipt
store and one in-flight guard.
A UI task routinely runs longer than a minute; over the Bot listener a call still running after
5 s is answered as an SSE stream with keepalives ([mcp-endpoint.md](../bot/v1/mcp-endpoint.md)
§2), so the 60 s idle limits on the way do not fail it. The iOS host's `/mcp/native` route applies
the same rule to one non-batch JSON-RPC `tools/call` whose `Accept` explicitly lists
`text/event-stream`: unanswered after 5 s it switches to `text/event-stream` with a
`: keepalive` comment every 15 s and answers the eventual result as one `event: message` frame,
and a client disconnect cancels the HTTP peer without cancelling the tool execution (the receipt
stays authoritative). The Android host still answers `/mcp/native` with one buffered JSON body,
so GAP-36 stays open for it. Neither end lengthens the 60 s idle limits.

Status: implemented by `Sources/PhoneDSHVenus/IPhoneAgentMCPServer.swift`, verified by
`IPhoneAgentMCPTests`; the Android host does not serve it.

### Current output-volume tasks

For an `iphone_agent_run` task that says only “phone volume”, the target is the
current media/output volume in iOS Control Center. “Turn it up/down a little”
means one modest change, approximately 10 percentage points of the visible
slider range. A requested percentage is an approximate slider target; “mute”
means move this slider to 0% and does not toggle Silent mode or change ringer
and alert volume. Do not substitute the media slider for an explicit request to
change ringer/alert volume or Silent mode; clarify the requested control.

The task uses the existing UI-Venus screenshot and TonoLink screen/HID path to
operate the visible system slider. It must inspect a fresh screenshot before
acting and request another screenshot after the gesture. Report completion only
when that screenshot visibly confirms the target; if the phone is locked, the
control is unavailable, or the result is unclear, ask the user or report the
limitation. Do not use private system-volume APIs. An uncertain adjustment is
not replayed, under the existing receipt and `automatic_retry: false` rules.
The MCP method, tool name, input/output shape, errors, deadline and receipt
semantics remain unchanged.
Shared task and invalid-argument examples are in
[`golden/native-mcp/iphone-agent-volume-policy.json`](golden/native-mcp/iphone-agent-volume-policy.json).

## Built-in browser tools (implemented on iOS and Android)

The existing authenticated `/mcp/native` endpoint (and the Bot MCP listener forwarding to it)
may additionally expose an additive family of 20 built-in browser tools controlling a hidden,
persistent-session native WebView environment (`WKWebView` on iOS, Android System `WebView` on
Android) combining Via Browser's lightweight single-canvas UI with ego-lite's semantic page
control model:

- Navigation & waits: `browser_navigate`, `browser_back`, `browser_forward`, `browser_reload`,
  `browser_wait_for` (wait for `selector`, `urlContains`, JS `expression`, or bounded delay)
- Inspection: `browser_snapshot` (`scope`: `viewport` | `full_page`; returns active tab metadata,
  bounded visible text, `moreBelow` flag, and visible interactive elements tagged with ephemeral
  `@1`..`@N` refs), `browser_screenshot` (returns an MCP `image` block plus page metadata text)
- Interaction: `browser_click`, `browser_fill`, `browser_press`, `browser_select_option`,
  `browser_scroll`, `browser_fetch` (runs in-page `window.fetch` using the page's logged-in
  cookies), `browser_eval`. Element targets accept `@N` / `ref=N` snapshot refs, `text=...` /
  `text="..."`, `loc=role:<role>[name='...']`, `loc=href:...`, `xpath=...`, or CSS selectors
  (including open shadow roots).
- Tabs & session: `browser_tabs`, `browser_new_tab`, `browser_switch_tab`, `browser_close_tab`,
  `browser_clear_data`
- Human handoff: `browser_handoff` (`{reason, url?, tabId?, timeoutSeconds?}`)

Isolation and security boundaries:
- The built-in browser uses an isolated WebView instance with zero host JS bridge handlers
  attached and no `file://` or `content://` access.
- Both tool arguments (`browser_navigate`, `browser_new_tab`, `browser_fetch`, `browser_handoff`)
  and WebView navigation delegates MUST reject non-HTTP(S) schemes (other than `about:blank` or
  same-origin relative paths for `browser_fetch`) and loopback/unspecified hosts (`localhost`,
  `*.localhost`, `localhost.localdomain`, `127.0.0.0/8` including shorthand/octal/hex/decimal
  IPv4 forms, `0.0.0.0`, and every IPv6 literal parsed canonically — blocking unspecified `::` /
  `0::0`, loopback `::1` / `0::1` / `0000::0001`, IPv4-mapped/compatible loopback and unspecified
  addresses such as `::ffff:127.0.0.1`, `::ffff:7f00:1`, `::127.0.0.1`, `::ffff:0:0`, and any
  unparsable `:` literal), preventing untrusted pages from reaching phoneDSH's loopback origin or
  `/mcp/native`. Shared policy vectors live in
  [golden/native-mcp/browser-url-policy.json](golden/native-mcp/browser-url-policy.json).
- DNS rebinding boundary: on Android, `WebViewClient.shouldInterceptRequest` (running off the UI
  thread) resolves non-literal hostnames and rejects requests if any resolved `InetAddress` maps
  to a blocked loopback or unspecified address. On iOS, `WKWebView` / `WKNavigationDelegate`
  evaluates host strings only and exposes no pre-connect resolved-IP hook; a public DNS name that
  rebinds to loopback is therefore a known iOS WebKit limitation (mitigated in depth by the
  loopback server's per-run Bearer token and strict origin/egress checks).
- Password protection: `browser_snapshot` masks `input[type=password]` values as `••••••`, and
  `browser_fill` refuses `input[type=password]` targets (both selector-level and runtime DOM
  check, returning `status: "password_field_blocked"`) and directs the agent to call
  `browser_handoff` so the user enters credentials directly.
- Bot runtime approval policy (frozen in
  [bot/v1/golden/tool-effects.phone.json](../bot/v1/golden/tool-effects.phone.json), `browser-mcp-v1.3`):
  - **Auto (`policy: "auto"`, no card — 19 tools)**:
    - Read-only / inspection / navigation / handoff (`mutability: "read"`): `browser_snapshot`,
      `browser_screenshot`, `browser_tabs`, `browser_wait_for`, `browser_back`, `browser_forward`,
      `browser_reload`, `browser_scroll`, `browser_switch_tab`, `browser_handoff`.
    - Page navigation, interaction, script, and in-page fetch (`mutability: "write"`):
      `browser_navigate`, `browser_new_tab`, `browser_click`, `browser_fill`,
      `browser_select_option`, `browser_press`, `browser_close_tab`, `browser_fetch`,
      `browser_eval`.
  - **Ask every time (`policy: "ask"`, `mutability: "destructive"`, no `grantResource` /
    `alwaysScope: "none"` — 1 tool)**: `browser_clear_data` (clears saved browser cookies or all
    site data and signs the user out of logged-in sites).
- The browser stays hidden off-screen by default while retaining persistent cookies, web storage,
  and live tabs; opening it from Settings or a handoff card attaches the same live WebView
  without reloading, and closing returns it off-screen without destroying session state.
- `browser_handoff` surfaces an interactive handoff card in the active chat (`打开浏览器`,
  `已完成`, `取消`) and blocks until the user completes or cancels (or timeout/MCP
  `notifications/cancelled` arrives), returning `{status: "completed"|"cancelled"|"timeout",
  tabId, url, title}`. Long waits over the Bot listener and over the iOS `/mcp/native` route rely
  on MCP SSE keepalives ([mcp-endpoint.md](../bot/v1/mcp-endpoint.md) §2); the Android
  `/mcp/native` buffered route remains subject to GAP-36.
- Operations are serialized inside the browser server; cancellation via `notifications/cancelled`
  aborts the active browser request cleanly.

Status: implemented on iOS (`Sources/PhoneDSHLoopback/{BrowserURLPolicy,BrowserToolCatalog,BrowserMCPServer}.swift` +
`examples/probe-app/PhoneDSHProbe/AppBrowserController.swift`) and Android
(`android/net/src/main/kotlin/com/phonedsh/browser/{BrowserUrlPolicy,BrowserToolCatalog,BrowserMcpServer}.kt` +
`android/app/src/main/kotlin/com/phonedsh/probe/browser/AndroidBrowserHost.kt`), recorded in
[PC-20261209-browser-mcp](../../docs/protocol-changes/PC-20261209-browser-mcp.md).

## MCP egress capability (phoneDSH App/Worker)

The `/mcp/native` route above bypasses `/v1/http`; it is not gated by the MCP egress token. Every other exact MCP route (the four Bot paths and each user-configured connector in `PhoneMCPAccessSettings`) travels through `/v1/http` and requires `X-PDSH-MCP-Egress` equal to the host-generated `PDSH_MCP_EGRESS_TOKEN` before the host resolves or injects a credential. Missing, empty, wrong, placeholder and case-shifted values answer HTTP 403 with `X-PDSH-Proxy-Error: mcp_egress_forbidden` and body `{"error":{"code":"mcp_egress_forbidden","message":"the MCP egress credential is missing or invalid"}}`; no credential is resolved, no upstream request is made and nothing is logged. The header is stripped before the upstream request. The host keeps the raw value in memory only; the Worker receives it through `?env=` for its trusted MCP clients, and model-written subprocesses cannot read it because names containing `TOKEN` are scrubbed. Owning endpoint clauses: [bot/v1/mcp-endpoint.md](../bot/v1/mcp-endpoint.md) §1.1; phone-only vectors: [mcp-egress.phone.json](../bot/v1/golden/mcp-egress.phone.json). Android and HarmonyOS have no Bot runtime and do not implement this extension (`not started`).
