// SPDX-License-Identifier: MIT
// Unit tests for BUG-IOS-312: VenusSettings model-provider reuse, VenusClient dual-protocol
// (OpenAI /chat/completions + Anthropic /v1/messages + 404 fallback), dynamic model resolution
// in IPhoneAgent/IPhoneGrounding/IPhoneLockScreen, and IPhoneAgentMCPServer auto-exposure.

import CoreGraphics
import Foundation
import ImageIO
import XCTest
import PhoneDSH
import PhoneDSHAgentCore
import PhoneDSHLoopback
@testable import PhoneDSHVenus

private final class ReuseSecretStore: ModelProviderSecretStore, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: String] = [:]
    func secret(for reference: String) throws -> String? { lock.withLock { values[reference] } }
    func setSecret(_ secret: String, for reference: String) throws { lock.withLock { values[reference] = secret } }
    func deleteSecret(for reference: String) throws { lock.withLock { _ = values.removeValue(forKey: reference) } }
}

private final class DualProtocolHTTP: URLProtocol, @unchecked Sendable {
    struct RecordedRequest {
        let url: URL
        let headers: [String: String]
        let body: [String: Any]
    }
    static let lock = NSLock()
    static var handler: ((URLRequest, [String: Any]) -> (Int, [String: Any]))?
    static var recorded: [RecordedRequest] = []

    static func reset(_ handler: @escaping (URLRequest, [String: Any]) -> (Int, [String: Any])) {
        lock.withLock {
            self.recorded = []
            self.handler = handler
        }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        var raw = request.httpBody ?? Data()
        if raw.isEmpty, let stream = request.httpBodyStream {
            stream.open()
            defer { stream.close() }
            var buffer = [UInt8](repeating: 0, count: 65536)
            while stream.hasBytesAvailable {
                let count = stream.read(&buffer, maxLength: buffer.count)
                if count <= 0 { break }
                raw.append(contentsOf: buffer.prefix(count))
            }
        }
        let jsonBody = (try? JSONSerialization.jsonObject(with: raw) as? [String: Any]) ?? [:]
        let headers = request.allHTTPHeaderFields ?? [:]
        let result: (Int, [String: Any]) = Self.lock.withLock {
            Self.recorded.append(RecordedRequest(url: request.url!, headers: headers, body: jsonBody))
            return Self.handler?(request, jsonBody) ?? (200, [:])
        }
        let response = HTTPURLResponse(
            url: request.url!,
            statusCode: result.0,
            httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": "application/json"]
        )!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: try! JSONSerialization.data(withJSONObject: result.1))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

@MainActor private final class ReuseFakePhone: IPhoneAgentDevice {
    func prepare() async throws {}
    func screenshot(after frame: Int?) async throws -> IPhoneFrame {
        IPhoneFrame(jpeg: Data([0xff, 0xd8, 0xff]), width: 600, height: 1300, frame: (frame ?? 0) + 1)
    }
    func perform(_ action: IPhoneAction) async throws -> String { "did \(action.name)" }
}

private actor ReuseFallbackMCP: NativeMCPServing {
    func handle(_ request: LoopbackRequest) async -> NativeMCPResponse {
        let rpc = try! JSONValue.parse(request.body)
        let result: JSONValue = rpc["method"] == .string("tools/list")
            ? .object(["tools": .array([])])
            : .object(["instructions": .string("base")])
        return NativeMCPResponse(body: try! JSONValue.object([
            "jsonrpc": .string("2.0"),
            "id": rpc["id"] ?? .null,
            "result": result,
        ]).encoded())
    }
}

@MainActor private final class ReuseFakeExecutor: IPhoneAgentTaskExecuting {
    func run(_ task: String) async throws -> IPhoneAgentResult {
        IPhoneAgentResult(answer: "ok", finished: true, steps: [], seconds: 0.1)
    }
}

final class PhoneDSHVenusProviderReuseTests: XCTestCase {
    private var suites: [String] = []

    override func tearDown() {
        for suite in suites {
            UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite)
        }
        suites = []
        super.tearDown()
    }

