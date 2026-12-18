// SPDX-License-Identifier: MIT

import Foundation
import PhoneDSH
import PhoneDSHAgentCore
import PhoneDSHBot

/// The production prompt-only resume seam for a card answer that was committed
/// before a kill/rebind but whose prompt never reached the Worker.
extension BotDSHRemoteRuntime: BotCardAnswerPromptResuming {
    public func resumeCardAnswerPrompt(text: String, nonce: String) async throws {
        try await resumePendingPrompt(
            text, requestId: BotTurnOrigin.cardAnswerRequestId(nonce: nonce))
    }
}
#if canImport(UIKit)
import UIKit
#endif
#if canImport(UserNotifications)
import UserNotifications
#endif

#if canImport(UIKit)
/// Lock-protected mirror of `UIApplication.shared.applicationState == .active`.
/// Background actors (such as `BotMemoryMaintenanceController`) read this
/// without calling `DispatchQueue.main.sync`, preventing priority inversion
/// or main-thread stalls while `@MainActor` is busy during launch or layout.
final class BotAppActiveStateTracker: @unchecked Sendable {
    static let shared = BotAppActiveStateTracker()

    private let lock = NSLock()
    private var active = true
    private var installed = false

    @MainActor
    func installIfNeeded() {
        lock.lock()
        let alreadyInstalled = installed
        installed = true
        active = UIApplication.shared.applicationState == .active
        lock.unlock()
        guard !alreadyInstalled else { return }
        let center = NotificationCenter.default
        center.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil, queue: .main
        ) { [weak self] _ in
            self?.setActive(true)
        }
        center.addObserver(
            forName: UIApplication.willResignActiveNotification,
            object: nil, queue: .main
        ) { [weak self] _ in
            self?.setActive(false)
        }
        center.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil, queue: .main
        ) { [weak self] _ in
            self?.setActive(false)
        }
    }

    var isActive: Bool {
        lock.lock()
        defer { lock.unlock() }
        return active
    }

    private func setActive(_ value: Bool) {
        lock.lock()
        active = value
        lock.unlock()
    }
}
#endif

#if canImport(UserNotifications)
enum BotNotificationXPCError: Error, Sendable {
    case timedOut
}

/// Thread-safe one-shot wrapper around a non-throwing `CheckedContinuation`,
/// used to bound `UNUserNotificationCenter` XPC calls without leaking or
/// double-resuming when `usernotificationsd` stalls on a fresh install.
private final class BotOnceContinuation<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, Never>?

    init(_ continuation: CheckedContinuation<T, Never>) {
        self.continuation = continuation
    }

    func resume(returning value: T) {
        lock.lock()
        let cont = continuation
        continuation = nil
        lock.unlock()
        cont?.resume(returning: value)
    }
}

private final class BotOnceThrowingContinuation<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, Error>?

    init(_ continuation: CheckedContinuation<T, Error>) {
        self.continuation = continuation
    }

    func resume(returning value: T) {
        lock.lock()
        let cont = continuation
        continuation = nil
        lock.unlock()
        cont?.resume(returning: value)
    }

    func resume(throwing error: Error) {
        lock.lock()
        let cont = continuation
        continuation = nil
        lock.unlock()
        cont?.resume(throwing: error)
    }
}

/// Runs an off-main `UNUserNotificationCenter` query with a hard wall-clock
/// bound so an XPC stall during cold boot cannot block `unit.scheduler-recover`.
enum BotNotificationXPC {
    static let pendingTimeoutNs: UInt64 = 1_500_000_000
    static let scheduleTimeoutNs: UInt64 = 2_000_000_000

    static func runBounded<T: Sendable>(
        timeoutNs: UInt64,
        fallback: T,
        operation: @escaping @Sendable () async -> T
    ) async -> T {
        await withCheckedContinuation { continuation in
            let once = BotOnceContinuation(continuation)
            let timer = Task.detached(priority: .utility) {
                try? await Task.sleep(nanoseconds: timeoutNs)
                once.resume(returning: fallback)
            }
            Task.detached(priority: .utility) {
                let value = await operation()
                timer.cancel()
                once.resume(returning: value)
            }
        }
    }

    static func runBoundedThrowing<T: Sendable>(
        timeoutNs: UInt64,
        operation: @escaping @Sendable () async throws -> T
    ) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            let once = BotOnceThrowingContinuation(continuation)
            let timer = Task.detached(priority: .utility) {
                try? await Task.sleep(nanoseconds: timeoutNs)
                once.resume(throwing: BotNotificationXPCError.timedOut)
            }
            Task.detached(priority: .utility) {
                do {
                    let value = try await operation()
                    timer.cancel()
                    once.resume(returning: value)
                } catch {
                    timer.cancel()
                    once.resume(throwing: error)
                }
            }
        }
    }
}

