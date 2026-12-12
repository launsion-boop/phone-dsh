// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the 语音识别 and 语音合成 tabs of 模型服务: the user's own
// keys for speech recognition (ASR) and speech synthesis (TTS), next to the chat
// model keys, so every key lives on one page.
//
// ASR: the OpenAI-compatible transcription service (Whisper / SeedASR) that
// meeting transcription uses (`MeetingASRSettings`, Keychain). Live voice turns
// still recognise through Tono cloud: their stream is Opus frames, which an
// OpenAI-compatible endpoint does not accept.
// TTS: Tono cloud (default) or an OpenAI-compatible `/audio/speech` endpoint.
// Voice replies go through `VoiceTTSRouter`, which turns the custom endpoint's
// 24 kHz PCM into the 16 kHz s16le the players expect (spec/v1/cloud-voice.md §3).

import Foundation
import PhoneDSH
import Security
import SwiftUI

/// The three tabs of 模型服务.
enum ModelServiceKind: String, CaseIterable, Identifiable {
    case chat, asr, tts
    var id: String { rawValue }
    var title: String {
        switch self {
        case .chat: NativeText("对话模型", "Chat model")
        case .asr: NativeText("语音识别", "Speech recognition")
        case .tts: NativeText("语音合成", "Speech synthesis")
        }
    }
}

// MARK: - TTS settings

struct VoiceTTSSettings: Equatable {
    enum Provider: String, CaseIterable, Identifiable {
        case tono, openAICompatible
        var id: String { rawValue }
        var title: String {
            switch self {
            case .tono: NativeText("Tono 云端（按积分）", "Tono cloud (credits)")
            case .openAICompatible: NativeText("自己的服务（OpenAI 兼容）", "Your own (OpenAI-compatible)")
            }
        }
    }

    var provider: Provider
    var baseURLString: String
    var model: String
    var voice: String
    var hasStoredAPIKey: Bool

    static let defaultBaseURL = "https://api.openai.com/v1"
    static let defaultModel = "gpt-4o-mini-tts"
    static let defaultVoice = "alloy"
    private static let providerKey = "pdsh.voice.tts.provider"
    private static let baseURLKey = "pdsh.voice.tts.baseURL"
    private static let modelKey = "pdsh.voice.tts.model"
    private static let voiceKey = "pdsh.voice.tts.voice"
    private static let keychainService = "dev.phone-dsh.voice-tts"
    private static let keychainAccount = "api-key"

    static func load() -> VoiceTTSSettings {
        let d = UserDefaults.standard
        return VoiceTTSSettings(
            provider: Provider(rawValue: d.string(forKey: providerKey) ?? "") ?? .tono,
            baseURLString: d.string(forKey: baseURLKey) ?? defaultBaseURL,
            model: d.string(forKey: modelKey) ?? defaultModel,
            voice: d.string(forKey: voiceKey) ?? defaultVoice,
            hasStoredAPIKey: loadAPIKey() != nil
        )
    }

    /// Saves everything; `apiKey == nil` keeps the stored key, `clearAPIKey` deletes it.
    static func save(_ value: VoiceTTSSettings, apiKey: String?, clearAPIKey: Bool) {
        let d = UserDefaults.standard
        d.set(value.provider.rawValue, forKey: providerKey)
        d.set(trim(value.baseURLString, or: defaultBaseURL), forKey: baseURLKey)
        d.set(trim(value.model, or: defaultModel), forKey: modelKey)
        d.set(trim(value.voice, or: defaultVoice), forKey: voiceKey)
        if clearAPIKey {
            VoiceKeychain.delete(service: keychainService, account: keychainAccount)
        } else if let apiKey, !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            VoiceKeychain.store(apiKey.trimmingCharacters(in: .whitespacesAndNewlines),
                                service: keychainService, account: keychainAccount)
        }
    }

    static func loadAPIKey() -> String? {
        VoiceKeychain.load(service: keychainService, account: keychainAccount)
    }

    /// The custom endpoint, when chosen and complete.
    var customSpeechURL: URL? {
        guard provider == .openAICompatible,
              var base = URL(string: baseURLString.trimmingCharacters(in: .whitespacesAndNewlines)),
              base.host != nil else { return nil }
        if base.path.hasSuffix("/") { base.deleteLastPathComponent() }
        return base.appendingPathComponent("audio/speech")
    }

    private static func trim(_ value: String, or fallback: String) -> String {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? fallback : trimmed
    }
}

