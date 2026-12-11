// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Meeting Detail UI (iFlytek Tingjian v7 monochrome editorial
// design): top-left pill tabs (`AI 纪要` | `转写原文` | `重点`), clickable inline
// `[MM:SS]` timestamps, bubble-free document transcript with active-sentence sync
// highlight and speaker renaming, and minimal pro audio scrubber with playback rate,
// ±15s skip, and orange mark ticks.

import PhoneDSHBLE
import SwiftUI

struct MeetingDetailView: View {
    enum DetailTab: String, CaseIterable, Identifiable {
        case summary = "AI 纪要"
        case transcript = "转写原文"
        case marks = "重点"

        var id: String { rawValue }
    }

    let directory: MeetingDirectory

    @State private var store = MeetingRecordingStore.shared
    @State private var player = MeetingAudioPlayer()
    @State private var selectedTab: DetailTab = .summary
    @State private var session: MeetingSessionMetadata?
    @State private var transcript: MeetingTranscript?
    @State private var summaryMarkdown: String?
    @State private var editingMarkSeq: UInt32?
    @State private var draftMarkNote = ""
    @State private var renamingSpeaker: String?
    @State private var draftSpeakerName = ""
    @State private var renamingTitle = false
    @State private var draftTitle = ""

    private static let speakerPalette: [Color] = [
        Color(red: 0.20, green: 0.44, blue: 0.90), // blue
        Color(red: 0.08, green: 0.60, blue: 0.45), // emerald
        Color(red: 0.84, green: 0.46, blue: 0.08), // amber
        Color(red: 0.80, green: 0.24, blue: 0.44), // rose
        Color(red: 0.06, green: 0.54, blue: 0.70), // cyan
        Color(red: 0.50, green: 0.28, blue: 0.84), // violet
        Color(red: 0.84, green: 0.35, blue: 0.16), // orange
        Color(red: 0.13, green: 0.56, blue: 0.52), // teal
    ]

