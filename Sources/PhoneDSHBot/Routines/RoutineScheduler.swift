// SPDX-License-Identifier: MIT

import Foundation

public actor RoutineScheduler {
    public typealias Runner = @Sendable (RoutineRunRequest) async -> RoutineExecutionResult
    public typealias CancelRunner = @Sendable (RoutineCancellation) async -> RoutineCancellationResult
    public typealias Availability = @Sendable (String) async -> Bool
    public typealias Sleeper = @Sendable (Int64) async -> Void
    public typealias ApprovalCanceller = @Sendable (String) async -> Bool
    /// PLAN §2.9: called after a state change that can move the Bot's earliest
    /// routine due time. The owner re-projects the durable WakeDemand; the
    /// scheduler itself stays free of the App ledger types.
    public typealias DemandChanged = @Sendable () async -> Void

    public let botId: String
    /// Upper bound one run may occupy before its lease/result is considered
    /// unknown. The cloud client uses it to decide whether a lease is long
    /// enough to start a run (set from `runTimeoutMs + cancelGraceMs`).
    public let cloudRunBudgetMs: Int64
    public let machine: RoutineMachine
    public let inbox: WakeInbox
    public let sink: any RoutineResultSink
    public let proactive: (any ProactiveConsidering)?
    public let notifications: (any RoutineNotificationScheduling)?

    private let runner: Runner
    private let cancelRunner: CancelRunner?
    private let approvalCanceller: ApprovalCanceller?
    private let available: Availability
    private let busy: Availability
    private let settingsProvider: @Sendable () -> ProactiveSettings
    private let nowProvider: @Sendable () -> Int64
    private let sleeper: Sleeper
    private let tickIntervalMs: Int64
    private let runTimeoutMs: Int64
    private let cancelGraceMs: Int64
    private let leaseOwner: String
    private let onDemandChanged: DemandChanged?
    private var timerTask: Task<Void, Never>?
    /// Coalesced one-time restore before any tick may admit/consider work.
    private var prepareTask: Task<Void, Never>?
    private var prepared = false
    private var stopped = false
    private var ticking = false
    private var active: Set<String> = []
    private var scheduledNotifications: [String: RoutineScheduledNotification] = [:]
    /// True after at least one full notification reconciliation has queried the
    /// OS pending queue. Periodic 5s ticks skip redundant queries when no
    /// routines exist or nothing changed since the last audit window.
    private var notificationsBootReconciled = false
    private var lastNotificationAuditAt: Int64?
    /// Periodic audit interval for detecting out-of-band OS notification purges
    /// when scheduled routines have not changed. Explicit `syncNotifications()`,
    /// `recover()`, `applySettingsChange()`, and any diff between `desired` and
    /// `scheduledNotifications` reconcile immediately.
    private static let notificationAuditIntervalMs: Int64 = 60_000
    /// Decisions that arrived before the run finished persisting
    /// `waiting-approval`. The park path applies these immediately.
    private var earlyApprovalDecisions: [String: (allowed: Bool, expired: Bool, cancelled: Bool)] = [:]

    /// iOS keeps at most 64 pending notifications per application. Leave four
    /// slots for system/other-Bot notifications and keep the earliest 60
    /// routine due times.
    public static let maxScheduledNotifications = 60

    public init(botId: String, machine: RoutineMachine, inbox: WakeInbox,
                sink: any RoutineResultSink, proactive: (any ProactiveConsidering)? = nil,
                notifications: (any RoutineNotificationScheduling)? = nil,
                runner: @escaping Runner, cancelRunner: CancelRunner? = nil,
                approvalCanceller: ApprovalCanceller? = nil,
                available: @escaping Availability,
                busy: @escaping Availability = { _ in false },
                settings: @escaping @Sendable () -> ProactiveSettings = { ProactiveSettings() },
                now: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
                sleep: @escaping Sleeper = { milliseconds in
                    guard milliseconds > 0 else { return }
                    try? await Task.sleep(nanoseconds: UInt64(milliseconds) * 1_000_000)
                },
                tickIntervalMs: Int64 = 5_000, runTimeoutMs: Int64 = 600_000,
                cancelGraceMs: Int64 = 5_000, leaseOwner: String = "local",
                onDemandChanged: DemandChanged? = nil) {
        self.botId = botId
        self.cloudRunBudgetMs = max(1, runTimeoutMs) + max(0, cancelGraceMs)
        self.machine = machine
        self.inbox = inbox
        self.sink = sink
        self.proactive = proactive
        self.notifications = notifications
        self.runner = runner
        self.cancelRunner = cancelRunner
        self.approvalCanceller = approvalCanceller
        self.available = available
        self.busy = busy
        self.settingsProvider = settings
        self.nowProvider = now
        self.sleeper = sleep
        self.tickIntervalMs = max(1_000, tickIntervalMs)
        self.runTimeoutMs = max(1, runTimeoutMs)
        self.cancelGraceMs = max(0, cancelGraceMs)
        self.leaseOwner = leaseOwner
        self.onDemandChanged = onDemandChanged
    }

    /// Re-projects the Bot's earliest routine due time after a state change.
    /// The closure is the App's WakeDemand adapter; nil keeps the scheduler
    /// byte-for-byte as before (unit tests and the eval harness).
    private func notifyDemandChanged() async {
        await onDemandChanged?()
    }

    public func start() {
        guard timerTask == nil else { return }
        stopped = false
        let sleeper = self.sleeper
        let interval = tickIntervalMs
        timerTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.restoreAndTick()
                await sleeper(interval)
            }
        }
    }

    public func stop() {
        stopped = true
        timerTask?.cancel()
        timerTask = nil
    }

    public func queuedRoutines(now: Int64? = nil) async throws -> [Routine] {
        let at = now ?? nowProvider()
        return try await machine.list(botId: botId).filter {
            $0.enabled && $0.runState?.status != .needsReconciliation &&
            $0.runState?.status != .waitingApproval &&
            ($0.nextRunAt ?? Int64.max) <= at
        }.sorted { ($0.nextRunAt ?? 0, $0.createdAt, $0.id) < ($1.nextRunAt ?? 0, $1.createdAt, $1.id) }
    }

    private func restoreAndTick() async {
        await ensurePrepared()
        try? await tick()
    }

    /// Startup restore is a prerequisite for considering a delivery, not a
    /// best-effort background side effect. Coalesce concurrent callers and let
    /// every tick wait for the same preparation task.
    private func ensurePrepared() async {
        if prepared { return }
        if let prepareTask {
            await prepareTask.value
            return
        }
        let task = Task { [weak self] in
            guard let self else { return }
            if let proactive = await self.proactiveValue {
                _ = await proactive.restoreAccounting()
            }
            _ = try? await self.recover()
            await self.markPrepared()
        }
        prepareTask = task
        await task.value
        prepareTask = nil
    }

    private var proactiveValue: (any ProactiveConsidering)? { proactive }

    private func markPrepared() { prepared = true }

    @discardableResult
    public func recover() async throws -> [RoutineRecoveryAction] {
        if let proactive {
            _ = await proactive.restoreAccounting()
        }
        let now = nowProvider()
        let actions = try await machine.recover(botId: botId, now: now, leaseOwner: leaseOwner)
        try await inbox.recover()
        let pending = try await machine.pendingDeliveries(botId: botId, now: now, includeDelivering: true)
        for item in pending {
            await hold(item)
            if !item.proactiveHandled { await considerInterrupt(item) }
            if let latest = try await machine.delivery(item.deliveryKey, botId: botId) {
                await deliver(latest, force: true)
            }
        }
        await syncNotifications()
        await notifyDemandChanged()
        markPrepared()
        return actions
    }

    public func tick() async throws {
        await ensurePrepared()
        let now = nowProvider()
        if ticking {
            for routineId in active {
                _ = try await machine.recordSkip(botId: botId, routineId: routineId, at: now)
            }
            return
        }
        guard !stopped else { return }
        ticking = true
        defer { ticking = false }
        let routines = try await machine.list(botId: botId)
        for var routine in routines {
            if !routine.enabled || routine.runState?.status == .needsReconciliation { continue }
            if routine.runState?.status == .waitingApproval { continue }
            if routine.runState?.status == .started {
                if active.contains(routine.id) {
                    _ = try await machine.recordSkip(botId: botId, routineId: routine.id, at: now)
                }
                continue
            }
            if active.contains(routine.id) {
                _ = try await machine.recordSkip(botId: botId, routineId: routine.id, at: now)
                continue
            }
            if routine.nextRunAt == nil, let repaired = try await machine.repairNextRun(botId: botId, routineId: routine.id, now: now) {
                routine = repaired
            }
            guard let nextRunAt = routine.nextRunAt, nextRunAt <= now else { continue }
            let settings = settingsProvider().normalized()
            let hasValidUrgentReason = !RoutineDeliveryFlags.clean(routine.urgentReason).isEmpty
            let mayBypassQuiet = routine.urgent && hasValidUrgentReason
            if !mayBypassQuiet && RoutineQuietHours.contains(now, settings: settings),
               let until = RoutineQuietHours.nextEnd(now, settings: settings), until > now {
                _ = try await machine.deferForQuiet(botId: botId, routineId: routine.id, until: until, now: now)
                continue
            }
            guard await available(botId), !(await busy(botId)) else { continue }
            let startedAt = nowProvider()
            guard let claim = try await machine.begin(
                botId: botId, routineId: routine.id, startedAt: startedAt,
                scheduledFor: nextRunAt, leaseOwner: leaseOwner,
                leaseTTLMs: runTimeoutMs + cancelGraceMs + 60_000
            ) else { continue }
            if !claim.claimed { continue }
            active.insert(routine.id)
            // The due reminder must not fire while the run is starting.
            await cancelScheduledNotifications(routineId: routine.id)
            await execute(claim, startedAt: startedAt)
            active.remove(routine.id)
        }
        await syncNotifications(periodic: true)
        await notifyDemandChanged()
    }

    // MARK: - Cloud-scheduled occurrences

    /// Stable run id for one cloud occurrence. `occurrence_key` is the cloud
    /// contract's opaque idempotency key (sha256 hex); the prefix separates it
    /// from local random `run-…` ids so recovery can tell which run a crashed
    /// attempt belonged to.
    public static func cloudRunId(occurrenceKey: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_"))
        let mapped = String(occurrenceKey.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
        let suffix = String(mapped.prefix(120))
        return "cloud-\(suffix.isEmpty ? "occurrence" : suffix)"
    }

    /// Runs one occurrence the cloud scheduler reported due, through the same
    /// claim / execute / settle / hold / interrupt / notification path as a
    /// locally scheduled run. The caller (cloud schedule client) owns the
    /// cloud lease and maps the outcome to a receipt.
    ///
    /// Idempotency: the deterministic `cloudRunId(occurrenceKey:)` plus the
    /// persisted `runState`/`lastResult` are the only source of truth. A
    /// duplicate delivery of the same occurrence, a local best-effort run of
    /// the same `scheduledFor`, and a restart after a crash all resolve here
    /// without a second execution.
    public func runCloudOccurrence(routineId: String, occurrenceKey: String,
                                   scheduledFor: Int64) async -> RoutineCloudRunOutcome {
        let runId = Self.cloudRunId(occurrenceKey: occurrenceKey)
        guard let routine = try? await machine.get(botId: botId, routineId: routineId) else {
            return .skipped(reason: "routine_not_found")
        }
        guard routine.enabled else { return .skipped(reason: "disabled") }
        if let state = routine.runState {
            if state.runId == runId {
                switch state.status {
                case .started:
                    // A previous attempt for this occurrence is still marked
                    // running. Never claim a second attempt; the caller
                    // reconciles the cloud event and waits for recovery.
                    return .skipped(reason: "in_progress")
                case .waitingApproval:
                    return .waitingApproval(approvalID: state.waitingApprovalID,
                                            runId: runId, attempt: state.attempt)
                default:
                    return .alreadySettled(status: state.status, runId: runId, attempt: state.attempt)
                }
            }
            switch state.status {
            case .started:
                return .skipped(reason: "overlap")
            case .waitingApproval:
                return .skipped(reason: "waiting_approval")
            case .needsReconciliation:
                return .skipped(reason: "needs_reconciliation")
            default:
                break
            }
        }
        if let result = routine.lastResult, result.status.isTerminal,
           let lastScheduledFor = result.scheduledFor {
            if lastScheduledFor == scheduledFor {
                // A local best-effort run already covered this exact slot.
                return .alreadySettled(status: result.status, runId: result.runId, attempt: result.attempt)
            }
            if lastScheduledFor > scheduledFor {
                // A later slot already ran; this occurrence is superseded.
                return .skipped(reason: "superseded")
            }
        }
        if active.contains(routineId) { return .skipped(reason: "overlap") }
        guard !ticking else { return .notReady }
        ticking = true
        defer { ticking = false }
        let now = nowProvider()
        let settings = settingsProvider().normalized()
        let mayBypassQuiet = routine.urgent
            && !RoutineDeliveryFlags.clean(routine.urgentReason).isEmpty
        if !mayBypassQuiet && RoutineQuietHours.contains(now, settings: settings),
           let until = RoutineQuietHours.nextEnd(now, settings: settings), until > now {
            // Same policy as `tick`: defer instead of dropping. The local
            // scheduler then runs the routine once at quiet-hours end; the
            // cloud occurrence itself is reported skipped.
            if let nextRunAt = routine.nextRunAt, nextRunAt <= until {
                _ = try? await machine.deferForQuiet(botId: botId, routineId: routine.id,
                                                     until: until, now: now)
            }
            await syncNotifications()
            return .skipped(reason: "quiet")
        }
        guard await available(botId), !(await busy(botId)) else { return .notReady }
        let startedAt = nowProvider()
        // Use the scheduler's own lease owner: the periodic `recover()` pass
        // treats its own unexpired lease as a live run and must not turn an
        // in-flight cloud occurrence into `needs-reconciliation`.
        guard let claim = try? await machine.begin(
            botId: botId, routineId: routine.id, startedAt: startedAt,
            scheduledFor: scheduledFor, leaseOwner: leaseOwner,
            leaseTTLMs: runTimeoutMs + cancelGraceMs + 60_000, runId: runId) else {
            return .skipped(reason: "not_claimed")
        }
        guard claim.claimed else {
            return .skipped(reason: claim.skipReason ?? "not_claimed")
        }
        active.insert(routineId)
        // The due reminder must not fire while the run is starting.
        await cancelScheduledNotifications(routineId: routineId)
        await execute(claim, startedAt: startedAt)
        active.remove(routineId)
        await syncNotifications()
        guard let updated = try? await machine.get(botId: botId, routineId: routineId),
              let state = updated.runState, state.runId == runId else {
            return .skipped(reason: "state_missing")
        }
        switch state.status {
        case .waitingApproval:
            return .waitingApproval(approvalID: state.waitingApprovalID,
                                    runId: runId, attempt: state.attempt)
        case .started:
            return .skipped(reason: "in_progress")
        default:
            return .settled(status: state.status, runId: runId, attempt: state.attempt)
        }
    }

    /// Cancel the currently running attempt of one routine. This is the user
    /// exit from the Bot information page: it uses the same cancellation chain
    /// as a timeout but passes `reason:"user"`, so the settled delivery keeps
    /// `cancelOrigin:"user"` and is not treated as a failure notification.
    public func cancelRunning(routineId: String) async -> RoutineCancellationResult {
        guard let routine = try? await machine.get(botId: botId, routineId: routineId),
              let state = routine.runState else {
            return RoutineCancellationResult(cancelled: false, reason: "routine is not running")
        }
        if state.status == .waitingApproval {
            guard let approvalID = state.waitingApprovalID else {
                return RoutineCancellationResult(cancelled: false, reason: "waiting approval is not recorded")
            }
            guard let approvalCanceller else {
                return RoutineCancellationResult(cancelled: false, reason: "no-approval-cancel-handler")
            }
            let cancelled = await approvalCanceller(approvalID)
            return RoutineCancellationResult(
                cancelled: cancelled,
                reason: cancelled ? nil : "approval is no longer pending")
        }
        guard active.contains(routineId), state.status == .started else {
            return RoutineCancellationResult(cancelled: false, reason: "routine is not running")
        }
        guard let cancelRunner else {
            return RoutineCancellationResult(cancelled: false, reason: "no-cancel-handler")
        }
        return await cancelRunner(RoutineCancellation(
            botId: botId, routineId: routineId, runId: state.runId,
            timeoutMs: cancelGraceMs, reason: "user"))
    }

    public func waitForIdle() async {
        while ticking || !active.isEmpty { await sleeper(1) }
    }

    private func execute(_ claim: RoutineClaim, startedAt: Int64) async {
        guard let runState = claim.routine.runState else { return }
        let result = await run(claim: claim, runState: runState, startedAt: startedAt,
                               resumeApprovalID: nil, resumeSessionID: nil)
        await settle(claim: claim, runState: runState, startedAt: startedAt, result: result)
    }

    private func run(claim: RoutineClaim, runState: RoutineRunState, startedAt: Int64,
                     resumeApprovalID: String?,
                     resumeSessionID: String?) async -> RoutineExecutionResult {
        let routine = claim.routine
        do {
            let wake = try RoutineWakeBuilder.build(routine: routine, mode: .due,
                                                    firedAt: startedAt, now: startedAt)
            var text = wake.text
            if let resumeApprovalID {
                text += "\n\n[approval_resume] The user approved the pending \(resumeApprovalID) approval. "
                    + "Continue this same routine run from where it stopped; do not repeat side effects that already happened."
            }
            let request = RoutineRunRequest(
                botId: botId, routine: routine, runId: runState.runId,
                attempt: runState.attempt, startedAt: startedAt,
                timeoutMs: runTimeoutMs + cancelGraceMs + 1_000,
                wake: RoutineWake(text: text, cue: wake.cue, mode: wake.mode),
                resumeApprovalID: resumeApprovalID,
                resumeSessionID: resumeSessionID)
            return await runWithDeadline(request)
        } catch {
            return .failure("wake build failed: \(error.localizedDescription)")
        }
    }

    private func settle(claim: RoutineClaim, runState: RoutineRunState, startedAt: Int64,
                        result: RoutineExecutionResult) async {
        let routine = claim.routine
        if result.status == .waitingApproval {
            guard let approvalID = result.approvalID, let sessionID = result.sessionID else {
                await finish(claim: claim, runState: runState, startedAt: startedAt,
                             result: .failure("approval pending but no approval or session id"))
                return
            }
            _ = try? await machine.waitForApproval(
                botId: botId, routineId: routine.id, approvalID: approvalID,
                sessionID: sessionID, now: nowProvider())
            await applyEarlyApprovalIfAny(approvalId: approvalID)
            await syncNotifications()
            return
        }
        await finish(claim: claim, runState: runState, startedAt: startedAt, result: result)
    }

    private func finish(claim: RoutineClaim, runState: RoutineRunState, startedAt: Int64,
                        result: RoutineExecutionResult) async {
        let routine = claim.routine
        var status: RoutineRunStatus
        var text = result.text
        let error = result.error
        var cancelOrigin = result.cancelledBy
        if result.cancelledBy == "timeout" {
            status = result.status == .cancelled ? .timedOut : .needsReconciliation
            cancelOrigin = "timeout"
        } else {
            switch result.status {
            case .succeeded:
                status = .succeeded
            case .failed:
                status = .failed
            case .cancelled:
                status = .cancelled
                cancelOrigin = cancelOrigin ?? "user"
            case .waitingApproval:
                status = .failed
                cancelOrigin = "approval_pending"
            }
        }
        let reply = status == .succeeded ? RoutineWakeBuilder.normalizeReply(text) : RoutineReply(text: text, quiet: false)
        text = reply.text
        let quiet = status == .succeeded && (result.quiet || reply.quiet)
        if status == .timedOut || status == .needsReconciliation { text = "" }
        guard let finished = try? await machine.finish(
            botId: botId, routineId: routine.id, status: status, text: text, error: error,
            startedAt: startedAt, finishedAt: nowProvider(), attempt: runState.attempt,
            runId: runState.runId, reconcileRequired: status == .needsReconciliation,
            quiet: quiet, cancelOrigin: cancelOrigin
        ), !finished.ignored, let delivery = finished.delivery else { return }
        await publish(delivery)
    }

    private func publish(_ delivery: RoutineDelivery) async {
        await hold(delivery)
        await considerInterrupt(delivery)
        if let latest = try? await machine.delivery(delivery.deliveryKey, botId: botId) {
            await deliver(latest)
        }
        await syncNotifications()
    }

    // MARK: - Durable approval suspension / resume

    /// One terminal decision for a routine that parked on the approval. If the
    /// run has not persisted `waiting-approval` yet (the decision won the race),
    /// the decision is kept until the park path runs.
    public func approvalResolved(approvalId: String, sessionId: String, allowed: Bool,
                                 expired: Bool = false, cancelled: Bool = false) async {
        let routines = (try? await machine.list(botId: botId)) ?? []
        if let routine = routines.first(where: { $0.runState?.waitingApprovalID == approvalId }) {
            if allowed {
                await resumeWaiting(routine: routine, approvalID: approvalId)
            } else {
                await denyWaiting(routine: routine, approvalID: approvalId,
                                  expired: expired, cancelled: cancelled)
            }
            await notifyDemandChanged()
            return
        }
        earlyApprovalDecisions[approvalId] = (allowed, expired, cancelled)
        await notifyDemandChanged()
    }

    /// Every routine currently parked on a durable approval. The App unit uses
    /// this once at startup to reconcile restored waiting states with the
    /// approval coordinator.
    public func waitingApprovalEntries() async -> [(approvalID: String, sessionID: String, routineID: String)] {
        let routines = (try? await machine.list(botId: botId)) ?? []
        return routines.compactMap { routine in
            guard let state = routine.runState, state.status == .waitingApproval,
                  let approvalID = state.waitingApprovalID,
                  let sessionID = state.waitingSessionID else { return nil }
            return (approvalID, sessionID, routine.id)
        }
    }

    private func applyEarlyApprovalIfAny(approvalId: String) async {
        guard let decision = earlyApprovalDecisions.removeValue(forKey: approvalId) else { return }
        let routines = (try? await machine.list(botId: botId)) ?? []
        guard let routine = routines.first(where: { $0.runState?.waitingApprovalID == approvalId })
        else { return }
        if decision.allowed {
            await resumeWaiting(routine: routine, approvalID: approvalId)
        } else {
            await denyWaiting(routine: routine, approvalID: approvalId,
                              expired: decision.expired, cancelled: decision.cancelled)
        }
    }

    private func resumeWaiting(routine: Routine, approvalID: String) async {
        guard let state = routine.runState,
              let claim = try? await machine.resumeWaitingApproval(
                botId: botId, routineId: routine.id, approvalID: approvalID,
                now: nowProvider(), leaseOwner: leaseOwner,
                leaseTTLMs: runTimeoutMs + cancelGraceMs + 60_000),
              claim.claimed, let resumedState = claim.routine.runState else { return }
        let ownsActive = !active.contains(routine.id)
        if ownsActive { active.insert(routine.id) }
        defer { if ownsActive { active.remove(routine.id) } }
        let result = await run(claim: claim, runState: resumedState,
                               startedAt: state.startedAt,
                               resumeApprovalID: approvalID,
                               resumeSessionID: state.waitingSessionID)
        await settle(claim: claim, runState: resumedState,
                     startedAt: state.startedAt, result: result)
    }

    private func denyWaiting(routine: Routine, approvalID: String,
                             expired: Bool, cancelled: Bool) async {
        guard let state = routine.runState,
              state.waitingApprovalID == approvalID else { return }
        if cancelled {
            // The explicit stop path already records the terminal cancelled
            // state; keep its delivery text deterministic and do not wake.
            guard let finished = try? await machine.finish(
                botId: botId, routineId: routine.id, status: .cancelled,
                text: "", error: "approval_cancelled",
                startedAt: state.startedAt, finishedAt: nowProvider(),
                attempt: state.attempt, runId: state.runId, cancelOrigin: "user"),
                !finished.ignored, let delivery = finished.delivery else { return }
            await publish(delivery)
            return
        }
        let error = expired ? "approval_expired" : "approval_denied"
        guard let finished = try? await machine.finish(
            botId: botId, routineId: routine.id, status: .failed,
            text: "", error: error,
            startedAt: state.startedAt, finishedAt: nowProvider(),
            attempt: state.attempt, runId: state.runId),
            !finished.ignored, let delivery = finished.delivery else { return }
        await publish(delivery)
    }

    // MARK: - Local notifications and presence

    /// Reconciles the system's pending routine-due notifications with the
    /// current durable routines and the user's DND/quiet-hours authorization.
    /// Safe to call from a tick, after startup recovery, or immediately after
    /// the settings page writes a new value.
    public func syncNotifications() async {
        await syncNotifications(periodic: false)
    }

    /// - Parameter periodic: `true` from the 5s tick, which may skip a redundant
    ///   OS query when nothing changed inside the audit window.
    private func syncNotifications(periodic: Bool) async {
        guard let notifications else { return }
        let now = nowProvider()
        let settings = settingsProvider().normalized()
        let routines = (try? await machine.list(botId: botId)) ?? []
        var desired: [RoutineScheduledNotification] = []
        if !settings.dnd {
            for routine in routines where routine.enabled {
                guard let nextRunAt = routine.nextRunAt else { continue }
                let mayBypassQuiet = routine.urgent
                    && !RoutineDeliveryFlags.clean(routine.urgentReason).isEmpty
                var fireAt = nextRunAt
                if !mayBypassQuiet,
                   RoutineQuietHours.contains(nextRunAt, settings: settings),
                   let until = RoutineQuietHours.nextEnd(nextRunAt, settings: settings) {
                    fireAt = max(nextRunAt, until)
                }
                guard fireAt > now else { continue }
                desired.append(RoutineScheduledNotification(
                    botId: botId, routineId: routine.id,
                    routineTitle: routine.title, fireAt: fireAt))
            }
        }
        desired.sort { ($0.fireAt, $0.identifier) < ($1.fireAt, $1.identifier) }
        desired = Array(desired.prefix(Self.maxScheduledNotifications))
        let desiredIDs = Set(desired.map(\.identifier))

        if periodic && notificationsBootReconciled {
            if desired.isEmpty && scheduledNotifications.isEmpty {
                return
            }
            if desired.count == scheduledNotifications.count
                && desired.allSatisfy({ scheduledNotifications[$0.identifier] == $0 }),
               let lastAudit = lastNotificationAuditAt,
               now >= lastAudit,
               (now - lastAudit) < Self.notificationAuditIntervalMs {
                return
            }
        }

        let prefix = "routine-due:\(botId):"
        let pending = Set(await notifications.pendingIdentifiers(prefix: prefix))
        notificationsBootReconciled = true
        lastNotificationAuditAt = now
        let existingSignatures = scheduledNotifications
        let stale = pending.subtracting(desiredIDs).union(
            scheduledNotifications.keys.filter { !desiredIDs.contains($0) })
        if !stale.isEmpty {
            await notifications.cancel(identifiers: Array(stale).sorted())
            for identifier in stale { scheduledNotifications.removeValue(forKey: identifier) }
        }

        for notification in desired {
            if scheduledNotifications[notification.identifier] == notification { continue }
            do {
                try await notifications.schedule(notification)
                scheduledNotifications[notification.identifier] = notification
            } catch {
                scheduledNotifications.removeValue(forKey: notification.identifier)
            }
        }
        // A system purge (reboot, user clearing notifications, foreground
        // permission changes) leaves our signature but no pending request.
        // Re-register on the next reconciliation.
        for identifier in desiredIDs where !pending.contains(identifier)
            && existingSignatures[identifier] != nil {
            guard let notification = desired.first(where: { $0.identifier == identifier }) else { continue }
            do { try await notifications.schedule(notification) }
            catch { scheduledNotifications.removeValue(forKey: identifier) }
        }
        scheduledNotifications = scheduledNotifications.filter { desiredIDs.contains($0.key) }
    }

    public func scheduledNotificationsSnapshot() -> [RoutineScheduledNotification] {
        scheduledNotifications.values.sorted { ($0.fireAt, $0.identifier) < ($1.fireAt, $1.identifier) }
    }

    public func presenceSnapshot(appActive: Bool, keepingAlive: Bool) async -> RoutinePresence {
        let routines = (try? await machine.list(botId: botId)) ?? []
        let level = RoutinePresencePolicy.level(
            appActive: appActive, keepingAlive: keepingAlive,
            scheduledNotificationCount: scheduledNotifications.count)
        return RoutinePresence(level: level,
                               deferred: RoutinePresencePolicy.deferred(routines),
                               scheduledNotificationCount: scheduledNotifications.count,
                               nextNotificationAt: scheduledNotifications.values
                                   .map(\.fireAt).min())
    }

    /// Applies a settings edit immediately: quiet-hour deferrals and pending
    /// notifications are recomputed, then a tick runs any routine that just
    /// became eligible. The tick is detached so a long routine cannot block the
    /// settings sheet; the notification/deferral change itself is synchronous
    /// with the save.
    public func applySettingsChange() async {
        await syncNotifications()
        await notifyDemandChanged()
        Task { try? await self.tick() }
    }

    private func cancelScheduledNotifications(routineId: String) async {
        guard let notifications else { return }
        let prefix = "routine-due:\(botId):\(routineId):"
        var identifiers = Set(await notifications.pendingIdentifiers(prefix: prefix))
        identifiers.formUnion(scheduledNotifications.keys.filter { $0.hasPrefix(prefix) })
        guard !identifiers.isEmpty else { return }
        await notifications.cancel(identifiers: Array(identifiers).sorted())
        for identifier in identifiers { scheduledNotifications.removeValue(forKey: identifier) }
    }

    private func runWithDeadline(_ request: RoutineRunRequest) async -> RoutineExecutionResult {
        let task = Task { await runner(request) }
        if await settles(task, within: runTimeoutMs) {
            return await task.value
        }
        task.cancel()
        let cancellation = RoutineCancellation(botId: botId, routineId: request.routine.id,
                                               runId: request.runId, timeoutMs: cancelGraceMs)
        let cancelOutcome: RoutineCancellationResult
        if let cancelRunner {
            cancelOutcome = await cancelRunner(cancellation)
        } else {
            cancelOutcome = RoutineCancellationResult(cancelled: false, reason: "no-cancel-handler")
        }
        let settled = await settles(task, within: cancelGraceMs)
        let baseError = "routine run timed out after \(runTimeoutMs)ms"
        if settled && cancelOutcome.cancelled && !cancelOutcome.reconciliationRequired {
            return RoutineExecutionResult(status: .cancelled, error: baseError, cancelledBy: "timeout")
        }
        return RoutineExecutionResult(status: .failed,
                                      error: "\(baseError); cancellation was not confirmed\(cancelOutcome.reason.map { " (\($0))" } ?? "")",
                                      cancelledBy: "timeout")
    }

    /// The losing side of the deadline race. The timeout is a GCD timer rather
    /// than a `Task { await sleep(...) }`: Xcode 26.2's Swift runtime aborts
    /// ("freed pointer was not the last allocation" in `swift_task_dealloc`)
    /// when that short-lived task releases its async context, including inside
    /// a task group and after a normal, uncancelled return.
    private final class DeadlineGate: @unchecked Sendable {
        private let lock = NSLock()
        private var continuation: CheckedContinuation<Bool, Never>?
        private var timer: DispatchWorkItem?

        init(_ continuation: CheckedContinuation<Bool, Never>) {
            self.continuation = continuation
        }

        func install(_ item: DispatchWorkItem) {
            lock.lock()
            guard continuation != nil else {
                lock.unlock()
                item.cancel()
                return
            }
            timer = item
            lock.unlock()
        }

        func resume(_ value: Bool) {
            lock.lock()
            let next = continuation
            continuation = nil
            let pendingTimer = timer
            timer = nil
            lock.unlock()
            pendingTimer?.cancel()
            next?.resume(returning: value)
        }
    }

    /// Races the run's completion against a wall-clock deadline. The completion
    /// waiter stays unstructured so a timed-out (still running) runner does not
    /// hold the deadline call open; the deadline itself is a GCD timer.
    private func settles(_ task: Task<RoutineExecutionResult, Never>, within milliseconds: Int64) async -> Bool {
        if milliseconds <= 0 { return false }
        return await withCheckedContinuation { continuation in
            let gate = DeadlineGate(continuation)
            Task { _ = await task.value; gate.resume(true) }
            let timer = DispatchWorkItem { gate.resume(false) }
            gate.install(timer)
            DispatchQueue.global(qos: .userInitiated).asyncAfter(
                deadline: .now() + .milliseconds(Int(milliseconds)), execute: timer)
        }
    }

    private func hold(_ original: RoutineDelivery) async {
        guard original.resultStatus == .succeeded, !original.quiet else { return }
        let text = original.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        let key = original.deliveryKey
        do {
            let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "._-"))
            let safe = String(original.routineId.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" }).prefix(80)
            let item = try WakeInboxItem(
                id: "routine-result-\(safe)-\(original.attempt)", kind: "routine-result",
                title: original.routineTitle, text: String(text.prefix(1200)),
                requestId: RoutineDelivery.key(routineId: original.routineId, attempt: original.attempt),
                createdAt: original.finishedAt, ranAt: original.startedAt,
                routineId: original.routineId, attempt: original.attempt,
                runId: original.runId, deliveryKey: original.deliveryKey
            )
            _ = try await inbox.enqueue(item)
            _ = try await machine.markHeld(key, botId: botId, delivered: true, now: nowProvider())
        } catch {
            _ = try? await machine.markHeld(key, botId: botId, delivered: false,
                                            error: error.localizedDescription, now: nowProvider())
        }
    }

    private func considerInterrupt(_ original: RoutineDelivery) async {
        guard original.delivery == .interrupt, let proactive else { return }
        let successful = original.resultStatus == .succeeded && !original.quiet &&
            !original.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let userCancelled = original.resultStatus == .cancelled && (original.cancelOrigin ?? "user") == "user"
        let failed = [.failed, .timedOut, .cancelled].contains(original.resultStatus) && !userCancelled
        guard successful || failed else { return }
        let body: String
        if successful {
            body = RoutineScheduleMath.summarize(original.text)
        } else {
            body = "例行任务「\(original.routineTitle)」执行失败：\(RoutineScheduleMath.summarize(original.error ?? "未知错误", max: 80))"
        }
        let rowId = RoutineDelivery.rowId(routineId: original.routineId, attempt: original.attempt)
        let key = "routine-result:\(original.routineId):\(original.runId):\(original.attempt)"
        let candidate = ProactiveCandidate(
            id: key, kind: .routineResult, botId: botId, dedupeKey: key,
            trigger: "routine.run_finished", createdAt: original.finishedAt,
            title: original.routineTitle, body: body, status: original.resultStatus.rawValue,
            routineId: original.routineId, runId: original.runId, attempt: original.attempt,
            delivery: .interrupt, quiet: false, resultExcerpt: String(original.text.prefix(300)),
            deliveryKey: original.deliveryKey, rowId: rowId
        )
        let decision = await proactive.consider(candidate)
        let notified = decision.mode == .on ? (decision.decision == .did ? "sent" : "skipped") : nil
        _ = try? await machine.markNotification(original.deliveryKey, botId: botId, notified: notified,
                                                reason: decision.reason, mode: decision.mode.rawValue,
                                                now: nowProvider())
    }

    private func deliver(_ original: RoutineDelivery, force: Bool = false) async {
        let now = nowProvider()
        do {
            let claim = try await machine.claimDelivery(original.deliveryKey, botId: botId,
                                                        leaseOwner: leaseOwner, now: now, force: force)
            guard claim.state == .claimed, let delivery = claim.delivery else { return }
            do {
                _ = try await sink.deliver(RoutineAutomation(delivery: delivery))
                _ = try await machine.completeDelivery(delivery.deliveryKey, botId: botId, now: nowProvider())
            } catch {
                _ = try await machine.failDelivery(delivery.deliveryKey, botId: botId,
                                                   error: error.localizedDescription, now: nowProvider())
            }
        } catch {
            return
        }
    }
}
