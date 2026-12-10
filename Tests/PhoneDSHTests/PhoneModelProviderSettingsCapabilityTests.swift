// SPDX-License-Identifier: MIT
// Unit tests for explicit ProviderModelDefinition persistence through normalized(),
// default false imageInput without model-name guessing, and PublicProviderProfile
// omission of nil models.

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

    func testUpsertPreservesModelDefinitionsAndExplicitImageInputFlag() throws {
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

    func testDefaultInitAndCodableDecodingKeepImageInputFalseUnlessExplicitlyEnabled() throws {
        let defaultFlash = ProviderModelDefinition(id: "deepseek-flash")
        XCTAssertFalse(defaultFlash.imageInput)
        XCTAssertTrue(defaultFlash.textInput)

        let explicitEnabled = ProviderModelDefinition(id: "deepseek-flash", imageInput: true)
        XCTAssertTrue(explicitEnabled.imageInput)

        let omittedJSON = Data(#"{"id":"deepseek-flash","name":"Flash"}"#.utf8)
        let decodedOmitted = try JSONDecoder().decode(ProviderModelDefinition.self, from: omittedJSON)
        XCTAssertFalse(decodedOmitted.imageInput)
        XCTAssertTrue(decodedOmitted.textInput)

        let explicitTrueJSON = Data(#"{"id":"deepseek-flash","imageInput":true}"#.utf8)
        let decodedTrue = try JSONDecoder().decode(ProviderModelDefinition.self, from: explicitTrueJSON)
        XCTAssertTrue(decodedTrue.imageInput)
    }

    func testWorkerProjectionOmitsModelsWhenProfileModelsNilAndEmitsWhenConfigured() throws {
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

        let withOverrides = ProviderProfile(
            id: "maas",
            displayName: "MaaS",
            baseURL: "https://maas.example.com/v1",
            model: "deepseek-flash",
            models: [ProviderModelDefinition(id: "deepseek-flash", imageInput: true)]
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

    func testProfileModelDefinitionsFallsBackWhenModelsNilOrEmpty() {
        let emptyModels = ProviderProfile(
            id: "gen",
            displayName: "Custom",
            baseURL: "https://example.com/v1",
            model: "custom-model",
            models: []
        )
        XCTAssertEqual(emptyModels.modelDefinitions.count, 1)
        XCTAssertEqual(emptyModels.modelDefinitions[0].id, "custom-model")
        XCTAssertTrue(emptyModels.modelDefinitions[0].textInput)
        XCTAssertFalse(emptyModels.modelDefinitions[0].imageInput)
    }
}

private final class CapabilityTestSecretStore: ModelProviderSecretStore, @unchecked Sendable {
    var values: [String: String] = [:]
    func secret(for reference: String) throws -> String? { values[reference] }
    func setSecret(_ secret: String, for reference: String) throws { values[reference] = secret }
    func deleteSecret(for reference: String) throws { values.removeValue(forKey: reference) }
}
