# Gateway security vectors (proto 1)

Status: P0 conformance contract, MIT. Normative, language-independent description of the
security-critical gateway semantics the Kotlin `:gateway` port must reproduce. The executable
oracle is [`golden/gateway/`](golden/gateway), checked by
[`tools/gateway_check.py`](tools/gateway_check.py) against
[`schema/gateway-vector.schema.json`](schema/gateway-vector.schema.json). Swift is the reference
implementation; where this document and a vector disagree the vector is the defect. Six rule
classes: `credential-injection`, `header-strip`, `redirect-scope`, `egress-classification`,
`response-redaction`, `failure-surface`.

## 1. Judging one vector

`{id, rule, kind, input, expect, source}` is one exchange; `source` is the implementing line and
`references` name the Swift assertions that pin it.

- `input.method`, `input.url`, `input.headers` are the Worker `/v1/http` request as the gateway
  sees it. Fixture header names are always lowercase.
- `input.allowlist` holds `allowedUpstreamHosts` entries verbatim: `host`, `host:port`,
  `scheme://host[:port]`, `*`, `scheme://*`, `*.suffix`.
- `input.credential` is what the host `CredentialProvider` returns for the URL scope: `none` =
  `Credential.none` (anonymous), `unavailable` = the provider throws, `bearer` =
  `Authorization: Bearer <value>`, `api-key` = `<header>: <value>`, `headers` = a host-managed map.
- `input.mcp: true` marks a call admitted by the host's exact-URL MCP egress grant; it takes the
  sensitive response path whatever the credential kind is.
- `input.redirects` are the ordered `{status, location}` hops the origin answers; `Location` is
  already absolute. `input.response` is the upstream `status`/`headers`/`body` (or synthetic
  `body_bytes`); `input.quota_bytes` is `responseLogQuotaBytes`.
- `expect.dispatch`: `allow` means every request the exchange implies was sent; `deny` means at
  least one hop was refused. A pre-flight deny sends nothing; a refused redirect sends the hops
  before it and hands the original 3xx back.
- `expect.outbound_headers` are the gateway's request header map for `request`/`redirect-chain`
  (transport-added `Host`, `Content-Length`, `Connection`, `Accept-Encoding` are out of scope) and
  the response headers handed to the Worker for `response` (lowercased, filtered). `expect.stripped`
  lists caller header names removed by name; a value-level drop (the Worker placeholder) or a
  same-name override is not `stripped`.
- `expect.outbound_url` is the last URL actually contacted (`""` for a pre-flight deny).
  `expect.redirects_followed` is the hops re-issued: an `allow` chain follows every hop with
  `final_url == outbound_url`; a `deny` chain stops earlier with
  `final_url == redirects[redirects_followed].location`.
- `expect.body` is exact text; `expect.body_json` is structural equality (member order and
  whitespace in the *input* are insignificant, because the sanitizer re-encodes). Re-encoding
  sorts keys, so the output bytes are reproducible; `expect.body_sha256` pins those bytes.
  `expect.log.recorded` says whether the response log committed; `expect.failure` is the
  `/v1/http` envelope. Every `deny` carries `deny_reason`. `expect.status` is the status handed
  back, `expect.response_headers` a header subset, `expect.upstream_contacts` the calls made.

## 2. Credential injection — `credential-injection`

- **Scope.** The provider is queried with the lowercased host (`service`), the normalized path
  (`audience`), the scheme and the explicit port; query and fragment never participate
  (`Sources/PhoneDSHGateway/ModelGatewayCredentialRouting.swift:26`, `:54`). Input: request URL →
  expect: one provider call for that scope.
- **Injection.** After caller headers are copied, `Credential.apply` sets
  `Authorization: Bearer <value>`, `<header>: <value>`, or every member of a `headers` map
  (`Sources/PhoneDSHAgentCore/Credentials.swift:64`, `Sources/PhoneDSHGateway/ModelGateway.swift:1018`).
  Input: provider value → expect: exactly those outbound headers.
