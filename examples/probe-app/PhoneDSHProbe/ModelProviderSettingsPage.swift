// SPDX-License-Identifier: MIT
// PHONE-ONLY: model-provider settings belong to the phone backend in v1
// (plan v2 §6.1); they are not a PC workspace setting.
// phone-dsh phone DSH — native model/API provider configuration.
//
// The profile list and every edit are backed by PhoneModelProviderSettings:
// non-secret fields live in one UserDefaults JSON document and each API key is
// written to the device Keychain only. No key is rendered, logged, or sent to
// the Worker; the Worker receives the non-secret PDSH_MODEL_PROVIDER_JSON
// projection through the host bridge.

import PhoneDSH
import SwiftUI
import UIKit

enum ProviderWording {
    static func effortTitle(_ raw: String) -> String {
        switch raw.lowercased() {
        case "off", "none", "minimal": return NativeText("关", "Off")
        case "low": return NativeText("低", "Low")
        case "medium", "mid": return NativeText("中", "Medium")
        case "high": return NativeText("高", "High")
        case "max", "maximum": return NativeText("最高", "Max")
        case "default", "auto": return NativeText("按模型默认", "Model default")
        default: return ""
        }
    }
}

private struct ProviderPreset: Identifiable {
    let id: String
    let title: String
    let displayName: String
    let baseURL: String
    let models: [String]

    var host: String? {
        URL(string: baseURL)?.host?.lowercased()
    }

    static let builtIn: [ProviderPreset] = [
        ProviderPreset(id: "deepseek", title: "DeepSeek", displayName: "DeepSeek",
                       baseURL: "https://api.deepseek.com/anthropic",
                       models: ["deepseek-flash", "deepseek-v4-pro"]),
    ]

    static let custom = ProviderPreset(
        id: "custom",
        title: NativeText("自定义", "Custom"),
        displayName: "",
        baseURL: "",
        models: []
    )
}

/// Custom model IDs accepted from the search field: 1...128 characters of
/// `[A-Za-z0-9._:/@+-]` (covers vendor/model, model:tag and Vertex `model@date`
/// IDs). Mirrors `ProviderModelIds.isValid` on Android.
enum ProviderModelID {
    static let maxLength = 128

    static func isValid(_ id: String) -> Bool {
        guard !id.isEmpty, id.count <= maxLength else { return false }
        return id.unicodeScalars.allSatisfy { scalar in
            switch scalar {
            case "a"..."z", "A"..."Z", "0"..."9", ".", "_", "-", ":", "/", "@", "+": return true
            default: return false
            }
        }
    }
}

private enum CapsuleSelection: Equatable {
    case preset(String)
    case savedCustom(String)
    case newCustom
}

struct ModelProviderSettingsPage: View {
    /// The tab to open on: 对话模型, 语音识别 or 语音合成.
    var initialKind: ModelServiceKind = .chat
    @State private var serviceKind: ModelServiceKind = .chat
    @State private var appliedInitialKind = false
    @State private var model = ChatModel.shared
    @State private var snapshot = ModelProviderSettingsSnapshot()
    @State private var selection: CapsuleSelection = .preset("deepseek")
    @State private var isNew = true
    @State private var draft = ProviderProfile(
        id: "",
        displayName: "DeepSeek",
        baseURL: "https://api.deepseek.com/anthropic",
        model: "deepseek-flash"
    )
    @State private var apiKey = ""
    @State private var removeStoredKey = false
    @State private var errorText: String?
    @State private var savedNotice: String?
    @State private var keyStatus: ModelProviderAPIKeyStatus = .missing
    @State private var testing = false
    @State private var testResult: String?
    @State private var modelDrafts: [ProviderModelDefinition] = []
    @State private var userEditedImageInput: Set<Int> = []
    @State private var fetchingModels = false
    @State private var catalogStatus: String?
    @State private var showConnectionAdvanced = false
    @State private var showModelSearch = false
    @State private var modelQuery = ""
    @State private var editingModelIndex: Int?
    @State private var confirmDelete = false
    @State private var pendingDeleteProfileID: String?
    @State private var hasLoadedInitial = false
    @FocusState private var modelSearchFocused: Bool
    /// The built-in Tono cloud profile authenticates with the Tono **account**, so
    /// its page shows an account card instead of a mandatory API-key field.
    @State private var tonoAccountState: TonoAccountState = .signedOut(notice: nil)
    @State private var tonoCredits = CloudCreditsCenter.shared

    private let settings = PhoneModelProviderSettings.shared

    private var hasStoredKey: Bool { keyStatus == .present }
    private var keyIsUnreadable: Bool { keyStatus == .unreadable }
    private var efforts: [String] { ["off", "low", "high", "max"] }

    /// tono-account.md §4: the built-in Tono cloud profile is authorized by the
    /// signed-in Tono account. Recognised by its seeded id or by either cloud
    /// origin, so a renamed copy of the same endpoint behaves the same way.
    private var isTonoCloudProfile: Bool {
        if draft.id == "tono-cloud" { return true }
        let trimmed = draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let host = URL(string: trimmed)?.host?.lowercased() else { return false }
        let cloudHosts = Set(TonoEnvironment.allCases.map { $0.cloudOrigin.host?.lowercased() ?? "" })
        return !host.isEmpty && cloudHosts.contains(host)
    }

    private var tonoAccountSignedIn: Bool {
        if case .signedIn = tonoAccountState { return true }
        return false
    }

    private var keyStatusText: String {
        switch keyStatus {
        case .present: return NativeText("此设备已保存密钥", "A key is saved on this device")
        case .missing: return NativeText("尚未保存密钥", "No key has been saved")
        case .unreadable: return NativeText("无法读取此设备的密钥", "The key on this device could not be read")
        }
    }

    private var keyStatusSymbol: String {
        switch keyStatus {
        case .present: return "key.fill"
        case .missing: return "key.slash"
        case .unreadable: return "exclamationmark.triangle.fill"
        }
    }

