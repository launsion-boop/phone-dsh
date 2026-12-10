<!-- SPDX-License-Identifier: MIT -->

# Protocol Change: Open Default Egress, Direct Attributed Chat Writes, and Android Local Cleartext Parity

```yaml
change: PC-20261204-open-egress-and-remove-gateway-write-gate
base: e9b69c15d
contracts: [P05]
status: implemented
breaking: true
version_decision: keep proto 1 wire format and egress-settings.json version 1 (adding optional migratedLegacyDefault boolean ignored by older readers); widen gateway-vector.schema.json fixture input to permit negative-case non-standard HTTP verbs and optional request body while keeping all 31 baseline vectors valid
contract_revision: spec/v1/gateway-security.md@PC-20261204
```

- **ID**: `PC-20261204-open-egress-and-remove-gateway-write-gate`
- **Base SHA**: `e9b69c15d` (`origin/main`)
- **Contracts**: `P05` (`spec/v1/gateway-security.md`, `spec/v1/schema/gateway-vector.schema.json`, `spec/v1/golden/gateway/egress-006..007.json`, `spec/v1/tools/gateway_check.py`)
- **Trigger → Current → Expected**:
  - **Trigger**: Personal-device Agent flows (downloading CDN assets, calling public APIs, accessing LAN devices such as routers/Home Assistant/ESP32, or reaching local Linux container services) repeatedly hit friction from the hardcoded 14-host default allow-list, blanket gateway-layer HTTP write approval cards in foreground chat, and Android blocking plain HTTP to LAN hosts while iOS permits local networking.
  - **Current**: Fresh installs restrict ordinary `/v1/http` egress to 14 hardcoded DNS names; product Apps present a gateway-layer approval card on every Bot `POST`/`PUT`/`PATCH`/`DELETE`; non-standard HTTP verbs and `GET`/`HEAD` requests carrying non-empty bodies are not uniformly refused pre-flight across both ends; Android's `network_security_config.xml` allows cleartext only to `127.0.0.1` and rejects plain HTTP to LAN hosts.
  - **Expected**:
    1. **Default open egress (`*`) + one-time migration of unmodified legacy 14-host installs**: Fresh installs on iOS (`ChatSettings.egressAllow`) and Android (`NetworkAccessSettings`) default to allow-all (`*`, keeping existing wildcard semantics that also admit loopback and LAN hosts so local container services remain reachable). Existing installs whose persisted list equals the untouched legacy 14-host default migrate once to allow-all (stashing the legacy list for toggle-off recovery and recording a one-time migration flag so deliberate user opt-out is never overwritten); customized allow-lists stay untouched.
    2. **Direct attributed writes in product Apps + strict pre-flight verb/body validation**: Both platforms refuse non-standard HTTP verbs (outside `GET`/`HEAD`/`POST`/`PUT`/`PATCH`/`DELETE`) and `GET`/`HEAD` requests carrying a non-empty body pre-flight with `400 invalid_request` (`gw-egress-006..007`, 0 upstream sockets). Ordinary Bot writes (`POST`/`PUT`/`PATCH`/`DELETE`) continue through the single Bot egress authority (`BotMCPRuntime.approveEgress` / `AppBotWriteApproval.check`), which still enforces Bot attribution (`403 bot_egress_unattributed` / `bot_egress_ambiguous`), Task `task.network-write` capability (`403 task_network_write_denied` before host allow-list), and no auto-redirect on writes, while product Apps enable direct pass-through (`requireApprovalCard = false`) so attributed chat/authorized-Task writes proceed without a per-request approval card. The card-gating mode (`requireApprovalCard = true`) remains intact and verified by `spec/bot/v1/golden/mcp-egress.phone.json`.
    3. **Android cleartext parity with iOS `NSAllowsLocalNetworking`**: Android `network_security_config.xml` enables cleartext transport at the OS layer, while `NetworkAccessSettings.permits` enforces the exact iOS policy: `https://` for all permitted hosts, and `http://` only for loopback and private/local LAN hosts (rejecting cleartext `http://` to public hosts).
- **Compatibility Matrix**:
  - **Old → New**: Untouched legacy 14-host installs migrate once on launch to `allowAll = true` with legacy list stashed; customized lists are preserved verbatim. Android's `egress-settings.json` stays `version: 1` with optional `migratedLegacyDefault`.
  - **New → Old**: Older Android builds ignore the extra `migratedLegacyDefault` field and continue reading `version`, `allowAll`, and `hosts`; older iOS builds read `chat.egress.allow` as `*` and ignore the migration key.
  - **New → New**: Wire protocol v1, credential-domain isolation, header stripping, MCP egress tokens, and Task capability boundaries are unchanged; both ends enforce identical pre-flight verb/body rejection and open-egress policy.
  - **Rollback**: Disabling "Allow all" in settings restores the stashed/default host list and keeps the migration flag set so the choice persists across restarts.
- **Acceptance Commands**:
  - `python3 spec/v1/tools/gateway_check.py && python3 -m unittest spec/v1/tools/test_gateway_check.py`
  - `swift test --filter "PhoneDSHGatewayTests|BotEgress"`
  - `cd android && ./gradlew --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g" :net:test :app:testDebugUnitTest --tests "*NetworkAccess*" --tests "*AppBotWriteApproval*" :app:compileDebugKotlin`
  - `bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree,phone-hygiene`