- **Authority.** A caller `Authorization`, `Proxy-Authorization` or
  `X-PDSH-Upstream-Authorization` is dropped before injection; the host value is applied last, so
  it also overrides a caller header of the same name (for example `x-api-key`). The drop is
  counted in `workerCredentialsDropped`, never silent (`ModelGateway.swift:1031`, `:1043`, `:384`).
- **Placeholder.** The value `phone-host-injects-mcp-key` is dropped per value; the header name
  stays and the host map supplies the real value (`ModelGateway.swift:1010`, `:1028`).
- **The Worker never holds the key.** Injection happens inside `makeURLRequest` in the host
  process; no vector may put a host value into the Worker request. Vectors: `gw-cred-001` (key
  injected), `gw-cred-002` (forged caller value overridden and counted), `gw-cred-003` (MCP map). See [official DeepSeek web tools](gateway-official-web.md) for the Android and Harmony credential scope.

## 3. Header stripping — `header-strip`

- **Request denylist** (removed by name): `authorization`, `proxy-authorization`, `host`,
  `connection`, `content-length`, `transfer-encoding`, `accept-encoding`, `expect`, `upgrade`,
  `te`, `trailer`, `proxy-connection`, `cookie`, `cookie2`, `referer`, `referrer`, plus every
  `x-pdsh-*` internal header (`ModelGateway.swift:1007`, `:1031`). Input: those headers → expect:
  absent from `outbound_headers` and listed in `stripped`.
- **Journal key to loopback tool endpoints.** The one `x-pdsh-*` exception: `x-pdsh-idempotency-key` is forwarded only when the upstream host is a loopback literal (`127.0.0.1`, `::1`, `localhost`), i.e. the app's own tool endpoint (the Bot MCP listener forwards native tools that require it, [native-mcp.md](native-mcp.md)); every other `x-pdsh-*` header, and the key to any non-loopback upstream, is still stripped (Swift `ModelGateway.keepsJournalKey`, Android `GatewayRequestHeaders.isDropped(name, targetHost)`).
- **Cookie and Referer.** The Worker's same-origin XHR carries the loopback launch cookie and a
  loopback Referer; they authenticate the local origin, not the upstream, so both are always
  dropped (`ModelGateway.swift:1035`). A host cookie credential is applied later by §2 and is the
  only cookie the upstream sees.
- **`Idempotency-Key`.** Caller-owned: forwarded verbatim, never synthesized, rewritten or
  deduplicated by the gateway; exec dedup is D10's job (`ModelGateway.swift:1031`). No Swift test
  asserts the forwarded value, so `gw-hop-003` is the only oracle for this rule.
- **Default is passthrough.** Only the denylist is removed; an unknown caller header (including an
  authentication-shaped one) is forwarded unchanged. See §9.
- Vectors: `gw-hop-001` (hop-by-hop, `Host`, `X-PDSH-*`), `gw-hop-002` (cookie/cookie2/Referer), `gw-hop-003` (`Idempotency-Key` survives), `gw-hop-004` (journal key survives to a loopback tool endpoint; another `x-pdsh-*` header is stripped).

## 4. Redirect scope — `redirect-scope`

- **Re-authorize every hop.** Before following, the target is checked against the same allowlist
  (rules plus `egressAuthorizer`); a miss returns the 3xx instead of following it
  (`Sources/PhoneDSHGateway/GatewaySession.swift:368`, `:303`). A refused hop is never re-issued and
  receives no credential; the Worker gets the original 3xx (`GatewaySession.swift:362`).
- **Credential scope.** When the request carries a host credential, a hop is followed only if
  scheme, lowercased host, effective port and normalized path all match the origin the credential
  was resolved for; query/fragment are excluded and trailing separators are normalized
  (`GatewaySession.swift:185`, `:373`, `:394`). Same host + different path, port or scheme is
  refused even on the allowlist. Input: hop target → expect: `allow` in the same scope, or `deny`
  + `redirect_scope_mismatch`.
- **Re-apply the credential.** On an in-scope hop the host credential is applied again, because
  URLSession may drop `Authorization` on redirect (`GatewaySession.swift:383`).
- **Anonymous is not pinned.** A request with no secret credential may cross origins when both are
  allow-listed (`GatewaySession.swift:372`, `:388`).
