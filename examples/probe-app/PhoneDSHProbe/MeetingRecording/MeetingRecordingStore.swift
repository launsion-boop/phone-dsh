// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Meeting Recording state store, BLE/USB bridge,
// ASR/Summary pipeline runner, and local `.opus` audio playback.

import AVFoundation
import Foundation
import Observation
import PhoneDSH
import PhoneDSHBLE
import ProbeKit
import Security
import UIKit

struct MeetingRecordItem: Identifiable, Equatable {
    var id: String { directory.id }
    var directory: MeetingDirectory
    var session: MeetingSessionMetadata
    var hasTranscript: Bool
    var hasSummary: Bool
    var summaryPreview: String?
    var speakerCount: Int = 0
    var startedDate: Date?
}

struct MeetingASRSettings: Equatable {
    var baseURLString: String
    var model: String
    var language: String
    var hasStoredAPIKey: Bool

    static let defaultsBaseURLKey = "pdsh.meeting.asr.baseURL"
    static let defaultsModelKey = "pdsh.meeting.asr.model"
    static let defaultsLanguageKey = "pdsh.meeting.asr.language"
    static let keychainService = "dev.phone-dsh.meeting-asr"
    static let keychainAccount = "api-key"

    static func load() -> MeetingASRSettings {
        let defaults = UserDefaults.standard
        return MeetingASRSettings(
            baseURLString: defaults.string(forKey: defaultsBaseURLKey) ?? "",
            model: defaults.string(forKey: defaultsModelKey) ?? "whisper-1",
            language: defaults.string(forKey: defaultsLanguageKey) ?? "zh",
            hasStoredAPIKey: loadAPIKey() != nil
        )
    }

