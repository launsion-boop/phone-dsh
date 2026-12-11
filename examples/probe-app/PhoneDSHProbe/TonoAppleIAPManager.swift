// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Apple 内购充值（spec/v1/tono-account.md §13.4–§13.7）。
//
// StoreKit 2 owns the price and the transaction queue; the cloud owns the credits
// and the decision. Three sources deliver the same transaction (the purchase
// result, `Transaction.updates`, and a sweep of `Transaction.unfinished`), so they
// all funnel into one serialized reporter that is allowed to `finish()` only on the
// §13.6 whitelist. Signed out, nothing is sent, nothing is finished and no sign-in
// prompt is raised from a background delivery (P2-1 of the mobile review).
//
// No token, no JWS and no price of an unbought product is ever logged.

import Observation
import PhoneDSH
import StoreKit
import SwiftUI

/// One transport for every top-up call; the deployment comes from the session.
enum TonoTopupTransport {
    static let transport = URLSessionTonoAccountTransport()

    static func client() -> TonoCloudClient {
        TonoCloudClient(origin: TonoAccountSession.shared.environment.cloudOrigin,
                        transport: transport,
                        tokens: TonoAccountSession.shared)
    }

    /// The single POST every StoreKit source goes through (§13.5).
    static func report(_ jws: String) async -> TonoCloudOutcome {
        guard let body = TonoAppleTopupFinishPolicy.requestBody(jws: jws) else {
            return .transportFailure
        }
        return await client().postJSON(TonoAppleTopupFinishPolicy.path, object: body)
    }
}

@MainActor
@Observable
final class TonoAppleIAPManager {
    static let shared = TonoAppleIAPManager()

    /// One line under the buy button.
    enum Banner: Equatable {
        case info(String)
        case success(String)
        case failure(String)
    }

    /// Server-side catalog for `apple_iap`; `nil` until read.
    private(set) var catalog: TonoTopupProductList?
    /// Only the products StoreKit actually returned for this storefront.
    private(set) var products: [Product] = []
    private(set) var loadingProducts = false
    private(set) var purchasing = false
    private(set) var banner: Banner?
    /// The cloud's verdict for the last report, so the page can colour the six
    /// §13.7 outcomes differently instead of parsing the banner's prose.
    private(set) var lastResult: TonoAppleTopupResult?
    /// The cloud `X-Request-Id` of the last report, shown for support.
    private(set) var lastRequestID: String?
    private(set) var lastTransactionID: String?
    private(set) var unavailableReason: String?

    @ObservationIgnored private var updatesTask: Task<Void, Never>?
    // SwiftUI also declares `Transaction`, so the StoreKit type is always
    // qualified in this file.
    @ObservationIgnored private var pending: [String: StoreKit.Transaction] = [:]
    @ObservationIgnored private let accountTokens = TonoAppleAccountTokenCache()
    @ObservationIgnored private var sweptForSignIn = false

    private init() {}

    private var reporter: TonoAppleTopupReporter {
        TonoAppleIAPManager.reporter
    }

    /// One reporter for the process: `finish()` is only reachable through it.
    private static let reporter = TonoAppleTopupReporter(dependencies: .init(
        isSignedIn: { await TonoAccountSession.shared.signedIn },
        report: { jws in await TonoTopupTransport.report(jws) },
        finish: { id in await TonoAppleIAPManager.shared.finish(transactionID: id) }))

    // MARK: - Lifecycle (§13.5)

    /// Called once at app launch: `Transaction.updates` outlives every page.
    func startObserving() {
        guard updatesTask == nil else { return }
        updatesTask = Task { [weak self] in
            for await update in StoreKit.Transaction.updates {
                await self?.report(update)
            }
        }
    }

    /// After a successful sign-in and on every return to the foreground: report
    /// what was paid and never finished. Idempotent server-side (§8.4).
    func sweepUnfinished() async {
        var swept = 0
        for await verification in StoreKit.Transaction.unfinished {
            swept += 1
            await report(verification)
        }
        if swept > 0 {
            DebugTelemetry.action("iap", "unfinished_sweep", fields: [
                "count": swept,
                "env": TonoAccountSession.shared.environment.rawValue,
            ])
        }
    }

