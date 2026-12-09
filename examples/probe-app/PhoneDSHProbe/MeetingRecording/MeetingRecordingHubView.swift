// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Meeting Recording & Summary Hub UI (iFlytek Tingjian v7
// monochrome editorial design): date-grouped home list with quote previews,
// full-screen editorial live recording & transcription sheet, ASR settings,
// and composer-docked live voice caption strip.

import PhoneDSHBLE
import SwiftUI

private enum MeetingListFilter: String, CaseIterable, Identifiable {
    case all = "全部"
    case summarized = "已出纪要"
    case marked = "含重点"

    var id: String { rawValue }
}

private struct MeetingDateGroup: Identifiable {
    let id: String
    let title: String
    let items: [MeetingRecordItem]
}

private func meetingTranscriptionHost(from rawURL: String) -> String? {
    let trimmed = rawURL.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return nil }
    let normalized = trimmed.contains("://") ? trimmed : "https://\(trimmed)"
    guard let host = URL(string: normalized)?.host, !host.isEmpty else { return nil }
    return host
}

private func meetingAudioPrivacyDisclosure(for rawURL: String) -> String {
    if let host = meetingTranscriptionHost(from: rawURL) {
        return NativeText(
            "录音音频将发送至 \(host) 进行转写",
            "Audio is sent to \(host) for transcription"
        )
    }
    return NativeText(
        "配置接口地址后，录音音频将发送至所填服务器进行转写",
        "Once configured, audio is sent to your specified server for transcription"
    )
}

struct MeetingRecordingHubView: View {
    @State private var store = MeetingRecordingStore.shared
    @State private var bleStore = BLEDeviceStore.shared
    @State private var attachingCtrl = false
    @State private var showASRSettings = false
    @State private var showAudioSourcePicker = false
    @State private var showLiveRecorder = false
    @State private var confirmStopFromHub = false
    @State private var selectedFilter: MeetingListFilter = .all
    @State private var showSearchField = false
    @State private var searchQuery = ""
    @State private var draftASRBaseURL = ""
    @State private var draftASRModel = "whisper-1"
    @State private var draftASRLanguage = "zh"
    @State private var draftASRAPIKey = ""
    @State private var clearStoredASRKey = false

    private var filteredMeetings: [MeetingRecordItem] {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return store.meetings.filter { item in
            switch selectedFilter {
            case .all: break
            case .summarized:
                guard item.hasSummary || item.session.state == .summarized else { return false }
            case .marked:
                guard !item.session.marks.isEmpty else { return false }
            }
            if q.isEmpty { return true }
            return item.session.title.lowercased().contains(q)
                || (item.summaryPreview?.lowercased().contains(q) ?? false)
        }
    }