enum VoiceKeychain {
    static func load(service: String, account: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        let value = String(decoding: data, as: UTF8.self)
        return value.isEmpty ? nil : value
    }

    static func store(_ value: String, service: String, account: String) {
        delete(service: service, account: account)
        let attrs: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: Data(value.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(attrs as CFDictionary, nil)
    }

    static func delete(service: String, account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

// MARK: - TTS routing

/// Voice replies ask this instead of `CloudTTSClient`: the user's own endpoint
/// when one is set, Tono cloud otherwise. Both yield 16 kHz mono s16le chunks.
struct VoiceTTSRouter: Sendable {
    var cloud = CloudTTSClient()

    func stream(_ text: String, credential: String) -> AsyncThrowingStream<Data, Error> {
        let settings = VoiceTTSSettings.load()
        guard let url = settings.customSpeechURL, let key = VoiceTTSSettings.loadAPIKey() else {
            return cloud.stream(text, credential: credential)
        }
        return Self.customStream(text, url: url, key: key, model: settings.model, voice: settings.voice)
    }

    /// OpenAI-compatible `/audio/speech` with `response_format: pcm` (24 kHz s16le),
    /// resampled to 16 kHz as it streams.
    static func customStream(_ text: String, url: URL, key: String, model: String,
                             voice: String) -> AsyncThrowingStream<Data, Error> {
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 30
        request.httpBody = try? JSONSerialization.data(withJSONObject: [
            "model": model, "input": text, "voice": voice, "response_format": "pcm",
        ])
        return AsyncThrowingStream { continuation in
            let work = Task {
                do {
                    let (bytes, response) = try await URLSession.shared.bytes(for: request)
                    let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                    guard status == 200 else { throw VoiceServiceError.http(status) }
                    var resampler = PCMResampler24kTo16k()
                    var buffer = Data()
                    buffer.reserveCapacity(4_800)
                    for try await byte in bytes {
                        buffer.append(byte)
                        if buffer.count >= 4_800 {   // 100 ms at 24 kHz
                            continuation.yield(resampler.push(buffer))
                            buffer.removeAll(keepingCapacity: true)
                        }
                    }
                    if !buffer.isEmpty { continuation.yield(resampler.push(buffer)) }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in work.cancel() }
        }
    }
}

enum VoiceServiceError: Error, LocalizedError {
    case http(Int)
    var errorDescription: String? {
        switch self {
        case .http(let status): NativeText("服务返回 \(status)", "The service answered \(status)")
        }
    }
}

/// 24 kHz → 16 kHz mono s16le by linear interpolation, carrying the odd byte and
/// the fractional read position across chunks so chunk boundaries never click.
struct PCMResampler24kTo16k {
    private var carryByte: UInt8?
    private var previous: Int16 = 0
    private var position: Double = 0   // in input samples, relative to `previous`

    mutating func push(_ chunk: Data) -> Data {
        var bytes = [UInt8](chunk)
        if let carry = carryByte { bytes.insert(carry, at: 0); carryByte = nil }
        if bytes.count % 2 == 1 { carryByte = bytes.removeLast() }
        var input: [Int16] = [previous]
        input.reserveCapacity(bytes.count / 2 + 1)
        var index = 0
        while index + 1 < bytes.count {
            input.append(Int16(bitPattern: UInt16(bytes[index]) | UInt16(bytes[index + 1]) << 8))
            index += 2
        }
        var output = Data()
        while position + 1 < Double(input.count) {
            let base = Int(position)
            let fraction = position - Double(base)
            let a = Double(input[base]), b = Double(input[base + 1])
            let sample = Int16(clamping: Int((a + (b - a) * fraction).rounded()))
            output.append(UInt8(truncatingIfNeeded: sample))
            output.append(UInt8(truncatingIfNeeded: sample >> 8))
            position += 1.5
        }
        position -= Double(input.count - 1)
        previous = input.last ?? previous
        return output
    }
}

// MARK: - Tabs

/// 语音识别: the transcription service meeting recording uses.
struct VoiceASRSettingsSections: View {
    @State private var baseURL = ""
    @State private var model = "whisper-1"
    @State private var language = "zh"
    @State private var apiKey = ""
    @State private var hasKey = false
    @State private var clearKey = false
    @State private var notice: String?
    @State private var testing = false

    var body: some View {
        Section {
            HomeFieldRow(title: NativeText("接口地址", "API URL")) {
                TextField("", text: $baseURL, prompt: Text("https://api.openai.com/v1"))
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .accessibilityIdentifier("voice.asr.baseURL")
            }
            HomeFieldRow(title: NativeText("模型", "Model")) {
                TextField("", text: $model, prompt: Text("whisper-1"))
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
            }
            HomeFieldRow(title: NativeText("语言", "Language")) {
                TextField("", text: $language, prompt: Text("zh"))
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
            }
            HomeFieldRow(title: NativeText("密钥", "API key")) {
                SecureField("", text: $apiKey, prompt: Text(hasKey
                    ? NativeText("已保存（留空保持不变）", "Saved (leave empty to keep)")
                    : NativeText("粘贴 API 密钥", "Paste API key")))
                    .accessibilityIdentifier("voice.asr.key")
            }
            if hasKey {
                Toggle(NativeText("删除已保存的密钥", "Delete saved key"), isOn: $clearKey)
            }
        } header: {
            Text(NativeText("自己的识别服务（OpenAI 兼容 / Whisper / SeedASR）", "Your own recognition (OpenAI-compatible)"))
        } footer: {
            Text(NativeText(
                "会议录音转写使用这里的服务。实时语音对话目前仍由 Tono 云端识别（按积分）。密钥只保存在这台手机的钥匙串里。",
                "Meeting transcription uses this service. Live voice turns still recognise through Tono cloud (credits). The key stays in this phone's Keychain."))
        }
        actionSection(save: save, test: test, testing: testing, notice: notice, prefix: "voice.asr")
            .onAppear(perform: load)
    }

    private func load() {
        let s = MeetingASRSettings.load()
        baseURL = s.baseURLString; model = s.model; language = s.language; hasKey = s.hasStoredAPIKey
    }

    private func save() {
        MeetingASRSettings.save(baseURLString: baseURL, model: model, language: language,
                                apiKey: apiKey.isEmpty ? nil : apiKey, clearAPIKey: clearKey)
        apiKey = ""; clearKey = false; load()
        notice = NativeText("已保存", "Saved")
    }

    private func test() {
        let key = apiKey.isEmpty ? (MeetingASRSettings.loadAPIKey() ?? "") : apiKey
        Task { notice = await VoiceServiceProbe.models(baseURL: baseURL, key: key, testing: $testing) }
    }
}

/// 语音合成: Tono cloud or the user's OpenAI-compatible endpoint.
struct VoiceTTSSettingsSections: View {
    @State private var settings = VoiceTTSSettings.load()
    @State private var apiKey = ""
    @State private var clearKey = false
    @State private var notice: String?
    @State private var testing = false

    var body: some View {
        Section {
            Picker(NativeText("服务", "Service"), selection: $settings.provider) {
                ForEach(VoiceTTSSettings.Provider.allCases) { Text($0.title).tag($0) }
            }
            .accessibilityIdentifier("voice.tts.provider")
        } footer: {
            Text(settings.provider == .tono
                 ? NativeText("语音回复使用 Tono 云端合成，按账号积分计费。", "Voice replies use Tono cloud synthesis, billed to your credits.")
                 : NativeText("语音回复改用你自己的服务；没有填好地址和密钥时仍回到 Tono 云端。", "Voice replies use your own service; without a URL and key they fall back to Tono cloud."))
        }
        if settings.provider == .openAICompatible {
            Section {
                HomeFieldRow(title: NativeText("接口地址", "API URL")) {
                    TextField("", text: $settings.baseURLString, prompt: Text(VoiceTTSSettings.defaultBaseURL))
                        .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("voice.tts.baseURL")
                }
                HomeFieldRow(title: NativeText("模型", "Model")) {
                    TextField("", text: $settings.model, prompt: Text(VoiceTTSSettings.defaultModel))
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                HomeFieldRow(title: NativeText("音色", "Voice")) {
                    TextField("", text: $settings.voice, prompt: Text(VoiceTTSSettings.defaultVoice))
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                HomeFieldRow(title: NativeText("密钥", "API key")) {
                    SecureField("", text: $apiKey, prompt: Text(settings.hasStoredAPIKey
                        ? NativeText("已保存（留空保持不变）", "Saved (leave empty to keep)")
                        : NativeText("粘贴 API 密钥", "Paste API key")))
                        .accessibilityIdentifier("voice.tts.key")
                }
                if settings.hasStoredAPIKey {
                    Toggle(NativeText("删除已保存的密钥", "Delete saved key"), isOn: $clearKey)
                }
            } header: {
                Text(NativeText("自己的合成服务（OpenAI 兼容）", "Your own synthesis (OpenAI-compatible)"))
            } footer: {
                Text(NativeText("需要支持 response_format: pcm 的 /audio/speech 接口。密钥只保存在这台手机的钥匙串里。",
                                "Needs an /audio/speech endpoint that supports response_format: pcm. The key stays in this phone's Keychain."))
            }
        }
        actionSection(save: save, test: test, testing: testing, notice: notice, prefix: "voice.tts",
                      canTest: settings.provider == .openAICompatible)
    }

    private func save() {
        VoiceTTSSettings.save(settings, apiKey: apiKey.isEmpty ? nil : apiKey, clearAPIKey: clearKey)
        apiKey = ""; clearKey = false
        settings = VoiceTTSSettings.load()
        notice = NativeText("已保存", "Saved")
    }

    private func test() {
        let key = apiKey.isEmpty ? (VoiceTTSSettings.loadAPIKey() ?? "") : apiKey
        var probe = settings; probe.provider = .openAICompatible
        guard let url = probe.customSpeechURL else {
            notice = NativeText("接口地址无效", "The API URL is not valid"); return
        }
        testing = true
        Task {
            defer { testing = false }
            var bytes = 0
            do {
                for try await chunk in VoiceTTSRouter.customStream("你好", url: url, key: key,
                                                                    model: settings.model, voice: settings.voice) {
                    bytes += chunk.count
                }
                notice = bytes > 0 ? NativeText("连接正常，收到 \(bytes) 字节音频", "Connected: \(bytes) bytes of audio")
                                   : NativeText("连接成功但没有音频", "Connected, but no audio came back")
            } catch {
                notice = NativeText("连接失败：", "Failed: ") + error.localizedDescription
            }
        }
    }
}

@ViewBuilder
private func actionSection(save: @escaping () -> Void, test: @escaping () -> Void, testing: Bool,
                           notice: String?, prefix: String, canTest: Bool = true) -> some View {
    Section {
        Button(action: save) {
            Text(NativeText("保存", "Save")).frame(maxWidth: .infinity)
        }
        .buttonStyle(HomePrimaryButtonStyle())
        .listRowInsets(EdgeInsets())
        .listRowBackground(Color.clear)
        .accessibilityIdentifier("\(prefix).save")
        if canTest {
            Button(action: test) {
                SettingsRowLabel(title: testing ? NativeText("正在测试…", "Testing…") : NativeText("测试连接", "Test connection"),
                                 icon: "bolt.horizontal")
            }
            .disabled(testing)
            .accessibilityIdentifier("\(prefix).test")
        }
        if let notice {
            Text(notice)
                .font(.system(size: 13))
                .foregroundStyle(HomeSpec.textSecondary)
                .accessibilityIdentifier("\(prefix).notice")
        }
    }
    .listRowSeparator(.hidden)
}

enum VoiceServiceProbe {
    /// `GET {base}/models` with the key: 200 means the URL and key work.
    @MainActor
    static func models(baseURL: String, key: String, testing: Binding<Bool>) async -> String {
        guard var base = URL(string: baseURL.trimmingCharacters(in: .whitespacesAndNewlines)), base.host != nil else {
            return NativeText("接口地址无效", "The API URL is not valid")
        }
        if base.path.hasSuffix("/") { base.deleteLastPathComponent() }
        var request = URLRequest(url: base.appendingPathComponent("models"))
        if !key.isEmpty { request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
        request.timeoutInterval = 15
        testing.wrappedValue = true
        defer { testing.wrappedValue = false }
        do {
            let (_, response) = try await URLSession.shared.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            return status == 200 ? NativeText("连接正常", "Connected")
                                 : NativeText("服务返回 \(status)", "The service answered \(status)")
        } catch {
            return NativeText("连接失败：", "Failed: ") + error.localizedDescription
        }
    }
}