- **Wildcards.** `*` admits any http(s) host on any port; `scheme://*` admits any host under that
  scheme only; `*.suffix` admits the apex and everything below it; an explicit port compares the
  effective port; non-http(s) schemes never match (`GatewaySession.swift:59`, `:63`, `:66`, `:78`).
  `https://*` therefore does not permit an http downgrade: the target is not allow-listed and the
  hop is refused.
- Vectors: `gw-redir-001` (off-list host), `gw-redir-002` (same scope followed), `gw-redir-003`
  (same host, other path), `gw-redir-004` (cross-host mid-chain), `gw-redir-005` (`https://*` +
  http downgrade), `gw-redir-006` (anonymous cross-host allowed), `gw-redir-007` (308, cross-host
  mid-chain, the key stays on the first host), `gw-redir-008` (301, off-list host, one contact).

## 5. Egress classification — `egress-classification`

- **Scheme, verb, and read-body gate (`PC-20261204`).** Only `http`/`https` with a non-empty host, standard verbs (`GET`/`HEAD`/`POST`/`PUT`/`PATCH`/`DELETE`), and bodiless `GET`/`HEAD` are valid; violations fail `invalid_request` (400 `bad_request`, 0 sockets) pre-flight (`ModelGateway.swift:807`).
- **One effective list.** `allowedUpstreamHosts` = model hosts ∪ `network.allow`, blanks dropped; empty denies every host (`ModelGateway.swift:141`, `:148`). An MCP grant is a second exact scheme/host/port/path authorizer (`Sources/PhoneDSH/PhoneMCPAccessSettings.swift:210`, `:250`).
- **Classes (`PC-20261216-private-lan-egress`).** One IP-literal class is exempt from the list: a **private-LAN literal** is admitted for `http`/`https` even when no entry matches. The class is exactly IPv4 `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `100.64.0.0/10`, IPv6 `fc00::/7` and `fe80::/10`, and an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`) whose IPv4 part is in that set. A literal is a strict dotted quad (four decimal parts, each `0` or `1`–`255` without a leading zero) or an IPv6 address in RFC 4291 text form without a zone id; any other spelling (hex/octal/short IPv4, `10.0.0.1.example`, a DNS name such as `printer.local`) is an ordinary host. Loopback (`127.0.0.0/8`, `::1`, `localhost`), `0.0.0.0`, `::`, multicast, broadcast and every public literal are **not** in the class and still need a matching entry. The exemption is host admission only: it confers no credential or MCP grant, does not skip §5.1 write authorization, Task capability or the scheme/verb gate, and redirect hops are re-checked with the same rule. `*` still admits every literal host.
- **Fixture hosts.** Vectors name only `example.invalid`, loopback, private-LAN or RFC 5737 / RFC 3849 documentation literals, never a routable host; class boundaries such as `172.32.0.1` are pinned by the per-platform `PrivateNetworkAddress` boundary tests.
- **Default deny.** Unlisted host → `deny` + `host_not_allowed` before credentials/sockets (`ModelGateway.swift:580`, `:648`).
- Vectors: `gw-egress-001` (`127.0.0.1:7861` hit), `gw-egress-002` (unlisted public), `gw-egress-003` (unlisted loopback), `gw-egress-004` (`https://*`), `gw-egress-005` (port mismatch), `gw-egress-006` (non-standard verb), `gw-egress-007` (`GET` with body), `gw-egress-008` (unlisted RFC 1918 `http` literal admitted), `gw-egress-009` (unlisted IPv6 ULA literal admitted), `gw-egress-010` (unlisted public IPv4 literal denied), `gw-egress-011` (unlisted link-local `169.254.10.20` admitted), `gw-egress-012` (`10.0.0.1.example.invalid` DNS name denied), `gw-egress-013` (IPv4-mapped loopback `::ffff:127.0.0.1` denied).

### 5.1 Bot network-write approval (host composition)

