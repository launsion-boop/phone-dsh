// SPDX-License-Identifier: MIT
import SwiftUI
import PhoneDSHVenus

struct VisionSettingsPage: View {
    private enum VisionSelection: Hashable {
        case custom(String)
        case provider(providerID: String, modelID: String)
    }

    @State private var baseURL = ""
    @State private var key = ""
    @State private var customModel = "ui-venus-2-9b"
    @State private var selection: VisionSelection = .custom("ui-venus-2-9b")
    @State private var models: [String] = []
    @State private var providerCandidates: [ProviderVisionCandidate] = []
    @State private var status = ""
    @State private var busy = false
    @State private var task: Task<Void, Never>?

    private var isProviderSelection: Bool {
        if case .provider = selection { return true }
        return false
    }

    private var customModelOptions: [String] {
        var list = models.isEmpty ? VisionModels.supported : models
        if !customModel.isEmpty, !list.contains(customModel) {
            list.append(customModel)
        }
        return list
    }

    private var selectedProviderCandidate: ProviderVisionCandidate? {
        guard case .provider(let providerID, let modelID) = selection else { return nil }
        return providerCandidates.first { $0.providerID == providerID && $0.modelID == modelID }
    }

    var body: some View {
        Form {
            Section {
                if !isProviderSelection {
                    TextField("HTTPS OpenAI Base URL", text: $baseURL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("此服务的 API Key（留空保留）", text: $key)
                        .textInputAutocapitalization(.never)
                }
                Picker("视觉模型", selection: $selection) {
                    ForEach(customModelOptions, id: \.self) { id in
                        Text(id + (VisionModels.isOCR(id) ? " · OCR" : ""))
                            .tag(VisionSelection.custom(id))
                    }
                    ForEach(providerCandidates) { candidate in
                        Text(candidateLabel(candidate))
                            .tag(VisionSelection.provider(providerID: candidate.providerID, modelID: candidate.modelID))
                    }
                }
                .accessibilityIdentifier("vision.model")
                Button("保存") { save() }
                    .disabled(busy)
                    .accessibilityIdentifier("vision.save")
                Button(busy ? "正在检查…" : (isProviderSelection ? "检查服务连接" : "检查服务与模型列表")) { check() }
                    .disabled(busy)
                    .accessibilityIdentifier("vision.check")
            } header: {
                Text("视觉服务")
            } footer: {
                Text(sectionFooter)
            }
            if !status.isEmpty {
                Section("状态") {
                    Text(status)
                        .textSelection(.enabled)
                        .accessibilityIdentifier("vision.status")
                }
            }
            Section("使用") {
                Text("可复用「模型服务」中已开启图片输入的模型，或选择独立视觉模型完成屏幕分析与手机操作；MiniCPM 用于 OCR。")
                Text("每次观察只发送当前一张截图。动作执行前重新核对屏幕和目标，变化后重新观察。冷启动可能需要等待，最长 600 秒，不自动重复请求或操作。")
            }
        }
        .homeGroupedList()
        .navigationTitle("视觉模型")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { loadState() }
        .onChange(of: selection) { _, newValue in
            if case .custom(let id) = newValue {
                customModel = id
            }
        }
        .onDisappear { task?.cancel() }
    }

    private var sectionFooter: String {
        if let candidate = selectedProviderCandidate {
            if !candidate.hasAPIKey {
                return "将复用「模型服务」中的接口地址与密钥，但该服务尚未保存密钥，请先在「模型服务」中填写密钥。"
            }
            return "将直接复用「模型服务」中该服务的接口地址与密钥，无需单独填写。"
        }
        return "用于屏幕截图分析与操作规划；可直接选择下方已开启图片输入的模型服务，或填写独立视觉服务地址。密钥仅保存在 iPhone 钥匙串中。"
    }

    private func candidateLabel(_ candidate: ProviderVisionCandidate) -> String {
        let modelLabel = (candidate.modelDisplayName?.isEmpty == false) ? candidate.modelDisplayName! : candidate.modelID
        let providerName = candidate.providerDisplayName.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = providerName.isEmpty ? modelLabel : "\(providerName) · \(modelLabel)"
        return candidate.hasAPIKey ? base : "\(base)（未配密钥）"
    }

    private func loadState() {
        let saved = VenusSettings.shared.load()
        baseURL = saved.baseURL
        customModel = saved.model.isEmpty ? "ui-venus-2-9b" : saved.model
        providerCandidates = VenusSettings.shared.availableProviderVisionCandidates()

        switch saved.sourceMode {
        case .modelProvider:
            if let pid = saved.providerID,
               let match = providerCandidates.first(where: {
                   $0.providerID == pid && (saved.providerModelID == nil || $0.modelID == saved.providerModelID)
               }) {
                selection = .provider(providerID: match.providerID, modelID: match.modelID)
            } else if let resolved = try? VenusSettings.shared.resolvedVisionTarget(),
                      resolved.sourceMode == .modelProvider,
                      let pid = resolved.providerID,
                      providerCandidates.contains(where: { $0.providerID == pid && $0.modelID == resolved.model }) {
                selection = .provider(providerID: pid, modelID: resolved.model)
            } else if let first = providerCandidates.first {
                selection = .provider(providerID: first.providerID, modelID: first.modelID)
            } else {
                selection = .custom(customModel)
            }
        case .customService:
            selection = .custom(customModel)
        }
    }

    private func save() {
        do {
            switch selection {
            case .custom(let modelID):
                customModel = modelID
                try VenusSettings.shared.save(
                    VenusConfiguration(
                        baseURL: baseURL.trimmingCharacters(in: .whitespacesAndNewlines),
                        model: modelID,
                        sourceMode: .customService,
                        providerID: nil,
                        providerModelID: nil
                    ),
                    key: key.isEmpty ? nil : key
                )
                key = ""
                status = "已保存。新视觉请求立即使用所选模型。"
            case .provider(let providerID, let modelID):
                try VenusSettings.shared.save(
                    VenusConfiguration(
                        baseURL: baseURL.trimmingCharacters(in: .whitespacesAndNewlines),
                        model: customModel,
                        sourceMode: .modelProvider,
                        providerID: providerID,
                        providerModelID: modelID
                    ),
                    key: nil
                )
                let label = selectedProviderCandidate.map(candidateLabel) ?? modelID
                status = "已保存。新视觉请求立即复用「\(label)」。"
            }
        } catch {
            status = error.localizedDescription
        }
    }

    private func check() {
        save()
        guard status.hasPrefix("已保存") else { return }
        busy = true
        let currentSelection = selection
        task = Task {
            defer { busy = false }
            do {
                switch currentSelection {
                case .custom(let modelID):
                    let found = try await VenusClient().models()
                    guard found.contains(modelID) else {
                        status = "模型目录中没有所选模型，请重新选择。"
                        models = found
                        return
                    }
                    models = found
                    status = "服务已连接，\(found.count) 个可选模型。\n" + found.joined(separator: "\n")
                case .provider:
                    let client = VenusClient()
                    let target = try client.resolvedTarget()
                    _ = try await client.chat(
                        messages: [["role": "user", "content": "ping"]],
                        maxTokens: 16,
                        timeout: 20
                    )
                    let providerSuffix = target.providerDisplayName.flatMap { $0.isEmpty ? nil : "（\($0)）" } ?? ""
                    status = "服务已连接，将复用模型：\(target.model)\(providerSuffix)。"
                }
            } catch is CancellationError {
            } catch {
                status = error.localizedDescription
            }
        }
    }
}
