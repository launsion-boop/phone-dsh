# Android host stability, CSP isolation, Cloud Voice 402, and provider catalog env conformance

```yaml
change: PC-20261202-android-stability-conformance
contracts: [P04, P05, P16, P18]
status: implemented
breaking: false
version_decision: No version change. Aligns Android host runtime edges with existing frozen contracts (P04 bridge.md §12.7 and §15-3 navigation policy, P05 gateway-security.md default-deny CSP and tono-account.md §11 Cloud Voice 402 credits signal, and P16/P18 non-secret PDSH_MODEL_PROVIDER_JSON producer). No wire schema, frame format, or shared golden file changes.
base: 39453eb9603048a31f96fce4d443446c3188f84d
contract_revision: 39453eb9603048a31f96fce4d443446c3188f84d
```

## 1. Trigger and roles

- Trigger → Current → Expected:
  1. **P04 / P05 loopback CSP & main-frame navigation isolation**: Android `LoopbackServer` / `LoopbackAssetResponder` previously served `/` and Worker scripts without a per-port `Content-Security-Policy`, and `pdsh.model.proxy=false` needed explicit `directModelOrigin` in `connect-src` and non-main-frame subresource checks without ever permitting top-level main-frame navigation off `http://127.0.0.1:<port>`. Expected: strict loopback-only `default-src 'self'`, `frame-src 'none'`, `object-src 'none'`, and `connect-src` bound to the active loopback port (plus the single normalized `directModelOrigin` when `pdsh.model.proxy=false`), while `shouldOverrideUrlLoading` and main-frame `NavigationPolicy` checks strictly block every non-loopback origin including `directModelOrigin`.
  2. **P04 `ubuntu.exec` artifact manifest precheck (`spec/v1/bridge.md` §12.7)**: `ProotUbuntuAdapter` must report oversized (`> fileLimitBytes`) or scan-budget-exceeding regular artifacts with `sha256 = null` instead of skipping them or returning `adapter_failed`, so `UbuntuJobLane` transitions to `ingestRefused` and emits `VFS_REFUSED`.
  3. **P05 Cloud Voice HTTP 402 (`spec/v1/tono-account.md` §11, [PC-20261121-cloud-wallet-credits](PC-20261121-cloud-wallet-credits.md))**: Android `CloudASRSession` and `CloudTTSClient` (`:net`) previously did not forward HTTP 402 handshake/stream responses to `TonoCloudCreditsSignal` (`TonoCloudResponsePolicy.creditsConditionOf402`). Expected: match the frozen iOS `CloudVoiceClients.swift` behavior by reporting 402 once without retry.
  4. **P16 / P18 `PDSH_MODEL_PROVIDER_JSON`**: Android `ProbeLaunchConfig.workerEnvironment()` previously omitted `PDSH_MODEL_PROVIDER_JSON` even when stored provider profiles were present, leaving the Worker's `plugins/phone-model-config/src/model-config.ts` consumer without the non-secret provider catalog already supplied by iOS `PhoneModelProviderSettings`. Expected: emit the identical `{version: 1, selectedId, providers[]}` non-secret JSON when driven by stored profiles, and hot-reload the Worker cleanly on provider/key/account updates.
- Roles: coordinator / contract owner, Android implementer, and reviewer-integrator are fulfilled in PR #248 against frozen contracts at `39453eb9603048a31f96fce4d443446c3188f84d`.
- Owning contracts: [spec/v1/bridge.md](../../spec/v1/bridge.md), [spec/v1/gateway-security.md](../../spec/v1/gateway-security.md), [spec/v1/tono-account.md](../../spec/v1/tono-account.md) §11, [spec/v1/cloud-voice.md](../../spec/v1/cloud-voice.md), `Sources/PhoneDSH/PhoneDSH.swift`, and `plugins/phone-model-config/src/model-config.ts`.
- Affected ends:
  - Kotlin producer/consumer (`android/engine`, `android/net`, `android/app`): updated in this change.
  - Swift (`Sources/PhoneDSH*`), TypeScript Worker (`plugins/phone-model-config`, `plugins/worker-entry`), Rust (`shell/crates/*`): already implement the frozen contracts; unchanged.

## 2. Contract delta