This App seam is not a second wire contract; full rules/vectors are [bot/v1/README.md §2.4](../bot/v1/README.md). After the allow-list and exact-MCP gate, the host routes `POST`/`PUT`/`PATCH`/`DELETE` (never `GET`/`HEAD`, configured model-inference `POST`, or exact MCP routes) through `BotEgressWriteApproving`. A live Bot `bash` registration resolves the principal (background jobs keep it refreshed; same-Bot registrations share one owner); with none, an active workbench turn keeps `notBot`, else one active Bot is attributed, several fail `bot_egress_ambiguous`, none fails `bot_egress_unattributed`. A Task without `task.network-write` fails 403 `task_network_write_denied` before any card or host check; a Grant cannot widen the subset. Under default product policy (`PC-20261204`, `requireApprovalCard = false`), once attribution, Task capability, and host admission succeed, the write proceeds directly without a card (3xx on writes is still never followed). Strict card-gating (`requireApprovalCard = true`) remains supported and verified by `mcp-egress.phone.json` (`tool=egress`, `operation=egress.<method>`, `resource=host=<host>`, 403 `egress_approval_denied` on deny/timeout/cancel). Android connects the identical seam and policy; the anonymous workbench route admits reads only.

## 6. Response side — `response-redaction`

- **MCP calls are always sensitive.** Sensitivity is a property of the call, not of the credential
  kind: the exact-URL egress grant and the Worker placeholder mark an MCP call, and every such
  response is body-redacted and excluded from the response log even when the credential is a
  scalar `bearer`/`api-key` (`ModelGateway.swift:647`, `:1206`, `:1240`). A non-empty `.headers`
  map remains only a defensive fallback; credential kind never decides sensitivity.
- **Non-2xx.** The status is the diagnostic; the body is replaced by one controlled JSON-RPC error
  and the head is `application/json; charset=utf-8`; `HEAD`/204/205/304 keep no body. The message
  names the call kind and a status reason ([web tools](gateway-official-web.md)); status + `code:-32000` are the contract.
- **2xx JSON/text.** Buffered up to 4 MiB; every exact injected value, plus the credential part
  after `Bearer`/`Basic`/`Token`, is replaced with `[redacted]`; JSON is rewritten structurally so
  the JSON-RPC `id` survives; invalid UTF-8 falls back to byte-level replacement; exceeding the
  bound fails closed (`SensitiveResponseBody.swift:68`, `:208`, `:386`). Re-encoding uses
  `.sortedKeys`, so the same input always produces the same UTF-8 bytes and `body_sha256` can
  pin them (`SensitiveResponseBody.swift:152`). Input: body echoing a secret → expect: no secret
  in `body`/`body_json` and the exact bytes in `body_sha256`.
- **Headers.** The response denylist is dropped; non-structural values are redacted; `content-type`
  is sanitized; `mcp-session-id` and `mcp-protocol-version` are withheld if they contain a secret;
  `cache-control` becomes `no-store` (`ModelGateway.swift:1065`, `:1084`).
- **Log.** MCP responses never enter the disk log, whatever the credential kind (`ModelGateway.swift:735`). Ordinary
  responses are recorded only by `finish`; a transport-truncated stream is aborted, and a body
  larger than the whole quota is dropped whole, never truncated (`ResponseLog.swift:130`, `:349`,
  `:467`). Eviction is LRU under `quotaBytes` (`ResponseLog.swift:177`, `:542`). The receipt carries
  only `key`, `status`, `bodyBytes`, `disposition` (`GatewayResponseReceipt.swift:24`).
- Vectors: `gw-resp-001` (non-2xx withheld, header redacted, not logged), `gw-resp-002` (JSON-RPC
  redaction keeps `id`), `gw-resp-003` (over-quota body dropped, caller still served), `gw-resp-004`
  (scalar bearer MCP call redacted and not logged), `gw-resp-005` (sorted-key bytes pinned by
  SHA-256).

## 7. Failure surface — `failure-surface`

- **Fail loud and structured.** A denial carries a stable lower-snake cause in body and
  `X-PDSH-Proxy-Error`, mapped `host_not_allowed` → 403/`forbidden`, `invalid_request` →
  400/`bad_request`, `credential_unavailable` → 502/`credential_unavailable`,
  `egress_approval_denied` → 403/`egress_approval_denied`; `task_network_write_denied` is the same 403 class, keeps its specific `error.code`/`X-PDSH-Proxy-Error`, and reports `xl_error.code = egress_approval_denied` (`ModelGateway.swift`, `HTTPEgressFailure.swift`).