/// Lazy off-main wrapper around `UNUserNotificationProactiveDelivery` so
/// `BotRuntimeUnit.make` never invokes `UNUserNotificationCenter.current()`
/// synchronously on `@MainActor`.
final class LazyProactiveNotificationDelivery: ProactiveDelivering, @unchecked Sendable {
    func deliver(_ notification: ProactiveNotification) async throws -> ProactiveDeliveryResult {
        try await Task.detached(priority: .utility) {
            try await UNUserNotificationProactiveDelivery().deliver(notification)
        }.value
    }
}

/// Lazy off-main, timeout-bounded wrapper around `UNUserNotificationRoutineScheduling`.
/// Keeps startup `unit.scheduler-recover` immune to 10s+ `usernotificationsd`
/// XPC stalls while preserving full scheduling and next-tick stale cleanup.
final class ResilientRoutineNotificationScheduling: RoutineNotificationScheduling, @unchecked Sendable {
    func schedule(_ notification: RoutineScheduledNotification) async throws {
        try await BotNotificationXPC.runBoundedThrowing(timeoutNs: BotNotificationXPC.scheduleTimeoutNs) {
            try await UNUserNotificationRoutineScheduling().schedule(notification)
        }
    }

    func pendingIdentifiers(prefix: String) async -> [String] {
        await BotNotificationXPC.runBounded(timeoutNs: BotNotificationXPC.pendingTimeoutNs, fallback: []) {
            await UNUserNotificationRoutineScheduling().pendingIdentifiers(prefix: prefix)
        }
    }

    func cancel(identifiers: [String]) async {
        guard !identifiers.isEmpty else { return }
        await Task.detached(priority: .utility) {
            await UNUserNotificationRoutineScheduling().cancel(identifiers: identifiers)
        }.value
    }
}

/// Lazy off-main, timeout-bounded wrapper around `UNUserNotificationApprovalScheduling`.
final class ResilientApprovalNotificationScheduling: BotApprovalNotificationScheduling,
    BotApprovalNotificationAuthorizing, @unchecked Sendable {
    func schedule(_ notification: BotApprovalScheduledNotification) async throws {
        try await BotNotificationXPC.runBoundedThrowing(timeoutNs: BotNotificationXPC.scheduleTimeoutNs) {
            try await UNUserNotificationApprovalScheduling().schedule(notification)
        }
    }

    func pendingIdentifiers(prefix: String) async -> [String] {
        await BotNotificationXPC.runBounded(timeoutNs: BotNotificationXPC.pendingTimeoutNs, fallback: []) {
            await UNUserNotificationApprovalScheduling().pendingIdentifiers(prefix: prefix)
        }
    }

    func cancel(identifiers: [String]) async {
        guard !identifiers.isEmpty else { return }
        await Task.detached(priority: .utility) {
            await UNUserNotificationApprovalScheduling().cancel(identifiers: identifiers)
        }.value
    }

    func authorizationState() async -> BotNotificationAuthorizationState {
        await Task.detached(priority: .utility) {
            await UNUserNotificationApprovalScheduling().authorizationState()
        }.value
    }

    func requestAuthorization() async {
        await Task.detached(priority: .utility) {
            await UNUserNotificationApprovalScheduling().requestAuthorization()
        }.value
    }
}
#endif

/// One Bot's runtime half. The App shares exactly one `BotMCPRuntime`, one
/// `BotMCPHTTPServer` and one effect outbox; every Bot gets its own DSH remote
/// (subscription for live frames), routine scheduler, wake inbox, planner and
/// row/info service. Units are created on demand and torn down by the delete
/// cascade.
/// Counts in-flight routine runs for one Bot. Routine turns are hidden and do
/// not publish live chat frames, but they still keep the process alive and
/// must show as running in the roster model.
actor BotRoutineActivityFlag {
    private var count = 0

    func begin() { count += 1 }
    func end() { count = max(0, count - 1) }
    func isRunning() -> Bool { count > 0 }
}

/// One lifecycle attempt of a ``BotRuntimeUnit`` startup.
///
/// ``BotRuntimeUnit/beginStart()`` mints a lease synchronously and advances the
/// unit's generation, so every older attempt is invalid before it can run its
/// next awaited step. ``BotRuntimeUnit/detach()`` advances the same generation.
/// The lease carries no resources; it is only the identity a start re-checks
/// after each suspension together with the composition's outer bind.
struct BotUnitStartLease: Equatable, Sendable {
    fileprivate let generation: UInt64
}