    private var groupedMeetings: [MeetingDateGroup] {
        let calendar = Calendar.current
        let today = calendar.startOfDay(for: Date())
        let yesterday = calendar.date(byAdding: .day, value: -1, to: today)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = "M月d日 EEE"

        var buckets: [(key: String, title: String, items: [MeetingRecordItem])] = []
        var indexByKey: [String: Int] = [:]

        for item in filteredMeetings {
            let date = item.startedDate ?? Date()
            let dayStart = calendar.startOfDay(for: date)
            let dayText = formatter.string(from: date)
            let key: String
            let title: String
            if calendar.isDate(dayStart, inSameDayAs: today) {
                key = "today"
                title = "今天 \(dayText)"
            } else if let yesterday, calendar.isDate(dayStart, inSameDayAs: yesterday) {
                key = "yesterday"
                title = "昨天 \(dayText)"
            } else {
                key = "\(Int(dayStart.timeIntervalSince1970))"
                title = dayText
            }
            if let idx = indexByKey[key] {
                buckets[idx].items.append(item)
            } else {
                indexByKey[key] = buckets.count
                buckets.append((key: key, title: title, items: [item]))
            }
        }
        return buckets.map { MeetingDateGroup(id: $0.key, title: $0.title, items: $0.items) }
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            HomeSpec.page.ignoresSafeArea()

            VStack(spacing: 0) {
                topStatusStrip
                whiteLibrarySheet
            }

            bottomFloatingRecordDock
        }
        .navigationTitle("会议录音")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    openASRSettings()
                } label: {
                    Image(systemName: "gearshape")
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                .accessibilityLabel(NativeText("转写设置", "Transcription settings"))
                .accessibilityIdentifier("meeting.asrSettings")
            }
        }
        .alert(NativeText("结束本次录音？", "Stop recording?"), isPresented: $confirmStopFromHub) {
            Button(NativeText("结束并生成纪要", "Stop and summarize"), role: .destructive) {
                store.stopRecording()
            }
            Button(NativeText("继续录音", "Keep recording"), role: .cancel) {}
        } message: {
            Text(NativeText("音频已实时落盘，结束后将自动转写并生成结构化纪要。", "Audio is saved incrementally and will be transcribed and summarized after stopping."))
        }
        .onAppear {
            store.reloadASRSettings()
            store.refreshMeetings()
            store.refreshAudioSources()
            attachConnectedBoardIfNeeded()
        }
        .task {
            while !Task.isCancelled {
                if !store.isBoardConnected {
                    attachConnectedBoardIfNeeded()
                } else {
                    attachingCtrl = false
                }
                try? await Task.sleep(for: .seconds(2))
            }
        }
        .fullScreenCover(isPresented: $showLiveRecorder) {
            LiveMeetingRecordingSheet(
                store: store,
                onOpenASRSettings: {
                    showLiveRecorder = false
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                        openASRSettings()
                    }
                }
            )
        }
        .sheet(isPresented: $showAudioSourcePicker) {
            NavigationStack {
                audioSourcePickerSheet
                    .navigationTitle("选择录音音源")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .confirmationAction) {
                            Button("完成") { showAudioSourcePicker = false }
                        }
                    }
            }
            .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showASRSettings) {
            NavigationStack {
                asrSettingsForm
                    .navigationTitle("ASR 转写服务设置")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("取消") { showASRSettings = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("保存") {
                                store.saveASRSettings(
                                    baseURL: draftASRBaseURL,
                                    model: draftASRModel,
                                    language: draftASRLanguage,
                                    apiKey: draftASRAPIKey,
                                    clearAPIKey: clearStoredASRKey
                                )
                                showASRSettings = false
                            }
                        }
                    }
            }
        }
    }

    // MARK: - Top Compact Audio Source Selector Strip

    private var topStatusStrip: some View {
        let source = store.activeRecordingSource ?? store.selectedAudioSource
        return HStack(spacing: 10) {
            Button {
                store.refreshAudioSources()
                showAudioSourcePicker = true
            } label: {
                HStack(spacing: 6) {
                    Circle()
                        .fill(source.isAvailable ? Color.green : (attachingCtrl ? Color.orange : Color.secondary.opacity(0.6)))
                        .frame(width: 7, height: 7)
                    Image(systemName: source.sfSymbolName)
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(source.name)
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    if !store.isLiveSessionActive {
                        Image(systemName: "chevron.down")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 7)
                .background(Color(.systemBackground), in: Capsule())
            }
            .buttonStyle(.plain)
            .disabled(store.isLiveSessionActive)
            .accessibilityIdentifier("meeting.btn.audioSource")

            Spacer()

            if !store.isBoardConnected, let liveBoard = connectedLinkBLEDevice {
                Button {
                    attachConnectedBoardIfNeeded(force: true)
                } label: {
                    Text("连接 \(liveBoard.name)")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(HomeSpec.primaryButton, in: Capsule())
                }
                .buttonStyle(.plain)
            } else if store.isLiveSessionActive {
                let elapsedText = MeetingRecordingStorage.formatTimestamp(ms: store.activeDurationMs)
                HStack(spacing: 6) {
                    Button {
                        showLiveRecorder = true
                    } label: {
                        HStack(spacing: 5) {
                            Circle()
                                .fill(store.phase == .recording ? Color.red : Color.orange)
                                .frame(width: 7, height: 7)
                            Text(elapsedText)
                                .font(.caption.monospacedDigit().weight(.semibold))
                                .foregroundStyle(HomeSpec.textPrimary)
                            Image(systemName: "chevron.right")
                                .font(.system(size: 10, weight: .semibold))
                                .foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 11)
                        .padding(.vertical, 7)
                        .background(Color(.systemBackground), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(
                        store.phase == .recording
                            ? NativeText("正在录音，已录制 \(elapsedText)，轻点展开实时转写", "Recording, elapsed \(elapsedText), tap to open live transcript")
                            : NativeText("录音已暂停，已录制 \(elapsedText)，轻点展开实时转写", "Recording paused, elapsed \(elapsedText), tap to open live transcript")
                    )

                    Button {
                        confirmStopFromHub = true
                    } label: {
                        Image(systemName: "stop.fill")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(width: 28, height: 28)
                            .background(Color.red, in: Circle())
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(-8)
                    .disabled(store.phase == .finalizing)
                    .accessibilityLabel(NativeText("结束录音", "Stop recording"))
                    .accessibilityIdentifier("meeting.hub.stop")
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 8)
        .padding(.bottom, 10)
    }

    // MARK: - White Editorial Library Sheet (Tingjian v7 Figure 1)

    private var whiteLibrarySheet: some View {
        VStack(spacing: 0) {
            // Filter + search bar inside the rounded white sheet
            HStack(spacing: 10) {
                Menu {
                    ForEach(MeetingListFilter.allCases) { filter in
                        Button {
                            selectedFilter = filter
                        } label: {
                            HStack {
                                Text(filter.rawValue)
                                if selectedFilter == filter {
                                    Image(systemName: "checkmark")
                                }
                            }
                        }
                    }
                } label: {
                    HStack(spacing: 5) {
                        Circle()
                            .fill(Color.secondary.opacity(0.6))
                            .frame(width: 5, height: 5)
                        Text(selectedFilter.rawValue)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                        Image(systemName: "chevron.down")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(.secondary)
                    }
                }
                .buttonStyle(.plain)

                Spacer()

                if let error = store.errorMessage, !error.isEmpty {
                    Text(error)
                        .font(.caption2)
                        .foregroundStyle(.red)
                        .lineLimit(1)
                }

                Button {
                    withAnimation(.easeInOut(duration: 0.18)) {
                        showSearchField.toggle()
                        if !showSearchField { searchQuery = "" }
                    }
                } label: {
                    Image(systemName: showSearchField ? "xmark.circle.fill" : "magnifyingglass")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(.secondary)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(-7)
                .accessibilityLabel(showSearchField ? NativeText("关闭搜索", "Close search") : NativeText("搜索会议", "Search meetings"))
            }
            .padding(.horizontal, 18)
            .padding(.top, 14)
            .padding(.bottom, 8)

            if showSearchField {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    TextField("搜索标题或会议内容…", text: $searchQuery)
                        .font(.subheadline)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    if !searchQuery.isEmpty {
                        Button {
                            searchQuery = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .padding(-12)
                        .accessibilityLabel(NativeText("清除搜索内容", "Clear search"))
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                .padding(.horizontal, 16)
                .padding(.bottom, 8)
            }

            if groupedMeetings.isEmpty {
                Spacer()
                ContentUnavailableView(
                    searchQuery.isEmpty ? "暂无会议记录" : "未找到匹配的会议",
                    systemImage: "waveform",
                    description: Text(searchQuery.isEmpty
                                      ? "点击下方「开始录音」，结束后自动转写并生成会议纪要。"
                                      : "换个关键词试试")
                )
                .padding(.bottom, 80)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        ForEach(groupedMeetings) { group in
                            VStack(alignment: .leading, spacing: 10) {
                                Text(group.title)
                                    .font(.headline.weight(.bold))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                    .padding(.horizontal, 18)
                                    .padding(.top, 4)

                                ForEach(group.items) { item in
                                    NavigationLink {
                                        MeetingDetailView(directory: item.directory)
                                    } label: {
                                        MeetingEditorialCard(
                                            item: item,
                                            isProcessing: store.processingMeetingIDs.contains(item.id)
                                        )
                                    }
                                    .buttonStyle(.plain)
                                    .contextMenu {
                                        Button(role: .destructive) {
                                            store.deleteMeeting(item)
                                        } label: {
                                            Label("删除记录", systemImage: "trash")
                                        }
                                    }
                                    .padding(.horizontal, 14)
                                }
                            }
                        }
                    }
                    .padding(.top, 4)
                    .padding(.bottom, 104)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(
            UnevenRoundedRectangle(
                topLeadingRadius: 24,
                bottomLeadingRadius: 0,
                bottomTrailingRadius: 0,
                topTrailingRadius: 24,
                style: .continuous
            )
            .fill(Color(.systemBackground))
            .ignoresSafeArea(edges: .bottom)
        )
    }

    // MARK: - Bottom Floating Record Dock

    private var bottomFloatingRecordDock: some View {
        VStack(spacing: 0) {
            if store.isLiveSessionActive {
                Button {
                    showLiveRecorder = true
                } label: {
                    HStack(spacing: 10) {
                        Circle()
                            .fill(Color.white)
                            .frame(width: 8, height: 8)
                        Text(store.phase == .paused(reason: .call) || store.phase == .paused(reason: .user)
                             ? "已暂停 · \(MeetingRecordingStorage.formatTimestamp(ms: store.activeDurationMs))"
                             : "正在录音 · \(MeetingRecordingStorage.formatTimestamp(ms: store.activeDurationMs))")
                            .font(.subheadline.monospacedDigit().weight(.semibold))
                        Image(systemName: "arrow.up.left.and.arrow.down.right")
                            .font(.caption.weight(.semibold))
                    }
                    .foregroundStyle(.white)
                    .padding(.horizontal, 22)
                    .padding(.vertical, 13)
                    .background(Color.red, in: Capsule())
                    .shadow(color: Color.red.opacity(0.28), radius: 14, x: 0, y: 6)
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("meeting.btn.openLiveSheet")
            } else {
                VStack(spacing: 6) {
                    Text(meetingAudioPrivacyDisclosure(for: store.asrSettings.baseURLString))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 24)

                    Button {
                        store.startRecording()
                        showLiveRecorder = true
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "mic.fill")
                                .font(.system(size: 16, weight: .semibold))
                            Text(NativeText("开始录音", "Start Recording"))
                                .font(.subheadline.weight(.semibold))
                        }
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .padding(.horizontal, 28)
                        .padding(.vertical, 14)
                        .background(
                            store.canStartRecording ? HomeSpec.primaryButton : Color.secondary.opacity(0.35),
                            in: Capsule()
                        )
                        .shadow(color: Color.black.opacity(store.canStartRecording ? 0.16 : 0.04), radius: 14, x: 0, y: 6)
                    }
                    .buttonStyle(.plain)
                    .disabled(!store.canStartRecording)
                    .accessibilityIdentifier("meeting.btn.start")
                }
            }
        }
        .padding(.bottom, 18)
    }

    // MARK: - Universal Audio Source Picker Sheet

    private var audioSourcePickerSheet: some View {
        let systemSources = store.availableAudioSources.filter { $0.kind.isSystemOSRoute }
        let hardwareSources = store.availableAudioSources.filter { !$0.kind.isSystemOSRoute }
        let selectedID = store.selectedAudioSource.id

        return List {
            Section {
                ForEach(systemSources) { src in
                    audioSourceRow(src, isSelected: src.id == selectedID)
                }
            } header: {
                Text("手机与蓝牙音频输入")
            } footer: {
                Text("支持手机内置麦克风、AirPods / 蓝牙耳机（HFP）与 USB-C / 有线麦克风；连接新蓝牙设备后点击刷新即可切换。")
            }

            Section {
                if hardwareSources.isEmpty {
                    HStack(spacing: 10) {
                        Image(systemName: "waveform.badge.magnifyingglass")
                            .foregroundStyle(.secondary)
                        Text("暂未发现外接硬件麦克风")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                } else {
                    ForEach(hardwareSources) { src in
                        audioSourceRow(src, isSelected: src.id == selectedID)
                    }
                }

                Button {
                    store.scanForOmiBLEDevices()
                } label: {
                    HStack(spacing: 8) {
                        if store.isScanningOmiBLE {
                            ProgressView()
                                .controlSize(.small)
                        } else {
                            Image(systemName: "dot.radiowaves.left.and.right")
                        }
                        Text(store.isScanningOmiBLE ? "正在扫描 BLE 音频外设…" : "扫描开放硬件 BLE 麦克风（Omi GATT）")
                    }
                }
                .disabled(store.isScanningOmiBLE)
            } header: {
                Text("开放硬件与专用录音设备（open-device-audio-v1）")
            } footer: {
                Text("自动发现已绑定局域网硬件（HTTPS /audio/stream）、开源 Omi BLE 音频外设（19B10000）与已连接 TonoLink 硬件。")
            }

            Section {
                Button {
                    store.refreshAudioSources()
                    attachConnectedBoardIfNeeded(force: true)
                } label: {
                    Label("刷新全部可用音源", systemImage: "arrow.clockwise")
                }
            }
        }
        .onAppear {
            store.refreshAudioSources()
        }
    }

    private func audioSourceRow(_ src: MeetingAudioSourceDescriptor, isSelected: Bool) -> some View {
        Button {
            store.selectAudioSource(src.id)
            showAudioSourcePicker = false
        } label: {
            HStack(spacing: 12) {
                Image(systemName: src.sfSymbolName)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(isSelected ? Color.accentColor : HomeSpec.textPrimary)
                    .frame(width: 24)
                VStack(alignment: .leading, spacing: 2) {
                    Text(src.name)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(src.detail)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if isSelected {
                    Image(systemName: "checkmark")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(Color.accentColor)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    // MARK: - ASR Settings Sheet

    private func openASRSettings() {
        draftASRBaseURL = store.asrSettings.baseURLString
        draftASRModel = store.asrSettings.model
        draftASRLanguage = store.asrSettings.language
        draftASRAPIKey = ""
        clearStoredASRKey = false
        showASRSettings = true
    }

    private var asrSettingsForm: some View {
        Form {
            Section {
                HStack(alignment: .top, spacing: 10) {
                    Image(systemName: "lock.shield.fill")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .padding(.top, 2)
                    Text(meetingAudioPrivacyDisclosure(for: draftASRBaseURL))
                        .font(.footnote)
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                .padding(.vertical, 2)
            } header: {
                Text(NativeText("音频隐私说明", "Audio Privacy"))
            }

            Section {
                HomeFieldRow(title: NativeText("接口地址", "Base URL")) {
                    TextField(
                        "",
                        text: $draftASRBaseURL,
                        prompt: Text(verbatim: "https://api.example.com/v1")
                            .foregroundStyle(HomeSpec.inputPlaceholder)
                    )
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }
                HomeFieldRow(title: NativeText("模型名称", "Model")) {
                    TextField(
                        "",
                        text: $draftASRModel,
                        prompt: Text(verbatim: "whisper-1")
                            .foregroundStyle(HomeSpec.inputPlaceholder)
                    )
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }
                HomeFieldRow(title: NativeText("语言代码", "Language")) {
                    TextField(
                        "",
                        text: $draftASRLanguage,
                        prompt: Text(verbatim: "zh")
                            .foregroundStyle(HomeSpec.inputPlaceholder)
                    )
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }
            } header: {
                Text("转写接口（Whisper / 火山豆包 SeedASR）")
            } footer: {
                Text("支持 OpenAI Whisper（{BaseURL}/audio/transcriptions）或火山豆包语音大模型（/api/v3/auc/bigmodel/recognize/flash，模型填 volc.seedasr.auc）。纪要总结自动复用「模型服务」中已配置的大模型。")
            }

            Section("API Key（存于本机钥匙串）") {
                SecureField(
                    "",
                    text: $draftASRAPIKey,
                    prompt: Text(store.asrSettings.hasStoredAPIKey ? "已保存密钥（留空保持不变）" : "Bearer Token（本地自建服务可留空）")
                        .foregroundStyle(HomeSpec.inputPlaceholder)
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                if store.asrSettings.hasStoredAPIKey {
                    Toggle("清除已保存的 ASR 密钥", isOn: $clearStoredASRKey)
                }
            }
        }
        .homeGroupedList()
    }

    private var connectedLinkBLEDevice: BLEDeviceStore.Device? {
        bleStore.devices.first {
            $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name)
        }
    }

    private func attachConnectedBoardIfNeeded(force: Bool = false) {
        guard !store.isBoardConnected else {
            attachingCtrl = false
            return
        }
        if let active = TonoLinkVoiceHost.shared.activeBoardName {
            store.updateConnection(connected: true, boardName: active)
            attachingCtrl = false
            return
        }
        guard let live = connectedLinkBLEDevice else {
            if !force { attachingCtrl = false }
            return
        }
        guard force || !attachingCtrl else { return }
        attachingCtrl = true
        TonoLinkVoiceHost.shared.connectToBoard(peripheralID: live.id, name: live.name)
    }
}

// MARK: - Editorial Meeting Card (Tingjian v7 Figure 1)

private struct MeetingEditorialCard: View {
    let item: MeetingRecordItem
    let isProcessing: Bool

    private var shortDateLabel: String {
        guard let date = item.startedDate else { return "" }
        let fmt = DateFormatter()
        fmt.dateFormat = "MM-dd HH:mm"
        return fmt.string(from: date)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                Text(item.session.title)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)
                Spacer(minLength: 4)
                statusPill
            }

            if let preview = item.summaryPreview, !preview.isEmpty {
                HStack(alignment: .top, spacing: 5) {
                    Text("“")
                        .font(.system(size: 18, weight: .bold, design: .serif))
                        .foregroundStyle(Color.secondary.opacity(0.45))
                        .offset(y: -3)
                    Text(preview)
                        .font(.system(size: 13.5))
                        .foregroundStyle(.secondary)
                        .lineLimit(3)
                        .lineSpacing(3)
                        .multilineTextAlignment(.leading)
                }
            }

            HStack(spacing: 12) {
                Label(MeetingRecordingStorage.formatTimestamp(ms: item.session.durationMs), systemImage: "clock")
                if !shortDateLabel.isEmpty {
                    Label("\(shortDateLabel) · Link", systemImage: "calendar")
                }
                if item.speakerCount > 1 {
                    Text("\(item.speakerCount) 人")
                }
                if !item.session.marks.isEmpty {
                    Label("\(item.session.marks.count)", systemImage: "flag.fill")
                        .foregroundStyle(.orange)
                }
            }
            .font(.system(size: 11.5).monospacedDigit())
            .foregroundStyle(.tertiary)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 13)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground).opacity(0.65), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    @ViewBuilder
    private var statusPill: some View {
        if isProcessing {
            HStack(spacing: 4) {
                ProgressView().controlSize(.mini)
                Text("生成中")
            }
            .font(.caption2.weight(.medium))
            .foregroundStyle(.blue)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(Color.blue.opacity(0.10), in: Capsule())
        } else {
            switch item.session.state {
            case .summarized:
                EmptyView()
            case .recording:
                pill("录音中", color: .red)
            case .paused:
                pill("已暂停", color: .orange)
            case .finalizing:
                pill("封包中", color: .orange)
            case .recorded:
                pill("待转写", color: .secondary)
            case .transcribing:
                pill("待续转写", color: .blue)
            case .transcribingFailed:
                pill("转写失败", color: .red)
            case .summarizing:
                pill("待总结", color: .blue)
            case .summarizingFailed:
                pill("总结失败", color: .orange)
            }
        }
    }

    private func pill(_ label: String, color: Color) -> some View {
        Text(label)
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(color.opacity(0.12), in: Capsule())
            .foregroundStyle(color)
    }
}

// MARK: - Editorial Full-Screen Live Recording Sheet (Tingjian v7 Figure 2)

private struct LiveMeetingRecordingSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Bindable var store: MeetingRecordingStore
    let onOpenASRSettings: () -> Void

    @State private var confirmStop = false
    @State private var wavePhase = false

    private var isPaused: Bool {
        if case .paused = store.phase { return true }
        return false
    }

    private var currentTitle: String {
        if let activeID = store.activeDirectoryID,
           let item = store.meetings.first(where: { $0.id == activeID }) {
            return item.session.title
        }
        let fmt = DateFormatter()
        fmt.dateFormat = "yyyy-MM-dd HH:mm"
        return "\(fmt.string(from: Date())) 会议录音"
    }

    private var metaTimestamp: String {
        let fmt = DateFormatter()
        fmt.dateFormat = "MM-dd HH:mm"
        return "\(fmt.string(from: Date())) · \(store.boardName)"
    }

    var body: some View {
        VStack(spacing: 0) {
            // Top single-row monochrome control bar (matching Tingjian v7 Figure 2)
            topControlBar

            Divider().opacity(0.45)

            // Editorial document body (large-type live transcript stream)
            ZStack(alignment: .bottom) {
                ScrollViewReader { proxy in
                    ScrollView {
                        VStack(alignment: .leading, spacing: 14) {
                            Text(currentTitle)
                                .font(.system(size: 24, weight: .bold))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .padding(.top, 16)

                            HStack(spacing: 12) {
                                Label(metaTimestamp, systemImage: "calendar")
                                if store.isLiveStreamingASR {
                                    Text("实时转写中")
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .font(.footnote)
                            .foregroundStyle(.secondary)

                            if store.isCallPaused {
                                callPausedBanner
                            }

                            if !store.activeMarks.isEmpty {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(Array(store.activeMarks.enumerated()), id: \.element.seq) { idx, mark in
                                            HStack(spacing: 4) {
                                                Image(systemName: "flag.fill")
                                                    .font(.caption2)
                                                    .foregroundStyle(.orange)
                                                Text("#\(idx + 1) \(MeetingRecordingStorage.formatTimestamp(ms: UInt64(mark.tsMs)))")
                                                    .font(.caption.monospacedDigit().weight(.medium))
                                            }
                                            .padding(.horizontal, 10)
                                            .padding(.vertical, 5)
                                            .background(Color.orange.opacity(0.10), in: Capsule())
                                        }
                                    }
                                }
                            }

                            if let status = store.statusMessage,
                               !status.isEmpty,
                               !status.hasPrefix("录音进行中") {
                                Text(status)
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                            }
                            if let error = store.errorMessage, !error.isEmpty {
                                Label(error, systemImage: "exclamationmark.triangle.fill")
                                    .font(.footnote)
                                    .foregroundStyle(.red)
                            }

                            // Natural-paragraph editorial live transcript
                            if store.liveCommittedUtterances.isEmpty && store.livePartialText.isEmpty {
                                Text(store.isLiveStreamingASR
                                     ? "正在聆听，说话后将实时逐段转写…"
                                     : "正在录制音频；配置火山 ASR 密钥后可在此同步显示实时转写。")
                                    .font(.system(size: 16))
                                    .foregroundStyle(.tertiary)
                                    .padding(.top, 12)
                            } else {
                                VStack(alignment: .leading, spacing: 16) {
                                    ForEach(store.liveCommittedUtterances) { utt in
                                        Text(utt.text)
                                            .font(.system(size: 16.5))
                                            .foregroundStyle(HomeSpec.textPrimary)
                                            .lineSpacing(6)
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                    if !store.livePartialText.isEmpty {
                                        Text(store.livePartialText)
                                            .font(.system(size: 16.5))
                                            .foregroundStyle(Color.accentColor)
                                            .lineSpacing(6)
                                            .padding(.leading, 10)
                                            .overlay(alignment: .leading) {
                                                Capsule()
                                                    .fill(Color.accentColor)
                                                    .frame(width: 2.5)
                                            }
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                }
                                .padding(.top, 6)
                            }

                            Color.clear.frame(height: 92).id("live-doc-bottom")
                        }
                        .padding(.horizontal, 22)
                    }
                    .onChange(of: store.livePartialText) { _, _ in
                        withAnimation(.easeOut(duration: 0.16)) {
                            proxy.scrollTo("live-doc-bottom", anchor: .bottom)
                        }
                    }
                    .onChange(of: store.liveCommittedUtterances.count) { _, _ in
                        withAnimation(.easeOut(duration: 0.16)) {
                            proxy.scrollTo("live-doc-bottom", anchor: .bottom)
                        }
                    }
                }

                // Floating subtle bottom mark / status bar
                bottomFloatingMarkBar
            }
        }
        .background(Color(.systemBackground).ignoresSafeArea())
        .alert(NativeText("结束本次录音？", "Stop recording?"), isPresented: $confirmStop) {
            Button(NativeText("结束并生成纪要", "Stop and summarize"), role: .destructive) {
                store.stopRecording()
                dismiss()
            }
            Button(NativeText("继续录音", "Keep recording"), role: .cancel) {}
        } message: {
            Text(NativeText("音频已实时落盘，结束后将自动转写并生成结构化纪要。", "Audio is saved incrementally and will be transcribed and summarized after stopping."))
        }
        .onChange(of: store.phase) { _, newPhase in
            if newPhase == .idle || newPhase == .completed {
                dismiss()
            }
        }
    }

    private var topControlBar: some View {
        HStack(spacing: 12) {
            // Left: back button + minimalist waveform glyph + monospaced timer
            Button {
                dismiss()
            } label: {
                Image(systemName: "chevron.left")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(NativeText("返回", "Back"))
            .accessibilityIdentifier("meeting.btn.back")

            HStack(spacing: 7) {
                liveWaveformGlyph
                Text(MeetingRecordingStorage.formatTimestamp(ms: store.activeDurationMs))
                    .font(.system(size: 16, weight: .semibold, design: .monospaced))
                    .foregroundStyle(HomeSpec.textPrimary)
            }

            Spacer()

            // Right: Pause/Resume · Circled Black Stop Square
            Button {
                if isPaused {
                    store.resumeRecording()
                } else {
                    store.pauseRecording()
                }
            } label: {
                Image(systemName: isPaused ? "play.fill" : "pause.fill")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(store.phase == .finalizing)
            .accessibilityLabel(isPaused ? NativeText("继续录音", "Resume recording") : NativeText("暂停录音", "Pause recording"))
            .accessibilityIdentifier(isPaused ? "meeting.btn.resume" : "meeting.btn.pause")

            Button {
                confirmStop = true
            } label: {
                ZStack {
                    Circle()
                        .stroke(Color.primary.opacity(0.18), lineWidth: 1.2)
                        .frame(width: 34, height: 34)
                    RoundedRectangle(cornerRadius: 3, style: .continuous)
                        .fill(HomeSpec.textPrimary)
                        .frame(width: 11, height: 11)
                }
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(store.phase == .finalizing)
            .accessibilityLabel(NativeText("结束录音", "Stop recording"))
            .accessibilityIdentifier("meeting.btn.stop")
        }
        .padding(.leading, 10)
        .padding(.trailing, 18)
        .padding(.vertical, 12)
    }

    private var liveWaveformGlyph: some View {
        let active = store.phase == .recording && store.isSpeechActive
        let heights: [CGFloat] = active
            ? (wavePhase ? [7, 15, 10, 16, 8] : [11, 8, 16, 9, 13])
            : (store.phase == .recording ? [6, 10, 7, 10, 6] : [5, 5, 5, 5, 5])
        return HStack(spacing: 2.2) {
            ForEach(0..<heights.count, id: \.self) { i in
                Capsule()
                    .fill(isPaused ? Color.orange : HomeSpec.textPrimary)
                    .frame(width: 2.2, height: heights[i])
            }
        }
        .frame(height: 18)
        .animation(.easeInOut(duration: 0.28), value: wavePhase)
        .onAppear {
            withAnimation(.easeInOut(duration: 0.45).repeatForever(autoreverses: true)) {
                wavePhase = true
            }
        }
    }

    private var callPausedBanner: some View {
        HStack(spacing: 10) {
            Image(systemName: "phone.fill")
                .foregroundStyle(.orange)
            VStack(alignment: .leading, spacing: 2) {
                Text("来电已自动暂停会议录音")
                    .font(.subheadline.weight(.semibold))
                Text("通话结束后点击继续录制")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Button("继续") {
                store.resumeRecording()
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.small)
            .tint(.orange)
        }
        .padding(12)
        .background(Color.orange.opacity(0.10), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .accessibilityIdentifier("meeting.callPausedBanner")
    }

    private var bottomFloatingMarkBar: some View {
        HStack(spacing: 12) {
            HStack(spacing: 6) {
                Circle()
                    .fill(isPaused ? Color.orange : (store.isSpeechActive ? Color.green : Color.secondary.opacity(0.5)))
                    .frame(width: 7, height: 7)
                Text(isPaused ? "录音已暂停" : (store.isSpeechActive ? "正在收音" : "静默监听中"))
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(.secondary)
            }

            Spacer()

            Button {
                store.markMoment()
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "flag.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.orange)
                    Text(store.activeMarks.isEmpty ? "重点打点" : "重点打点 (\(store.activeMarks.count))")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(Color(.secondarySystemBackground), in: Capsule())
            }
            .buttonStyle(.plain)
            .disabled(store.phase != .recording)
            .accessibilityIdentifier("meeting.btn.mark")
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .fill(.ultraThinMaterial)
                .overlay(
                    RoundedRectangle(cornerRadius: 20, style: .continuous)
                        .stroke(Color.primary.opacity(0.08), lineWidth: 0.75)
                )
                .shadow(color: Color.black.opacity(0.06), radius: 12, x: 0, y: 3)
        )
        .padding(.horizontal, 16)
        .padding(.bottom, 16)
    }
}

// MARK: - Composer Live Recording / Caption Dock (Pure Presenter Projection)

/// Dumb View projecting `LiveCaptionDockPresenter.resolve(...)` onto the chat composer:
/// - Zero idle timers (only schedules a single wakeup at `resolution.nextWakeAt`, nil when idle/hidden);
/// - Shared `DockVisibilityTracker` enforces visible-only TTL and phase-scoped dismissal across views;
/// - Pure SF Symbols (zero emoji), stable left-icon identity, respects `accessibilityReduceMotion`;
/// - Suppresses text-reflow animation on rapid partial captions; animates slot-kind transitions only.
struct LiveVoiceCaptionDock: View {
    /// Kept for call-site source compatibility; model text streaming renders in chat bubbles
    /// rather than duplicating into the voice/meeting dock.
    var streamingOutputText: String = ""
    /// Applied only when the dock is actually visible so `.hidden` consumes strictly 0pt.
    var horizontalInset: CGFloat = 0
    var bottomInset: CGFloat = 0

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var captionStore = LiveVoiceCaptionStore.shared
    @State private var meetingStore = MeetingRecordingStore.shared
    @State private var voiceStore = VoiceSessionStore.shared
    @State private var visibilityTracker = DockVisibilityTracker.shared
    @State private var isExpanded = false
    @State private var showLiveRecordingSheet = false
    @State private var detailDirectoryToOpen: MeetingDirectory?
    @State private var showMeetingHubFallback = false
    @State private var confirmStopRecording = false
    @State private var pendingSaveImmediately = false
    @State private var evalNow: Date = Date()
    @State private var isMounted = false
    @State private var reportedVisibleToTracker = false

    private var isDockVisiblyExposed: Bool {
        isMounted && !showLiveRecordingSheet && detailDirectoryToOpen == nil && !showMeetingHubFallback
    }

    var body: some View {
        let now = max(evalNow, Date())
        let resolution = LiveCaptionDockPresenter.resolve(
            meetings: meetingStore.currentDockSnapshots(now: now),
            voice: voiceStore.phase,
            captions: captionStore.snapshot,
            now: now,
            visibility: visibilityTracker.state
        )

        let terminalExposureKeys: [DockPhaseKey] = {
            guard case .meeting(let presentation) = resolution.model else { return [] }
            let kind = presentation.phaseKey.phaseKind
            guard kind == .ready || kind == .failed else { return [] }
            return presentation.mergedMeetingIDs.map { DockPhaseKey(meetingID: $0, phaseKind: kind) }
        }()

        let drawerAllowed: Bool = {
            if case .meeting(let presentation) = resolution.model {
                return presentation.allowsDrawer
            }
            return false
        }()

        Group {
            switch resolution.model {
            case .hidden:
                if meetingStore.isLiveSessionActive {
                    persistentRecordingPill
                        .padding(.horizontal, horizontalInset)
                        .padding(.bottom, bottomInset)
                } else {
                    EmptyView()
                }
            case .meeting(let presentation):
                meetingDockCard(presentation)
                    .padding(.horizontal, horizontalInset)
                    .padding(.bottom, bottomInset)
            case .voice(let presentation):
                VStack(spacing: 6) {
                    if meetingStore.isLiveSessionActive {
                        persistentRecordingPill
                    }
                    voiceDockCard(presentation)
                }
                .padding(.horizontal, horizontalInset)
                .padding(.bottom, bottomInset)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: resolution.model == .hidden)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: isExpanded)
        .task(id: resolution.nextWakeAt) {
            guard let wakeAt = resolution.nextWakeAt else { return }
            let delay = max(0.05, wakeAt.timeIntervalSinceNow + 0.03)
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled else { return }
            evalNow = max(Date(), wakeAt)
        }
        .onAppear {
            isMounted = true
        }
        .onDisappear {
            isMounted = false
            if reportedVisibleToTracker {
                reportedVisibleToTracker = false
                visibilityTracker.dockDidDisappear()
            }
        }
        .onChange(of: isDockVisiblyExposed, initial: true) { _, exposed in
            if exposed && !reportedVisibleToTracker {
                reportedVisibleToTracker = true
                visibilityTracker.dockDidAppear()
            } else if !exposed && reportedVisibleToTracker {
                reportedVisibleToTracker = false
                visibilityTracker.dockDidDisappear()
            }
        }
        .onChange(of: terminalExposureKeys, initial: true) { _, keys in
            guard !keys.isEmpty else { return }
            let timestamp = Date()
            for key in keys {
                visibilityTracker.noteVisible(key, at: timestamp)
            }
        }
        .onChange(of: drawerAllowed) { _, allowed in
            if !allowed && isExpanded {
                isExpanded = false
            }
        }
        .fullScreenCover(isPresented: $showLiveRecordingSheet) {
            LiveMeetingRecordingSheet(
                store: meetingStore,
                onOpenASRSettings: {
                    showLiveRecordingSheet = false
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                        showMeetingHubFallback = true
                    }
                }
            )
        }
        .sheet(item: $detailDirectoryToOpen) { dir in
            NavigationStack {
                MeetingDetailView(directory: dir)
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button("完成") {
                                detailDirectoryToOpen = nil
                            }
                        }
                    }
            }
        }
        .sheet(isPresented: $showMeetingHubFallback) {
            NavigationStack {
                MeetingRecordingHubView()
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button(NativeText("完成", "Done")) {
                                showMeetingHubFallback = false
                            }
                        }
                    }
            }
        }
        .alert(NativeText("结束本次录音？", "Stop recording?"), isPresented: $confirmStopRecording) {
            Button(NativeText("结束录音", "Stop recording"), role: .destructive) {
                let saveLocally = pendingSaveImmediately
                pendingSaveImmediately = false
                if saveLocally {
                    meetingStore.finalizeActiveRecordingLocally(reason: NativeText("已手动结束并保存录音", "Stopped and saved recording"))
                } else {
                    meetingStore.stopRecording()
                }
            }
            Button(NativeText("继续录音", "Keep recording"), role: .cancel) {
                pendingSaveImmediately = false
            }
        } message: {
            Text(NativeText("音频已实时落盘，结束后将自动转写并生成结构化纪要。", "Audio is saved incrementally and will be transcribed and summarized after stopping."))
        }
    }

    private var persistentRecordingPill: some View {
        let elapsedText = MeetingRecordingStorage.formatTimestamp(ms: meetingStore.activeDurationMs)
        let isPaused: Bool = {
            if case .paused = meetingStore.phase { return true }
            return false
        }()
        return HStack(spacing: 8) {
            Button {
                showLiveRecordingSheet = true
            } label: {
                HStack(spacing: 6) {
                    Circle()
                        .fill(isPaused ? Color.orange : Color.red)
                        .frame(width: 8, height: 8)
                    Text(isPaused
                         ? NativeText("录音已暂停 · \(elapsedText)", "Paused · \(elapsedText)")
                         : NativeText("正在录音 · \(elapsedText)", "Recording · \(elapsedText)"))
                        .font(.footnote.monospacedDigit().weight(.semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    Spacer(minLength: 4)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                pendingSaveImmediately = false
                confirmStopRecording = true
            } label: {
                Image(systemName: "stop.fill")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 24, height: 24)
                    .background(Color.red, in: Circle())
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(-10)
            .disabled(meetingStore.phase == .finalizing)
            .accessibilityLabel(NativeText("结束录音", "Stop recording"))
            .accessibilityIdentifier("chat.captionDock.stopRecording")
        }
        .frame(minHeight: 36)
        .padding(.leading, 12)
        .padding(.trailing, 8)
        .padding(.vertical, 3)
        .background {
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.ultraThinMaterial)
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .strokeBorder(Color.red.opacity(0.25), lineWidth: 0.8)
                )
        }
        .accessibilityIdentifier("chat.liveRecordingIndicator")
    }

    // MARK: - Meeting Dock Card

    private func meetingDockCard(_ presentation: MeetingDockPresentation) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            if isExpanded && presentation.allowsDrawer {
                expandedLiveDrawer(presentation)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }

            HStack(spacing: 8) {
                Button {
                    if presentation.allowsDrawer {
                        if reduceMotion {
                            isExpanded.toggle()
                        } else {
                            withAnimation(.easeInOut(duration: 0.2)) {
                                isExpanded.toggle()
                            }
                        }
                    } else {
                        performMeetingAction(presentation)
                    }
                } label: {
                    HStack(spacing: 8) {
                        // Stable left icon identity outside text transitions
                        if meetingStore.isLiveSessionActive && presentation.isLiveActive {
                            let isPaused: Bool = {
                                if case .paused = meetingStore.phase { return true }
                                return false
                            }()
                            HStack(spacing: 5) {
                                Circle()
                                    .fill(isPaused ? Color.orange : Color.red)
                                    .frame(width: 7, height: 7)
                                Text(MeetingRecordingStorage.formatTimestamp(ms: meetingStore.activeDurationMs))
                                    .font(.caption.monospacedDigit().weight(.semibold))
                                    .foregroundStyle(isPaused ? Color.orange : Color.red)
                            }
                            .id("dock-left-indicator")
                        } else {
                            DockIndicatorIconView(icon: presentation.icon)
                                .id("dock-left-indicator")
                        }
                        marqueeText(
                            presentation.text,
                            emphasized: presentation.isLiveActive,
                            slotKind: presentation.slotKind
                        )
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                if meetingStore.isLiveSessionActive && presentation.isLiveActive {
                    Button {
                        pendingSaveImmediately = false
                        confirmStopRecording = true
                    } label: {
                        Image(systemName: "stop.fill")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(width: 24, height: 24)
                            .background(Color.red, in: Circle())
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(-10)
                    .disabled(meetingStore.phase == .finalizing)
                    .accessibilityLabel(NativeText("结束录音", "Stop recording"))
                    .accessibilityIdentifier("chat.captionDock.stopRecording")
                }

                Button {
                    performMeetingAction(presentation)
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: presentation.actionSymbol)
                            .font(.system(size: 11, weight: .semibold))
                        Text(presentation.actionLabel)
                            .font(.caption2.weight(.semibold))
                    }
                    .foregroundStyle(HomeSpec.textPrimary)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 5)
                    .background(Color.primary.opacity(0.08), in: Capsule())
                }
                .buttonStyle(.plain)
                .fixedSize()
                .accessibilityIdentifier("chat.captionDock.meetingAction")

                if presentation.allowsDrawer {
                    Button {
                        if reduceMotion {
                            isExpanded.toggle()
                        } else {
                            withAnimation(.easeInOut(duration: 0.2)) {
                                isExpanded.toggle()
                            }
                        }
                    } label: {
                        Image(systemName: isExpanded ? "chevron.down" : "chevron.up")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(.secondary)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(-10)
                    .accessibilityLabel(isExpanded ? NativeText("折叠实时字幕", "Collapse live captions") : NativeText("展开实时字幕", "Expand live captions"))
                    .accessibilityIdentifier("chat.captionDock.toggleFold")
                } else if presentation.allowsDismiss {
                    Button {
                        meetingStore.dismissDock(for: presentation)
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(.secondary)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(-10)
                    .accessibilityLabel(NativeText("关闭提示", "Dismiss notice"))
                    .accessibilityIdentifier("chat.captionDock.dismiss")
                }
            }
            .frame(minHeight: 40)
            .padding(.leading, 12)
            .padding(.trailing, 8)
            .padding(.vertical, 3)
        }
        .background {
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.ultraThinMaterial)
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.8)
                )
                .shadow(color: Color.black.opacity(isExpanded ? 0.08 : 0.04), radius: isExpanded ? 10 : 4, y: 1)
        }
        .accessibilityIdentifier("chat.liveVoiceCaptionDock")
    }

    // MARK: - Voice Dock Card (Never shows meeting action)

    private func voiceDockCard(_ presentation: VoiceDockPresentation) -> some View {
        HStack(spacing: 8) {
            DockIndicatorIconView(icon: presentation.icon)
                .id("dock-left-indicator")
            marqueeText(presentation.text, emphasized: true, slotKind: .liveCaption)

            if presentation.canStopSpeaking {
                Button {
                    voiceStore.stopSpeaking()
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "stop.fill")
                            .font(.system(size: 10, weight: .semibold))
                        Text("停止")
                            .font(.caption2.weight(.semibold))
                    }
                    .foregroundStyle(HomeSpec.textPrimary)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 5)
                    .background(Color.primary.opacity(0.08), in: Capsule())
                }
                .buttonStyle(.plain)
                .fixedSize()
                .accessibilityIdentifier("chat.captionDock.stopVoice")
            }
        }
        .frame(minHeight: 40)
        .padding(.leading, 12)
        .padding(.trailing, 10)
        .padding(.vertical, 3)
        .background {
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.ultraThinMaterial)
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.8)
                )
                .shadow(color: Color.black.opacity(0.04), radius: 4, y: 1)
        }
        .accessibilityIdentifier("chat.liveVoiceCaptionDock")
    }

    private func marqueeText(_ text: String, emphasized: Bool, slotKind: DockTextSlotKind) -> some View {
        ZStack(alignment: .leading) {
            ScrollViewReader { proxy in
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 0) {
                        Text(text)
                            .font(.footnote.monospacedDigit())
                            .foregroundStyle(emphasized ? HomeSpec.textPrimary : HomeSpec.textSecondary)
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)
                            .transaction { $0.animation = nil }
                            .accessibilityHidden(slotKind == .liveCaption)
                        Color.clear.frame(width: 2, height: 1).id("caption-tail")
                    }
                    .padding(.trailing, 6)
                }
                .scrollDisabled(true)
                .mask(
                    LinearGradient(
                        stops: [
                            .init(color: .black, location: 0.0),
                            .init(color: .black, location: 0.94),
                            .init(color: .clear, location: 1.0),
                        ],
                        startPoint: .leading,
                        endPoint: .trailing
                    )
                )
                .onChange(of: text) { _, _ in
                    guard slotKind == .liveCaption else { return }
                    if reduceMotion {
                        proxy.scrollTo("caption-tail", anchor: .trailing)
                    } else {
                        withAnimation(.easeOut(duration: 0.12)) {
                            proxy.scrollTo("caption-tail", anchor: .trailing)
                        }
                    }
                }
            }
            .id(slotKind)
            .transition(.opacity)
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: slotKind)
        .accessibilityLabel(slotKind == .liveCaption ? "会议实时字幕" : text)
    }

    private func expandedLiveDrawer(_ presentation: MeetingDockPresentation) -> some View {
        let recentEntries = Array(captionStore.committedEntries.prefix(8).reversed())
        return VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Text("实时转写（\(recentEntries.count) 条）")
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Button {
                    if reduceMotion {
                        isExpanded = false
                    } else {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            isExpanded = false
                        }
                    }
                } label: {
                    HStack(spacing: 3) {
                        Text("折叠")
                            .font(.caption2.weight(.medium))
                        Image(systemName: "chevron.down")
                            .font(.system(size: 9, weight: .semibold))
                    }
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color.primary.opacity(0.06), in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("chat.captionDock.fold")
            }
            .padding(.horizontal, 12)
            .padding(.top, 10)

            if recentEntries.isEmpty && captionStore.displayedText.isEmpty {
                Text(presentation.text)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 12)
                    .padding(.bottom, 4)
            } else {
                ScrollViewReader { proxy in
                    ScrollView(.vertical, showsIndicators: true) {
                        VStack(alignment: .leading, spacing: 6) {
                            ForEach(recentEntries) { entry in
                                Text(entry.text)
                                    .font(.footnote)
                                    .foregroundStyle(.primary)
                                    .lineLimit(2)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            if !captionStore.displayedText.isEmpty {
                                Text(captionStore.displayedText)
                                    .font(.footnote)
                                    .foregroundStyle(Color.accentColor)
                                    .lineLimit(2)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            Color.clear.frame(height: 1).id("drawer-bottom")
                        }
                        .padding(.horizontal, 12)
                        .padding(.bottom, 4)
                    }
                    .frame(maxHeight: 90)
                    .onAppear {
                        proxy.scrollTo("drawer-bottom", anchor: .bottom)
                    }
                    .onChange(of: captionStore.committedEntries.count) { _, _ in
                        if reduceMotion {
                            proxy.scrollTo("drawer-bottom", anchor: .bottom)
                        } else {
                            withAnimation(.easeOut(duration: 0.15)) {
                                proxy.scrollTo("drawer-bottom", anchor: .bottom)
                            }
                        }
                    }
                }
            }

            HStack {
                Spacer()
                Button {
                    isExpanded = false
                    showLiveRecordingSheet = true
                } label: {
                    HStack(spacing: 3) {
                        Text("打开完整转写")
                            .font(.caption2.weight(.semibold))
                        Image(systemName: "chevron.right")
                            .font(.system(size: 9, weight: .semibold))
                    }
                    .foregroundStyle(Color.accentColor)
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 12)
            .padding(.bottom, 6)

            Divider().opacity(0.4)
        }
    }

    private func performMeetingAction(_ presentation: MeetingDockPresentation) {
        switch presentation.actionKind {
        case .openLiveTranscript:
            isExpanded = false
            showLiveRecordingSheet = true
        case .resumeRecording:
            meetingStore.resumeRecording()
        case .saveImmediately:
            isExpanded = false
            pendingSaveImmediately = true
            confirmStopRecording = true
        case .openDetail:
            isExpanded = false
            if presentation.phaseKey.phaseKind == .ready {
                meetingStore.dismissDock(for: presentation)
            }
            if let dir = meetingStore.directory(for: presentation.meetingID) {
                detailDirectoryToOpen = dir
            } else {
                showMeetingHubFallback = true
            }
        case .openMeetingList:
            isExpanded = false
            meetingStore.dismissDock(for: presentation)
            showMeetingHubFallback = true
        case .retryProcessing:
            isExpanded = false
            if let dir = meetingStore.directory(for: presentation.meetingID) {
                meetingStore.retryTranscriptionAndSummary(for: dir)
            }
        }
    }
}

/// Stable 18pt SF Symbol left indicator for `LiveVoiceCaptionDock` (zero emoji,
/// isolated breathing animation lifecycle respecting `accessibilityReduceMotion`).
private struct DockIndicatorIconView: View {
    let icon: LiveCaptionDockIcon

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var breathe = false

    private var shouldBreathe: Bool {
        !reduceMotion && (icon == .recordingWaveform || icon == .voiceListening)
    }

    var body: some View {
        Group {
            switch icon {
            case .recordingWaveform:
                Image(systemName: "waveform")
                    .font(.system(size: 13.5, weight: .semibold))
                    .foregroundStyle(Color.red)
                    .opacity(shouldBreathe && breathe ? 0.42 : 1.0)
                    .scaleEffect(shouldBreathe && breathe ? 0.88 : 1.06)
            case .audioStalled:
                Image(systemName: "mic.slash.fill")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(.orange)
            case .pausedManual:
                Image(systemName: "pause.circle.fill")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(.secondary)
            case .pausedCall:
                Image(systemName: "phone.fill")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(.secondary)
            case .linkDisconnected:
                Image(systemName: "antenna.radiowaves.left.and.right.slash")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(.orange)
            case .processingSpinner:
                ProgressView()
                    .controlSize(.mini)
            case .readyCheck:
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(.green)
            case .failedAlert:
                Image(systemName: "exclamationmark.circle.fill")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(.red)
            case .voiceListening:
                Image(systemName: "mic.fill")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Color.accentColor)
                    .opacity(shouldBreathe && breathe ? 0.5 : 1.0)
            case .voiceSpeaking:
                Image(systemName: "speaker.wave.2.fill")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Color(red: 0.08, green: 0.62, blue: 0.46))
            }
        }
        .frame(width: 18, height: 18)
        .onChange(of: shouldBreathe, initial: true) { _, active in
            if active {
                breathe = false
                withAnimation(.easeInOut(duration: 0.95).repeatForever(autoreverses: true)) {
                    breathe = true
                }
            } else {
                breathe = false
            }
        }
    }
}

