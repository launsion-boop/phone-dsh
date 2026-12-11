// SPDX-License-Identifier: MIT
// spec/v1/tono-account.md §12–§13 on iOS (PC-20261210-wallet-topup-v1).
//
// Every new shared case drives the real decoder, classifier or decision function:
// `wallet_v1_responses`, `credit_display_v1`, `ledger_responses`,
// `usage_summary_responses`, `usage_summary_windows`, `order_list_responses`,
// `order_status_display`, `topup_product_responses`, `apple_transaction_reports`,
// `apple_transaction_results` and `environment_origins`. No test contacts
// pdsh.tonoai.cn, account.tonoai.cn or StoreKit.

import Foundation
import XCTest
@testable import PhoneDSH
import PhoneDSHGateway

final class TonoWalletTopupV1Tests: XCTestCase {
    // MARK: - Shared cases

    private func cases() throws -> [String: Any] {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("spec/v1/golden/tono-account/cases.json"))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    /// Compares only the members the case pins: an absent key means "not judged",
    /// an explicit `null` means "must be nil".
    private func assertSame<T: Equatable>(_ expect: [String: Any], _ key: String, _ actual: T?,
                                          _ name: String, file: StaticString = #filePath,
                                          line: UInt = #line) {
        guard expect.keys.contains(key) else { return }
        XCTAssertEqual(actual, expect[key] as? T, "\(name): \(key)", file: file, line: line)
    }

    private func items(_ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(try cases()[key] as? [[String: Any]], key)
    }

    private func constants() throws -> [String: Any] {
        try XCTUnwrap(try cases()["constants"] as? [String: Any])
    }

    private func body(_ item: [String: Any]) throws -> Data {
        if let text = item["body_text"] as? String { return Data(text.utf8) }
        guard let body = item["body"] else { return Data() }
        return try JSONSerialization.data(withJSONObject: body, options: [.fragmentsAllowed])
    }

    private func accountAnswer(_ item: [String: Any]) throws -> TonoAccountProtocol.Answer? {
        if item["transport_error"] as? Bool == true { return nil }
        return TonoAccountProtocol.Answer(status: try XCTUnwrap(item["status"] as? Int),
                                          headers: item["headers"] as? [String: String] ?? [:],
                                          body: try body(item))
    }

    private func jsonBody(_ object: [String: Any]) throws -> Data {
        try JSONSerialization.data(withJSONObject: object, options: [.fragmentsAllowed])
    }

    private func cloudOutcome(_ item: [String: Any]) throws -> TonoCloudOutcome {
        if item["transport_error"] as? Bool == true { return .transportFailure }
        let answer = try XCTUnwrap(accountAnswer(item))
        return .answer(TonoCloudAnswer(status: answer.status, headers: answer.headers, body: answer.body))
    }

    // MARK: - §12 environments

    func testEnvironmentOriginsAreCoupledAndScoped() throws {
        let constants = try constants()
        XCTAssertEqual(constants["dev_account_origin"] as? String,
                       TonoEnvironment.dev.accountOrigin.absoluteString)
        XCTAssertEqual(constants["dev_cloud_origin"] as? String,
                       TonoEnvironment.dev.cloudOrigin.absoluteString)
        XCTAssertEqual(constants["account_origin"] as? String,
                       TonoEnvironment.production.accountOrigin.absoluteString)
        XCTAssertEqual(constants["cloud_origin"] as? String,
                       TonoEnvironment.production.cloudOrigin.absoluteString)
        XCTAssertEqual(constants["environment_preference_key"] as? String,
                       UserDefaultsTonoEnvironmentStorage.key)

        for item in try items("environment_origins") {
            let environment = try XCTUnwrap(TonoEnvironment(rawValue: try XCTUnwrap(item["environment"] as? String)))
            XCTAssertEqual(environment.accountOrigin.absoluteString, item["account_origin"] as? String)
            XCTAssertEqual(environment.cloudOrigin.absoluteString, item["cloud_origin"] as? String)
            XCTAssertEqual(environment.sessionItemAccount, item["session_item"] as? String)
            XCTAssertEqual(environment.isDevelopment, item["development"] as? Bool)
        }
        // §12.3: an unreadable preference must never land on a development origin.
        XCTAssertEqual(TonoEnvironment.stored(nil), .production)
        XCTAssertEqual(TonoEnvironment.stored("staging"), .production)
        XCTAssertEqual(TonoEnvironment.stored("dev"), .dev)
        XCTAssertEqual(TonoEnvironment.default, .production)
        // §12.1: the two origins can only move together.
        XCTAssertNotEqual(TonoEnvironment.production.cloudOrigin, TonoEnvironment.dev.cloudOrigin)
        XCTAssertNotEqual(TonoEnvironment.production.sessionItemAccount,
                          TonoEnvironment.dev.sessionItemAccount)
    }

    func testEnvironmentSelectionPersistsAndRepublishes() {
        let storage = MemoryEnvironmentStorage(value: nil)
        let selection = TonoEnvironmentSelection(storage: storage)
        XCTAssertEqual(selection.current, .production)
        selection.select(.dev)
        XCTAssertEqual(storage.saved, "dev")
        XCTAssertEqual(selection.current, .dev)
        selection.reload()
        XCTAssertEqual(selection.current, .dev)
        selection.reload()
        XCTAssertEqual(selection.current, .dev)
        let nonsense = MemoryEnvironmentStorage(value: "nonsense")
        XCTAssertEqual(TonoEnvironmentSelection(storage: nonsense).current, .production)
        nonsense.save("dev")
        XCTAssertEqual(TonoEnvironmentSelection(storage: nonsense).current, .dev)
    }

