// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Direct audio capture (system mic, Omi BLE, OpenDevice LAN) and crash-consistent cold-start recovery.

import AVFoundation
import Foundation
import PhoneDSH
import PhoneDSHBLE
import ProbeKit

extension MeetingRecordingStore {
    func stopLANAudioStream() {
        activeLANAudioClient?.stop()
        activeLANAudioClient = nil
        activeLANAudioSession?.invalidateAndCancel()
        activeLANAudioSession = nil
        activeLANAudioDelegate = nil
    }

    /// P0-2 Crash-consistent cold-start recovery:
    /// - `.recording` / `.paused` / `.finalizing`: validates & truncates `audio.opus` to the last
    ///   CRC-32-verified Ogg page, appends a valid RFC 3533 EOS page if missing, and ONLY promotes
    ///   to `.recorded` when >= 1 valid audio page exists (never auto-triggers cloud ASR).
    /// - `.transcribing`: resets interrupted ASR to `.recorded` so user can retry cleanly.
    /// - `.summarizing`: if a valid non-empty `transcript.json` exists without `summary.md`,
    ///   normalizes to `.summarizingFailed` and returns it for clean auto-resume.
    @discardableResult
    func recoverOrphanedRecordingsOnColdStart() -> [MeetingDirectory] {
        let nowISO = ISO8601DateFormatter().string(from: Date())
        var interruptedSummaries: [MeetingDirectory] = []
        for (dir, var session) in storage.listMeetings() {
            switch session.state {
            case .recording, .paused, .finalizing:
                guard FileManager.default.fileExists(atPath: dir.audioURL.path) else {
                    session.state = .transcribingFailed
                    session.lastError = "录音异常中断，本地音频文件缺失"
                    try? storage.saveSession(session, in: dir)
                    continue
                }
                if let repair = try? MeetingOggOpusDemuxer.repairOrphanedStream(at: dir.audioURL),
                   repair.validAudioPages > 0 {
                    session.state = .recorded
                    if repair.repairedDurationMs > session.durationMs {
                        session.durationMs = repair.repairedDurationMs
                    }
                    if session.endedAt == nil {
                        session.endedAt = nowISO
                    }
                    session.lastError = nil
                    try? storage.saveSession(session, in: dir)
                } else {
                    session.state = .transcribingFailed
                    session.lastError = "录音异常中断，未落盘有效音频数据"
                    try? storage.saveSession(session, in: dir)
                }

            case .transcribing:
                session.state = .recorded
                session.lastError = "上次转写时应用中断，请点击重试"
                try? storage.saveSession(session, in: dir)

            case .summarizing:
                if FileManager.default.fileExists(atPath: dir.summaryURL.path) {
                    session.state = .summarized
                    session.lastError = nil
                    try? storage.saveSession(session, in: dir)
                } else if let t = try? storage.loadTranscript(in: dir), !t.segments.isEmpty {
                    session.state = .summarizingFailed
                    session.lastError = "上次生成纪要时应用中断"
                    try? storage.saveSession(session, in: dir)
                    interruptedSummaries.append(dir)
                } else {
                    session.state = .recorded
                    session.lastError = nil
                    try? storage.saveSession(session, in: dir)
                }

            default:
                break
            }
        }
        return interruptedSummaries
    }

    func startDirectRecording(source: MeetingAudioSourceDescriptor) {
        let recID = UInt32.random(in: 100_000...UInt32.max)
        let now = Date()
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime]
        let startedAt = iso.string(from: now)
        let titleFmt = DateFormatter()
        titleFmt.dateFormat = "yyyy-MM-dd HH:mm"
        let title = "\(titleFmt.string(from: now)) 会议录音"

        let directory: MeetingDirectory
        let writer: IncrementalOggOpusWriter
        let metadata = MeetingSessionMetadata(
            recID: recID,
            deviceID: source.sessionDeviceID,
            title: title,
            startedAt: startedAt,
            endedAt: nil,
            durationMs: 0,
            totalFrames: 0,
            droppedFrames: 0,
            codec: MeetingCodecInfo(name: "opus", sampleRate: 16_000, channels: 1, frameMs: 20),
            marks: [],
            state: .recording
        )
        do {
            directory = try storage.createMeetingDirectory(recID: recID, startedAt: now)
            // Direct system/Bluetooth/open-device sources are already properly scaled or normalized;
            // keep outputGainQ78 = 0 so playback and offline broadcast leveling remain clean.
            let oggOptions = MeetingOggOpusOptions(
                inputSampleRate: 16_000,
                channels: 1,
                frameMilliseconds: 20,
                outputGainQ78: 0
            )
            writer = try IncrementalOggOpusWriter(url: directory.audioURL, options: oggOptions)
            try storage.saveSession(metadata, in: directory)
        } catch {
            errorMessage = "创建录音文件失败：\(error.localizedDescription)"
            statusMessage = nil
            return
        }