    private func makeDefaults() -> UserDefaults {
        let name = "PhoneDSHVenusProviderReuseTests.\(UUID().uuidString)"
        suites.append(name)
        return UserDefaults(suiteName: name)!
    }

    private func makeSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [DualProtocolHTTP.self]
        return URLSession(configuration: config)
    }

    func testVenusConfigurationBackwardCompatibleDecoding() throws {
        let legacyCustom = #"{"baseURL":"https://vision.example/v1","model":"ui-venus-2-9b"}"#
        let decodedCustom = try JSONDecoder().decode(VenusConfiguration.self, from: Data(legacyCustom.utf8))
        XCTAssertEqual(decodedCustom.sourceMode, .customService)
        XCTAssertEqual(decodedCustom.baseURL, "https://vision.example/v1")

        let legacyEmpty = #"{"baseURL":"","model":"ui-venus-2-9b"}"#
        let decodedEmpty = try JSONDecoder().decode(VenusConfiguration.self, from: Data(legacyEmpty.utf8))
        XCTAssertEqual(decodedEmpty.sourceMode, .modelProvider)

        let fresh = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore()).load()
        XCTAssertEqual(fresh.sourceMode, .modelProvider)
    }

    func testResolvedVisionTargetReusesModelProviderAndFallsBackCleanly() throws {
        let providerSecrets = ReuseSecretStore()
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: providerSecrets)
        let venusSecrets = ReuseSecretStore()
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: venusSecrets)

        // No providers -> not usable
        XCTAssertFalse(venusSettings.hasUsableVisionTarget(providerSettings: providerSettings))

        // Provider without API key -> still not usable (never treat placeholder as usable)
        let deepseek = ProviderProfile(
            id: "deepseek",
            displayName: "DeepSeek",
            baseURL: "https://api.deepseek.com/anthropic",
            model: "deepseek-flash"
        )
        try providerSettings.upsert(deepseek, apiKey: nil)
        XCTAssertFalse(venusSettings.hasUsableVisionTarget(providerSettings: providerSettings))

        // Save API key -> immediately usable because DeepSeek defaults to imageInput == true
        try providerSettings.upsert(deepseek, apiKey: "sk-deepseek-key")
        XCTAssertTrue(venusSettings.hasUsableVisionTarget(providerSettings: providerSettings))
        let target = try venusSettings.resolvedVisionTarget(providerSettings: providerSettings)
        XCTAssertEqual(target.sourceMode, .modelProvider)
        XCTAssertEqual(target.baseURL.absoluteString, "https://api.deepseek.com/anthropic")
        XCTAssertEqual(target.model, "deepseek-flash")
        XCTAssertEqual(target.apiKey, "sk-deepseek-key")
        XCTAssertEqual(target.providerID, "deepseek")

        // If default provider's default model has imageInput == false, fall back to another image model
        let textOnlyDefault = ProviderProfile(
            id: "text-first",
            displayName: "TextFirst",
            baseURL: "https://example.com/v1",
            model: "plain-text",
            models: [
                ProviderModelDefinition(id: "plain-text", textInput: true, imageInput: false),
                ProviderModelDefinition(id: "vision-alt", textInput: true, imageInput: true),
            ]
        )
        try providerSettings.upsert(textOnlyDefault, apiKey: "sk-text-first")
        try providerSettings.select(id: "text-first")
        let fallbackSameProvider = try venusSettings.resolvedVisionTarget(providerSettings: providerSettings)
        XCTAssertEqual(fallbackSameProvider.providerID, "text-first")
        XCTAssertEqual(fallbackSameProvider.model, "vision-alt")

        // Candidates list includes both providers' image-capable models with selected provider first
        let candidates = venusSettings.availableProviderVisionCandidates(providerSettings: providerSettings)
        XCTAssertEqual(candidates.map(\.modelID), ["vision-alt", "deepseek-flash"])
        XCTAssertTrue(candidates[0].isSelectedProvider)
        XCTAssertTrue(candidates[0].hasAPIKey)

        // Switching to customService resolves custom endpoint + custom secret
        try venusSettings.save(VenusConfiguration(baseURL: "https://vision.example/v1", model: "ui-venus-2-9b", sourceMode: .customService), key: "sk-venus")
        let custom = try venusSettings.resolvedVisionTarget(providerSettings: providerSettings)
        XCTAssertEqual(custom.sourceMode, .customService)
        XCTAssertEqual(custom.baseURL.absoluteString, "https://vision.example/v1")
        XCTAssertEqual(custom.model, "ui-venus-2-9b")
        XCTAssertEqual(custom.apiKey, "sk-venus")
    }

    func testVenusClientUsesAnthropicMessagesForAnthropicBaseAndRedactsKey() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "deepseek",
                displayName: "DeepSeek",
                baseURL: "https://api.deepseek.com/anthropic",
                model: "deepseek-flash"
            ),
            apiKey: "sk-ant-secret"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())

        DualProtocolHTTP.reset { _, _ in
            (200, [
                "content": [
                    ["type": "text", "text": "<think>key sk-ant-secret</think>"],
                    ["type": "text", "text": "<action>Click(point=(123, 456))</action>"],
                ]
            ])
        }

        let client = VenusClient(settings: venusSettings, providerSettings: providerSettings, session: makeSession())
        let messages: [[String: Any]] = [
            ["role": "system", "content": "You are a GUI Agent."],
            ["role": "user", "content": [
                ["type": "text", "text": "Current Screenshot:"],
                ["type": "image_url", "image_url": ["url": "data:image/jpeg;base64,AQID"]],
            ]],
        ]
        let reply = try await client.chat(model: nil, messages: messages, maxTokens: 256)
        XCTAssertTrue(reply.contains("<action>Click(point=(123, 456))</action>"))
        XCTAssertFalse(reply.contains("sk-ant-secret"))
        XCTAssertTrue(reply.contains("[redacted]"))

        let req = try XCTUnwrap(DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.first })
        XCTAssertEqual(req.url.absoluteString, "https://api.deepseek.com/anthropic/v1/messages")
        XCTAssertEqual(req.headers["x-api-key"], "sk-ant-secret")
        XCTAssertEqual(req.headers["anthropic-version"], "2023-06-01")
        XCTAssertEqual(req.headers["Authorization"], "Bearer sk-ant-secret")
        XCTAssertEqual(req.body["model"] as? String, "deepseek-flash")
        XCTAssertEqual(req.body["system"] as? String, "You are a GUI Agent.")
        XCTAssertEqual(req.body["stop_sequences"] as? [String], ["</action>"])
        let thinking = try XCTUnwrap(req.body["thinking"] as? [String: Any])
        XCTAssertEqual(thinking["type"] as? String, "disabled")
        let sentMessages = try XCTUnwrap(req.body["messages"] as? [[String: Any]])
        XCTAssertEqual(sentMessages.count, 1)
        let blocks = try XCTUnwrap(sentMessages[0]["content"] as? [[String: Any]])
        XCTAssertEqual(blocks.count, 2)
        XCTAssertEqual(blocks[1]["type"] as? String, "image")
        let source = try XCTUnwrap(blocks[1]["source"] as? [String: Any])
        XCTAssertEqual(source["type"] as? String, "base64")
        XCTAssertEqual(source["media_type"] as? String, "image/jpeg")
        XCTAssertEqual(source["data"] as? String, "AQID")
    }

    func testVenusClientFallsBackAcrossProtocolsOn404() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "openai-base",
                displayName: "Compat",
                baseURL: "https://compat.example/v1",
                model: "deepseek/deepseek-flash"
            ),
            apiKey: "sk-compat"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())

        // OpenAI /chat/completions returns 404 -> falls back to Anthropic /v1/messages
        DualProtocolHTTP.reset { request, _ in
            if request.url!.path.hasSuffix("/chat/completions") {
                return (404, ["error": "not found"])
            }
            return (200, ["content": [["type": "text", "text": "<action>Finished(content='ok')</action>"]]])
        }
        let client = VenusClient(settings: venusSettings, providerSettings: providerSettings, session: makeSession())
        let reply = try await client.chat(messages: [["role": "user", "content": "hi"]], maxTokens: 64)
        XCTAssertEqual(reply, "<action>Finished(content='ok')</action>")

        let urls = DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.map(\.url.absoluteString) }
        XCTAssertEqual(urls, [
            "https://compat.example/v1/chat/completions",
            "https://compat.example/v1/messages",
        ])

        // Reverse: Anthropic /anthropic/v1/messages returns 404 -> falls back to OpenAI /anthropic/chat/completions
        try providerSettings.upsert(
            ProviderProfile(
                id: "anthropic-base",
                displayName: "CompatAnt",
                baseURL: "https://compat.example/anthropic",
                model: "deepseek-flash"
            ),
            apiKey: "sk-compat-ant"
        )
        try providerSettings.select(id: "anthropic-base")
        DualProtocolHTTP.reset { request, _ in
            if request.url!.path.hasSuffix("/messages") {
                return (404, ["error": "not found"])
            }
            return (200, ["choices": [["message": ["content": "<action>Answer(content='from-openai')</action>"]]]])
        }
        let reversed = try await client.chat(messages: [["role": "user", "content": "hi"]], maxTokens: 64)
        XCTAssertEqual(reversed, "<action>Answer(content='from-openai')</action>")
        let reversedURLs = DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.map(\.url.absoluteString) }
        XCTAssertEqual(reversedURLs, [
            "https://compat.example/anthropic/v1/messages",
            "https://compat.example/anthropic/chat/completions",
        ])
    }

    @MainActor
    func testIPhoneAgentGroundingAndLockScreenUseResolvedModelByDefault() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "maas",
                displayName: "CompatMaaS",
                baseURL: "https://maas.example.com/v1",
                model: "deepseek/deepseek-flash"
            ),
            apiKey: "sk-maas"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())
        let client = VenusClient(settings: venusSettings, providerSettings: providerSettings, session: makeSession())

        DualProtocolHTTP.reset { _, _ in
            (200, ["choices": [["message": ["content": "<action>Finished(content='完成')</action>"]]]])
        }
        let agent = IPhoneAgent(device: ReuseFakePhone(), client: client, settle: .zero)
        let runResult = try await agent.run("检查状态")
        XCTAssertTrue(runResult.finished)
        XCTAssertEqual(DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.last?.body["model"] as? String },
                       "deepseek/deepseek-flash")

        DualProtocolHTTP.reset { _, _ in
            (200, ["choices": [["message": ["content": "<action>Click(point=(250, 500))</action>"]]]])
        }
        let frame = IPhoneFrame(jpeg: Data([0xff, 0xd8, 0xff]), width: 600, height: 1300, frame: 1)
        let point = try await IPhoneGrounding.locate("控制中心", in: frame, client: client)
        XCTAssertEqual(point, .init(250, 500))
        XCTAssertEqual(DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.last?.body["model"] as? String },
                       "deepseek/deepseek-flash")

        DualProtocolHTTP.reset { _, _ in
            (200, ["choices": [["message": ["content": "<action>Answer(content='OTHER')</action>"]]]])
        }
        let lockKind = try await IPhoneLockScreen.classify(frame, client: client)
        XCTAssertEqual(lockKind, .other)
        XCTAssertEqual(DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.last?.body["model"] as? String },
                       "deepseek/deepseek-flash")
    }

    @MainActor
    func testIPhoneAgentMCPServerExposesToolWhenReusingModelProvider() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())
        let receipts = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: receipts) }

        let server = IPhoneAgentMCPServer(
            fallback: ReuseFallbackMCP(),
            executor: ReuseFakeExecutor(),
            receiptDirectory: receipts,
            isConfigured: { venusSettings.hasUsableVisionTarget(providerSettings: providerSettings) }
        )

        func listedTools() async throws -> [String] {
            let body = try JSONValue.object(["jsonrpc": .string("2.0"), "id": .number(1), "method": .string("tools/list")]).encoded()
            let response = await server.handle(LoopbackRequest(method: "POST", path: "/mcp/native", headers: [:], body: body))
            let parsed = try JSONValue.parse(response.body)
            return parsed["result"]?["tools"]?.arrayValue?.compactMap { $0["name"]?.stringValue } ?? []
        }

        // Before any provider is configured -> hidden
        let before = try await listedTools()
        XCTAssertEqual(before, [])

        // After configuring DeepSeek provider with API key (zero custom UI-Venus config) -> exposed!
        try providerSettings.upsert(
            ProviderProfile(
                id: "deepseek",
                displayName: "DeepSeek",
                baseURL: "https://api.deepseek.com/anthropic",
                model: "deepseek-flash"
            ),
            apiKey: "sk-ds"
        )
        let after = try await listedTools()
        XCTAssertEqual(after, ["iphone_agent_run"])
    }

    func testRootBaseURLUsesOpenAIV1FirstAndHandlesThinkingEmptyTextAnd400Fallback() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "maas-root",
                displayName: "CompatMaaS",
                baseURL: "https://maas.example.com",
                model: "deepseek-v4.1-flash-1017"
            ),
            apiKey: "sk-root"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())
        let client = VenusClient(settings: venusSettings, providerSettings: providerSettings, session: makeSession())

        // 1. Root baseURL hits /v1/chat/completions directly on the first request (no wasted 404).
        DualProtocolHTTP.reset { _, _ in
            (200, ["choices": [["message": ["content": "<action>Answer(content='Red')</action>"]]]])
        }
        let direct = try await client.chat(messages: [["role": "user", "content": "color?"]], maxTokens: 64)
        XCTAssertEqual(direct, "<action>Answer(content='Red')</action>")
        let directURLs = DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.map(\.url.absoluteString) }
        XCTAssertEqual(directURLs, ["https://maas.example.com/v1/chat/completions"])

        // 2. When OpenAI exhausts max_tokens in reasoning_content and returns empty content,
        // VenusClient falls back to Anthropic /v1/messages with thinking disabled.
        DualProtocolHTTP.reset { request, _ in
            if request.url!.path.hasSuffix("/chat/completions") {
                return (200, ["choices": [["message": ["content": "", "reasoning_content": "thinking..."]]]])
            }
            return (200, ["content": [["type": "text", "text": "<action>Answer(content='OTHER')</action>"]]])
        }
        let rescued = try await client.chat(messages: [["role": "user", "content": "classify"]], maxTokens: 64)
        XCTAssertEqual(rescued, "<action>Answer(content='OTHER')</action>")
        let rescuedRequests = DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded }
        XCTAssertEqual(rescuedRequests.map(\.url.absoluteString), [
            "https://maas.example.com/v1/chat/completions",
            "https://maas.example.com/v1/messages",
        ])
        XCTAssertEqual((rescuedRequests[1].body["thinking"] as? [String: String])?["type"], "disabled")

        // 3. Anthropic HTTP 400 when `thinking` is rejected retries once without `thinking`.
        try providerSettings.upsert(
            ProviderProfile(
                id: "strict-ant",
                displayName: "StrictAnt",
                baseURL: "https://strict.example/anthropic",
                model: "claude-sonnet-4"
            ),
            apiKey: "sk-strict"
        )
        try providerSettings.select(id: "strict-ant")
        DualProtocolHTTP.reset { _, body in
            if body["thinking"] != nil {
                return (400, ["error": "thinking field unsupported"])
            }
            return (200, ["content": [["type": "text", "text": "<action>Finished(content='ok')</action>"]]])
        }
        let downgraded = try await client.chat(messages: [["role": "user", "content": "go"]], maxTokens: 64)
        XCTAssertEqual(downgraded, "<action>Finished(content='ok')</action>")
        let strictRequests = DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded }
        XCTAssertEqual(strictRequests.count, 2)
        XCTAssertNotNil(strictRequests[0].body["thinking"])
        XCTAssertNil(strictRequests[1].body["thinking"])

        // 4. Empty Anthropic text blocks are rejected as venus_incomplete rather than returning "".
        DualProtocolHTTP.reset { _, _ in
            (200, ["content": [["type": "thinking", "thinking": "burned"], ["type": "text", "text": "   "]]])
        }
        do {
            _ = try await client.chat(messages: [["role": "user", "content": "go"]], maxTokens: 64)
            XCTFail("empty Anthropic text must fail as venus_incomplete")
        } catch let failure as VenusFailure {
            XCTAssertEqual(failure.code, "venus_incomplete")
        }
    }

    func testHTTPSRequiredForProviderVisionCandidatesAndTargetResolution() throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "insecure-http",
                displayName: "InsecureHTTP",
                baseURL: "http://api.example.com/v1",
                model: "deepseek-flash"
            ),
            apiKey: "sk-insecure"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())

        // http:// provider must never appear in candidates or resolve as a target.
        XCTAssertTrue(venusSettings.availableProviderVisionCandidates(providerSettings: providerSettings).isEmpty)
        XCTAssertFalse(venusSettings.hasUsableVisionTarget(providerSettings: providerSettings))
        XCTAssertThrowsError(try venusSettings.resolvedVisionTarget(providerSettings: providerSettings)) { error in
            XCTAssertEqual((error as? VenusFailure)?.code, "venus_configuration")
        }

        // Explicit providerID pointing at an http:// provider must also fail closed.
        try venusSettings.save(
            VenusConfiguration(sourceMode: .modelProvider, providerID: "insecure-http", providerModelID: "deepseek-flash"),
            key: nil
        )
        XCTAssertThrowsError(try venusSettings.resolvedVisionTarget(providerSettings: providerSettings)) { error in
            XCTAssertEqual((error as? VenusFailure)?.code, "venus_configuration")
        }
    }

    func testModelsAndQueryRouteThroughResolvedProviderTarget() async throws {
        let providerSettings = PhoneModelProviderSettings(defaults: makeDefaults(), secretStore: ReuseSecretStore())
        try providerSettings.upsert(
            ProviderProfile(
                id: "deepseek",
                displayName: "DeepSeek",
                baseURL: "https://api.deepseek.com/anthropic",
                model: "deepseek-flash"
            ),
            apiKey: "sk-query-secret"
        )
        let venusSettings = VenusSettings(defaults: makeDefaults(), secrets: ReuseSecretStore())
        let client = VenusClient(settings: venusSettings, providerSettings: providerSettings, session: makeSession())

        DualProtocolHTTP.reset { request, _ in
            if request.url!.path.hasSuffix("/models") {
                return (200, ["data": [["id": "deepseek-flash"], ["id": "deepseek-chat"]]])
            }
            return (200, [
                "stop_reason": "end_turn",
                "content": [["type": "text", "text": "Answer: visible sk-query-secret"]],
                "usage": ["input_tokens": 42, "output_tokens": 9],
            ])
        }

        let listed = try await client.models()
        XCTAssertEqual(listed, ["deepseek-flash"])
        XCTAssertEqual(
            DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.last?.url.absoluteString },
            "https://api.deepseek.com/anthropic/v1/models"
        )

        let png = Self.minimalPNG(width: 64, height: 64)
        let answer = try await client.query(question: "What is on screen?", png: png, planning: false)
        XCTAssertEqual(answer.model, "deepseek-flash")
        XCTAssertEqual(answer.text, "Answer: visible [redacted]")
        XCTAssertEqual(answer.inputTokens, 42)
        XCTAssertEqual(answer.outputTokens, 9)
        XCTAssertEqual(
            DualProtocolHTTP.lock.withLock { DualProtocolHTTP.recorded.last?.url.absoluteString },
            "https://api.deepseek.com/anthropic/v1/messages"
        )
    }

    private static func minimalPNG(width: Int, height: Int) -> Data {
        let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        let image = context.makeImage()!
        let data = NSMutableData()
        let dest = CGImageDestinationCreateWithData(data, "public.png" as CFString, 1, nil)!
        CGImageDestinationAddImage(dest, image, nil)
        CGImageDestinationFinalize(dest)
        return data as Data
    }
}
