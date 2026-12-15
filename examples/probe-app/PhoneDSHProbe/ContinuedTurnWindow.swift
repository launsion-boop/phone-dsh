// SPDX-License-Identifier: MIT
// phone-dsh — Probe App: iOS 26 continued-processing window for a running turn.
//
// Contract: spec/platform/whitelist.json `platform.fgs-turn-notification`
// (iOS side) and docs/protocol-changes/PC-20261215-ios-continued-turn-window.md.
//
// One `BGContinuedProcessingTask` spans one stretch of running turns (chat or
// Bot). It is submitted only while the App is in the foreground (iOS refuses a
// background submission and a second task cannot be started from the
// background), with `strategy = .fail` so it either starts now or not at all.
// The system shows the title, subtitle and progress on the lock screen and in
// the Dynamic Island, and lets the user stop it there.
//
// Progress is never invented: every tick (≤ 20 s) advances one unit only when
// the caller's liveness probe reports a real signal (new harness events, or the
// host reporting `running`). With no signal the bar stalls and iOS expires the
// task (~60 s), which is the honest outcome. The work itself still runs in the
// ordinary turn path; the launch handler does no tool work.
//
// NOT_VERIFIED on a device until the change record says otherwise.

#if canImport(BackgroundTasks) && os(iOS) && !targetEnvironment(macCatalyst)

import BackgroundTasks
import Foundation

/// Snapshot the window asks for on every tick.
struct ContinuedTurnLiveness: Sendable {
    /// The turn is still running; `false` ends the window successfully.
    var working: Bool
    /// A real progress signal arrived since the previous tick.
    var advanced: Bool
    /// Title and subtitle, localized by the caller on every tick so a
    /// language switch mid-turn reaches the system UI.
    var title: String
    var subtitle: String
}

@available(iOS 26.0, *)
@MainActor
final class ContinuedTurnWindow {
    /// Wildcard identifier family; Info.plist lists it in
    /// `BGTaskSchedulerPermittedIdentifiers`.
    nonisolated static let identifierPrefix =
        (Bundle.main.bundleIdentifier ?? "local.phone-dsh.phone-dsh")
        + ".continued-processing.turn.*"

    /// Tick period. iOS expires a continued-processing task whose progress has
    /// not moved for about a minute; 20 s leaves two missed beats of margin.
    static let tickSeconds: UInt64 = 20
    /// Fixed total: the bar is a liveness counter, not a completion
    /// estimate, so it stays near 0% and never claims to be nearly done.
    /// Device lab (2026-12-15, iPhone19,4, `fixed` variant): ran 1 h 53 min
    /// with no suspension; iOS asked "continue?" once on the lock screen
    /// ~4–5 min in, never again after "Continue".
    static let totalUnits: Int64 = 100_000

    /// Continued-processing tasks use dynamic registration: each submission
    /// registers its own concrete identifier (prefix + unique suffix) right
    /// before `submit`. The wildcard belongs in Info.plist only; registering
    /// the literal `….turn.*` string is refused by iOS (device log
    /// 2026-12-15: "registration refused" on every attempt). Identifiers are
    /// unique, so no identifier is ever registered twice.
    private nonisolated static func register(_ identifier: String) -> Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier,
                                        using: nil) { task in
            guard let continued = task as? BGContinuedProcessingTask else {
                task.setTaskCompleted(success: false)
                return
            }
            Task { @MainActor in ContinuedTurnWindow.deliver(continued) }
        }
    }

    private static var pending: [String: ContinuedTurnWindow] = [:]

    let identifier: String
    private var task: BGContinuedProcessingTask?
    private var ticks: Int64 = 0
    private var finished = false
    private var ticker: Task<Void, Never>?
    private let probe: @MainActor () -> ContinuedTurnLiveness
    private let onLaunched: @MainActor () -> Void
    private let onExpired: @MainActor () -> Void
    private let onFinished: @MainActor () -> Void

    /// True once iOS launched the task and until it ends; only then is the
    /// process held resident by this window.
    var isRunning: Bool { task != nil && !finished }

    private init(identifier: String,
                 probe: @escaping @MainActor () -> ContinuedTurnLiveness,
                 onLaunched: @escaping @MainActor () -> Void,
                 onExpired: @escaping @MainActor () -> Void,
                 onFinished: @escaping @MainActor () -> Void) {
        self.identifier = identifier
        self.probe = probe
        self.onLaunched = onLaunched
        self.onExpired = onExpired
        self.onFinished = onFinished
    }

    /// Submits the window. Returns `nil` when iOS refuses (registration,
    /// background submission, system limits); the caller keeps its fallback.
    static func begin(title: String, subtitle: String,
                      probe: @escaping @MainActor () -> ContinuedTurnLiveness,
                      onLaunched: @escaping @MainActor () -> Void,
                      onExpired: @escaping @MainActor () -> Void,
                      onFinished: @escaping @MainActor () -> Void)
        -> (window: ContinuedTurnWindow?, error: String?) {
        let suffix = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let identifier = String(identifierPrefix.dropLast()) + suffix
        guard register(identifier) else { return (nil, "registration refused for \(identifier)") }
        let window = ContinuedTurnWindow(identifier: identifier,
                                         probe: probe, onLaunched: onLaunched,
                                         onExpired: onExpired,
                                         onFinished: onFinished)
        pending[identifier] = window
        let request = BGContinuedProcessingTaskRequest(identifier: identifier,
                                                       title: title,
                                                       subtitle: subtitle)
        request.strategy = .fail
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            pending[identifier] = nil
            return (nil, "\(error)")
        }
        return (window, nil)
    }

    private static func deliver(_ launched: BGContinuedProcessingTask) {
        guard let window = pending.removeValue(forKey: launched.identifier),
              !window.finished else {
            launched.setTaskCompleted(success: true)
            return
        }
        window.attach(launched)
    }

    private func attach(_ launched: BGContinuedProcessingTask) {
        task = launched
        launched.progress.totalUnitCount = Self.totalUnits
        launched.progress.completedUnitCount = 0
        launched.expirationHandler = { [weak self] in
            Task { @MainActor in self?.expire() }
        }
        onLaunched()
        ticker = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let self, !self.finished else { return }
                self.tick()
                try? await Task.sleep(nanoseconds: Self.tickSeconds * 1_000_000_000)
            }
        }
    }

    private func tick() {
        guard let task, !finished else { return }
        let state = probe()
        guard state.working else {
            finish(success: true)
            return
        }
        task.updateTitle(state.title, subtitle: state.subtitle)
        guard state.advanced else { return }
        ticks += 1
        task.progress.completedUnitCount = min(ticks, Self.totalUnits - 1)
    }

    /// The turn ended (or the caller gave up): fill the bar and release.
    func finish(success: Bool) {
        guard !finished else { return }
        finished = true
        ticker?.cancel()
        ticker = nil
        Self.pending[identifier] = nil
        if let task {
            task.progress.completedUnitCount = task.progress.totalUnitCount
            task.expirationHandler = nil
            task.setTaskCompleted(success: success)
        }
        task = nil
        onFinished()
    }

    /// iOS expired the task: the user stopped it from the system UI, or
    /// progress stalled. The work loses its residency.
    private func expire() {
        guard !finished else { return }
        finished = true
        ticker?.cancel()
        ticker = nil
        task?.setTaskCompleted(success: false)
        task = nil
        onExpired()
    }
}

#endif
