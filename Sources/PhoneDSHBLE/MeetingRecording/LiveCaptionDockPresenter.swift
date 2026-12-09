// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Pure state-machine presenter and shared visibility
// tracker for the chat composer's live voice & meeting recording dock.
// Guarantees:
//   - Multi-meeting deterministic resolution with exact `nextWakeAt` scheduling
//   - Phase-scoped dismissal & visible-only TTL accumulation (pauses in background)
//   - Session-ID guarded monotonic caption text (no regression on empty partial)
//   - Type-safe isolation between `.meeting` and `.voice` modes

import Foundation

/// Identifies the owner of the ephemeral live caption text buffer so late
/// callbacks from a finished stream are discarded instead of reviving the dock.
public enum CaptionSessionID: Hashable, Sendable {
    case meeting(String)
    case voice(String)
}

/// Composable pause/interruption blockers during a live meeting recording.
/// Priority when multiple blockers coexist: `linkLost > call > manual`.
public enum MeetingRecordingBlocker: Hashable, Sendable {
    case manual
    case call
    case linkLost(deadline: Date)
}

/// Post-recording asynchronous cloud pipeline stages shown in the dock.
public enum MeetingProcessingStage: String, Equatable, Sendable {
    case saving
    case transcribing
    case summarizing

    public var displayText: String {
        switch self {
        case .saving: return "保存录音…"
        case .transcribing: return "转写中…"
        case .summarizing: return "生成纪要…"
        }
    }
}

/// Coarse phase category used to scope dismissals and visible TTL anchors so
/// dismissing `.processing` never suppresses a later `.ready` or `.failed` notice.
public enum MeetingDockPhaseKind: String, Hashable, Sendable {
    case live
    case processing
    case ready
    case failed
}

/// Composite key scoping visibility TTL and dismissal strictly to `(meetingID, phaseKind)`.
public struct DockPhaseKey: Hashable, Sendable {
    public var meetingID: String
    public var phaseKind: MeetingDockPhaseKind

    public init(meetingID: String, phaseKind: MeetingDockPhaseKind) {
        self.meetingID = meetingID
        self.phaseKind = phaseKind
    }
}

/// Health of the real-time streaming ASR channel during a live meeting recording.
public enum LiveCaptionHealth: Equatable, Sendable {
    case healthy
    case reconnecting
    case unavailable
}

/// Lifecycle phase of a meeting projected into the dock. All timestamps are
/// captured at transition time (never synthesized inside computed getters).
public enum MeetingDockPhase: Equatable, Sendable {
    case live(
        blockers: Set<MeetingRecordingBlocker>,
        activeDurationMs: UInt64,
        audioFramesStalled: Bool = false,
        captionHealth: LiveCaptionHealth = .healthy
    )
    case processing(stage: MeetingProcessingStage, startedAt: Date)
    case ready(at: Date)
    case failed(stage: MeetingProcessingStage, at: Date)

    public var phaseKind: MeetingDockPhaseKind {
        switch self {
        case .live: return .live
        case .processing: return .processing
        case .ready: return .ready
        case .failed: return .failed
        }
    }

    public var eventTimestamp: Date {
        switch self {
        case .live: return .distantFuture
        case .processing(_, let startedAt): return startedAt
        case .ready(let at): return at
        case .failed(_, let at): return at
        }
    }
}

/// Value snapshot of one meeting's authoritative dock-relevant state.
public struct MeetingDockSnapshot: Equatable, Sendable {
    public var meetingID: String
    public var title: String
    public var phase: MeetingDockPhase

    public init(meetingID: String, title: String, phase: MeetingDockPhase) {
        self.meetingID = meetingID
        self.title = title
        self.phase = phase
    }

    public var phaseKey: DockPhaseKey {
        DockPhaseKey(meetingID: meetingID, phaseKind: phase.phaseKind)
    }
}

/// Ephemeral voice-turn state (dictation or TTS playback; never model text streaming).
public enum VoiceDockSnapshot: Equatable, Sendable {
    case idle
    case listening(sessionID: String)
    case speaking(sessionID: String, text: String)
}