    /// §12.2: each deployment keeps its own session record, and switching drops the
    /// in-memory access token instead of carrying one deployment's token to the other.
    func testSwitchingEnvironmentIsolatesSecretsAndTokens() async throws {
        let service = FakeTonoAccountService()
        let clock = TestClock()
        let production = MemoryTonoAccountStore()
        let dev = MemoryTonoAccountStore()
        let session = TonoAccountSession(
            client: TonoAccountClient(origin: TonoEnvironment.production.accountOrigin, transport: service),
            store: production,
            environment: .production,
            storeFactory: { $0 == .production ? production : dev },
            device: TonoAccountProtocol.DeviceInfo(platform: "ios", deviceName: "iPhone",
                                                  appVersion: "0.1.0", osVersion: "26.1"),
            now: { clock.now })

        let challenge = try await session.requestCode(phone: "+8610000000000")
        try await session.signIn(challenge, code: "123456")
        let productionRecord = try XCTUnwrap(production.record)
        let productionToken = try await session.accessToken()
        XCTAssertNotNil(productionToken)

        await session.switchEnvironment(to: .dev)
        let devState = await session.state
        XCTAssertEqual(devState, .signedOut(notice: nil))
        XCTAssertNil(dev.record)
        XCTAssertEqual(session.environment, .dev)
        XCTAssertEqual(session.cloudOrigin, TonoEnvironment.dev.cloudOrigin)
        let devToken = try await session.accessToken()
        XCTAssertNil(devToken, "a production token must not survive into dev")

        // A dev sign-in writes only the dev item.
        let devChallenge = try await session.requestCode(phone: "+8610000000000")
        try await session.signIn(devChallenge, code: "123456")
        let devRecord = try XCTUnwrap(dev.record)
        XCTAssertNotEqual(devRecord.refreshToken, productionRecord.refreshToken)
        XCTAssertEqual(production.record?.refreshToken, productionRecord.refreshToken)

        // Back to production: the old record (and nothing of dev) is reloaded.
        await session.switchEnvironment(to: .production)
        XCTAssertEqual(production.record?.refreshToken, productionRecord.refreshToken)
        XCTAssertEqual(dev.record?.refreshToken, devRecord.refreshToken)
        XCTAssertEqual(session.environment, .production)
        XCTAssertEqual(session.cloudOrigin, TonoEnvironment.production.cloudOrigin)
        if case .signedIn(let summary) = await session.state {
            XCTAssertEqual(summary.phoneHint, productionRecord.phoneHint)
        } else {
            XCTFail("the production record must be signed in again after switching back")
        }
    }

    // MARK: - §13.1 wallet