@MainActor
final class BotRuntimeUnit {
    let botID: String
    let environment: BotProductionEnvironment
    let remote: BotDSHRemoteRuntime
    let scheduler: RoutineScheduler
    let wakeInbox: WakeInbox
    let planner: BotRemoteActionPlanner
    let routineOutbox: BotRoutineOutbox
    let rows: BotProductionRowService
    let info: BotProductionInfoService
    let maintenance: BotMemoryMaintenanceController
    let proactive: ProactiveEngine
    let deviceResults: DeviceTaskResultOutbox
    private let routineActivity: BotRoutineActivityFlag
    private let nowProvider: @Sendable () -> Int64
    private let canRunOnboarding: @Sendable () -> Bool

    private(set) var started = false
    /// Monotonic unit-local lifecycle fence. `beginStart` and `detach` advance
    /// it synchronously, before their first suspension, so a start suspended in
    /// one of its awaited steps can never resume to restart the scheduler,
    /// subscribe the live observer or publish `started` after a newer
    /// lifecycle took over.
    private var lifecycleGeneration: UInt64 = 0
    private var liveSubscription: BotLiveFrameSubscription?
    private var liveFish: BotLiveFishProjection
    private var liveRunning = false
    private var liveGeneration = 0
    private var completionSubscription: BotLiveFrameSubscription?
    private let displayName: String
    private let botNameProvider: (@Sendable () async -> String?)?

    private init(botID: String, environment: BotProductionEnvironment,
                 remote: BotDSHRemoteRuntime, scheduler: RoutineScheduler,
                 wakeInbox: WakeInbox, planner: BotRemoteActionPlanner,
                 routineOutbox: BotRoutineOutbox, rows: BotProductionRowService,
                 info: BotProductionInfoService,
                 maintenance: BotMemoryMaintenanceController,
                 proactive: ProactiveEngine,
                 deviceResults: DeviceTaskResultOutbox,
                 routineActivity: BotRoutineActivityFlag,
                 displayName: String,
                 botNameProvider: (@Sendable () async -> String?)?,
                 nowProvider: @escaping @Sendable () -> Int64,
                 canRunOnboarding: @escaping @Sendable () -> Bool = { true }) {
        self.displayName = displayName
        self.botNameProvider = botNameProvider
        self.botID = botID
        self.environment = environment
        self.remote = remote
        self.scheduler = scheduler
        self.wakeInbox = wakeInbox
        self.planner = planner
        self.routineOutbox = routineOutbox
        self.rows = rows
        self.info = info
        self.maintenance = maintenance
        self.proactive = proactive
        self.deviceResults = deviceResults
        self.routineActivity = routineActivity
        self.nowProvider = nowProvider
        self.canRunOnboarding = canRunOnboarding
        self.liveFish = BotLiveFishProjection(botID: botID)
    }

