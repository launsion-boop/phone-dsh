// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Core meeting recording store, BLE/USB session driver, and dock projections.

import AVFoundation
import Foundation
import Observation
import PhoneDSH
import PhoneDSHBLE
import ProbeKit
import UIKit

@MainActor
@Observable
final class MeetingRecordingStore {
    static let shared = MeetingRecordingStore()

    let storage: MeetingRecordingStorage

    // Live hardware / session state
    var isBoardConnected = false
    var boardName = "未连接"
    var availableAudioSources: [MeetingAudioSourceDescriptor] = []
    var selectedSourceID: String? = UserDefaults.standard.string(forKey: "pdsh.meeting.selectedAudioSourceID")
    var activeRecordingSource: MeetingAudioSourceDescriptor?
    var isScanningOmiBLE = false
    var phase: MeetingLivePhase = .idle
    var activeRecID: UInt32?
    var activeDurationMs: UInt64 = 0
    var activeFrames: Int = 0
    var activeDroppedFrames: Int = 0
    var bufferedFramesOnBoard: UInt32 = 0
    var isSpeechActive = false
    var activeMarks: [MeetingMark] = []
    var statusMessage: String?
    var errorMessage: String?

    // Live Volcengine SAUC v3 streaming captions (during active recording)
    var isLiveStreamingASR = false
    var livePartialText = ""
    var liveCommittedUtterances: [VolcengineStreamingUtterance] = []
    var liveStreamStatus: String?

    // Saved meetings & settings
    var meetings: [MeetingRecordItem] = []
    var processingMeetingIDs: Set<String> = []
    var disconnectDeadline: Date?
    var dockTrackedMeetings: [String: MeetingDockSnapshot] = [:]
    var sessionTimelineMeetingIDs: [String] = []
    var lastAudioFrameAt: Date?
    var isAudioFramesStalled = false
    var liveCaptionHealth: LiveCaptionHealth = .unavailable
    var asrSettings: MeetingASRSettings = MeetingASRSettings.load()

    enum StreamingAudioChunk: Sendable {
        case opus(Data)
        case pcm16(Data)
    }

    final class DirectRecordingSession {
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

    var receiver: MeetingRecordingReceiver?
    var directSession: DirectRecordingSession?
    let systemMicCapture = SystemMicrophoneCapture()
    let omiBLEClient = OmiBLEAudioClient()
    @ObservationIgnored var activeLANAudioSession: URLSession?
    @ObservationIgnored var activeLANAudioDelegate: PinnedLANAudioSessionDelegate?
    @ObservationIgnored var activeLANAudioClient: OpenDeviceLANAudioStreamClient?
    @ObservationIgnored var routeRefreshObserver: NSObjectProtocol?
    var phaseEnteredAt: Date = Date()
    var audioWatchdogAnchor: Date = Date()
    var pollTask: Task<Void, Never>?
    var disconnectAutoEndTask: Task<Void, Never>?
    var disconnectStartedAt: Date?
    var disconnectGeneration: UInt64 = 0
    var finalizedMeetingIDs: Set<String> = []
    var recentlyFinalizedRecIDs: [UInt32: Date] = [:]
    var activePipelineTasks: [String: Task<Void, Never>] = [:]
    var backgroundExpiredDirectories: [String: MeetingDirectory] = [:]
    var liveFallbackUtterances: [String: [VolcengineStreamingUtterance]] = [:]
    var liveFallbackGapMs: [String: UInt64] = [:]
    var streamingDisconnectedAt: Date?
    var accumulatedStreamingGapMs: UInt64 = 0
    static let audioStallThresholdSeconds: TimeInterval = 8.0
    var streamingASR: VolcengineStreamingASRSession?
    var streamingPacketContinuation: AsyncStream<StreamingAudioChunk>.Continuation?
    var streamingPumpTask: Task<Void, Never>?
    var streamingGeneration: UInt64 = 0
    var activeCaptionSessionID: CaptionSessionID?
    var priorSegmentUtterances: [VolcengineStreamingUtterance] = []
    var fullPriorSegmentUtterances: [VolcengineStreamingUtterance] = []
    var currentSegmentUtterances: [VolcengineStreamingUtterance] = []
    var commandSeq: UInt16 = 50_000
    var pendingReconnectRecovery = false
    var usbSession: TonoLinkUSBSession?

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

    func setPhase(_ next: MeetingLivePhase, now: Date = Date()) {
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

    func recordTrackedMeeting(_ snapshot: MeetingDockSnapshot, addToTimeline: Bool = true) {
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

    func reconcileAudioStall(now: Date) {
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

    func scheduleDisconnectAutoFinalize(now: Date = Date()) {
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
        DebugTelemetry.action("meeting", "start_recording", fields: [
            "source": source.kind.rawValue,
        ])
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


    func pauseRecording() {
        DebugTelemetry.action("meeting", "pause_recording", fields: [
            "direct": directSession != nil,
        ])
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
        DebugTelemetry.action("meeting", "stop_recording", fields: [
            "direct": directSession != nil,
            "has_active_rec": activeRecID != nil,
        ])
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


    // MARK: - Internal State Machine Driver

    func handleMeetingEvent(_ event: TonoLinkMeetingEvent) {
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

    func findCompletedMeeting(recID: UInt32, deviceID: String) -> MeetingRecordItem? {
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

    func ensureReceiver(recID: UInt32) {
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

    func startPollLoop() {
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

    func stopPollLoop() {
        pollTask?.cancel()
        pollTask = nil
    }

    func syncReceiverSnapshot() {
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

    func execute(_ actions: [MeetingReceiverAction]) {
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


    func sendRecInfo() async {
        let seq = nextSeq()
        if let cmd = try? TonoLinkMeetingCommand.recInfo(seq: seq) {
            _ = try? await TonoLinkVoiceHost.shared.sendMeetingCommand(cmd, seq: seq)
        }
    }

    func nextSeq() -> UInt16 {
        commandSeq &+= 1
        return commandSeq
    }

}