// MARK: - Non-Invasive Inline Chat Timeline Meeting Card Projection

/// Read-only inline card projected into `BotChatPage`'s transcript for meetings
/// processed or completed during the current session (zero writes to `BotChatModel`).
struct MeetingTimelineCardView: View {
    let meetingID: String
    let snapshot: MeetingDockSnapshot?
    let item: MeetingRecordItem?
    let onOpenDetail: () -> Void
    let onRetry: () -> Void
    let onDismiss: () -> Void

    @Environment(\.botCardTheme) private var theme

    private var titleText: String {
        if let t = item?.session.title, !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return t
        }
        if let t = snapshot?.title, !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return t
        }
        return "会议录音"
    }

    private var durationLabel: String? {
        guard let ms = item?.session.durationMs, ms > 0 else { return nil }
        return MeetingRecordingStorage.formatTimestamp(ms: ms)
    }

    private var isProcessing: Bool {
        if case .processing = snapshot?.phase { return true }
        return false
    }

    private var isFailed: Bool {
        if case .failed = snapshot?.phase { return true }
        return false
    }

    private var headingIcon: String {
        if isFailed { return "exclamationmark.triangle" }
        if isProcessing { return "waveform" }
        return "doc.text"
    }

    private var eyebrowText: String {
        if case .processing(let stage, _) = snapshot?.phase {
            return "会议录音 · \(stage.displayText)"
        }
        if isFailed {
            return "纪要生成失败"
        }
        return "会议纪要已生成"
    }

    private var detailText: String? {
        if isFailed {
            return "本地音频已安全保存，可随时重试"
        }
        if let preview = item?.summaryPreview, !preview.isEmpty {
            if let dur = durationLabel {
                return "\(dur) · \(preview)"
            }
            return preview
        }
        return durationLabel
    }

    var body: some View {
        BotCardSurface(category: .choice) {
            VStack(alignment: .leading, spacing: 0) {
                BotCardHeading(
                    icon: headingIcon,
                    eyebrow: eyebrowText,
                    title: titleText,
                    detail: detailText,
                    category: .choice
                ) {
                    Button(action: onDismiss) {
                        Image(systemName: "xmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .frame(width: 22, height: 22)
                            .background(HomeSpec.userBubble, in: Circle())
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(.vertical, -12)
                    .padding(.trailing, -12)
                    .accessibilityLabel(NativeText("隐藏此会议卡片", "Dismiss meeting card"))
                    .accessibilityIdentifier("chat.meetingCard.dismiss.\(meetingID)")
                }
                .padding(.bottom, 4)

                if isFailed {
                    Button(action: onRetry) {
                        BotCardRow(
                            label: "重新生成纪要",
                            detail: "使用已保存的本地录音重新转写与总结"
                        ) {
                            EmptyView()
                        } trailing: {
                            BotCardTag(text: "重试", tone: .choice)
                            Image(systemName: "arrow.clockwise")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(theme.accent.opacity(0.85))
                        }
                    }
                    .buttonStyle(BotCardRowButtonStyle())
                    .accessibilityLabel(NativeText("重新生成纪要", "Regenerate summary"))
                    .accessibilityIdentifier("chat.meetingCard.retry.\(meetingID)")

                    BotCardDivider()
                }

                Button(action: onOpenDetail) {
                    BotCardRow(
                        label: isProcessing ? "查看处理进度与录音" : "查看完整纪要与原文",
                        detail: isProcessing ? "完成后将自动更新此卡片" : "支持点击时间戳定位播放原声"
                    ) {
                        EmptyView()
                    } trailing: {
                        if isProcessing {
                            ProgressView().controlSize(.mini)
                        } else {
                            Image(systemName: "chevron.right")
                                .font(.system(size: 13, weight: .medium))
                                .foregroundStyle(theme.accent.opacity(0.75))
                        }
                    }
                }
                .buttonStyle(BotCardRowButtonStyle())
                .accessibilityLabel(isProcessing ? NativeText("查看处理进度与录音", "View processing progress and audio") : NativeText("查看完整纪要与原文", "View full summary and transcript"))
                .accessibilityIdentifier("chat.meetingCard.open.\(meetingID)")
            }
        }
        .accessibilityElement(children: .contain)
    }
}