        let session = DirectRecordingSession(
            recID: recID,
            directory: directory,
            source: source,
            writer: writer,
            metadata: metadata
        )
        directSession = session
        activeRecordingSource = source
        activeRecID = recID
        activeDurationMs = 0
        activeFrames = 0
        activeDroppedFrames = 0
        activeMarks = []
        isSpeechActive = false
        setPhase(.recording, now: now)
        audioWatchdogAnchor = now
        lastAudioFrameAt = nil
        isAudioFramesStalled = false
        DockVisibilityTracker.shared.clearMeeting(directory.id)
        let captionSession = CaptionSessionID.meeting(directory.id)
        activeCaptionSessionID = captionSession
        LiveVoiceCaptionStore.shared.begin(captionSession)
        statusMessage = "正在使用「\(source.name)」录音…"
        startPollLoop()
        startLiveStreamingASRIfConfigured()
        refreshMeetings()

        switch source.kind {
        case .systemBuiltIn, .systemBluetooth, .systemWiredOrUSB:
            let expectedRecID = recID
            Task { [weak self] in
                guard let self else { return }
                do {
                    try await self.systemMicCapture.start(
                        preferredPortUID: source.portUID,
                        onAudio: { [weak self] delivery in
                            guard let self, self.directSession?.recID == expectedRecID else { return }
                            self.ingestDirectAudio(delivery)
                        },
                        onRouteChanged: { [weak self] in
                            self?.refreshAudioSources()
                        },
                        onInterruption: { [weak self] interrupted in
                            guard let self, let ds = self.directSession, ds.recID == expectedRecID else { return }
                            ds.isPaused = interrupted
                            self.setPhase(interrupted ? .paused(reason: .call) : .recording)
                            self.statusMessage = interrupted ? "系统通话中断，已自动暂停录音" : "通话结束，已恢复录音"
                        }
                    )
                    guard self.directSession?.recID == expectedRecID else {
                        self.systemMicCapture.stop()
                        return
                    }
                    self.statusMessage = "录音进行中 · \(source.name)"
                } catch is CancellationError {
                    return
                } catch {
                    guard self.directSession?.recID == expectedRecID else { return }
                    self.errorMessage = error.localizedDescription
                    self.finalizeDirectRecording(reason: "启动麦克风失败：\(error.localizedDescription)")
                }
            }

        case .openDeviceLAN:
            guard let streamURL = source.streamURL else {
                errorMessage = "缺少局域网音频流地址"
                finalizeDirectRecording(reason: "局域网音频流地址无效")
                return
            }
            stopLANAudioStream()
            let (pinnedSession, pinnedDelegate) = OpenDeviceLANAudioEnumerator.makePinnedStreamSession(for: streamURL)
            let client = OpenDeviceLANAudioStreamClient(session: pinnedSession)
            activeLANAudioSession = pinnedSession
            activeLANAudioDelegate = pinnedDelegate
            activeLANAudioClient = client
            let expectedRecID = recID
            let streamToken = source.bearerToken
            client.start(
                streamURL: streamURL,
                bearerToken: streamToken,
                onAudio: { [weak self] delivery in
                    Task { @MainActor [weak self] in
                        guard let self, self.directSession?.recID == expectedRecID else { return }
                        self.ingestDirectAudio(delivery)
                    }
                },
                onClosed: { [weak self] error in
                    Task { @MainActor [weak self] in
                        guard let self, self.directSession?.recID == expectedRecID else { return }
                        if let diagnostic = pinnedDelegate.lastDiagnostic {
                            self.errorMessage = "局域网硬件 TLS 证书固定校验失败（\(diagnostic.rawValue)），连接已安全中止"
                            self.finalizeDirectRecording(reason: "局域网硬件 TLS 校验失败，已保存本地音频")
                        } else if let error {
                            self.errorMessage = OpenDeviceLANAudioEnumerator.scrubError(
                                error.localizedDescription,
                                token: streamToken
                            )
                            self.finalizeDirectRecording(reason: "局域网硬件音频流断开，已保存本地音频")
                        } else {
                            self.finalizeDirectRecording(reason: "局域网硬件音频流已结束")
                        }
                    }
                }
            )
            statusMessage = "录音进行中 · \(source.name)（HTTPS 音频流）"

        case .openDeviceBLE:
            guard let peripheralID = source.peripheralID else {
                errorMessage = "未找到 BLE 音频外设"
                finalizeDirectRecording(reason: "BLE 音频外设不可用")
                return
            }
            omiBLEClient.startStreaming(
                peripheralID: peripheralID,
                onAudio: { [weak self] delivery in
                    self?.ingestDirectAudio(delivery)
                },
                onError: { [weak self] msg in
                    guard let self, self.directSession != nil else { return }
                    self.errorMessage = msg
                    self.finalizeDirectRecording(reason: "BLE 音频外设断开，已保存本地音频")
                }
            )
            statusMessage = "录音进行中 · \(source.name)（Omi BLE Audio）"

        case .tonoLinkBoard:
            break
        }
    }

    func ingestDirectAudio(_ delivery: OpenDeviceLANAudioStreamClient.AudioDelivery) {
        guard let session = directSession, !session.isPaused else { return }
        let now = Date()
        var wroteAny = false
        for packet in delivery.opusPackets where !packet.isEmpty {
            do {
                try session.writer.append(packet: packet)
                let frameSamples = MeetingOpusPacket.sampleCount48k(packet) ?? 960
                let frameMs = UInt64(max(10, frameSamples / 48))
                session.metadata.totalFrames += 1
                session.metadata.durationMs &+= frameMs
                wroteAny = true
            } catch {
                errorMessage = "录音写盘异常：\(error.localizedDescription)"
            }
        }
        if wroteAny {
            lastAudioFrameAt = now
            isAudioFramesStalled = false
            activeFrames = session.metadata.totalFrames
            activeDurationMs = session.metadata.durationMs
            isSpeechActive = true
            if now.timeIntervalSince(session.lastSaveAt) >= 2.0 {
                session.lastSaveAt = now
                try? session.writer.flushAndSync()
                try? storage.saveSession(session.metadata, in: session.directory)
            }
        }
        // Feed live captions: prefer clean PCM16 when available (phone/BT/USB/L16), else raw Opus.
        if let pcm16 = delivery.pcm16LE, !pcm16.isEmpty {
            streamingPacketContinuation?.yield(.pcm16(pcm16))
        } else {
            for packet in delivery.opusPackets where packet.count > 2 {
                streamingPacketContinuation?.yield(.opus(packet))
            }
        }
    }

    func finalizeDirectRecording(reason: String) {
        guard let session = directSession else { return }
        let finishedDir = session.directory
        if !finalizedMeetingIDs.insert(finishedDir.id).inserted {
            return
        }

        // Stop capture backends first so no more callbacks arrive.
        systemMicCapture.stop()
        stopLANAudioStream()
        omiBLEClient.stopStreaming()

        try? session.writer.finish()
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime]
        session.metadata.endedAt = iso.string(from: Date())
        session.metadata.state = .recorded
        try? storage.saveSession(session.metadata, in: finishedDir)

        let finishedTitle = session.metadata.title
        let finishedDurationMs = session.metadata.durationMs
        let finishedFrames = session.metadata.totalFrames

        // Preserve live captions fallback identically to TonoLink finalization.
        if let disconnectedAt = streamingDisconnectedAt {
            accumulatedStreamingGapMs += UInt64(max(0, Date().timeIntervalSince(disconnectedAt) * 1000.0))
            streamingDisconnectedAt = nil
        }
        var fallback = fullPriorSegmentUtterances + currentSegmentUtterances
        let trailingPartial = livePartialText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trailingPartial.isEmpty {
            let startMs = fallback.last?.endMs ?? 0
            fallback.append(VolcengineStreamingUtterance(
                text: trailingPartial,
                startMs: startMs,
                endMs: max(startMs, finishedDurationMs),
                definite: true
            ))
        }
        if !fallback.isEmpty {
            liveFallbackUtterances[finishedDir.id] = fallback
            if accumulatedStreamingGapMs > 0 {
                liveFallbackGapMs[finishedDir.id] = accumulatedStreamingGapMs
            }
        }
        accumulatedStreamingGapMs = 0
        streamingDisconnectedAt = nil

        let finishedSession = activeCaptionSessionID
        activeCaptionSessionID = nil
        lastAudioFrameAt = nil
        isAudioFramesStalled = false
        stopPollLoop()
        stopLiveStreamingASR(clearDisplay: true)
        if let finishedSession {
            LiveVoiceCaptionStore.shared.end(finishedSession)
        }

        directSession = nil
        activeRecordingSource = nil
        setPhase(.idle)
        activeRecID = nil
        isSpeechActive = false
        statusMessage = reason
        refreshMeetings()

        if finishedFrames < 5 || finishedDurationMs < 300 {
            recordTrackedMeeting(MeetingDockSnapshot(
                meetingID: finishedDir.id,
                title: finishedTitle,
                phase: .ready(at: Date())
            ), addToTimeline: false)
        } else if !asrSettings.baseURLString.isEmpty {
            recordTrackedMeeting(MeetingDockSnapshot(
                meetingID: finishedDir.id,
                title: finishedTitle,
                phase: .processing(stage: .saving, startedAt: Date())
            ))
            retryTranscriptionAndSummary(for: finishedDir)
        } else {
            recordTrackedMeeting(MeetingDockSnapshot(
                meetingID: finishedDir.id,
                title: finishedTitle,
                phase: .ready(at: Date())
            ))
        }
    }
}