    func testWalletV1Decoding() throws {
        for item in try items("wallet_v1_responses") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            let outcome = TonoCloudWalletProtocol.classifyRead(try accountAnswer(item))
            let outcomeName: String
            var wallet: TonoCloudWallet?
            switch outcome {
            case .wallet(let value): outcomeName = "wallet"; wallet = value
            case .protocolError: outcomeName = "protocol_error"
            case .unauthorized: outcomeName = "unauthorized"
            case .rejected: outcomeName = "rejected"
            case .unavailable: outcomeName = "unavailable"
            case .transient: outcomeName = "transient"
            }
            XCTAssertEqual(outcomeName, expect["outcome"] as? String, name)
            guard let wallet else { continue }
            assertSame(expect, "available", wallet.availableMicroCredits, name)
            assertSame(expect, "claimable", wallet.claimable, name)
            assertSame(expect, "debt", wallet.debtMicroCredits, name)
            assertSame(expect, "debt_display", wallet.displayDebt, name)
            assertSame(expect, "can_topup", wallet.canTopUp, name)
            XCTAssertEqual(wallet.allowsTopUp, (expect["can_topup"] as? Bool) ?? false, name)
            // `debt_display` is the display rule: a positive debt never shows 0.
            if let debt = wallet.displayDebt { XCTAssertNotEqual(debt, "0", name) }
            assertSame(expect, "balance", wallet.balanceMicroCredits, name)
            assertSame(expect, "gift", wallet.giftMicroCredits, name)
            assertSame(expect, "paid", wallet.paidMicroCredits, name)
            assertSame(expect, "reserved", wallet.reservedMicroCredits, name)
            assertSame(expect, "mode", wallet.mode, name)
            XCTAssertEqual(wallet.hasDebt, wallet.displayDebt != nil, name)
        }
    }

    // MARK: - §13.2 display

    func testCreditDisplayV1() throws {
        for item in try items("credit_display_v1") {
            let micro = try XCTUnwrap(item["micro"] as? String)
            let expected = item["expect"] as? String
            switch try XCTUnwrap(item["style"] as? String) {
            case "available":
                XCTAssertEqual(TonoCreditFormat.amount(micro), expected, micro)
                XCTAssertEqual(TonoCloudWalletProtocol.displayCredits(micro), expected, micro)
            case "debt":
                XCTAssertEqual(TonoCreditFormat.debt(micro), expected, micro)
            case "delta":
                XCTAssertEqual(TonoCreditFormat.delta(micro), expected, micro)
            default:
                XCTFail("unknown display style")
            }
        }
        // §13.2: a positive debt never renders as zero.
        for micro in ["1", "2", "9999"] {
            XCTAssertNotEqual(TonoCreditFormat.debt(micro), "0", micro)
        }
    }

    // MARK: - §13.3 ledger

    func testLedgerResponses() throws {
        for item in try items("ledger_responses") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            let outcome = TonoLedgerProtocol.classify(try cloudOutcome(item))
            switch outcome {
            case .page(let page):
                XCTAssertEqual("page", expect["outcome"] as? String, name)
                XCTAssertEqual(page.entries.count, expect["count"] as? Int, name)
                XCTAssertEqual(page.nextCursor, expect["next_cursor"] as? String, name)
                if let kinds = expect["kinds"] as? [String] {
                    XCTAssertEqual(page.entries.map { $0.kind.raw ?? "unknown" }, kinds, name)
                }
                if let labels = expect["labels"] as? [String] {
                    XCTAssertEqual(page.entries.map(\.kind.label), labels, name)
                }
            case .invalidCursor:
                XCTAssertEqual("invalid_cursor", expect["outcome"] as? String, name)
            case .protocolError:
                XCTAssertEqual("protocol_error", expect["outcome"] as? String, name)
            case .unauthorized:
                XCTAssertEqual("unauthorized", expect["outcome"] as? String, name)
            case .signedOut, .rejected, .transient:
                XCTFail("\(name): unexpected outcome")
            }
        }
    }

    func testLedgerPaginationAndRequestId() async throws {
        let transport = ScriptedCloudTransport(answers: [
            TonoAccountProtocol.Answer(status: 200, headers: ["x-request-id": "req_page_1"],
                                       body: try jsonBody(["data": [], "next_cursor": "cur_2"])),
            TonoAccountProtocol.Answer(status: 200, headers: ["x-request-id": "req_page_2"],
                                       body: try jsonBody(["data": [], "next_cursor": NSNull()])),
        ])
        let client = TonoCloudClient(origin: TonoEnvironment.production.cloudOrigin,
                                     transport: transport, tokens: StaticTokens("at_TEST"))
        let first = await client.get(TonoLedgerProtocol.path,
                                     query: TonoLedgerProtocol.request(cursor: nil))
        let firstPage = try XCTUnwrap(first.answer)
        XCTAssertEqual(firstPage.requestID, "req_page_1")
        let cursor = TonoLedgerProtocol.classify(.answer(firstPage))
        guard case .page(let page) = cursor else { return XCTFail("expected a page") }
        XCTAssertEqual(page.nextCursor, "cur_2")

        let second = await client.get(TonoLedgerProtocol.path,
                                      query: TonoLedgerProtocol.request(cursor: page.nextCursor))
        XCTAssertEqual(second.answer?.requestID, "req_page_2")
        let urls = await transport.urls
        XCTAssertEqual(urls.count, 2)
        XCTAssertEqual(urls.first?.query?.contains("limit=50"), true)
        XCTAssertEqual(urls.last?.query?.contains("cursor=cur_2"), true)
        XCTAssertEqual(urls.last?.path, "/v1/wallet/ledger")
        let limitIsClamped = TonoLedgerProtocol.request(limit: 500)
        XCTAssertEqual(limitIsClamped.first?.value, "100")
        XCTAssertEqual(TonoLedgerProtocol.request(limit: 0).first?.value, "1")
    }

    // MARK: - §13.8 usage

    func testUsageSummaryResponses() throws {
        for item in try items("usage_summary_responses") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            let outcome = TonoUsageProtocol.classify(try cloudOutcome(item))
            switch outcome {
            case .summary(let summary):
                XCTAssertEqual("summary", expect["outcome"] as? String, name)
                assertSame(expect, "since", summary.since, name)
                assertSame(expect, "until", summary.until, name)
                XCTAssertEqual(summary.days.count, expect["days"] as? Int, name)
                assertSame(expect, "total", summary.totalMicroCredits, name)
                assertSame(expect, "total_display", summary.displayTotal, name)
                if let today = item["today"] as? String, let cacheable = expect["cacheable"] as? Bool {
                    XCTAssertEqual(summary.cacheable(today: today), cacheable, name)
                }
                XCTAssertEqual(summary.isEmpty, (expect["days"] as? Int) == 0, name)
            case .rangeTooLarge:
                XCTAssertEqual("range_too_large", expect["outcome"] as? String, name)
            case .invalidRequest:
                XCTAssertEqual("invalid_request", expect["outcome"] as? String, name)
            case .protocolError:
                XCTAssertEqual("protocol_error", expect["outcome"] as? String, name)
            case .signedOut, .unauthorized, .rejected, .transient:
                XCTFail("\(name): unexpected outcome")
            }
        }
    }

    func testUsageSummaryWindows() throws {
        for item in try items("usage_summary_windows") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            let outcome = TonoUsageProtocol.window(
                since: item["since"] as? String,
                until: item["until"] as? String,
                timeZone: item["tz"] as? String ?? TonoUsageProtocol.defaultTimeZone,
                today: try XCTUnwrap(item["today"] as? String))
            switch outcome {
            case .window(let window):
                XCTAssertEqual("window", expect["outcome"] as? String, name)
                XCTAssertEqual(window.since, expect["since"] as? String, name)
                XCTAssertEqual(window.until, expect["until"] as? String, name)
                XCTAssertEqual(window.days, expect["days"] as? Int, name)
            case .rangeTooLarge:
                XCTAssertEqual("range_too_large", expect["outcome"] as? String, name)
            case .invalidRange:
                XCTAssertEqual("invalid_range", expect["outcome"] as? String, name)
            case .invalidDate:
                XCTAssertEqual("invalid_date", expect["outcome"] as? String, name)
            case .invalidTimeZone:
                XCTAssertEqual("invalid_time_zone", expect["outcome"] as? String, name)
            }
        }
        // §13.8: the usage page's 30/92-day picker resolves `since` through the
        // shared civil-date helper, so the 30-day span always includes today.
        XCTAssertEqual(TonoUsageProtocol.sinceDate(lastDays: 30, until: "2026-12-10"), "2026-11-11")
        XCTAssertEqual(TonoUsageProtocol.sinceDate(lastDays: 1, until: "2026-12-10"), "2026-12-10")
        XCTAssertEqual(TonoUsageProtocol.sinceDate(lastDays: 92, until: "2026-12-10"), "2026-09-10")
        XCTAssertNil(TonoUsageProtocol.sinceDate(lastDays: 30, until: "2026-02-30"))
        XCTAssertNil(TonoUsageProtocol.sinceDate(lastDays: 0, until: "2026-12-10"))
        XCTAssertEqual(try constants()["usage_summary_max_days"] as? Int, TonoUsageProtocol.maxDays)
        XCTAssertEqual(try constants()["usage_summary_default_days"] as? Int, TonoUsageProtocol.defaultDays)
        XCTAssertEqual(try constants()["usage_summary_path"] as? String, TonoUsageProtocol.path)
        XCTAssertEqual(try constants()["usage_summary_default_tz"] as? String,
                       TonoUsageProtocol.defaultTimeZone)
        // §13.8: today's bucket is never cached; yesterday's may be.
        let today = "2026-12-10"
        let fresh = TonoUsageSummary(since: today, until: today, timeZone: "Asia/Shanghai",
                                     priceVersions: [], days: [TonoUsageDay(date: today,
                                                                          chargedMicroCredits: "1",
                                                                          routes: [])])
        XCTAssertFalse(fresh.cacheable(today: today))
        XCTAssertTrue(fresh.cacheable(today: "2026-12-11"))
    }

    // MARK: - §13.4 orders and products

    func testOrderListResponses() throws {
        for item in try items("order_list_responses") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            switch TonoTopupOrdersProtocol.classify(try cloudOutcome(item)) {
            case .page(let page):
                XCTAssertEqual("page", expect["outcome"] as? String, name)
                XCTAssertEqual(page.orders.count, expect["count"] as? Int, name)
                XCTAssertEqual(page.nextCursor, expect["next_cursor"] as? String, name)
                if let labels = expect["labels"] as? [String] {
                    XCTAssertEqual(page.orders.map(\.status.label), labels, name)
                }
                if let credits = expect["credits"] as? [String] {
                    XCTAssertEqual(page.orders.map(\.displayCredits), credits, name)
                }
            case .invalidCursor:
                XCTAssertEqual("invalid_cursor", expect["outcome"] as? String, name)
            case .protocolError:
                XCTAssertEqual("protocol_error", expect["outcome"] as? String, name)
            case .unauthorized:
                XCTAssertEqual("unauthorized", expect["outcome"] as? String, name)
            case .signedOut, .rejected, .transient:
                XCTFail("\(name): unexpected outcome")
            }
        }
        for item in try items("order_status_display") {
            let raw = try XCTUnwrap(item["status"] as? String)
            XCTAssertEqual(TonoTopupOrderStatus(raw: raw).label, item["expect"] as? String, raw)
        }
        XCTAssertEqual(TonoTopupOrdersProtocol.detailPath(orderID: "top_01"), "/v1/topup/orders/top_01")
        XCTAssertEqual(TonoTopupOrdersProtocol.request(limit: 0).first?.value, "1")
        XCTAssertEqual(TonoTopupOrdersProtocol.request(limit: 999).first?.value, "100")
    }

    /// §13.4: `GET /v1/topup/orders/{id}` for the detail sheet. The id becomes one
    /// path segment and nothing else, and a 404 is `not_found`, never a retry.
    func testOrderDetailPathAndOutcomes() throws {
        // Valid: exactly the payload `Id` grammar, at its length limit.
        XCTAssertEqual(TonoTopupOrderDetailProtocol.path(orderID: "top_01"), "/v1/topup/orders/top_01")
        XCTAssertEqual(TonoTopupOrderDetailProtocol.path(orderID: "1f0a8c4e-9b2d-4a7e-8f11-000000000001"),
                       "/v1/topup/orders/1f0a8c4e-9b2d-4a7e-8f11-000000000001")
        XCTAssertEqual(TonoTopupOrderDetailProtocol.path(orderID: String(repeating: "a", count: 128)),
                       "/v1/topup/orders/" + String(repeating: "a", count: 128))
        XCTAssertEqual(TonoTopupOrderDetailProtocol.ordersPath, TonoTopupOrdersProtocol.path)
        XCTAssertEqual(try constants()["topup_orders_path"] as? String,
                       TonoTopupOrderDetailProtocol.ordersPath)

        // Never a path segment: traversal, separators, emptiness, whitespace,
        // controls and over-length values are refused before a request exists.
        for rejected in ["../x", "a/b", "", ".", "..", " ", "top 01", "top\n01", "top\u{0}1",
                         String(repeating: "a", count: 129), "top?x", "top#x", "http://x",
                         "top%2Fx"] {
            XCTAssertNil(TonoTopupOrderDetailProtocol.path(orderID: rejected), rejected)
        }

        let canonical = try jsonBody([
            "id": "top_01", "channel": "apple_iap", "sku": "c6i",
            "store_product_id": "pdsh.credits.6", "status": "paid", "environment": "Production",
            "credits_micro_credits": "6000000000", "refunded_micro_credits": "0",
            "paid_currency": "CNY", "paid_amount_milli": "6000",
            "store_transaction_id": "2000000812345678",
            "created_at": "2026-12-10T09:30:40Z", "paid_at": "2026-12-10T09:31:00Z",
        ])
        func outcome(_ status: Int, _ body: Data) -> TonoTopupOrderDetailProtocol.Outcome {
            TonoTopupOrderDetailProtocol.classify(.answer(TonoCloudAnswer(status: status, headers: [:], body: body)))
        }

        // 200 bare and `{"order": …}` wrapped are both one clean decode.
        guard case .order(let direct) = outcome(200, canonical) else {
            return XCTFail("a bare order object must decode")
        }
        XCTAssertEqual(direct.id, "top_01")
        XCTAssertEqual(direct.status, .paid)
        XCTAssertEqual(direct.displayCredits, "6000")
        guard case .order(let wrapped) = outcome(200, try jsonBody(["order": [
            "id": "top_02", "channel": "apple_iap", "sku": NSNull(),
            "store_product_id": "pdsh.credits.6", "status": "held_for_review",
            "environment": "Sandbox", "credits_micro_credits": "6000000000",
            "refunded_micro_credits": "0", "store_transaction_id": "2000000812345678",
            "created_at": "2026-12-10T09:30:40Z",
        ]])) else {
            return XCTFail("a wrapped order object must decode")
        }
        XCTAssertEqual(wrapped.status.label, "处理中")
        XCTAssertTrue(wrapped.isSandbox)

        // A required member missing or of the wrong type fails the whole object,
        // in both shapes.
        XCTAssertEqual(outcome(200, Data("{\"id\":\"top_01\"}".utf8)), .protocolError)
        XCTAssertEqual(outcome(200, Data("{\"order\":{\"id\":\"top_01\"}}".utf8)), .protocolError)
        XCTAssertEqual(outcome(200, Data("[]".utf8)), .protocolError)
        XCTAssertEqual(outcome(200, Data("not json".utf8)), .protocolError)
        XCTAssertEqual(outcome(200, Data()), .protocolError)
        var missingStatus = try XCTUnwrap(JSONSerialization.jsonObject(with: canonical) as? [String: Any])
        missingStatus.removeValue(forKey: "status")
        XCTAssertEqual(outcome(200, try jsonBody(missingStatus)), .protocolError)
        var wrongCredits = try XCTUnwrap(JSONSerialization.jsonObject(with: canonical) as? [String: Any])
        wrongCredits["credits_micro_credits"] = 6000
        XCTAssertEqual(outcome(200, try jsonBody(wrongCredits)), .protocolError)

        XCTAssertEqual(outcome(404, Data("{\"error\":{\"code\":\"not_found\"}}".utf8)), .notFound)
        XCTAssertEqual(outcome(401, Data()), .unauthorized)
        XCTAssertEqual(outcome(403, Data()), .rejected)
        XCTAssertEqual(outcome(500, Data()), .transient)
        XCTAssertEqual(outcome(429, Data()), .transient)
        XCTAssertEqual(TonoTopupOrderDetailProtocol.classify(.transportFailure), .transient)
        XCTAssertEqual(TonoTopupOrderDetailProtocol.classify(.signedOut), .signedOut)
        // An over-long body is unreadable by design.
        XCTAssertEqual(TonoTopupOrderDetailProtocol.classify(.answer(TonoCloudAnswer(
            status: 200, headers: [:], body: Data(), bodyTruncated: true))), .protocolError)
    }

    func testTopupProductResponses() throws {
        for item in try items("topup_product_responses") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            switch TonoTopupProductsProtocol.classify(try cloudOutcome(item)) {
            case .list(let list):
                XCTAssertEqual("list", expect["outcome"] as? String, name)
                XCTAssertEqual(list.enabled, expect["enabled"] as? Bool, name)
                XCTAssertEqual(list.isAvailable, expect["available"] as? Bool, name)
                if let storeIDs = expect["store_ids"] as? [String] {
                    XCTAssertEqual(list.products.map(\.storeProductID), storeIDs, name)
                }
                if let credits = expect["credits"] as? [String] {
                    XCTAssertEqual(list.products.map(\.displayCredits), credits, name)
                }
                // §13.4: the reference price exists but is never the display price.
                for product in list.products {
                    XCTAssertGreaterThan(product.referenceAmountFen, 0)
                }
            case .protocolError:
                XCTAssertEqual("protocol_error", expect["outcome"] as? String, name)
            case .unavailable:
                XCTAssertEqual("unavailable", expect["outcome"] as? String, name)
            case .signedOut, .unauthorized, .rejected, .transient:
                XCTFail("\(name): unexpected outcome")
            }
        }
        XCTAssertEqual(TonoTopupProductsProtocol.query().first?.value, "apple_iap")
        XCTAssertEqual(try constants()["topup_products_path"] as? String, TonoTopupProductsProtocol.path)
        XCTAssertEqual(try constants()["topup_account_token_path"] as? String,
                       TonoAppleAccountTokenProtocol.path)
        XCTAssertEqual(try constants()["topup_transactions_path"] as? String,
                       TonoAppleTopupFinishPolicy.path)
        XCTAssertEqual(try constants()["topup_orders_path"] as? String, TonoTopupOrdersProtocol.path)
        XCTAssertEqual(try constants()["signed_transaction_info_max_bytes"] as? Int,
                       TonoAppleTopupFinishPolicy.maximumJWSBytes)
        XCTAssertEqual(try constants()["ledger_default_limit"] as? Int, TonoLedgerProtocol.defaultLimit)
        XCTAssertEqual(try constants()["topup_orders_default_limit"] as? Int,
                       TonoTopupOrdersProtocol.defaultLimit)
        XCTAssertEqual(try constants()["cloud_me_path"] as? String, TonoCloudProfile.path)
    }

    // MARK: - §13.6 finish whitelist

    func testAppleTransactionReports() throws {
        for item in try items("apple_transaction_reports") {
            let name = try XCTUnwrap(item["name"] as? String)
            let expect = try XCTUnwrap(item["expect"] as? [String: Any])
            let verdict = TonoAppleTopupFinishPolicy.decide(try cloudOutcome(item))
            let decisionName: String
            switch verdict.decision {
            case .finish(let answer):
                decisionName = "finish"
                if let result = expect["result"] as? String {
                    XCTAssertEqual(answer?.result.raw, result, name)
                    XCTAssertEqual(answer?.result.text, expect["result_text"] as? String ?? answer?.result.text, name)
                    XCTAssertEqual(answer?.result.needsSupportDetails,
                                   expect["needs_support"] as? Bool ?? false, name)
                }
                if expect.keys.contains("order_id") {
                    XCTAssertEqual(answer?.orderID, expect["order_id"] as? String, name)
                }
            case .reauthenticate: decisionName = "reauthenticate"
            case .retry: decisionName = "retry"
            case .hold: decisionName = "hold"
            }
            XCTAssertEqual(decisionName, expect["decision"] as? String, name)
            XCTAssertEqual(verdict.finishes, expect["finish"] as? Bool, name)
            if expect.keys.contains("request_id") {
                XCTAssertEqual(verdict.requestID, expect["request_id"] as? String, name)
            }
            if expect.keys.contains("error_code") {
                XCTAssertEqual(verdict.errorCode, expect["error_code"] as? String, name)
            }
            if case .retry(let after) = verdict.decision {
                XCTAssertEqual(after, expect["retry_after"] as? Int, name)
            }
            if case .hold(let failure) = verdict.decision, let expected = expect["hold"] as? String {
                XCTAssertEqual(holdName(failure), expected, name)
            }
        }
        // The 200-with-unknown-result and the 200-HTML cases are the two the review
        // (P0-1) called out: they must never finish.
        let unknownResult = TonoCloudOutcome.answer(TonoCloudAnswer(
            status: 200, headers: [:],
            body: Data("{\"result\":\"pending_review\",\"order\":null}".utf8)))
        XCTAssertFalse(TonoAppleTopupFinishPolicy.decide(unknownResult).finishes)
        let html = TonoCloudOutcome.answer(TonoCloudAnswer(status: 200, headers: [:],
                                                          body: Data("<html>ok</html>".utf8)))
        XCTAssertFalse(TonoAppleTopupFinishPolicy.decide(html).finishes)
        let truncated = TonoCloudOutcome.answer(TonoCloudAnswer(
            status: 200, headers: [:], body: Data(), bodyTruncated: true))
        XCTAssertFalse(TonoAppleTopupFinishPolicy.decide(truncated).finishes)
        // §13.6: only `invalid_transaction` finishes a 400.
        let invalidRequest = TonoCloudOutcome.answer(TonoCloudAnswer(
            status: 400, headers: [:],
            body: Data("{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"invalid_request\",\"message\":\"m\",\"request_id\":\"r\"}}".utf8)))
        XCTAssertFalse(TonoAppleTopupFinishPolicy.decide(invalidRequest).finishes)
        let invalidTransaction = TonoCloudOutcome.answer(TonoCloudAnswer(
            status: 400, headers: [:],
            body: Data("{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"invalid_transaction\",\"message\":\"m\",\"request_id\":\"r\"}}".utf8)))
        XCTAssertTrue(TonoAppleTopupFinishPolicy.decide(invalidTransaction).finishes)
    }

    private func holdName(_ failure: TonoAppleTopupFinishPolicy.Failure) -> String {
        switch failure {
        case .notSignedIn: return "not_signed_in"
        case .invalidRequest: return "invalid_request"
        case .unreadableBody: return "unreadable_body"
        case .unknownResult: return "unknown_result"
        case .forbidden: return "forbidden"
        case .payloadTooLarge: return "payload_too_large"
        case .unexpectedStatus: return "unexpected_status"
        }
    }

    func testAppleTransactionResultTexts() throws {
        for item in try items("apple_transaction_results") {
            let raw = try XCTUnwrap(item["result"] as? String)
            let result = TonoAppleTopupResult(raw: raw)
            XCTAssertEqual(result.text, item["text"] as? String, raw)
            XCTAssertEqual(result.isKnown, item["finish_when_200"] as? Bool, raw)
        }
        XCTAssertEqual(TonoAppleTopupResult(raw: "something_new"), .unknown("something_new"))
        XCTAssertEqual(TonoAppleTopupResult(raw: "something_new").text, "处理中，稍后可在充值记录里查看")
    }

    func testReportBodyBounds() throws {
        XCTAssertNil(TonoAppleTopupFinishPolicy.requestBody(jws: ""))
        XCTAssertNotNil(TonoAppleTopupFinishPolicy.requestBody(jws: "a"))
        let atLimit = String(repeating: "a", count: TonoAppleTopupFinishPolicy.maximumJWSBytes)
        XCTAssertEqual(TonoAppleTopupFinishPolicy.requestBody(jws: atLimit)?["signed_transaction_info"] as? String,
                       atLimit)
        let tooLong = String(repeating: "a", count: TonoAppleTopupFinishPolicy.maximumJWSBytes + 1)
        XCTAssertNil(TonoAppleTopupFinishPolicy.requestBody(jws: tooLong))
    }

    func testRetryPolicy() {
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 1, retryAfter: nil), 2)
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 2, retryAfter: nil), 4)
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 9, retryAfter: nil), 60)
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 1, retryAfter: 30), 30)
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 1, retryAfter: 0), 1)
        XCTAssertEqual(TonoAppleTopupRetryPolicy.delaySeconds(attempt: 1, retryAfter: 9_999), 120)
    }

    // MARK: - §13.5 reporting pipeline

    func testReporterSerializesPerTransaction() async throws {
        let recorder = ReportRecorder(outcome: .answer(TonoCloudAnswer(
            status: 200, headers: ["x-request-id": "req_dedup"],
            body: Data("{\"result\":\"credited\",\"order\":null,\"wallet\":{\"available_micro_credits\":\"1\",\"claimable\":false}}".utf8))))
        let reporter = TonoAppleTopupReporter(dependencies: .init(
            isSignedIn: { true },
            report: { _ in await recorder.report() },
            finish: { id in await recorder.finish(id) }))

        async let first = reporter.submit(transactionID: "2000000000000001", jws: "jws_a")
        async let second = reporter.submit(transactionID: "2000000000000001", jws: "jws_a")
        let outcomes = await [first, second]

        let posts = await recorder.posts
        let finished = await recorder.finishedIDs
        XCTAssertEqual(posts, 1, "the same transaction must be reported once")
        XCTAssertEqual(finished, ["2000000000000001"])
        let reported = outcomes.compactMap { outcome -> TonoAppleTopupReporter.Report? in
            if case .report(let report) = outcome { return report }
            return nil
        }
        XCTAssertEqual(reported.count, 1)
        XCTAssertEqual(reported.first?.verdict.requestID, "req_dedup")
        XCTAssertEqual(reported.first?.finished, true)
        XCTAssertTrue(outcomes.contains(.alreadyInFlight))
    }

    func testReporterSerializesConcurrentReportsAndReleasesTheID() async throws {
        let recorder = ReportRecorder(outcome: .transportFailure)
        let reporter = TonoAppleTopupReporter(dependencies: .init(
            isSignedIn: { true },
            report: { _ in await recorder.report() },
            finish: { id in await recorder.finish(id) }))
        _ = await reporter.submit(transactionID: "t1", jws: "jws")
        _ = await reporter.submit(transactionID: "t1", jws: "jws")
        let posts = await recorder.posts
        XCTAssertEqual(posts, 2, "an id is released after the answer is classified")
        let idle = await reporter.inFlightIDs
        XCTAssertTrue(idle.isEmpty)
    }

    /// §13.5: signed out sends nothing and finishes nothing, and never prompts.
    func testReporterSignedOutDoesNothing() async throws {
        let recorder = ReportRecorder(outcome: .answer(TonoCloudAnswer(status: 200, headers: [:],
                                                                      body: Data("{\"result\":\"credited\"}".utf8))))
        let reporter = TonoAppleTopupReporter(dependencies: .init(
            isSignedIn: { false },
            report: { _ in await recorder.report() },
            finish: { id in await recorder.finish(id) }))
        let outcome = await reporter.submit(transactionID: "2000000000000002", jws: "jws")
        XCTAssertEqual(outcome, .signedOut)
        let posts = await recorder.posts
        let finished = await recorder.finishedIDs
        XCTAssertEqual(posts, 0)
        XCTAssertTrue(finished.isEmpty)
    }

    func testReporterNeverFinishesOnHoldOrRetry() async throws {
        for (outcome, finishes) in [
            (TonoCloudOutcome.answer(TonoCloudAnswer(status: 200, headers: [:],
                                                     body: Data("<html>portal</html>".utf8))), false),
            (TonoCloudOutcome.answer(TonoCloudAnswer(status: 413, headers: [:], body: Data("{}".utf8))), false),
            (TonoCloudOutcome.answer(TonoCloudAnswer(status: 403, headers: [:], body: Data("{}".utf8))), false),
            (TonoCloudOutcome.answer(TonoCloudAnswer(status: 503, headers: ["retry-after": "30"],
                                                     body: Data("{\"error\":{\"type\":\"api_error\",\"code\":\"channel_unavailable\",\"message\":\"m\",\"request_id\":\"r\"}}".utf8))), false),
            (TonoCloudOutcome.transportFailure, false),
            (TonoCloudOutcome.answer(TonoCloudAnswer(status: 400, headers: [:],
                                                     body: Data("{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"invalid_transaction\",\"message\":\"m\",\"request_id\":\"r\"}}".utf8))), true),
        ] {
            let recorder = ReportRecorder(outcome: outcome)
            let reporter = TonoAppleTopupReporter(dependencies: .init(
                isSignedIn: { true },
                report: { _ in await recorder.report() },
                finish: { id in await recorder.finish(id) }))
            let result = await reporter.submit(transactionID: "t", jws: "jws")
            guard case .report(let report) = result else { return XCTFail("expected a report") }
            XCTAssertEqual(report.finished, finishes)
            let finished = await recorder.finishedIDs
            XCTAssertEqual(finished.isEmpty, !finishes)
        }
    }

    func testReporterRefusesAnUnverifiablePayload() async throws {
        let recorder = ReportRecorder(outcome: .transportFailure)
        let reporter = TonoAppleTopupReporter(dependencies: .init(
            isSignedIn: { true },
            report: { _ in await recorder.report() },
            finish: { id in await recorder.finish(id) }))
        let outcome = await reporter.submit(transactionID: "t",
                                            jws: String(repeating: "a",
                                                        count: TonoAppleTopupFinishPolicy.maximumJWSBytes + 1))
        XCTAssertEqual(outcome, .unverifiablePayload)
        let posts = await recorder.posts
        XCTAssertEqual(posts, 0)
    }

    // MARK: - §12.4 account-token cache

    func testAccountTokenCacheIsolatedPerEnvironmentAndAccount() {
        let cache = TonoAppleAccountTokenCache()
        let tokenA = "11111111-1111-1111-1111-111111111111"
        let tokenB = "22222222-2222-2222-2222-222222222222"
        cache.store(tokenA, environment: "production", accountID: "acc_A")
        cache.store(tokenB, environment: "production", accountID: "acc_B")
        XCTAssertEqual(cache.token(environment: "production", accountID: "acc_A"), tokenA)
        XCTAssertEqual(cache.token(environment: "production", accountID: "acc_B"), tokenB)
        XCTAssertNil(cache.token(environment: "dev", accountID: "acc_A"),
                     "a production token must never be reused on dev")

        cache.store(tokenB, environment: "dev", accountID: "acc_A")
        XCTAssertEqual(cache.token(environment: "dev", accountID: "acc_A"), tokenB)
        cache.invalidate(environment: "dev")
        XCTAssertNil(cache.token(environment: "dev", accountID: "acc_A"))
        XCTAssertEqual(cache.token(environment: "production", accountID: "acc_A"), tokenA)
        cache.invalidate()
        XCTAssertNil(cache.token(environment: "production", accountID: "acc_A"))
        cache.invalidate(environment: "never")

        XCTAssertTrue(TonoAppleAccountTokenCache.isValid(tokenA))
        XCTAssertFalse(TonoAppleAccountTokenCache.isValid("11111111-1111-1111-1111-11111111111G"))
        XCTAssertFalse(TonoAppleAccountTokenCache.isValid("11111111111111111111111111111111"))
        XCTAssertFalse(TonoAppleAccountTokenCache.isValid("11111111-1111-1111-1111-1111111111111"))
    }

    func testAccountTokenDecoding() {
        func outcome(_ status: Int, _ body: String) -> TonoCloudOutcome {
            .answer(TonoCloudAnswer(status: status, headers: [:], body: Data(body.utf8)))
        }
        XCTAssertEqual(TonoAppleAccountTokenProtocol.classify(
            outcome(200, "{\"app_account_token\":\"11111111-1111-1111-1111-111111111111\"}")),
                       .token("11111111-1111-1111-1111-111111111111"))
        XCTAssertEqual(TonoAppleAccountTokenProtocol.classify(
            outcome(200, "{\"app_account_token\":\"NOT-A-UUID\"}")), .protocolError)
        XCTAssertEqual(TonoAppleAccountTokenProtocol.classify(outcome(403, "{}")), .rejected)
        XCTAssertEqual(TonoAppleAccountTokenProtocol.classify(.signedOut), .signedOut)
    }

    // MARK: - §13.4 cloud account id

    func testCloudAccountIDDecoding() {
        func outcome(_ status: Int, _ body: String) -> TonoCloudOutcome {
            .answer(TonoCloudAnswer(status: status, headers: [:], body: Data(body.utf8)))
        }
        XCTAssertEqual(TonoCloudProfile.classify(outcome(200, "{\"account_id\":\"acc_123:4\"}")),
                       .account("acc_123:4"))
        XCTAssertEqual(TonoCloudProfile.classify(outcome(200, "{\"id\":\"acc_123\"}")), .protocolError)
        XCTAssertEqual(TonoCloudProfile.classify(outcome(200, "{\"account_id\":\"bad id\"}")), .protocolError)
        XCTAssertEqual(TonoCloudProfile.classify(outcome(401, "{}")), .unauthorized)
        XCTAssertEqual(TonoCloudProfile.classify(.signedOut), .signedOut)
        XCTAssertEqual(TonoCloudProfile.classify(.transportFailure), .transient)
    }

    // MARK: - §5 / §13 client behaviour

    func testCloudClientRefreshRetriesOnceAndKeepsRequestId() async throws {
        let tokens = RotatingTokens(values: ["at_old", "at_new"])
        let transport = ScriptedCloudTransport(answers: [
            TonoAccountProtocol.Answer(status: 401, headers: ["x-request-id": "req_401"],
                                       body: Data("{\"error\":{\"type\":\"authentication_error\",\"code\":\"credential_expired\",\"message\":\"m\",\"request_id\":\"req_401\"}}".utf8)),
            TonoAccountProtocol.Answer(status: 200, headers: ["x-request-id": "req_ok"],
                                       body: Data("{\"available_micro_credits\":\"1\",\"claimable\":false}".utf8)),
        ])
        let client = TonoCloudClient(origin: TonoEnvironment.dev.cloudOrigin,
                                     transport: transport, tokens: tokens)
        let outcome = await client.get(TonoCloudWalletProtocol.walletPath)
        XCTAssertEqual(outcome.answer?.status, 200)
        XCTAssertEqual(outcome.answer?.requestID, "req_ok")
        let urls = await transport.urls
        XCTAssertEqual(urls.count, 2)
        XCTAssertEqual(urls.first?.host, "pdsh.dev.tonolive.cn")
        let auth = await transport.authorizations
        XCTAssertEqual(auth, ["Bearer at_old", "Bearer at_new"])

        // A persistent 401 is answered, not looped.
        let stubborn = ScriptedCloudTransport(answers: [
            TonoAccountProtocol.Answer(status: 401, headers: [:], body: Data()),
            TonoAccountProtocol.Answer(status: 401, headers: [:], body: Data()),
        ])
        let stubbornClient = TonoCloudClient(origin: TonoEnvironment.production.cloudOrigin,
                                            transport: stubborn,
                                            tokens: RotatingTokens(values: ["at_1", "at_2", "at_3"]))
        let stuck = await stubbornClient.get(TonoCloudWalletProtocol.walletPath)
        XCTAssertEqual(stuck.answer?.status, 401)
        let stubbornURLs = await stubborn.urls
        XCTAssertEqual(stubbornURLs.count, 2)
    }

    func testCloudClientSignedOutSendsNothing() async {
        let transport = ScriptedCloudTransport(answers: [])
        let client = TonoCloudClient(origin: TonoEnvironment.production.cloudOrigin,
                                     transport: transport, tokens: StaticTokens(nil))
        let outcome = await client.get(TonoLedgerProtocol.path)
        XCTAssertEqual(outcome, .signedOut)
        let urls = await transport.urls
        XCTAssertTrue(urls.isEmpty)
    }

    /// §13.9: 402 and 429 `concurrency_limit` are classified, never retried here.
    func testBillingAnswers() {
        let policy = TonoCloudResponsePolicy(origins: [TonoEnvironment.production.cloudOrigin.absoluteString])
        let url = TonoEnvironment.production.cloudOrigin.appendingPathComponent("v1/wallet")
        func body(_ code: String) -> Data {
            Data("{\"error\":{\"type\":\"billing_error\",\"code\":\"\(code)\",\"message\":\"m\",\"request_id\":\"r\"}}".utf8)
        }
        XCTAssertEqual(policy.billingAnswer(url: url, status: 402,
                                            headers: [:], body: body("credits_not_claimed")),
                       .creditsNotClaimed)
        XCTAssertEqual(policy.billingAnswer(url: url, status: 402,
                                            headers: [:], body: body("insufficient_credits")),
                       .insufficientCredits)
        XCTAssertEqual(policy.billingAnswer(url: url, status: 429,
                                            headers: ["Retry-After": "7"],
                                            body: body("concurrency_limit")),
                       .concurrencyLimited(retryAfterSeconds: 7))
        XCTAssertNil(policy.billingAnswer(url: url, status: 429,
                                          headers: [:], body: body("rate_limited")))
        XCTAssertNil(policy.billingAnswer(url: url, status: 402, headers: [:], body: Data()))
        let other = TonoEnvironment.dev.cloudOrigin.appendingPathComponent("v1/wallet")
        XCTAssertNil(policy.billingAnswer(url: other, status: 402,
                                          headers: [:], body: body("insufficient_credits")),
                     "another deployment's 402 is not inspected by the production policy")
        XCTAssertEqual(policy.creditsCondition(url: url, status: 402,
                                               body: body("insufficient_credits")), .insufficient)
    }

    /// §11 + §13.9: the one value the app renders. A 429 is never
    /// `insufficient_credits`, and `Retry-After` is only named when the cloud
    /// actually sent a usable one.
    func testBillingNoticeCoversAllThreeAnswers() {
        let policy = TonoCloudResponsePolicy(origins: [TonoEnvironment.production.cloudOrigin.absoluteString])
        let url = TonoEnvironment.production.cloudOrigin.appendingPathComponent("v1/llm/anthropic/v1/messages")
        func body(_ code: String) -> Data {
            Data("{\"error\":{\"type\":\"billing_error\",\"code\":\"\(code)\"}}".utf8)
        }
        func notice(_ status: Int, _ headers: [String: String], _ body: Data) -> TonoBillingNotice? {
            policy.billingNotice(url: url, status: status, headers: headers, body: body)
        }

        XCTAssertEqual(notice(402, [:], body("credits_not_claimed")), .creditsNotClaimed)
        XCTAssertEqual(notice(402, [:], body("insufficient_credits")), .insufficientCredits)
        // §11: an unreadable 402 is still a credits answer, never nil.
        XCTAssertEqual(notice(402, [:], Data()), .unspecifiedCredits)
        XCTAssertEqual(notice(402, [:], Data("not json".utf8)), .unspecifiedCredits)

        XCTAssertEqual(notice(429, ["Retry-After": "7"], body("concurrency_limit")),
                       .concurrencyLimited(retryAfterSeconds: 7))
        XCTAssertEqual(notice(429, ["retry-after": "90"], body("concurrency_limit")),
                       .concurrencyLimited(retryAfterSeconds: 30), "§6 caps the wait at 30 s")
        XCTAssertEqual(notice(429, [:], body("concurrency_limit")),
                       .concurrencyLimited(retryAfterSeconds: nil),
                       "no header: the UI says 稍后再试, not 1 秒")
        XCTAssertEqual(notice(429, ["Retry-After": "Wed, 21 Oct 2026 07:28:00 GMT"],
                              body("concurrency_limit")),
                       .concurrencyLimited(retryAfterSeconds: nil))
        XCTAssertNil(notice(429, ["Retry-After": "3"], body("rate_limited")))
        XCTAssertNil(notice(429, [:], Data()), "a bodiless 429 is not a billing answer")
        XCTAssertNil(notice(500, [:], body("concurrency_limit")))

        // §5's origin rule: another origin is not inspected.
        let devURL = TonoEnvironment.dev.cloudOrigin.appendingPathComponent("v1/llm/anthropic/v1/messages")
        XCTAssertNil(policy.billingNotice(url: devURL, status: 429,
                                          headers: ["Retry-After": "1"], body: body("concurrency_limit")))

        // The 429 is a billing answer, not a credits condition: §11's `decide`
        // still forwards it and never re-sends the failed turn.
        XCTAssertEqual(policy.decide(url: url, status: 429, headers: [:], body: body("concurrency_limit")),
                       .forward)
        XCTAssertEqual(policy.creditsCondition(url: url, status: 429, body: body("concurrency_limit")), nil)
    }

    /// Cold launch while `dev` is selected must talk to `dev.accountOrigin`
    /// and read only the `dev` Keychain item, never the `production` session.
    func testColdLaunchInDevUsesDevOriginAndDevStore() async throws {
        let prodStore = MemorySessionStore()
        let devStore = MemorySessionStore()
        try prodStore.save(TonoAccountProtocol.encodeRecord(.init(
            refreshToken: "rt_prod_only", loginAtMs: 1_000, userID: "usr_prod", phoneHint: "9999")))
        try devStore.save(TonoAccountProtocol.encodeRecord(.init(
            refreshToken: "rt_dev_only", loginAtMs: 1_000, userID: "usr_dev", phoneHint: "1234")))

        let transport = ScriptedCloudTransport(answers: [
            TonoAccountProtocol.Answer(
                status: 200, headers: [:],
                body: Data("""
                {"access_token":"at_dev_fresh","refresh_token":"rt_dev_next","expires_in":900,"user":{"id":"usr_dev","phone_hint":"1234"}}
                """.utf8)),
        ])
        let session = TonoAccountSession.makeDefault(
            environment: .dev,
            transport: transport,
            storeFactory: { env in env == .dev ? devStore : prodStore },
            now: { Date(timeIntervalSince1970: 2) })

        let state = await session.state
        guard case .signedIn(let summary) = state else {
            return XCTFail("expected dev session to be loaded on cold launch")
        }
        XCTAssertEqual(summary.phoneHint, "1234")
        let token = try await session.accessToken()
        XCTAssertEqual(token, "at_dev_fresh")
        let urls = await transport.urls
        XCTAssertEqual(urls.first?.host, TonoEnvironment.dev.accountOrigin.host)
        XCTAssertEqual(try prodStore.load().flatMap(TonoAccountProtocol.decodeRecord)?.refreshToken, "rt_prod_only",
                       "production session store must stay untouched on dev cold launch")
    }
}

