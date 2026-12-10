// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Meeting library mutations, Volcengine streaming ASR, and post-recording transcription/summary pipeline.

import Foundation
import PhoneDSH
import PhoneDSHBLE
import ProbeKit
import UIKit

extension MeetingRecordingStore {
    // MARK: - Meetings Library & Pipeline

    func refreshMeetings() {
        let isoFrac = ISO8601DateFormatter()
        isoFrac.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let isoPlain = ISO8601DateFormatter()
        isoPlain.formatOptions = [.withInternetDateTime]

        let entries = storage.listMeetings()
        meetings = entries.map { dir, session in
            let hasTranscript = FileManager.default.fileExists(atPath: dir.transcriptURL.path)
            let hasSummary = FileManager.default.fileExists(atPath: dir.summaryURL.path)
            let summaryPreview = Self.extractSummaryPreview(dir: dir, hasSummary: hasSummary, hasTranscript: hasTranscript, storage: storage)
            let speakerCount: Int = {
                guard hasTranscript, let t = try? storage.loadTranscript(in: dir) else { return 0 }
                return Set(t.segments.compactMap { $0.speaker }.filter { !$0.isEmpty }).count
            }()
            let parsedDate = isoFrac.date(from: session.startedAt) ?? isoPlain.date(from: session.startedAt)
            return MeetingRecordItem(
                directory: dir,
                session: session,
                hasTranscript: hasTranscript,
                hasSummary: hasSummary,
                summaryPreview: summaryPreview,
                speakerCount: speakerCount,
                startedDate: parsedDate
            )
        }
    }

    func renameMeetingTitle(in directory: MeetingDirectory, to rawTitle: String) {
        let trimmed = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, var session = try? storage.loadSession(in: directory) else { return }
        session.title = trimmed
        try? storage.saveSession(session, in: directory)
        refreshMeetings()
    }