    func accountDidSignIn() async {
        if !sweptForSignIn {
            sweptForSignIn = true
            await sweepUnfinished()
        }
    }

    /// Sign-out, account switch and environment switch drop every derived cache
    /// (§12.4); nothing is reported or finished while signed out.
    func accountDidSignOut(environmentChanged: Bool = false) {
        pending.removeAll()
        banner = nil
        lastResult = nil
        lastRequestID = nil
        lastTransactionID = nil
        products = []
        catalog = nil
        unavailableReason = nil
        sweptForSignIn = false
        accountTokens.invalidate()
        if environmentChanged { Task { await reporter.resetFinished() } }
    }

    // MARK: - Products (§13.4)

    func loadProducts() async {
        guard !loadingProducts else { return }
        loadingProducts = true
        defer { loadingProducts = false }
        banner = nil
        lastResult = nil
        let startedAt = Date()
        var requestedIDs: [String] = []
        var fetchedCount = 0
        var storefrontCountryCode = ""
        var errorText: String?
        defer {
            DebugTelemetry.result("iap", "products_load", ok: errorText == nil,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: errorText,
                                  fields: [
                                      "env": TonoAccountSession.shared.environment.rawValue,
                                      "requested_ids": requestedIDs.joined(separator: ","),
                                      "requested_count": requestedIDs.count,
                                      "fetched_count": fetchedCount,
                                      "storefront_country_code": storefrontCountryCode,
                                      "unavailable_reason": unavailableReason ?? "",
                                  ])
        }
        let outcome = TonoTopupProductsProtocol.classify(
            await TonoTopupTransport.client().get(TonoTopupProductsProtocol.path,
                                                 query: TonoTopupProductsProtocol.query()))
        switch outcome {
        case .list(let list):
            catalog = list
            guard list.isAvailable else {
                products = []
                unavailableReason = "当前暂未开放充值"
                return
            }
            let requested = list.products.map(\.storeProductID)
            requestedIDs = requested
            let fetched: [Product]
            do {
                fetched = try await Product.products(for: requested)
                fetchedCount = fetched.count
            } catch {
                errorText = error.localizedDescription
                products = []
                #if DEBUG
                unavailableReason = "暂时无法连接苹果商店（\(error.localizedDescription)）"
                #else
                unavailableReason = "暂时无法连接苹果商店，请检查网络或 App Store 登录状态后重试"
                #endif
                return
            }
            // §13.4: only what StoreKit returned is shown — a product missing from
            // this storefront is not an error and has no price to show.
            products = fetched
            fetchedCount = fetched.count
            if fetched.isEmpty {
                let storefront = await Storefront.current
                let code = storefront?.countryCode ?? "未知"
                storefrontCountryCode = code
                if code != "CHN" {
                    unavailableReason = "当前 App Store 地区（\(code)）暂不支持充值，仅支持中国大陆"
                } else {
                    #if DEBUG
                    unavailableReason = "当前商店（CHN）未返回商品（请求：\(requested.joined(separator: ", "))），新沙盒账号或需几分钟生效，可稍后下拉重试"
                    #else
                    unavailableReason = "当前地区暂不支持充值（请确认 App Store 地区为中国大陆）"
                    #endif
                }
            } else {
                unavailableReason = nil
            }
        case .signedOut, .unauthorized:
            unavailableReason = "请先登录 Tono 账号"
            errorText = "signed_out"
        case .rejected:
            unavailableReason = "当前账号不能充值"
            errorText = "rejected"
        case .unavailable:
            unavailableReason = "当前环境暂不支持充值"
            errorText = "unavailable"
        case .protocolError, .transient:
            unavailableReason = "暂时无法读取充值商品，请稍后再试"
            errorText = "transient"
        }
    }

    /// The cloud-side product that backs one StoreKit product.
    func catalogProduct(for product: Product) -> TonoTopupProduct? {
        catalog?.products.first { $0.storeProductID == product.id }
    }