/// Atomic snapshot of the session-bound live caption text buffer.
public struct CaptionBufferSnapshot: Equatable, Sendable {
    public var session: CaptionSessionID?
    public var partialText: String
    public var partialUpdatedAt: Date?
    public var latestFinalText: String?
    public var finalUpdatedAt: Date?
    public var lastTextAt: Date?

    public init(session: CaptionSessionID? = nil,
                partialText: String = "",
                partialUpdatedAt: Date? = nil,
                latestFinalText: String? = nil,
                finalUpdatedAt: Date? = nil,
                lastTextAt: Date? = nil) {
        self.session = session
        self.partialText = partialText
        self.partialUpdatedAt = partialUpdatedAt
        self.latestFinalText = latestFinalText
        self.finalUpdatedAt = finalUpdatedAt
        self.lastTextAt = lastTextAt ?? maxDate(partialUpdatedAt, finalUpdatedAt)
    }
}

private func maxDate(_ lhs: Date?, _ rhs: Date?) -> Date? {
    switch (lhs, rhs) {
    case (let a?, let b?): return max(a, b)
    case (let a?, nil): return a
    case (nil, let b?): return b
    case (nil, nil): return nil
    }
}

/// SF Symbol icon semantics for the left indicator slot (zero emoji).
public enum LiveCaptionDockIcon: Equatable, Sendable {
    case recordingWaveform
    case audioStalled
    case pausedManual
    case pausedCall
    case linkDisconnected
    case processingSpinner
    case readyCheck
    case failedAlert
    case voiceListening
    case voiceSpeaking
}

/// Meeting-only action button semantics (impossible to construct in `.voice` mode).
public enum MeetingDockActionKind: Equatable, Sendable {
    case openLiveTranscript
    case resumeRecording
    case saveImmediately
    case openDetail
    case openMeetingList
    case retryProcessing
}

/// Distinguishes text slot kind so SwiftUI only cross-fades slot kind changes
/// (caption <-> timer) and suppresses animations on per-character partial updates.
public enum DockTextSlotKind: Equatable, Sendable {
    case liveCaption
    case statusTimer
    case processingStatus
    case terminalNotice
}

public struct MeetingDockPresentation: Equatable, Sendable {
    public var meetingID: String
    public var phaseKey: DockPhaseKey
    public var mergedMeetingIDs: [String]
    public var icon: LiveCaptionDockIcon
    public var text: String
    public var slotKind: DockTextSlotKind
    public var isLiveActive: Bool
    public var allowsDrawer: Bool
    public var allowsDismiss: Bool
    public var actionKind: MeetingDockActionKind
    public var actionLabel: String
    public var actionSymbol: String

    public init(meetingID: String,
                phaseKey: DockPhaseKey,
                mergedMeetingIDs: [String] = [],
                icon: LiveCaptionDockIcon,
                text: String,
                slotKind: DockTextSlotKind,
                isLiveActive: Bool,
                allowsDrawer: Bool,
                allowsDismiss: Bool,
                actionKind: MeetingDockActionKind,
                actionLabel: String,
                actionSymbol: String) {
        self.meetingID = meetingID
        self.phaseKey = phaseKey
        self.mergedMeetingIDs = mergedMeetingIDs.isEmpty ? [meetingID] : mergedMeetingIDs
        self.icon = icon
        self.text = text
        self.slotKind = slotKind
        self.isLiveActive = isLiveActive
        self.allowsDrawer = allowsDrawer
        self.allowsDismiss = allowsDismiss
        self.actionKind = actionKind
        self.actionLabel = actionLabel
        self.actionSymbol = actionSymbol
    }
}

public struct VoiceDockPresentation: Equatable, Sendable {
    public var icon: LiveCaptionDockIcon
    public var text: String
    public var canStopSpeaking: Bool

    public init(icon: LiveCaptionDockIcon, text: String, canStopSpeaking: Bool) {
        self.icon = icon
        self.text = text
        self.canStopSpeaking = canStopSpeaking
    }
}