    static func make(runtime: BotMCPRuntime, handler: BotMCPHandler,
                     store: SQLiteDomainStore, botID: String,
                     displayName: String,
                     botNameProvider: (@Sendable () async -> String?)? = nil,
                     recordService: BotRecordService? = nil,
                     isMainBot: @escaping @Sendable () -> Bool = { true },
                     workspaceRoot: URL = BotProductionPaths.workspaceRoot(),
                     now: (@Sendable () -> Int64)? = nil,
                     sleep: RoutineScheduler.Sleeper? = nil,
                     feedback: BotFeedbackCenter? = nil,
                     provenance: BotProvenanceService? = nil,
                     wakeDemandSink: (any BotWakeDemanding)? = nil,
                     canRunOnboarding: @escaping @Sendable () -> Bool = { true }) async throws -> BotRuntimeUnit {
        let memory = await runtime.memory(for: botID)
        let machine = await runtime.routineMachine
        let grants = await runtime.grants
        let environment = BotProductionEnvironment(
            domain: store, botID: botID, sessionID: botID,
            routineMachine: machine, memory: memory, grants: grants,
            workspaceRoot: workspaceRoot,
            fallbackName: displayName)
        let inbox = WakeInbox(store: SQLiteWakeInboxStore(domainStore: store, botId: botID))
        let botData = BotSessionRegistry.botDataDirectory
        let remote = try await BotDSHRemoteRuntime(
            transport: UnstartedBotTransport(), runtime: runtime,
            botId: botID, wakeInbox: inbox,
            botDataDirectory: botData,
            onSessionRegistered: { sessionID in
                Task { @MainActor in BotSessionRegistry.shared.register(sessionID) }
            })
        await runtime.installUserContentRecordProvider { sessionID in
            await remote.userContentRecordRef(sessionId: sessionID)
        }
        let planner = BotRemoteActionPlanner(
            remote: remote, runtime: runtime, handler: handler,
            store: store, botID: botID, wakeInbox: inbox)
        let routineOutbox = BotRoutineOutbox(store: store, machine: machine, botID: botID)
        let resolvedNow = now ?? { Int64(Date().timeIntervalSince1970 * 1000) }
        let rows = BotProductionRowService(
            environment: environment, remote: remote,
            cardAnswerPromptResumer: remote)
        let routineActivity = BotRoutineActivityFlag()
        let settingsStore = ProactiveSettingsStore.shared
        let proactive = ProactiveEngine(
            settings: { settingsStore.settings() },
            now: resolvedNow,
            deliverer: BotRuntimeUnit.proactiveDelivery(),
            eventLog: store,
            feedback: feedback,
            deliveryKinds: [.taskDone, .routineResult])
        let notificationScheduling = BotRuntimeUnit.notificationScheduling()
        // PLAN §2.9 I2: every scheduler state change that can move the earliest
        // routine due time re-projects one durable WakeDemand for this Bot.
        // The sink is the App's ledger adapter; nil keeps the eval harness and
        // unit tests unchanged.
        let demandCache = BotWakeDemandCache()
        let demandProjection: RoutineScheduler.DemandChanged? = wakeDemandSink.map { sink in
            { [botID, machine] in
                let routines = (try? await machine.list(botId: botID)) ?? []
                if let demand = RoutineDemandProjection.demand(botID: botID, routines: routines) {
                    if demandCache.shouldUpsert(dueAtMs: demand.dueAtMs) {
                        await sink.upsert(demand)
                    }
                } else if demandCache.shouldRemove() {
                    await sink.remove(source: BotWakeDemand.botRoutineSource, key: botID)
                }
            }
        }
        let scheduler = RoutineScheduler(
            botId: botID, machine: machine, inbox: inbox, sink: routineOutbox,
            proactive: proactive,
            notifications: notificationScheduling,
            runner: { [remote] request in
                await routineActivity.begin()
                let result = await remote.runRoutine(request)
                await routineActivity.end()
                return result
            },
            cancelRunner: { [remote] cancellation in await remote.cancelRoutine(cancellation) },
            approvalCanceller: { [runtime] approvalID in
                await runtime.approvals.cancelPersistent(
                    approvalId: approvalID, reason: "routine_stopped")
            },
            available: { [remote] _ in await remote.isAvailable() },
            busy: { [remote] _ in await remote.isMainTurnBusy() },
            settings: { settingsStore.settings() },
            // Defaults intentionally mirror `RoutineScheduler.init`; the eval
            // runner injects a controllable clock/sleeper through the production
            // composition. Production callers pass neither and keep the wall
            // clock.
            now: resolvedNow,
            sleep: sleep ?? { milliseconds in
                guard milliseconds > 0 else { return }
                try? await Task.sleep(nanoseconds: UInt64(milliseconds) * 1_000_000)
            },
            leaseOwner: "bot-runtime-composition",
            onDemandChanged: demandProjection)
        await remote.installRoutineApprovalHandler { [scheduler] notice in
            await scheduler.approvalResolved(
                approvalId: notice.approvalID, sessionId: notice.principal.sessionId,
                allowed: notice.allowed, expired: notice.expired,
                cancelled: notice.cancelled)
        }
#if canImport(UIKit)
        // Install the lock-protected activity mirror once, on the main actor,
        // before any background actor reads `isAppActive`.
        BotAppActiveStateTracker.shared.installIfNeeded()
#endif
        let maintenance = BotMemoryMaintenanceController(
            store: store, botID: botID, memory: memory, runtime: runtime,
            remote: remote, recordReading: recordService,
            feedbackReading: feedback.map { BotFeedbackDisputeAdapter(query: $0) },
            invalidationReading: provenance.map { service in
                BotProvenanceInvalidationAdapter(scopedQuery: { request in
                    let artifact = BotDerivedRef(
                        kind: .memory, id: request.artifact.path,
                        version: request.artifact.version)
                    let statuses = try await service.sourceStatuses(
                        for: artifact, botID: request.botID)
                    return Dictionary(statuses.map { ($0.ref, $0) },
                                      uniquingKeysWith: { first, _ in first })
                })
            },
            isMainBot: isMainBot,
            isAppActive: {
#if canImport(UIKit)
                // A lock-protected mirror: a background actor must never
                // `DispatchQueue.main.sync` while the main thread is busy in
                // launch/layout (priority inversion, visible stalls).
                return BotAppActiveStateTracker.shared.isActive
#else
                // The macOS eval harness drives the same production unit; it
                // has no iOS application state, so the foreground opportunity
                // is always eligible there.
                return true
#endif
            },
            notify: { text in
                let item = try? WakeInboxItem(
                    id: "memory-maintenance-\(UUID().uuidString.lowercased())",
                    kind: "memory-maintenance",
                    title: "记忆整理",
                    text: text,
                    requestId: "memory-maintenance:\(UUID().uuidString.lowercased())",
                    createdAt: resolvedNow())
                if let item { _ = try? await inbox.enqueue(item) }
            },
            now: resolvedNow)
        // A user turn yields immediately: cancel quiet timer and any running
        // maintenance batch (committed writes stay).
        await remote.setUserTurnObservers(
            started: { [weak maintenance] in
                await maintenance?.noteUserTurnStarted()
            },
            finished: { [weak maintenance] in
                await maintenance?.noteUserTurnFinished()
            })
        let info = BotProductionInfoService(
            environment: environment, scheduler: scheduler, settingsStore: settingsStore,
            maintenance: maintenance,
            bridgeDiagnostic: { [runtime, remote] in
                guard let diagnostic = await runtime.lastBridgeError(),
                      await remote.ownsSession(diagnostic.sessionId) else { return nil }
                return diagnostic
            })
        let deviceResults = DeviceTaskResultOutbox(domain: store, now: resolvedNow)
        await environment.setRoutineCanceller { [scheduler] routineID in
            await scheduler.cancelRunning(routineId: routineID)
        }
        return BotRuntimeUnit(
            botID: botID, environment: environment, remote: remote,
            scheduler: scheduler, wakeInbox: inbox, planner: planner,
            routineOutbox: routineOutbox, rows: rows, info: info,
            maintenance: maintenance,
            proactive: proactive, deviceResults: deviceResults,
            routineActivity: routineActivity, displayName: displayName,
            botNameProvider: botNameProvider, nowProvider: resolvedNow,
            canRunOnboarding: canRunOnboarding)
    }