    // MARK: - Purchase (§13.4, P2-1.4)

    func purchase(_ product: Product) async {
        guard !purchasing else { return }
        purchasing = true
        defer { purchasing = false }
        banner = nil
        lastResult = nil
        let startedAt = Date()
        let fields: [String: Any] = [
            "env": TonoAccountSession.shared.environment.rawValue,
            "product_id": product.id,
        ]
        DebugTelemetry.action("iap", "purchase_tap", fields: fields)
        let token: String
        do {
            token = try await accountToken()
        } catch {
            // Never fall back to a purchase without `appAccountToken`: the cloud
            // could not attribute it and a refund notification would lose the account.
            banner = .failure("暂时无法开始购买，请稍后再试。")
            DebugTelemetry.result("iap", "purchase", ok: false,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: "account_token", fields: fields)
            return
        }
        guard let uuid = UUID(uuidString: token) else {
            banner = .failure("充值账号凭据无效，请稍后再试。")
            DebugTelemetry.result("iap", "purchase", ok: false,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: "bad_app_account_token", fields: fields)
            return
        }
        do {
            let result = try await product.purchase(options: [.appAccountToken(uuid)])
            var storekitOutcome = "unknown"
            switch result {
            case .success(let verification):
                if case .verified = verification { storekitOutcome = "verified" } else { storekitOutcome = "unverified" }
                await report(verification)
            case .pending:
                storekitOutcome = "pending"
                banner = .info("购买待确认（例如家长审批），确认后会自动到账。")
            case .userCancelled:
                storekitOutcome = "cancelled"
            @unknown default:
                break
            }
            DebugTelemetry.result("iap", "purchase", ok: storekitOutcome == "verified" || storekitOutcome == "pending",
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  fields: fields.merging(["storekit": storekitOutcome]) { _, new in new })
        } catch {
            banner = .failure("购买未完成，请稍后再试。")
            DebugTelemetry.result("iap", "purchase", ok: false,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: error.localizedDescription,
                                  fields: fields.merging(["storekit": "error"]) { _, new in new })
        }
    }

    /// §13.4: the account's stable token, cached per `(environment, account)`.
    private func accountToken() async throws -> String {
        let session = TonoAccountSession.shared
        let environment = session.environment.rawValue
        guard let accountID = await TonoAppleIAPManager.shared.currentAccountID() else {
            throw TonoAccountError.temporarilyUnavailable
        }
        if let cached = accountTokens.token(environment: environment, accountID: accountID) {
            return cached
        }
        let outcome = TonoAppleAccountTokenProtocol.classify(
            await TonoTopupTransport.client().postJSON(TonoAppleAccountTokenProtocol.path))
        switch outcome {
        case .token(let token):
            accountTokens.store(token, environment: environment, accountID: accountID)
            return token
        case .signedOut, .unauthorized:
            throw TonoAccountError.sessionEnded
        case .rejected:
            throw TonoAccountError.rejected
        case .protocolError:
            throw TonoAccountError.protocolError
        case .transient:
            throw TonoAccountError.temporarilyUnavailable
        }
    }

    /// The cloud's own `account_id` (a different id from the account service's).
    func currentAccountID() async -> String? {
        if let id = CloudCreditsCenter.shared.cloudAccountID { return id }
        return await CloudCreditsCenter.shared.readAccountID()
    }

    // MARK: - Reporting

