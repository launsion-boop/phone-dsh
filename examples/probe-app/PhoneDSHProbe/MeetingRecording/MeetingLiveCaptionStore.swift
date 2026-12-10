// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Composer-docked real-time voice & meeting live caption stores.

import Foundation
import Observation
import PhoneDSHBLE
import UIKit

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
