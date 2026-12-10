// SPDX-License-Identifier: MIT
import Foundation
import PhoneDSHAgentCore

// MARK: - BrowserMCPServer

/// Composable `/mcp/native` server exposing the 20 ego-lite-inspired `browser_*` tools
/// while delegating all other tools unchanged to `fallback`.
public actor BrowserMCPServer: NativeMCPServing {
    private struct ActiveCall {
        let rpcID: JSONValue
        let task: Task<JSONValue, Never>
    }

    private let fallback: any NativeMCPServing
    private let driver: any BrowserDriving
    private var active: ActiveCall?

    public static let instructions: String = BrowserToolCatalog.instructions
    public static let toolDescriptors: [JSONValue] = BrowserToolCatalog.toolDescriptors
    public static let toolNames: Set<String> = BrowserToolCatalog.toolNames

    public init(fallback: any NativeMCPServing, driver: any BrowserDriving) {
        self.fallback = fallback
        self.driver = driver
    }

    public func cancelPendingOperations() async {
        active?.task.cancel()
        await driver.cancelPendingUserHandoff()
        await fallback.cancelPendingOperations()
    }

    public func handle(_ request: LoopbackRequest) async -> NativeMCPResponse {
        guard request.method == "POST", request.body.count <= 65536,
              let message = try? JSONValue.parse(request.body),
              message["jsonrpc"] == .string("2.0"),
              let method = message["method"]?.stringValue else {
            return await fallback.handle(request)
        }
        let params = message["params"]

        if method == "notifications/cancelled", message["id"] == nil {
            if let active, params?["requestId"] == active.rpcID {
                active.task.cancel()
                await driver.cancelPendingUserHandoff()
                return NativeMCPResponse(status: 202)
            }
            return await fallback.handle(request)
        }

        if method == "initialize" || method == "tools/list" {
            var response = await fallback.handle(request)
            if var root = (try? JSONValue.parse(response.body))?.objectValue,
               var result = root["result"]?.objectValue {
                if method == "tools/list", let tools = result["tools"]?.arrayValue {
                    result["tools"] = .array(tools + Self.toolDescriptors)
                } else if method == "initialize" {
                    let existing = result["instructions"]?.stringValue ?? ""
                    let joined = existing.isEmpty ? Self.instructions : "\(existing) \(Self.instructions)"
                    result["instructions"] = .string(joined)
                }
                root["result"] = .object(result)
                response.body = (try? JSONValue.object(root).encoded()) ?? Data()
            }
            return response
        }

        guard method == "tools/call",
              let name = params?["name"]?.stringValue,
              Self.toolNames.contains(name) else {
            return await fallback.handle(request)
        }
        guard let id = message["id"] else { return NativeMCPResponse(status: 202) }
        guard active == nil else {
            return jsonRPCResponse(id: id, result: Self.errorResult("busy", "内置浏览器正在执行上一个操作，请稍后重试。"))
        }

        let arguments = params?["arguments"]?.objectValue ?? [:]
        let task = Task<JSONValue, Never> {
            await self.dispatch(tool: name, arguments: arguments)
        }
        active = ActiveCall(rpcID: id, task: task)
        let result = await task.value
        active = nil
        return jsonRPCResponse(id: id, result: result)
    }

    private func dispatch(tool: String, arguments: [String: JSONValue]) async -> JSONValue {
        do {
            try Task.checkCancellation()
            switch tool {
            case "browser_navigate":
                guard let rawURL = arguments["url"]?.stringValue else {
                    return Self.errorResult("invalid_arguments", "browser_navigate 需要字符串参数 url。")
                }
                let url = try BrowserURLPolicy.validate(rawURL, allowAboutBlank: false)
                let tabId = arguments["tabId"]?.stringValue
                let timeoutMs = clampInt(arguments["timeoutMs"]?.intValue ?? 25_000, min: 1_000, max: 60_000)
                let outcome = try await driver.navigate(url: url, tabId: tabId, timeoutMs: timeoutMs)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_back":
                let outcome = try await driver.goBack(tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_forward":
                let outcome = try await driver.goForward(tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_reload":
                let outcome = try await driver.reload(tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_snapshot":
                let scope = arguments["scope"]?.stringValue?.lowercased() ?? "viewport"
                guard scope == "viewport" || scope == "full_page" else {
                    return Self.errorResult("invalid_arguments", "scope 必须是 viewport 或 full_page。")
                }
                let maxText = clampInt(arguments["maxTextChars"]?.intValue ?? 8_000, min: 200, max: 32_000)
                let maxEls = clampInt(arguments["maxElements"]?.intValue ?? 80, min: 1, max: 200)
                let snap = try await driver.snapshot(tabId: arguments["tabId"]?.stringValue, scope: scope, maxTextChars: maxText, maxElements: maxEls)
                return Self.jsonTextResult(snap.toJSON())

            case "browser_click":
                let target = firstNonEmpty(arguments["target"]?.stringValue, arguments["ref"]?.stringValue, arguments["selector"]?.stringValue)
                guard let target else {
                    return Self.errorResult("invalid_arguments", "browser_click 需要 target（如 @3、text=登录、loc=role:button[name='Sign in'] 或 CSS selector）。")
                }
                let outcome = try await driver.click(target: target, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_fill":
                guard let text = arguments["text"]?.stringValue else {
                    return Self.errorResult("invalid_arguments", "browser_fill 需要字符串参数 text。")
                }
                let target = firstNonEmpty(arguments["target"]?.stringValue, arguments["ref"]?.stringValue, arguments["selector"]?.stringValue)
                if BrowserURLPolicy.isPasswordTargetSelector(target) {
                    return Self.errorResult(
                        BrowserAutomationScripts.passwordBlockedErrorCode,
                        BrowserAutomationScripts.passwordBlockedMessage
                    )
                }
                let clear = arguments["clear"]?.boolValue ?? true
                let submit = arguments["submit"]?.boolValue ?? false
                let outcome = try await driver.fill(target: target, text: text, clear: clear, submit: submit, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_press":
                guard let key = arguments["key"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !key.isEmpty else {
                    return Self.errorResult("invalid_arguments", "browser_press 需要 key（如 Enter、Escape、Tab、ArrowDown）。")
                }
                let target = firstNonEmpty(arguments["target"]?.stringValue, arguments["ref"]?.stringValue, arguments["selector"]?.stringValue)
                let outcome = try await driver.press(key: key, target: target, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_select_option":
                guard let target = firstNonEmpty(arguments["target"]?.stringValue, arguments["ref"]?.stringValue, arguments["selector"]?.stringValue) else {
                    return Self.errorResult("invalid_arguments", "browser_select_option 需要 target。")
                }
                let value = arguments["value"]?.stringValue
                let label = arguments["label"]?.stringValue
                let index = arguments["index"]?.intValue
                guard value != nil || label != nil || index != nil else {
                    return Self.errorResult("invalid_arguments", "browser_select_option 需要 value、label 或 index 之一。")
                }
                let outcome = try await driver.selectOption(target: target, value: value, label: label, index: index, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_scroll":
                let dir = arguments["direction"]?.stringValue?.lowercased() ?? "down"
                guard ["up", "down", "top", "bottom"].contains(dir) else {
                    return Self.errorResult("invalid_arguments", "direction 必须是 up / down / top / bottom。")
                }
                let amount = clampInt(arguments["amount"]?.intValue ?? 600, min: 50, max: 5000)
                let outcome = try await driver.scroll(direction: dir, amount: amount, selector: arguments["selector"]?.stringValue, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_wait_for":
                let selector = arguments["selector"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
                let urlContains = arguments["urlContains"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
                let expression = arguments["expression"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
                let timeoutMs = clampInt(arguments["timeoutMs"]?.intValue ?? 10_000, min: 200, max: 30_000)
                let outcome = try await driver.waitFor(
                    selector: selector?.isEmpty == true ? nil : selector,
                    urlContains: urlContains?.isEmpty == true ? nil : urlContains,
                    expression: expression?.isEmpty == true ? nil : expression,
                    timeoutMs: timeoutMs,
                    tabId: arguments["tabId"]?.stringValue
                )
                return Self.jsonTextResult(outcome.toJSON())

            case "browser_fetch":
                guard let rawURL = arguments["url"]?.stringValue else {
                    return Self.errorResult("invalid_arguments", "browser_fetch 需要 url。")
                }
                let validatedURL = try BrowserURLPolicy.validateFetchURL(rawURL)
                let method = (arguments["method"]?.stringValue ?? "GET").uppercased()
                var headers: [String: String] = [:]
                if let obj = arguments["headers"]?.objectValue {
                    for (k, v) in obj {
                        if let s = v.stringValue { headers[k] = s }
                    }
                }
                let body = arguments["body"]?.stringValue
                let timeoutMs = clampInt(arguments["timeoutMs"]?.intValue ?? 15_000, min: 1_000, max: 30_000)
                let res = try await driver.fetch(url: validatedURL, method: method, headers: headers, body: body, timeoutMs: timeoutMs, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(res.toJSON())

            case "browser_eval":
                guard let expr = arguments["expression"]?.stringValue, !expr.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                    return Self.errorResult("invalid_arguments", "browser_eval 需要非空 expression。")
                }
                let output = try await driver.evaluate(expression: expr, tabId: arguments["tabId"]?.stringValue)
                return Self.jsonTextResult(.object(["ok": .bool(true), "result": .string(output)]))

            case "browser_screenshot":
                let shot = try await driver.screenshot(tabId: arguments["tabId"]?.stringValue)
                let meta: JSONValue = .object([
                    "tabId": .string(shot.tabId),
                    "url": .string(shot.url),
                    "title": .string(shot.title),
                    "width": .number(Double(shot.width)),
                    "height": .number(Double(shot.height)),
                ])
                let metaText = (try? String(decoding: meta.encoded(), as: UTF8.self)) ?? "{}"
                return .object([
                    "isError": .bool(false),
                    "content": .array([
                        .object([
                            "type": .string("image"),
                            "mimeType": .string(shot.mimeType),
                            "data": .string(shot.data.base64EncodedString()),
                        ]),
                        .object([
                            "type": .string("text"),
                            "text": .string(metaText),
                        ]),
                    ]),
                ])

            case "browser_tabs":
                let tabs = try await driver.listTabs()
                return Self.jsonTextResult(.object(["tabs": .array(tabs.map { $0.toJSON() })]))

            case "browser_new_tab":
                let parsedURL: URL?
                if let raw = arguments["url"]?.stringValue, !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    parsedURL = try BrowserURLPolicy.validate(raw, allowAboutBlank: true)
                } else {
                    parsedURL = nil
                }
                let activate = arguments["activate"]?.boolValue ?? true
                let tab = try await driver.newTab(url: parsedURL, activate: activate)
                return Self.jsonTextResult(tab.toJSON())

            case "browser_switch_tab":
                guard let tabId = arguments["tabId"]?.stringValue, !tabId.isEmpty else {
                    return Self.errorResult("invalid_arguments", "browser_switch_tab 需要 tabId。")
                }
                let tab = try await driver.switchTab(tabId: tabId)
                return Self.jsonTextResult(tab.toJSON())

            case "browser_close_tab":
                guard let tabId = arguments["tabId"]?.stringValue, !tabId.isEmpty else {
                    return Self.errorResult("invalid_arguments", "browser_close_tab 需要 tabId。")
                }
                let tabs = try await driver.closeTab(tabId: tabId)
                return Self.jsonTextResult(.object(["tabs": .array(tabs.map { $0.toJSON() })]))

            case "browser_clear_data":
                let scope = arguments["scope"]?.stringValue?.lowercased() ?? "all"
                guard scope == "all" || scope == "cookies" else {
                    return Self.errorResult("invalid_arguments", "scope 必须是 all 或 cookies。")
                }
                let summary = try await driver.clearData(scope: scope)
                return Self.jsonTextResult(.object(["ok": .bool(true), "detail": .string(summary)]))

            case "browser_handoff":
                guard let reason = arguments["reason"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !reason.isEmpty else {
                    return Self.errorResult("invalid_arguments", "browser_handoff 需要非空 reason 说明需要用户做什么。")
                }
                let parsedURL: URL?
                if let raw = arguments["url"]?.stringValue, !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    parsedURL = try BrowserURLPolicy.validate(raw, allowAboutBlank: false)
                } else {
                    parsedURL = nil
                }
                let timeoutSeconds = clampInt(arguments["timeoutSeconds"]?.intValue ?? 300, min: 15, max: 600)
                let outcome = try await driver.handoffToUser(
                    reason: String(reason.prefix(300)),
                    url: parsedURL,
                    tabId: arguments["tabId"]?.stringValue,
                    timeoutSeconds: timeoutSeconds
                )
                return Self.jsonTextResult(outcome.toJSON())

            default:
                return Self.errorResult("unknown_tool", "未知的浏览器工具：\(tool)")
            }
        } catch is CancellationError {
            return Self.errorResult("cancelled", "浏览器操作已取消。")
        } catch let error as BrowserURLValidationError {
            return Self.errorResult("blocked_url", error.localizedDescription)
        } catch let error as BrowserDriverError {
            return Self.errorResult(error.code, error.message)
        } catch {
            return Self.errorResult("browser_error", error.localizedDescription)
        }
    }

    private func firstNonEmpty(_ values: String?...) -> String? {
        for v in values {
            if let s = v?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty {
                return s
            }
        }
        return nil
    }

    private func clampInt(_ value: Int, min low: Int, max high: Int) -> Int {
        Swift.max(low, Swift.min(high, value))
    }

    private func jsonRPCResponse(id: JSONValue, result: JSONValue) -> NativeMCPResponse {
        NativeMCPResponse(body: (try? JSONValue.object([
            "jsonrpc": .string("2.0"),
            "id": id,
            "result": result,
        ]).encoded()) ?? Data())
    }

    private static func jsonTextResult(_ payload: JSONValue, isError: Bool = false) -> JSONValue {
        let text = (try? String(decoding: payload.encoded(), as: UTF8.self)) ?? "{}"
        return .object([
            "isError": .bool(isError),
            "content": .array([
                .object(["type": .string("text"), "text": .string(text)]),
            ]),
        ])
    }

    private static func errorResult(_ code: String, _ message: String) -> JSONValue {
        jsonTextResult(.object(["status": .string(code), "error": .string(message)]), isError: true)
    }
}

private extension JSONValue {
    var intValue: Int? {
        if case .number(let n) = self, n.isFinite {
            return Int(n)
        }
        return nil
    }

    var boolValue: Bool? {
        if case .bool(let b) = self { return b }
        return nil
    }
}
