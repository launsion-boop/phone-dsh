// SPDX-License-Identifier: MIT
// Unit tests for BUG-IOS-312: ModelCapabilityDefaults.defaultImageInput,
// ProviderModelDefinition.withDefaultCapabilities, and model persistence through normalized().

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

    func testDefaultImageInputForCommonModelsAndProviders() {
        // DeepSeek multimodal models & official endpoints -> imageInput = true
        for (model, url) in [
            ("deepseek-flash", "https://api.deepseek.com/anthropic"),
            ("deepseek/deepseek-flash", "https://tokenhub.tencentmaas.com/v1"),
            ("deepseek-vl2", nil),
            ("custom-on-official", "https://api.deepseek.com/anthropic"),
        ] {
            XCTAssertTrue(ModelCapabilityDefaults.defaultImageInput(forModelID: model, baseURL: url),
                          "\(model) @ \(url ?? "")")
        }

        // OpenAI, Anthropic, Gemini, Qwen vision/omni, UI-Venus & common multimodal models
        for (model, url) in [
            ("gpt-4o", nil),
            ("gpt-4.1-mini", nil),
            ("gpt-5", nil),
            ("gpt-6.2-sol", nil),
            ("gpt-6.2-astra", nil),
            ("gpt-6-luna", nil),
            ("gpt-4-vision-preview", nil),
            ("gpt-4-turbo", nil),
            ("o1", nil),
            ("o3-mini", nil),
            ("o4-mini", nil),
            ("chatgpt-4o-latest", nil),
            ("claude-3-7-sonnet-latest", nil),
            ("claude-sonnet-4-20250514", nil),
            ("claude-opus-4", nil),
            ("claude-haiku-4", nil),
            ("custom", "https://api.anthropic.com/v1"),
            ("gemini-1.5-pro", nil),
            ("gemini-2.5-flash", nil),
            ("gemini-3-pro", nil),
            ("qwen2.5-vl-72b-instruct", nil),
            ("qwen2.5-omni-7b", nil),
            ("qwen3-32b", nil),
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
            ("doubao-seed-1.6", nil),
            ("seed-1.5", nil),
            ("kimi-k2.5", nil),
            ("moonshot-v1-8k-vision-preview", nil),
            ("step-1v-8k", nil),
            ("step-1o-turbo", nil),
            ("internvl2.5-78b", nil),
            ("llama-3.2-11b-vision-instruct", nil),
            ("llama-4-scout", nil),
            ("pixtral-large", nil),
            ("grok-2-vision-1212", nil),
            ("grok-3", nil),
            ("grok-4", nil),
        ] {
            XCTAssertTrue(ModelCapabilityDefaults.defaultImageInput(forModelID: model, baseURL: url), model)
        }

        // Text-only DeepSeek & unknown / generic text-only models -> false
        for (model, url) in [
            ("deepseek-chat", "https://api.deepseek.com/anthropic"),
            ("deepseek-reasoner", "https://api.deepseek.com/v1"),
            ("deepseek-v4-pro", "https://api.deepseek.com/anthropic"),
            ("deepseek-v4-pro-0813", "https://tokenhub.tencentmaas.com/v1"),
            ("my-custom-text-model", "https://example.com/v1"),
            ("m", nil),
            ("qwen2.5-72b-instruct", nil),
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