    static func extractSummaryPreview(
        dir: MeetingDirectory,
        hasSummary: Bool,
        hasTranscript: Bool,
        storage: MeetingRecordingStorage
    ) -> String? {
        if hasSummary, let md = try? storage.loadSummary(in: dir) {
            let lines = md.components(separatedBy: .newlines)
            for key in ["一句话核心结论", "核心主题"] {
                if let match = lines.first(where: { $0.contains(key) }) {
                    let cleaned = match
                        .replacingOccurrences(of: "**", with: "")
                        .replacingOccurrences(of: #"^[\-\*\s]*"#, with: "", options: .regularExpression)
                        .replacingOccurrences(of: "\(key)：", with: "")
                        .replacingOccurrences(of: "\(key):", with: "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    if !cleaned.isEmpty { return cleaned }
                }
            }
            for line in lines {
                let t = line.trimmingCharacters(in: .whitespacesAndNewlines)
                if t.isEmpty || t.hasPrefix("#") || t.hasPrefix("|") || t.hasPrefix("---") { continue }
                let cleaned = t.replacingOccurrences(of: "**", with: "")
                    .replacingOccurrences(of: #"^[\-\*\d\.\s]+"#, with: "", options: .regularExpression)
                if cleaned.count >= 8 { return cleaned }
            }
        }
        if hasTranscript, let transcript = try? storage.loadTranscript(in: dir) {
            let joined = transcript.segments.prefix(4).map(\.text).joined(separator: " ")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !joined.isEmpty { return joined }
        }
        return nil
    }

    func saveASRSettings(baseURL: String, model: String, language: String, apiKey: String?, clearAPIKey: Bool) {
        MeetingASRSettings.save(baseURLString: baseURL, model: model, language: language, apiKey: apiKey, clearAPIKey: clearAPIKey)
        asrSettings = MeetingASRSettings.load()
    }

    func reloadASRSettings() {
        asrSettings = MeetingASRSettings.load()
    }

    func updateMarkNote(in directory: MeetingDirectory, markSeq: UInt32, note: String) {
        guard var session = try? storage.loadSession(in: directory) else { return }
        if let idx = session.marks.firstIndex(where: { $0.seq == markSeq }) {
            session.marks[idx].note = note
            try? storage.saveSession(session, in: directory)
            refreshMeetings()
        }
    }

    /// Renames a diarized speaker label across all segments of a meeting's `transcript.json`
    /// (e.g. Volcengine `Speaker 1` -> `张三`) so both the transcript view and future
    /// regenerated summaries use the real participant name.
    func renameSpeaker(in directory: MeetingDirectory, from oldName: String, to rawNewName: String) {
        let newName = rawNewName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !newName.isEmpty, newName != oldName else { return }
        guard var transcript = try? storage.loadTranscript(in: directory) else { return }
        var changed = false
        for idx in transcript.segments.indices {
            if transcript.segments[idx].speaker == oldName {
                transcript.segments[idx].speaker = newName
                changed = true
            }
        }
        guard changed else { return }
        try? storage.saveTranscript(transcript, in: directory)
        statusMessage = "已将「\(oldName)」更名为「\(newName)」，可点击「重新生成纪要」同步人名"
        refreshMeetings()
    }

    func deleteMeeting(_ item: MeetingRecordItem) {
        try? storage.deleteMeeting(in: item.directory)
        dockTrackedMeetings.removeValue(forKey: item.id)
        sessionTimelineMeetingIDs.removeAll { $0 == item.id }
        liveFallbackUtterances.removeValue(forKey: item.id)
        liveFallbackGapMs.removeValue(forKey: item.id)
        DockVisibilityTracker.shared.clearMeeting(item.id)
        refreshMeetings()
    }

    func retryTranscriptionAndSummary(for directory: MeetingDirectory, forceRetranscribe: Bool = false) {
        let id = directory.id
        guard !processingMeetingIDs.contains(id) else { return }
        processingMeetingIDs.insert(id)
        DockVisibilityTracker.shared.clearMeeting(id)
        errorMessage = nil
        let startedAt = Date()
        let initialSession = try? storage.loadSession(in: directory)
        let initialTitle = initialSession?.title ?? "会议录音"
        recordTrackedMeeting(MeetingDockSnapshot(
            meetingID: id,
            title: initialTitle,
            phase: .processing(stage: .transcribing, startedAt: startedAt)
        ))

        let pipelineTask = Task { [weak self] in
            guard let self else { return }
            var currentStage: MeetingProcessingStage = .transcribing
            // P1-B: Request iOS background execution window; on expiration, cancel the pipeline
            // Task FIRST so it can never overwrite the failed state with a racing commit.
            var bgTaskID: UIBackgroundTaskIdentifier = .invalid
            bgTaskID = UIApplication.shared.beginBackgroundTask(withName: "MeetingPipeline-\(id)") { [weak self] in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.activePipelineTasks[id]?.cancel()
                    self.backgroundExpiredDirectories[id] = directory
                    if var session = try? self.storage.loadSession(in: directory),
                       session.state == .transcribing || session.state == .summarizing {
                        session.state = (session.state == .transcribing) ? .transcribingFailed : .summarizingFailed
                        session.lastError = "后台执行时间已到，回到前台后将自动重试"
                        try? self.storage.saveSession(session, in: directory)
                    }
                    let latestTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                    self.recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: id,
                        title: latestTitle,
                        phase: .failed(stage: currentStage, at: Date())
                    ))
                    if bgTaskID != .invalid {
                        UIApplication.shared.endBackgroundTask(bgTaskID)
                        bgTaskID = .invalid
                    }
                }
            }
            defer {
                self.activePipelineTasks.removeValue(forKey: id)
                self.processingMeetingIDs.remove(id)
                self.refreshMeetings()
                if bgTaskID != .invalid {
                    UIApplication.shared.endBackgroundTask(bgTaskID)
                    bgTaskID = .invalid
                }
            }
            do {
                var usedLiveFallback = false
                let existingTranscript = try? self.storage.loadTranscript(in: directory)
                // P1-A: Only reuse on-disk transcript.json when it was atomically produced by
                // Flash ASR (`source == .flashDiarized`) and is non-empty. A live-streaming
                // fallback (`source == .streamingFallback`) is NEVER reused so retries always
                // upgrade to full speaker-diarized Flash ASR.
                let canReuseFlash = !forceRetranscribe && (existingTranscript?.isReusableFlashTranscript ?? false)
                if !canReuseFlash {
                    do {
                        let asrConfig = try self.resolveASRConfiguration()
                        let asrClient = WhisperMeetingASRClient(configuration: asrConfig)
                        let pipeline = MeetingTranscriptionPipeline(
                            storage: self.storage,
                            chunker: MeetingAudioChunker(
                                maxChunkBytes: asrConfig.maxChunkBytes,
                                maxChunkDurationMs: asrConfig.maxChunkDurationMs
                            ),
                            transcriber: asrClient
                        )
                        do {
                            _ = try await pipeline.transcribe(directory: directory, language: asrConfig.language)
                        } catch {
                            guard !Task.isCancelled else { return }
                            // P2: Retry Flash ASR once before falling back to live utterances or failing.
                            try? await Task.sleep(for: .milliseconds(1500))
                            guard !Task.isCancelled else { return }
                            _ = try await pipeline.transcribe(directory: directory, language: asrConfig.language)
                        }
                    } catch let asrError {
                        guard !Task.isCancelled else { return }
                        // P2: If Flash ASR fails twice and live streaming utterances cover enough of
                        // the recording, degrade gracefully to live-transcript summary (no diarization).
                        let durationMs = (try? self.storage.loadSession(in: directory).durationMs) ?? initialSession?.durationMs ?? 0
                        if let fallback = self.buildEligibleLiveFallbackTranscript(
                            meetingID: id,
                            durationMs: durationMs,
                            language: self.asrSettings.language
                        ) {
                            try self.storage.saveTranscript(fallback, in: directory)
                            usedLiveFallback = true
                        } else {
                            throw asrError
                        }
                    }
                }
                guard !Task.isCancelled else { return }
                let fallbackGapMs = self.liveFallbackGapMs.removeValue(forKey: id) ?? 0
                self.liveFallbackUtterances.removeValue(forKey: id)
                self.refreshMeetings()

                // Guard against empty ASR output (e.g. silent/brief clip) so LLM never produces
                // a bogus "未提及（无转写文本可供判断）" summary.
                let verifiedTranscript = try? self.storage.loadTranscript(in: directory)
                guard let verifiedTranscript, !verifiedTranscript.segments.isEmpty else {
                    if var session = try? self.storage.loadSession(in: directory) {
                        session.state = .transcribingFailed
                        session.lastError = "未识别到有效语音内容"
                        try? self.storage.saveSession(session, in: directory)
                    }
                    self.errorMessage = "未识别到有效语音内容"
                    let latestTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                    self.recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: id,
                        title: latestTitle,
                        phase: .failed(stage: .transcribing, at: Date())
                    ))
                    return
                }

                if let modelConfig = await self.resolveSummaryModelConfiguration() {
                    guard !Task.isCancelled else { return }
                    currentStage = .summarizing
                    let latestTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                    self.recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: id,
                        title: latestTitle,
                        phase: .processing(stage: .summarizing, startedAt: startedAt)
                    ))
                    let composer = MeetingSummaryComposer(
                        storage: self.storage,
                        model: HTTPMetadataMeetingSummaryModel(configuration: modelConfig)
                    )
                    let summaryMarkdown = try await composer.compose(directory: directory)
                    guard !Task.isCancelled else { return }
                    if usedLiveFallback {
                        let gapNote = fallbackGapMs >= 1_000
                            ? "，且实时字幕期间约有 \(fallbackGapMs / 1_000) 秒重连缺口"
                            : ""
                        let annotated = summaryMarkdown.trimmingCharacters(in: .whitespacesAndNewlines)
                            + "\n\n> 注：本次纪要基于实时转写生成，未做说话人分离\(gapNote)。\n"
                        try? self.storage.saveSummary(annotated, in: directory)
                    }
                }
                guard !Task.isCancelled else { return }
                let finalTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                self.recordTrackedMeeting(MeetingDockSnapshot(
                    meetingID: id,
                    title: finalTitle,
                    phase: .ready(at: Date())
                ))
            } catch {
                guard !Task.isCancelled else { return }
                self.errorMessage = error.localizedDescription
                let latestTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                self.recordTrackedMeeting(MeetingDockSnapshot(
                    meetingID: id,
                    title: latestTitle,
                    phase: .failed(stage: currentStage, at: Date())
                ))
            }
        }
        activePipelineTasks[id] = pipelineTask
    }

    func buildEligibleLiveFallbackTranscript(
        meetingID: String,
        durationMs: UInt64,
        language: String
    ) -> MeetingTranscript? {
        guard let utterances = liveFallbackUtterances[meetingID], !utterances.isEmpty else {
            return nil
        }
        let segments = utterances.compactMap { utt -> MeetingTranscriptSegment? in
            let cleaned = utt.text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !cleaned.isEmpty else { return nil }
            return MeetingTranscriptSegment(
                startMs: utt.startMs,
                endMs: max(utt.endMs, utt.startMs),
                speaker: nil,
                text: cleaned
            )
        }
        guard !segments.isEmpty else { return nil }
        let totalChars = segments.reduce(0) { $0 + $1.text.count }
        guard totalChars >= 6 else { return nil }
        if durationMs >= 15_000 {
            let sumSegmentMs = segments.reduce(UInt64(0)) { partial, seg in
                partial + (seg.endMs > seg.startMs ? seg.endMs - seg.startMs : 0)
            }
            if sumSegmentMs > 0 {
                let coverageRatio = Double(sumSegmentMs) / Double(durationMs)
                guard coverageRatio >= 0.6 else { return nil }
            } else {
                let estimatedSpokenCoverage = Double(totalChars) / max(1.0, Double(durationMs) / 1000.0 * 1.5)
                guard estimatedSpokenCoverage >= 0.6 else { return nil }
            }
        }
        return MeetingTranscript(
            language: language.isEmpty ? "zh" : language,
            segments: segments,
            source: .streamingFallback,
            schemaVersion: 1
        )
    }

    func regenerateSummary(for directory: MeetingDirectory) {
        let id = directory.id
        guard !processingMeetingIDs.contains(id) else { return }
        processingMeetingIDs.insert(id)
        DockVisibilityTracker.shared.clearMeeting(id)
        errorMessage = nil
        let startedAt = Date()
        let initialTitle = (try? storage.loadSession(in: directory).title) ?? "会议录音"
        recordTrackedMeeting(MeetingDockSnapshot(
            meetingID: id,
            title: initialTitle,
            phase: .processing(stage: .summarizing, startedAt: startedAt)
        ))

        let summaryTask = Task { [weak self] in
            guard let self else { return }
            var bgTaskID: UIBackgroundTaskIdentifier = .invalid
            bgTaskID = UIApplication.shared.beginBackgroundTask(withName: "MeetingSummary-\(id)") { [weak self] in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.activePipelineTasks[id]?.cancel()
                    self.backgroundExpiredDirectories[id] = directory
                    if var session = try? self.storage.loadSession(in: directory), session.state == .summarizing {
                        session.state = .summarizingFailed
                        session.lastError = "后台执行时间已到，回到前台后将自动重试"
                        try? self.storage.saveSession(session, in: directory)
                    }
                    self.recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: id,
                        title: initialTitle,
                        phase: .failed(stage: .summarizing, at: Date())
                    ))
                    if bgTaskID != .invalid {
                        UIApplication.shared.endBackgroundTask(bgTaskID)
                        bgTaskID = .invalid
                    }
                }
            }
            defer {
                self.activePipelineTasks.removeValue(forKey: id)
                self.processingMeetingIDs.remove(id)
                self.refreshMeetings()
                if bgTaskID != .invalid {
                    UIApplication.shared.endBackgroundTask(bgTaskID)
                    bgTaskID = .invalid
                }
            }
            guard let modelConfig = await self.resolveSummaryModelConfiguration() else {
                guard !Task.isCancelled else { return }
                self.errorMessage = "请先在「模型服务」中配置大模型 API Key 后再生成会议纪要"
                self.recordTrackedMeeting(MeetingDockSnapshot(
                    meetingID: id,
                    title: initialTitle,
                    phase: .failed(stage: .summarizing, at: Date())
                ))
                return
            }
            do {
                let composer = MeetingSummaryComposer(
                    storage: self.storage,
                    model: HTTPMetadataMeetingSummaryModel(configuration: modelConfig)
                )
                _ = try await composer.compose(directory: directory)
                guard !Task.isCancelled else { return }
                let finalTitle = (try? self.storage.loadSession(in: directory).title) ?? initialTitle
                self.recordTrackedMeeting(MeetingDockSnapshot(
                    meetingID: id,
                    title: finalTitle,
                    phase: .ready(at: Date())
                ))
            } catch {
                guard !Task.isCancelled else { return }
                self.errorMessage = error.localizedDescription
                self.recordTrackedMeeting(MeetingDockSnapshot(
                    meetingID: id,
                    title: initialTitle,
                    phase: .failed(stage: .summarizing, at: Date())
                ))
            }
        }
        activePipelineTasks[id] = summaryTask
    }

    // MARK: - Volcengine SAUC v3 Real-Time Streaming ASR (with 4-min rotation & auto-reconnect)

    func setLiveCaptionHealth(_ next: LiveCaptionHealth, at now: Date = Date()) {
        guard next != liveCaptionHealth else { return }
        if next == .reconnecting {
            if streamingDisconnectedAt == nil {
                streamingDisconnectedAt = now
            }
        } else if let since = streamingDisconnectedAt {
            accumulatedStreamingGapMs += UInt64(max(0, now.timeIntervalSince(since) * 1000.0))
            streamingDisconnectedAt = nil
        }
        liveCaptionHealth = next
    }

    func startLiveStreamingASRIfConfigured() {
        stopLiveStreamingASR(clearDisplay: true)
        guard let baseURL = URL(string: asrSettings.baseURLString.trimmingCharacters(in: .whitespacesAndNewlines)),
              let apiKey = MeetingASRSettings.loadAPIKey(),
              let config = VolcengineStreamingConfiguration.from(
                  baseURL: baseURL,
                  apiKey: apiKey,
                  model: asrSettings.model,
                  language: asrSettings.language
              ) else {
            liveStreamStatus = nil
            setLiveCaptionHealth(.unavailable)
            return
        }

        let (packetStream, continuation) = AsyncStream<StreamingAudioChunk>.makeStream(bufferingPolicy: .bufferingNewest(200))
        self.streamingPacketContinuation = continuation
        self.priorSegmentUtterances = []
        self.fullPriorSegmentUtterances = []
        self.currentSegmentUtterances = []
        self.accumulatedStreamingGapMs = 0
        self.streamingDisconnectedAt = nil
        self.isLiveStreamingASR = true
        self.setLiveCaptionHealth(.healthy)
        self.liveStreamStatus = "火山流式实时字幕已连接"

        streamingPumpTask = Task { [weak self] in
            guard let self else { return }
            var active = await self.openFreshStreamingSegment(config: config)
            var lastReconnectAttempt = Date.distantPast
            // Rotate proactively after 4 min during a pause (or hard-rotate at 5 min) so
            // Volcengine SAUC v3 never accumulates giant utterance payloads or hits session limits.
            let softRotateSec: TimeInterval = 240
            let hardRotateSec: TimeInterval = 300

            for await chunk in packetStream {
                if Task.isCancelled { break }
                let now = Date()
                let age = now.timeIntervalSince(active.startedAt)
                let stillUp = await active.session.isConnected()

                if !stillUp {
                    self.setLiveCaptionHealth(.reconnecting, at: now)
                    if now.timeIntervalSince(lastReconnectAttempt) >= 2.0 {
                        lastReconnectAttempt = now
                        await active.session.stop()
                        active = await self.openFreshStreamingSegment(config: config)
                    } else {
                        continue
                    }
                } else {
                    let shouldRotate = age >= hardRotateSec || (age >= softRotateSec && self.livePartialText.isEmpty)
                    if shouldRotate {
                        let oldSession = active.session
                        Task { await oldSession.finish() }
                        active = await self.openFreshStreamingSegment(config: config)
                    }
                }
                switch chunk {
                case .opus(let packet):
                    await active.session.appendOpusPacket(packet)
                case .pcm16(let pcm):
                    await active.session.appendPCM16(pcm)
                }
            }
            await active.session.finish()
        }
    }

    func openFreshStreamingSegment(
        config: VolcengineStreamingConfiguration
    ) async -> (session: VolcengineStreamingASRSession, gen: UInt64, startedAt: Date) {
        self.streamingGeneration &+= 1
        let gen = self.streamingGeneration
        if !self.currentSegmentUtterances.isEmpty {
            self.fullPriorSegmentUtterances.append(contentsOf: self.currentSegmentUtterances)
            self.priorSegmentUtterances.append(contentsOf: self.currentSegmentUtterances)
            if self.priorSegmentUtterances.count > 48 {
                self.priorSegmentUtterances.removeFirst(self.priorSegmentUtterances.count - 48)
            }
            self.currentSegmentUtterances = []
        }
        let session = VolcengineStreamingASRSession(
            configuration: config,
            onUpdate: { [weak self] update in
                Task { @MainActor [weak self] in
                    guard let self, self.streamingGeneration == gen else { return }
                    self.setLiveCaptionHealth(.healthy)
                    self.applyLiveStreamingUpdate(update)
                }
            },
            onError: { [weak self] message in
                Task { @MainActor [weak self] in
                    guard let self, self.streamingGeneration == gen else { return }
                    self.setLiveCaptionHealth(.reconnecting)
                    self.liveStreamStatus = "流式重连中（\(message)）"
                }
            }
        )
        self.streamingASR = session
        self.isLiveStreamingASR = true
        self.liveStreamStatus = "火山流式实时字幕已连接"
        await session.start()
        return (session, gen, Date())
    }

    func applyLiveStreamingUpdate(_ update: VolcengineStreamingUpdate) {
        let prevCount = currentSegmentUtterances.count
        let prevLastText = currentSegmentUtterances.last?.text
        let captionSession = activeCaptionSessionID
        if !update.committedUtterances.isEmpty {
            currentSegmentUtterances = update.committedUtterances
            liveCommittedUtterances = priorSegmentUtterances + currentSegmentUtterances
            if let captionSession {
                if update.committedUtterances.count > prevCount {
                    for utt in update.committedUtterances.dropFirst(prevCount) {
                        LiveVoiceCaptionStore.shared.commit(
                            text: utt.text,
                            for: captionSession,
                            direction: .input,
                            sourceLabel: "会议转写",
                            speaker: utt.speaker
                        )
                    }
                } else if let latestUtt = update.committedUtterances.last, latestUtt.text != prevLastText {
                    // `enable_nonstream: true` revises the latest definite sentence in place; push the updated text!
                    LiveVoiceCaptionStore.shared.commit(
                        text: latestUtt.text,
                        for: captionSession,
                        direction: .input,
                        sourceLabel: "会议转写",
                        speaker: latestUtt.speaker
                    )
                }
            }
        }
        livePartialText = update.partialText
        if let captionSession, !update.partialText.isEmpty {
            LiveVoiceCaptionStore.shared.updatePartial(
                text: update.partialText,
                for: captionSession,
                direction: .input,
                sourceLabel: "会议转写"
            )
        } else if let captionSession, update.partialText.isEmpty {
            LiveVoiceCaptionStore.shared.clearPartial(for: captionSession)
        }
    }

    func stopLiveStreamingASR(clearDisplay: Bool = false) {
        streamingGeneration &+= 1
        streamingPacketContinuation?.finish()
        streamingPacketContinuation = nil
        let oldSession = streamingASR
        streamingASR = nil
        streamingPumpTask?.cancel()
        streamingPumpTask = nil
        if let oldSession {
            Task { await oldSession.finish() }
        }
        isLiveStreamingASR = false
        liveCaptionHealth = .unavailable
        if clearDisplay {
            livePartialText = ""
            priorSegmentUtterances = []
            fullPriorSegmentUtterances = []
            currentSegmentUtterances = []
            liveCommittedUtterances = []
            liveStreamStatus = nil
        }
    }

    func resolveASRConfiguration() throws -> WhisperMeetingASRConfiguration {
        let raw = asrSettings.baseURLString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, let url = URL(string: raw) else {
            throw MeetingASRError.invalidConfiguration("请先在右上角「转写设置」中填写 Whisper/OpenAI 兼容 ASR 服务地址")
        }
        return WhisperMeetingASRConfiguration(
            baseURL: url,
            apiKey: MeetingASRSettings.loadAPIKey(),
            model: asrSettings.model,
            language: asrSettings.language
        )
    }

    func resolveSummaryModelConfiguration() async -> MeetingSummaryModelConfiguration? {
        let settings = PhoneModelProviderSettings.shared
        guard let profile = try? settings.load().selected,
              let url = URL(string: profile.baseURL), !profile.model.isEmpty else {
            return nil
        }
        var key = (try? settings.apiKey(for: profile.id)) ?? nil
        if key == nil || key?.isEmpty == true {
            key = try? await TonoAccountSession.shared.accessToken()
        }
        return MeetingSummaryModelConfiguration(
            baseURL: url,
            apiKey: key,
            model: profile.model
        )
    }
}
