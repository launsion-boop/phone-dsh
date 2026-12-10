// SPDX-License-Identifier: MIT
import Foundation
import PhoneDSHAgentCore
@testable import PhoneDSHLoopback
import XCTest

private actor StubFallbackMCP: NativeMCPServing {
    var forwardedTools: [String] = []

    func handle(_ request: LoopbackRequest) async -> NativeMCPResponse {
        guard let msg = try? JSONValue.parse(request.body),
              let method = msg["method"]?.stringValue else {
            return NativeMCPResponse(status: 400)
        }
        let id = msg["id"] ?? .number(1)
        switch method {
        case "initialize":
            return NativeMCPResponse(body: (try? JSONValue.object([
                "jsonrpc": .string("2.0"),
                "id": id,
                "result": .object([
                    "protocolVersion": .string("2025-03-26"),
                    "instructions": .string("Base instructions."),
                ]),
            ]).encoded()) ?? Data())
        case "tools/list":
            return NativeMCPResponse(body: (try? JSONValue.object([
                "jsonrpc": .string("2.0"),
                "id": id,
                "result": .object([
                    "tools": .array([
                        .object(["name": .string("android_screenshot")]),
                    ]),
                ]),
            ]).encoded()) ?? Data())
        case "tools/call":
            let name = msg["params"]?["name"]?.stringValue ?? ""
            forwardedTools.append(name)
            return NativeMCPResponse(body: (try? JSONValue.object([
                "jsonrpc": .string("2.0"),
                "id": id,
                "result": .object([
                    "isError": .bool(false),
                    "content": .array([.object(["type": .string("text"), "text": .string("fallback:\(name)")])]),
                ]),
            ]).encoded()) ?? Data())
        default:
            return NativeMCPResponse(status: 202)
        }
    }
}

