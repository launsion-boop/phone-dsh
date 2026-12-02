// SPDX-License-Identifier: MIT
// Unit tests for BUG-IOS-312: ModelCapabilityDefaults.defaultImageInput,
// ProviderModelDefinition init/Codable imageInput defaults, PublicProviderProfile
// omission of nil models, and model persistence through normalized().

import Foundation
import XCTest
@testable import PhoneDSH

final class PhoneModelProviderSettingsCapabilityTests: XCTestCase {
    private var suiteName = ""
    private var defaults: UserDefaults!
    private var secrets: CapabilityTestSecretStore!
    private var settings: PhoneModelProviderSettings!

    override func setUp() {
        super.setUp()
        suiteName = "PhoneModelProviderSettingsCapabilityTests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
        secrets = CapabilityTestSecretStore()
        settings = PhoneModelProviderSettings(defaults: defaults, secretStore: secrets)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        secrets = nil
        settings = nil
        super.tearDown()
    }

    func testUpsertPreservesModelDefinitionsAndImageInputFlag() throws {
        let models = [
            ProviderModelDefinition(
                id: "deepseek-flash",
                name: "DeepSeek Flash",
                contextWindow: 128_000,
                maxTokens: 8192,
                textInput: true,
                imageInput: true,
                reasoningEffort: "high"
            ),
            // If both textInput and imageInput are false, normalization keeps textInput enabled.
            ProviderModelDefinition(
                id: "all-off",
                textInput: false,
                imageInput: false
            ),
        ]
        let profile = ProviderProfile(
            id: "deepseek",
            displayName: "DeepSeek",
            baseURL: "https://api.deepseek.com/anthropic",
            model: "deepseek-flash",
            models: models
        )
        try settings.upsert(profile, apiKey: "test-key")
        let loaded = try XCTUnwrap(try settings.load().selected)
        let loadedModels = try XCTUnwrap(loaded.models)
        XCTAssertEqual(loadedModels.count, 2)
        XCTAssertEqual(loadedModels[0].id, "deepseek-flash")
        XCTAssertTrue(loadedModels[0].textInput)
        XCTAssertTrue(loadedModels[0].imageInput)
        XCTAssertEqual(loadedModels[0].contextWindow, 128_000)
        XCTAssertEqual(loadedModels[0].maxTokens, 8192)
        XCTAssertTrue(loadedModels[1].textInput, "at least textInput or imageInput must remain enabled")
        XCTAssertFalse(loadedModels[1].imageInput)
    }

