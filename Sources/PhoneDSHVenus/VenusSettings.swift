// SPDX-License-Identifier: MIT
import Foundation
import PhoneDSH

public enum VisionSourceMode: String, Codable, Equatable, Sendable {
    case modelProvider
    case customService
}

public struct ProviderVisionCandidate: Equatable, Identifiable, Sendable {
    public let providerID: String
    public let providerDisplayName: String
    public let baseURL: String
    public let modelID: String
    public let modelDisplayName: String?
    public let isSelectedProvider: Bool
    public let isProviderDefaultModel: Bool
    public let hasAPIKey: Bool

    public var id: String { "\(providerID)::\(modelID)" }

    public init(
        providerID: String,
        providerDisplayName: String,
        baseURL: String,
        modelID: String,
        modelDisplayName: String? = nil,
        isSelectedProvider: Bool = false,
        isProviderDefaultModel: Bool = false,
        hasAPIKey: Bool = false
    ) {
        self.providerID = providerID
        self.providerDisplayName = providerDisplayName
        self.baseURL = baseURL
        self.modelID = modelID
        self.modelDisplayName = modelDisplayName
        self.isSelectedProvider = isSelectedProvider
        self.isProviderDefaultModel = isProviderDefaultModel
        self.hasAPIKey = hasAPIKey
    }
}

public struct ResolvedVisionTarget: Equatable, Sendable {
    public let sourceMode: VisionSourceMode
    public let baseURL: URL
    public let model: String
    public let apiKey: String
    public let providerID: String?
    public let providerDisplayName: String?

    public init(
        sourceMode: VisionSourceMode,
        baseURL: URL,
        model: String,
        apiKey: String,
        providerID: String? = nil,
        providerDisplayName: String? = nil
    ) {
        self.sourceMode = sourceMode
        self.baseURL = baseURL
        self.model = model
        self.apiKey = apiKey
        self.providerID = providerID
        self.providerDisplayName = providerDisplayName
    }
}

public struct VenusConfiguration: Codable, Equatable, Sendable {
    public var sourceMode: VisionSourceMode
    public var baseURL: String
    public var model: String
    public var providerID: String?
    public var providerModelID: String?

    public init(
        baseURL: String = "",
        model: String = "ui-venus-2-9b",
        sourceMode: VisionSourceMode? = nil,
        providerID: String? = nil,
        providerModelID: String? = nil
    ) {
        let trimmedBase = baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        self.baseURL = baseURL
        self.model = model
        self.sourceMode = sourceMode ?? (trimmedBase.isEmpty ? .modelProvider : .customService)
        self.providerID = providerID
        self.providerModelID = providerModelID
    }

    private enum CodingKeys: String, CodingKey {
        case sourceMode, baseURL, model, providerID, providerModelID
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let decodedBaseURL = try container.decodeIfPresent(String.self, forKey: .baseURL) ?? ""
        let decodedModel = try container.decodeIfPresent(String.self, forKey: .model) ?? "ui-venus-2-9b"
        let explicitMode = try container.decodeIfPresent(VisionSourceMode.self, forKey: .sourceMode)
        self.baseURL = decodedBaseURL
        self.model = decodedModel
        self.sourceMode = explicitMode ?? (decodedBaseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .modelProvider : .customService)
        self.providerID = try container.decodeIfPresent(String.self, forKey: .providerID)
        self.providerModelID = try container.decodeIfPresent(String.self, forKey: .providerModelID)
    }

    public func endpoint(_ path: String) throws -> URL {
        guard let url = URL(string: baseURL), url.scheme?.lowercased() == "https", url.host?.isEmpty == false,
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
              !model.isEmpty, model.utf8.count <= 200, !model.contains(where: { $0.isNewline }) else {
            throw VenusFailure("venus_configuration", "请配置视觉服务的 HTTPS 接口和模型名称")
        }
        return url.appendingPathComponent(path)
    }
}

/// Dedicated credentials: never forward the cloud team key to a custom service.
public final class VenusSettings: @unchecked Sendable {
    public static let shared = VenusSettings()
    private let defaults: UserDefaults
    private let secrets: any ModelProviderSecretStore
    private let lock = NSLock()
    private let reference = "ui-venus-key"
    private let preference = "phone-dsh.ui-venus.configuration.v1"

    public init(defaults: UserDefaults = .standard, secrets: any ModelProviderSecretStore = KeychainModelProviderSecretStore(service: "dev.phone-dsh.ui-venus")) {
        self.defaults = defaults
        self.secrets = secrets
    }