private actor FakeBrowserDriver: BrowserDriving {
    var navigatedURLs: [URL] = []
    var fetchedURLs: [String] = []
    var clickedTargets: [String] = []
    var filledCount = 0
    var pressedKeys: [String] = []
    var selectedCount = 0
    var closedTabIDs: [String] = []
    var activeTabURL: String = "https://github.com"
    var cancelCount = 0
    var handoffContinuation: CheckedContinuation<BrowserUserHandoffResult, Never>?

    func setActiveTabURL(_ url: String) {
        activeTabURL = url
    }

    func navigate(url: URL, tabId: String?, timeoutMs: Int) async throws -> BrowserActionResult {
        navigatedURLs.append(url)
        return BrowserActionResult(tabId: tabId ?? "tab-1", url: url.absoluteString, title: "Example")
    }

    func goBack(tabId: String?) async throws -> BrowserActionResult {
        BrowserActionResult(tabId: tabId ?? "tab-1", url: "https://example.com", title: "Back")
    }

    func goForward(tabId: String?) async throws -> BrowserActionResult {
        BrowserActionResult(tabId: tabId ?? "tab-1", url: "https://example.com", title: "Forward")
    }

    func reload(tabId: String?) async throws -> BrowserActionResult {
        BrowserActionResult(tabId: tabId ?? "tab-1", url: "https://example.com", title: "Reloaded")
    }

    func snapshot(tabId: String?, scope: String, maxTextChars: Int, maxElements: Int) async throws -> BrowserSnapshotResult {
        BrowserSnapshotResult(
            tabId: tabId ?? "tab-1",
            url: "https://github.com/login",
            title: "Sign in to GitHub",
            loading: false,
            desktopMode: false,
            scope: scope,
            moreBelow: true,
            elements: [
                BrowserElementInfo(ref: "@1", tag: "input", role: "textbox", type: "text", name: "Username"),
                BrowserElementInfo(ref: "@2", tag: "button", role: "button", name: "Sign in"),
            ],
            text: "Sign in to GitHub"
        )
    }

    func click(target: String, tabId: String?) async throws -> BrowserActionResult {
        clickedTargets.append(target)
        return BrowserActionResult(tabId: tabId ?? "tab-1", url: activeTabURL, title: "GitHub", detail: "clicked \(target)")
    }

    func fill(target: String?, text: String, clear: Bool, submit: Bool, tabId: String?) async throws -> BrowserActionResult {
        filledCount += 1
        return BrowserActionResult(tabId: tabId ?? "tab-1", url: activeTabURL, title: "Sign in", detail: "filled \(text.count)")
    }

    func press(key: String, target: String?, tabId: String?) async throws -> BrowserActionResult {
        pressedKeys.append(key)
        return BrowserActionResult(tabId: tabId ?? "tab-1", url: activeTabURL, title: "Sign in", detail: "pressed \(key)")
    }

    func selectOption(target: String, value: String?, label: String?, index: Int?, tabId: String?) async throws -> BrowserActionResult {
        selectedCount += 1
        return BrowserActionResult(tabId: tabId ?? "tab-1", url: activeTabURL, title: "GitHub", detail: "selected")
    }

    func scroll(direction: String, amount: Int, selector: String?, tabId: String?) async throws -> BrowserActionResult {
        BrowserActionResult(tabId: tabId ?? "tab-1", url: "https://github.com", title: "GitHub", detail: "scrolled \(direction)")
    }

    func waitFor(selector: String?, urlContains: String?, expression: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserActionResult {
        BrowserActionResult(tabId: tabId ?? "tab-1", url: "https://github.com/dashboard", title: "Dashboard", detail: "ready")
    }

    func fetch(url: String, method: String, headers: [String: String], body: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserFetchResult {
        fetchedURLs.append(url)
        return BrowserFetchResult(ok: true, status: 200, statusText: "OK", url: url, headers: ["content-type": "application/json"], body: "{\"ok\":true}")
    }

    func evaluate(expression: String, tabId: String?) async throws -> String {
        "42"
    }

    func screenshot(tabId: String?) async throws -> BrowserScreenshotResult {
        BrowserScreenshotResult(
            tabId: tabId ?? "tab-1",
            url: "https://github.com",
            title: "GitHub",
            mimeType: "image/jpeg",
            data: Data([0xFF, 0xD8, 0xFF, 0xD9]),
            width: 390,
            height: 844
        )
    }

    func listTabs() async throws -> [BrowserTabSummary] {
        [BrowserTabSummary(tabId: "tab-1", url: activeTabURL, title: "Active", active: true, loading: false)]
    }

    func newTab(url: URL?, activate: Bool) async throws -> BrowserTabSummary {
        BrowserTabSummary(tabId: "tab-2", url: url?.absoluteString ?? "about:blank", title: "New Tab", active: activate, loading: false)
    }

    func switchTab(tabId: String) async throws -> BrowserTabSummary {
        BrowserTabSummary(tabId: tabId, url: activeTabURL, title: "Active", active: true, loading: false)
    }

    func closeTab(tabId: String) async throws -> [BrowserTabSummary] {
        closedTabIDs.append(tabId)
        return [BrowserTabSummary(tabId: "tab-1", url: "about:blank", title: "新标签页", active: true, loading: false)]
    }

    func clearData(scope: String) async throws -> String {
        "cleared \(scope)"
    }

    func handoffToUser(reason: String, url: URL?, tabId: String?, timeoutSeconds: Int) async throws -> BrowserUserHandoffResult {
        await withCheckedContinuation { cont in
            handoffContinuation = cont
        }
    }

    func resolveHandoff(status: BrowserUserHandoffStatus) {
        handoffContinuation?.resume(returning: BrowserUserHandoffResult(
            status: status, tabId: "tab-1", url: "https://github.com/dashboard", title: "Dashboard"
        ))
        handoffContinuation = nil
    }

    func cancelPendingUserHandoff() async {
        cancelCount += 1
        resolveHandoff(status: .cancelled)
    }
}

final class BrowserMCPTests: XCTestCase {
    private struct URLPolicyGolden: Decodable {
        struct HostCase: Decodable {
            let name: String
            let host: String
            let blocked: Bool
        }
        struct URLCase: Decodable {
            let name: String
            let url: String?
            let scheme: String?
            let authority: String?
            let path: String?
            let allowAboutBlank: Bool
            let allowed: Bool

            var resolvedURL: String {
                if let url { return url }
                return "\(scheme ?? "")://\(authority ?? "")\(path ?? "")"
            }
        }
        struct FetchURLCase: Decodable {
            let name: String
            let url: String?
            let scheme: String?
            let authority: String?
            let path: String?
            let allowed: Bool

            var resolvedURL: String {
                if let url { return url }
                return "\(scheme ?? "")://\(authority ?? "")\(path ?? "")"
            }
        }

        let schemaVersion: Int
        let vector: String
        let hostCases: [HostCase]
        let urlCases: [URLCase]
        let fetchUrlCases: [FetchURLCase]
    }

    private func loadURLPolicyGolden() throws -> URLPolicyGolden {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        let path = root.appendingPathComponent("spec/v1/golden/native-mcp/browser-url-policy.json")
        let data = try Data(contentsOf: path)
        return try JSONDecoder().decode(URLPolicyGolden.self, from: data)
    }

    func testURLPolicySharedGoldenVectors() throws {
        let golden = try loadURLPolicyGolden()
        XCTAssertEqual(golden.schemaVersion, 1)
        XCTAssertEqual(golden.vector, "browser-url-policy")
        XCTAssertFalse(golden.hostCases.isEmpty)
        XCTAssertFalse(golden.urlCases.isEmpty)
        XCTAssertFalse(golden.fetchUrlCases.isEmpty)

        for item in golden.hostCases {
            XCTAssertEqual(
                BrowserURLPolicy.isBlockedHost(item.host),
                item.blocked,
                "Host policy mismatch for \(item.name) (\(item.host))"
            )
        }
        for item in golden.urlCases {
            let raw = item.resolvedURL
            if item.allowed {
                XCTAssertNoThrow(
                    try BrowserURLPolicy.validate(raw, allowAboutBlank: item.allowAboutBlank),
                    "Expected allowed URL for \(item.name): \(raw)"
                )
            } else {
                XCTAssertThrowsError(
                    try BrowserURLPolicy.validate(raw, allowAboutBlank: item.allowAboutBlank),
                    "Expected blocked URL for \(item.name): \(raw)"
                )
            }
        }
        for item in golden.fetchUrlCases {
            let raw = item.resolvedURL
            if item.allowed {
                XCTAssertNoThrow(
                    try BrowserURLPolicy.validateFetchURL(raw),
                    "Expected allowed fetch URL for \(item.name): \(raw)"
                )
            } else {
                XCTAssertThrowsError(
                    try BrowserURLPolicy.validateFetchURL(raw),
                    "Expected blocked fetch URL for \(item.name): \(raw)"
                )
            }
        }
    }

    func testOmnibarNormalizationAndSearchEngineConfiguration() throws {
        XCTAssertEqual(try BrowserURLPolicy.normalizeUserInput("github.com").absoluteString, "https://github.com")
        XCTAssertEqual(try BrowserURLPolicy.normalizeUserInput("https://example.org/a").absoluteString, "https://example.org/a")
        let defaultSearch = try BrowserURLPolicy.normalizeUserInput("swift webview").absoluteString
        XCTAssertTrue(defaultSearch.hasPrefix("https://html.duckduckgo.com/html/?q="), defaultSearch)
        let wikiSearch = try BrowserURLPolicy.normalizeUserInput("swift", searchEngine: .wikipedia).absoluteString
        XCTAssertTrue(wikiSearch.hasPrefix("https://en.wikipedia.org/w/index.php?search="), wikiSearch)
        let customSearch = try BrowserURLPolicy.normalizeUserInput(
            "hello world",
            searchEngine: .custom(template: "https://search.example.org/?q={query}")
        ).absoluteString
        XCTAssertEqual(customSearch, "https://search.example.org/?q=hello%20world")
        XCTAssertThrowsError(
            try BrowserURLPolicy.normalizeUserInput(
                "secret",
                searchEngine: .custom(template: "http://127.0.0.1:8080/?q={query}")
            )
        )
        XCTAssertThrowsError(try BrowserURLPolicy.normalizeUserInput("http://127.0.0.1:4242"))
    }

    func testBrowserFillRefusesPasswordInputs() async throws {
        let fallback = StubFallbackMCP()
        let driver = FakeBrowserDriver()
        let server = BrowserMCPServer(fallback: fallback, driver: driver)

        for selector in ["input[type=password]", "INPUT[TYPE=\"PASSWORD\"]", "form input[name='pw'][type='password']"] {
            XCTAssertTrue(BrowserURLPolicy.isPasswordTargetSelector(selector), selector)
            let req = try rpcRequest(id: 20, method: "tools/call", params: .object([
                "name": .string("browser_fill"),
                "arguments": .object([
                    "target": .string(selector),
                    "text": .string("not-a-real-secret"),
                ]),
            ]))
            let resp = await server.handle(req)
            let json = try JSONValue.parse(resp.body)
            XCTAssertEqual(json["result"]?["isError"], .bool(true))
            let text = json["result"]?["content"]?.arrayValue?.first?["text"]?.stringValue ?? ""
            XCTAssertTrue(text.contains("password_field_blocked"), text)
            XCTAssertTrue(text.contains("browser_handoff"), text)
        }
        XCTAssertFalse(BrowserURLPolicy.isPasswordTargetSelector("input[type=text]"))

        // Verify the injected DOM fill script also enforces the runtime input[type=password] check.
        let script = BrowserAutomationScripts.fill(target: "@1", text: "abc", clear: true, submit: false)
        XCTAssertTrue(script.contains("inputType === 'password'"))
        XCTAssertTrue(script.contains("password_field_blocked"))
        XCTAssertTrue(script.contains("browser_handoff"))
    }

    func testInitializeToolsListFallbackFetchAndNavigateSecurity() async throws {
        let fallback = StubFallbackMCP()
        let driver = FakeBrowserDriver()
        let server = BrowserMCPServer(fallback: fallback, driver: driver)

        // 1. tools/list appends all 20 ego-lite-inspired browser_* tools after fallback tools
        let listReq = try rpcRequest(id: 1, method: "tools/list")
        let listResp = await server.handle(listReq)
        let listJSON = try JSONValue.parse(listResp.body)
        let tools = listJSON["result"]?["tools"]?.arrayValue ?? []
        let names = Set(tools.compactMap { $0["name"]?.stringValue })
        XCTAssertTrue(names.contains("android_screenshot"))
        XCTAssertTrue(names.contains("browser_navigate"))
        XCTAssertTrue(names.contains("browser_snapshot"))
        XCTAssertTrue(names.contains("browser_fill"))
        XCTAssertTrue(names.contains("browser_press"))
        XCTAssertTrue(names.contains("browser_select_option"))
        XCTAssertTrue(names.contains("browser_wait_for"))
        XCTAssertTrue(names.contains("browser_fetch"))
        XCTAssertTrue(names.contains("browser_handoff"))
        XCTAssertEqual(BrowserMCPServer.toolNames.count, 20)

        // 2. Non-browser tool delegates untouched to fallback
        let adbReq = try rpcRequest(id: 2, method: "tools/call", params: .object([
            "name": .string("android_screenshot"),
            "arguments": .object([:]),
        ]))
        let adbResp = await server.handle(adbReq)
        let forwarded = await fallback.forwardedTools
        XCTAssertEqual(forwarded, ["android_screenshot"])
        XCTAssertTrue(String(decoding: adbResp.body, as: UTF8.self).contains("fallback:android_screenshot"))

        // 3. Blocked loopback URL is rejected without calling driver
        let badNav = try rpcRequest(id: 3, method: "tools/call", params: .object([
            "name": .string("browser_navigate"),
            "arguments": .object(["url": .string("http://127.0.0.1:9999/mcp/native")]),
        ]))
        let badResp = await server.handle(badNav)
        let badJSON = try JSONValue.parse(badResp.body)
        XCTAssertEqual(badJSON["result"]?["isError"], .bool(true))
        let navigated = await driver.navigatedURLs
        XCTAssertTrue(navigated.isEmpty)

        // 4. Relative browser_fetch reaches driver cleanly
        let fetchReq = try rpcRequest(id: 5, method: "tools/call", params: .object([
            "name": .string("browser_fetch"),
            "arguments": .object(["url": .string("/api/me")]),
        ]))
        let fetchResp = await server.handle(fetchReq)
        let fetched = await driver.fetchedURLs
        XCTAssertEqual(fetched, ["/api/me"])
        XCTAssertEqual(try JSONValue.parse(fetchResp.body)["result"]?["isError"], .bool(false))

        // 5. Screenshot returns MCP image + metadata text
        let shotReq = try rpcRequest(id: 4, method: "tools/call", params: .object([
            "name": .string("browser_screenshot"),
            "arguments": .object([:]),
        ]))
        let shotResp = await server.handle(shotReq)
        let shotJSON = try JSONValue.parse(shotResp.body)
        let content = shotJSON["result"]?["content"]?.arrayValue ?? []
        XCTAssertEqual(content.count, 2)
        XCTAssertEqual(content[0]["type"], .string("image"))
        XCTAssertEqual(content[0]["mimeType"], .string("image/jpeg"))
    }

    func testBrowserHandoffBlocksUntilCompletedAndSupportsCancellation() async throws {
        let fallback = StubFallbackMCP()
        let driver = FakeBrowserDriver()
        let server = BrowserMCPServer(fallback: fallback, driver: driver)

        let req = try rpcRequest(id: 10, method: "tools/call", params: .object([
            "name": .string("browser_handoff"),
            "arguments": .object([
                "reason": .string("请登录 GitHub"),
                "url": .string("https://github.com/login"),
            ]),
        ]))
        let task = Task { await server.handle(req) }
        try await Task.sleep(for: .milliseconds(30))
        await driver.resolveHandoff(status: .completed)
        let resp = await task.value
        let text = try JSONValue.parse(resp.body)["result"]?["content"]?.arrayValue?.first?["text"]?.stringValue ?? ""
        XCTAssertTrue(text.contains("\"completed\""))
        XCTAssertTrue(text.contains("github.com/dashboard"))

        // Now test MCP notifications/cancelled aborts an in-flight handoff
        let req2 = try rpcRequest(id: 11, method: "tools/call", params: .object([
            "name": .string("browser_handoff"),
            "arguments": .object(["reason": .string("请完成二次验证")]),
        ]))
        let task2 = Task { await server.handle(req2) }
        try await Task.sleep(for: .milliseconds(30))
        let cancelBody = try JSONValue.object([
            "jsonrpc": .string("2.0"),
            "method": .string("notifications/cancelled"),
            "params": .object(["requestId": .number(11)]),
        ]).encoded()
        let cancelResp = await server.handle(LoopbackRequest(method: "POST", path: "/mcp/native", headers: [:], body: cancelBody))
        XCTAssertEqual(cancelResp.status, 202)
        _ = await task2.value
        let cancels = await driver.cancelCount
        XCTAssertEqual(cancels, 1)
    }

    private func rpcRequest(id: Int, method: String, params: JSONValue? = nil) throws -> LoopbackRequest {
        var obj: [String: JSONValue] = [
            "jsonrpc": .string("2.0"),
            "id": .number(Double(id)),
            "method": .string(method),
        ]
        if let params { obj["params"] = params }
        let body = try JSONValue.object(obj).encoded()
        return LoopbackRequest(method: "POST", path: "/mcp/native", headers: [:], body: body)
    }
}
