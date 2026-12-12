// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 云端积分：余额、领取和 402/429 提示（spec/v1/tono-account.md §10–§11、§12–§13）。
//
// One owner for the app. The wallet is read only for a signed-in Tono account,
// when the account page or a credits notice appears and after a claim; it is
// never polled. A cloud-origin billing answer reaches this store through
// `TonoCloudCreditsSignal` (gateway, ASR handshake, TTS) and becomes one
// notice; the answer itself already went to DSH unchanged and is never re-sent
// (§11.1, §13.9).
//
// §13.9: a 429 `concurrency_limit` is its own notice — the person is told to try
// again later following `Retry-After`, never 「积分已用完」 and never a top-up
// prompt. An `insufficient_credits` answer offers the top-up page only when the
// last wallet says `can_topup: true`.
//
// §12: every client is built from the session's current deployment, and switching
// deployment or account drops the wallet, the `account_id` and the notices.

import Foundation
import Observation
import PhoneDSH

@MainActor
@Observable
final class CloudCreditsCenter {
    static let shared = CloudCreditsCenter()

    /// §11 rule 3 + §13.9: what the banner shows. Mutually exclusive, so a
    /// concurrency answer replaces a credits notice and the reverse.
    enum Notice: Equatable {
        /// §11: `credits_not_claimed`.
        case claim
        /// §11: `insufficient_credits`; §13.9 adds the top-up entry when
        /// `can_topup` is true.
        case exhausted
        /// §11: a 402 without a known code and no wallet to follow it.
        case unknown
        /// §13.9: 429 `concurrency_limit`, never retried, never a top-up.
        case concurrencyLimited(retryAfterSeconds: Int?)

        /// §11 rule 2: the guidance of a billing answer, following the re-read
        /// wallet for `unspecified`; §13.9 keeps the 429 apart.
        init(_ billing: TonoBillingNotice, walletClaimable: Bool?) {
            switch billing {
            case .creditsNotClaimed:
                self = .claim
            case .insufficientCredits:
                self = .exhausted
            case .unspecifiedCredits:
                guard let walletClaimable else { self = .unknown; return }
                self = walletClaimable ? .claim : .exhausted
            case .concurrencyLimited(let seconds):
                self = .concurrencyLimited(retryAfterSeconds: seconds)
            }
        }

        /// §13.9: only a plain `insufficient_credits` may offer the top-up page.
        var isExhausted: Bool { self == .exhausted }
    }

    /// The last valid wallet; `nil` when signed out, not read yet, or the
    /// cloud does not offer a wallet yet (404 before its release).
    private(set) var wallet: TonoCloudWallet?
    /// The cloud's own `account_id` (§13: shown for support, never the phone).
    private(set) var cloudAccountID: String?
    /// The cloud answered 404: the credits section stays hidden.
    private(set) var unavailable = false
    /// The current §11/§13.9 notice, if any.
    private(set) var notice: Notice?
    private(set) var claiming = false
    private(set) var reading = false
    /// One line for the page footer after a failed read or claim.
    private(set) var errorText: String?

    @ObservationIgnored private let transport = URLSessionTonoAccountTransport()
    @ObservationIgnored private var listening: Task<Void, Never>?
    @ObservationIgnored private var accountWatch: Task<Void, Never>?

    private init() {}

    private var walletClient: TonoCloudWalletClient {
        TonoCloudWalletClient(origin: TonoAccountSession.shared.environment.cloudOrigin,
                              transport: transport,
                              tokens: TonoAccountSession.shared)
    }

    /// Starts listening for credits answers and account changes. Idempotent.
    func start() {
        if listening == nil {
            listening = Task { [weak self] in
                for await billing in TonoCloudCreditsSignal.conditions() {
                    await self?.observe(billing)
                }
            }
        }
        if accountWatch == nil {
            accountWatch = Task { [weak self] in
                for await state in await TonoAccountSession.shared.states() {
                    guard case .signedIn = state else {
                        self?.clear()
                        continue
                    }
                    // Signed in (at launch or later): read the balance now, so
                    // 我的 shows it without a visit to 账户与用量 first.
                    await self?.refresh()
                }
            }
        }
    }