    private func orderedSpeakers(in transcript: MeetingTranscript) -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for seg in transcript.segments {
            if let s = seg.speaker, !s.isEmpty, seen.insert(s).inserted {
                result.append(s)
            }
        }
        return result
    }

    private func speakerColor(for speaker: String, ordered: [String]) -> Color {
        let index = ordered.firstIndex(of: speaker) ?? abs(speaker.hashValue)
        return Self.speakerPalette[index % Self.speakerPalette.count]
    }

    private var isProcessing: Bool {
        store.processingMeetingIDs.contains(directory.id)
    }

    private var sharePayloadText: String {
        if let summaryMarkdown, !summaryMarkdown.isEmpty {
            return summaryMarkdown
        }
        if let transcript, !transcript.segments.isEmpty {
            return transcript.segments.map { seg in
                let ts = MeetingRecordingStorage.formatTimestamp(ms: seg.startMs)
                let spk = seg.speaker.map { "\($0) " } ?? ""
                return "[\(ts)] \(spk)\(seg.text)"
            }.joined(separator: "\n")
        }
        return session?.title ?? "会议纪要"
    }

    private var activeSegmentIndex: Int? {
        guard let transcript, !transcript.segments.isEmpty else { return nil }
        let ms = UInt64(max(0, player.currentTimeSec * 1000.0))
        return transcript.segments.firstIndex { seg in
            ms >= seg.startMs && ms <= max(seg.endMs, seg.startMs + 600)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if let session {
                topPillHeader(session)
                actionBanner(session)

                tabContent(session)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)

                minimalProPlayerBar(session)
            } else {
                ContentUnavailableView("无法读取会议数据", systemImage: "doc.questionmark")
            }
        }
        .background(Color(.systemBackground).ignoresSafeArea())
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if session != nil {
                    ShareLink(item: sharePayloadText) {
                        Image(systemName: "square.and.arrow.up")
                            .foregroundStyle(HomeSpec.textPrimary)
                    }
                    .accessibilityLabel(NativeText("导出与分享", "Export and share"))

                    Menu {
                        Button {
                            draftTitle = session?.title ?? ""
                            renamingTitle = true
                        } label: {
                            Label("重命名会议", systemImage: "pencil")
                        }
                        if transcript != nil {
                            Button {
                                store.regenerateSummary(for: directory)
                            } label: {
                                Label("重新生成纪要", systemImage: "sparkles")
                            }
                            .disabled(isProcessing)
                        }
                        Button {
                            store.retryTranscriptionAndSummary(for: directory, forceRetranscribe: true)
                        } label: {
                            Label("重新转写音频", systemImage: "arrow.clockwise")
                        }
                        .disabled(isProcessing)
                    } label: {
                        Image(systemName: "ellipsis")
                            .foregroundStyle(HomeSpec.textPrimary)
                    }
                    .accessibilityLabel(NativeText("更多操作", "More actions"))
                }
            }
        }
        .onAppear { reload() }
        .onDisappear { player.stop() }
        .onChange(of: store.meetings) { _, _ in reload() }
        .alert("重命名会议", isPresented: $renamingTitle) {
            TextField("输入会议标题", text: $draftTitle)
            Button("保存") {
                store.renameMeetingTitle(in: directory, to: draftTitle)
                reload()
            }
            Button("取消", role: .cancel) {}
        }
        .alert("编辑打点备注", isPresented: Binding(
            get: { editingMarkSeq != nil },
            set: { if !$0 { editingMarkSeq = nil } }
        )) {
            TextField("输入备注", text: $draftMarkNote)
            Button("保存") {
                if let seq = editingMarkSeq {
                    store.updateMarkNote(in: directory, markSeq: seq, note: draftMarkNote)
                    reload()
                }
                editingMarkSeq = nil
            }
            Button("取消", role: .cancel) { editingMarkSeq = nil }
        }
        .alert("重命名说话人", isPresented: Binding(
            get: { renamingSpeaker != nil },
            set: { if !$0 { renamingSpeaker = nil } }
        )) {
            TextField("输入说话人姓名（如 张三）", text: $draftSpeakerName)
            Button("保存") {
                if let oldName = renamingSpeaker {
                    store.renameSpeaker(in: directory, from: oldName, to: draftSpeakerName)
                    reload()
                }
                renamingSpeaker = nil
            }
            Button("取消", role: .cancel) { renamingSpeaker = nil }
        } message: {
            if let oldName = renamingSpeaker {
                Text("将本场录音中所有「\(oldName)」的发言批量更名，后续重新生成纪要时会自动使用新名称。")
            }
        }
        .trackDebugPage("meeting_detail_page")
    }

    // MARK: - Top Pill Tab Header (Tingjian v7 Figure 3)

    private func topPillHeader(_ session: MeetingSessionMetadata) -> some View {
        HStack {
            HStack(spacing: 2) {
                ForEach(DetailTab.allCases) { tab in
                    let isSelected = selectedTab == tab
                    let label = (tab == .marks && !session.marks.isEmpty)
                        ? "\(tab.rawValue) \(session.marks.count)"
                        : tab.rawValue
                    Button {
                        withAnimation(.easeInOut(duration: 0.16)) {
                            selectedTab = tab
                        }
                    } label: {
                        Text(label)
                            .font(.system(size: 13.5, weight: isSelected ? .semibold : .medium))
                            .foregroundStyle(isSelected ? HomeSpec.textPrimary : .secondary)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 6.5)
                            .background {
                                if isSelected {
                                    Capsule()
                                        .fill(Color(.systemBackground))
                                        .shadow(color: Color.black.opacity(0.06), radius: 3, x: 0, y: 1)
                                }
                            }
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(3)
            .background(Color(.secondarySystemBackground), in: Capsule())

            Spacer()
        }
        .padding(.horizontal, 18)
        .padding(.top, 6)
        .padding(.bottom, 10)
    }

    // MARK: - Processing / Retry Action Banner

    @ViewBuilder
    private func actionBanner(_ session: MeetingSessionMetadata) -> some View {
        if isProcessing {
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text("正在执行云端转写与 AI 会议纪要生成…")
                    .font(.footnote)
                Spacer()
            }
            .padding(12)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .padding(.horizontal, 18)
            .padding(.bottom, 8)
        } else if session.state == .transcribingFailed
                    || session.state == .recorded
                    || session.state == .transcribing
                    || session.state == .summarizing
                    || (store.activeDirectoryID != directory.id
                        && (session.state == .recording || session.state == .paused || session.state == .finalizing)) {
            VStack(alignment: .leading, spacing: 8) {
                if session.state == .transcribingFailed {
                    Label("转写失败（本地音频已完整保留，可随时重试）", systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.red)
                    if let err = session.lastError, !err.isEmpty {
                        Text(err).font(.caption).foregroundStyle(.secondary)
                    }
                }
                Button {
                    store.retryTranscriptionAndSummary(for: directory)
                } label: {
                    Label(session.state == .transcribingFailed ? "重试转写并生成纪要" : "开始转写并生成纪要",
                          systemImage: "arrow.clockwise")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("meeting.btn.retryTranscription")
            }
            .padding(12)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .padding(.horizontal, 18)
            .padding(.bottom, 8)
        } else if session.state == .summarizingFailed {
            VStack(alignment: .leading, spacing: 8) {
                Label("纪要生成失败，转写原文已保留", systemImage: "exclamationmark.triangle.fill")
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(.orange)
                if let err = session.lastError, !err.isEmpty {
                    Text(err).font(.caption).foregroundStyle(.secondary)
                }
                Button {
                    store.regenerateSummary(for: directory)
                } label: {
                    Label("重新生成会议纪要", systemImage: "sparkles")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
            }
            .padding(12)
            .background(Color.orange.opacity(0.08), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .padding(.horizontal, 18)
            .padding(.bottom, 8)
        }
    }

    @ViewBuilder
    private func tabContent(_ session: MeetingSessionMetadata) -> some View {
        switch selectedTab {
        case .summary:
            summaryTab(session)
        case .transcript:
            transcriptTab(session)
        case .marks:
            marksTab(session)
        }
    }

    // MARK: - Editorial Title Block

    private func documentTitleHeader(_ session: MeetingSessionMetadata) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Button {
                draftTitle = session.title
                renamingTitle = true
            } label: {
                Text(session.title)
                    .font(.system(size: 22, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.plain)

            HStack(spacing: 12) {
                Label(MeetingRecordingStorage.formatTimestamp(ms: session.durationMs), systemImage: "clock")
                Label(session.deviceID, systemImage: "waveform")
                if !session.marks.isEmpty {
                    Label("\(session.marks.count) 重点", systemImage: "flag.fill")
                        .foregroundStyle(.orange)
                }
            }
            .font(.caption.monospacedDigit())
            .foregroundStyle(.secondary)
        }
        .padding(.bottom, 8)
    }

    // MARK: - AI Summary Tab (Tingjian v7 Figure 3)

    private func summaryTab(_ session: MeetingSessionMetadata) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                documentTitleHeader(session)

                if let summaryMarkdown, !summaryMarkdown.isEmpty {
                    let linkedMarkdown = MeetingSummaryComposer.linkifyTimestamps(in: summaryMarkdown)
                    NativeMarkdownBody(
                        markdown: linkedMarkdown,
                        cacheItemID: "meeting-summary-linked-v2-\(directory.id)",
                        cacheRevision: linkedMarkdown.count
                    )
                    .environment(\.openURL, OpenURLAction { url in
                        if let ms = MeetingSummaryComposer.parseSeekURL(url) {
                            seekAndPlay(ms: ms)
                            return .handled
                        }
                        return .systemAction
                    })
                } else {
                    ContentUnavailableView(
                        "尚未生成会议纪要",
                        systemImage: "doc.text.magnifyingglass",
                        description: Text("完成转写后将自动生成结构化纪要，点击正文时间戳即可跳转回听。")
                    )
                    .padding(.top, 28)
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 6)
            .padding(.bottom, 24)
        }
    }

    // MARK: - Bubble-Free Editorial Transcript Tab (Tingjian v7 Figure 4)

    private func transcriptTab(_ session: MeetingSessionMetadata) -> some View {
        Group {
            if let transcript, !transcript.segments.isEmpty {
                let speakers = orderedSpeakers(in: transcript)
                let playingIdx = activeSegmentIndex
                VStack(spacing: 0) {
                    if !speakers.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(speakers, id: \.self) { speaker in
                                    let tint = speakerColor(for: speaker, ordered: speakers)
                                    Button {
                                        renamingSpeaker = speaker
                                        draftSpeakerName = speaker
                                    } label: {
                                        HStack(spacing: 5) {
                                            Circle()
                                                .fill(tint)
                                                .frame(width: 6, height: 6)
                                            Text(speaker)
                                                .font(.caption.weight(.medium))
                                                .foregroundStyle(HomeSpec.textPrimary)
                                            Image(systemName: "pencil")
                                                .font(.system(size: 9))
                                                .foregroundStyle(.secondary)
                                        }
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 5)
                                        .background(Color(.secondarySystemBackground), in: Capsule())
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(.horizontal, 18)
                            .padding(.vertical, 6)
                        }
                    }

                    ScrollViewReader { proxy in
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 18) {
                                documentTitleHeader(session)

                                ForEach(Array(transcript.segments.enumerated()), id: \.offset) { idx, seg in
                                    let isActive = playingIdx == idx && player.isPlaying
                                    let spkTint: Color = seg.speaker.map { speakerColor(for: $0, ordered: speakers) } ?? .secondary
                                    let nearMark = session.marks.contains { mark in
                                        let m = UInt64(mark.tsMs)
                                        return m >= (seg.startMs > 5_000 ? seg.startMs - 5_000 : 0) && m <= seg.endMs + 5_000
                                    }

                                    VStack(alignment: .leading, spacing: 5) {
                                        HStack(spacing: 8) {
                                            if let speaker = seg.speaker, !speaker.isEmpty {
                                                Button {
                                                    renamingSpeaker = speaker
                                                    draftSpeakerName = speaker
                                                } label: {
                                                    Text(speaker)
                                                        .font(.system(size: 13, weight: .semibold))
                                                        .foregroundStyle(spkTint)
                                                }
                                                .buttonStyle(.plain)
                                            }
                                            Text(MeetingRecordingStorage.formatTimestamp(ms: seg.startMs))
                                                .font(.system(size: 12, design: .monospaced))
                                                .foregroundStyle(isActive ? Color.accentColor : .secondary)
                                            if nearMark {
                                                Image(systemName: "flag.fill")
                                                    .font(.system(size: 10))
                                                    .foregroundStyle(.orange)
                                            }
                                            Spacer()
                                        }

                                        Text(seg.text)
                                            .font(.system(size: 15.5))
                                            .foregroundStyle(isActive ? Color.accentColor : HomeSpec.textPrimary)
                                            .lineSpacing(5)
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                    .padding(.vertical, isActive ? 8 : 2)
                                    .padding(.horizontal, isActive ? 10 : 0)
                                    .background(
                                        isActive ? Color.accentColor.opacity(0.08) : Color.clear,
                                        in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    )
                                    .contentShape(Rectangle())
                                    .onTapGesture {
                                        seekAndPlay(ms: seg.startMs)
                                    }
                                    .id("seg-\(idx)")
                                }
                            }
                            .padding(.horizontal, 20)
                            .padding(.top, 6)
                            .padding(.bottom, 24)
                        }
                        .onChange(of: playingIdx) { _, newIdx in
                            guard let newIdx, player.isPlaying else { return }
                            withAnimation(.easeInOut(duration: 0.25)) {
                                proxy.scrollTo("seg-\(newIdx)", anchor: .center)
                            }
                        }
                    }
                }
            } else {
                ContentUnavailableView(
                    "暂无转写文本",
                    systemImage: "text.alignleft",
                    description: Text("点击上方按钮进行云端转写。")
                )
            }
        }
    }

    // MARK: - Marks Tab

    private func marksTab(_ session: MeetingSessionMetadata) -> some View {
        Group {
            if session.marks.isEmpty {
                ContentUnavailableView(
                    "本次会议无重点标记",
                    systemImage: "flag",
                    description: Text("录音过程中点击「重点打点」或硬件触发后会记录在这里。")
                )
            } else {
                ScrollView {
                    LazyVStack(spacing: 10) {
                        ForEach(Array(session.marks.enumerated()), id: \.element.seq) { idx, mark in
                            HStack(spacing: 12) {
                                Button {
                                    seekAndPlay(ms: UInt64(mark.tsMs))
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack(spacing: 6) {
                                            Image(systemName: "flag.fill")
                                                .font(.caption)
                                                .foregroundStyle(.orange)
                                            Text("重点 #\(idx + 1)")
                                                .font(.subheadline.weight(.semibold))
                                                .foregroundStyle(HomeSpec.textPrimary)
                                            Text(MeetingRecordingStorage.formatTimestamp(ms: UInt64(mark.tsMs)))
                                                .font(.caption.monospacedDigit().weight(.medium))
                                                .foregroundStyle(Color.accentColor)
                                        }
                                        Text(mark.note.isEmpty ? "点击回听该位置，右侧可补充备注" : mark.note)
                                            .font(.footnote)
                                            .foregroundStyle(mark.note.isEmpty ? .secondary : HomeSpec.textPrimary)
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                }
                                .buttonStyle(.plain)

                                Button {
                                    editingMarkSeq = mark.seq
                                    draftMarkNote = mark.note
                                } label: {
                                    Image(systemName: "pencil")
                                        .font(.footnote.weight(.medium))
                                        .foregroundStyle(HomeSpec.textPrimary)
                                        .frame(width: 32, height: 32)
                                        .background(Color(.systemBackground), in: Circle())
                                        .frame(minWidth: 44, minHeight: 44)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel(NativeText("编辑重点备注", "Edit bookmark note"))
                            }
                            .padding(14)
                            .background(Color(.secondarySystemBackground).opacity(0.7), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        }
                    }
                    .padding(.horizontal, 18)
                    .padding(.top, 8)
                    .padding(.bottom, 24)
                }
            }
        }
    }

    // MARK: - Minimal Pro Audio Player Footer (Tingjian v7 Figure 5)

    private func minimalProPlayerBar(_ session: MeetingSessionMetadata) -> some View {
        let totalSec = max(1.0, player.durationSec)
        let rateLabel: String = {
            let r = player.playbackRate
            return r == floor(r) ? String(format: "%.1fx", r) : String(format: "%.2gx", r)
        }()

        return VStack(spacing: 8) {
            if let error = player.playbackError {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(.orange)
            }

            // Thin interactive scrubber with orange mark ticks
            GeometryReader { geo in
                let width = max(1, geo.size.width)
                let progress = min(max(0, player.currentTimeSec / totalSec), 1.0)
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(Color.primary.opacity(0.10))
                        .frame(height: 3.5)

                    Capsule()
                        .fill(HomeSpec.textPrimary)
                        .frame(width: width * progress, height: 3.5)

                    // Orange ticks for bookmarked moments
                    ForEach(session.marks, id: \.seq) { mark in
                        let frac = min(max(0, (Double(mark.tsMs) / 1000.0) / totalSec), 1.0)
                        Capsule()
                            .fill(Color.orange)
                            .frame(width: 3, height: 9)
                            .offset(x: max(0, width * frac - 1.5))
                    }

                    Circle()
                        .fill(HomeSpec.textPrimary)
                        .frame(width: 11, height: 11)
                        .offset(x: max(0, min(width - 11, width * progress - 5.5)))
                }
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            let frac = min(max(0, value.location.x / width), 1.0)
                            let targetMs = UInt64(frac * totalSec * 1000.0)
                            player.load(url: directory.audioURL, fallbackDurationMs: session.durationMs)
                            player.seek(toMs: targetMs, autoPlay: player.isPlaying)
                        }
                )
            }
            .frame(height: 18)

            // Tingjian v7 Figure 5 control row: 1.0x · ↺15 · ▶/❚❚ · ↻15 · stacked time
            HStack {
                Button {
                    player.cyclePlaybackRate()
                } label: {
                    Text(rateLabel)
                        .font(.system(size: 13, weight: .semibold, design: .monospaced))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(minWidth: 46, minHeight: 44, alignment: .leading)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("切换播放倍速，当前 \(rateLabel)", "Playback speed \(rateLabel)"))
                .accessibilityIdentifier("meeting.player.rate")

                Spacer()

                Button {
                    player.load(url: directory.audioURL, fallbackDurationMs: session.durationMs)
                    player.skip(bySeconds: -15)
                } label: {
                    Image(systemName: "gobackward.15")
                        .font(.system(size: 19, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("快退 15 秒", "Skip back 15 seconds"))

                Spacer()

                Button {
                    player.load(url: directory.audioURL, fallbackDurationMs: session.durationMs)
                    player.togglePlayPause()
                } label: {
                    Group {
                        if player.isPreparing {
                            ProgressView()
                                .controlSize(.small)
                        } else {
                            Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 22, weight: .semibold))
                                .foregroundStyle(HomeSpec.textPrimary)
                        }
                    }
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(player.isPlaying ? NativeText("暂停播放", "Pause playback") : NativeText("播放录音", "Play recording"))
                .accessibilityIdentifier("meeting.player.toggle")

                Spacer()

                Button {
                    player.load(url: directory.audioURL, fallbackDurationMs: session.durationMs)
                    player.skip(bySeconds: 15)
                } label: {
                    Image(systemName: "goforward.15")
                        .font(.system(size: 19, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("快进 15 秒", "Skip forward 15 seconds"))

                Spacer()

                // Stacked current / total timestamps (matching Tingjian Figure 5 right side)
                VStack(alignment: .trailing, spacing: 1) {
                    Text(MeetingRecordingStorage.formatTimestamp(ms: UInt64(max(0, player.currentTimeSec * 1000.0))))
                        .font(.system(size: 11, weight: .semibold, design: .monospaced))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(MeetingRecordingStorage.formatTimestamp(ms: UInt64(max(0, player.durationSec * 1000.0))))
                        .font(.system(size: 10.5, design: .monospaced))
                        .foregroundStyle(.secondary)
                }
                .frame(minWidth: 46, alignment: .trailing)
            }
        }
        .padding(.horizontal, 20)
        .padding(.top, 10)
        .padding(.bottom, 12)
        .background(Color(.secondarySystemBackground).opacity(0.65))
        .overlay(alignment: .top) {
            Divider().opacity(0.5)
        }
    }

    private func seekAndPlay(ms: UInt64) {
        let durationMs = session?.durationMs ?? 0
        player.load(url: directory.audioURL, fallbackDurationMs: durationMs)
        player.seek(toMs: ms, autoPlay: true)
    }

    private func reload() {
        session = try? store.storage.loadSession(in: directory)
        transcript = try? store.storage.loadTranscript(in: directory)
        summaryMarkdown = try? store.storage.loadSummary(in: directory)
        if let session {
            player.load(url: directory.audioURL, fallbackDurationMs: session.durationMs)
        }
    }
}
