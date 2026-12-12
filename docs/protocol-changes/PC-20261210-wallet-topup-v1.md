# Wallet, ledger, usage summary and Apple IAP top-up (wallet-topup v1)

```yaml
change: PC-20261210-wallet-topup-v1
contracts: [P05, P09, P18]
status: partial
breaking: false
version_decision: No wire version change. Consumer-only additions on the existing cloud origin (ledger, usage summary, /v1/topup/**) plus an enum-scoped deployment switch. The cloud's own wallet-topup v1 package stays the producer authority; this record adds no field, header, envelope or error code of its own.
base: 8b81f7b9a
```

## 1. Trigger and roles

- Trigger: the cloud team's `wallet-topup v1` handoff (2026-12-10, `wallet-topup.md`,
  `openapi.yaml`, `cases.json`) and its mobile review
  ([docs/reviews/wallet-topup-v1-review.md](../reviews/wallet-topup-v1-review.md)). The cloud
  published the `dev` deployment, so the app must reach both deployments and must not lose a paid
  transaction while switching.
- Current: the iOS host reads `GET /v1/wallet` and claims once (§10–§11 of the owning clause). It
  has one hard-coded production pair of origins, no ledger, no usage chart, no top-up entry, and no
  StoreKit reporting.
- Expected: the wallet shows `available`, a debt banner, `claimable` and `can_topup`; ledger, orders
  and usage summary pages exist; Apple consumables are bought with the account's
  `app_account_token` and reported from all three StoreKit sources through one serialized pipeline
  that `finish()`es **only** on the whitelist of §13.6; the two deployments switch as one value with
  per-environment secrets.
- Roles: coordinator / contract owner, iOS implementer and reviewer are one agent in this task,
  producing each role's output.
- Owning clause: [spec/v1/tono-account.md](../../spec/v1/tono-account.md) §12–§13 (new), on top of
  the unchanged §2–§11. Shared fixture: [spec/v1/golden/tono-account/cases.json](../../spec/v1/golden/tono-account/cases.json),
  new keys `wallet_v1_responses`, `credit_display_v1`, `ledger_responses`, `usage_summary_responses`,
  `usage_summary_windows`, `order_list_responses`, `order_status_display`,
  `topup_product_responses`, `apple_transaction_reports`, `apple_transaction_results`,
  `environment_origins` and eight new `constants` members. Every existing key is byte-identical.
- Ends:
  - Producer (not in this repository): phone-dsh-cloud `pdsh.tonoai.cn` /
    `pdsh.dev.tonolive.cn` and the Apple JWS verifier behind it.
  - Swift: `Sources/PhoneDSH/TonoAccount/{TonoEnvironment,TonoCloudClient,TonoCloudWallet,
    TonoWalletLedger,TonoUsageSummary,TonoTopup,TonoAppleTopup,TonoAccountSession}.swift`,
    `Sources/PhoneDSHGateway/TonoCloudResponsePolicy.swift` (429 `concurrency_limit`),
    probe app `TonoAccountPage.swift`, `CloudCreditsCenter.swift`, new `TonoTopupPage.swift`,
    `TonoWalletLedgerPage.swift`, `TonoTopupOrdersPage.swift`, `TonoUsageSummaryPage.swift`,
    `TonoAppleIAPManager.swift`, `PhoneDSHProbeApp.swift` (launch observer + foreground sweep).
  - Kotlin, TypeScript Worker, Rust, Harmony: not changed. Android deliberately renders no top-up
    entry (`can_topup` is ignored); see the platform/UI divergence registration.
- Evidence: `Tests/PhoneDSHTests/TonoWalletTopupV1Tests.swift` drives the real decoders, the real
  finish policy, the real reporter actor and the real session against the shared keys.

## 2. Delta

| Item | Before → after |
| --- | --- |
| Deployment | one hard-coded pair → `TonoEnvironment{production,dev}`; account and cloud origins come from the same value, so they cannot be mixed (§12.1) |
| Session secret | item `session` → `session` (production, unchanged) / `session.dev`; neither environment touches the other's item (§12.2) |
| Persisted switch | — → UserDefaults `phone-dsh.tono.environment.v1`, absent or invalid = `production` (§12.3) |
| Wallet object | `available` + `claimable` → also optional `debt`/`can_topup`/`gift`/`paid`/`reserved`/`balance`; the §10 minimum still decodes (§13.1) |
| Credit display | truncation only → plus a debt style that rounds **up**, so `0 < debt < 10 000` shows `0.01` (§13.2, P1-5) |
| Ledger | none → `GET /v1/wallet/ledger`, cursor pages, six known `kind`s + 其他变动 fallback (§13.3, P1-4) |
| Usage summary | none → `GET /v1/usage/summary`, 92-day host-side clamp, today never cached (§13.8) |
| Top-up products | none → `GET /v1/topup/products?channel=apple_iap`, StoreKit `displayPrice` only (§13.4) |
| Account token | none → `POST /v1/topup/apple/account-token`, cached per `(environment, account)`, purchase refused without it (§12.4, §13.4, P2-1.4) |
| Transaction report | none → three StoreKit sources, one serialized pipeline per `transaction.id`, signed-out guard (§13.5, P2-1.1–3) |
| `finish()` | none → whitelist of §13.6 only: 200 with a **known** `result`, or 400 `invalid_transaction`. 413, `invalid_request`, unknown `result`, HTML/200, 403, 401-after-retry, 429/5xx/transport never finish (P0-1) |
| Billing answers | 402 × 2 → plus 429 `concurrency_limit`, classified and surfaced with `Retry-After`, never retried (§13.9) |
| Sign-out network call | `POST /v1/auth/logout` only → that when an unexpired access token is in memory, otherwise `POST /v1/oauth/revoke` with the refresh token; local state is cleared first either way (§2.5, §3) |
| Orders | none → `GET /v1/topup/orders[/{id}]`, unknown `status` shows 处理中; the detail sheet re-reads its one order and re-reads the wallet when the status changed (§13.4, P1-4) |
| App Store copy | — → no web top-up link, no external payment wording, no non-IAP path (§13.10, 3.1.1) |