    public func load() -> VenusConfiguration {
        lock.withLock {
            guard let data = defaults.data(forKey: preference),
                  let value = try? JSONDecoder().decode(VenusConfiguration.self, from: data) else {
                return VenusConfiguration()
            }
            return value
        }
    }

    public func save(_ configuration: VenusConfiguration, key: String?) throws {
        var sanitized = configuration
        sanitized.baseURL = configuration.baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        sanitized.model = configuration.model.trimmingCharacters(in: .whitespacesAndNewlines)
        if let pid = configuration.providerID?.trimmingCharacters(in: .whitespacesAndNewlines) {
            sanitized.providerID = pid.isEmpty ? nil : pid
        }
        if let mid = configuration.providerModelID?.trimmingCharacters(in: .whitespacesAndNewlines) {
            sanitized.providerModelID = mid.isEmpty ? nil : mid
        }

        if sanitized.sourceMode == .customService {
            _ = try sanitized.endpoint("models")
        }
        try lock.withLock {
            if sanitized.sourceMode == .customService {
                let prior = defaults.data(forKey: preference)
                    .flatMap { try? JSONDecoder().decode(VenusConfiguration.self, from: $0) }
                if prior?.baseURL != sanitized.baseURL && key?.isEmpty != false {
                    throw VenusFailure("venus_key", "更换接口需要重新填写该服务的密钥")
                }
                if let key {
                    guard !key.isEmpty, key.utf8.count <= 4096,
                          !key.contains(where: { $0.isWhitespace || $0.isNewline }) else {
                        throw VenusFailure("venus_key", "视觉服务密钥格式无效")
                    }
                    try secrets.setSecret(key, for: reference)
                }
            }
            defaults.set(try JSONEncoder().encode(sanitized), forKey: preference)
        }
    }

    public func key() throws -> String {
        guard let key = try secrets.secret(for: reference), !key.isEmpty else {
            throw VenusFailure("venus_key", "尚未配置视觉服务密钥")
        }
        return key
    }

    public func hasStoredCustomKey() -> Bool {
        ((try? secrets.secret(for: reference))?.isEmpty == false)
    }

    private static func httpsEndpointURL(for profile: ProviderProfile) -> URL? {
        guard let url = profile.endpointURL,
              url.scheme?.lowercased() == "https" else {
            return nil
        }
        return url
    }

    public func availableProviderVisionCandidates(
        providerSettings: PhoneModelProviderSettings = .shared
    ) -> [ProviderVisionCandidate] {
        guard let snapshot = try? providerSettings.load() else { return [] }
        let selectedID = snapshot.selected?.id
        var orderedProfiles: [ProviderProfile] = []
        if let selected = snapshot.selected {
            orderedProfiles.append(selected)
        }
        for profile in snapshot.profiles where profile.id != selectedID {
            orderedProfiles.append(profile)
        }

        var result: [ProviderVisionCandidate] = []
        for profile in orderedProfiles {
            guard Self.httpsEndpointURL(for: profile) != nil else { continue }
            let hasKey = ((try? providerSettings.apiKey(for: profile.id))?.isEmpty == false)
            let isSelected = (profile.id == selectedID)
            let visionModels = profile.modelDefinitions.filter { $0.imageInput }
            let sortedModels = visionModels.sorted { lhs, rhs in
                let lhsDefault = (lhs.id == profile.model)
                let rhsDefault = (rhs.id == profile.model)
                if lhsDefault != rhsDefault { return lhsDefault }
                return false
            }
            for model in sortedModels {
                result.append(ProviderVisionCandidate(
                    providerID: profile.id,
                    providerDisplayName: profile.displayName,
                    baseURL: profile.baseURL,
                    modelID: model.id,
                    modelDisplayName: model.name,
                    isSelectedProvider: isSelected,
                    isProviderDefaultModel: model.id == profile.model,
                    hasAPIKey: hasKey
                ))
            }
        }
        return result
    }