    func testDefaultInitAndCodableDecodingPreserveVisionCapabilityWhileRespectingExplicitFalse() throws {
        // UI-style `ProviderModelDefinition(id:)` automatically preserves vision capability.
        let flashFromBareInit = ProviderModelDefinition(id: "deepseek-flash")
        XCTAssertTrue(flashFromBareInit.imageInput)
        XCTAssertTrue(flashFromBareInit.textInput)

        let gptFromBareInit = ProviderModelDefinition(id: "gpt-4o")
        XCTAssertTrue(gptFromBareInit.imageInput)

        let textFromBareInit = ProviderModelDefinition(id: "deepseek-chat")
        XCTAssertFalse(textFromBareInit.imageInput)

        // Explicit `imageInput: false` on a vision model ID MUST still be respected.
        let explicitDisabled = ProviderModelDefinition(id: "deepseek-flash", imageInput: false)
        XCTAssertFalse(explicitDisabled.imageInput)

        // Legacy/partial JSON without `imageInput` infers from model ID; explicit false stays false.
        let omittedJSON = Data(#"{"id":"deepseek-flash","name":"Flash"}"#.utf8)
        let decodedOmitted = try JSONDecoder().decode(ProviderModelDefinition.self, from: omittedJSON)
        XCTAssertTrue(decodedOmitted.imageInput)
        XCTAssertTrue(decodedOmitted.textInput)

        let explicitFalseJSON = Data(#"{"id":"deepseek-flash","imageInput":false}"#.utf8)
        let decodedFalse = try JSONDecoder().decode(ProviderModelDefinition.self, from: explicitFalseJSON)
        XCTAssertFalse(decodedFalse.imageInput)
    }

    func testWorkerProjectionOmitsModelsWhenProfileModelsNilAndEmitsWhenConfigured() throws {
        // Official api.deepseek.com with models == nil omits `models` in PDSH_MODEL_PROVIDER_JSON.
        let official = ProviderProfile(
            id: "deepseek",
            displayName: "DeepSeek",
            baseURL: "https://api.deepseek.com/anthropic",
            model: "deepseek-flash"
        )
        try settings.upsert(official, apiKey: "sk-official")
        let envWithoutOverrides = try settings.environmentEntries()
        let rawWithoutOverrides = try XCTUnwrap(envWithoutOverrides[PhoneModelProviderSettings.workerEnvironmentKey])
        let parsedWithoutOverrides = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(rawWithoutOverrides.utf8)) as? [String: Any]
        )
        let providersWithoutOverrides = try XCTUnwrap(parsedWithoutOverrides["providers"] as? [[String: Any]])
        XCTAssertEqual(providersWithoutOverrides.count, 1)
        XCTAssertNil(providersWithoutOverrides[0]["models"],
                     "nil profile.models must be omitted so official DeepSeek keeps DSH built-in catalog")

        // When explicit custom models are saved (e.g. via ProviderModelDefinition(id:)), `models` is published.
        let withOverrides = ProviderProfile(
            id: "maas",
            displayName: "MaaS",
            baseURL: "https://maas.example.com/v1",
            model: "deepseek-flash",
            models: [ProviderModelDefinition(id: "deepseek-flash")]
        )
        try settings.upsert(withOverrides, apiKey: "sk-maas")
        try settings.select(id: "maas")
        let envWithOverrides = try settings.environmentEntries()
        let rawWithOverrides = try XCTUnwrap(envWithOverrides[PhoneModelProviderSettings.workerEnvironmentKey])
        let parsedWithOverrides = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(rawWithOverrides.utf8)) as? [String: Any]
        )
        let providersWithOverrides = try XCTUnwrap(parsedWithOverrides["providers"] as? [[String: Any]])
        let maasEntry = try XCTUnwrap(providersWithOverrides.first { ($0["id"] as? String) == "maas" })
        let publishedModels = try XCTUnwrap(maasEntry["models"] as? [[String: Any]])
        XCTAssertEqual(publishedModels.count, 1)
        XCTAssertEqual(publishedModels[0]["id"] as? String, "deepseek-flash")
        XCTAssertEqual(publishedModels[0]["imageInput"] as? Bool, true)
    }

    func testDefaultImageInputForCommonModelsAndProviders() {
        // DeepSeek explicit vision-model whitelist -> imageInput = true
        for (model, url) in [
            ("deepseek-flash", "https://api.deepseek.com/anthropic"),
            ("deepseek/deepseek-flash", "https://maas.example.com/v1"),
            ("deepseek-vl2", nil),
            ("deepseek-ocr", nil),
        ] {
            XCTAssertTrue(ModelCapabilityDefaults.defaultImageInput(forModelID: model, baseURL: url),
                          "\(model) @ \(url ?? "")")
        }

        // OpenAI, Anthropic, Gemini, Qwen vision/omni/3.5, Doubao, GLM, Pixtral, Grok & GUI models
        let visionCases: [(String, String?)] = [
            ("gpt-4o", nil),
            ("gpt-4.1-mini", nil),
            ("gpt-5", nil),
            ("gpt-4-vision-preview", nil),
            ("gpt-4-turbo", nil),
            ("o1", nil),
            ("o3", nil),
            ("o4-mini", nil),
            ("chatgpt-4o-latest", nil),
            ("claude-3-7-sonnet-latest", nil),
            ("claude-sonnet-4-20250514", nil),
            ("claude-opus-4", nil),
            ("claude-haiku-4-5", nil),
            ("gemini-1.5-pro", nil),
            ("gemini-2.5-flash", nil),
            ("gemini-3.5-flash", nil),
            ("qwen2.5-vl-72b-instruct", nil),
            ("qwen3-vl-plus", nil),
            ("qwen2.5-omni-7b", nil),
            ("qwen3.5-9b", nil),
            ("qvq-72b-preview", nil),
            ("ui-venus-2-9b", nil),
            ("ui-tars-1.5-7b", nil),
            ("gui-owl-1.5-8b", nil),
            ("autoglm-phone-9b", nil),
            ("minicpm-ocr", nil),
            ("glm-4v-plus", nil),
            ("glm-4.5v", nil),
            ("glm-4.6v", nil),
            ("doubao-1-5-vision-pro", nil),
            ("doubao-seed-1-6", nil),
            ("doubao-seed-1.6", nil),
            ("kimi-k2.5", nil),
            ("moonshot-v1-8k-vision-preview", nil),
            ("step-1v-8k", nil),
            ("step-1o-turbo", nil),
            ("internvl2.5-78b", nil),
            ("llama-3.2-11b-vision-instruct", nil),
            ("llama-4-scout", nil),
            ("pixtral-large-2411", nil),
            ("grok-2-vision-1212", nil),
            ("grok-4", nil),
        ]
        for (model, url) in visionCases {
            XCTAssertTrue(ModelCapabilityDefaults.defaultImageInput(forModelID: model, baseURL: url), model)
        }

        // Text-only / unknown DeepSeek, text-only Qwen3 / o1-mini / o3-mini, & generic models -> false
        for (model, url) in [
            ("deepseek-chat", "https://api.deepseek.com/anthropic"),
            ("deepseek-reasoner", "https://api.deepseek.com/v1"),
            ("deepseek-v3", "https://api.deepseek.com/v1"),
            ("deepseek-r1", "https://api.deepseek.com/v1"),
            ("deepseek-v4-pro", "https://api.deepseek.com/anthropic"),
            ("deepseek-v4-pro-0813", "https://maas.example.com/v1"),
            ("custom-on-official", "https://api.deepseek.com/anthropic"),
            ("custom", "https://api.example.com/v1"),
            ("my-custom-text-model", "https://example.com/v1"),
            ("m", nil),
            ("qwen2.5-72b-instruct", nil),
            ("qwen3-32b", nil),
            ("o1-mini", nil),
            ("o3-mini", nil),
            ("grok-3-mini", nil),
            ("llama-3.1-70b-instruct", nil),
        ] {
            XCTAssertFalse(ModelCapabilityDefaults.defaultImageInput(forModelID: model, baseURL: url), model)
        }
    }

    func testProfileModelDefinitionsUsesDefaultsWhenModelsNil() {
        let deepseek = ProviderProfile(
            id: "ds",
            displayName: "DeepSeek",
            baseURL: "https://api.deepseek.com/anthropic",
            model: "deepseek-flash"
        )
        XCTAssertEqual(deepseek.modelDefinitions.count, 1)
        XCTAssertTrue(deepseek.modelDefinitions[0].textInput)
        XCTAssertTrue(deepseek.modelDefinitions[0].imageInput)

        let generic = ProviderProfile(
            id: "gen",
            displayName: "Custom",
            baseURL: "https://example.com/v1",
            model: "custom-model"
        )
        XCTAssertTrue(generic.modelDefinitions[0].textInput)
        XCTAssertFalse(generic.modelDefinitions[0].imageInput)
    }
}

private final class CapabilityTestSecretStore: ModelProviderSecretStore, @unchecked Sendable {
    var values: [String: String] = [:]
    func secret(for reference: String) throws -> String? { values[reference] }
    func setSecret(_ secret: String, for reference: String) throws { values[reference] = secret }
    func deleteSecret(for reference: String) throws { values.removeValue(forKey: reference) }
}
