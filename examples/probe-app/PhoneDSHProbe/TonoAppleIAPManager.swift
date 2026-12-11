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
        for await verification in StoreKit.Transaction.unfinished {
            await report(verification)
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
            let fetched: [Product]
            do {
                fetched = try await Product.products(for: requested)
            } catch {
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
            if fetched.isEmpty {
                let storefront = await Storefront.current
                let code = storefront?.countryCode ?? "未知"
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
        case .rejected:
            unavailableReason = "当前账号不能充值"
        case .unavailable:
            unavailableReason = "当前环境暂不支持充值"
        case .protocolError, .transient:
            unavailableReason = "暂时无法读取充值商品，请稍后再试"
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
        let token: String
        do {
            token = try await accountToken()
        } catch {
            // Never fall back to a purchase without `appAccountToken`: the cloud
            // could not attribute it and a refund notification would lose the account.
            banner = .failure("暂时无法开始购买，请稍后再试。")
            return
        }
        guard let uuid = UUID(uuidString: token) else {
            banner = .failure("充值账号凭据无效，请稍后再试。")
            return
        }
        do {
            let result = try await product.purchase(options: [.appAccountToken(uuid)])
            switch result {
            case .success(let verification):
                await report(verification)
            case .pending:
                banner = .info("购买待确认（例如家长审批），确认后会自动到账。")
            case .userCancelled:
                break
            @unknown default:
                break
            }
        } catch {
            banner = .failure("购买未完成，请稍后再试。")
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
        let outcome = await reporter.submit(transactionID: id, jws: verification.jwsRepresentation)
        switch outcome {
        case .signedOut:
            // No request, no finish, no prompt: the next sign-in sweeps it again.
            break
        case .alreadyInFlight, .unverifiablePayload:
            break
        case .report(let report):
            lastRequestID = report.verdict.requestID
            if report.finished { pending[id] = nil }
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

    /// One line for the top-up page footer; zero external payment wording (§13.10).
    static let footerText = """
    积分用于 Tono 云端模型、语音和网页搜索。购买成功后积分自动到账，退款由 Apple 处理；\
    如有问题请在「设置 → 反馈」中带上交易号联系我们。
    """
}