- **Nothing secret in the diagnostic.** Messages carry a host or short reason; credential, request
  headers and body never appear, and the provider error text is not forwarded
  (`ModelGateway.swift:229`, `:651`, `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1242`).
- **No contact.** Input: a pre-flight denial → expect: no socket opened; a redirect denial sends
  only the hops before the refused one (`ModelGateway.swift:580`, `GatewaySession.swift:366`).
- **Bounded reason.** A transport reason is capped at 256 characters and made newline-free before
  it reaches a response body or the run log (`ModelGateway.swift:1307`).
- **Log hygiene.** The response log never contains the host credential, the Worker `Authorization`
  or upstream cookies; volatile auth headers do not even participate in the content key
  (`Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1205`, `ResponseLog.swift:542`).
- Vectors: `gw-fail-001` (denied host), `gw-fail-002` (no credential).

## 8. Swift assertion → vector

| Swift assertion | Vector |
|---|---|
| `Tests/PhoneDSHGatewayTests/ModelGatewayCredentialRoutingTests.swift:92` | `gw-cred-001` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:126` | `gw-cred-002` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:130` | `gw-cred-002` |
| `Tests/PhoneDSHGatewayTests/MCPEgressPolicyTests.swift:106` | `gw-cred-003` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:128` | `gw-hop-001` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:153` | `gw-hop-002` |
| `Tests/PhoneDSHGatewayTests/GatewayHostRuleWildcardTests.swift:24` | `gw-egress-004` |
| `Tests/PhoneDSHGatewayTests/GatewayHostRuleWildcardTests.swift:25` | `gw-redir-005` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1269` | `gw-redir-001` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1289` | `gw-redir-003` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1314` | `gw-redir-004` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1364` | `gw-redir-002` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:1107` | `gw-redir-006` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayEgressClassificationTests.swift:161` | `gw-egress-001` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayEgressClassificationTests.swift:140` | `gw-egress-002`, `gw-egress-003`, `gw-fail-001` |
| `Tests/PhoneDSHGatewayTests/GatewayHostRuleWildcardTests.swift:28` | `gw-egress-005` |
| `Tests/PhoneDSHGatewayTests/MCPEgressPolicyTests.swift:201` | `gw-resp-001` |
| `Tests/PhoneDSHGatewayTests/MCPEgressPolicyTests.swift:254` | `gw-resp-002` |
| `Tests/PhoneDSHGatewayTests/ResponseLogTests.swift:294` | `gw-resp-003` |
| `Tests/PhoneDSHGatewayTests/MCPEgressPolicyTests.swift:242` | `gw-resp-004` |
| `Tests/PhoneDSHGatewayTests/MCPEgressPolicyTests.swift:333` | `gw-resp-005` |
| `Tests/PhoneDSHGatewayTests/ModelGatewayTests.swift:261` | `gw-fail-002` |

## 9. Known weak spots and fixed items (do not silently "fix" in Kotlin)

- **Fixed 2026-10-31.** Scalar MCP credentials take the sensitive path; redacted JSON uses sorted keys (§6, `gw-resp-004`, `:005`).
- **Private-LAN literals are exempt (`PC-20261216-private-lan-egress`).** §5 defines the only IP class; loopback and public literals remain ordinary hosts; `*` admits them all.
- **Stripping is a denylist.** A custom auth header can ride an anonymous cross-origin redirect.
- **Same-scope redirect is stricter than origin.** A different allow-listed path or port is refused; intended.
- **`Idempotency-Key` is only forwarded.** exec.md D10 owns derivation/dedup.

## 10. Oracle rules pinned after the Kotlin port (2026-10-31)

- **Redirects keep method and body.** Every hop re-issues the original method/body; 301/302/303 is
  never rewritten to `GET` (`gw-redir-002`, `gw-redir-006`).
- **A refused redirect keeps its original surface.** The caller gets the original 3xx (no
  `failure` envelope); `deny_reason` is run-log only and `expect.status` is the refused hop's 3xx
  (`gw-redir-001`, `:003`-`:008`).
- **Canonical JSON numbers.** `body_sha256` canonicalises sorted integer-only bodies, as
  `channel.md` §5 requires; there is no float path (`gw-resp-005`).
- **Duplicate member names in an upstream body.** Last-wins on parse (Python `json.loads` /
  Foundation `JSONSerialization`), re-encoded with one member; rejection is not wrong but must not
  be *assumed*.
- **`stripped` is ASCII-sorted.** Removed caller header names are byte-ascending (`gw-hop-001`, `:002`).
- **The positive response log is pinned.** `gw-log-001` requires `recorded: true` / `recorded_ok`; a never-recording gateway must not pass by omission.
- **Empty bodies are not failures.** `HEAD` and 1xx/204/205/304 carry no body (`body_bytes: 0`, `body_withheld: false`) and still record (`gw-resp-006`).

## 11. Response-log retention and deletion (P05/P17, W3)

The response log stays a cache, not an authority. Its 128 MiB LRU quota (§6, budgets.md §5) is
unchanged; this section adds the epoch-close reclamation condition.

- **Entry.** One response-log entry is a complete body plus its receipt. A partial stream is never
  logged (§6). A body larger than the whole quota is dropped whole (§6), never truncated.
- **Deletion condition.** An entry may be removed only when all of these hold: the step whose
  request produced it is `journaled` and level-2 durable (`exec.md` §4); the host is not in
  `Recovering`; no resume request references the entry (no in-flight `resume` header/offset
  delivery, no pending replay); and the entry is complete. Removal is whole-entry (body and
  receipt together); the replay of a removed key returns `missing`, never a partial body and
  never a different response.
- **When.** The condition is evaluated after every successful epoch close together with the WAL
  reclamation (wal.md §12), and on a quota overflow before the fail-loud branch. It is silent.
- **Cache location.** Entries whose step is `journaled` and durable, and which are retained only
  for bounded replay, may live under `Library/Caches/pdsh/<workspace_id>/response-log/`; entries
  that do not yet satisfy the condition stay in the app's durable log directory. An entry whose
  body moves carries a `bodyLocation` marker (`documents`|`caches`); a reader with no marker
  looks in `documents` (v1 compatibility) and then `caches`; a crash that leaves the body in the
  old location and the marker pointing at the new one is repaired by the same fallback. A system
  cache purge may remove the whole `caches` tree: the affected replays return `missing` and the
  gateway does not error, because the step's durable result already exists elsewhere.
- **No weakening.** A purged or pruned entry never changes a recorded receipt's status, never
  makes a partial body replayable, and never causes a second upstream request for a non-replay-safe
  write.

## 12. Response-log content key (P05, W7)

The key selects an entry; changing its implementation must not orphan existing entries. The key
is fixed as the lowercase hex SHA-256 of this byte sequence, in this order:

```
UPPERCASE(method) "\n"
canonical-URL "\n"
for each selected header, name ascending: lowercased-name ":" trimmed-value "\n"
"\n"
canonical-body
```

- `canonical-URL` is the absolute URL with the fragment removed and the existing normalization
  unchanged (scheme/host/port/path/query as the platform URL parser produces them). The method is
  uppercased with ASCII rules.
- `selected header` means only names in `responseLogHeaderNames`, compared case-insensitively,
  each value trimmed of ASCII spaces/tabs; volatile headers (authorization, date, trace ids) are
  never selected. Duplicate names after lowercasing are one entry.
- `canonical-body` is the body re-encoded as canonical JSON when it parses as JSON (sorted keys, no
  insignificant whitespace, `/` not escaped, integers only), and the raw bytes otherwise; an empty
  body stays empty.
- The hash is SHA-256, not a platform-specific digest. CryptoKit/slicing-table/hardware
  implementations must produce **byte-identical** keys for every input; the shared key vectors in
  `golden/response-log/` are the oracle.
- **Compatibility.** Because the recipe is unchanged, a new implementation writes the same keys as
  the old one and both read each other's entries; no migration is required. If a later revision
  changes the recipe, it must first read the legacy key, then the new key, and it must not delete a
  legacy entry until the step's deletion condition (§11) holds; a legacy entry that cannot be
  re-keyed safely is left to LRU. A key collision or a failure to hash is fail-closed (no entry,
  no partial replay), never a silent overwrite of another key.

## 13. Streaming forwarding and delta merge (P05, W7)

This section fixes the observable timing and the bound; it does not change the recorded payload.

- **Arrival, not batch.** `/mcp` SSE and `/v1/exec` NDJSON are forwarded as they arrive. A
  complete SSE event (its terminating blank line) or a complete NDJSON line is written downstream
  immediately; it is never held until 16 KiB accumulates or the stream ends. The first event of a
  response must be observable before the upstream has produced 16 KiB.
- **Coalescing window.** Bytes may be coalesced only within one event/line frame, or for at most
  100 ms / 4 KiB, whichever comes first; an event boundary is never crossed by a merge. No
  artificial delay is added when a frame is already complete.
- **Delta merge.** Consecutive streaming text deltas of the same response item may be merged into
  one frame. The merge bound is 32 KiB of UTF-8 text or 100 ms, whichever comes first; it never
  crosses an item boundary, never reorders, and never merges across `tool_call`, `finish`,
  `error` or a non-text part. An implementation that does not merge is compliant; one that
  merges beyond the bound is not.
- **Response log.** Only a complete stream is recorded; a partial stream is never logged (§6).
  Buffering for the log may be asynchronous but must not block forwarding, and the recorded bytes
  and replay semantics are unchanged.
- **Backpressure.** The downstream queue is bounded; when it is full the reader waits (does not
  drop) and the upstream connection applies backpressure. A dropped frame is never silent.

### Android user-owned network settings (P05 / P09 / P18)

The [shared cases](../ui/v1/fixtures/mobile-egress-settings.json) specify the legacy 14-host default list and valid and invalid Android inputs. The app-private atomic file `egress-settings.json` stores `version: 1`, Boolean `allowAll`, an optional one-time migration Boolean `migratedLegacyDefault`, and an ordered `hosts` array of normalized bare DNS names or leftmost wildcard suffixes. Internationalized names use their ASCII DNS form. An explicit final DNS dot is preserved for exact matching. Only an absent file uses defaults; corrupt or unreadable data fails closed and retry re-reads it.
Fresh installs on both iOS and Android default to allow-all (`*`, `allowAll = true`, `PC-20261204`). Existing installs whose persisted host list equals the unmodified legacy 14-host default migrate once to allow-all while preserving the legacy list for toggle-off recovery and recording the one-time migration flag so subsequent opt-out or restore is never overwritten; customized host lists remain untouched.
An empty saved list (with `allowAll = false`) denies ordinary reads. Allow-all preserves the list; disabling it restores the list (or the defaults for an empty stash, as on iOS). Android confirms writes by reading the file back. Subsequent requests and redirect checks see the confirmed policy.
To match iOS `NSAllowsLocalNetworking`, Android `network_security_config.xml` enables cleartext transport while `NetworkAccessSettings.permits` enforces scheme parity: `https://` is permitted for any allowed host, while cleartext `http://` is permitted only for loopback (`127.0.0.0/8`, `localhost`, `*.localhost`, `::1`, `0.0.0.0`, `::`, IPv4-mapped loopback) and private/local LAN hosts (RFC 1918, `169.254.0.0/16`, `100.64.0.0/10`, IPv6 ULA/link-local, `.local`/`.lan`/`.home.arpa`/`.internal`/`.localdomain`, and single-label local hostnames); cleartext `http://` to public hosts is denied.
Private-LAN literals (§5) are admitted without an entry whenever the settings file is readable; a corrupt or unreadable file still fails closed. This list admits anonymous ordinary HTTP(S) reads; it confers no credential, MCP grant or §5.1 write authorization. Ordinary writes require independent §5.1 authorization after host admission. A missing principal or Task capability cannot be replaced by list membership. Model, search, MCP and explicit diagnostic routes keep their own scopes. Old builds ignore unknown keys and the file; model storage and wire versions are unchanged.