private final class MemorySessionStore: TonoAccountSessionStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    func load() throws -> Data? { lock.withLock { data } }
    func save(_ data: Data) throws { lock.withLock { self.data = data } }
    func delete() throws { lock.withLock { data = nil } }
}

// MARK: - Fakes

private final class MemoryEnvironmentStorage: TonoEnvironmentStorage, @unchecked Sendable {
    private let lock = NSLock()
    private var stored: String?
    init(value: String?) { stored = value }
    var saved: String? { lock.withLock { stored } }
    var value: String? {
        get { lock.withLock { stored } }
        set { lock.withLock { stored = newValue } }
    }
    func load() -> String? { lock.withLock { stored } }
    func save(_ raw: String) { lock.withLock { stored = raw } }
}

private struct StaticTokens: TonoAccessTokenSource {
    private let value: String?
    init(_ value: String?) { self.value = value }
    func accessToken() async throws -> String? { value }
    func invalidate(accessToken: String) async {}
    var hasSession: Bool { value != nil }
}

/// Hands out the next scripted token; `invalidate` moves to the next one.
private final class RotatingTokens: TonoAccessTokenSource, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String]
    private var index = 0
    init(values: [String]) { self.values = values }
    func accessToken() async throws -> String? {
        lock.withLock { index < values.count ? values[index] : values.last }
    }
    func invalidate(accessToken: String) async {
        lock.withLock { if index < values.count - 1 { index += 1 } }
    }
    var hasSession: Bool { true }
}