    /// Invalidates every older, possibly suspended, start and returns the
    /// lease for a new one. This is synchronous on the unit actor, so the
    /// invalidation happens before the caller can reach its first `await`.
    func beginStart() -> BotUnitStartLease {
        lifecycleGeneration &+= 1
        return BotUnitStartLease(generation: lifecycleGeneration)
    }

    /// Whether `lease` is still this unit's newest lifecycle attempt.
    func isCurrentStart(_ lease: BotUnitStartLease) -> Bool {
        lease.generation == lifecycleGeneration
    }

    /// The fence every start step uses. It rejects caller cancellation, a
    /// detach/newer start and a superseded composition bind in that order, so
    /// a stale attempt throws `CancellationError` before it can run another
    /// externally visible effect.
    private func ensureCurrentStart(
        _ lease: BotUnitStartLease,
        _ isOuterBindCurrent: @MainActor () -> Bool
    ) throws {
        try Task.checkCancellation()
        guard isCurrentStart(lease), isOuterBindCurrent() else {
            throw CancellationError()
        }
    }

    /// Rebinds this Bot's private remote to a fresh Host transport. The shared
    /// engine session id and environment are maintained in the same order as
    /// the single-Bot composition: invalidate the replaced Worker first (the
    /// composition does it once for all units), then transport, session,
    /// durable routines and interrupted tasks, then the scheduler.
    ///
    /// `started` is cleared *before* the first throwing step on purpose: a
    /// restart of an already-started unit that fails midway (after the transport
    /// was attached, before the main session/scheduler came back) must not be
    /// reported as a live+started unit by ``rebindState``, or the next bind
    /// would keep it and never retry `start`.
    ///
    /// Every attempt carries a ``BotUnitStartLease`` and the composition's
    /// outer bind validity. ``beginStart()`` invalidated every older attempt
    /// before this call's first suspension, and after every await — including
    /// the multi-await closures and the swallowed `try?` step below — the
    /// attempt re-checks caller cancellation, its lease and the outer bind. A
    /// stale attempt therefore throws `CancellationError` before it can run
    /// another externally visible effect or publish `started`.
    func start(transport: any DSHRemoteTransport, attempt: Int,
               channelDetail: String = "",
               lease: BotUnitStartLease,
               isOuterBindCurrent: @escaping @MainActor () -> Bool) async throws {
        // Check before touching `started`: a superseded attempt must not clear
        // the newer attempt's flag on its way out.
        try ensureCurrentStart(lease, isOuterBindCurrent)
        started = false
        let unitDetail = "bot=\(botID)" + (channelDetail.isEmpty ? "" : " " + channelDetail)
        try await BotRebindDiagnostics.run(
            "unit.attach-transport", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            await remote.attachTransport(transport)
            try ensureCurrentStart(lease, isOuterBindCurrent)
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        let sessionID = try await BotRebindDiagnostics.run(
            "unit.start-main-session", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            let sessionID = try await remote.startMainSession()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            return sessionID
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        // A foreground resume parks the host and boots a fresh Worker; its
        // in-memory credential map is empty. Re-claim every session this Bot
        // still owns before the next turn, so the first tool call after the
        // lock screen does not race the claim. A session whose host token no
        // longer resolves is reissued here (same kind/capabilities), never by
        // extending the TTL.
        _ = try await BotRebindDiagnostics.run(
            "unit.reclaim-sessions", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            let reclaimed = await remote.reclaimOwnedSessions()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            return reclaimed
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        try await BotRebindDiagnostics.run(
            "unit.environment-connect", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            try await environment.connect(BotProductionComposition(
                sessionID: sessionID, planner: planner,
                turnStopping: BotRuntimeTurnStopper(remote: remote)))
            try ensureCurrentStart(lease, isOuterBindCurrent)
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        _ = try await BotRebindDiagnostics.run(
            "unit.scheduler-recover", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            let actions = try await scheduler.recover()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            return actions
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        try await BotRebindDiagnostics.run(
            "unit.approvals", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            let waiting = await scheduler.waitingApprovalEntries()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            for entry in waiting {
                let status = await remote.approvalStatus(approvalId: entry.approvalID)
                try ensureCurrentStart(lease, isOuterBindCurrent)
                switch status {
                case .allowed, .denied, .expired, .cancelled:
                    await scheduler.approvalResolved(
                        approvalId: entry.approvalID, sessionId: entry.sessionID,
                        allowed: status == .allowed, expired: status == .expired,
                        cancelled: status == .cancelled)
                    try ensureCurrentStart(lease, isOuterBindCurrent)
                case .pending, .unknown:
                    break
                }
            }
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        _ = try await BotRebindDiagnostics.run(
            "unit.interrupted-wakes", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            let delivered = await remote.deliverInterruptedTaskWakes()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            return delivered
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        // The device-result redelivery is best effort (`try?` below), so its
        // inner CancellationError is swallowed on purpose. The explicit check
        // after the wrapper is what stops a stale attempt here.
        _ = try? await BotRebindDiagnostics.run(
            "unit.device-results", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            try await deviceResults.redeliver(botID: botID, in: wakeInbox)
            try ensureCurrentStart(lease, isOuterBindCurrent)
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        try await BotRebindDiagnostics.run(
            "unit.scheduler-start", attempt: attempt, detail: unitDetail
        ) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            await scheduler.start()
            try ensureCurrentStart(lease, isOuterBindCurrent)
            try await startLiveObservation(
                lease: lease, isOuterBindCurrent: isOuterBindCurrent)
            try ensureCurrentStart(lease, isOuterBindCurrent)
        }
        // Reply notifications follow the turn's own completion, not the live
        // (UI) frame stream: subscribed once for the unit's lifetime.
        if completionSubscription == nil {
            completionSubscription = await remote.subscribeTurnCompletions { [weak self] completion in
                Task { @MainActor [weak self] in self?.turnCompleted(completion) }
            }
        }
        try ensureCurrentStart(lease, isOuterBindCurrent)
        started = true
        // App-open, idle opportunity (spec/bot/v2 §4.5). It checks enabled,
        // main-chat idle, pending approvals and triggers itself. The task is
        // detached like before; it re-checks the lease when it runs so a
        // superseded start cannot trigger maintenance later.
        Task { @MainActor [weak self, maintenance, lease] in
            guard let self, self.isCurrentStart(lease), isOuterBindCurrent() else { return }
            await maintenance.maybeRun(reason: "foreground")
        }
        // A newly created Bot has its opening instruction in the durable
        // WakeInbox before its first unit starts. Only the onboarding item may
        // open a turn here; ordinary agent/routine held items keep their old
        // wait-for-user behavior. If the user already opened a turn, the item
        // stays pending and folds into that turn instead.
        if canRunOnboarding(), await BotOnboarding.hasPending(in: wakeInbox) {
            try ensureCurrentStart(lease, isOuterBindCurrent)
            try? await remote.wakeWithHeldMessages()
            try ensureCurrentStart(lease, isOuterBindCurrent)
        }
    }

    /// The unit's state for a host bind's restart scope. A live transport and a
    /// completed start are both required to keep the unit: anything else means
    /// the unit cannot serve a turn on the current Worker incarnation and must
    /// be attached again.
    func rebindState() async -> BotRebindUnit {
        await BotRebindUnit(botID: botID,
                            hasLiveTransport: remote.hasLiveTransport(),
                            isStarted: started)
    }

    /// The keep-alive condition includes routines due inside the window even
    /// when no turn is running.
    func hasRoutineDueSoon(within windowMs: Int64 = RoutinePresencePolicy.keepAliveWindowMs) async -> Bool {
        let machine = await environment.routineMachine
        let routines = (try? await machine.list(botId: botID)) ?? []
        return RoutinePresencePolicy.hasRoutineDueSoon(routines, now: nowProvider(), windowMs: windowMs)
    }

    /// Drops the Host-bound half but keeps the unit and its durable data. A
    /// later `start(transport:)` reuses the same remote and scheduler.
    ///
    /// The detach invalidates every older start synchronously, before its first
    /// suspension. Each later teardown step re-checks the generation: if a
    /// newer start took over while this detach was suspended on the scheduler
    /// or remote actor, the detach stops instead of tearing that newer start
    /// down. Returns `true` only when this call owned the teardown from start
    /// to finish.
    @discardableResult
    func detach() async -> Bool {
        lifecycleGeneration &+= 1
        let generation = lifecycleGeneration
        await scheduler.stop()
        guard generation == lifecycleGeneration else { return false }
        await stopLiveObservation()
        guard generation == lifecycleGeneration else { return false }
        started = false
        liveRunning = false
        liveFish = BotLiveFishProjection(botID: botID)
        await remote.attachTransport(UnstartedBotTransport())
        return generation == lifecycleGeneration
    }

    /// Detaches only when `lease` is still the unit's newest lifecycle attempt.
    /// A late cleanup from a failed or superseded start cannot tear down a start
    /// that replaced it.
    @discardableResult
    func detach(ifCurrent lease: BotUnitStartLease) async -> Bool {
        guard isCurrentStart(lease) else { return false }
        return await detach()
    }

    func wakeHeldMessages() async throws {
        try await remote.wakeWithHeldMessages()
    }

    func stopCurrentTurn() async throws {
        try await remote.cancelMainTurn()
    }

    func abortRunningWork() async {
        try? await remote.cancelMainTurn()
        await remote.workerRestarted()
    }

    func pendingRoutineCount() async -> Int {
        let machine = await environment.routineMachine
        return (try? await machine.list(botId: botID).count) ?? 0
    }

    /// Live status for the sidebar. The durable read is cached by its row
    /// service after the first call (no per-tick row rebuild), so this stays
    /// cheap while giving the projection the durable presentation the page
    /// also sees.
    func statusSnapshot(pendingApprovalCount: Int,
                        runtimeState: BotRuntimeState) async -> BotRosterRuntimeState {
        let now = BotLiveFishProjection.now
        let live = liveFish.presentation(now: now)
        let durable = (try? await rows.presentation()) ?? live
        let remoteBusy = await remote.isMainTurnBusy()
        let routineRunning = await routineActivity.isRunning()
        let running = liveRunning || remoteBusy || routineRunning
        let fish = BotFishLifecycleProjection.resolve(
            pendingApprovalCount: pendingApprovalCount,
            running: running,
            idleSleeping: liveFish.isIdleSleeping(now: now),
            livePresentation: BotFishLifecyclePresentation(
                fishState: live.fishState, oneShot: live.oneShot),
            durablePresentation: BotFishLifecyclePresentation(
                fishState: durable.fishState, oneShot: durable.oneShot),
            liveTurn: liveRunning,
            now: now)
        return BotRosterRuntimeState(
            fishState: fish,
            activity: running ? live.activity : nil,
            isRunning: running,
            pendingApprovalCount: pendingApprovalCount,
            reaction: live.reaction,
            runtimeState: runtimeState)
    }

    private static var isHeadlessXCTestProcess: Bool {
        // The macOS eval harness is a bare XCTest process: UserNotifications
        // throws at `currentNotificationCenter`, and a headless runner has no
        // application bundle to display to. eval.sh sets PDSH_BOT_EVAL_PLAN;
        // a plain `swift test` does not, so detect XCTest itself as well. The
        // App has neither and keeps the real delivery. The proactive
        // decision/event chain still runs in both cases.
        NSClassFromString("XCTestCase") != nil
            || ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil
    }

    private static func proactiveDelivery() -> (any ProactiveDelivering)? {
        if isHeadlessXCTestProcess
            || ProcessInfo.processInfo.environment["PDSH_BOT_EVAL_PLAN"] != nil { return nil }
        #if canImport(UserNotifications)
        return LazyProactiveNotificationDelivery()
        #else
        return nil
        #endif
    }

    private static func notificationScheduling() -> (any RoutineNotificationScheduling)? {
        if isHeadlessXCTestProcess
            || ProcessInfo.processInfo.environment["PDSH_BOT_EVAL_PLAN"] != nil { return nil }
        #if canImport(UserNotifications)
        return ResilientRoutineNotificationScheduling()
        #else
        return nil
        #endif
    }

    // MARK: - Live observation

    private func startLiveObservation(
        lease: BotUnitStartLease,
        isOuterBindCurrent: @escaping @MainActor () -> Bool
    ) async throws {
        try ensureCurrentStart(lease, isOuterBindCurrent)
        guard liveSubscription == nil else { return }
        liveGeneration += 1
        let generation = liveGeneration
        liveFish = BotLiveFishProjection(botID: botID)
        let subscription = await remote.subscribeLiveFrames { [weak self] frame in
            guard let self else { return }
            Task { @MainActor [weak self] in
                guard let self, self.liveGeneration == generation else { return }
                self.receive(frame)
            }
        }
        do {
            // The subscribe hop is an await. A detach or newer start that ran
            // while it was outstanding owns the live observer now, so drop the
            // subscription this stale attempt just installed.
            try ensureCurrentStart(lease, isOuterBindCurrent)
            guard liveGeneration == generation else { throw CancellationError() }
        } catch {
            await remote.unsubscribeLiveFrames(subscription)
            throw error
        }
        liveSubscription = subscription
    }

    private func stopLiveObservation() async {
        liveGeneration += 1
        guard let subscription = liveSubscription else { return }
        liveSubscription = nil
        await remote.unsubscribeLiveFrames(subscription)
    }

    private func receive(_ frame: BotLiveTurnFrame) {
        let now = BotLiveFishProjection.now
        switch frame.kind {
        case .streamStart:
            if !liveRunning { liveRunning = true }
        case .reasoningStarted, .toolCallProgress:
            if !liveRunning { liveRunning = true }
        case .textDelta:
            break
        case .event(let event):
            let type = event["type"]?.stringValue ?? ""
            guard let data = try? JSONEncoder().encode(event),
                  let value = try? JSONValue.parse(data) else { return }
            if type == "turn/start" { liveRunning = true }
            if type == "turn/end" { liveRunning = false }
            liveFish.receive(.event(value), now: now)
        }
        if case .streamStart = frame.kind {
            liveFish.receive(.streamStart, now: now)
        } else if case .textDelta(let text) = frame.kind {
            liveFish.receive(.textDelta(text), now: now)
        }
    }

    /// Contract visibility gate: a reply the user is looking at produces no
    /// candidate; everything else goes through the proactive decision chain.
    private func turnCompleted(_ completion: BotTurnCompletion) {
        guard completion.status == "completed",
              let text = completion.finalText, let seq = completion.finalSeq else {
            BotRebindDiagnostics.emit("reply-notify bot=\(botID) turn=\(completion.turn) skip=\(completion.status == "completed" ? "no-text" : completion.status)")
            return
        }
        if BotVisibleChat.shared.isViewing(botID) {
            BotRebindDiagnostics.emit("reply-notify bot=\(botID) turn=\(completion.turn) skip=viewing")
            return
        }
        considerTurnReply(ProactiveTurnReply(sessionId: completion.sessionId,
                                             turn: completion.turn, seq: seq, text: text))
    }

    private func considerTurnReply(_ reply: ProactiveTurnReply) {
        let botID = botID
        let fallback = displayName
        let provider = botNameProvider
        let proactive = proactive
        let now = nowProvider()
        Task {
            let name = await provider?() ?? fallback
            guard let candidate = ProactiveSources.turnReplyCandidate(
                botId: botID, botName: name, sessionId: reply.sessionId, turn: reply.turn,
                seq: reply.seq, text: reply.text, now: now) else { return }
            let decision = await proactive.consider(candidate)
            await MainActor.run {
                BotRebindDiagnostics.emit("reply-notify bot=\(botID) turn=\(reply.turn) decision=\(decision.decision.rawValue) reason=\(decision.reason)")
            }
        }
    }

    /// A page touch resets the same 60 s sidebar clock.
    func noteInteraction() {
        liveFish.noteInteraction()
    }

}