    private func report(_ verification: VerificationResult<StoreKit.Transaction>) async {
        // `unsafePayloadValue` is the documented way to read an UNVERIFIED payload;
        // the server decides whether the JWS is trustworthy (§8.3), so both are sent.
        let transaction = verification.unsafePayloadValue
        let id = String(transaction.id)
        pending[id] = transaction
        lastTransactionID = id
        let startedAt = Date()
        let outcome = await reporter.submit(transactionID: id, jws: verification.jwsRepresentation)
        var telemetry: [String: Any] = [
            "transaction_id": id,
            "env": TonoAccountSession.shared.environment.rawValue,
        ]
        defer {
            DebugTelemetry.result("iap", "transaction_report", ok: telemetry["verdict"] != nil,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  fields: telemetry)
        }
        switch outcome {
        case .signedOut:
            // No request, no finish, no prompt: the next sign-in sweeps it again.
            break
        case .alreadyInFlight, .unverifiablePayload:
            break
        case .report(let report):
            lastRequestID = report.verdict.requestID
            if report.finished { pending[id] = nil }
            telemetry["verdict"] = Self.decisionName(report.verdict.decision)
            telemetry["cloud_result"] = Self.cloudResultName(report.verdict.decision)
            telemetry["finished"] = report.finished
            telemetry["request_id"] = report.verdict.requestID ?? ""
            telemetry["http_status"] = report.verdict.httpStatus ?? 0
            telemetry["error_code"] = report.verdict.errorCode ?? ""
            apply(report.verdict)
        }
    }

    private func apply(_ verdict: TonoAppleTopupFinishPolicy.Verdict) {
        switch verdict.decision {
        case .finish(let answer?):
            if let wallet = answer.wallet { CloudCreditsCenter.shared.adopt(wallet: wallet) }
            var text = answer.result.text
            lastResult = answer.result
            if answer.result.needsSupportDetails {
                text += "（交易号 \(lastTransactionID ?? "—")，账号 \(CloudCreditsCenter.shared.cloudAccountID ?? "—")）"
            }
            banner = answer.result == .credited || answer.result == .alreadyCredited
                ? .success(text) : .info(text)
        case .finish(nil):
            banner = .failure("充值未能验证，请联系客服。（交易号 \(lastTransactionID ?? "—")，"
                              + "账号 \(CloudCreditsCenter.shared.cloudAccountID ?? "—")）")
        case .reauthenticate:
            banner = .failure("登录已失效，请重新登录后再试。")
        case .retry(let after):
            let wait = TonoAppleTopupRetryPolicy.delaySeconds(attempt: 1, retryAfter: after)
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(wait))
                await self?.sweepUnfinished()
            }
        case .hold(let failure):
            switch failure {
            case .notSignedIn:
                break
            case .invalidRequest:
                banner = .failure("充值上报被拒绝，稍后会自动重试。")
            case .forbidden:
                banner = .failure("当前登录方式不能充值，请用 Tono 账号登录。")
            case .payloadTooLarge, .unreadableBody, .unknownResult, .unexpectedStatus:
                // Keep the transaction unfinished: StoreKit re-delivers it.
                break
            }
        }
    }

    /// Reachable only from the reporter, and only after a whitelisted verdict.
    fileprivate func finish(transactionID: String) async {
        guard let transaction = pending[transactionID] else { return }
        await transaction.finish()
        pending[transactionID] = nil
    }

    /// The page's manual retry: a failed report is never finished, so a fresh
    /// sweep can pick it up.
    func retryReporting() async {
        banner = nil
        lastResult = nil
        await sweepUnfinished()
    }

    /// The verdict's own name (never a user-facing sentence).
    static func decisionName(_ decision: TonoAppleTopupFinishPolicy.Decision) -> String {
        switch decision {
        case .finish(let answer): return answer == nil ? "finish_no_answer" : "finish"
        case .reauthenticate: return "reauthenticate"
        case .retry: return "retry"
        case .hold(let failure): return "hold_\(failure)"
        }
    }

    /// The cloud's `result` value, or `none` when the verdict carried no answer.
    static func cloudResultName(_ decision: TonoAppleTopupFinishPolicy.Decision) -> String {
        guard case .finish(let answer?) = decision else { return "none" }
        return answer.result.raw ?? "unknown"
    }

    /// One line for the top-up page footer; zero external payment wording (§13.10).
    static let footerText = """
    积分用于 Tono 云端模型、语音和网页搜索。购买成功后积分自动到账，退款由 Apple 处理；\
    如有问题请在「设置 → 反馈」中带上交易号联系我们。
    """
}