private actor ScriptedCloudTransport: TonoAccountTransport {
    private var answers: [TonoAccountProtocol.Answer]
    private(set) var urls: [URL] = []
    private(set) var authorizations: [String] = []

    init(answers: [TonoAccountProtocol.Answer]) { self.answers = answers }

    func send(_ request: URLRequest) async throws -> TonoAccountProtocol.Answer {
        urls.append(request.url!)
        authorizations.append(request.value(forHTTPHeaderField: "Authorization") ?? "")
        guard !answers.isEmpty else { throw URLError(.notConnectedToInternet) }
        return answers.removeFirst()
    }
}

private actor ReportRecorder {
    private let outcome: TonoCloudOutcome
    private(set) var posts = 0
    private(set) var finishedIDs: [String] = []

    init(outcome: TonoCloudOutcome) { self.outcome = outcome }

    func report() async -> TonoCloudOutcome {
        posts += 1
        // Give the second concurrent submitter a chance to interleave.
        try? await Task.sleep(nanoseconds: 20_000_000)
        return outcome
    }

    func finish(_ id: String) async { finishedIDs.append(id) }
}

private func XCTUnwrapAsync<T>(_ value: T?, file: StaticString = #filePath,
                               line: UInt = #line) throws -> T {
    try XCTUnwrap(value, file: file, line: line)
}