    /// §11 rule 2: raise one notice and re-read the wallet. §13.9: a 429 answers
    /// nothing about the wallet, so it does not re-read it and never claims.
    func observe(_ billing: TonoBillingNotice) async {
        DebugTelemetry.action("billing", "notice_observed", fields: [
            "kind": Self.noticeKind(billing),
            "env": TonoEnvironmentSelection.shared.current.rawValue,
        ])
        if case .concurrencyLimited = billing {
            notice = Notice(billing, walletClaimable: nil)
            return
        }
        notice = Notice(billing, walletClaimable: nil)
        await refresh()
        notice = Notice(billing, walletClaimable: wallet?.claimable)
    }

    func dismissNotice() {
        DebugTelemetry.action("billing", "notice_dismissed",
                              fields: ["kind": Self.noticeLabel(notice)])
        notice = nil
    }

    /// §13.9: the top-up sheet closed. Re-read the wallet and drop an
    /// `exhausted` notice once the balance is no longer zero, so a successful
    /// purchase does not leave 「积分已用完」 on screen.
    func topupSheetDismissed() async {
        DebugTelemetry.action("billing", "topup_sheet_dismissed", fields: [
            "was_exhausted": notice?.isExhausted == true,
            "has_balance": hasPositiveBalance,
        ])
        await refresh()
        if notice?.isExhausted == true, hasPositiveBalance { notice = nil }
    }

    /// True when the last wallet has credits left.
    var hasPositiveBalance: Bool {
        guard let micro = wallet?.availableMicroCredits,
              let amount = TonoCreditFormat.amount(micro) else { return false }
        return amount != "0"
    }

    /// §13.9: the top-up entry exists only for a wallet that allows it.
    var allowsTopUp: Bool { wallet?.canTopUp == true }

    /// §10.1. Signed out: nothing is read and nothing is shown.
    func refresh() async {
        guard !reading else { return }
        reading = true
        defer { reading = false }
        let startedAt = Date()
        if cloudAccountID == nil { _ = await readAccountID() }
        let outcome = await walletClient.read()
        var errorKind = ""
        switch outcome {
        case nil: clear()
        case .wallet(let value)?:
            wallet = value; unavailable = false; errorText = nil
        case .unavailable?:
            wallet = nil; unavailable = true; errorText = nil; errorKind = "unavailable"
        case .unauthorized?, .rejected?:
            errorText = "无法读取积分：账号凭据被拒绝，请重新登录。"
            errorKind = "unauthorized"
        case .protocolError?, .transient?:
            errorText = "暂时无法读取积分，请稍后再试。"
            errorKind = "transient"
        }
        DebugTelemetry.action("wallet", "read", fields: [
            "env": TonoEnvironmentSelection.shared.current.rawValue,
            "ok": outcome != nil && errorKind.isEmpty,
            "error_kind": errorKind,
            "available": wallet?.availableMicroCredits ?? "",
            "debt": wallet?.debtMicroCredits ?? "",
            "claimable": wallet?.claimable ?? false,
            "can_topup": wallet?.canTopUp.map { $0 ? "true" : "false" } ?? "unknown",
            "unavailable": unavailable,
            "duration_ms": DebugTelemetry.ms(since: startedAt),
        ])
    }

