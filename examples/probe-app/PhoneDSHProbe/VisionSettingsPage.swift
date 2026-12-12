// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 模型服务 › UI 操作: the screenshot-reading model that
// plans phone UI actions (UI-Venus, Qwen, MiniCPM for OCR). The key is kept in
// the Keychain by `VenusSettings`.

import PhoneDSHVenus
import SwiftUI

struct UIOperationSettingsSections: View {
    /// Bumped by the page's ✓: save what is on screen.
    var saveTick = 0
    /// Bumped by the page's … › 测试连接.
    var testTick = 0
    @State private var baseURL = ""
    @State private var key = ""
    @State private var model = "ui-venus-2-9b"
    @State private var models: [String] = []
    @State private var status: String?
    @State private var busy = false
    @State private var task: Task<Void, Never>?

    var body: some View {
        Section {
            HomeFieldRow(title: NativeText("接口地址", "API URL")) {
                TextField("", text: $baseURL, prompt: Text("https://api.example.com/v1"))
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .accessibilityIdentifier("vision.baseURL")
            }
            HomeFieldRow(title: NativeText("密钥", "API key")) {
                SecureField("", text: $key, prompt: Text(NativeText("粘贴 API 密钥", "Paste API key")))
                    .textInputAutocapitalization(.never)
                    .accessibilityIdentifier("vision.key")
            }
            Picker(NativeText("模型", "Model"), selection: $model) {
                ForEach(models.isEmpty ? VisionModels.supported : models, id: \.self) { id in
                    Text(id + (VisionModels.isOCR(id) ? " · OCR" : "")).tag(id)
                }
            }
            .accessibilityIdentifier("vision.model")
        }
        .onAppear {
            let saved = VenusSettings.shared.load(); baseURL = saved.baseURL; model = saved.model
        }
        .onDisappear { task?.cancel() }
        .onChange(of: saveTick) { _, _ in _ = save() }
        .onChange(of: testTick) { _, _ in check() }
        noticeSection(testing: busy, notice: status, prefix: "vision")
    }

    @discardableResult
    private func save() -> Bool {
        do {
            try VenusSettings.shared.save(
                VenusConfiguration(baseURL: baseURL.trimmingCharacters(in: .whitespacesAndNewlines), model: model),
                key: key.isEmpty ? nil : key)
            key = ""
            status = NativeText("已保存", "Saved")
            DebugTelemetry.result("vision_settings", "save", ok: true,
                                  fields: ["model": model,
                                           "host": DebugTelemetry.text(URL(string: baseURL)?.host ?? "", maxChars: 80)])
            return true
        } catch {
            status = error.localizedDescription
            DebugTelemetry.result("vision_settings", "save", ok: false, error: error.localizedDescription)
            return false
        }
    }

    private func check() {
        guard save() else { return }
        busy = true
        let startedAt = Date()
        DebugTelemetry.action("vision_settings", "check", fields: ["model": model])
        task = Task {
            defer { busy = false }
            do {
                let found = try await VenusClient().models()
                models = found
                status = found.contains(model)
                    ? NativeText("连接正常，\(found.count) 个模型", "Connected, \(found.count) models")
                    : NativeText("服务里没有所选模型", "The service does not list the selected model")
                DebugTelemetry.result("vision_settings", "check", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      fields: ["models": found.count])
            } catch is CancellationError {
                DebugTelemetry.result("vision_settings", "check", ok: false, error: "cancelled")
            } catch {
                status = error.localizedDescription
                DebugTelemetry.result("vision_settings", "check", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription)
            }
        }
    }
}