    public func resolvedVisionTarget(
        providerSettings: PhoneModelProviderSettings = .shared,
        configuration overrideConfiguration: VenusConfiguration? = nil
    ) throws -> ResolvedVisionTarget {
        let config = overrideConfiguration ?? load()
        switch config.sourceMode {
        case .customService:
            _ = try config.endpoint("models")
            guard let baseURL = URL(string: config.baseURL) else {
                throw VenusFailure("venus_configuration", "请配置视觉服务的 HTTPS 接口和模型名称")
            }
            let apiKey = try key()
            return ResolvedVisionTarget(
                sourceMode: .customService,
                baseURL: baseURL,
                model: config.model,
                apiKey: apiKey
            )

        case .modelProvider:
            guard let snapshot = try? providerSettings.load(), !snapshot.profiles.isEmpty else {
                throw VenusFailure("venus_configuration", "请先在「设置 → 模型服务」配置支持图片的模型，或改用独立视觉服务")
            }

            func resolveFromProfile(_ profile: ProviderProfile, preferredModelID: String?) throws -> ResolvedVisionTarget? {
                guard let endpointURL = Self.httpsEndpointURL(for: profile) else { return nil }
                let defs = profile.modelDefinitions
                let chosen: ProviderModelDefinition?
                if let preferredModelID, !preferredModelID.isEmpty {
                    chosen = defs.first { $0.id == preferredModelID && $0.imageInput }
                } else if let defaultDef = defs.first(where: { $0.id == profile.model && $0.imageInput }) {
                    chosen = defaultDef
                } else {
                    chosen = defs.first(where: { $0.imageInput })
                }
                guard let chosen else { return nil }
                guard let apiKey = try? providerSettings.apiKey(for: profile.id), !apiKey.isEmpty else {
                    return nil
                }
                return ResolvedVisionTarget(
                    sourceMode: .modelProvider,
                    baseURL: endpointURL,
                    model: chosen.id,
                    apiKey: apiKey,
                    providerID: profile.id,
                    providerDisplayName: profile.displayName
                )
            }

            if let explicitProviderID = config.providerID?.trimmingCharacters(in: .whitespacesAndNewlines),
               !explicitProviderID.isEmpty {
                guard let profile = snapshot.profiles.first(where: { $0.id == explicitProviderID }) else {
                    throw VenusFailure("venus_configuration", "所选模型服务不存在，请重新选择视觉模型")
                }
                guard let endpointURL = profile.endpointURL else {
                    throw VenusFailure("venus_configuration", "所选模型服务接口地址无效")
                }
                guard endpointURL.scheme?.lowercased() == "https" else {
                    throw VenusFailure("venus_configuration", "视觉服务仅支持 HTTPS 模型接口，请在「设置 → 模型服务」改用 https:// 地址")
                }
                let defs = profile.modelDefinitions
                let preferredModelID = config.providerModelID?.trimmingCharacters(in: .whitespacesAndNewlines)
                let chosen: ProviderModelDefinition?
                if let preferredModelID, !preferredModelID.isEmpty {
                    chosen = defs.first { $0.id == preferredModelID && $0.imageInput }
                } else if let defaultDef = defs.first(where: { $0.id == profile.model && $0.imageInput }) {
                    chosen = defaultDef
                } else {
                    chosen = defs.first(where: { $0.imageInput })
                }
                guard let chosen else {
                    throw VenusFailure("venus_configuration", "所选模型未开启「图片」输入能力，请在「设置 → 模型服务」开启图片能力")
                }
                guard let apiKey = try? providerSettings.apiKey(for: profile.id), !apiKey.isEmpty else {
                    throw VenusFailure("venus_key", "所选模型服务尚未配置 API 密钥")
                }
                return ResolvedVisionTarget(
                    sourceMode: .modelProvider,
                    baseURL: endpointURL,
                    model: chosen.id,
                    apiKey: apiKey,
                    providerID: profile.id,
                    providerDisplayName: profile.displayName
                )
            }

            // Auto-follow default model provider first, then fall back to any
            // stored-key provider with an image-capable model.
            if let selected = snapshot.selected,
               let target = try resolveFromProfile(selected, preferredModelID: config.providerModelID) {
                return target
            }
            for profile in snapshot.profiles where profile.id != snapshot.selected?.id {
                if let target = try resolveFromProfile(profile, preferredModelID: nil) {
                    return target
                }
            }
            throw VenusFailure("venus_configuration", "未找到支持图片输入且已配置密钥的模型服务，请在「设置 → 模型服务」开启图片能力或配置独立视觉服务")
        }
    }

    public func hasUsableVisionTarget(
        providerSettings: PhoneModelProviderSettings = .shared
    ) -> Bool {
        let config = load()
        switch config.sourceMode {
        case .customService:
            return !config.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        case .modelProvider:
            return (try? resolvedVisionTarget(providerSettings: providerSettings)) != nil
        }
    }
}