    static func save(baseURLString: String, model: String, language: String, apiKey: String?, clearAPIKey: Bool) {
        let defaults = UserDefaults.standard
        defaults.set(baseURLString.trimmingCharacters(in: .whitespacesAndNewlines), forKey: defaultsBaseURLKey)
        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(trimmedModel.isEmpty ? "whisper-1" : trimmedModel, forKey: defaultsModelKey)
        let trimmedLang = language.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(trimmedLang.isEmpty ? "zh" : trimmedLang, forKey: defaultsLanguageKey)

        if clearAPIKey {
            deleteAPIKey()
        } else if let apiKey, !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            storeAPIKey(apiKey.trimmingCharacters(in: .whitespacesAndNewlines))
        }
    }

    #if DEBUG
    /// Seeds Meeting ASR endpoint, model/resource ID, and API key from launch environment
    /// (`PDSH_MEETING_ASR_BASE_URL`, `PDSH_MEETING_ASR_MODEL`, `PDSH_MEETING_ASR_LANGUAGE`,
    /// `PDSH_MEETING_ASR_API_KEY`) directly into local UserDefaults + Keychain so secrets never
    /// live in source files.
    static func seedFromLaunchEnvironmentIfPresent() {
        let env = ProcessInfo.processInfo.environment
        let envURL = env["PDSH_MEETING_ASR_BASE_URL"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envModel = env["PDSH_MEETING_ASR_MODEL"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envLang = env["PDSH_MEETING_ASR_LANGUAGE"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envKey = env["PDSH_MEETING_ASR_API_KEY"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !envURL.isEmpty || !envModel.isEmpty || !envKey.isEmpty else { return }

        let current = load()
        save(
            baseURLString: envURL.isEmpty ? current.baseURLString : envURL,
            model: envModel.isEmpty ? current.model : envModel,
            language: envLang.isEmpty ? current.language : envLang,
            apiKey: envKey.isEmpty ? nil : envKey,
            clearAPIKey: false
        )
    }
    #endif

    static func loadAPIKey() -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else { return nil }
        let value = String(decoding: data, as: UTF8.self)
        return value.isEmpty ? nil : value
    }

    private static func storeAPIKey(_ key: String) {
        deleteAPIKey()
        let attrs: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecValueData as String: Data(key.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(attrs as CFDictionary, nil)
    }

    private static func deleteAPIKey() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

@MainActor
@Observable
final class MeetingAudioPlayer: NSObject, @preconcurrency AVAudioPlayerDelegate {
    private(set) var playingURL: URL?
    private(set) var isPlaying = false
    private(set) var isPreparing = false
    private(set) var currentTimeSec: TimeInterval = 0
    private(set) var durationSec: TimeInterval = 0
    private(set) var playbackRate: Float = 1.0
    private(set) var playbackError: String?

    static let supportedRates: [Float] = [1.0, 1.25, 1.5, 2.0, 0.75]

    private var audioPlayer: AVAudioPlayer?
    private var avPlayer: AVPlayer?
    private var speakerToken: PhoneAudioSessionLease.SpeakerToken?
    private var progressTask: Task<Void, Never>?
    private var decodeTask: Task<Void, Never>?
    private var pendingSeek: (ms: UInt64, autoPlay: Bool)?

    func load(url: URL, fallbackDurationMs: UInt64) {
        if playingURL == url, (audioPlayer != nil || avPlayer != nil || isPreparing) {
            return
        }
        stop()
        playingURL = url
        playbackError = nil
        durationSec = TimeInterval(fallbackDurationMs) / 1000.0
        currentTimeSec = 0

        guard FileManager.default.fileExists(atPath: url.path) else {
            playbackError = "本地音频文件不存在"
            return
        }

        // Ogg Opus (.opus) is not reliably decoded or seekable by AVAudioPlayer/AVPlayer on iOS.
        // Decode & far-field boost into a cached 16 kHz PCM16 WAV off the main thread for instant,
        // sample-accurate seeking and audible far-field speech playback.
        if url.pathExtension.lowercased() == "opus" {
            isPreparing = true
            decodeTask = Task { [weak self] in
                let decodedURL = await Task.detached(priority: .userInitiated) {
                    Self.prepareCachedPlaybackWAV(from: url)
                }.value
                guard let self, !Task.isCancelled, self.playingURL == url else { return }
                self.isPreparing = false
                if let decodedURL, self.configureAVAudioPlayer(with: decodedURL) {
                    self.applyPendingSeekIfNeeded()
                    return
                }
                if self.configureAVAudioPlayer(with: url) {
                    self.applyPendingSeekIfNeeded()
                    return
                }
                let item = AVPlayerItem(url: url)
                self.avPlayer = AVPlayer(playerItem: item)
                self.applyPendingSeekIfNeeded()
            }
            return
        }

        if configureAVAudioPlayer(with: url) {
            return
        }

        // Fallback to AVPlayer for containers AVAudioPlayer cannot decode directly.
        let item = AVPlayerItem(url: url)
        avPlayer = AVPlayer(playerItem: item)
    }

    private func configureAVAudioPlayer(with fileURL: URL) -> Bool {
        guard let player = try? AVAudioPlayer(contentsOf: fileURL) else { return false }
        player.delegate = self
        player.enableRate = true
        player.rate = playbackRate
        player.prepareToPlay()
        audioPlayer = player
        if player.duration > 0 {
            durationSec = player.duration
        }
        return true
    }

    func cyclePlaybackRate() {
        let idx = Self.supportedRates.firstIndex(of: playbackRate) ?? 0
        let next = Self.supportedRates[(idx + 1) % Self.supportedRates.count]
        playbackRate = next
        if let audioPlayer {
            audioPlayer.rate = next
        }
        if let avPlayer, isPlaying {
            avPlayer.rate = next
        }
    }

    func skip(bySeconds delta: TimeInterval) {
        let clamped = min(max(0, currentTimeSec + delta), max(0, durationSec))
        seek(toMs: UInt64(clamped * 1000.0), autoPlay: isPlaying)
    }

    private func activatePlaybackSession() {
        if speakerToken == nil {
            speakerToken = try? PhoneAudioSessionLease.acquireSpeakerOutput()
        }
    }

    private func releasePlaybackSession() {
        if let token = speakerToken {
            speakerToken = nil
            PhoneAudioSessionLease.releaseSpeakerOutput(token)
        }
    }

    private func applyPendingSeekIfNeeded() {
        guard let pending = pendingSeek else { return }
        pendingSeek = nil
        seek(toMs: pending.ms, autoPlay: pending.autoPlay)
    }

    private nonisolated static func prepareCachedPlaybackWAV(from opusURL: URL) -> URL? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: opusURL.path),
              let size = attrs[.size] as? NSNumber else {
            return nil
        }
        let mtime = (attrs[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0
        let folderName = opusURL.deletingLastPathComponent().lastPathComponent
        let cacheDir = FileManager.default.temporaryDirectory.appendingPathComponent("meeting-playback-cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let cacheURL = cacheDir.appendingPathComponent("\(folderName)-\(size.intValue)-\(Int(mtime))-v2.wav")
        if FileManager.default.fileExists(atPath: cacheURL.path) {
            return cacheURL
        }
        guard let oggData = try? Data(contentsOf: opusURL),
              let wavData = MeetingFarFieldAudioBoost.boostOggOpusToWavIfEligible(
                oggData,
                maxOutputBytes: 128 * 1024 * 1024
              ) else {
            return nil
        }
        do {
            try wavData.write(to: cacheURL, options: .atomic)
            return cacheURL
        } catch {
            return nil
        }
    }

    func togglePlayPause() {
        if isPreparing {
            pendingSeek = (ms: UInt64(max(0, currentTimeSec) * 1000.0), autoPlay: true)
            return
        }
        if let audioPlayer {
            if audioPlayer.isPlaying {
                audioPlayer.pause()
                isPlaying = false
                stopProgressLoop()
                releasePlaybackSession()
            } else {
                playbackError = nil
                activatePlaybackSession()
                audioPlayer.rate = playbackRate
                if audioPlayer.play() {
                    isPlaying = true
                    startProgressLoop()
                } else {
                    playbackError = "音频播放器启动失败"
                }
            }
            return
        }

        if let avPlayer {
            if isPlaying {
                avPlayer.pause()
                isPlaying = false
                stopProgressLoop()
                releasePlaybackSession()
            } else {
                playbackError = nil
                activatePlaybackSession()
                avPlayer.play()
                avPlayer.rate = playbackRate
                isPlaying = true
                startProgressLoop()
            }
            return
        }

        playbackError = "当前音频格式暂不支持直接播放"
    }

    func seek(toMs ms: UInt64, autoPlay: Bool = true) {
        let targetSec = max(0, TimeInterval(ms) / 1000.0)
        currentTimeSec = targetSec
        if isPreparing {
            pendingSeek = (ms: ms, autoPlay: autoPlay)
            return
        }
        if let audioPlayer {
            let clamped = min(targetSec, max(0, audioPlayer.duration))
            audioPlayer.currentTime = clamped
            currentTimeSec = clamped
            if autoPlay {
                playbackError = nil
                activatePlaybackSession()
                audioPlayer.rate = playbackRate
                if audioPlayer.play() {
                    isPlaying = true
                    startProgressLoop()
                }
            }
            return
        }
        if let avPlayer {
            let cmTime = CMTime(seconds: targetSec, preferredTimescale: 1000)
            avPlayer.seek(to: cmTime, toleranceBefore: .zero, toleranceAfter: .zero)
            if autoPlay {
                playbackError = nil
                activatePlaybackSession()
                avPlayer.play()
                avPlayer.rate = playbackRate
                isPlaying = true
                startProgressLoop()
            }
            return
        }
    }

    func stop() {
        decodeTask?.cancel()
        decodeTask = nil
        pendingSeek = nil
        isPreparing = false
        stopProgressLoop()
        audioPlayer?.stop()
        audioPlayer = nil
        avPlayer?.pause()
        avPlayer = nil
        isPlaying = false
        currentTimeSec = 0
        releasePlaybackSession()
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        isPlaying = false
        currentTimeSec = 0
        stopProgressLoop()
        releasePlaybackSession()
    }

    private func startProgressLoop() {
        stopProgressLoop()
        progressTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                guard let self, !Task.isCancelled else { break }
                if let audioPlayer = self.audioPlayer {
                    self.currentTimeSec = audioPlayer.currentTime
                    if audioPlayer.duration > 0 { self.durationSec = audioPlayer.duration }
                    self.isPlaying = audioPlayer.isPlaying
                } else if let avPlayer = self.avPlayer {
                    let sec = CMTimeGetSeconds(avPlayer.currentTime())
                    if sec.isFinite && sec >= 0 { self.currentTimeSec = sec }
                    if let itemDuration = avPlayer.currentItem?.duration {
                        let d = CMTimeGetSeconds(itemDuration)
                        if d.isFinite && d > 0 { self.durationSec = d }
                    }
                    if let error = avPlayer.currentItem?.error {
                        self.playbackError = "播放失败：\(error.localizedDescription)"
                        self.isPlaying = false
                        break
                    }
                }
            }
        }
    }

    private func stopProgressLoop() {
        progressTask?.cancel()
        progressTask = nil
    }
}

@MainActor
@Observable
final class MeetingRecordingStore {
    static let shared = MeetingRecordingStore()

    let storage: MeetingRecordingStorage

    // Live hardware / session state
    private(set) var isBoardConnected = false
    private(set) var boardName = "未连接"
    private(set) var availableAudioSources: [MeetingAudioSourceDescriptor] = []
    private(set) var selectedSourceID: String? = UserDefaults.standard.string(forKey: "pdsh.meeting.selectedAudioSourceID")
    private(set) var activeRecordingSource: MeetingAudioSourceDescriptor?
    private(set) var isScanningOmiBLE = false
    private(set) var phase: MeetingLivePhase = .idle
    private(set) var activeRecID: UInt32?
    private(set) var activeDurationMs: UInt64 = 0
    private(set) var activeFrames: Int = 0
    private(set) var activeDroppedFrames: Int = 0
    private(set) var bufferedFramesOnBoard: UInt32 = 0
    private(set) var isSpeechActive = false
    private(set) var activeMarks: [MeetingMark] = []
    private(set) var statusMessage: String?
    private(set) var errorMessage: String?

    // Live Volcengine SAUC v3 streaming captions (during active recording)
    private(set) var isLiveStreamingASR = false
    private(set) var livePartialText = ""
    private(set) var liveCommittedUtterances: [VolcengineStreamingUtterance] = []
    private(set) var liveStreamStatus: String?

    // Saved meetings & settings
    private(set) var meetings: [MeetingRecordItem] = []
    private(set) var processingMeetingIDs: Set<String> = []
    private(set) var disconnectDeadline: Date?
    private(set) var dockTrackedMeetings: [String: MeetingDockSnapshot] = [:]
    private(set) var sessionTimelineMeetingIDs: [String] = []
    private(set) var lastAudioFrameAt: Date?
    private(set) var isAudioFramesStalled = false
    private(set) var liveCaptionHealth: LiveCaptionHealth = .unavailable
    var asrSettings: MeetingASRSettings = MeetingASRSettings.load()

    private enum StreamingAudioChunk: Sendable {
        case opus(Data)
        case pcm16(Data)
    }

    private final class DirectRecordingSession {
        let recID: UInt32
        let directory: MeetingDirectory
        let source: MeetingAudioSourceDescriptor
        let writer: IncrementalOggOpusWriter
        var metadata: MeetingSessionMetadata
        var isPaused = false
        var lastSaveAt = Date()

        init(recID: UInt32,
             directory: MeetingDirectory,
             source: MeetingAudioSourceDescriptor,
             writer: IncrementalOggOpusWriter,
             metadata: MeetingSessionMetadata) {
            self.recID = recID
            self.directory = directory
            self.source = source
            self.writer = writer
            self.metadata = metadata
        }
    }

    private var receiver: MeetingRecordingReceiver?
    private var directSession: DirectRecordingSession?
    private let systemMicCapture = SystemMicrophoneCapture()
    private let omiBLEClient = OmiBLEAudioClient()
    @ObservationIgnored private var activeLANAudioSession: URLSession?
    @ObservationIgnored private var activeLANAudioDelegate: PinnedLANAudioSessionDelegate?
    @ObservationIgnored private var activeLANAudioClient: OpenDeviceLANAudioStreamClient?
    @ObservationIgnored private var routeRefreshObserver: NSObjectProtocol?
    private var phaseEnteredAt: Date = Date()
    private var audioWatchdogAnchor: Date = Date()
    private var pollTask: Task<Void, Never>?
    private var disconnectAutoEndTask: Task<Void, Never>?
    private var disconnectStartedAt: Date?
    private var disconnectGeneration: UInt64 = 0
    private var finalizedMeetingIDs: Set<String> = []
    private var recentlyFinalizedRecIDs: [UInt32: Date] = [:]
    private var activePipelineTasks: [String: Task<Void, Never>] = [:]
    private var backgroundExpiredDirectories: [String: MeetingDirectory] = [:]
    private var liveFallbackUtterances: [String: [VolcengineStreamingUtterance]] = [:]
    private var liveFallbackGapMs: [String: UInt64] = [:]
    private var streamingDisconnectedAt: Date?
    private var accumulatedStreamingGapMs: UInt64 = 0
    private static let audioStallThresholdSeconds: TimeInterval = 8.0
    private var streamingASR: VolcengineStreamingASRSession?
    private var streamingPacketContinuation: AsyncStream<StreamingAudioChunk>.Continuation?
    private var streamingPumpTask: Task<Void, Never>?
    private var streamingGeneration: UInt64 = 0
    private var activeCaptionSessionID: CaptionSessionID?
    private var priorSegmentUtterances: [VolcengineStreamingUtterance] = []
    private var fullPriorSegmentUtterances: [VolcengineStreamingUtterance] = []
    private var currentSegmentUtterances: [VolcengineStreamingUtterance] = []
    private var commandSeq: UInt16 = 50_000
    private var pendingReconnectRecovery = false
    private var usbSession: TonoLinkUSBSession?

    var isCallPaused: Bool {
        phase == .paused(reason: .call)
    }

    var isLiveSessionActive: Bool {
        switch phase {
        case .recording, .paused, .finalizing: return true
        case .idle, .completed: return false
        }
    }

    var activeDirectoryID: String? {
        receiver?.directory.id ?? directSession?.directory.id
    }

    var selectedAudioSource: MeetingAudioSourceDescriptor {
        if let selectedSourceID,
           let match = availableAudioSources.first(where: { $0.id == selectedSourceID && $0.isAvailable }) {
            return match
        }
        // Smart default: connected TonoLink board > Bluetooth/USB mic > open-device > phone built-in mic.
        if let board = availableAudioSources.first(where: { $0.kind == .tonoLinkBoard && $0.isAvailable }) {
            return board
        }
        if let bt = availableAudioSources.first(where: { $0.kind == .systemBluetooth && $0.isAvailable }) {
            return bt
        }
        if let ext = availableAudioSources.first(where: { $0.kind == .systemWiredOrUSB && $0.isAvailable }) {
            return ext
        }
        if let openDev = availableAudioSources.first(where: {
            ($0.kind == .openDeviceLAN || $0.kind == .openDeviceBLE) && $0.isAvailable
        }) {
            return openDev
        }
        if let builtIn = availableAudioSources.first(where: { $0.kind == .systemBuiltIn }) {
            return builtIn
        }
        return MeetingAudioSourceDescriptor(
            id: "system:builtin-default",
            kind: .systemBuiltIn,
            name: "手机内置麦克风",
            detail: "本机内置麦克风"
        )
    }

    var canStartRecording: Bool {
        !isLiveSessionActive && selectedAudioSource.isAvailable
    }

    var activeSourceDisplayName: String {
        activeRecordingSource?.name ?? selectedAudioSource.name
    }

    func selectAudioSource(_ id: String) {
        guard !isLiveSessionActive else { return }
        selectedSourceID = id
        UserDefaults.standard.set(id, forKey: "pdsh.meeting.selectedAudioSourceID")
    }

    func refreshAudioSources() {
        var list: [MeetingAudioSourceDescriptor] = []
        if isBoardConnected {
            list.append(MeetingAudioSourceDescriptor(
                id: "tonolink:\(boardName)",
                kind: .tonoLinkBoard,
                name: boardName,
                detail: "TonoLink 硬件麦（支持断线补帧）",
                isAvailable: true
            ))
        }
        list.append(contentsOf: SystemMicrophoneCapture.enumerateSystemSources())
        list.append(contentsOf: OpenDeviceLANAudioEnumerator.enumerateEnrolledLANSources())
        for omi in omiBLEClient.discoveredDevices {
            list.append(MeetingAudioSourceDescriptor(
                id: "open_ble:\(omi.id.uuidString)",
                kind: .openDeviceBLE,
                name: omi.name,
                detail: omi.isConnected ? "已连接 · Omi BLE Audio" : "发现设备 · Omi BLE Audio",
                peripheralID: omi.id,
                isAvailable: true
            ))
        }
        availableAudioSources = list
    }

    func scanForOmiBLEDevices() {
        isScanningOmiBLE = true
        omiBLEClient.startScan()
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(6))
            guard let self else { return }
            self.omiBLEClient.stopScan()
            self.isScanningOmiBLE = false
            self.refreshAudioSources()
        }
    }

    /// Authoritative multi-meeting dock snapshots fed into pure `LiveCaptionDockPresenter.resolve(...)`.
    /// Never calls `Date()` internally — all phase timestamps are captured at transition time.
    func currentDockSnapshots(now: Date) -> [MeetingDockSnapshot] {
        var result: [MeetingDockSnapshot] = []
        var liveID: String?
        let activeDir: MeetingDirectory? = receiver?.directory ?? directSession?.directory
        let activeTitle: String? = receiver?.metadata.title ?? directSession?.metadata.title
        if let activeDir, let activeTitle {
            let meetingID = activeDir.id
            liveID = meetingID
            let title = activeTitle
            if phase == .finalizing {
                result.append(MeetingDockSnapshot(
                    meetingID: meetingID,
                    title: title,
                    phase: .processing(stage: .saving, startedAt: phaseEnteredAt)
                ))
            } else {
                var blockers: Set<MeetingRecordingBlocker> = []
                if let deadline = disconnectDeadline {
                    blockers.insert(.linkLost(deadline: deadline))
                }
                if phase == .paused(reason: .call) {
                    blockers.insert(.call)
                } else if phase == .paused(reason: .user) {
                    blockers.insert(.manual)
                }
                let sourceConnected = (directSession != nil) || isBoardConnected
                let stalled = isAudioFramesStalled || (
                    sourceConnected
                        && phase == .recording
                        && now.timeIntervalSince(max(lastAudioFrameAt ?? .distantPast, audioWatchdogAnchor)) >= Self.audioStallThresholdSeconds
                )
                result.append(MeetingDockSnapshot(
                    meetingID: meetingID,
                    title: title,
                    phase: .live(
                        blockers: blockers,
                        activeDurationMs: activeDurationMs,
                        audioFramesStalled: stalled,
                        captionHealth: liveCaptionHealth
                    )
                ))
            }
        }
        for (id, snap) in dockTrackedMeetings where id != liveID {
            result.append(snap)
        }
        return result
    }

    func directory(for meetingID: String) -> MeetingDirectory? {
        if let receiver, receiver.directory.id == meetingID {
            return receiver.directory
        }
        if let directSession, directSession.directory.id == meetingID {
            return directSession.directory
        }
        return meetings.first(where: { $0.id == meetingID })?.directory
    }

    func dismissDock(for presentation: MeetingDockPresentation) {
        DockVisibilityTracker.shared.dismiss(presentation.phaseKey)
        for id in presentation.mergedMeetingIDs {
            DockVisibilityTracker.shared.dismiss(
                DockPhaseKey(meetingID: id, phaseKind: presentation.phaseKey.phaseKind)
            )
        }
    }

    func dismissTimelineCard(for meetingID: String) {
        sessionTimelineMeetingIDs.removeAll { $0 == meetingID }
    }

    func timelineSnapshot(for meetingID: String) -> MeetingDockSnapshot? {
        dockTrackedMeetings[meetingID]
    }

    private func setPhase(_ next: MeetingLivePhase, now: Date = Date()) {
        if next != phase {
            phase = next
            phaseEnteredAt = now
            if next == .recording {
                audioWatchdogAnchor = now
            } else {
                isAudioFramesStalled = false
            }
        }
    }

    private func recordTrackedMeeting(_ snapshot: MeetingDockSnapshot, addToTimeline: Bool = true) {
        dockTrackedMeetings[snapshot.meetingID] = snapshot
        if dockTrackedMeetings.count > 12 {
            let sortedOldest = dockTrackedMeetings.values.sorted {
                $0.phase.eventTimestamp < $1.phase.eventTimestamp
            }
            for stale in sortedOldest.prefix(dockTrackedMeetings.count - 12) {
                dockTrackedMeetings.removeValue(forKey: stale.meetingID)
            }
        }
        if addToTimeline {
            if !sessionTimelineMeetingIDs.contains(snapshot.meetingID) {
                sessionTimelineMeetingIDs.append(snapshot.meetingID)
                if sessionTimelineMeetingIDs.count > 5 {
                    sessionTimelineMeetingIDs.removeFirst(sessionTimelineMeetingIDs.count - 5)
                }
            }
        }
    }

    private func reconcileAudioStall(now: Date) {
        let hasActive = (receiver != nil) || (directSession != nil)
        let sourceConnected = (directSession != nil) || isBoardConnected
        let shouldBeStalled = hasActive
            && sourceConnected
            && phase == .recording
            && now.timeIntervalSince(max(lastAudioFrameAt ?? .distantPast, audioWatchdogAnchor)) >= Self.audioStallThresholdSeconds
        if shouldBeStalled != isAudioFramesStalled {
            isAudioFramesStalled = shouldBeStalled
        }
    }

    /// Directory of the currently active recording, or the meeting currently
    /// transcribing/summarizing, or the most recent saved meeting.
    var currentOrLatestMeetingDirectory: MeetingDirectory? {
        if let active = receiver?.directory ?? directSession?.directory {
            return active
        }
        if let procID = processingMeetingIDs.first,
           let match = meetings.first(where: { $0.id == procID }) {
            return match.directory
        }
        return meetings.first?.directory
    }

    init(storage: MeetingRecordingStorage = MeetingRecordingStorage()) {
        self.storage = storage
        let interruptedSummaries = recoverOrphanedRecordingsOnColdStart()
        refreshMeetings()
        omiBLEClient.onDevicesChanged = { [weak self] _ in
            self?.refreshAudioSources()
        }
        routeRefreshObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.refreshAudioSources()
            }
        }
        refreshAudioSources()
        if let latestInterrupted = interruptedSummaries.first {
            Task { @MainActor [weak self] in
                self?.regenerateSummary(for: latestInterrupted)
            }
        }
    }

    deinit {
        activeLANAudioClient?.stop()
        activeLANAudioSession?.invalidateAndCancel()
        if let routeRefreshObserver {
            NotificationCenter.default.removeObserver(routeRefreshObserver)
        }
    }

    private func stopLANAudioStream() {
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
    private func recoverOrphanedRecordingsOnColdStart() -> [MeetingDirectory] {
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

    // MARK: - Board Connection Hooks (called by TonoLinkVoiceHost)

    func updateConnection(connected: Bool, boardName: String?) {
        let now = Date()
        if let boardName, !boardName.isEmpty {
            self.boardName = boardName
        } else if !connected {
            self.boardName = "未连接"
        }
        if connected {
            // P1-C: Product invariant — once the 10s disconnect deadline has elapsed, a late
            // BLE reconnect MUST finalize the expired recording instead of reviving it.
            if let deadline = disconnectDeadline, now >= deadline, receiver != nil {
                self.isBoardConnected = false
                reconcile(now: now)
            }
            self.isBoardConnected = true
            pendingReconnectRecovery = true
            disconnectGeneration &+= 1
            disconnectDeadline = nil
            disconnectStartedAt = nil
            // P1-4: Clear stall edge flag and grant fresh grace window after BLE reconnect.
            isAudioFramesStalled = false
            audioWatchdogAnchor = now
            if disconnectAutoEndTask != nil {
                disconnectAutoEndTask?.cancel()
                disconnectAutoEndTask = nil
                if receiver != nil {
                    statusMessage = "设备已重连，继续录音中…"
                }
            }
        } else {
            self.isBoardConnected = false
            if receiver != nil {
                isAudioFramesStalled = false
                scheduleDisconnectAutoFinalize(now: now)
            }
        }
        refreshAudioSources()
    }

    /// Authoritative time-based reconciliation called on foreground return
    /// (`UIApplication.didBecomeActiveNotification`), BLE callbacks, and timer wakeup.
    /// P1-C: Deadline expiration is evaluated BEFORE `isBoardConnected` so a late reconnect
    /// arriving after the 10s cutoff can never resurrect an expired session.
    func reconcile(now: Date = Date()) {
        if let deadline = disconnectDeadline, now >= deadline, receiver != nil {
            // P0-1 + P1-C: Anchor endedAt to min(disconnectStartedAt, lastAudioFrameAt) because
            // BLE supervision timeout can lag several seconds behind the actual last audio frame.
            let accurateEnd: Date = {
                switch (disconnectStartedAt, lastAudioFrameAt) {
                case (let d?, let f?): return min(d, f)
                case (let d?, nil): return d
                case (nil, let f?): return f
                case (nil, nil): return deadline
                }
            }()
            finalizeActiveRecordingLocally(
                reason: "设备已断开，已自动结束录音并保存",
                endedAt: accurateEnd
            )
            return
        }
        if isBoardConnected {
            if disconnectDeadline != nil || disconnectAutoEndTask != nil {
                disconnectGeneration &+= 1
                disconnectAutoEndTask?.cancel()
                disconnectAutoEndTask = nil
                disconnectDeadline = nil
                disconnectStartedAt = nil
            }
            reconcileAudioStall(now: now)
        }
        if UIApplication.shared.applicationState == .active, !backgroundExpiredDirectories.isEmpty {
            let pending = backgroundExpiredDirectories
            backgroundExpiredDirectories.removeAll()
            for (_, dir) in pending {
                statusMessage = "后台处理超时被系统中断，已自动恢复重试…"
                retryTranscriptionAndSummary(for: dir)
            }
        }
    }

    private func scheduleDisconnectAutoFinalize(now: Date = Date()) {
        guard disconnectDeadline == nil, receiver != nil else { return }
        disconnectGeneration &+= 1
        let gen = disconnectGeneration
        disconnectStartedAt = now
        let deadline = now.addingTimeInterval(10)
        disconnectDeadline = deadline
        statusMessage = "设备已断开，若 10 秒内未重连将自动结束录音并转写…"
        disconnectAutoEndTask?.cancel()
        disconnectAutoEndTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard let self, !Task.isCancelled, self.disconnectGeneration == gen else { return }
            self.disconnectAutoEndTask = nil
            self.reconcile(now: Date())
        }
    }

    func finalizeActiveRecordingLocally(reason: String, endedAt: Date? = nil) {
        disconnectGeneration &+= 1
        disconnectAutoEndTask?.cancel()
        disconnectAutoEndTask = nil
        disconnectDeadline = nil
        let capturedEnd = endedAt ?? disconnectStartedAt ?? lastAudioFrameAt
        disconnectStartedAt = nil
        guard let receiver else { return }
        let finishingID = receiver.directory.id
        guard !finalizedMeetingIDs.contains(finishingID) else { return }
        do {
            let actions = try receiver.finalizeLocally(endedAt: capturedEnd)
            statusMessage = reason
            execute(actions)
            syncReceiverSnapshot()
        } catch {
            // Ensure local state still unwinds cleanly even if disk finish throws.
            finalizedMeetingIDs.insert(finishingID)
            stopPollLoop()
            stopLiveStreamingASR(clearDisplay: true)
            LiveVoiceCaptionStore.shared.end(.meeting(finishingID))
            self.activeCaptionSessionID = nil
            self.receiver = nil
            self.setPhase(.idle)
            self.activeRecID = nil
            self.lastAudioFrameAt = nil
            self.isAudioFramesStalled = false
            self.isSpeechActive = false
            self.errorMessage = "本地收尾保存失败：\(error.localizedDescription)"
            refreshMeetings()
        }
    }

    func handleBoardReady(name: String?) {
        updateConnection(connected: true, boardName: name)
        if receiver != nil {
            pendingReconnectRecovery = true
            Task { [weak self] in
                await self?.sendRecInfo()
            }
        }
    }

    func handleStatusLine(_ line: TonoLinkCtrlLine) {
        guard case .other(let text) = line else { return }

        if let heartbeat = TonoLinkMeetingHeartbeat.parse(text) {
            bufferedFramesOnBoard = heartbeat.bufferedFrames
            if let receiver {
                let actions = receiver.handleHeartbeat(heartbeat, afterReconnect: pendingReconnectRecovery)
                pendingReconnectRecovery = false
                execute(actions)
                syncReceiverSnapshot()
            } else if pendingReconnectRecovery, heartbeat.bufferedFrames > 0 {
                pendingReconnectRecovery = false
                if heartbeat.state == .idle,
                   let saved = findCompletedMeeting(recID: heartbeat.recID, deviceID: boardName),
                   saved.session.totalFrames > 0 {
                    // Already received & saved before app restart; acknowledge to flush stale PSRAM buffer
                    // instead of creating a duplicate silence-filled ghost meeting.
                    let lastSeq = UInt32(saved.session.totalFrames - 1)
                    execute([.sendRecAck(recID: heartbeat.recID, ackSeq: lastSeq)])
                } else {
                    Task { [weak self] in
                        await self?.sendRecInfo()
                    }
                }
            }
            return
        }

        guard let event = TonoLinkMeetingEvent.parse(text) else { return }
        handleMeetingEvent(event)
    }

    func handleAudioFrameData(_ data: Data) {
        switch TonoLinkAudioDemux.classify(data) {
        case .meeting(let frame):
            if receiver == nil {
                let now = Date()
                recentlyFinalizedRecIDs = recentlyFinalizedRecIDs.filter { now.timeIntervalSince($0.value) < 120 }
                let onDiskRecIDs = Set(meetings.map(\.session.recID))
                if MeetingRecordingGuards.shouldDropOrphanFrame(
                    recID: frame.recID,
                    flags: frame.flags,
                    recentlyFinalizedAt: recentlyFinalizedRecIDs[frame.recID],
                    onDiskRecIDs: onDiskRecIDs,
                    now: now
                ) {
                    execute([.sendRecAck(recID: frame.recID, ackSeq: frame.seq)])
                    return
                }
                ensureReceiver(recID: frame.recID)
            }
            guard let receiver, receiver.recID == frame.recID else { return }
            lastAudioFrameAt = Date()
            if isAudioFramesStalled {
                isAudioFramesStalled = false
            }
            do {
                let actions = try receiver.handleFrame(frame)
                execute(actions)
                syncReceiverSnapshot()
                if !frame.flags.contains(.replay), frame.opusPayload.count > 2 {
                    streamingPacketContinuation?.yield(.opus(frame.opusPayload))
                }
            } catch {
                errorMessage = "录音写盘异常：\(error.localizedDescription)"
            }
        case .meetingInvalid:
            // Spec §5.1: drop invalid CRC frames; gap detection triggers rec_pull.
            break
        case .call, .listen:
            break
        }
    }

    // MARK: - User Controls

    func startRecording() {
        guard !isLiveSessionActive else { return }
        refreshAudioSources()
        let source = selectedAudioSource
        errorMessage = nil
        if source.kind == .tonoLinkBoard {
            activeRecordingSource = source
            statusMessage = "正在启动会议录音…"
            Task { [weak self] in
                guard let self else { return }
                do {
                    let seq = self.nextSeq()
                    let cmd = try TonoLinkMeetingCommand.recStart(seq: seq)
                    let ack = try await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                    guard ack.ok else {
                        self.activeRecordingSource = nil
                        self.errorMessage = "板子拒绝启动录音：\(ack.error ?? "unknown")"
                        self.statusMessage = nil
                        return
                    }
                    self.statusMessage = "已发送开始指令，等待音频流…"
                } catch {
                    self.activeRecordingSource = nil
                    self.errorMessage = "启动录音失败：\(error.localizedDescription)"
                    self.statusMessage = nil
                }
            }
            return
        }
        startDirectRecording(source: source)
    }

    private func startDirectRecording(source: MeetingAudioSourceDescriptor) {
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

    private func ingestDirectAudio(_ delivery: OpenDeviceLANAudioStreamClient.AudioDelivery) {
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

    private func finalizeDirectRecording(reason: String) {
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

    func pauseRecording() {
        if let session = directSession {
            session.isPaused = true
            systemMicCapture.setPaused(true)
            session.metadata.state = .paused
            try? storage.saveSession(session.metadata, in: session.directory)
            setPhase(.paused(reason: .user))
            statusMessage = "录音已暂停"
            return
        }
        guard let recID = activeRecID else { return }
        errorMessage = nil
        Task { [weak self] in
            guard let self else { return }
            do {
                let seq = self.nextSeq()
                let cmd = try TonoLinkMeetingCommand.recPause(seq: seq, recID: recID)
                let ack = try await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                if !ack.ok {
                    self.errorMessage = "暂停失败：\(ack.error ?? "unknown")"
                }
            } catch {
                self.errorMessage = "暂停失败：\(error.localizedDescription)"
            }
        }
    }

    func resumeRecording() {
        if let session = directSession {
            session.isPaused = false
            systemMicCapture.setPaused(false)
            session.metadata.state = .recording
            try? storage.saveSession(session.metadata, in: session.directory)
            setPhase(.recording)
            statusMessage = "录音进行中 · \(session.source.name)"
            return
        }
        guard let recID = activeRecID else { return }
        errorMessage = nil
        Task { [weak self] in
            guard let self else { return }
            do {
                let seq = self.nextSeq()
                let cmd = try TonoLinkMeetingCommand.recResume(seq: seq, recID: recID)
                let ack = try await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                if !ack.ok {
                    self.errorMessage = "恢复失败：\(ack.error ?? "unknown")"
                }
            } catch {
                self.errorMessage = "恢复失败：\(error.localizedDescription)"
            }
        }
    }

    func markMoment() {
        if let session = directSession {
            let iso = ISO8601DateFormatter()
            iso.formatOptions = [.withInternetDateTime]
            let mark = MeetingMark(
                seq: UInt32(clamping: session.metadata.totalFrames),
                tsMs: UInt32(clamping: session.metadata.durationMs),
                wallTime: iso.string(from: Date())
            )
            session.metadata.marks.append(mark)
            activeMarks = session.metadata.marks
            try? storage.saveSession(session.metadata, in: session.directory)
            statusMessage = "已标记当前重点时刻"
            return
        }
        guard let recID = activeRecID else { return }
        errorMessage = nil
        Task { [weak self] in
            guard let self else { return }
            do {
                let seq = self.nextSeq()
                let cmd = try TonoLinkMeetingCommand.recMark(seq: seq, recID: recID)
                let ack = try await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                if !ack.ok {
                    self.errorMessage = "重点打点失败：\(ack.error ?? "unknown")"
                } else {
                    self.statusMessage = "已标记当前重点时刻"
                }
            } catch {
                self.errorMessage = "重点打点失败：\(error.localizedDescription)"
            }
        }
    }

    func stopRecording() {
        if directSession != nil {
            errorMessage = nil
            finalizeDirectRecording(reason: "录音已保存为 audio.opus")
            return
        }
        disconnectGeneration &+= 1
        disconnectAutoEndTask?.cancel()
        disconnectAutoEndTask = nil
        disconnectDeadline = nil
        guard let recID = activeRecID else { return }
        errorMessage = nil
        if !isBoardConnected {
            finalizeActiveRecordingLocally(reason: "设备已断开，已保存本地已录音频")
            return
        }
        statusMessage = "正在结束并补齐音频…"
        Task { [weak self] in
            guard let self else { return }
            do {
                let seq = self.nextSeq()
                let cmd = try TonoLinkMeetingCommand.recStop(seq: seq, recID: recID)
                let ack = try await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                if !ack.ok {
                    self.finalizeActiveRecordingLocally(reason: "硬件返回 \(ack.error ?? "unknown")，已本地保存并结束录音")
                }
            } catch {
                self.finalizeActiveRecordingLocally(reason: "与硬件通信中断，已本地保存并结束录音")
            }
        }
    }

    /// Optional USB NCM high-speed channel (`kind=5` audio frames over TCP `:8768`).
    func attachUSBHighSpeedChannel(token: String) {
        Task { [weak self] in
            guard let self else { return }
            do {
                let network = TonoLinkUSBSocketNetwork()
                let session = try await network.openSession(token: token) { [weak self] payload in
                    Task { @MainActor in
                        self?.handleAudioFrameData(payload)
                    }
                }
                self.usbSession?.close()
                self.usbSession = session
                self.statusMessage = "已启用 USB 高速音频通道"
            } catch {
                self.statusMessage = "USB 高速通道未连接，继续使用 BLE 音频"
            }
        }
    }

    func detachUSBHighSpeedChannel() {
        usbSession?.close()
        usbSession = nil
    }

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

    private static func extractSummaryPreview(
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

    private func buildEligibleLiveFallbackTranscript(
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

    // MARK: - Internal State Machine Driver

    private func handleMeetingEvent(_ event: TonoLinkMeetingEvent) {
        switch event {
        case .recStart(let id, _, _, _, _):
            ensureReceiver(recID: id)
        case .recInfo(let id, let state, let oldest, let newest, let acked, _):
            if receiver == nil, id != 0 {
                if state == .idle {
                    guard let newest else { break }
                    if let acked, acked >= newest { break }
                    if let oldest, oldest > newest { break }
                    if let saved = findCompletedMeeting(recID: id, deviceID: boardName),
                       saved.session.totalFrames >= Int(newest) + 1 {
                        // Already saved on disk before reconnect — ACK to release board buffer without duplicating.
                        execute([.sendRecAck(recID: id, ackSeq: newest)])
                        break
                    }
                    ensureReceiver(recID: id)
                } else {
                    ensureReceiver(recID: id)
                }
            }
        default:
            break
        }

        guard let receiver else { return }
        do {
            let actions = try receiver.handleEvent(event)
            execute(actions)
            syncReceiverSnapshot()
        } catch {
            errorMessage = "事件处理异常：\(error.localizedDescription)"
        }
    }

    private func findCompletedMeeting(recID: UInt32, deviceID: String) -> MeetingRecordItem? {
        meetings.first { item in
            item.session.recID == recID
                && item.session.deviceID.caseInsensitiveCompare(deviceID) == .orderedSame
                && item.session.droppedFrames < item.session.totalFrames
                && (item.session.state == .recorded
                    || item.session.state == .transcribing
                    || item.session.state == .transcribingFailed
                    || item.session.state == .summarizing
                    || item.session.state == .summarizingFailed
                    || item.session.state == .summarized)
        }
    }

    private func ensureReceiver(recID: UInt32) {
        if let existing = receiver, existing.recID == recID { return }
        do {
            let newReceiver = try MeetingRecordingReceiver(
                recID: recID,
                deviceID: boardName,
                storage: storage
            )
            receiver = newReceiver
            activeRecID = recID
            setPhase(.recording)
            audioWatchdogAnchor = Date()
            lastAudioFrameAt = nil
            isAudioFramesStalled = false
            disconnectGeneration &+= 1
            disconnectAutoEndTask?.cancel()
            disconnectAutoEndTask = nil
            disconnectDeadline = nil
            disconnectStartedAt = nil
            DockVisibilityTracker.shared.clearMeeting(newReceiver.directory.id)
            let captionSession = CaptionSessionID.meeting(newReceiver.directory.id)
            activeCaptionSessionID = captionSession
            LiveVoiceCaptionStore.shared.begin(captionSession)
            statusMessage = "录音进行中（会话 #\(recID)）"
            startPollLoop()
            startLiveStreamingASRIfConfigured()
            syncReceiverSnapshot()
            refreshMeetings()
        } catch {
            errorMessage = "创建录音目录失败：\(error.localizedDescription)"
        }
    }

    private func startPollLoop() {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(100))
                guard let self, !Task.isCancelled else { break }
                if let receiver = self.receiver {
                    if let actions = try? receiver.pollTimers(), !actions.isEmpty {
                        self.execute(actions)
                        self.syncReceiverSnapshot()
                    }
                } else if self.directSession == nil {
                    break
                }
                self.reconcileAudioStall(now: Date())
            }
        }
    }

    private func stopPollLoop() {
        pollTask?.cancel()
        pollTask = nil
    }

    private func syncReceiverSnapshot() {
        guard let receiver else {
            setPhase(.idle)
            activeRecID = nil
            isSpeechActive = false
            return
        }
        setPhase(receiver.phase)
        activeRecID = receiver.recID
        activeDurationMs = receiver.metadata.durationMs
        activeFrames = receiver.metadata.totalFrames
        activeDroppedFrames = receiver.metadata.droppedFrames
        isSpeechActive = receiver.lastSpeechDetected
        activeMarks = receiver.metadata.marks
    }

    private func execute(_ actions: [MeetingReceiverAction]) {
        for action in actions {
            switch action {
            case .sendRecAck(let recID, let ackSeq):
                Task { [weak self] in
                    guard let self else { return }
                    let seq = self.nextSeq()
                    if let cmd = try? TonoLinkMeetingCommand.recAck(seq: seq, recID: recID, ackSeq: ackSeq) {
                        _ = try? await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                    }
                }

            case .sendRecPull(let recID, let fromSeq, let count):
                Task { [weak self] in
                    guard let self else { return }
                    let seq = self.nextSeq()
                    if let cmd = try? TonoLinkMeetingCommand.recPull(seq: seq, recID: recID, fromSeq: fromSeq, count: count) {
                        _ = try? await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
                    }
                }

            case .sendRecInfo:
                Task { [weak self] in
                    await self?.sendRecInfo()
                }

            case .sessionFinalized:
                let finishedDir = receiver?.directory
                let finishedRecID = receiver?.recID
                let finishedTitle = receiver?.metadata.title ?? "会议录音"
                let finishedDurationMs = receiver?.metadata.durationMs ?? activeDurationMs
                let finishedFrames = receiver?.metadata.totalFrames ?? activeFrames
                if let finishedDir, !finalizedMeetingIDs.insert(finishedDir.id).inserted {
                    // Idempotency guard: duplicate stop/disconnect/event cannot spawn a second pipeline.
                    return
                }
                if let finishedRecID {
                    recentlyFinalizedRecIDs[finishedRecID] = Date()
                }
                if let finishedDir {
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
                }
                accumulatedStreamingGapMs = 0
                streamingDisconnectedAt = nil
                let finishedSession = activeCaptionSessionID
                activeCaptionSessionID = nil
                disconnectGeneration &+= 1
                disconnectAutoEndTask?.cancel()
                disconnectAutoEndTask = nil
                disconnectDeadline = nil
                disconnectStartedAt = nil
                lastAudioFrameAt = nil
                isAudioFramesStalled = false
                stopPollLoop()
                stopLiveStreamingASR(clearDisplay: true)
                if let finishedSession {
                    LiveVoiceCaptionStore.shared.end(finishedSession)
                }
                receiver = nil
                activeRecordingSource = nil
                setPhase(.idle)
                activeRecID = nil
                isSpeechActive = false
                statusMessage = "录音已保存为 audio.opus"
                refreshMeetings()
                if let finishedDir, finishedFrames < 3 || finishedDurationMs < 300 {
                    // Sub-300ms stray clip: keep on disk without wasting ASR/LLM calls.
                    recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: finishedDir.id,
                        title: finishedTitle,
                        phase: .ready(at: Date())
                    ), addToTimeline: false)
                } else if let finishedDir, !asrSettings.baseURLString.isEmpty {
                    recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: finishedDir.id,
                        title: finishedTitle,
                        phase: .processing(stage: .saving, startedAt: Date())
                    ))
                    retryTranscriptionAndSummary(for: finishedDir)
                } else if let finishedDir {
                    recordTrackedMeeting(MeetingDockSnapshot(
                        meetingID: finishedDir.id,
                        title: finishedTitle,
                        phase: .ready(at: Date())
                    ))
                }
            }
        }
    }

    // MARK: - Volcengine SAUC v3 Real-Time Streaming ASR (with 4-min rotation & auto-reconnect)

    private func setLiveCaptionHealth(_ next: LiveCaptionHealth, at now: Date = Date()) {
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

    private func startLiveStreamingASRIfConfigured() {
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

    private func openFreshStreamingSegment(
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

    private func applyLiveStreamingUpdate(_ update: VolcengineStreamingUpdate) {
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

    private func stopLiveStreamingASR(clearDisplay: Bool = false) {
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

    private func sendRecInfo() async {
        let seq = nextSeq()
        if let cmd = try? TonoLinkMeetingCommand.recInfo(seq: seq) {
            _ = try? await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
        }
    }

    private func nextSeq() -> UInt16 {
        commandSeq &+= 1
        return commandSeq
    }

    private func resolveASRConfiguration() throws -> WhisperMeetingASRConfiguration {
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

    private func resolveSummaryModelConfiguration() async -> MeetingSummaryModelConfiguration? {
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

// MARK: - Live Voice Caption Store (composer-docked real-time input & output feed)

enum LiveCaptionDirection: String, Equatable, Sendable {
    case input  // 实时语音输入 / 硬件或会议转写
    case output // 实时语音播报 / 模型输出
}

struct LiveCaptionEntry: Identifiable, Equatable, Sendable {
    let id: UUID
    let direction: LiveCaptionDirection
    let sourceLabel: String
    let speaker: String?
    let text: String
    let timestamp: Date

    init(id: UUID = UUID(),
         direction: LiveCaptionDirection,
         sourceLabel: String,
         speaker: String? = nil,
         text: String,
         timestamp: Date = Date()) {
        self.id = id
        self.direction = direction
        self.sourceLabel = sourceLabel
        self.speaker = speaker
        self.text = text
        self.timestamp = timestamp
    }
}

/// Ephemeral voice-turn session store (short dictation or TTS playback only;
/// model text streaming is rendered in chat bubbles and never enters the dock).
@MainActor
@Observable
final class VoiceSessionStore {
    static let shared = VoiceSessionStore()

    private(set) var phase: VoiceDockSnapshot = .idle

    @discardableResult
    func beginListening() -> String {
        let id = UUID().uuidString
        phase = .listening(sessionID: id)
        LiveVoiceCaptionStore.shared.begin(.voice(id))
        return id
    }

    func endListening(sessionID: String) {
        if case .listening(let activeID) = phase, activeID == sessionID {
            phase = .idle
        }
        LiveVoiceCaptionStore.shared.end(.voice(sessionID))
    }

    @discardableResult
    func beginSpeaking(text: String) -> String {
        let id = UUID().uuidString
        phase = .speaking(sessionID: id, text: text)
        LiveVoiceCaptionStore.shared.begin(.voice(id))
        if !text.isEmpty {
            LiveVoiceCaptionStore.shared.updatePartial(
                text: text,
                for: .voice(id),
                direction: .output,
                sourceLabel: "语音播报"
            )
        }
        return id
    }

    func updateSpeaking(sessionID: String, text: String) {
        guard case .speaking(let activeID, _) = phase, activeID == sessionID else { return }
        phase = .speaking(sessionID: sessionID, text: text)
        LiveVoiceCaptionStore.shared.updatePartial(
            text: text,
            for: .voice(sessionID),
            direction: .output,
            sourceLabel: "语音播报"
        )
    }

    func endSpeaking(sessionID: String) {
        if case .speaking(let activeID, _) = phase, activeID == sessionID {
            phase = .idle
        }
        LiveVoiceCaptionStore.shared.end(.voice(sessionID))
    }

    func stopSpeaking() {
        if case .speaking(let activeID, _) = phase {
            phase = .idle
            LiveVoiceCaptionStore.shared.end(.voice(activeID))
        }
        TonoLinkVoiceHost.shared.stopSpeaking()
    }
}

/// Shared app-level visibility tracker for `LiveVoiceCaptionDock` across all mounted
/// views (`BotChatPage`, `ChatPage`, sheets). Wraps pure `DockVisibilityState` and
/// listens to `UIApplication` foreground/background notifications directly (avoiding
/// scene-phase hooks in Views) so lock-screen/background time never burns
/// terminal banner TTLs and returning to foreground immediately reconciles deadlines.
@MainActor
@Observable
final class DockVisibilityTracker {
    static let shared = DockVisibilityTracker()

    private(set) var state: DockVisibilityState
    @ObservationIgnored private var observers: [NSObjectProtocol] = []

    init() {
        let active = UIApplication.shared.applicationState == .active
        self.state = DockVisibilityState(isSceneActive: active, visibleDockCount: 0)
        let center = NotificationCenter.default
        let becomeActive = center.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                let now = Date()
                self?.state.setSceneActive(true, at: now)
                MeetingRecordingStore.shared.reconcile(now: now)
            }
        }
        let resignActive = center.addObserver(
            forName: UIApplication.willResignActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.state.setSceneActive(false, at: Date())
            }
        }
        self.observers = [becomeActive, resignActive]
    }

    func dockDidAppear(at now: Date = Date()) {
        var next = state
        next.incrementVisibleDock(at: now)
        if next != state {
            state = next
        }
    }

    func dockDidDisappear(at now: Date = Date()) {
        var next = state
        next.decrementVisibleDock(at: now)
        if next != state {
            state = next
        }
    }

    func noteVisible(_ key: DockPhaseKey, at now: Date = Date()) {
        var next = state
        next.noteVisible(key, at: now)
        if next != state {
            state = next
        }
    }

    func dismiss(_ key: DockPhaseKey) {
        var next = state
        next.dismiss(key)
        if next != state {
            state = next
        }
    }

    func clearMeeting(_ meetingID: String) {
        var next = state
        next.clearMeeting(meetingID)
        if next != state {
            state = next
        }
    }
}

/// Pure session-scoped live text caption buffer. Owns NO dock visibility or linger
/// timers; every write mutates a single atomic `CaptionBufferSnapshot` and checks
/// `session == targetSession` so late callbacks from a stopped ASR stream are dropped
/// and `commit` never produces an intermediate empty-text blink.
@MainActor
@Observable
final class LiveVoiceCaptionStore {
    static let shared = LiveVoiceCaptionStore()

    private(set) var buffer = CaptionBufferSnapshot()
    private(set) var committedEntries: [LiveCaptionEntry] = []

    var session: CaptionSessionID? { buffer.session }
    var displayedText: String { buffer.partialText }
    var lastTextAt: Date? { buffer.lastTextAt }
    var snapshot: CaptionBufferSnapshot { buffer }

    private var revealTask: Task<Void, Never>?
    private var targetChars: [Character] = []
    private var shownChars: [Character] = []

    func begin(_ nextSession: CaptionSessionID) {
        revealTask?.cancel()
        revealTask = nil
        committedEntries = []
        targetChars = []
        shownChars = []
        buffer = CaptionBufferSnapshot(session: nextSession)
    }

    func updatePartial(text: String,
                       for targetSession: CaptionSessionID,
                       direction: LiveCaptionDirection,
                       sourceLabel: String) {
        guard buffer.session == targetSession else { return }
        let cleaned = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return }
        let now = Date()
        driveSmoothedReveal(to: cleaned, for: targetSession, at: now)
    }

    func clearPartial(for targetSession: CaptionSessionID) {
        guard buffer.session == targetSession else { return }
        revealTask?.cancel()
        revealTask = nil
        targetChars = []
        shownChars = []
        if !buffer.partialText.isEmpty {
            buffer = CaptionBufferSnapshot(
                session: targetSession,
                partialText: "",
                partialUpdatedAt: buffer.partialUpdatedAt,
                latestFinalText: buffer.latestFinalText,
                finalUpdatedAt: buffer.finalUpdatedAt,
                lastTextAt: buffer.lastTextAt
            )
        }
    }

    func commit(text: String,
                for targetSession: CaptionSessionID,
                direction: LiveCaptionDirection,
                sourceLabel: String,
                speaker: String? = nil) {
        guard buffer.session == targetSession else { return }
        let cleaned = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return }
        let now = Date()
        revealTask?.cancel()
        revealTask = nil
        targetChars = []
        shownChars = []

        let isDuplicate: Bool = {
            guard let first = committedEntries.first else { return false }
            return first.direction == direction
                && first.text == cleaned
                && now.timeIntervalSince(first.timestamp) < 5
        }()
        if !isDuplicate {
            committedEntries.insert(
                LiveCaptionEntry(
                    direction: direction,
                    sourceLabel: sourceLabel,
                    speaker: speaker,
                    text: cleaned,
                    timestamp: now
                ),
                at: 0
            )
            if committedEntries.count > 24 {
                committedEntries.removeLast(committedEntries.count - 24)
            }
        }
        // Single atomic transition: clear partial & publish latest final together (zero blink).
        buffer = CaptionBufferSnapshot(
            session: targetSession,
            partialText: "",
            partialUpdatedAt: buffer.partialUpdatedAt,
            latestFinalText: cleaned,
            finalUpdatedAt: now,
            lastTextAt: now
        )
    }

    func end(_ targetSession: CaptionSessionID) {
        guard buffer.session == targetSession else { return }
        revealTask?.cancel()
        revealTask = nil
        committedEntries = []
        targetChars = []
        shownChars = []
        buffer = CaptionBufferSnapshot()
    }

    /// Smoothed streaming ASR text helper: keep longest common prefix in place and
    /// pace newly appended characters adaptively (34ms / 24ms / 16ms / 10ms).
    private func driveSmoothedReveal(to text: String, for targetSession: CaptionSessionID, at now: Date) {
        let nextChars = Array(text)
        targetChars = nextChars
        let lcp = longestCommonPrefix(shownChars, nextChars)
        let sameUtterance = lcp >= 2 || (lcp == 1 && (shownChars.count <= 3 || nextChars.count <= 3))

        if sameUtterance {
            let startLen = min(shownChars.count, nextChars.count)
            shownChars = Array(nextChars.prefix(startLen))
        } else {
            shownChars = nextChars.isEmpty ? [] : [nextChars[0]]
        }
        buffer = CaptionBufferSnapshot(
            session: targetSession,
            partialText: String(shownChars),
            partialUpdatedAt: now,
            latestFinalText: buffer.latestFinalText,
            finalUpdatedAt: buffer.finalUpdatedAt,
            lastTextAt: now
        )

        revealTask?.cancel()
        guard shownChars.count < nextChars.count else { return }

        revealTask = Task { [weak self] in
            while let self, !Task.isCancelled,
                  self.buffer.session == targetSession,
                  self.shownChars.count < self.targetChars.count {
                let remaining = self.targetChars.count - self.shownChars.count
                let delayMs: Int
                if remaining <= 3 {
                    delayMs = 34
                } else if remaining <= 8 {
                    delayMs = 24
                } else if remaining <= 18 {
                    delayMs = 16
                } else {
                    delayMs = 10
                }
                try? await Task.sleep(for: .milliseconds(delayMs))
                guard !Task.isCancelled, self.buffer.session == targetSession else { return }
                let step = remaining > 28 ? min(remaining, 3) : 1
                let nextCount = min(self.targetChars.count, self.shownChars.count + step)
                self.shownChars = Array(self.targetChars.prefix(nextCount))
                self.buffer = CaptionBufferSnapshot(
                    session: targetSession,
                    partialText: String(self.shownChars),
                    partialUpdatedAt: now,
                    latestFinalText: self.buffer.latestFinalText,
                    finalUpdatedAt: self.buffer.finalUpdatedAt,
                    lastTextAt: max(now, self.buffer.lastTextAt ?? now)
                )
            }
        }
    }

    private func longestCommonPrefix(_ a: [Character], _ b: [Character]) -> Int {
        let limit = min(a.count, b.count)
        var i = 0
        while i < limit && a[i] == b[i] { i += 1 }
        return i
    }
}