    /// §10.2. One claim in flight; `granted_now: false` is a success.
    func claim() async {
        guard !claiming else { return }
        claiming = true
        defer { claiming = false }
        let startedAt = Date()
        DebugTelemetry.action("wallet", "claim_tap", fields: [
            "env": TonoEnvironmentSelection.shared.current.rawValue,
            "notice": Self.noticeLabel(notice),
        ])
        let outcome = await walletClient.claim()
        var ok = false
        var errorKind = ""
        switch outcome {
        case nil: clear()
        case .claimed(_, let value)?:
            wallet = value; unavailable = false; errorText = nil
            if notice == .claim { notice = nil }
            ok = true
        case .unavailable?:
            unavailable = true; errorText = "云端暂未开放领取积分。"
            errorKind = "unavailable"
        case .rejected?:
            errorText = "领取失败：请用 Tono 账号登录后再领取。"
            errorKind = "rejected"
        case .unauthorized?:
            errorText = "领取失败：登录已失效，请重新登录。"
            errorKind = "unauthorized"
        case .protocolError?, .transient?:
            errorText = "领取失败，请稍后再试。"
            errorKind = "transient"
        }
        DebugTelemetry.result("wallet", "claim", ok: ok,
                              durationMs: DebugTelemetry.ms(since: startedAt),
                              error: ok ? nil : errorKind,
                              fields: [
                                  "error_kind": errorKind,
                                  "available": wallet?.availableMicroCredits ?? "",
                              ])
    }

    /// A verified report already carries the freshest wallet (§13.6).
    func adopt(wallet value: TonoCloudWallet) {
        wallet = value
        unavailable = false
    }

    /// `GET /v1/me` on the cloud origin; `nil` while signed out or unreadable.
    @discardableResult
    func readAccountID() async -> String? {
        let client = TonoCloudClient(origin: TonoAccountSession.shared.environment.cloudOrigin,
                                    transport: transport,
                                    tokens: TonoAccountSession.shared)
        switch await client.accountID() {
        case .account(let id): cloudAccountID = id; return id
        case .signedOut: cloudAccountID = nil; return nil
        default: return nil
        }
    }

    /// §12: a deployment switch and a sign-out both drop everything derived.
    func environmentDidChange() {
        clear()
    }

    private func clear() {
        wallet = nil; unavailable = false; notice = nil; errorText = nil; cloudAccountID = nil
    }

    /// The notice's own name, so telemetry never has to quote a user-facing text.
    static func noticeKind(_ billing: TonoBillingNotice) -> String {
        switch billing {
        case .creditsNotClaimed: return "credits_not_claimed"
        case .insufficientCredits: return "insufficient_credits"
        case .unspecifiedCredits: return "unspecified_credits"
        case .concurrencyLimited(let retryAfter): return retryAfter == nil
            ? "concurrency_limit"
            : "concurrency_limit(retry_after=\(retryAfter ?? 0))"
        }
    }

    /// The banner's own state name, so telemetry never quotes a user-facing text.
    static func noticeLabel(_ notice: Notice?) -> String {
        switch notice {
        case .none: return ""
        case .claim: return "claim"
        case .exhausted: return "exhausted"
        case .unknown: return "unknown"
        case .concurrencyLimited(let retryAfter):
            return retryAfter == nil
                ? "concurrency_limit"
                : "concurrency_limit(retry_after=\(retryAfter ?? 0))"
        }
    }

    /// §11 rule 3 and §13.9 texts. No web top-up wording anywhere (§13.10).
    static func text(_ notice: Notice) -> String {
        switch notice {
        case .claim:
            return "还没有领取积分，领取后即可继续使用"
        case .exhausted:
            return "积分已用完"
        case .unknown:
            return "云端服务需要积分，请在 Tono 账号中查看"
        case .concurrencyLimited(let seconds):
            if let seconds, seconds > 0 {
                return "有进行中的请求占用了余额，请 \(seconds) 秒后再试"
            }
            return "有进行中的请求占用了余额，请稍后再试"
        }
    }

    /// §13.9: `exhausted` reads differently when the top-up page is offered.
    static func text(_ notice: Notice, allowsTopUp: Bool) -> String {
        if notice.isExhausted, allowsTopUp { return "积分已用完，充值后即可继续使用" }
        return text(notice)
    }
}