/// Output model projected directly onto `LiveVoiceCaptionDock`.
public enum LiveCaptionDockModel: Equatable, Sendable {
    case hidden
    case meeting(MeetingDockPresentation)
    case voice(VoiceDockPresentation)
}

/// Resolution result pairing the pure display model with the exact earliest
/// next wakeup timestamp (nil when no timer tick is needed — zero idle polling).
public struct LiveCaptionDockResolution: Equatable, Sendable {
    public var model: LiveCaptionDockModel
    public var nextWakeAt: Date?

    public init(model: LiveCaptionDockModel, nextWakeAt: Date? = nil) {
        self.model = model
        self.nextWakeAt = nextWakeAt
    }
}

/// Pure testable value tracker for visible-only TTL accumulation and phase-scoped
/// dismissals across multiple mounted views and foreground/background transitions.
/// Exposure accumulates ONLY when `isSceneActive && visibleDockCount > 0`, and
/// multiple simultaneously mounted docks share one single accumulator (never 2x).
public struct DockVisibilityState: Equatable, Sendable {
    public struct Exposure: Equatable, Sendable {
        public var accumulatedSeconds: TimeInterval
        public var activeSince: Date?

        public init(accumulatedSeconds: TimeInterval = 0, activeSince: Date? = nil) {
            self.accumulatedSeconds = accumulatedSeconds
            self.activeSince = activeSince
        }

        public func elapsed(at now: Date) -> TimeInterval {
            let live = activeSince.map { max(0, now.timeIntervalSince($0)) } ?? 0
            return accumulatedSeconds + live
        }

        /// Exact anchor-stable expiration Date (zero floating-point drift across unrelated renders).
        public func expiryDate(ttl: TimeInterval) -> Date? {
            guard let since = activeSince else { return nil }
            let remaining = ttl - accumulatedSeconds
            return since.addingTimeInterval(max(0, remaining))
        }
    }

    public private(set) var isSceneActive: Bool
    public private(set) var visibleDockCount: Int
    public private(set) var exposures: [DockPhaseKey: Exposure]
    public private(set) var dismissed: Set<DockPhaseKey>

    public var isEffectivelyVisible: Bool {
        isSceneActive && visibleDockCount > 0
    }

    public init(isSceneActive: Bool = true,
                visibleDockCount: Int = 1,
                exposures: [DockPhaseKey: Exposure] = [:],
                dismissed: Set<DockPhaseKey> = []) {
        self.isSceneActive = isSceneActive
        self.visibleDockCount = max(0, visibleDockCount)
        self.exposures = exposures
        self.dismissed = dismissed
    }

    public mutating func setSceneActive(_ active: Bool, at now: Date) {
        let wasVisible = isEffectivelyVisible
        isSceneActive = active
        reconcileVisibilityTransition(wasVisible: wasVisible, now: now)
    }

    public mutating func incrementVisibleDock(at now: Date) {
        let wasVisible = isEffectivelyVisible
        visibleDockCount += 1
        reconcileVisibilityTransition(wasVisible: wasVisible, now: now)
    }

    public mutating func decrementVisibleDock(at now: Date) {
        let wasVisible = isEffectivelyVisible
        visibleDockCount = max(0, visibleDockCount - 1)
        reconcileVisibilityTransition(wasVisible: wasVisible, now: now)
    }

    private mutating func reconcileVisibilityTransition(wasVisible: Bool, now: Date) {
        let nowVisible = isEffectivelyVisible
        guard nowVisible != wasVisible else { return }
        for (key, var exp) in exposures {
            if nowVisible {
                if exp.activeSince == nil { exp.activeSince = now }
            } else if let since = exp.activeSince {
                exp.accumulatedSeconds += max(0, now.timeIntervalSince(since))
                exp.activeSince = nil
            }
            exposures[key] = exp
        }
    }