    private var keyStatusColor: Color {
        switch keyStatus {
        case .present: return HomeSpec.success
        case .missing: return NativeParityTokens.warning
        case .unreadable: return ChatPage.danger
        }
    }

    private var trimmedModelQuery: String {
        modelQuery.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var filteredModelDrafts: [ProviderModelDefinition] {
        let q = trimmedModelQuery.lowercased()
        guard !q.isEmpty else { return modelDrafts }
        return modelDrafts.filter {
            $0.id.lowercased().contains(q) || ($0.name?.lowercased().contains(q) ?? false)
        }
    }

    private var canAddCustomModelFromQuery: Bool {
        let q = trimmedModelQuery
        guard ProviderModelID.isValid(q) else { return false }
        return !modelDrafts.contains(where: { $0.id.caseInsensitiveCompare(q) == .orderedSame })
    }

    /// A typed query that is not a model ID (spaces, control characters, other
    /// symbols): the add row is replaced by the format hint.
    private var queryIsInvalidModelID: Bool {
        !trimmedModelQuery.isEmpty && !ProviderModelID.isValid(trimmedModelQuery)
    }

    /// Saved profiles that do not match the built-in DeepSeek preset slot.
    private var extraCustomProfiles: [ProviderProfile] {
        let matchedIDs = Set(ProviderPreset.builtIn.compactMap { matchedProfile(for: $0)?.id })
        return snapshot.profiles.filter { !matchedIDs.contains($0.id) }
    }

    private func matchedProfile(for preset: ProviderPreset) -> ProviderProfile? {
        snapshot.profiles.first { profile in
            let nameMatches = profile.displayName
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .caseInsensitiveCompare(preset.displayName) == .orderedSame
            guard nameMatches else { return false }
            let trimmedURL = profile.baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmedURL.isEmpty { return true }
            guard let presetHost = preset.host,
                  let profileHost = URL(string: trimmedURL)?.host?.lowercased() else {
                return false
            }
            return profileHost == presetHost
        }
    }

    private func isGloballyActiveModel(_ modelID: String) -> Bool {
        if isNew {
            return draft.model == modelID
        }
        return snapshot.selected?.id == draft.id
            && snapshot.selected?.model == modelID
            && draft.model == modelID
    }

    private func imageInputBinding(for index: Int) -> Binding<Bool> {
        Binding(
            get: { modelDrafts[index].imageInput },
            set: { newValue in
                userEditedImageInput.insert(index)
                modelDrafts[index].imageInput = newValue
            }
        )
    }

    var body: some View {
        chrome(Form {
            Section {
                Picker("", selection: $serviceKind) {
                    ForEach(ModelServiceKind.allCases) { Text($0.title).tag($0) }
                }
                .pickerStyle(.segmented)
                .accessibilityIdentifier("modelService.tabs")
            }
            .listRowInsets(EdgeInsets())
            .listRowBackground(Color.clear)

            switch serviceKind {
            case .asr: VoiceASRSettingsSections()
            case .tts: VoiceTTSSettingsSections()
            case .chat: chatSections
            }
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .onAppear {
            guard !appliedInitialKind else { return }
            appliedInitialKind = true
            serviceKind = initialKind
        })
    }

    @ViewBuilder private var chatSections: some View {
            providerCapsuleSection
            connectionSection
            modelsSection

            if !model.isStarted {
                Section {
                    Button(NativeText("启动本地引擎", "Start Local Engine")) {
                        Task { await model.start() }
                    }
                    .buttonStyle(HomePrimaryButtonStyle())
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            }

            if !isNew {
                Section {
                    Button(role: .destructive) {
                        pendingDeleteProfileID = nil
                        confirmDelete = true
                    } label: {
                        Text(NativeText("删除服务", "Delete Provider"))
                            .font(.system(size: 15, weight: .medium))
                            .frame(maxWidth: .infinity, alignment: .center)
                    }
                }
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            }
    }

    /// Everything the page chains after its `Form`.
    fileprivate func chrome<Content: View>(_ content: Content) -> some View {
        content
        .navigationTitle(NativeText("模型服务", "Model Providers"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                if serviceKind == .chat { Button { save() } label: {
                    Image(systemName: "checkmark")
                }
                .disabled(!canSave)
                .accessibilityLabel(NativeText("保存", "Save"))
                .accessibilityIdentifier("provider.save")
                }
            }
        }
        .phoneOwnedSettingsNotice()
        .task {
            for await value in await TonoAccountSession.shared.states() {
                tonoAccountState = value
                if case .signedIn = value { await tonoCredits.refresh() }
            }
        }
        .onAppear {
            tonoCredits.start()
            tonoAccountState = TonoAccountSession.shared.state
        }
        .sheet(isPresented: Binding(
            get: { editingModelIndex != nil },
            set: { if !$0 { editingModelIndex = nil } }
        )) {
            if let index = editingModelIndex, modelDrafts.indices.contains(index) {
                NavigationStack {
                    Form {
                        Section {
                            Toggle(NativeText("图片输入（识图）", "Image input (Vision)"),
                                   isOn: imageInputBinding(for: index))
                            Picker(NativeText("推理强度", "Reasoning effort"), selection: Binding(
                                get: { modelDrafts[index].reasoningEffort ?? "" },
                                set: { modelDrafts[index].reasoningEffort = $0.isEmpty ? nil : $0 }
                            )) {
                                Text(NativeText("默认", "Default")).tag("")
                                ForEach(efforts, id: \.self) { effort in
                                    Text(ProviderWording.effortTitle(effort)).tag(effort)
                                }
                            }
                        }
                        .listRowSeparator(.hidden)
                        .listSectionSeparator(.hidden)

                        if canDeleteModel(id: modelDrafts[index].id) {
                            Section {
                                Button(role: .destructive) {
                                    let targetID = modelDrafts[index].id
                                    editingModelIndex = nil
                                    removeModel(id: targetID)
                                } label: {
                                    Text(NativeText("删除此模型", "Delete Model"))
                                        .font(.system(size: 15, weight: .medium))
                                        .frame(maxWidth: .infinity, alignment: .center)
                                }
                            }
                            .listRowSeparator(.hidden)
                            .listSectionSeparator(.hidden)
                        }
                    }
                    .homeGroupedList()
                    .navigationTitle(modelDrafts[index].id)
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .confirmationAction) {
                            Button { editingModelIndex = nil } label: {
                                Image(systemName: "checkmark")
                            }
                            .accessibilityLabel(NativeText("完成", "Done"))
                        }
                    }
                }
                .presentationDetents([.medium])
                .homeSheetChrome()
            }
        }
        .confirmationDialog(NativeText("删除模型服务？", "Delete Model Provider?"),
                            isPresented: $confirmDelete) {
            Button(NativeText("删除", "Delete"), role: .destructive) {
                deleteCurrentProvider()
            }
            Button(NativeText("取消", "Cancel"), role: .cancel) {}
        } message: {
            Text(NativeText("会删掉这个服务的配置,以及存在这台手机上的密钥。", "This deletes the provider configuration and the key stored on this phone."))
        }
        .task {
            if !hasLoadedInitial {
                hasLoadedInitial = true
                loadInitialState()
            } else {
                refreshSnapshot()
            }
        }
        .onChange(of: model.isStarted) { _, _ in
            refreshSnapshot()
        }
        .trackDebugPage("model_provider_settings_page")
    }

    // MARK: - Sections

    private var providerCapsuleSection: some View {
        Section {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(ProviderPreset.builtIn) { preset in
                        let matched = matchedProfile(for: preset)
                        let active = selection == .preset(preset.id)
                        let isGlobalDefault = matched != nil && snapshot.selected?.id == matched?.id
                        providerCapsule(title: preset.title, active: active, isGlobalDefault: isGlobalDefault) {
                            selectBuiltInPreset(preset)
                        }
                    }

                    ForEach(extraCustomProfiles) { profile in
                        let active = selection == .savedCustom(profile.id)
                        let isGlobalDefault = snapshot.selected?.id == profile.id
                        let title = profile.displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            ? NativeText("自定义", "Custom")
                            : profile.displayName
                        providerCapsule(title: title, active: active, isGlobalDefault: isGlobalDefault) {
                            selectSavedCustom(profile)
                        }
                    }

                    Button {
                        selectNewCustom()
                    } label: {
                        let active = selection == .newCustom
                        Text(NativeText("+ 自定义", "+ Custom"))
                            .font(.system(size: 14, weight: active ? .semibold : .medium))
                            .foregroundStyle(active ? HomeSpec.primaryButtonInk : HomeSpec.textPrimary)
                            .lineLimit(1)
                            .padding(.horizontal, 14)
                            .frame(height: 32)
                            .background(active ? HomeSpec.primaryButton : HomeSpec.userBubble, in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
                .padding(.vertical, 2)
            }
            .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
            .listRowBackground(Color.clear)
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    private func providerCapsule(title: String, active: Bool, isGlobalDefault: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if isGlobalDefault {
                    Circle()
                        .fill(HomeSpec.success)
                        .frame(width: 6, height: 6)
                }
                Text(title)
                    .font(.system(size: 14, weight: active ? .semibold : .medium))
                    .foregroundStyle(active ? HomeSpec.primaryButtonInk : HomeSpec.textPrimary)
                    .lineLimit(1)
            }
            .padding(.horizontal, 14)
            .frame(height: 32)
            .background(active ? HomeSpec.primaryButton : HomeSpec.userBubble, in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private var connectionSection: some View {
        Section {
            HomeFieldRow(title: NativeText("名称", "Name")) {
                TextField("", text: $draft.displayName, prompt: Text("例如 DeepSeek"))
                    .textInputAutocapitalization(.words)
                    .accessibilityIdentifier("provider.name")
            }
            HomeFieldRow(title: NativeText("接口地址", "API URL")) {
                TextField("", text: $draft.baseURL, prompt: Text("https://api.deepseek.com/anthropic"))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)
                    .textContentType(.URL)
                    .accessibilityIdentifier("provider.api")
            }
            if isTonoCloudProfile {
                tonoAccountCard
                    .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
            } else {
                HomeFieldRow(title: NativeText("密钥", "API key")) {
                    apiKeyField
                }
            }
            DisclosureGroup(
                isTonoCloudProfile
                    ? NativeText("高级：使用自定义 API 密钥（可选）", "Advanced: custom API key (optional)")
                    : NativeText("连接与密钥", "Connection & key"),
                isExpanded: $showConnectionAdvanced
            ) {
                if isTonoCloudProfile {
                    apiKeyField
                    Text(NativeText(
                        "只有在使用企业内部网关时才需要填这里：留空时，请求会使用当前登录的 Tono 账号鉴权。",
                        "Only needed for an internal gateway: when empty, requests use the signed-in Tono account."
                    ))
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                }
                // A missing key is only alarming for a provider that needs one.
                if !isTonoCloudProfile || hasStoredKey || keyIsUnreadable || !apiKey.isEmpty {
                    Label(keyStatusText, systemImage: keyStatusSymbol)
                        .font(.system(size: 14))
                        .foregroundStyle(isTonoCloudProfile ? HomeSpec.textSecondary : keyStatusColor)
                }
                if hasStoredKey {
                    Toggle(NativeText("删除已保存的密钥", "Delete saved key"), isOn: $removeStoredKey)
                        .onChange(of: removeStoredKey) { _, remove in if remove { apiKey = "" } }
                }
                Button {
                    Task { await runConnectionTest() }
                } label: {
                    if testing {
                        HStack {
                            SettingsRowLabel(title: NativeText("正在测试…", "Testing…"), icon: "bolt.horizontal")
                            ProgressView().controlSize(.small)
                        }
                    } else {
                        SettingsRowLabel(title: NativeText("测试连接", "Test connection"), icon: "bolt.horizontal")
                    }
                }
                .disabled(!canSave || testing)
                if let testResult {
                    Text(testResult)
                        .font(.system(size: 13))
                        .foregroundStyle(testResult.hasPrefix(NativeText("连接正常", "Connected"))
                                         ? HomeSpec.textPlaceholder : ChatPage.danger)
                }
                if !isNew {
                    Button(role: .destructive) {
                        pendingDeleteProfileID = nil
                        confirmDelete = true
                    } label: {
                        Label(NativeText("删除此服务", "Delete Provider"), systemImage: "trash")
                            .font(.system(size: 15, weight: .medium))
                    }
                }
            }
        } header: {
            Text(NativeText("连接信息", "Connection"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
        .onChange(of: apiKey) { _, entered in
            if !entered.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { removeStoredKey = false }
        }
    }

    /// The API-key field, shared by a key-only provider and the optional
    /// enterprise override under the Tono account card.
    private var apiKeyField: some View {
        HStack(spacing: 6) {
            SecureField("", text: $apiKey, prompt: Text(hasStoredKey ? "已保存，输入以替换" : "粘贴或输入 API 密钥"))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .textContentType(.password)
                .accessibilityIdentifier("provider.key")
            Button {
                if let value = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty {
                    apiKey = value
                    removeStoredKey = false
                }
            } label: {
                Image(systemName: "doc.on.clipboard")
                    .font(.system(size: 16, weight: .regular))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .frame(width: 32, height: 32)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(NativeText("粘贴密钥", "Paste API key"))
        }
    }

    /// tono-account.md §4/§13.1: the built-in「Tono 云端」profile is authorized by
    /// the Tono account, so the page shows the account, not a key requirement. The
    /// red "no key saved" status belongs to providers that do need a key.
    private var tonoAccountCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Circle()
                    .fill(tonoAccountSignedIn ? HomeSpec.success : HomeSpec.textPlaceholder)
                    .frame(width: 8, height: 8)
                Text(tonoAccountSignedIn
                     ? "已自动使用 Tono 账号登录鉴权，无需填写密钥"
                     : "登录 Tono 账号后即可直接使用，无需填写密钥")
                    .font(.system(size: 13.5, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }

            if tonoAccountSignedIn {
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Text("可用积分")
                        .font(.system(size: 12))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Text(tonoCredits.wallet.map { TonoCreditPresentation.credits($0.availableMicroCredits) } ?? "—")
                        .font(.system(size: 15, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text("积分")
                        .font(.system(size: 11.5))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Spacer(minLength: 0)
                }
                if case .signedIn(let summary) = tonoAccountState, let hint = summary.phoneHint {
                    Text("当前账号：+86 •••• \(hint)")
                        .font(.system(size: 12))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                NavigationLink {
                    TonoAccountPage()
                } label: {
                    Text("查看 Tono 账号与积分明细")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                .accessibilityIdentifier("provider.tonoAccount.open")
            } else {
                Text("云端模型、语音和网页搜索按 Tono 账号的积分计费；登录后不需要在这里粘贴任何密钥。")
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                NavigationLink {
                    TonoAccountPage()
                } label: {
                    Text("去登录账号")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .frame(maxWidth: .infinity)
                        .frame(height: 38)
                        .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("provider.tonoAccount.signIn")
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 0.5)
        )
        .accessibilityIdentifier("provider.tonoAccount.card")
    }

    private var modelsSection: some View {
        Section {
            if modelDrafts.count > 5 || showModelSearch {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                    TextField(NativeText("搜索或输入模型 ID", "Search or enter model ID"), text: $modelQuery)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .focused($modelSearchFocused)
                        .submitLabel(.done)
                        .onSubmit {
                            if canAddCustomModelFromQuery {
                                addModel(trimmedModelQuery)
                            }
                        }
                    if !modelQuery.isEmpty {
                        Button { modelQuery = "" } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.system(size: 15))
                                .foregroundStyle(HomeSpec.textPlaceholder)
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(NativeText("清空搜索", "Clear search"))
                    }
                }
            }

            if canAddCustomModelFromQuery {
                Button {
                    addModel(trimmedModelQuery)
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "plus.circle.fill")
                            .foregroundStyle(HomeSpec.textPrimary)
                        Text(String(format: NativeText("添加自定义模型「%@」", "Add custom model “%@”"), trimmedModelQuery))
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)
                    }
                }
                .buttonStyle(.plain)
            } else if queryIsInvalidModelID {
                Text(NativeText("模型 ID 只能包含字母、数字和 . _ - : / @ +", "Model IDs may only contain letters, digits and . _ - : / @ +"))
                    .font(.system(size: 13))
                    .foregroundStyle(HomeSpec.textSecondary)
            }

            ForEach(filteredModelDrafts, id: \.id) { item in
                let isDefault = isGloballyActiveModel(item.id)
                HStack(spacing: 10) {
                    Button {
                        if let idx = modelDrafts.firstIndex(where: { $0.id == item.id }) {
                            editingModelIndex = idx
                        }
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.id)
                                .font(.system(size: 15, weight: isDefault ? .semibold : .regular))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .lineLimit(1)
                            let summary = modelCapabilitySummary(item)
                            if !summary.isEmpty {
                                Text(summary)
                                    .font(.system(size: 12))
                                    .foregroundStyle(HomeSpec.textPlaceholder)
                                    .lineLimit(1)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)

                    if isDefault {
                        HStack(spacing: 4) {
                            Image(systemName: "checkmark")
                                .font(.system(size: 11, weight: .semibold))
                            Text(NativeText("默认", "Default"))
                                .font(.system(size: 12, weight: .semibold))
                        }
                        .foregroundStyle(HomeSpec.textPrimary)
                        .padding(.horizontal, 10)
                        .frame(height: 26)
                        .background(HomeSpec.userBubble, in: Capsule())
                    } else {
                        Button {
                            setAsDefault(modelID: item.id)
                        } label: {
                            Text(NativeText("设为默认", "Set default"))
                                .font(.system(size: 12, weight: .medium))
                                .foregroundStyle(HomeSpec.textSecondary)
                                .padding(.horizontal, 10)
                                .frame(height: 26)
                                .background(HomeSpec.userBubble, in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }

                    Button {
                        if let idx = modelDrafts.firstIndex(where: { $0.id == item.id }) {
                            editingModelIndex = idx
                        }
                    } label: {
                        Image(systemName: "slider.horizontal.3")
                            .font(.system(size: 14, weight: .regular))
                            .foregroundStyle(HomeSpec.iconMuted)
                            .frame(width: 28, height: 28)
                            .contentShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(NativeText("模型能力设置", "Model capabilities"))
                }
                .padding(.vertical, 4)
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    if canDeleteModel(id: item.id) {
                        Button(role: .destructive) {
                            removeModel(id: item.id)
                        } label: {
                            Label(NativeText("删除", "Delete"), systemImage: "trash")
                        }
                    }
                }
            }
        } header: {
            HStack(spacing: 12) {
                Text(NativeText("模型", "Models"))
                Spacer()
                Button {
                    Task { await fetchModels() }
                } label: {
                    HStack(spacing: 4) {
                        if fetchingModels {
                            ProgressView().controlSize(.mini)
                        } else {
                            Image(systemName: "arrow.clockwise")
                                .font(.system(size: 12, weight: .medium))
                        }
                        Text(NativeText("拉取", "Fetch"))
                            .font(.system(size: 13, weight: .medium))
                    }
                    .foregroundStyle(HomeSpec.textSecondary)
                }
                .buttonStyle(.plain)
                .disabled(fetchingModels || testing || draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .accessibilityIdentifier("provider.fetch-models")

                Button {
                    showModelSearch = true
                    modelSearchFocused = true
                } label: {
                    HStack(spacing: 3) {
                        Image(systemName: "plus")
                            .font(.system(size: 12, weight: .semibold))
                        Text(NativeText("添加", "Add"))
                            .font(.system(size: 13, weight: .medium))
                    }
                    .foregroundStyle(HomeSpec.textPrimary)
                }
                .buttonStyle(.plain)
            }
            .textCase(nil)
        } footer: {
            // Save/error status sits in the models footer (Android: the footnote
            // under the models card), not in untitled sections of its own.
            VStack(alignment: .leading, spacing: 6) {
                if let catalogStatus { Text(catalogStatus) }
                if let savedNotice {
                    Label(savedNotice, systemImage: "checkmark.circle.fill")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.success)
                }
                if let errorText {
                    Label(errorText, systemImage: "exclamationmark.triangle")
                        .font(.system(size: 14))
                        .foregroundStyle(ChatPage.danger)
                }
            }
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    // MARK: - State Loading & Switching

    private func loadInitialState() {
        refreshSnapshot()
        if let selected = snapshot.selected {
            if let preset = ProviderPreset.builtIn.first(where: { matchedProfile(for: $0)?.id == selected.id }) {
                selection = .preset(preset.id)
            } else {
                selection = .savedCustom(selected.id)
            }
            loadSavedProfile(selected)
        } else if let first = snapshot.profiles.first {
            if let preset = ProviderPreset.builtIn.first(where: { matchedProfile(for: $0)?.id == first.id }) {
                selection = .preset(preset.id)
            } else {
                selection = .savedCustom(first.id)
            }
            loadSavedProfile(first)
        } else {
            selectBuiltInPreset(ProviderPreset.builtIn[0])
        }
    }

    private func refreshSnapshot() {
        defer { model.refreshModelProviderReadiness() }
        do {
            snapshot = try settings.load()
            errorText = nil
        } catch {
            snapshot = ModelProviderSettingsSnapshot()
            errorText = error.localizedDescription
        }
    }

    private func selectBuiltInPreset(_ preset: ProviderPreset) {
        selection = .preset(preset.id)
        if let existing = matchedProfile(for: preset) {
            loadSavedProfile(existing)
        } else {
            loadPresetDraft(preset)
        }
    }

    private func selectSavedCustom(_ profile: ProviderProfile) {
        selection = .savedCustom(profile.id)
        loadSavedProfile(profile)
    }

    private func selectNewCustom() {
        selection = .newCustom
        loadPresetDraft(ProviderPreset.custom)
    }

    private func loadSavedProfile(_ profile: ProviderProfile) {
        isNew = false
        draft = profile
        let defs = profile.modelDefinitions
        modelDrafts = defs
        userEditedImageInput = Set(defs.indices)
        apiKey = ""
        removeStoredKey = false
        testResult = nil
        catalogStatus = nil
        errorText = nil
        savedNotice = nil
        showModelSearch = false
        modelQuery = ""
        do {
            keyStatus = try settings.apiKeyStatus(for: profile.id)
        } catch {
            keyStatus = .unreadable
            errorText = String(format: NativeText("无法读取此设备的密钥：%@", "Could not read the key on this device: %@"), error.localizedDescription)
        }
    }

    private func loadPresetDraft(_ preset: ProviderPreset) {
        isNew = true
        let models = preset.models.map {
            ProviderModelDefinition(id: $0, imageInput: false)
        }
        draft = ProviderProfile(
            id: "",
            displayName: preset.displayName,
            baseURL: preset.baseURL,
            model: preset.models.first ?? ""
        )
        modelDrafts = models
        userEditedImageInput = []
        apiKey = ""
        removeStoredKey = false
        keyStatus = .missing
        testResult = nil
        catalogStatus = nil
        errorText = nil
        savedNotice = nil
        showModelSearch = preset.models.isEmpty
        modelQuery = ""
    }

    private func showTransientNotice(_ message: String) {
        savedNotice = message
        Task {
            try? await Task.sleep(for: .seconds(2))
            if savedNotice == message {
                savedNotice = nil
            }
        }
    }

    // MARK: - Model Operations

    private func setAsDefault(modelID: String) {
        DebugTelemetry.action("model_provider", "set_default_model",
                              fields: ["model_id": modelID])
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        draft.model = modelID
        guard !isNew else { return }
        do {
            var updated = draft
            updated.model = modelID
            updated.models = modelDrafts
            let saved = try settings.upsert(updated, apiKey: nil)
            try settings.select(id: saved.id)
            draft = saved
            refreshSnapshot()
            errorText = nil
            showTransientNotice(NativeText("已设为默认模型", "Set as default model"))
            Task { await ChatModel.shared.reloadModelProvider() }
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func modelCapabilitySummary(_ item: ProviderModelDefinition) -> String {
        var parts: [String] = []
        if item.imageInput { parts.append(NativeText("识图", "Vision")) }
        if let effort = item.reasoningEffort, !effort.isEmpty {
            let label = ProviderWording.effortTitle(effort)
            if !label.isEmpty { parts.append("\(NativeText("推理", "Effort")) \(label)") }
        }
        return parts.joined(separator: " · ")
    }

    private func addModel(_ modelID: String) {
        let def = ProviderModelDefinition(id: modelID, imageInput: false)
        modelDrafts.insert(def, at: 0)
        if draft.model.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            draft.model = modelID
        }
        modelQuery = ""
    }

    private func canDeleteModel(id: String) -> Bool {
        if modelDrafts.count > 1 { return true }
        guard modelDrafts.count == 1, selection == .preset("deepseek"),
              let deepSeek = ProviderPreset.builtIn.first else {
            return false
        }
        return !deepSeek.models.contains(where: { $0.caseInsensitiveCompare(id) == .orderedSame })
    }

    private func removeModel(id: String) {
        if modelDrafts.count > 1 {
            modelDrafts.removeAll { $0.id == id }
            if draft.model == id, let first = modelDrafts.first {
                draft.model = first.id
            }
        } else if canDeleteModel(id: id), let deepSeek = ProviderPreset.builtIn.first {
            modelDrafts = deepSeek.models.map {
                ProviderModelDefinition(id: $0, imageInput: false)
            }
            if let first = modelDrafts.first {
                draft.model = first.id
            }
        } else {
            return
        }
        guard !isNew else { return }
        do {
            var updated = draft
            updated.models = modelDrafts
            let saved = try settings.upsert(updated, apiKey: nil)
            draft = saved
            refreshSnapshot()
            errorText = nil
            showTransientNotice(NativeText("已删除模型", "Model deleted"))
            Task { await ChatModel.shared.reloadModelProvider() }
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func fetchModels() async {
        guard !fetchingModels else { return }
        fetchingModels = true
        catalogStatus = nil
        let startedAt = Date()
        let fetchFields: [String: Any] = [
            "provider_id": draft.id,
            "auth_mode": isTonoCloudProfile ? "tono_account" : "api_key",
            "host": DebugTelemetry.text(URL(string: draft.baseURL)?.host ?? "", maxChars: 80),
        ]
        DebugTelemetry.action("model_provider", "fetch_models", fields: fetchFields)
        defer {
            fetchingModels = false
            DebugTelemetry.result("model_provider", "fetch_models",
                                  ok: catalogStatus == nil,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: catalogStatus,
                                  fields: fetchFields.merging(["models": modelDrafts.count]) { _, new in new })
        }
        let base = draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let url = URL(string: base), url.scheme == "https", url.host != nil,
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil else {
            catalogStatus = "请输入有效的 HTTPS API 地址。"; return
        }
        guard let credential = await effectiveCredential() else {
            catalogStatus = isTonoCloudProfile
                ? "请先登录 Tono 账号，或在高级设置里填写自定义密钥。"
                : "请先填写 API 密钥。"
            return
        }
        let key = credential.value
        do {
            var request = URLRequest(url: url.appendingPathComponent("models"))
            request.timeoutInterval = 20
            request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            if url.path.lowercased().contains("anthropic") {
                request.setValue(key, forHTTPHeaderField: "x-api-key")
                request.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            }
            let session = URLSession(configuration: .ephemeral, delegate: ProviderCatalogRedirectPolicy(), delegateQueue: nil)
            defer { session.invalidateAndCancel() }
            var (data, response) = try await session.data(for: request)
            if (response as? HTTPURLResponse)?.statusCode == 404,
               url.path.lowercased().contains("anthropic"),
               var origin = URLComponents(url: url, resolvingAgainstBaseURL: false) {
                origin.path = "/models"
                if let catalogURL = origin.url {
                    request.url = catalogURL
                    (data, response) = try await session.data(for: request)
                }
            }
            guard let http = response as? HTTPURLResponse else { catalogStatus = "接口未返回有效响应。"; return }
            guard (200..<300).contains(http.statusCode) else {
                switch http.statusCode {
                case 401, 403: catalogStatus = "密钥未被接受，请检查密钥与 API 地址是否属于同一服务。"
                case 404, 405: catalogStatus = "此地址不支持获取模型，请检查 API 地址或在高级设置中手动添加。"
                case 429: catalogStatus = "请求过于频繁，请稍后再试。"
                default: catalogStatus = "获取模型失败（HTTP \(http.statusCode)），请稍后重试。"
                }
                return
            }
            guard data.count <= 2 * 1024 * 1024 else { catalogStatus = "模型列表过大，请手动添加。"; return }
            let envelope = try JSONDecoder().decode(ProviderCatalogResponse.self, from: data)
            var seen = Set<String>()
            let ids = envelope.data.map(\.id).filter { !$0.isEmpty && seen.insert($0).inserted }.sorted()
            guard !ids.isEmpty, ids.count <= 2000 else { catalogStatus = "服务未返回可用的模型列表。"; return }
            guard base == draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/")) else { return }
            let priorByID = Dictionary(modelDrafts.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
            var nextDrafts = ids.map { id in
                priorByID[id] ?? ProviderModelDefinition(id: id, imageInput: false)
            }
            let currentModel = draft.model.trimmingCharacters(in: .whitespacesAndNewlines)
            if !currentModel.isEmpty, !ids.contains(currentModel) {
                let kept = priorByID[currentModel] ?? ProviderModelDefinition(id: currentModel, imageInput: false)
                nextDrafts.insert(kept, at: 0)
            } else if currentModel.isEmpty {
                draft.model = ids[0]
            }
            modelDrafts = nextDrafts
            userEditedImageInput = Set(nextDrafts.indices.filter { priorByID[nextDrafts[$0].id] != nil })
            catalogStatus = "已获取 \(ids.count) 个模型"
        } catch {
            catalogStatus = "暂时无法获取模型，请检查网络与 API 地址，或手动添加。"
        }
    }

    // MARK: - Validation & Persistence

    private var effectiveModelsForSave: [ProviderModelDefinition] {
        var list = modelDrafts
        let q = trimmedModelQuery
        if ProviderModelID.isValid(q), !list.contains(where: { $0.id.caseInsensitiveCompare(q) == .orderedSame }) {
            list.insert(ProviderModelDefinition(id: q, imageInput: false), at: 0)
        }
        return list
    }

    private var modelValidationError: String? {
        let models = effectiveModelsForSave
        if models.isEmpty { return NativeText("至少添加一个模型", "Add at least one model") }
        let ids = models.map { $0.id.trimmingCharacters(in: .whitespacesAndNewlines) }
        if ids.contains(where: { $0.isEmpty }) { return NativeText("模型 ID 不能为空", "Model IDs cannot be empty") }
        if Set(ids).count != ids.count { return NativeText("模型 ID 不能重复", "Model IDs must be unique") }
        if models.contains(where: { !$0.textInput && !$0.imageInput }) {
            return NativeText("每个模型至少保留文本或图片一种输入类型", "Each model must support text or image input")
        }
        if models.contains(where: {
            ($0.contextWindow != nil && $0.contextWindow! <= 0)
                || ($0.maxTokens != nil && $0.maxTokens! <= 0)
        }) {
            return NativeText("上下文窗口和最大输出必须是正整数", "Context window and maximum output must be positive integers")
        }
        return nil
    }

    private var canSave: Bool {
        let hasModel = !draft.model.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            || !effectiveModelsForSave.isEmpty
        return !draft.displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && hasModel
            && modelValidationError == nil
    }

    private func save() {
        let startedAt = Date()
        DebugTelemetry.action("model_provider", "save", fields: [
            "provider_id": draft.id,
            "is_new": isNew,
            "models": draft.models?.count ?? 0,
        ])
        guard modelValidationError == nil else {
            errorText = modelValidationError
            DebugTelemetry.result("model_provider", "save", ok: false, error: "validation",
                                  fields: ["is_new": isNew])
            return
        }
        let resolvedModels = effectiveModelsForSave
        var candidate = draft
        candidate.id = candidate.id.trimmingCharacters(in: .whitespacesAndNewlines)
        if candidate.id.isEmpty { candidate.id = UUID().uuidString.lowercased() }
        candidate.displayName = candidate.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        candidate.baseURL = candidate.baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        candidate.model = candidate.model.trimmingCharacters(in: .whitespacesAndNewlines)
        candidate.models = resolvedModels.map { item in
            var copy = item
            copy.id = copy.id.trimmingCharacters(in: .whitespacesAndNewlines)
            return copy
        }
        if let models = candidate.models, !models.map(\.id).contains(candidate.model),
           let first = models.first { candidate.model = first.id }
        if isNew { candidate.credentialRef = "provider.\(candidate.id)" }

        let intent: ModelProviderSecretIntent = keyIsUnreadable
            ? PhoneModelProviderSettings.secretIntent(enteredKey: apiKey, deleteStoredKey: false)
            : PhoneModelProviderSettings.secretIntent(enteredKey: apiKey, deleteStoredKey: removeStoredKey)
        let replacement = intent.apiKeyArgument

        do {
            let wasNew = isNew
            let saved = wasNew
                ? try settings.create(candidate, apiKey: replacement)
                : try settings.upsert(candidate, apiKey: replacement)
            if wasNew || snapshot.selected == nil {
                try settings.select(id: saved.id)
            }
            refreshSnapshot()
            if let preset = ProviderPreset.builtIn.first(where: { matchedProfile(for: $0)?.id == saved.id }) {
                selection = .preset(preset.id)
            } else {
                selection = .savedCustom(saved.id)
            }
            loadSavedProfile(saved)
            showTransientNotice(NativeText("已保存", "Saved"))
            DebugTelemetry.result("model_provider", "save", ok: true,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  fields: ["provider_id": saved.id, "is_new": wasNew])
            Task { await ChatModel.shared.reloadModelProvider() }
        } catch {
            errorText = error.localizedDescription
            DebugTelemetry.result("model_provider", "save", ok: false,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  error: error.localizedDescription)
        }
    }

    private func deleteCurrentProvider() {
        let targetID: String
        if let explicit = pendingDeleteProfileID, !explicit.isEmpty {
            targetID = explicit
        } else {
            guard !isNew, !draft.id.isEmpty else { return }
            targetID = draft.id
        }
        pendingDeleteProfileID = nil
        do {
            try settings.remove(id: targetID)
            refreshSnapshot()
            if let selected = snapshot.selected {
                if let preset = ProviderPreset.builtIn.first(where: { matchedProfile(for: $0)?.id == selected.id }) {
                    selection = .preset(preset.id)
                } else {
                    selection = .savedCustom(selected.id)
                }
                loadSavedProfile(selected)
            } else {
                selectBuiltInPreset(ProviderPreset.builtIn[0])
            }
            showTransientNotice(NativeText("已删除服务", "Provider deleted"))
            Task { await ChatModel.shared.reloadModelProvider() }
        } catch {
            errorText = error.localizedDescription
        }
    }

    // MARK: - Credential

    /// The credential this profile actually uses.
    ///
    /// A typed or saved key wins. For the built-in Tono cloud profile with no key,
    /// the gateway injects the signed-in account's access token itself
    /// (`PhoneModelProviderSettings.modelCredential`), so the test and the model
    /// list must use that token rather than claim no key exists.
    private func effectiveCredential() async -> (value: String, isTonoAccount: Bool)? {
        let typed = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        if !typed.isEmpty { return (typed, false) }
        if let stored = try? settings.apiKey(for: draft.id), !stored.isEmpty {
            return (stored, false)
        }
        guard isTonoCloudProfile, TonoAccountSession.shared.signedIn,
              let token = try? await TonoAccountSession.shared.accessToken(),
              !token.isEmpty else { return nil }
        return (token, true)
    }

    // MARK: - Connection Test

    private func runConnectionTest() async {
        testing = true
        testResult = nil
        defer { testing = false }
        guard let credential = await effectiveCredential() else {
            testResult = isTonoCloudProfile
                ? NativeText("还没有登录 Tono 账号，也没有保存自定义密钥。",
                             "No Tono account is signed in and no custom key is saved.")
                : NativeText("还没有保存密钥。", "No API key has been saved.")
            return
        }
        let key = credential.value
        // A Tono account token is not an API key: say which one the cloud rejected.
        let credentialLabel = credential.isTonoAccount
            ? NativeText("Tono 账号登录", "the Tono account sign-in")
            : NativeText("密钥", "the key")
        var base = draft.baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if !base.contains("://") { base = "https://" + base }
        while base.hasSuffix("/") { base.removeLast() }
        guard !base.isEmpty else {
            testResult = NativeText("接口地址是空的。", "The service URL is empty.")
            return
        }
        let model = draft.model.trimmingCharacters(in: .whitespacesAndNewlines)
        let anthropic = base.lowercased().contains("/anthropic")
        let attempts: [ProviderProtocol] = anthropic ? [.anthropic, .openAI] : [.openAI, .anthropic]
        var lastFailure: String?
        for proto in attempts {
            switch await probe(proto, base: base, model: model, key: key) {
            case .success(let status, let path):
                testResult = credential.isTonoAccount
                    ? String(format: NativeText("连接正常（HTTP %d，%@，%@）。已使用 Tono 账号鉴权。",
                                                "Connected (HTTP %d, %@, %@). Authenticated with the Tono account."),
                             status, proto.title, path)
                    : String(format: NativeText("连接正常（HTTP %d，%@，%@）。密钥可用。", "Connected (HTTP %d, %@, %@). The key is valid."), status, proto.title, path)
                return
            case .authRejected(let status, _):
                testResult = credential.isTonoAccount
                    ? String(format: NativeText("Tono 账号登录被拒绝（HTTP %d，%@）。请在「Tono 账号」重新登录。",
                                                "The Tono account sign-in was rejected (HTTP %d, %@). Sign in again in Tono Account."),
                             status, proto.title)
                    : String(format: NativeText("密钥被拒绝（HTTP %d，%@）。确认密钥与“%@”属于同一个平台。", "The key was rejected (HTTP %d, %@). Make sure the key and “%@” belong to the same platform."), status, proto.title, draft.baseURL)
                return
            case .rateLimited(let status, _):
                testResult = String(format: NativeText("请求太频繁（HTTP %d），%@本身是有效的。", "Too many requests (HTTP %d). %@ is valid."), status, credentialLabel)
                return
            case .notFound:
                lastFailure = String(format: NativeText("%@ 路径不存在（HTTP 404）", "%@ path not found (HTTP 404)"), proto.title)
            case .other(let status, let body, _):
                lastFailure = String(format: NativeText("HTTP %d：%@", "HTTP %d: %@"), status, body)
            case .unreachable(let message):
                testResult = String(format: NativeText("连不上：%@", "Connection failed: %@"), message)
                return
            }
        }
        testResult = String(format: NativeText("测试失败：%@。检查接口地址与模型名“%@”。", "Test failed: %@. Check the service URL and model name “%@”."), lastFailure ?? NativeText("没有可用协议", "No protocol available"), model)
    }

    private enum ProviderProtocol {
        case anthropic
        case openAI

        var title: String { self == .anthropic ? "Anthropic Messages" : NativeText("OpenAI 兼容", "OpenAI-compatible") }
    }

    private enum ProbeOutcome {
        case success(Int, String)
        case authRejected(Int, String)
        case rateLimited(Int, String)
        case notFound
        case other(Int, String, String)
        case unreachable(String)
    }

    private func probe(_ proto: ProviderProtocol, base: String, model: String, key: String) async -> ProbeOutcome {
        let path: String
        switch proto {
        case .anthropic:
            let root = base.hasSuffix("/v1") ? base : base + "/v1"
            path = root + "/messages"
        case .openAI:
            path = base + "/chat/completions"
        }
        guard let url = URL(string: path) else { return .unreachable(NativeText("接口地址填得不对", "Invalid service URL")) }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 20
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        switch proto {
        case .anthropic:
            request.setValue(key, forHTTPHeaderField: "x-api-key")
            request.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            request.httpBody = try? JSONSerialization.data(withJSONObject: [
                "model": model,
                "max_tokens": 1,
                "messages": [["role": "user", "content": "ping"]],
            ])
        case .openAI:
            request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            request.httpBody = try? JSONSerialization.data(withJSONObject: [
                "model": model,
                "messages": [["role": "user", "content": "ping"]],
                "max_tokens": 1,
                "stream": false,
            ])
        }
        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            let body = String(data: data.prefix(400), encoding: .utf8) ?? ""
            switch status {
            case 200...299: return .success(status, path)
            case 401: return .authRejected(status, body)
            case 403: return .authRejected(status, body)
            case 404: return .notFound
            case 429: return .rateLimited(status, body)
            default: return .other(status, body, path)
            }
        } catch {
            return .unreachable(error.localizedDescription)
        }
    }
}

/// Compatibility shim for legacy preview/snapshot call sites (`NativeShell.swift`).
struct ModelProviderEditorPage: View {
    init(profile: ProviderProfile,
         isNew: Bool,
         onSaved: @escaping (ProviderProfile) -> Void,
         onDeleted: (() -> Void)? = nil) {}

    var body: some View {
        ModelProviderSettingsPage()
        .trackDebugPage("model_provider_editor_page")
    }
}

private struct ProviderCatalogResponse: Decodable {
    struct Model: Decodable { let id: String }
    let data: [Model]
}

/// Never forward a provider credential to a redirect target.
private final class ProviderCatalogRedirectPolicy: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