| Item | Before → After / owning clause |
| --- | --- |
| fields / encoding / limits | Android `ProbeLaunchConfig` adds optional `PDSH_MODEL_PROVIDER_JSON` (`version: 1`) in Worker launch `env` JSON per `plugins/phone-model-config/src/model-config.ts`; never carries API keys. `LoopbackService` and `LoopbackAssetResponder` add `Content-Security-Policy` response header on launch HTML and Worker scripts. |
| capability / version / unknown fields | Unchanged (`proto: 1`, `PDSH_MODEL_PROVIDER_JSON` `version: 1`). |
| correlation / sequence / terminal outcome | `ProotUbuntuAdapter` emits `UbuntuArtifactLine(name, bytes, sha256 = null)` for oversized/over-budget regular files so `UbuntuJobLane` produces terminal `ingestRefused` and `VFS_REFUSED` (`bridge.md` §12.3, §12.7). |
| error code / retryable / cancel | Android `CloudASRSession` (WS 402 upgrade) and `CloudTTSClient` (HTTP 402) classify via `TonoCloudResponsePolicy.creditsConditionOf402` and emit `TonoCloudCreditsSignal` once without retry (`tono-account.md` §11). |
| idempotency / durability / recovery | Internal bug fixes only (`WorkspaceLog` fsync error propagation, `BotSessionRuntime` cancelled queued turn idle callback, `PclinkClient` rekey link-identity check, `ProbeEngineViewModel` background-safe hot-reload swap). |
| origin / auth / scope | `NavigationPolicy` and `WebViewEngine.shouldOverrideUrlLoading` strictly enforce `http://127.0.0.1:<port>` on all main-frame and frame navigations; `directModelOrigin` applies only to non-main-frame subresources and CSP `connect-src` when `pdsh.model.proxy=false`. |
| clause status | Unchanged. |

Self-check (`spec/README.md` §5.1): no second envelope, alias, or error code introduced; `PDSH_MODEL_PROVIDER_JSON` is already optional in the Worker consumer; no shared schema or golden was loosened or tightened; no identifier was deleted or reused.

## 3. Compatibility and rollout

| Producer → Consumer | Support / rejection & tests |
| --- | --- |
| old → new | Existing Worker bundles without `PDSH_MODEL_PROVIDER_JSON` or under the new loopback CSP continue to boot over `http://127.0.0.1:<port>` and `ws://127.0.0.1:<port>` (`LoopbackLaunchCspTest`, `NavigationPolicyTest`). |
| new → old | `PDSH_MODEL_PROVIDER_JSON` uses the existing `version: 1` shape already consumed by `plugins/phone-model-config/src/model-config.ts`; older consumers that ignore unknown `env` keys ignore it safely (`RuntimeLaunchHotReloadTest`). |
| new → new | Android host and Worker agree on `PDSH_MODEL_PROVIDER_JSON`, loopback CSP, `ubuntu.exec` `ingestRefused` / `VFS_REFUSED`, and Cloud Voice 402 credits notices (`CloudASRSessionTest`, `CloudTTSClientTest`, `ProotUbuntuAdapterTest`). |
| persisted old data → new / rollback | Stored `ProviderSnapshot` records on disk are unchanged; rollback ignores nothing new on disk. |

## 4. Ownership and verification

- Paths: `android/{core,domain,dsh,engine,lib,net,pclink,platform-android,bot,app}/**` and this record.
- Verification commands:
  - `python3 scripts/ci/protocol_impact.py --root . --base 39453eb9`
  - `bash scripts/ci/check.sh --only phone-spec,phone-p0-conformance,phone-cross-tree,phone-no-dsh-patch,phone-license`
  - `(cd android && ./gradlew --max-workers=2 -g /tmp/gradle-wt-248 :core:testDebugUnitTest :engine:testDebugUnitTest :net:testDebugUnitTest :dsh:testDebugUnitTest :pclink:testDebugUnitTest :platform-android:testDebugUnitTest :bot:testDebugUnitTest :app:testDebugUnitTest)`
- Remaining risks: JVM unit tests verify policy, codecs, and state machines; physical Android device WebView, proot guest execution, and live cloud 402 E2E remain device-level verification items (`GAP-34`, `GAP-38`).

## 5. Revision log

| revision | author | reason | notified ends |
| --- | --- | --- | --- |
| 1 | coordinator / Android stability | Record Android conformance changes for P04, P05, P16, and P18 on PR #248 | Android (`:engine`, `:net`, `:app`) |