    public mutating func noteVisible(_ key: DockPhaseKey, at now: Date) {
        guard key.phaseKind == .ready || key.phaseKind == .failed else { return }
        if var existing = exposures[key] {
            if isEffectivelyVisible && existing.activeSince == nil {
                existing.activeSince = now
                exposures[key] = existing
            }
        } else {
            exposures[key] = Exposure(accumulatedSeconds: 0, activeSince: isEffectivelyVisible ? now : nil)
        }
    }

    public mutating func dismiss(_ key: DockPhaseKey) {
        dismissed.insert(key)
    }

    public mutating func clearMeeting(_ meetingID: String) {
        dismissed = dismissed.filter { $0.meetingID != meetingID }
        exposures = exposures.filter { $0.key.meetingID != meetingID }
    }

    public func visibleElapsed(for key: DockPhaseKey, at now: Date) -> TimeInterval {
        exposures[key]?.elapsed(at: now) ?? 0
    }

    /// Returns the exact anchor-stable expiration timestamp when visible, or nil when paused.
    public func nextExpiryDate(for key: DockPhaseKey, ttl: TimeInterval, at now: Date) -> Date? {
        guard isEffectivelyVisible else { return nil }
        if let exp = exposures[key], let anchorExpiry = exp.expiryDate(ttl: ttl) {
            return anchorExpiry > now ? anchorExpiry : nil
        }
        return now.addingTimeInterval(ttl)
    }
}

/// Pure, side-effect-free presenter mapping authoritative stores to `LiveCaptionDockResolution`.
public enum LiveCaptionDockPresenter {
    /// Seconds of silence after the last recognized utterance (partial or final)
    /// before the recording dock falls back to `"录音中 · MM:SS"`.
    public static let silenceTimerThreshold: TimeInterval = 10.0
    /// Visible active-foreground TTL before a finished `"纪要已生成"` banner auto-dismisses.
    public static let readyVisibleTTL: TimeInterval = 8.0
    /// Visible active-foreground TTL before a failed summary banner auto-dismisses.
    public static let failedVisibleTTL: TimeInterval = 60.0
    /// Processing elapsed threshold after which copy reassures background completion.
    public static let longProcessingThreshold: TimeInterval = 90.0
    /// Tail character cap for single-line partial display to prevent wild reflows.
    public static let maxCaptionTailCharacters: Int = 28

    /// Convenience single-meeting overload for callers and focused tests.
    public static func resolve(
        meeting: MeetingDockSnapshot?,
        voice: VoiceDockSnapshot,
        captions: CaptionBufferSnapshot,
        now: Date,
        visibility: DockVisibilityState = DockVisibilityState()
    ) -> LiveCaptionDockResolution {
        resolve(
            meetings: meeting.map { [$0] } ?? [],
            voice: voice,
            captions: captions,
            now: now,
            visibility: visibility
        )
    }