Self-check (AGENTS §2): one authority (the cloud package stays the producer contract; the consumer
rules live in the existing owning clause). No second envelope or alias: the cloud's codes, results
and statuses are consumed as-is, and the local `unknown` fallbacks are never sent. No contract
loosened: every existing case and check is unchanged, and the new decode tolerance is a superset
that keeps the §10 minimum mandatory. No Worker-visible change.

## 3. Compatibility

| Pair | Result |
| --- | --- |
| new app → cloud without the v1 fields | wallet decodes (§13.1); ledger/usage/topup answer 404 → the pages stay hidden, as §10 does for the wallet before its release |
| old app → new cloud | unchanged: old apps read `available`/`claimable` and ignore everything else; a 402 still becomes the §11 notice |
| new app → `dev` deployment | account and cloud both `dev`; production credentials are never sent there (separate Keychain item) |
| new app → `production` with a `dev` selection left over | impossible: one stored string decides both origins |
| sandbox purchases in `dev` | reported like production ones; the cloud credits every `dev` account (§8.6 of the cloud contract) |
| old data → new | the production session item keeps its old name, so an upgrade stays signed in; no other persisted state is added |
| rollback | removing the code drops the `dev` item path and the new pages; the production item and its record are untouched |
| duplicate reports | `transactionId` dedup on the server plus the host-side in-flight set: a double report is `already_credited`, never a double credit |

## 4. Additive follow-up on the same revision (2026-12-11)

Three consumer-side gaps closed without a new wire member, envelope, header or error code. Every
existing shared case is byte-identical; the only fixture edit is one new `constants` member:
`revoke_path` = `/v1/oauth/revoke`. Both readers (`TonoAccountCasesTest.kt`,
`TonoAccountSessionTests.swift`) read `constants` member by member, so an extra member is additive there.

| Item | Consumer delta | Compatibility |
| --- | --- | --- |
| Sign-out when the access token is gone (§2.5/§3) | `TonoAccountProtocol.revokeRequest`, `TonoAccountClient.revoke`, and `TonoAccountSession.signOut()` picks revoke only when no unexpired access token exists. Local state and Keychain are cleared **before** either call and any answer is ignored. | Additive: an access-token sign-out is unchanged. An account service without the route answers 404/405 or throws, and sign-out still succeeds; the local session is already gone, so the worst case is a refresh token that its next use ends (`session_ended`), which the app already handles. `requests` in the shared cases is deliberately **not** extended: that list is judged by the Android end too, which has no revoke builder yet, so a new operation there would be a cross-end change of its own. |
| Single-order detail (§13.4) | `TonoTopupOrderDetailProtocol.path(orderID:)` + `.classify`; probe `TonoTopupOrdersPage` refresh control and pull-to-refresh. | Additive: the route is already in the cloud's wallet-topup v1 package; a 404 stays `not_found` and is not retried. `{"order": {…}}` is accepted as one clean decode of the same required members, never as a second shape with new fields. |
| Billing answer surface (§11 + §13.9) | `TonoCloudResponsePolicy.BillingNotice` + `billingNotice(url:status:headers:body:)`; `TonoCloudCreditsSignal` carries `TonoBillingNotice`; the gateway reads a 429 body only to see `error.code` and still forwards it (`decide` stays `forward`); TTS/ASR post the same value; `CloudCreditsCenter`/`CloudCreditsBanner` render claim / exhausted (top-up control only on `can_topup: true`) / concurrency (`Retry-After`, no retry, no top-up). | Additive: §11's three `credits_responses` results and `billingAnswer` are unchanged, and a 402 that cannot be read is still `unspecified`. The failed turn is never re-sent in any branch, and a 429 never becomes `insufficient_credits`. No new Worker variable and no invented `/v1/usage` or `/v1/prices` surface. |

Not verified: a real 429 `concurrency_limit` from production (the `dev` deployment serves no metered
route) and a real server-side revoke; both are exercised only against local fakes and unit tests.

Registered divergence (no wire effect): the Kotlin end keeps §11's 402-only surface — its
`TonoCloudResponsePolicy.inspects` does not read a 429 body and its UI has no credits banner for
`concurrency_limit` — and it has no `/v1/oauth/revoke` sign-out path. Nothing on the wire differs: this
change adds no header, field or code, the cloud's 429 keeps being forwarded byte-identical by both
gateways, and an account service without the revoke route answers the same to either end. The
clause's cross-end state stays tracked by GAP-34 in [spec/README.md](../../spec/README.md) §7 until
the Kotlin end makes the same two additions under its own change.

## 5. What is not verified by this change

- Real StoreKit 2 sandbox purchases, Apple JWS verification, App Store Server Notifications V2 and
  the server's make-up path (§8.9 of the cloud contract) — none of them can be exercised by a unit
  test or a static check.
- `dev` has no metered route, so 402/429 and the usage chart stay empty there and must be verified
  in production.
- The App Store Connect side (product review screenshots, review demo account in the sandbox
  allow-list, sandbox notification URL) is tracked in the handoff document, not here.