    /// Multi-meeting authoritative resolution.
    /// Priority: `live > undismissed unexpired ready/failed (merged if >=2 ready) > undismissed processing > voice > hidden`.
    public static func resolve(
        meetings: [MeetingDockSnapshot],
        voice: VoiceDockSnapshot,
        captions: CaptionBufferSnapshot,
        now: Date,
        visibility: DockVisibilityState = DockVisibilityState()
    ) -> LiveCaptionDockResolution {
        // 1. Live meeting always wins and suppresses voice mode (mic exclusivity).
        if let live = meetings.first(where: { $0.phase.phaseKind == .live }) {
            return resolveLiveMeeting(meeting: live, captions: captions, now: now)
        }

        // 2. Unexpired, undismissed terminal notices (ready / failed), newest first.
        let activeReady = meetings.filter { snap in
            guard case .ready = snap.phase else { return false }
            let key = snap.phaseKey
            guard !visibility.dismissed.contains(key) else { return false }
            return visibility.visibleElapsed(for: key, at: now) < readyVisibleTTL
        }.sorted { $0.phase.eventTimestamp > $1.phase.eventTimestamp }

        let activeFailed = meetings.filter { snap in
            guard case .failed = snap.phase else { return false }
            let key = snap.phaseKey
            guard !visibility.dismissed.contains(key) else { return false }
            return visibility.visibleElapsed(for: key, at: now) < failedVisibleTTL
        }.sorted { $0.phase.eventTimestamp > $1.phase.eventTimestamp }

        // Failed has higher urgency than ready if newer; otherwise ready wins.
        if let topFailed = activeFailed.first,
           (activeReady.first == nil || topFailed.phase.eventTimestamp >= activeReady[0].phase.eventTimestamp) {
            let key = topFailed.phaseKey
            let wakeAt = visibility.nextExpiryDate(for: key, ttl: failedVisibleTTL, at: now)
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: topFailed.meetingID,
                    phaseKey: key,
                    icon: .failedAlert,
                    text: "纪要生成失败，录音已保存",
                    slotKind: .terminalNotice,
                    isLiveActive: false,
                    allowsDrawer: false,
                    allowsDismiss: true,
                    actionKind: .retryProcessing,
                    actionLabel: "重试",
                    actionSymbol: "arrow.clockwise"
                )),
                nextWakeAt: wakeAt
            )
        }

        if !activeReady.isEmpty {
            let top = activeReady[0]
            let key = top.phaseKey
            let wakeAt = visibility.nextExpiryDate(for: key, ttl: readyVisibleTTL, at: now)
            if activeReady.count >= 2 {
                return LiveCaptionDockResolution(
                    model: .meeting(MeetingDockPresentation(
                        meetingID: top.meetingID,
                        phaseKey: key,
                        mergedMeetingIDs: activeReady.map(\.meetingID),
                        icon: .readyCheck,
                        text: "\(activeReady.count) 份纪要已生成",
                        slotKind: .terminalNotice,
                        isLiveActive: false,
                        allowsDrawer: false,
                        allowsDismiss: true,
                        actionKind: .openMeetingList,
                        actionLabel: "查看",
                        actionSymbol: "doc.text"
                    )),
                    nextWakeAt: wakeAt
                )
            }
            let trimmedTitle = top.title.trimmingCharacters(in: .whitespacesAndNewlines)
            let text = trimmedTitle.isEmpty ? "纪要已生成" : "纪要已生成 · \(trimmedTitle)"
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: top.meetingID,
                    phaseKey: key,
                    icon: .readyCheck,
                    text: text,
                    slotKind: .terminalNotice,
                    isLiveActive: false,
                    allowsDrawer: false,
                    allowsDismiss: true,
                    actionKind: .openDetail,
                    actionLabel: "查看",
                    actionSymbol: "doc.text"
                )),
                nextWakeAt: wakeAt
            )
        }

        // 3. Undismissed background processing (newest first).
        let activeProcessing = meetings.filter { snap in
            guard case .processing = snap.phase else { return false }
            return !visibility.dismissed.contains(snap.phaseKey)
        }.sorted { $0.phase.eventTimestamp > $1.phase.eventTimestamp }

        if let proc = activeProcessing.first, case .processing(let stage, let startedAt) = proc.phase {
            let elapsed = max(0, now.timeIntervalSince(startedAt))
            let isLong = elapsed >= longProcessingThreshold
            let text = isLong ? "仍在后台处理，完成后可查看" : stage.displayText
            let wakeAt = isLong ? nil : startedAt.addingTimeInterval(longProcessingThreshold)
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: proc.meetingID,
                    phaseKey: proc.phaseKey,
                    icon: .processingSpinner,
                    text: text,
                    slotKind: .processingStatus,
                    isLiveActive: false,
                    allowsDrawer: false,
                    allowsDismiss: true,
                    actionKind: .openDetail,
                    actionLabel: "详情",
                    actionSymbol: "doc.text"
                )),
                nextWakeAt: wakeAt
            )
        }

        // 4. Ephemeral voice listening / speaking (never has a meeting action).
        switch voice {
        case .idle:
            return LiveCaptionDockResolution(model: .hidden, nextWakeAt: nil)
        case .listening(let sessionID):
            let matchedPartial = (captions.session == .voice(sessionID))
                ? tailTruncated(captions.partialText)
                : ""
            return LiveCaptionDockResolution(
                model: .voice(VoiceDockPresentation(
                    icon: .voiceListening,
                    text: matchedPartial.isEmpty ? "正在聆听…" : matchedPartial,
                    canStopSpeaking: false
                )),
                nextWakeAt: nil
            )
        case .speaking(let sessionID, let spokenText):
            let matchedPartial = (captions.session == .voice(sessionID))
                ? tailTruncated(captions.partialText)
                : ""
            let fallback = tailTruncated(spokenText)
            let display = !matchedPartial.isEmpty ? matchedPartial : (!fallback.isEmpty ? fallback : "正在播报…")
            return LiveCaptionDockResolution(
                model: .voice(VoiceDockPresentation(
                    icon: .voiceSpeaking,
                    text: display,
                    canStopSpeaking: true
                )),
                nextWakeAt: nil
            )
        }
    }

    private static func resolveLiveMeeting(
        meeting: MeetingDockSnapshot,
        captions: CaptionBufferSnapshot,
        now: Date
    ) -> LiveCaptionDockResolution {
        guard case .live(let blockers, let activeDurationMs, let audioFramesStalled, let captionHealth) = meeting.phase else {
            return LiveCaptionDockResolution(model: .hidden, nextWakeAt: nil)
        }
        let key = meeting.phaseKey
        let clock = MeetingRecordingStorage.formatTimestamp(ms: activeDurationMs)

        // Priority: linkLost > call > manual > audioStalled > active recording
        if let deadline = earliestLinkLostDeadline(in: blockers) {
            let remainingSeconds = deadline.timeIntervalSince(now)
            let remaining = max(0, Int(ceil(remainingSeconds)))
            let text = remaining > 0
                ? "蓝牙已断开 · \(remaining)秒后自动保存"
                : "蓝牙已断开 · 正在自动保存…"
            let wakeAt: Date? = {
                guard remaining > 0 else { return nil }
                // Exact anchor-stable second boundary (`deadline - (remaining - 1)`), strictly > now.
                let boundary = deadline.addingTimeInterval(-Double(remaining - 1))
                return boundary > now ? boundary : now.addingTimeInterval(0.05)
            }()
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: meeting.meetingID,
                    phaseKey: key,
                    icon: .linkDisconnected,
                    text: text,
                    slotKind: .statusTimer,
                    isLiveActive: false,
                    allowsDrawer: true,
                    allowsDismiss: false,
                    actionKind: .saveImmediately,
                    actionLabel: "立即保存",
                    actionSymbol: "square.and.arrow.down"
                )),
                nextWakeAt: wakeAt
            )
        }

        if blockers.contains(.call) {
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: meeting.meetingID,
                    phaseKey: key,
                    icon: .pausedCall,
                    text: "通话中已暂停 · \(clock)",
                    slotKind: .statusTimer,
                    isLiveActive: false,
                    allowsDrawer: true,
                    allowsDismiss: false,
                    actionKind: .resumeRecording,
                    actionLabel: "继续",
                    actionSymbol: "play.fill"
                )),
                nextWakeAt: nil
            )
        }

        if blockers.contains(.manual) {
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: meeting.meetingID,
                    phaseKey: key,
                    icon: .pausedManual,
                    text: "已暂停 · \(clock)",
                    slotKind: .statusTimer,
                    isLiveActive: false,
                    allowsDrawer: true,
                    allowsDismiss: false,
                    actionKind: .resumeRecording,
                    actionLabel: "继续",
                    actionSymbol: "play.fill"
                )),
                nextWakeAt: nil
            )
        }

        if audioFramesStalled {
            return LiveCaptionDockResolution(
                model: .meeting(MeetingDockPresentation(
                    meetingID: meeting.meetingID,
                    phaseKey: key,
                    icon: .audioStalled,
                    text: "未收到麦克风音频 · \(clock)",
                    slotKind: .statusTimer,
                    isLiveActive: false,
                    allowsDrawer: true,
                    allowsDismiss: false,
                    actionKind: .openLiveTranscript,
                    actionLabel: "转写",
                    actionSymbol: "doc.text"
                )),
                nextWakeAt: nil
            )
        }

        // Active unblocked recording: monotonic newest text (partial vs final) within 10s silence window
        if captions.session == .meeting(meeting.meetingID) {
            let newestText = selectMonotonicText(from: captions)
            if let newestText,
               let lastAt = captions.lastTextAt,
               now.timeIntervalSince(lastAt) < silenceTimerThreshold {
                let silenceWake = lastAt.addingTimeInterval(silenceTimerThreshold)
                return LiveCaptionDockResolution(
                    model: .meeting(MeetingDockPresentation(
                        meetingID: meeting.meetingID,
                        phaseKey: key,
                        icon: .recordingWaveform,
                        text: tailTruncated(newestText),
                        slotKind: .liveCaption,
                        isLiveActive: true,
                        allowsDrawer: true,
                        allowsDismiss: false,
                        actionKind: .openLiveTranscript,
                        actionLabel: "转写",
                        actionSymbol: "doc.text"
                    )),
                    nextWakeAt: silenceWake
                )
            }
        }

        // Silence >= 10s (or no speech yet): show timer + ASR health if degraded
        let fallbackText: String = {
            switch captionHealth {
            case .healthy, .unavailable:
                return "录音中 · \(clock)"
            case .reconnecting:
                return "录音中 · 实时字幕重连中 · \(clock)"
            }
        }()

        return LiveCaptionDockResolution(
            model: .meeting(MeetingDockPresentation(
                meetingID: meeting.meetingID,
                phaseKey: key,
                icon: .recordingWaveform,
                text: fallbackText,
                slotKind: .statusTimer,
                isLiveActive: true,
                allowsDrawer: true,
                allowsDismiss: false,
                actionKind: .openLiveTranscript,
                actionLabel: "转写",
                actionSymbol: "doc.text"
            )),
            nextWakeAt: nil
        )
    }

    /// Picks the monotonically newest non-empty text between partial and final so
    /// a transient empty partial between sentences never regresses to an older final.
    private static func selectMonotonicText(from captions: CaptionBufferSnapshot) -> String? {
        let partial = captions.partialText.trimmingCharacters(in: .whitespacesAndNewlines)
        let finalText = captions.latestFinalText?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        switch (partial.isEmpty, finalText.isEmpty) {
        case (false, true): return partial
        case (true, false): return finalText
        case (true, true): return nil
        case (false, false):
            if let pt = captions.partialUpdatedAt, let ft = captions.finalUpdatedAt {
                return pt >= ft ? partial : finalText
            }
            return partial
        }
    }

    private static func tailTruncated(_ raw: String) -> String {
        let cleaned = raw
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard cleaned.count > maxCaptionTailCharacters else { return cleaned }
        let chars = Array(cleaned)
        var start = chars.count - maxCaptionTailCharacters
        // Avoid slicing mid-ASCII word in mixed Chinese/English captions.
        if start > 0 && isASCIIWordChar(chars[start - 1]) && isASCIIWordChar(chars[start]) {
            var cursor = start
            while cursor < chars.count && isASCIIWordChar(chars[cursor]) {
                cursor += 1
            }
            while cursor < chars.count && chars[cursor] == " " {
                cursor += 1
            }
            if chars.count - cursor >= 6 {
                start = cursor
            }
        }
        return String(chars[start...])
    }

    private static func isASCIIWordChar(_ ch: Character) -> Bool {
        guard let scalar = ch.unicodeScalars.first, ch.unicodeScalars.count == 1 else { return false }
        return (scalar.value >= 48 && scalar.value <= 57)
            || (scalar.value >= 65 && scalar.value <= 90)
            || (scalar.value >= 97 && scalar.value <= 122)
    }

    private static func earliestLinkLostDeadline(in blockers: Set<MeetingRecordingBlocker>) -> Date? {
        var earliest: Date?
        for blocker in blockers {
            if case .linkLost(let deadline) = blocker {
                if let current = earliest {
                    if deadline < current { earliest = deadline }
                } else {
                    earliest = deadline
                }
            }
        }
        return earliest
    }
}
