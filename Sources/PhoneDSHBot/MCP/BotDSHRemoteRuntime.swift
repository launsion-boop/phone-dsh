// SPDX-License-Identifier: MIT

import CryptoKit
import Foundation
import PhoneDSHAgentCore

public struct BotRemoteTurnResult: Sendable, Equatable {
    public let sessionId: String
    public let turnId: String?
    public let status: String
    public let text: String
    public let error: String?
    /// Canonical `record://session/<id>#<seq>` references for the user,
    /// assistant, tool-call and tool-result rows this turn observed. A
    /// verifier receives these instead of the doer session's self-report.
    public let recordRefs: [String]
    /// The last non-empty assistant text of the turn. A multi-step verifier
    /// turn emits prose before its tool calls; the contract's final answer is
    /// that last message, not the concatenation of every step.
    public let finalText: String?

    public init(sessionId: String, turnId: String?, status: String, text: String,
                error: String? = nil, recordRefs: [String] = [],
                finalText: String? = nil) {
        self.sessionId = sessionId
        self.turnId = turnId
        self.status = status
        self.text = text
        self.error = error
        self.recordRefs = recordRefs
        self.finalText = finalText
    }
}

/// Handle for one live-frame observer. Multiple independent observers may
/// subscribe to the same Bot; removing one never disturbs the others.
public struct BotLiveFrameSubscription: Hashable, Sendable {
    public let id: UUID

    public init(id: UUID = UUID()) {
        self.id = id
    }
}

/// A visible main-chat turn reached `turn/end` (PC-20261215-bot-reply-notifications r2).
/// Emitted by `collectTurn` itself, so it fires for every completed turn the
/// runtime runs — chat page, hardware voice, held wake — whether or not any
/// live-frame (UI) observer is attached. In-process only; not persisted.
public struct BotTurnCompletion: Sendable, Equatable {
    public let sessionId: String
    public let turn: String
    /// `completed`, `cancelled` or `failed`, same as `BotRemoteTurnResult.status`.
    public let status: String
    /// Text of the last visible `assistant/message`, and its session `seq`.
    public let finalText: String?
    public let finalSeq: Int?
}

/// Marker for the transport a `BotRuntimeUnit` owns while it is not attached to
/// a live Worker: the placeholder before its first bind, and the transport a
/// detached unit is swapped to.
///
/// `attachTransport` treats such a transport as "nothing can carry this unit's
/// work": the unit is being torn down, so its in-flight attempts are cancelled.
/// Any other replacement transport is *adopted* — no cancel is sent and the
/// running turn is marked interrupted instead — because a host bind must never
/// turn a live turn into an unrelated cancellation.
public protocol BotUnattachedTransport: DSHRemoteTransport {}

/// A live view of the main chat turn for the Bot page, taken from the same
/// `session/follow` stream `collectTurn` already reads. In-process only: it is
/// not persisted, not a row and not part of any wire contract. Hidden
/// interactions and the text suppressed after a question card never appear.
public struct BotLiveTurnFrame: Sendable {
    public enum Kind: Sendable {
        /// A model attempt (step or retry) started streaming; text restarts.
        case streamStart
        /// A visible `text-delta` chunk.
        case textDelta(String)
        /// In-process signal that the model started emitting `reasoning-delta` chunks
        /// (raw thinking text is never forwarded).
        case reasoningStarted
        /// In-process throttled progress while the model streams a `tool-call-delta`
        /// argument payload (only tool name + cumulative UTF-8 bytes; never raw source).
        case toolCallProgress(name: String, bytes: Int)
        /// A durable DSH session event: `turn/start`, `step/start`,
        /// `assistant/message`, `tool/call`, `tool/result` or `turn/end`.
        case event(BotJSONValue)
    }

    public let sessionId: String
    public let turnId: String?
    public let kind: Kind
}

public actor BotDSHRemoteRuntime: BotTaskExecuting, BotTaskRestarting, BotTaskAuthorizing,
    BotApprovalResuming, BotApprovalPendingObserving {
    /// Durable task projection. It is stored as `persistedTask` inside the
    /// existing `task.created`/`task.updated` events, so no new table, event
    /// type or wire field is introduced.
    struct PersistedBotTask: Codable, Sendable, Equatable {
        var taskId: String
        var sessionId: String
        var parentSessionId: String
        var parentBotId: String
        var parentIncarnation: String
        var parentKind: String
        var title: String
        var prompt: String
        var asynchronous: Bool
        var timeoutMs: Int
        var status: String
        var result: String?
        var partial: String?
        var error: String?
        var createdAt: Int64
        var wakeDelivered: Bool
        /// Optional for old persisted rows. A missing value restores the
        /// workspace-only default rather than an unrestricted child.
        var authorization: BotTaskAuthorization?
        /// S3 completion contract. Optional so rows written before S3 restore
        /// as "no completion condition" instead of an unverifiable task.
        var completion: String?
        var purpose: String?
        var constraints: [String]?
        var budget: BotTaskBudget?
        var verification: BotVerification?
        /// The durable todo this task parked on. Optional for old rows.
        var waitingApprovalID: String?
    }

    private struct TaskState {
        var ownerBotId: String
        var ownerSessionId: String
        var ownerIncarnation: String
        var parentKind: BotSessionKind
        var title: String
        var prompt: String
        var asynchronous: Bool
        var timeoutMs: Int
        var completion: String
        var purpose: String?
        var constraints: [String]
        var budget: BotTaskBudget?
        var authorization: BotTaskAuthorization
        var record: BotTaskRecord
        var generation: Int
        var work: Task<BotTaskRecord, Error>?
        var stopWork: Task<BotTaskRecord, Error>?
        var live: Bool
        var wakeDelivered: Bool
        var waitingApprovalID: String?
    }

    private struct SessionCredential {
        let token: String
        let principal: BotGatewayPrincipal
        /// The Worker generation that acknowledged the claim. A Worker restart
        /// invalidates the Worker's in-memory token map, so the App must claim
        /// again before the session's next turn.
        var claimGeneration: UInt64
        var claimAcknowledged: Bool
    }

    private struct TurnCoordinator {
        let sessionId: String
        let attemptId: String
        let kind: BotSessionKind
        let hidden: Bool
        /// The transport generation this attempt opened its mux on. A turn
        /// queued behind an attempt of an older generation must never await
        /// it: that stream belongs to a transport this runtime replaced and
        /// may never settle.
        let generation: UInt64
        /// DSH prompt idempotency key. An interrupted turn keeps its requestId,
        /// so a restart after the replacement transport is adopted replays the
        /// same turn instead of opening a second one.
        let requestId: String
        let settlement: BotTurnSettlement
        let work: Task<BotRemoteTurnResult, Error>
        /// Resumes messages admitted while this turn is open but its first
        /// prompt has not been accepted yet. `open` makes them steer into this
        /// same turn; `fail` sends them down the normal/queued path when the
        /// turn ends, is stopped, or its transport is replaced.
        let admission: BotAdmissionGate
        var cancelRequested: Bool
        var promptAccepted: Bool
        /// Set as soon as `turn/end` lands (or the collector exits/fails),
        /// BEFORE `opened.close()` suspends. Prevents back-to-back prompts
        /// arriving during the `mux.close()` RTT from steering into a finished
        /// turn and returning Turn A's result without opening a `follow` stream
        /// for Turn B.
        var terminal: Bool = false
        /// Set by `attachTransport` when the Worker transport this attempt was
        /// collecting from was replaced (or by the bounded adopt wait). The
        /// attempt settles as an explicit `interrupted` result with this reason
        /// instead of a generic cancellation, so a caller never has to guess
        /// whether the user stopped the turn or a rebind cut it.
        var interruption: String?
    }

    private struct QueuedTurn {
        let attemptId: String
        /// The generation this turn was queued on. A queued turn whose
        /// predecessor belongs to a replaced generation is released with a
        /// retryable result instead of waiting for a stream that is gone.
        let generation: UInt64
        let settlement: BotTurnSettlement
        let work: Task<BotRemoteTurnResult, Error>
        var cancelled: Bool
    }

    private enum PredecessorWaitOutcome {
        case settled
        /// The transport was replaced while this turn waited.
        case superseded
        /// The waiting task itself was cancelled (detach or explicit cancel).
        case cancelled
    }

    private var transport: any DSHRemoteTransport
    private let runtime: BotMCPRuntime
    private let botId: String
    private var model: String
    private var providerName: String
    private let botDataDirectory: String
    private let onSessionRegistered: (@Sendable (String) -> Void)?
    private let now: @Sendable () -> Int64
    private let ledger: BotLLMLedger
    private let watchdog: BotWatchdogMonitor
    private let wakeInbox: WakeInbox?
    private var sessions: [String: SessionCredential] = [:]
    /// G-1 r20/r22: successful write/edit callId -> bot-root-relative path.
    private var writePaths: [String: String] = [:]
    /// Canonical durable user-message event ref per session (record://event/N).
    private var userSourceRefs: [String: String] = [:]
    /// Bumped whenever the Worker is replaced. Every session credential is
    /// re-claimed before its next turn, using its current token when that
    /// incarnation still resolves and a freshly issued one otherwise.
    private var claimGeneration: UInt64 = 0
    /// Bumped by every `attachTransport`. A main-session recovery started on a
    /// replaced transport may be waiting forever on an API request that Worker
    /// incarnation never served (its API bridge is installed after HELLO), so
    /// its result belongs to no later bind. Session credentials keep their own
    /// `claimGeneration`; this one changes only when the transport does.
    private var transportGeneration: UInt64 = 0
    /// Whether the current transport is a real Worker transport. It is false
    /// for the placeholder a fresh unit owns and after a detach, and true after
    /// a bind attaches a replacement Worker transport. The composition reads it
    /// to keep a live unit out of a rebind: re-attaching a live unit would cut
    /// its running turn for no reason.
    private var transportIsAttached = false
    /// Bounds for a single await on the live transport. Only set by the test
    /// seam; nil means the per-operation defaults in `BotTransportDeadline`.
    private var transportDeadlineOverrideMilliseconds: Int?
    private var turnStartDeadlineOverrideMilliseconds: Int?
    private var collectIdleOverrideMilliseconds: Int?
    /// The App's rebind hook. Fired at most once per failing transport
    /// generation, after `transportIsAttached` has already become false.
    private var transportFailureHandler: (@Sendable () async -> Void)?
    private var reportedTransportFailureGeneration: UInt64?
    private var coordinators: [String: TurnCoordinator] = [:]
    private var queuedTurns: [String: QueuedTurn] = [:]
    /// User messages waiting for the active chat turn to accept its first
    /// prompt. The payload stays in the suspended `sendUserMessage` call; this
    /// count enforces the frozen 16-message admission cap.
    private var waitingAdmissions: [String: Int] = [:]
    /// Global admission order for the main chat. The order is assigned inside
    /// the actor before the first `await`, so concurrent `sendUserMessage`
    /// calls cannot reverse just because they resume from different awaits.
    /// Admission lanes are isolated per Bot chat thread. The main chat uses
    /// `mainAdmissionLane`; hidden/routine/task sessions do not take part, so
    /// one blocked chat turn can never block another session.
    private static let mainAdmissionLane = "main"
    private var nextAdmissionOrder: [String: UInt64] = [:]
    /// Orders whose message has reached a real admission point (steer sent,
    /// turn created, or queued). Out-of-order settlement is kept per lane so a
    /// cancelled/overflowed earlier order cannot strand every later order.
    private var settledAdmissionOrders: [String: Set<UInt64>] = [:]
    private var servedAdmissionOrder: [String: UInt64] = [:]
    private var admissionWaiters: [String: [(id: UUID, order: UInt64,
                                             continuation: CheckedContinuation<Void, Never>)]] = [:]
    /// A cancellation can land before the waiter registers. Record the id so
    /// the registration closure resumes it immediately instead of leaking a
    /// continuation that only a later order would release.
    private var cancelledAdmissionWaiters: Set<UUID> = []
    /// Serializes steer prompts per session so concurrent sends keep the order
    /// in which the runtime admitted them.
    private var steerTails: [String: Task<Void, Error>] = [:]
    /// Identity of the tail currently stored in `steerTails`, so the send that
    /// finishes can drop its entry without deleting a newer tail.
    private var steerTailTokens: [String: UUID] = [:]
    private var recentHeldChatActions: [(requestId: String, nonce: String)] = []
    private var taskStates: [String: TaskState] = [:]
    private var interruptedTaskWakes: [String] = []
    /// True while the host is deliberately parking the Worker (the S6 epoch
    /// eraser's park/start). A follow EOF in this window is an interruption.
    private var hostParkExpected = false
    /// A decision that arrived before the task finished persisting its
    /// `waiting_approval` state. Keyed by session id.
    private var earlyApprovalDecisions: [String: BotApprovalResolutionNotice] = [:]
    private var routineApprovalHandler: (@Sendable (BotApprovalResolutionNotice) async -> Void)?
    private var pendingRoutineNotices: [BotApprovalResolutionNotice] = []
    private var routineSessions: [String: String] = [:]
    private var maintainerSessionId: String?
    private var mainSessionTask: Task<String, Error>?
    /// Single-flight handle for the mid-turn main-session rebuild. A second
    /// message that hits `turn_not_started` joins this instead of creating a
    /// second replacement session.
    private var mainRebuildTask: Task<String, Error>?
    private var liveObservers: [BotLiveFrameSubscription: @Sendable (BotLiveTurnFrame) -> Void] = [:]
    private var completionObservers: [BotLiveFrameSubscription: @Sendable (BotTurnCompletion) -> Void] = [:]
    /// The one compatibility observer installed by `setLiveObserver`.
    private var legacyLiveSubscription: BotLiveFrameSubscription?
    private var wakeInFlight = false
    /// One-shot seam for the first user message of a new session epoch.
    private var pendingContinuation: String?
    /// Every DSH session that has been this Bot's main chat. `runtime.started`
    /// is written only by the main-session create/recover/epoch-switch paths;
    /// the set lets a Task delegated by a replaced epoch find its successor.
    private var mainSessionEpochs: Set<String> = []

    public private(set) var mainSessionId: String?
    /// The transport generation in which a prompt was rebuilt once because the
    /// host accepted it but never opened a turn. Prevents a rebuild loop and
    /// session churn; reset by a completed turn.
    private var rebuiltTurnNotStartedGeneration: UInt64?

    public init(
        transport: any DSHRemoteTransport,
        runtime: BotMCPRuntime,
        botId: String = "main",
        model: String = "deepseek-flash",
        provider: String = "deepseek-official",
        wakeInbox: WakeInbox? = nil,
        botDataDirectory: String = BotWorkspaceLayout.defaultBotDataDirectory,
        onSessionRegistered: (@Sendable (String) -> Void)? = nil,
        now: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1_000) }
    ) async throws {
        self.transport = transport
        self.runtime = runtime
        self.botId = botId
        self.model = model
        providerName = provider
        self.wakeInbox = wakeInbox
        self.botDataDirectory = botDataDirectory
        self.onSessionRegistered = onSessionRegistered
        self.now = now
        ledger = BotLLMLedger(eventLog: runtime.store)
        watchdog = BotWatchdogMonitor(eventLog: runtime.store, now: now)
        transportIsAttached = !(transport is any BotUnattachedTransport)
        try await runtime.grants.recover()
        await runtime.attachTaskExecutor(self, botID: botId)
        await restoreMainSessionEpochs()
        await restorePersistedTasks()
    }

    /// Installs the routine scheduler's approval-resume seam. A decision that
    /// arrives before installation is queued and replayed.
    public func installRoutineApprovalHandler(
        _ handler: (@Sendable (BotApprovalResolutionNotice) async -> Void)?
    ) async {
        routineApprovalHandler = handler
        guard handler != nil else { return }
        let queued = pendingRoutineNotices
        pendingRoutineNotices.removeAll()
        for notice in queued { await handler?(notice) }
    }

    /// Startup reconciliation for a restored routine waiting state. The
    /// coordinator owns the decision; the scheduler owns the run.
    public func approvalStatus(approvalId: String) async -> BotDurableApprovalState.Status {
        await runtime.approvals.durableStatus(approvalId: approvalId)
    }

    /// Updates the fallback model/provider attributed to `ledger.usage_recorded`
    /// when DSH `assistant/message` events omit explicit model metadata.
    public func updateActiveModel(_ model: String, provider: String? = nil) {
        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedModel.isEmpty { self.model = trimmedModel }
        if let provider {
            let trimmedProvider = provider.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmedProvider.isEmpty { self.providerName = trimmedProvider }
        }
    }

    /// True while a real Worker transport is attached. False before the unit's
    /// first bind and after a detach. The composition's rebind uses it to keep
    /// a live unit (and its running turn) attached: only a unit without a live
    /// transport may be restarted.
    public func hasLiveTransport() -> Bool {
        transportIsAttached
    }

    /// Test/App seam: overrides every non-idle transport budget (openMux 10 s,
    /// snapshot 15 s, prompt 20 s, control 10 s, recovery 30 s). A value of
    /// `nil` restores the protocol defaults. A turn that legitimately runs for
    /// minutes is not affected because the bound only covers one request.
    public func setTransportDeadlineMilliseconds(_ value: Int?) {
        transportDeadlineOverrideMilliseconds = value.map { max(1, $0) }
    }

    /// Test/App seam: how long `collectTurn` tolerates an idle
    /// `session/follow` stream between frames. Defaults to
    /// Test seam: how long a submitted prompt may take to produce its first
    /// `turn/start`. Defaults to `BotTransportDeadline.turnStartMilliseconds`
    /// (20 s). Only the turn-start handshake is bounded; a running turn is not.
    public func setTurnStartDeadlineMilliseconds(_ value: Int?) {
        turnStartDeadlineOverrideMilliseconds = value.map { max(1, $0) }
    }

    /// Test seam: how long `collectTurn` tolerates an idle
    /// `session/follow` stream between frames. Defaults to
    /// `BotTransportDeadline.defaultIdleMilliseconds` (300 s). This is the only
    /// bound that sees a live model turn, so it must stay well above a normal
    /// step's silence.
    public func setCollectIdleDeadlineMilliseconds(_ value: Int?) {
        collectIdleOverrideMilliseconds = value.map { max(1, $0) }
    }

    /// Installs the App's rebind trigger. It is invoked once per failing
    /// transport generation, after a bounded operation expired and
    /// `hasLiveTransport()` already reports false. The handler must not assume
    /// the coordinator for the stalled session survived: the runtime drops it
    /// before calling back. The App composition should attach a replacement
    /// transport from here (the same `bind` path a Worker restart uses).
    public func setTransportFailureHandler(_ handler: (@Sendable () async -> Void)?) {
        transportFailureHandler = handler
    }

    /// Diagnostics/test seam: the transport generation. Bumped by every
    /// `attachTransport`; turn entries are fenced by it.
    func transportGenerationIdentifier() -> UInt64 { transportGeneration }

    /// Diagnostics/test seam: sessions with a turn queued behind another.
    func queuedSessionIDs() -> Set<String> { Set(queuedTurns.keys) }

    /// Sessions with a turn this runtime is still collecting (a running turn
    /// and/or one queued behind it). The App's background keep-alive reads it
    /// through `BotRuntimeComposition`: a graceful park must not abort these.
    public func inFlightSessionIDs() -> Set<String> {
        Set(coordinators.keys).union(queuedTurns.keys)
    }

    /// Sessions whose running attempt a transport replacement marked
    /// `interrupted`. Diagnostics/test seam: the attempt settles on its own
    /// stream end, so this is the window in which a restart must reuse the
    /// turn's requestId.
    public func interruptedSessionIDs() -> Set<String> {
        Set(coordinators.filter { $0.value.interruption != nil }.keys)
    }

    /// Swaps the Worker transport without turning a live turn into a
    /// cancellation.
    ///
    /// A bind may decide that a unit needs a replacement transport (its
    /// transport really died, or the unit never attached). That is not a user
    /// cancel: the turn may still be running on the Worker, so this method
    /// marks the running attempt(s) `interrupted` with the precise
    /// `transport_replaced` reason, keeps the coordinator/queued entries, and
    /// re-attaches to the replacement transport. The attempt settles on its own
    /// stream end (a replaced mux ends) or on the bounded adoption wait; its
    /// `requestId` remains the idempotency key for a restart.
    ///
    /// Only a placeholder (`BotUnattachedTransport`) means the unit is being
    /// torn down; then nothing can carry the work and the in-flight turns are
    /// cancelled with the `unit_detached` reason.
    public func attachTransport(_ newTransport: any DSHRemoteTransport) async {
        let adoptingLiveTransport = !(newTransport is any BotUnattachedTransport)
        transport = newTransport
        transportGeneration &+= 1
        transportIsAttached = adoptingLiveTransport
        // A recovery that ran on the replaced transport may be suspended on an
        // API request the old/not-yet-ready Worker never answered. Cancel it
        // and forget the task: a later bind owns a fresh recovery and must not
        // await the previous transport's request forever (the d-heal4 rebind
        // retried into the very same hung task every 20 s).
        mainSessionTask?.cancel()
        mainSessionTask = nil
        // The previous Worker's in-memory session credentials are gone. Keep
        // the host-side tokens (the BotTokenRegistry incarnation is still the
        // current one) but require a fresh issue+claim before the next turn.
        claimGeneration &+= 1
        if !adoptingLiveTransport {
            // Detach: the unit is being torn down (delete/reconcile), so no
            // transport can carry an answer. Cancel at the task level; the
            // caller already aborted the visible turn.
            await cancelTurnsForDetach()
            return
        }
        // Adopt: keep every coordinator/queued entry. The collector settles as
        // `interrupted` on the replaced stream's own end; a bounded wait below
        // covers a transport that never signals. A queued turn of this old
        // generation can never start (its predecessor may never settle), so
        // the bounded wait is followed by releasing those callers retryably.
        if !coordinators.isEmpty {
            await markTurnsInterrupted(reason: "transport_replaced")
            await awaitInterruptedAttemptsToSettle(
                budgetMilliseconds: BotTransportDeadline.adoptSettleMilliseconds)
        }
        await releaseSupersededQueuedTurns()
        mainSessionId = nil
    }

    private func markTurnsInterrupted(reason: String) async {
        for (sessionId, coordinator) in coordinators where coordinator.interruption == nil {
            guard var current = coordinators[sessionId] else { continue }
            current.interruption = reason
            await current.admission.fail()
            coordinators[sessionId] = current
        }
    }

    /// One durable marker per interrupted *visible chat* turn. Hidden/task/
    /// routine work has its own interrupted record and wake path. Called where
    /// the attempt actually settles as interrupted, so a turn that happened to
    /// finish on the replaced stream never gets a false "被打断" row. The event
    /// id derives from the turn's requestId, so calling it twice is a no-op.
    private func recordInterruptedTurnNoticeIfNeeded(sessionId: String,
                                                     coordinator: TurnCoordinator?) async {
        guard let coordinator, coordinator.kind == .chat, !coordinator.hidden,
              let reason = coordinator.interruption else { return }
        await recordInterruptedTurnNotice(
            sessionId: sessionId, requestId: coordinator.requestId, reason: reason)
    }

    /// Durable, idempotent "被打断" marker for a visible turn cut by a Worker
    /// transport replacement. The event id is derived from the session and the
    /// turn's requestId, so a retried bind (or a crash between the interruption
    /// and this write) cannot duplicate the row.
    private func recordInterruptedTurnNotice(sessionId: String,
                                             requestId: String,
                                             reason: String) async {
        let principal = sessions[sessionId]?.principal ?? BotGatewayPrincipal(
            botId: botId, sessionId: sessionId, kind: .chat, expiresAt: Int64.max)
        _ = try? await runtime.eventWriter.append(
            type: "ui.notice", principal: principal,
            data: .object([
                "tone": .string("info"),
                "text": .string("刚才这一步被 App 重启打断了，回答还不完整。你可以说「继续」，我会接着做。"),
                "interrupted": .bool(true),
                "sessionId": .string(sessionId),
                "requestId": .string(requestId),
                "reason": .string(reason),
            ]),
            eventId: "turn-interrupted:\(sessionId):\(requestId)",
            origin: .local(source: "runtime"))
    }

    /// A replaced transport normally ends its mux promptly. If it does not, a
    /// collector suspended on it would hold the coordinator forever, and the
    /// next turn on that session would queue behind it. The bound polls the
    /// attempt state instead of awaiting the work task: awaiting an orphaned
    /// task that never settles would make the bind itself hang (the exact
    /// failure mode a rebind is supposed to avoid). On expiry only the
    /// interrupted attempt is cancelled and dropped, never a queued turn.
    private func awaitInterruptedAttemptsToSettle(budgetMilliseconds: Int) async {
        let budget = max(0, budgetMilliseconds)
        let deadline = ContinuousClock.now.advanced(by: .milliseconds(budget))
        while ContinuousClock.now < deadline {
            if coordinators.values.allSatisfy({ $0.interruption == nil }) { return }
            try? await Task.sleep(for: .milliseconds(20))
        }
        for (sessionId, coordinator) in coordinators where coordinator.interruption != nil {
            coordinator.work.cancel()
            await coordinator.settlement.finish()
            await recordInterruptedTurnNoticeIfNeeded(
                sessionId: sessionId, coordinator: coordinator)
            if coordinators[sessionId]?.attemptId == coordinator.attemptId {
                coordinators.removeValue(forKey: sessionId)
            }
            await runtime.endTurn(sessionId: sessionId)
        }
    }

    private func cancelTurnsForDetach() async {
        for (sessionId, coordinator) in coordinators {
            await coordinator.admission.fail()
            coordinator.work.cancel()
            await coordinator.settlement.finish()
            if coordinators[sessionId]?.attemptId == coordinator.attemptId {
                coordinators.removeValue(forKey: sessionId)
            }
            await runtime.endTurn(sessionId: sessionId)
        }
        for queued in queuedTurns.values {
            queued.work.cancel()
            await queued.settlement.finish()
        }
        queuedTurns.removeAll()
        mainSessionId = nil
    }

    /// Releases every turn queued on a transport generation this runtime no
    /// longer has. Their predecessor may be an attempt that will never settle,
    /// so awaiting it is the production hang; the waiting caller is woken with
    /// an explicit retryable `interrupted` result instead. Current-generation
    /// queued turns are never touched.
    private func releaseSupersededQueuedTurns() async {
        let generation = transportGeneration
        for (sessionId, queued) in queuedTurns where queued.generation != generation {
            if queuedTurns[sessionId]?.attemptId == queued.attemptId {
                queuedTurns.removeValue(forKey: sessionId)
            }
            queued.work.cancel()
            await queued.settlement.finish()
        }
    }

    /// The queue fence for one new turn. A predecessor from a replaced
    /// transport can never settle: its socket is gone, and awaiting it is what
    /// made every later send hang behind a rebind. Such state is dropped (its
    /// interrupted marker is still recorded) so the new turn starts on the
    /// current transport. Same-generation entries keep today's queueing.
    private func fenceSupersededTurnState(sessionId: String) async {
        let generation = transportGeneration
        if let queued = queuedTurns[sessionId], queued.generation != generation {
            if queuedTurns[sessionId]?.attemptId == queued.attemptId {
                queuedTurns.removeValue(forKey: sessionId)
            }
            queued.work.cancel()
            await queued.settlement.finish()
        }
        if let coordinator = coordinators[sessionId], coordinator.generation != generation {
            await coordinator.admission.fail()
            coordinator.work.cancel()
            if coordinators[sessionId]?.attemptId == coordinator.attemptId {
                coordinators.removeValue(forKey: sessionId)
            }
            await coordinator.settlement.finish()
            await recordInterruptedTurnNoticeIfNeeded(
                sessionId: sessionId, coordinator: coordinator)
            await runtime.endTurn(sessionId: sessionId)
        }
    }

    /// Waits for a queued turn's predecessor without ever awaiting its work
    /// task: an attempt on a replaced transport may stay suspended forever, and
    /// `Task.value` does not observe the waiter's cancellation. Polling the
    /// predecessor's settlement flag keeps the wait bounded by the two escapes
    /// that matter: a transport replacement (release retryably) and the
    /// caller's own cancellation (detach / explicit cancel).
    private func waitForPredecessor(
        _ settlement: BotTurnSettlement, generation: UInt64
    ) async -> PredecessorWaitOutcome {
        while true {
            if await settlement.isFinished { return .settled }
            if transportGeneration != generation { return .superseded }
            if Task.isCancelled { return .cancelled }
            do {
                try await Task.sleep(for: .milliseconds(20))
            } catch {
                return .cancelled
            }
        }
    }

    /// Turns a bounded transport expiry into runtime state: the transport can
    /// no longer carry work, the stalled session's attempt is dropped, and the
    /// App is told once per generation so it can rebind. A late expiry from a
    /// replaced generation must not clobber the transport a newer bind adopted.
    private func transportDidStall(generation: UInt64, sessionId: String?) async {
        guard generation == transportGeneration else { return }
        transportIsAttached = false
        if let sessionId, let coordinator = coordinators[sessionId] {
            coordinator.work.cancel()
            if coordinators[sessionId]?.attemptId == coordinator.attemptId {
                coordinators.removeValue(forKey: sessionId)
            }
            await coordinator.settlement.finish()
            await runtime.endTurn(sessionId: sessionId)
        }
        guard reportedTransportFailureGeneration != generation else { return }
        reportedTransportFailureGeneration = generation
        await transportFailureHandler?()
    }

    /// Runs one await on the live transport with a bounded budget. On expiry
    /// the transport is reported dead, the stalled session's attempt is
    /// dropped and a retryable human error is thrown. The operation runs in an
    /// unstructured task that is cancelled on expiry; a transport that ignores
    /// cancellation cannot extend the wait (see `BotTransportDeadline`).
    private func boundedTransport<T: Sendable>(
        defaultMilliseconds: Int,
        sessionId: String?,
        operation: @escaping @Sendable () async throws -> T
    ) async throws -> T {
        let generation = transportGeneration
        let budget = transportDeadlineOverrideMilliseconds ?? defaultMilliseconds
        do {
            return try await BotTransportDeadline.run(
                milliseconds: budget, operation: operation)
        } catch is BotTransportDeadline.Expired {
            await transportDidStall(generation: generation, sessionId: sessionId)
            throw BotMCPError.unavailable(BotTransportDeadline.unresponsiveMessage)
        }
    }

    /// The one path every unary Worker request goes through, so no endpoint can
    /// reintroduce an unbounded await. `sessionId` scopes the recovery: only
    /// that session's in-flight attempt is dropped when the request expires.
    private func boundedTransportCall(
        _ endpoint: String, args: BotJSONValue, sessionId: String? = nil,
        defaultMilliseconds: Int = BotTransportDeadline.controlMilliseconds
    ) async throws -> BotJSONValue {
        let current = transport
        return try await boundedTransport(
            defaultMilliseconds: defaultMilliseconds, sessionId: sessionId
        ) {
            try await current.call(endpoint, args: args)
        }
    }

    private func boundedOpenMux(sessionId: String) async throws -> any DSHMuxConnection {
        let current = transport
        return try await boundedTransport(
            defaultMilliseconds: BotTransportDeadline.openMuxMilliseconds,
            sessionId: sessionId
        ) {
            try await current.openMux()
        }
    }

    private func boundedMuxSend(_ frame: BotJSONValue, mux: any DSHMuxConnection,
                                sessionId: String) async throws {
        try await boundedTransport(
            defaultMilliseconds: BotTransportDeadline.controlMilliseconds,
            sessionId: sessionId
        ) {
            try await mux.send(frame)
        }
    }

    private func boundedMuxReceive(_ mux: any DSHMuxConnection, sessionId: String)
        async throws -> BotJSONValue? {
        try await boundedTransport(
            defaultMilliseconds: BotTransportDeadline.defaultIdleMilliseconds,
            sessionId: sessionId
        ) {
            try await mux.receive()
        }
    }

    /// `requestId` is the DSH prompt idempotency key. Callers replaying a
    /// persisted delivery (user action nonce, held inbox item, routine run)
    /// must pass the same value so the Worker does not open a second turn.
    public func sendUserMessage(_ text: String, requestId: String? = nil,
                                attachments: [BotAttachment] = []) async throws -> BotRemoteTurnResult {
        guard attachments.count <= BotAttachmentPolicy.maxCount else {
            throw BotMCPError.invalidRequest("too_many_attachments")
        }
        // A user turn opened while the App is still reattaching the Worker
        // would be cancelled when the rebind swaps the transport. Wait for the
        // same bounded readiness seam the tool gate uses, then open the turn
        // against the replacement Worker.
        let admissionLane = Self.mainAdmissionLane
        let admissionOrder = assignAdmissionOrder(lane: admissionLane)
        defer { advanceAdmissionOrder(lane: admissionLane, order: admissionOrder) }
        do {
            try await awaitRuntimeReadiness()
        } catch {
            advanceAdmissionOrder(lane: admissionLane, order: admissionOrder)
            throw error
        }
        await onUserTurnStarted?()
        let sessionId: String
        do {
            sessionId = try await ensureMainSession()
        } catch {
            advanceAdmissionOrder(lane: admissionLane, order: admissionOrder)
            throw error
        }
        // A message arriving in the pre-accept window is still a steer target:
        // it must not stage held background as if it were opening a new turn.
        let activeVisibleChat = coordinators[sessionId].map {
            $0.generation == transportGeneration && $0.kind == .chat && !$0.hidden && !$0.terminal
        } ?? false
        let steer = canSteer(sessionId: sessionId) || activeVisibleChat
        var body = text
        let attachmentBlock = BotAttachmentPrompt.block(attachments)
        if !attachmentBlock.isEmpty {
            body = text.isEmpty
                ? String(attachmentBlock.drop(while: { $0 == "\n" }))
                : text + attachmentBlock
        }
        var prompt = body
        if let seam = pendingContinuation, !seam.isEmpty {
            pendingContinuation = nil
            prompt = seam + "\n\n" + prompt
        }
        var stagedKey: String?
        var stagedIsPureOnboarding = false
        var promptRequestId = requestId ?? BotTurnOrigin.visibleRequestId()
        if !steer, let wakeInbox {
            let staged = try await wakeInbox.stage(now: now())
            stagedKey = staged.key
            if !staged.items.isEmpty {
                // A direct user message stays the instruction the model answers
                // first; held teammate/routine results are background for this
                // turn. Prepending them made the Bot reply to a stale teammate
                // message and ignore the user's text. The block still travels
                // with the turn so nothing is lost or reordered across retries.
                if body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    // The held block is the whole prompt when there is no user
                    // body. Keep the trailing blank line: the exact prompt is
                    // pinned by the wake regression, and it keeps the block
                    // separated from the turn boundary.
                    stagedIsPureOnboarding = staged.items.allSatisfy { $0.kind == "onboarding" }
                    prompt = HeldMessages.block(items: staged.items) + "\n\n"
                } else {
                    prompt = body + "\n\n" + HeldMessages.block(items: staged.items)
                        + "\n\n（以上队友/例行消息只是背景，不是用户本轮的指令；先回答上面的用户消息。）"
                }
                // Held deliveries derive their id from the item ids, not from
                // the random staged key, so a crash replay after `revert`
                // reuses the same id for the same items.
                promptRequestId = Self.deliveryRequestId(items: staged.items)
                if let nonce = BotTurnOrigin.userActionNonce(from: requestId) {
                    recentHeldChatActions.removeAll { $0.requestId == promptRequestId }
                    recentHeldChatActions.append((promptRequestId, nonce))
                    if recentHeldChatActions.count > 64 { recentHeldChatActions.removeFirst() }
                }
            }
        }
        do {
            var result = try await runTurn(sessionId: sessionId, kind: .chat, prompt: prompt,
                                           requestId: promptRequestId,
                                           admissionLane: admissionLane, admissionOrder: admissionOrder)
            if result.status != "completed", result.error == "turn_not_started" {
                // The host accepted the prompt but never opened a turn. A
                // sealed/forked or otherwise dead main session cannot run
                // another turn; adopt the replacement (the turn layer already
                // rebuilt it) and retry the same prompt once. Once per
                // transport generation; a completed turn clears it.
                let rebuilt: String
                if let current = mainSessionId, current != sessionId {
                    rebuilt = current
                } else if rebuiltTurnNotStartedGeneration != transportGeneration {
                    rebuiltTurnNotStartedGeneration = transportGeneration
                    rebuilt = try await rebuildMainSessionOnce(from: sessionId)
                } else {
                    rebuilt = sessionId
                }
                if rebuilt != sessionId {
                    result = try await runTurn(
                        sessionId: rebuilt, kind: .chat, prompt: prompt,
                        requestId: promptRequestId,
                        admissionLane: admissionLane, admissionOrder: admissionOrder)
                }
            }
            if result.status == "completed" {
                rebuiltTurnNotStartedGeneration = nil
            }
            if let stagedKey {
                if stagedIsPureOnboarding && result.status != "completed" {
                    // A pure first-run onboarding wake that failed before completing
                    // (e.g. cold-launch inactive/network interruption) must return to
                    // pending instead of silently consuming the one-time greeting.
                    _ = try await wakeInbox?.revert(stagedKey)
                } else {
                    _ = try await wakeInbox?.commit(stagedKey)
                }
            }
            await onUserTurnFinished?()
            return result
        } catch {
            if let stagedKey { _ = try await wakeInbox?.revert(stagedKey) }
            await onUserTurnFinished?()
            throw error
        }
    }

    /// The one delivery seam for another Bot's immediate message. It is not a
    /// user turn: the request id carries the frozen `agent:` origin, pending
    /// held items are not folded into it, and it never steers into a turn of a
    /// different origin.
    public func sendAgentMessage(_ text: String, requestId: String) async throws -> BotRemoteTurnResult {
        guard BotTurnOrigin(rpcId: requestId).kind == .agent else {
            throw BotMCPError.invalidRequest("agent delivery requires an agent: request id")
        }
        try await awaitRuntimeReadiness()
        let sessionId = try await ensureMainSession()
        return try await runTurn(sessionId: sessionId, kind: .chat, prompt: text,
                                 requestId: requestId, allowSteer: false)
    }

    /// Submits a prompt for an already-committed user action (for example a
    /// card answer whose `card.answered` was written before the App was
    /// killed) without collecting its turn. DSH deduplicates by `requestId`, so
    /// replaying the same action reuses the same turn instead of opening a
    /// second one. Only the prompt request is awaited, under the same bounded
    /// deadline and failure handling as a collected turn: the method returns
    /// once the Worker accepted the prompt, opens no `session/follow`
    /// collector, and never sends `session/cancel` for a turn it does not own.
    public func resumePendingPrompt(_ prompt: String, requestId: String) async throws {
        let sessionId = try await ensureMainSession()
        _ = try await ensureSession(sessionId: sessionId, kind: .chat)
        try await sendPrompt(sessionId: sessionId, prompt: prompt, mode: "queue",
                             requestId: requestId)
    }

    /// The single runtime seam the app-layer attachment importer uses. It
    /// creates or recovers the durable main chat session before the first
    /// message, so the importer can write through the Worker's workspace
    /// import service without owning any session logic.
    /// The current unit's management transport. The App's attachment
    /// importer uses this when no foreground ChatModel owns the same Bot page.
    /// It is the same per-Bot transport the runtime uses for its turns; it is
    /// never a second Bot/session authority.
    public func managementTransport() async throws -> any DSHRemoteTransport {
        transport
    }

    /// Transport + main-session id captured from the same host incarnation.
    /// The attachment importer must not pair an old transport with a session
    /// recreated after a Worker restart.
    public func attachmentImportContext() async throws
        -> (transport: any DSHRemoteTransport, sessionID: String) {
        let generation = transportGeneration
        let session = try await ensureMainSessionID()
        guard generation == transportGeneration else {
            throw BotMCPError.unavailable("Worker transport changed during attachment preparation")
        }
        return (transport, session)
    }

    public func ensureMainSessionID() async throws -> String {
        try await ensureMainSession()
    }

    /// Hidden work must carry a hidden `rpcId` prefix; the parameter alone no
    /// longer decides whether the turn is hidden. There is currently no
    /// production caller.
    public func sendHiddenInteraction(_ text: String, requestId: String? = nil) async throws -> BotRemoteTurnResult {
        guard let requestId, BotTurnOrigin(rpcId: requestId).hidden else {
            throw BotMCPError.invalidRequest("hidden interaction requires a hidden request id prefix")
        }
        let sessionId = try await ensureMainSession()
        return try await runTurn(sessionId: sessionId, kind: .chat, prompt: text,
                                 requestId: requestId)
    }

    /// Subscribes one additional observer to live frames of visible main-chat
    /// turns. Every subscription is independent; the returned token removes
    /// only that observer.
    public func subscribeLiveFrames(
        _ observer: @escaping @Sendable (BotLiveTurnFrame) -> Void
    ) -> BotLiveFrameSubscription {
        let subscription = BotLiveFrameSubscription()
        liveObservers[subscription] = observer
        return subscription
    }

    public func unsubscribeLiveFrames(_ subscription: BotLiveFrameSubscription) {
        liveObservers.removeValue(forKey: subscription)
    }

    /// Observes every visible main-chat turn end, independent of live frames.
    public func subscribeTurnCompletions(
        _ observer: @escaping @Sendable (BotTurnCompletion) -> Void
    ) -> BotLiveFrameSubscription {
        let subscription = BotLiveFrameSubscription()
        completionObservers[subscription] = observer
        return subscription
    }

    public func unsubscribeTurnCompletions(_ subscription: BotLiveFrameSubscription) {
        completionObservers.removeValue(forKey: subscription)
    }

    /// Independent stream view of the same live frames. Each call gets its own
    /// subscription; cancelling the stream removes only that observer.
    public func liveFrames() -> AsyncStream<BotLiveTurnFrame> {
        let subscription = BotLiveFrameSubscription()
        let (stream, continuation) = AsyncStream<BotLiveTurnFrame>.makeStream(
            bufferingPolicy: .bufferingNewest(512))
        liveObservers[subscription] = { frame in continuation.yield(frame) }
        continuation.onTermination = { [weak self] _ in
            Task { await self?.unsubscribeLiveFrames(subscription) }
        }
        return stream
    }

    /// Backward-compatible single observer used by the existing Bot page.
    /// Subscriptions created through `subscribeLiveFrames`/`liveFrames` are
    /// unaffected; pass nil to remove only this compatibility observer.
    public func setLiveObserver(_ observer: (@Sendable (BotLiveTurnFrame) -> Void)?) {
        if let legacyLiveSubscription {
            liveObservers.removeValue(forKey: legacyLiveSubscription)
        }
        legacyLiveSubscription = nil
        guard let observer else { return }
        let subscription = BotLiveFrameSubscription()
        liveObservers[subscription] = observer
        legacyLiveSubscription = subscription
    }

    /// Delivers pending held inbox items by opening a normal visible chat turn
    /// whose prompt starts with the held block. If this Bot already has a
    /// running (or queued) chat turn, nothing is opened and the items stay
    /// pending for the next user turn.
    public func wakeWithHeldMessages() async throws {
        guard let wakeInbox else { return }
        guard !wakeInFlight else { return }
        wakeInFlight = true
        defer { wakeInFlight = false }
        let sessionId = try await ensureMainSession()
        guard coordinators[sessionId] == nil, queuedTurns[sessionId] == nil else { return }
        let pending = try await wakeInbox.items().contains { $0.state == .pending }
        guard pending else { return }
        _ = try await sendUserMessage("")
    }

    public func heldChatActionNonces(sessionID: String) -> [String: String] {
        guard sessionID == mainSessionId else { return [:] }
        return Dictionary(uniqueKeysWithValues: recentHeldChatActions.map { ($0.requestId, $0.nonce) })
    }

    public func stopMainTurn(turnID: String?) async throws {
        let sessionId = try await ensureMainSession()
        if let turnID, coordinators[sessionId] != nil,
           await runtime.currentTurnID(sessionId: sessionId) != turnID {
            throw BotMCPError.invalidRequest("stale_turn")
        }
        try await cancelTurn(sessionId: sessionId)
    }

    public func stopTaskFromUser(taskID: String) async throws -> BotTaskRecord {
        guard let state = taskStates[taskID] else { throw BotMCPError.invalidRequest("unknown_task") }
        guard state.ownerBotId == botId, state.parentKind == .chat else { throw BotMCPError.unauthorized }
        if !state.live
            || ["stopped", "completed", "failed", "interrupted"].contains(state.record.status) {
            return state.record
        }
        let generation = state.generation + 1
        taskStates[taskID]?.generation = generation
        taskStates[taskID]?.record = BotTaskRecord(
            taskId: state.record.taskId, sessionId: state.record.sessionId,
            status: "stopping", title: state.record.title,
            result: nil, partial: state.record.partial, error: nil,
            completion: state.record.completion, purpose: state.record.purpose,
            constraints: state.record.constraints, budget: state.record.budget,
            verification: state.record.verification)
        return try await performStop(taskId: taskID, generation: generation)
    }

    public func cancelMainTurn() async throws {
        try await stopMainTurn(turnID: nil)
    }

    public func runRoutine(_ request: RoutineRunRequest) async -> RoutineExecutionResult {
        guard await runtime.waitUntilRuntimeReady() else {
            return .failure(BotMCPRuntime.runtimeRecoveringMessage)
        }
        do {
            let sessionId: String
            if let resumeSessionID = request.resumeSessionID,
               try await validateRemoteSession(resumeSessionID) {
                sessionId = resumeSessionID
                routineSessions[request.routine.id] = resumeSessionID
            } else {
                sessionId = try await ensureRoutineSession(request.routine.id)
            }
            let principal = try await ensureSession(sessionId: sessionId, kind: .routine)
            if request.resumeApprovalID == nil {
                _ = try await runtime.eventWriter.append(
                    type: "routine.run_started", principal: principal,
                    data: .object([
                        "runId": .string(request.runId), "routineId": .string(request.routine.id),
                        "title": .string(request.routine.title), "attempt": .number(Double(request.attempt)),
                        "scheduledFor": .number(Double(request.startedAt)),
                    ]), eventId: "started:\(request.runId)")
            }
            let requestID = request.resumeApprovalID.map {
                "routine:\(request.runId):resume:\($0)"
            } ?? BotTurnOrigin.routineRequestId(runId: request.runId)
            let result: BotRemoteTurnResult
            do {
                result = try await runTurn(
                    sessionId: sessionId, kind: .routine, prompt: request.wake.text,
                    requestId: requestID)
            } catch {
                if let pending = await runtime.approvals.pendingApproval(sessionId: sessionId) {
                    return .waiting(approvalID: pending.approvalID, sessionID: sessionId)
                }
                if let recent = await runtime.approvals.pendingOrRecentApproval(sessionId: sessionId),
                   recent.status != .pending {
                    return .waiting(approvalID: recent.approvalID, sessionID: sessionId)
                }
                throw error
            }
            if let pending = await runtime.approvals.pendingApproval(sessionId: sessionId) {
                return .waiting(approvalID: pending.approvalID, sessionID: sessionId)
            }
            if result.status != "completed" {
                if let recent = await runtime.approvals.pendingOrRecentApproval(sessionId: sessionId),
                   recent.status != .pending {
                    return RoutineExecutionResult(
                        status: .waitingApproval,
                        approvalID: recent.approvalID, sessionID: sessionId)
                }
            }
            let completion = request.routine.completionCriteria
                .trimmingCharacters(in: .whitespacesAndNewlines)
            var verification: BotVerification?
            if result.status == "completed", !completion.isEmpty {
                let constraints = request.routine.constraints
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                verification = await verify(
                    subjectKind: "routine", subjectId: request.routine.id,
                    subjectSessionId: sessionId, title: request.routine.title,
                    status: "succeeded", taskId: nil,
                    routineId: request.routine.id, runId: request.runId,
                    completion: completion, purpose: nil,
                    constraints: constraints.isEmpty ? [] : [constraints],
                    budgetMs: Int(request.timeoutMs), doerRefs: result.recordRefs)
            }
            let baseReply = RoutineWakeBuilder.normalizeReply(result.text)
            var replyText = baseReply.quiet ? "" : baseReply.text
            if let verification, verification.verdict != .passed {
                let label = verification.verdict == .failed ? "验证未通过" : "验证不确定"
                let summary = String(verification.summary
                    .prefix(BotVerificationPolicy.maximumSummaryCharacters))
                replyText = replyText.isEmpty
                    ? "\(label)：\(summary)"
                    : "\(label)：\(summary)\n\(replyText)"
            }
            let reply = RoutineWakeBuilder.normalizeReply(replyText)
            var finishedData: [String: BotJSONValue] = [
                "runId": .string(request.runId), "routineId": .string(request.routine.id),
                "title": .string(request.routine.title), "attempt": .number(Double(request.attempt)),
                "status": .string(result.status), "text": .string(reply.text),
                "quiet": .bool(reply.quiet), "delivery": .string(request.routine.delivery.rawValue),
            ]
            if let verification {
                finishedData["verification"] = verification.jsonValue
            }
            _ = try await runtime.eventWriter.append(
                type: "routine.run_finished", principal: principal,
                data: .object(finishedData), eventId: "finished:\(request.runId)")
            if result.status == "completed" {
                return .success(reply.text, quiet: reply.quiet)
            }
            return RoutineExecutionResult(
                status: result.status == "cancelled" ? .cancelled : .failed,
                text: result.text, error: result.error ?? "routine turn failed")
        } catch {
            return .failure(String(describing: error))
        }
    }

    public func cancelRoutine(_ cancellation: RoutineCancellation) async -> RoutineCancellationResult {
        guard let sessionId = routineSessions[cancellation.routineId] else {
            return RoutineCancellationResult(cancelled: false, reason: "routine session is not active")
        }
        do {
            try await cancelTurn(sessionId: sessionId)
            return RoutineCancellationResult(cancelled: true)
        } catch {
            return RoutineCancellationResult(cancelled: false, reason: String(describing: error))
        }
    }

    public func start(request: BotTaskRequest) async throws -> BotTaskRecord {
        let authorization = try BotTaskAuthorization.resolve(
            requestedDirectories: [], workspaceRoot: botRoot())
        return try await start(request: request, authorization: authorization)
    }

    /// Authorized Task dispatch. The requested subset is resolved against this
    /// Bot's workspace root, narrowed to the parent task's own subset when the
    /// caller is a task, persisted with the durable record and baked into the
    /// child session's principal capabilities before any prompt is sent.
    public func start(request: BotTaskRequest,
                      authorization requested: BotTaskAuthorization) async throws -> BotTaskRecord {
        let authorization = try resolveAuthorization(requested, parent: request.parent)
        let taskId = "task-\(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(12))"
        let sessionId = try await createSession(
            kind: .task, capabilities: authorization.capabilities)
        let record = BotTaskRecord(
            taskId: taskId, sessionId: sessionId, status: "running", title: request.title,
            result: nil, partial: "", completion: request.completion.isEmpty ? nil : request.completion,
            purpose: request.purpose, constraints: request.constraints, budget: request.budget)
        let state = TaskState(
            ownerBotId: request.parent.principal.botId,
            ownerSessionId: request.parent.sessionId,
            ownerIncarnation: request.parent.principal.incarnation,
            parentKind: request.parent.principal.kind,
            title: request.title, prompt: request.prompt,
            asynchronous: request.asynchronous, timeoutMs: request.timeoutMs,
            completion: request.completion, purpose: request.purpose,
            constraints: request.constraints, budget: request.budget,
            authorization: authorization,
            record: record, generation: 1, work: nil, stopWork: nil,
            live: true, wakeDelivered: false, waitingApprovalID: nil)
        taskStates[taskId] = state
        // Durability precedes work: a crash after this event leaves an
        // interrupted task the next process can report, never an orphan.
        do {
            try await persistTask(taskId: taskId, type: "task.created", eventId: "created:\(taskId)")
        } catch {
            taskStates.removeValue(forKey: taskId)
            throw error
        }
        if request.asynchronous {
            let work = Task { try await self.executeTask(taskId: taskId, generation: 1) }
            taskStates[taskId]?.work = work
            return record
        }
        return try await executeTask(taskId: taskId, generation: 1)
    }

    /// The resolved subset stored with one task. Used by `AwaitTask` so the
    /// parent sees the same capabilities it was told at dispatch time.
    public func authorization(taskId: String,
                              parent: BotResolvedToolCall) async throws -> BotTaskAuthorization? {
        guard let state = try await ownedTask(taskId: taskId, parent: parent) else {
            throw BotMCPError.invalidRequest("unknown task: \(taskId)")
        }
        return state.authorization
    }

    private func resolveAuthorization(_ requested: BotTaskAuthorization,
                                      parent: BotResolvedToolCall) throws -> BotTaskAuthorization {
        var resolved = try BotTaskAuthorization.resolve(
            requestedDirectories: requested.allowedWriteDirectories,
            workspaceRoot: botRoot(),
            canNetworkWrite: false, canDelegateTasks: false)
        guard parent.principal.kind == .task,
              let parentAuthorization = BotTaskAuthorization.from(
                capabilities: parent.principal.capabilities) else {
            return resolved
        }
        // A task child can only narrow its own write scope; delegation is
        // rejected by BotMCPRuntime before this path can run in this revision.
        let narrowed = resolved.allowedWriteDirectories.filter { directory in
            parentAuthorization.allowedWriteDirectories.contains { allowed in
                directory == allowed || directory.hasPrefix(allowed + "/")
            }
        }
        resolved = try BotTaskAuthorization.resolve(
            requestedDirectories: narrowed.isEmpty
                ? parentAuthorization.allowedWriteDirectories : narrowed,
            workspaceRoot: resolved.workspaceRoot,
            canNetworkWrite: parentAuthorization.canNetworkWrite,
            canDelegateTasks: false)
        return resolved
    }

    /// The doer sees the same terminal contract the verifier will check. The
    /// verifier never receives the doer's later self-report.
    static func taskContractPrompt(completion: String, purpose: String?,
                                   constraints: [String], budgetMs: Int) -> String {
        var lines = ["<task_contract>"]
        lines.append("budget_ms: \(budgetMs)")
        if !completion.isEmpty {
            lines.append("completion:")
            lines.append(HeldMessages.escapedHeldField(completion))
        }
        if let purpose, !purpose.isEmpty {
            lines.append("purpose:")
            lines.append(HeldMessages.escapedHeldField(purpose))
        }
        if !constraints.isEmpty {
            lines.append("constraints:")
            lines.append(contentsOf: constraints.map { "- \(HeldMessages.escapedHeldField($0))" })
        }
        if !completion.isEmpty {
            lines.append("Finish only when the completion condition is true. A separate read-only verifier will re-check the artifacts and raw records; your own summary is not evidence.")
        }
        lines.append("</task_contract>")
        return lines.joined(separator: "\n")
    }

    static func authorizationPrompt(_ authorization: BotTaskAuthorization) -> String {
        let escapedRoot = HeldMessages.escapedHeldField(authorization.workspaceRoot)
        let directories = authorization.allowedWriteDirectories
            .map(HeldMessages.escapedHeldField).joined(separator: ", ")
        return """
        <task_authorization>
        workspace_root: \(escapedRoot)
        allowed_write_directories: \(directories)
        write_outside_workspace: \(authorization.canWriteOutsideWorkspace)
        network_write: \(authorization.canNetworkWrite)
        delegate_tasks: \(authorization.canDelegateTasks)
        </task_authorization>
        """
    }

    /// Waits for the *record* to settle, never for the work task that also
    /// delivers the parent wake. The doer turn, verification and the hidden
    /// wake are one work task; waiting for its value made a completed task look
    /// running until the wake turn finished, and made `timeout_ms` ineffective.
    /// A settled record returns immediately (including when it settled before
    /// this wait registered); a still-running task returns its running record
    /// at the caller's deadline.
    public func await(taskId: String, timeoutMs: Int, parent: BotResolvedToolCall) async throws -> BotTaskRecord {
        guard let state = try await ownedTask(taskId: taskId, parent: parent) else {
            throw BotMCPError.invalidRequest("unknown task: \(taskId)")
        }
        let initial = taskStates[taskId]?.record ?? state.record
        if Self.isTerminalTaskStatus(initial.status) { return initial }
        let deadline = Date().addingTimeInterval(Double(max(0, timeoutMs)) / 1_000)
        while Date() < deadline {
            try? await Task.sleep(nanoseconds: 20_000_000)
            if Task.isCancelled { break }
            guard let current = taskStates[taskId]?.record else { return state.record }
            if Self.isTerminalTaskStatus(current.status) { return current }
        }
        return taskStates[taskId]?.record ?? state.record
    }

    /// Statuses `AwaitTask` may return. `running`/`stopping` are still live;
    /// `waiting_approval` is a terminal answer for this read because the task
    /// is parked until the durable approval decision arrives.
    private static func isTerminalTaskStatus(_ status: String) -> Bool {
        switch status {
        case "completed", "failed", "stopped", "interrupted", "denied", "waiting_approval":
            return true
        default:
            return false
        }
    }

    public func stop(taskId: String, parent: BotResolvedToolCall) async throws -> BotTaskRecord {
        guard let state = try await ownedTask(taskId: taskId, parent: parent) else {
            throw BotMCPError.invalidRequest("unknown task: \(taskId)")
        }
        if let stopWork = state.stopWork { return try await stopWork.value }
        let waitingApproval = state.record.status == "waiting_approval"
        if ["stopped", "completed", "failed", "interrupted", "denied"].contains(state.record.status)
            || (!state.live && !waitingApproval) { return state.record }
        let generation = state.generation + 1
        taskStates[taskId]?.generation = generation
        taskStates[taskId]?.record = BotTaskRecord(
            taskId: state.record.taskId, sessionId: state.record.sessionId,
            status: "stopping", title: state.record.title,
            result: nil, partial: state.record.partial, error: nil,
            completion: state.record.completion, purpose: state.record.purpose,
            constraints: state.record.constraints, budget: state.record.budget,
            verification: state.record.verification)
        let work = Task { try await self.performStop(taskId: taskId, generation: generation) }
        taskStates[taskId]?.stopWork = work
        let stopped = try await work.value
        if let approvalID = state.waitingApprovalID {
            _ = await runtime.approvals.cancelPersistent(
                approvalId: approvalID, reason: "task_stopped")
        }
        return stopped
    }

    private func performStop(taskId: String, generation: Int) async throws -> BotTaskRecord {
        guard let state = taskStates[taskId], state.generation == generation else {
            throw BotMCPError.invalidRequest("unknown task")
        }
        try await cancelTurn(sessionId: state.record.sessionId, includeQueued: true)
        state.work?.cancel()
        if let work = state.work { _ = try? await work.value }
        let stopped = BotTaskRecord(
            taskId: state.record.taskId, sessionId: state.record.sessionId,
            status: "stopped", title: state.record.title,
            result: nil, partial: state.record.partial, error: nil,
            completion: state.record.completion, purpose: state.record.purpose,
            constraints: state.record.constraints, budget: state.record.budget,
            verification: state.record.verification)
        if taskStates[taskId]?.generation == generation {
            taskStates[taskId]?.record = stopped
            taskStates[taskId]?.work = nil
            taskStates[taskId]?.stopWork = nil
            taskStates[taskId]?.live = false
            try? await persistTask(taskId: taskId, type: "task.updated",
                                   eventId: "persisted:stopped:\(taskId)")
            let principal = try await ensureSession(sessionId: stopped.sessionId, kind: .task)
            _ = try await runtime.eventWriter.append(
                type: "task.settled", principal: principal, data: stopped.jsonValue,
                eventId: "settled:\(taskId)")
        }
        return stopped
    }

    private func executeTask(taskId: String, generation: Int,
                             resumeApprovalID: String? = nil) async throws -> BotTaskRecord {
        guard let state = taskStates[taskId], state.generation == generation,
              state.record.status == "running" else {
            return taskStates[taskId]?.record ?? BotTaskRecord(
                taskId: taskId, sessionId: "", status: "stopped", title: "")
        }
        do {
            var resume = ""
            if let resumeApprovalID {
                resume = "\n\n[approval_resume] The user approved the pending \(resumeApprovalID) approval. "
                    + "Continue this task from where it stopped. Do not repeat side effects that already happened."
            }
            let prompt = Self.authorizationPrompt(state.authorization)
                + "\n\n" + Self.taskContractPrompt(
                    completion: state.completion, purpose: state.purpose,
                    constraints: state.constraints,
                    budgetMs: state.budget?.maxDurationMs ?? state.timeoutMs)
                + resume
                + "\n\n" + state.prompt
            let requestID = resumeApprovalID.map {
                "task-turn:\(taskId):approval:\($0)"
            } ?? BotTurnOrigin.taskTurnRequestId(taskId: taskId)
            let turn = try await runTurn(
                sessionId: state.record.sessionId, kind: .task,
                prompt: prompt, requestId: requestID)
            guard let current = taskStates[taskId], current.generation == generation,
                  current.record.status == "running" else {
                return taskStates[taskId]?.record ?? state.record
            }
            if let parked = await parkForApprovalIfNeeded(
                taskId: taskId, generation: generation, state: state, partial: turn.text) {
                return parked
            }
            if turn.status == "interrupted" {
                return await markTaskInterrupted(
                    taskId: taskId, generation: generation,
                    state: taskStates[taskId] ?? state, partial: turn.text)
            }
            let completed = turn.status == "completed"
            var verification: BotVerification?
            // P26 §2.8: every async Task with a completion condition is
            // verified once on completion, regardless of which session
            // delegated it. Only the parent wake below stays chat-specific.
            if completed, !state.completion.isEmpty, state.asynchronous {
                verification = await verify(
                    subjectKind: "task", subjectId: taskId,
                    subjectSessionId: state.record.sessionId,
                    title: state.title, status: "completed",
                    taskId: taskId, routineId: nil, runId: nil,
                    completion: state.completion, purpose: state.purpose,
                    constraints: state.constraints,
                    budgetMs: (state.budget?.maxDurationMs ?? state.timeoutMs),
                    doerRefs: turn.recordRefs)
            }
            let record = BotTaskRecord(
                taskId: taskId, sessionId: state.record.sessionId,
                status: completed ? "completed" : "failed", title: state.record.title,
                result: completed ? turn.text : nil,
                partial: turn.text, error: completed ? nil : turn.error ?? "task turn failed",
                completion: state.record.completion, purpose: state.record.purpose,
                constraints: state.record.constraints, budget: state.record.budget,
                verification: verification)
            taskStates[taskId]?.record = record
            taskStates[taskId]?.work = nil
            taskStates[taskId]?.live = false
            try? await persistTask(taskId: taskId, type: "task.updated",
                                   eventId: "persisted:settled:\(taskId)")
            let principal = try await ensureSession(sessionId: record.sessionId, kind: .task)
            _ = try await runtime.eventWriter.append(
                type: "task.settled", principal: principal, data: record.jsonValue,
                eventId: "settled:\(taskId)")
            if state.asynchronous, state.parentKind == .chat,
               taskStates[taskId]?.generation == generation {
                let title = HeldMessages.escapedHeldField(state.title)
                let status = HeldMessages.escapedHeldField(record.status)
                let escapedTaskID = HeldMessages.escapedHeldField(taskId)
                let body: String
                if let verification {
                    body = Self.verificationWakeBody(
                        verification, title: state.title, status: record.status,
                        taskID: taskId)
                } else {
                    let excerpt = HeldMessages.escapedHeldField(String(turn.text.prefix(1_200)))
                    body = "\(title) | \(status) | \(escapedTaskID)\n\(excerpt)"
                }
                let prompt = "[SAND_HIDDEN_PROMPT][subagent]\n\(body)"
                let wakeSessionId = await parentWakeSessionId(for: state)
                _ = try await runTurn(
                    sessionId: wakeSessionId, kind: .chat, prompt: prompt,
                    requestId: BotTurnOrigin.taskSettledRequestId(taskId: taskId))
            }
            return record
        } catch {
            guard let current = taskStates[taskId], current.generation == generation,
                  current.record.status == "running" else {
                return taskStates[taskId]?.record ?? state.record
            }
            if let parked = await parkForApprovalIfNeeded(
                taskId: taskId, generation: generation, state: state,
                partial: state.record.partial) {
                return parked
            }
            // A deliberate host park replaces the Worker under an open turn.
            // The follow EOF / transport close is expected: the Task is
            // interrupted and wakes its parent once, never failed.
            if hostParkExpected {
                return await markTaskInterrupted(
                    taskId: taskId, generation: generation, state: current,
                    partial: current.record.partial)
            }
            let record = BotTaskRecord(
                taskId: taskId, sessionId: state.record.sessionId,
                status: "failed", title: state.record.title,
                result: nil, partial: nil, error: String(describing: error),
                completion: state.record.completion, purpose: state.record.purpose,
                constraints: state.record.constraints, budget: state.record.budget,
                verification: state.record.verification)
            taskStates[taskId]?.record = record
            taskStates[taskId]?.work = nil
            taskStates[taskId]?.live = false
            try? await persistTask(taskId: taskId, type: "task.updated",
                                   eventId: "persisted:failed:\(taskId)")
            return record
        }
    }

    /// One interrupt transition shared by the deliberate-park path. The
    /// record is durable before the wake is queued; `wakeDelivered` stays
    /// false until `deliverInterruptedTaskWakes` actually lands the hidden
    /// turn in the (possibly new) main session.
    @discardableResult
    private func markTaskInterrupted(taskId: String, generation: Int,
                                     state: TaskState, partial: String?)
        async -> BotTaskRecord {
        guard taskStates[taskId]?.generation == generation,
              taskStates[taskId]?.record.status == "running" else {
            return taskStates[taskId]?.record ?? state.record
        }
        let record = BotTaskRecord(
            taskId: taskId, sessionId: state.record.sessionId,
            status: "interrupted", title: state.record.title,
            result: nil, partial: partial ?? state.record.partial,
            error: "worker_restarted", completion: state.record.completion,
            purpose: state.record.purpose, constraints: state.record.constraints,
            budget: state.record.budget, verification: state.record.verification)
        taskStates[taskId]?.record = record
        taskStates[taskId]?.generation = generation + 1
        taskStates[taskId]?.work = nil
        taskStates[taskId]?.stopWork = nil
        taskStates[taskId]?.live = false
        try? await persistTask(taskId: taskId, type: "task.updated",
                               eventId: "persisted:interrupted:\(taskId)")
        if state.asynchronous, state.parentKind == .chat, !state.wakeDelivered,
           !interruptedTaskWakes.contains(taskId) {
            interruptedTaskWakes.append(taskId)
        }
        return record
    }

    // MARK: - Durable approval parking / resume

    /// A task turn that ended while a durable approval is pending stops in
    /// place: its record becomes `waiting_approval` and no settlement/parent
    /// wake is written. The approval decision later resumes the same session or
    /// closes it as denied.
    private func parkForApprovalIfNeeded(taskId: String, generation: Int,
                                         state: TaskState,
                                         partial: String?) async -> BotTaskRecord? {
        guard taskStates[taskId]?.generation == generation,
              taskStates[taskId]?.record.status == "running" else {
            return taskStates[taskId]?.record
        }
        let pending = await runtime.approvals.pendingApproval(
            sessionId: state.record.sessionId)
        let sessionID = state.record.sessionId
        let early = earlyApprovalDecisions.removeValue(forKey: sessionID)
        guard pending != nil || early != nil else { return nil }
        let approvalID = pending?.approvalID ?? early!.approvalID
        let record = BotTaskRecord(
            taskId: taskId, sessionId: sessionID,
            status: "waiting_approval", title: state.record.title,
            result: nil, partial: partial ?? state.record.partial,
            error: "approval_pending",
            completion: state.record.completion, purpose: state.record.purpose,
            constraints: state.record.constraints, budget: state.record.budget,
            verification: state.record.verification)
        taskStates[taskId]?.record = record
        taskStates[taskId]?.generation = generation + 1
        taskStates[taskId]?.work = nil
        taskStates[taskId]?.live = false
        taskStates[taskId]?.waitingApprovalID = approvalID
        try? await persistTask(taskId: taskId, type: "task.updated",
                               eventId: "persisted:waiting-approval:\(taskId)")
        if let early {
            await applyApprovalToTask(taskId: taskId, notice: early)
        }
        return taskStates[taskId]?.record ?? record
    }

    private func taskPrincipal(_ state: TaskState) -> BotGatewayPrincipal {
        sessions[state.record.sessionId]?.principal ?? BotGatewayPrincipal(
            botId: state.ownerBotId, sessionId: state.record.sessionId,
            kind: .task, expiresAt: Int64.max, incarnation: state.ownerIncarnation)
    }

    /// One terminal decision for the task that owns this session. A decision
    /// that lands while the turn is still finishing is remembered and applied
    /// by `parkForApprovalIfNeeded`.
    public func approvalResolved(_ notice: BotApprovalResolutionNotice) async {
        if let match = taskStates.first(where: {
            $0.value.record.sessionId == notice.principal.sessionId
        }) {
            let taskId = match.key
            if match.value.record.status == "waiting_approval" {
                await applyApprovalToTask(taskId: taskId, notice: notice)
            } else if match.value.record.status == "running" {
                earlyApprovalDecisions[notice.principal.sessionId] = notice
            }
            return
        }
        if let routineApprovalHandler {
            await routineApprovalHandler(notice)
        } else {
            pendingRoutineNotices.append(notice)
        }
    }

    /// The `/v1/http` exit returned 403 because this write became a durable
    /// todo. Stop the turn after the response has shipped so the task parks in
    /// one deterministic place.
    public func approvalBecamePending(_ state: BotDurableApprovalState) async {
        let sessionID = state.principal.sessionId
        let relevant = taskStates.values.contains {
            $0.record.sessionId == sessionID
                && ($0.record.status == "running" || $0.record.status == "stopping")
        } || routineSessions.values.contains(sessionID)
            || coordinators[sessionID] != nil
            || queuedTurns[sessionID] != nil
        guard relevant else { return }
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 250_000_000)
            try? await self?.cancelTurn(sessionId: sessionID, includeQueued: true)
        }
    }

    private func applyApprovalToTask(taskId: String,
                                     notice: BotApprovalResolutionNotice) async {
        guard let state = taskStates[taskId] else { return }
        guard state.record.status == "waiting_approval" else {
            if state.record.status == "running" {
                earlyApprovalDecisions[state.record.sessionId] = notice
            }
            return
        }
        if notice.allowed {
            await resumeTask(taskId: taskId, state: state, approvalID: notice.approvalID)
        } else {
            await finishDeniedTask(taskId: taskId, state: state, notice: notice)
        }
    }

    private func resumeTask(taskId: String, state: TaskState, approvalID: String) async {
        guard var current = taskStates[taskId],
              current.record.status == "waiting_approval" else { return }
        let record = BotTaskRecord(
            taskId: taskId, sessionId: current.record.sessionId,
            status: "running", title: current.record.title,
            result: nil, partial: current.record.partial, error: nil,
            completion: current.record.completion, purpose: current.record.purpose,
            constraints: current.record.constraints, budget: current.record.budget,
            verification: current.record.verification)
        current.record = record
        current.generation += 1
        current.live = true
        current.waitingApprovalID = nil
        taskStates[taskId] = current
        let generation = current.generation
        try? await persistTask(taskId: taskId, type: "task.updated",
                               eventId: "persisted:resumed:\(taskId)")
        if let principal = try? await ensureSession(
            sessionId: record.sessionId, kind: .task) {
            _ = try? await runtime.eventWriter.append(
                type: "task.resumed", principal: principal,
                data: .object([
                    "task_id": .string(taskId),
                    "sessionId": .string(record.sessionId),
                    "status": .string("running"),
                    "approvalID": .string(approvalID),
                    "resumedAt": .number(Double(now())),
                ]),
                eventId: "resumed:\(taskId)")
        }
        let work = Task {
            try await self.executeTask(
                taskId: taskId, generation: generation,
                resumeApprovalID: approvalID)
        }
        taskStates[taskId]?.work = work
    }

    private func finishDeniedTask(taskId: String, state: TaskState,
                                  notice: BotApprovalResolutionNotice) async {
        guard var current = taskStates[taskId],
              current.record.status == "waiting_approval" else { return }
        let cancelled = notice.cancelled
        let error = cancelled ? "approval_cancelled"
            : notice.expired ? "approval_expired" : "approval_denied"
        let record = BotTaskRecord(
            taskId: taskId, sessionId: current.record.sessionId,
            status: cancelled ? "stopped" : "denied", title: current.record.title,
            result: nil, partial: current.record.partial, error: error,
            completion: current.record.completion, purpose: current.record.purpose,
            constraints: current.record.constraints, budget: current.record.budget,
            verification: current.record.verification)
        current.record = record
        current.generation += 1
        current.live = false
        current.work = nil
        current.waitingApprovalID = nil
        taskStates[taskId] = current
        try? await persistTask(taskId: taskId, type: "task.updated",
                               eventId: "persisted:denied:\(taskId)")
        if let principal = try? await ensureSession(
            sessionId: record.sessionId, kind: .task) {
            _ = try? await runtime.eventWriter.append(
                type: "task.settled", principal: principal, data: record.jsonValue,
                eventId: "settled:\(taskId)")
        }
        guard !cancelled, current.asynchronous,
              current.parentKind == .chat, !current.wakeDelivered else { return }
        let title = HeldMessages.escapedHeldField(current.title)
        let taskID = HeldMessages.escapedHeldField(taskId)
        let detail = HeldMessages.escapedHeldField(error)
        let prompt = "[SAND_HIDDEN_PROMPT][subagent]\n"
            + "\(title) | denied | \(taskID)\n"
            + "用户没有批准待确认的操作（\(detail)）。任务已经结束，没有执行。"
            + "请如实告诉用户这次任务被拒绝了，不要把它说成已完成。"
        do {
            let wakeSessionId = await parentWakeSessionId(for: current)
            _ = try await runTurn(
                sessionId: wakeSessionId, kind: .chat, prompt: prompt,
                requestId: "task-settled:\(taskId):approval:\(notice.approvalID)")
            taskStates[taskId]?.wakeDelivered = true
            try? await persistTask(taskId: taskId, type: "task.updated",
                                   eventId: "persisted:denied-wake:\(taskId)")
        } catch {
            // The durable task record already says denied; a failed parent wake
            // must not turn it back into a successful or completed task.
        }
    }

    /// Startup reconciliation: a restored `waiting_approval` task applies any
    /// decision that was already durable when the process died.
    public func reconcileWaitingApprovals() async {
        for (taskId, state) in taskStates where state.record.status == "waiting_approval" {
            var approvalID = state.waitingApprovalID
            if approvalID == nil {
                if let pending = await runtime.approvals.pendingApproval(
                    sessionId: state.record.sessionId) {
                    approvalID = pending.approvalID
                    taskStates[taskId]?.waitingApprovalID = approvalID
                }
            }
            guard let approvalID else { continue }
            let status = await runtime.approvals.durableStatus(approvalId: approvalID)
            let notice = BotApprovalResolutionNotice(
                approvalID: approvalID, principal: taskPrincipal(state),
                allowed: status == .allowed,
                expired: status == .expired,
                cancelled: status == .cancelled,
                decision: status == .allowed ? .allowOnce
                    : status == .unknown || status == .pending ? nil : .deny,
                decidedAt: now())
            switch status {
            case .allowed, .denied, .expired, .cancelled:
                await applyApprovalToTask(taskId: taskId, notice: notice)
            case .pending, .unknown:
                continue
            }
        }
    }

    /// The live main session that replaced `ownerSessionId` after an erasure
    /// epoch switch. A Task keeps the session that delegated it; only a
    /// replaced main chat makes that session unreachable.
    private func currentMainSessionRouting(replacing ownerSessionId: String) async -> String? {
        guard mainSessionEpochs.contains(ownerSessionId) else { return nil }
        let current: String?
        if let mainSessionId {
            current = mainSessionId
        } else {
            current = (try? await latestMainSessionEvent())?.sessionId
        }
        guard let current, current != ownerSessionId else { return nil }
        return current
    }

    /// The single destination for a Task's parent wake. A chat parent that was
    /// replaced by an erasure epoch switch follows the Bot's current main
    /// session; every other Task keeps its recorded owner.
    private func parentWakeSessionId(for state: TaskState) async -> String {
        guard state.parentKind == .chat, state.ownerBotId == botId else {
            return state.ownerSessionId
        }
        return await currentMainSessionRouting(replacing: state.ownerSessionId)
            ?? state.ownerSessionId
    }

    private func ownedTask(taskId: String,
                           parent: BotResolvedToolCall) async throws -> TaskState? {
        guard let state = taskStates[taskId] else { return nil }
        guard state.ownerBotId == parent.principal.botId else {
            throw BotMCPError.unauthorized
        }
        if state.ownerSessionId != parent.sessionId {
            // A main-chat epoch switch archives the session that delegated the
            // Task. Its successor main chat inherits reads/stops; no other
            // session does.
            guard state.parentKind == .chat,
                  parent.principal.kind == .chat else {
                throw BotMCPError.unauthorized
            }
            guard await currentMainSessionRouting(replacing: state.ownerSessionId)
                    == parent.sessionId else {
                throw BotMCPError.unauthorized
            }
            return state
        }
        // A live call is bound to the exact session incarnation. A persisted
        // record may outlive its incarnation; the same bot+session may still
        // read or stop it (and the interrupted status is explicit).
        if state.live, state.ownerIncarnation != parent.principal.incarnation {
            throw BotMCPError.unauthorized
        }
        return state
    }

    // MARK: - Durable task records

    /// Hides the Worker restart from `AwaitTask`/`StopSubagent`: every task
    /// that was running in the replaced process becomes an explicit
    /// `interrupted` record, and one parent wake is queued per asynchronous
    /// chat task. Terminal records survive too, so a restart never turns an
    /// existing task id into `unauthorized`.
    public func workerRestarted() async {
        // The replaced Worker lost every in-memory session credential. Keep the
        // host-side issue/principal pair and re-claim it before the next turn.
        claimGeneration &+= 1
        let live = taskStates.filter { $0.value.live }
        for (taskId, state) in live {
            state.work?.cancel()
            state.stopWork?.cancel()
            let record = BotTaskRecord(
                taskId: state.record.taskId, sessionId: state.record.sessionId,
                status: "interrupted", title: state.record.title,
                result: nil, partial: state.record.partial, error: "worker_restarted",
                completion: state.record.completion, purpose: state.record.purpose,
                constraints: state.record.constraints, budget: state.record.budget,
                verification: state.record.verification)
            taskStates[taskId]?.record = record
            taskStates[taskId]?.generation = state.generation + 1
            taskStates[taskId]?.work = nil
            taskStates[taskId]?.stopWork = nil
            taskStates[taskId]?.live = false
            try? await persistTask(taskId: taskId, type: "task.updated",
                                   eventId: "persisted:interrupted:\(taskId)")
            if state.asynchronous, state.parentKind == .chat, !state.wakeDelivered,
               !interruptedTaskWakes.contains(taskId) {
                interruptedTaskWakes.append(taskId)
            }
        }
        // `waiting_approval` tasks are not live work and must survive the
        // restart. Reconcile them against decisions that were already durable.
        await reconcileWaitingApprovals()
    }

    /// Marks the start of a deliberate host park. A `session/follow` stream
    /// that ends while this flag is set is an expected interruption, not a
    /// task failure. The epoch eraser sets it around its own park/start.
    public func beginHostPark() {
        hostParkExpected = true
    }

    /// Ends the deliberate-park window. Called after the replacement Worker is
    /// attached and the main session has resumed.
    public func endHostPark() {
        hostParkExpected = false
    }

    /// Delivers the single hidden wake for each task interrupted by a Worker
    /// restart. The prompt id is derived from the task id, so a crash between
    /// the turn and the wake marker makes the next attempt idempotent.
    @discardableResult
    public func deliverInterruptedTaskWakes() async -> Int {
        guard !interruptedTaskWakes.isEmpty else { return 0 }
        var delivered = 0
        for taskId in interruptedTaskWakes {
            guard let state = taskStates[taskId],
                  state.record.status == "interrupted", !state.wakeDelivered else {
                interruptedTaskWakes.removeAll { $0 == taskId }
                continue
            }
            let title = HeldMessages.escapedHeldField(state.title)
            let escapedTaskID = HeldMessages.escapedHeldField(taskId)
            let prompt = "[SAND_HIDDEN_PROMPT][subagent]\n"
                + "\(title) | interrupted | \(escapedTaskID)\n"
                + "App 重启时中断了这个任务，结果还不完整。"
            do {
                let wakeSessionId = await parentWakeSessionId(for: state)
                let result = try await runTurn(
                    sessionId: wakeSessionId, kind: .chat, prompt: prompt,
                    requestId: BotTurnOrigin.taskInterruptedRequestId(taskId: taskId))
                guard result.status == "completed" else { continue }
                taskStates[taskId]?.wakeDelivered = true
                try? await persistTask(taskId: taskId, type: "task.updated",
                                       eventId: "persisted:wake:\(taskId)")
                interruptedTaskWakes.removeAll { $0 == taskId }
                delivered += 1
            } catch {
                continue
            }
        }
        return delivered
    }

    // MARK: - Independent verification (P26 §2.8)

    /// Run one read-only verifier session and record its conclusion. Every
    /// failure path becomes `uncertain`; the model can never self-certify a
    /// passed verdict through a malformed response or an invented reference.
    private func verify(subjectKind: String, subjectId: String, subjectSessionId: String,
                        title: String, status: String, taskId: String?,
                        routineId: String?, runId: String?,
                        completion: String, purpose: String?, constraints: [String],
                        budgetMs: Int, doerRefs: [String]) async -> BotVerification {
        let startedAt = now()
        let verificationId = "verification-\(UUID().uuidString.lowercased())"
        let budgetLimit = BotVerificationPolicy.verifierLimitMs(subjectBudgetMs: budgetMs)
        let verifierSession: String
        do {
            verifierSession = try await createSession(kind: .verifier)
        } catch {
            return BotVerification(
                verdict: .uncertain,
                summary: "the verifier session could not be created",
                refs: [], unverified: ["Verifier session unavailable"],
                budget: BotVerificationPolicy.budget(
                    subjectBudgetMs: budgetMs, usedMs: max(0, Int(now() - startedAt))),
                output: "unavailable")
        }

        func finish(_ verification: BotVerification) async -> BotVerification {
            let used = max(0, Int(now() - startedAt))
            var result = verification
            if result.budget.usedMs != used || result.budget.exceeded {
                result.budget = BotVerificationBudget(
                    limitMs: budgetLimit, usedMs: max(used, result.budget.usedMs),
                    exceeded: result.budget.exceeded || used > budgetLimit)
                if result.budget.exceeded, result.verdict == .passed {
                    result.verdict = .uncertain
                    result.output = "budget_exceeded"
                    result.summary = "the verifier budget was exceeded before the evidence was complete"
                    if result.unverified.isEmpty {
                        result.unverified = ["Verification budget exceeded"]
                    }
                }
            }
            var data: [String: BotJSONValue] = [
                "verificationId": .string(verificationId),
                "subjectKind": .string(subjectKind),
                "subjectId": .string(subjectId),
                "subjectSessionId": .string(subjectSessionId),
                "title": .string(String(title.prefix(BotVerificationPolicy.maximumSubjectTitleCharacters))),
                "status": .string(status),
                "verification": result.jsonValue,
                "createdAt": .number(Double(now())),
            ]
            if let taskId { data["task_id"] = .string(taskId) }
            if let routineId { data["routine_id"] = .string(routineId) }
            if let runId { data["runId"] = .string(runId) }
            if let principal = try? await ensureSession(sessionId: verifierSession, kind: .verifier) {
                _ = try? await runtime.eventWriter.append(
                    type: "verification.reported", principal: principal,
                    data: .object(data),
                    eventId: "verification:\(verificationId)")
            }
            return result
        }

        let emptyBudget = BotVerificationPolicy.budget(
            subjectBudgetMs: budgetMs, usedMs: max(0, Int(now() - startedAt)))
        // Session-log refs can briefly lag materialization. Durable events for
        // the doer session are already committed by the time it settled, so
        // include them as additional record:// evidence for the verifier.
        var refs = doerRefs
        // P26 §2.9: evidence is the subject session's NEWEST events. Reading a
        // single oldest-1000 page hid every event of a new session; page the
        // whole durable log and keep a bounded tail of that one session.
        if let eventRefs = try? await BotVerifierEvidence.latestRefs(
            in: runtime.store, subjectSessionId: subjectSessionId, limit: 4) {
            refs.append(contentsOf: eventRefs)
        }
        refs = Array(refs.suffix(12))
        guard !refs.isEmpty else {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the doer turn produced no readable record references",
                refs: [], unverified: ["No doer record references were available"],
                budget: emptyBudget, output: "unavailable"))
        }
        let prompt = BotVerifierPrompt.build(
            subjectKind: subjectKind, subjectId: subjectId,
            completion: completion, purpose: purpose, constraints: constraints,
            refs: refs, subjectSessionId: subjectSessionId)
        let work = Task {
            try await self.runTurn(
                sessionId: verifierSession, kind: .verifier,
                prompt: prompt,
                requestId: BotTurnOrigin.taskTurnRequestId(taskId: "verifier-\(verificationId)"))
        }
        let completed = await waitForVerifierTurn(work, timeoutMs: budgetLimit)
        guard completed else {
            try? await cancelTurn(sessionId: verifierSession, includeQueued: true)
            work.cancel()
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier did not finish within its budget",
                refs: [], unverified: ["Verification timed out"],
                budget: BotVerificationBudget(
                    limitMs: budgetLimit, usedMs: budgetLimit, exceeded: true),
                output: "budget_exceeded"))
        }
        let turn: BotRemoteTurnResult
        do {
            turn = try await work.value
        } catch {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier turn failed: \(String(describing: error))",
                refs: [], unverified: ["Verifier turn failed"],
                budget: emptyBudget, output: "unavailable"))
        }
        let used = max(0, Int(now() - startedAt))
        let budget = BotVerificationPolicy.budget(subjectBudgetMs: budgetMs, usedMs: used)
        if budget.exceeded {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier exceeded its 30% budget",
                refs: [], unverified: ["Verification budget exceeded"],
                budget: budget, output: "budget_exceeded"))
        }
        guard turn.status == "completed" else {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: turn.error ?? "the verifier turn did not complete",
                refs: [], unverified: ["Verifier turn did not complete"],
                budget: budget, output: "unavailable"))
        }
        let output: BotVerifierOutput
        do {
            output = try BotVerifierOutputParser.parse(turn.finalText ?? turn.text)
        } catch {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier output was not the required JSON object: \(String(describing: error))",
                refs: [], unverified: ["Verifier output format invalid"],
                budget: budget, output: "invalid"))
        }
        guard let resolver = runtime.recordEvidence else {
            return await finish(BotVerification(
                verdict: .uncertain, summary: output.summary,
                refs: output.refs, unverified: output.unverified,
                budget: budget, output: "unavailable"))
        }
        do {
            _ = try await resolver.resolveEvidence(
                output.refs, callerBotID: botId, callerSessionID: verifierSession)
        } catch BotRecordServiceError.erasedRecord {
            // S6: a cited record erased after the doer settled is not a passed
            // verification and not a host failure. Keep the explicit
            // `record_erased` code in the evidence text; the verdict is
            // uncertain, never passed.
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier cited a record that has been erased",
                refs: [],
                unverified: output.unverified + ["record_erased: a cited record:// reference was physically erased"],
                budget: budget, output: "invalid"))
        } catch {
            return await finish(BotVerification(
                verdict: .uncertain,
                summary: "the verifier cited a record it could not resolve",
                refs: [],
                unverified: output.unverified + ["Cited record references were invalid or out of scope: \(String(describing: error))"],
                budget: budget, output: "invalid"))
        }
        return await finish(BotVerification(
            verdict: output.verdict, summary: output.summary,
            refs: output.refs, unverified: output.unverified,
            budget: budget, output: "valid"))
    }

    private func waitForVerifierTurn(_ work: Task<BotRemoteTurnResult, Error>,
                                     timeoutMs: Int) async -> Bool {
        await withTaskGroup(of: Bool.self) { group in
            group.addTask {
                _ = try? await work.value
                return true
            }
            group.addTask {
                try? await Task.sleep(nanoseconds: UInt64(max(0, timeoutMs)) * 1_000_000)
                return false
            }
            let result = await group.next() ?? false
            group.cancelAll()
            return result
        }
    }

    /// The parent wake carries the verifier's evidence, never the child's own
    /// summary. Failed/uncertain conclusions carry an explicit instruction to
    /// tell the user honestly.
    static func verificationWakeBody(_ verification: BotVerification,
                                     title: String, status: String,
                                     taskID: String) -> String {
        let escapedTitle = HeldMessages.escapedHeldField(title)
        let escapedTaskID = HeldMessages.escapedHeldField(taskID)
        let escapedStatus = HeldMessages.escapedHeldField(status)
        let escapedSummary = HeldMessages.escapedHeldField(
            String(verification.summary.prefix(BotVerificationPolicy.maximumSummaryCharacters)))
        let refs = verification.refs.joined(separator: " ")
        let unverified = verification.unverified.isEmpty
            ? "none"
            : verification.unverified.map(HeldMessages.escapedHeldField).joined(separator: "; ")
        var lines = [
            "\(escapedTitle) | \(escapedStatus) | \(escapedTaskID)",
            "[verification] \(verification.verdict.rawValue)",
            "summary: \(escapedSummary)",
            "refs: \(refs)",
            "unverified: \(unverified)",
            "budget: used=\(verification.budget.usedMs)ms limit=\(verification.budget.limitMs)ms exceeded=\(verification.budget.exceeded)",
        ]
        if verification.verdict != .passed {
            lines.append("[verification_instruction] 这是独立验证器给出的结论；执行者自己的最终说明不算证据。请如实告诉用户任务没有通过或无法验证，以及原因和对应的记录引用，不要把它说成已完成。如果需要从这次隐藏唤醒里把结论发给用户，请用 SendToUser。")
        } else {
            lines.append("[verification_instruction] 这是独立验证器给出的结论；执行者自己的最终说明不算证据。任务已通过，不需要再发消息。")
        }
        return lines.joined(separator: "\n")
    }

    private func persistTask(taskId: String, type: String, eventId: String) async throws {
        guard let state = taskStates[taskId] else { return }
        let snapshot = PersistedBotTask(
            taskId: state.record.taskId, sessionId: state.record.sessionId,
            parentSessionId: state.ownerSessionId, parentBotId: state.ownerBotId,
            parentIncarnation: state.ownerIncarnation, parentKind: state.parentKind.rawValue,
            title: state.title, prompt: state.prompt, asynchronous: state.asynchronous,
            timeoutMs: state.timeoutMs, status: state.record.status,
            result: state.record.result, partial: state.record.partial,
            error: state.record.error, createdAt: now(), wakeDelivered: state.wakeDelivered,
            authorization: state.authorization,
            completion: state.completion.isEmpty ? nil : state.completion,
            purpose: state.purpose, constraints: state.constraints,
            budget: state.budget, verification: state.record.verification,
            waitingApprovalID: state.waitingApprovalID)
        let principal = sessions[state.ownerSessionId]?.principal ?? BotGatewayPrincipal(
            botId: state.ownerBotId, sessionId: state.ownerSessionId,
            kind: state.parentKind, expiresAt: Int64.max,
            incarnation: state.ownerIncarnation)
        var data = state.record.jsonValue
        if case .object(var fields) = data {
            fields["persistedTask"] = try jsonValue(snapshot)
            data = .object(fields)
        }
        try await runtime.eventWriter.append(
            type: type, principal: principal, data: data, eventId: eventId)
    }

    /// Rebuilds the main-chat epoch history from the durable commit points.
    /// A Task delegated before an erasure switch keeps its original
    /// `parentSessionId`; this set is what lets the wake and parent checks
    /// recognize that session as a replaced main chat after a process restart.
    private func restoreMainSessionEpochs() async {
        var cursor = 0
        while true {
            let events: [BotEvent]
            do {
                events = try await runtime.store.events(after: cursor, limit: 1_000)
            } catch {
                break
            }
            for event in events where event.type == "runtime.started"
                && event.principal.botId == botId
                && event.principal.kind == BotSessionKind.chat.rawValue {
                let sessionId = event.data["sessionId"]?.stringValue
                    ?? event.principal.sessionId
                if let sessionId, !sessionId.isEmpty { mainSessionEpochs.insert(sessionId) }
            }
            guard events.count == 1_000, let commitSeq = events.last?.commitSeq else { break }
            cursor = commitSeq
        }
    }

    private func restorePersistedTasks() async {
        var latest: [String: PersistedBotTask] = [:]
        var settled: [String: BotTaskRecord] = [:]
        var cursor = 0
        while true {
            let events: [BotEvent]
            do {
                events = try await runtime.store.events(after: cursor, limit: 1_000)
            } catch {
                break
            }
            for event in events {
                if let snapshot = Self.decodePersistedTask(event),
                   snapshot.parentBotId == botId {
                    latest[snapshot.taskId] = snapshot
                }
                if event.type == "task.settled", let record = Self.decodeTaskRecord(event.data),
                   let taskId = record["task_id"]?.stringValue {
                    settled[taskId] = BotTaskRecord(
                        taskId: taskId,
                        sessionId: record["sessionId"]?.stringValue ?? "",
                        status: record["status"]?.stringValue ?? "failed",
                        title: record["title"]?.stringValue ?? "",
                        result: record["result"]?.stringValue,
                        partial: record["partial"]?.stringValue,
                        error: record["error"]?.stringValue,
                        completion: record["completion"]?.stringValue,
                        purpose: record["purpose"]?.stringValue,
                        constraints: record["constraints"]?.arrayValue?
                            .compactMap(\.stringValue) ?? [],
                        budget: Self.decodeTaskBudget(record["budget"]),
                        verification: Self.decodeVerification(record["verification"]))
                }
            }
            guard events.count == 1_000, let last = events.last?.commitSeq else { break }
            cursor = last
        }
        for (taskId, stored) in latest {
            var snapshot = stored
            var record = BotTaskRecord(
                taskId: taskId, sessionId: snapshot.sessionId, status: snapshot.status,
                title: snapshot.title, result: snapshot.result,
                partial: snapshot.partial, error: snapshot.error,
                completion: snapshot.completion, purpose: snapshot.purpose,
                constraints: snapshot.constraints ?? [], budget: snapshot.budget,
                verification: snapshot.verification)
            if let terminal = settled[taskId] {
                // The terminal event is authoritative for the lifecycle status,
                // but an older binary may not have written the S3 fields. Keep
                // the persisted snapshot's completion contract and verification
                // rather than dropping them on restart.
                record = BotTaskRecord(
                    taskId: terminal.taskId, sessionId: terminal.sessionId,
                    status: terminal.status, title: terminal.title,
                    result: terminal.result, partial: terminal.partial,
                    error: terminal.error,
                    completion: terminal.completion ?? snapshot.completion,
                    purpose: terminal.purpose ?? snapshot.purpose,
                    constraints: terminal.constraints.isEmpty
                        ? (snapshot.constraints ?? []) : terminal.constraints,
                    budget: terminal.budget ?? snapshot.budget,
                    verification: terminal.verification ?? snapshot.verification)
                snapshot.status = record.status
                snapshot.result = record.result
                snapshot.partial = record.partial
                snapshot.error = record.error
            }
            let interrupted = record.status == "running" || record.status == "stopping"
            if interrupted {
                record = BotTaskRecord(
                    taskId: taskId, sessionId: snapshot.sessionId, status: "interrupted",
                    title: snapshot.title, result: nil, partial: record.partial,
                    error: "worker_restarted", completion: snapshot.completion,
                    purpose: snapshot.purpose, constraints: snapshot.constraints ?? [],
                    budget: snapshot.budget, verification: snapshot.verification)
                snapshot.status = "interrupted"
                snapshot.error = "worker_restarted"
            }
            let kind = BotSessionKind(rawValue: snapshot.parentKind) ?? .chat
            taskStates[taskId] = TaskState(
                ownerBotId: snapshot.parentBotId, ownerSessionId: snapshot.parentSessionId,
                ownerIncarnation: snapshot.parentIncarnation, parentKind: kind,
                title: snapshot.title, prompt: snapshot.prompt,
                asynchronous: snapshot.asynchronous, timeoutMs: snapshot.timeoutMs,
                completion: snapshot.completion ?? "", purpose: snapshot.purpose,
                constraints: snapshot.constraints ?? [], budget: snapshot.budget,
                authorization: snapshot.authorization ?? (try? BotTaskAuthorization.resolve(
                    requestedDirectories: [], workspaceRoot: botRoot()))
                    ?? BotTaskAuthorization(
                        workspaceRoot: botRoot(), allowedWriteDirectories: [botRoot()],
                        canWriteOutsideWorkspace: false, canNetworkWrite: false,
                        canDelegateTasks: false),
                record: record, generation: 1, work: nil, stopWork: nil,
                live: false, wakeDelivered: snapshot.wakeDelivered,
                waitingApprovalID: snapshot.waitingApprovalID)
            if interrupted {
                try? await persistTask(taskId: taskId, type: "task.updated",
                                       eventId: "persisted:interrupted:\(taskId)")
            }
            if interrupted, snapshot.asynchronous, kind == .chat, !snapshot.wakeDelivered {
                interruptedTaskWakes.append(taskId)
            }
        }
        interruptedTaskWakes = Array(Set(interruptedTaskWakes)).sorted()
    }

    private static func decodePersistedTask(_ event: BotEvent) -> PersistedBotTask? {
        guard let value = event.data["persistedTask"],
              let data = try? value.encoded() else { return nil }
        return try? JSONDecoder().decode(PersistedBotTask.self, from: data)
    }

    private static func decodeTaskRecord(_ data: BotJSONValue) -> BotJSONValue? {
        data["task_id"] == nil ? nil : data
    }

    private static func decodeTaskBudget(_ value: BotJSONValue?) -> BotTaskBudget? {
        guard let value, case .object(let fields) = value else { return nil }
        return BotTaskBudget(maxDurationMs: fields["max_duration_ms"]?.intValue)
    }

    private static func decodeVerification(_ value: BotJSONValue?) -> BotVerification? {
        guard let value, let data = try? value.encoded() else { return nil }
        return try? JSONDecoder().decode(BotVerification.self, from: data)
    }

    private static func deliveryRequestId(items: [WakeInboxItem]) -> String {
        let digest = (try? BotArgumentsDigest.string(for: .array(items.map { .string($0.id) })))
            ?? items.map(\.id).joined(separator: ",")
        return BotTurnOrigin.heldRequestId(digest: digest)
    }

    private func jsonValue<T: Encodable>(_ value: T) throws -> BotJSONValue {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try BotJSONValue.parse(encoder.encode(value))
    }

    @discardableResult
    public func startMainSession() async throws -> String {
        try await ensureMainSession()
    }

    public func mainSessionIdentifier() -> String? { mainSessionId }

    /// Whether this Bot runtime owns the session. Used only to scope the
    /// read-only bridge status to the Bot whose page is open.
    public func ownsSession(_ sessionId: String) -> Bool {
        sessions[sessionId] != nil || sessionId == mainSessionId
            || sessionId.hasPrefix("gb-\(botId)")
    }

    /// Stages the continuity seam the next user message of a freshly switched
    /// epoch receives once. It is cleared even if that turn fails.
    public func setPendingContinuation(_ seam: String?) {
        pendingContinuation = seam
    }

    /// Switches the main chat to a fresh DSH session for erasure. The old
    /// session is archived and closed; the new id is the durable commit point
    /// (`runtime.exited` for the old id, then `runtime.started` for the new).
    public func switchMainSessionForErasure(erasureID: String,
                                            erasedRecords: [String]) async throws
        -> (old: String, new: String) {
        let old = try await ensureMainSession()
        try? await cancelTurn(sessionId: old, includeQueued: true)
        let newID = rebuiltMainSessionID()
        let created = try await createSession(kind: .chat, sessionID: newID)
        _ = await archiveRemoteSession(old)
        do {
            let principal = try await ensureSession(sessionId: created, kind: .chat)
            let oldPrincipal = sessions[old]?.principal ?? BotGatewayPrincipal(
                botId: botId, sessionId: old, kind: .chat, expiresAt: Int64.max)
            _ = try await runtime.eventWriter.append(
                type: "runtime.exited",
                principal: oldPrincipal,
                data: .object([
                    "sessionId": .string(old),
                    "reason": .string("session-erased"),
                    "replacedBy": .string(created),
                    "erasureId": .string(erasureID),
                    "erasedRecords": .array(erasedRecords.map(BotJSONValue.string)),
                ]))
            try await recordRuntimeStarted(created, principal: principal, cwd: botRoot())
            mainSessionId = created
            mainSessionEpochs.insert(old)
            sessions.removeValue(forKey: old)
            return (old, created)
        } catch {
            _ = await archiveRemoteSession(created)
            _ = await unarchiveRemoteSession(old)
            throw error
        }
    }

    /// Installed by the maintenance controller. Called before a visible/user
    /// main-chat turn starts so a running maintenance batch yields immediately;
    /// committed memory writes stay.
    private var onUserTurnStarted: (@Sendable () async -> Void)?
    /// Called after a user main-chat turn finishes so the controller can wait
    /// for quiet before starting an eligible batch.
    private var onUserTurnFinished: (@Sendable () async -> Void)?

    /// Installs the maintenance yield hooks. Mutating actor state from the
    /// composition root goes through this method instead of the properties.
    public func setUserTurnObservers(
        started: (@Sendable () async -> Void)?,
        finished: (@Sendable () async -> Void)?
    ) {
        onUserTurnStarted = started
        onUserTurnFinished = finished
    }

    public func isAvailable() async -> Bool {
        guard let mainSessionId else { return false }
        return (try? await validateRemoteSession(mainSessionId)) ?? false
    }

    public func isMainTurnBusy() -> Bool {
        guard let mainSessionId else { return false }
        return coordinators[mainSessionId] != nil || queuedTurns[mainSessionId] != nil
    }

    public func watchdogMonitor() -> BotWatchdogMonitor { watchdog }

    private func ensureMainSession() async throws -> String {
        if let mainSessionId { return mainSessionId }
        if let mainSessionTask { return try await mainSessionTask.value }
        let generation = transportGeneration
        let work = Task { try await self.recoverOrCreateMainSession() }
        mainSessionTask = work
        do {
            let sessionId = try await work.value
            guard generation == transportGeneration else {
                // The Worker was replaced while this recovery was suspended.
                // Its result (and any claim it made) belongs to the replaced
                // transport; the next bind must recover against the new one.
                throw BotMCPError.unavailable(
                    "the Worker transport was replaced during main-session recovery")
            }
            mainSessionId = sessionId
            mainSessionTask = nil
            return sessionId
        } catch {
            if generation == transportGeneration { mainSessionTask = nil }
            throw error
        }
    }

    private struct RecoveredMainSession {
        let sessionId: String
        let cwd: String?
    }

    private func recoverOrCreateMainSession() async throws -> String {
        try Task.checkCancellation()
        let root = botRoot()
        if let recovered = try await latestMainSessionEvent() {
            let recoveredCwd: String?
            if let stored = recovered.cwd {
                recoveredCwd = stored
            } else {
                recoveredCwd = await remoteSessionCwd(recovered.sessionId)
            }
            if recoveredCwd == root {
                let validation = try await validateRemoteSessionStatus(recovered.sessionId, attempts: 100)
                if validation.valid {
                    // The transport may have been replaced while the validation
                    // request was outstanding; never claim against the new Worker
                    // from a recovery that belonged to the old one.
                    try Task.checkCancellation()
                    // Self-heal a living Bot's active main session only when the
                    // remote page actually reports it archived (avoiding extra
                    // `workspace/unarchiveSession` RPCs on normal recovery, which
                    // P26 session-lifecycle golden vectors assert remain empty).
                    if validation.archived {
                        _ = await unarchiveRemoteSession(recovered.sessionId)
                    }
                    let principal = try await issueAndClaimSession(recovered.sessionId, kind: .chat)
                    try await recordRuntimeStarted(recovered.sessionId, principal: principal, cwd: root)
                    return recovered.sessionId
                }
            }
            // The old chat session belongs to another cwd (the pre-root
            // `/dsh/workspace`, or a damaged/legacy header). DSH has no
            // session-delete Remote, so archive the old id and rebuild under a
            // fresh Bot id. The Bot domain data (events, memory, routines) is
            // untouched; only the DSH session is replaced.
            return try await rebuildMainSession(from: recovered.sessionId, cwd: root)
        }
        do {
            let sessionId = try await createSession(kind: .chat)
            let principal = try await ensureSession(sessionId: sessionId, kind: .chat)
            try await recordRuntimeStarted(sessionId, principal: principal, cwd: root)
            return sessionId
        } catch {
            // A persisted session can outlive its runtime.started event (an
            // event log restored from an older build). Its explicit
            // `gb-<botID>` id still exists under the old cwd, so
            // session/create rejects the cwd change as a conflict. Archive
            // that id and rebuild with a fresh Bot id instead of failing
            // forever.
            let legacyID = mintedSessionID(kind: .chat)
            if isSessionCwdConflict(error), await remoteSessionCwd(legacyID) != nil {
                return try await rebuildMainSession(from: legacyID, cwd: root)
            }
            throw error
        }
    }

    private func latestMainSessionEvent() async throws -> RecoveredMainSession? {
        var cursor = 0
        var latest: RecoveredMainSession?
        while true {
            let events = try await runtime.store.events(after: cursor, limit: 1_000)
            for event in events where event.type == "runtime.started"
                && event.principal.botId == botId && event.principal.kind == BotSessionKind.chat.rawValue {
                // An event that names no session cannot identify the main
                // session; skip it instead of recovering an empty id.
                guard let sessionId = event.data["sessionId"]?.stringValue ?? event.principal.sessionId,
                      !sessionId.isEmpty else { continue }
                latest = RecoveredMainSession(sessionId: sessionId, cwd: event.data["cwd"]?.stringValue)
            }
            guard events.count == 1_000, let commitSeq = events.last?.commitSeq else { return latest }
            cursor = commitSeq
        }
    }

    private func recordRuntimeStarted(
        _ sessionId: String, principal: BotGatewayPrincipal, cwd: String
    ) async throws {
        _ = try await runtime.eventWriter.append(
            type: "runtime.started", principal: principal,
            data: .object([
                "sessionId": .string(sessionId), "botId": .string(botId),
                "cwd": .string(cwd),
            ]))
        mainSessionEpochs.insert(sessionId)
    }

    /// Replaces an old main session without ever leaving the Bot sessionless:
    /// the replacement is created first, then the old id is archived, then the
    /// new `runtime.started` event is the durable commit point. Any failure
    /// after archiving rolls back by archiving the replacement and restoring
    /// the old id.
    private func rebuildMainSession(from oldSessionId: String, cwd: String) async throws -> String {
        onSessionRegistered?(oldSessionId)
        let newSessionId = rebuiltMainSessionID()
        let created = try await createSession(kind: .chat, sessionID: newSessionId)
        // Archive is best effort: if it fails the old id is still hidden by
        // BotSessionRegistry (`gb-` or explicitly registered) and the new
        // session stays usable. Never fail the rebuild just because the old
        // row could not be hidden a second way.
        _ = await archiveRemoteSession(oldSessionId)
        do {
            let principal = try await ensureSession(sessionId: created, kind: .chat)
            try await recordRuntimeStarted(created, principal: principal, cwd: cwd)
            return created
        } catch {
            _ = await archiveRemoteSession(created)
            _ = await unarchiveRemoteSession(oldSessionId)
            throw error
        }
    }

    /// One rebuild per dying main session. Both the sender that saw
    /// `turn_not_started` and any supplemental message that lost the same turn
    /// join it, so exactly one replacement session is created and every
    /// waiting message re-admits against the same new id.
    private func rebuildMainSessionOnce(from oldSessionId: String) async throws -> String {
        if let inFlight = mainRebuildTask { return try await inFlight.value }
        let task = Task { try await self.rebuildMainSession(from: oldSessionId, cwd: self.botRoot()) }
        mainRebuildTask = task
        do {
            let rebuilt = try await task.value
            mainSessionId = rebuilt
            mainSessionTask = nil
            mainRebuildTask = nil
            return rebuilt
        } catch {
            mainRebuildTask = nil
            throw error
        }
    }

    /// The live main chat session for a message that captured its id before a
    /// mid-turn rebuild. Non-chat kinds and hidden interactions keep their own
    /// session; only the visible main chat adopts the replacement.
    private func liveMainChatSession(for sessionId: String, kind: BotSessionKind,
                                     hidden: Bool) async -> String {
        guard kind == .chat, !hidden else { return sessionId }
        if let inFlight = mainRebuildTask { _ = try? await inFlight.value }
        guard let current = mainSessionId, current != sessionId else { return sessionId }
        return current
    }

    private func archiveRemoteSession(_ sessionId: String) async -> Bool {
        do {
            _ = try await boundedTransportCall("workspace/archiveSession", args: .object(["request": .object([
                "sessionId": .string(sessionId), "stopActivity": .bool(false),
            ])]), sessionId: sessionId)
            return true
        } catch {
            return false
        }
    }

    private func unarchiveRemoteSession(_ sessionId: String) async -> Bool {
        do {
            _ = try await boundedTransportCall("workspace/unarchiveSession", args: .object(["request": .object([
                "sessionId": .string(sessionId),
            ])]), sessionId: sessionId)
            return true
        } catch {
            return false
        }
    }

    private func remoteSessionCwd(_ sessionId: String) async -> String? {
        do {
            // DSH 0.2.2-rc.1's gateway requires the reserved `_request` member
            // for `session/list` (assertExactArguments); a bare `{}` is
            // arguments-invalid and used to be swallowed here.
            let list = try await boundedTransportCall(
                "session/list", args: .object(["_request": .object([:])]), sessionId: sessionId)
            for item in list["items"]?.arrayValue ?? [] where item["sessionId"]?.stringValue == sessionId {
                return item["cwd"]?.stringValue
            }
        } catch {
            await recordDiagnostic(
                "session/list cwd lookup failed for \(sessionId): \(error)", sessionId: sessionId)
        }
        return nil
    }

    /// Diagnostics go to the Bot journal's ephemeral `runtime.stderr` buffer,
    /// the same event writer this runtime already uses; no durable event,
    /// schema, or wire field is introduced.
    private func recordDiagnostic(_ message: String, sessionId: String) async {
        let principal = BotGatewayPrincipal(
            botId: botId, sessionId: sessionId, kind: .chat, expiresAt: Int64.max)
        _ = try? await runtime.eventWriter.append(
            type: "runtime.stderr", principal: principal,
            data: .object([
                "source": .string("BotDSHRemoteRuntime.remoteSessionCwd"),
                "message": .string(message),
            ]))
    }

    private func isSessionCwdConflict(_ error: Error) -> Bool {
        (error as? DSHRemoteError)?.code == "session/conflict"
    }

    private func botRoot() -> String {
        BotWorkspaceLayout.botRoot(botId: botId, dataDirectory: botDataDirectory)
    }

    /// Durable user-message record ref for this session, captured from the
    /// real commit sequence. Never synthesized.
    public func userContentRecordRef(sessionId: String) -> String? {
        userSourceRefs[sessionId]
    }

    /// Builds a D6-safe (`<= 64` chars) rolled main session ID. Normal IDs
    /// (`main`, `agent-<16hex>`) keep the frozen `gb-<botId>-<uuid>` format;
    /// longer IDs (e.g. a 36-char UUID) compact the suffix to 12 hex chars so
    /// the resulting identifier never exceeds the 64-character D6 limit.
    internal static func makeRebuiltMainSessionID(botId: String,
                                                  suffix: String = UUID().uuidString) -> String {
        let safe = BotWorkspaceLayout.safePathComponent(botId)
        let loweredSuffix = suffix.lowercased()
        let full = "gb-\(safe)-\(loweredSuffix)"
        if full.count <= 64 {
            return full
        }
        let compactSuffix = String(
            loweredSuffix.replacingOccurrences(of: "-", with: "").prefix(12))
        let maxPrefix = max(1, 64 - 3 - 1 - compactSuffix.count)
        let prefix = String(safe.prefix(maxPrefix))
        return "gb-\(prefix)-\(compactSuffix)"
    }

    private func rebuiltMainSessionID() -> String {
        Self.makeRebuiltMainSessionID(botId: botId)
    }

    /// Whether the Worker still knows this session. A bounded transport stall
    /// is rethrown: the runtime already marked the transport dead, and
    /// swallowing it into `false` would hide the retryable cause behind a
    /// "could not resume" rebuild.
    private func validateRemoteSession(_ sessionId: String, attempts: Int = 1) async throws -> Bool {
        try await validateRemoteSessionStatus(sessionId, attempts: attempts).valid
    }

    private func validateRemoteSessionStatus(_ sessionId: String, attempts: Int = 1) async throws -> (valid: Bool, archived: Bool) {
        for attempt in 0..<max(1, attempts) {
            do {
                let page = try await boundedTransportCall("session/page", args: .object(["request": .object([
                    "address": .object(["kind": .string("session"), "sessionId": .string(sessionId)]),
                    "throughSeq": .number(-1), "maxMessages": .number(1),
                ])]), sessionId: sessionId,
                    defaultMilliseconds: BotTransportDeadline.recoveryMilliseconds)
                let archivedFlag = (page["archived"]?.boolValue ?? false)
                    || (page["session"]?["archived"]?.boolValue ?? false)
                    || (page["isArchived"]?.boolValue ?? false)
                    || (page["session"]?["isArchived"]?.boolValue ?? false)
                    || (page["archivedAt"] != nil && page["archivedAt"] != .null)
                    || (page["session"]?["archivedAt"] != nil && page["session"]?["archivedAt"] != .null)
                if let returned = page["sessionId"]?.stringValue ?? page["session"]?["sessionId"]?.stringValue {
                    return (returned == sessionId, archivedFlag)
                }
                return (true, archivedFlag)
            } catch let error as BotMCPError {
                throw error
            } catch let error as DSHRemoteError where error.code == "session/not-found" && attempt + 1 < attempts {
                do {
                    try await Task.sleep(nanoseconds: 50_000_000)
                } catch {
                    return (false, false)
                }
            } catch {
                return (false, false)
            }
        }
        return (false, false)
    }

    private func ensureRoutineSession(_ routineId: String) async throws -> String {
        if let existing = routineSessions[routineId] {
            if try await validateRemoteSession(existing) { return existing }
            routineSessions.removeValue(forKey: routineId)
        }
        let sessionId = try await createSession(kind: .routine)
        routineSessions[routineId] = sessionId
        return sessionId
    }

    /// Every Bot session must have its preset composed at `session/create`
    /// time: the session controller resolves and mounts it before announcing
    /// `agent/created`, so a later `agentPresets.select` is already locked and
    /// an immutable creation header is the single authority for the tool
    /// surface.
    ///
    /// - `phone-bot` is the ordinary Bot surface (main chat, Task, routine and
    ///   the other Bot turn kinds). It is the only surface the phone persona
    ///   teaches: no raw subagent/fork, no second schedule authority, no
    ///   workspace skill catalog, no native ask-user, plan mode, present or
    ///   workflow.
    /// - `pdsh-verifier` and `phone-bot-maintainer` are the restricted kinds.
    ///
    /// `createSession` always sends the header and fails closed when the Worker
    /// reports a different composition, so a Bot turn never runs on a wider
    /// surface than its contract.
    public static let phoneBotAgentPreset = "phone-bot"
    public static let verifierAgentPreset = "pdsh-verifier"
    public static let maintainerAgentPreset = "phone-bot-maintainer"

    private static func requestedPreset(for kind: BotSessionKind) -> String {
        switch kind {
        case .verifier: return verifierAgentPreset
        case .maintainer: return maintainerAgentPreset
        case .chat, .task, .routine, .team, .proactive, .watchdog: return phoneBotAgentPreset
        }
    }

    private func createSession(kind: BotSessionKind, sessionID: String? = nil,
                               capabilities: [String] = []) async throws -> String {
        var fields: [String: BotJSONValue] = ["cwd": .string(botRoot())]
        fields["sessionId"] = .string(sessionID ?? mintedSessionID(kind: kind))
        let expectedPreset = Self.requestedPreset(for: kind)
        fields["agentPreset"] = .string(expectedPreset)
        let request: BotJSONValue = .object(fields)
        let created = try await boundedTransportCall(
            "session/create", args: .object(["request": request]),
            defaultMilliseconds: BotTransportDeadline.recoveryMilliseconds)
        guard let sessionId = created["sessionId"]?.stringValue, !sessionId.isEmpty else {
            throw BotMCPError.unavailable("session/create returned no sessionId")
        }
        // The returned composition is part of the contract: a Worker that
        // mounted a different preset (or did not report one) must not run the
        // Bot turn on the wrong tool surface.
        guard let composed = created["agentPreset"]?.stringValue else {
            throw BotMCPError.unavailable(
                "session/create did not report its composed agent preset " +
                "(expected \(expectedPreset) for \(kind.rawValue)); refusing to run the Bot turn")
        }
        guard composed == expectedPreset else {
            throw BotMCPError.unavailable(
                "Bot \(kind.rawValue) session composed preset \(composed) instead of " +
                "\(expectedPreset); refusing to run the Bot turn")
        }
        _ = try await issueAndClaimSession(sessionId, kind: kind, capabilities: capabilities)
        return sessionId
    }

    /// New Bot sessions carry the reserved `gb-` namespace even before the
    /// claim RPC lands; legacy/recovered ids are claimed explicitly. Both feed
    /// the Worker-local owned-session registry that gates identity/approval.
    private func mintedSessionID(kind: BotSessionKind) -> String {
        if kind == .chat { return "gb-\(BotWorkspaceLayout.safePathComponent(botId))" }
        return "gb-\(kind.rawValue)-\(UUID().uuidString.lowercased())"
    }

    /// One host-issued maintainer session per Bot runtime. The session is
    /// hidden, memory-only and claimed like every other Bot session; a Worker
    /// restart drops the credential and `ensureSession` reclaims it.
    public func ensureMaintenanceSession() async throws -> String {
        if let existing = maintainerSessionId {
            if try await validateRemoteSession(existing) {
                _ = try await ensureSession(sessionId: existing, kind: .maintainer)
                return existing
            }
            maintainerSessionId = nil
        }
        let sessionId = try await createSession(kind: .maintainer)
        maintainerSessionId = sessionId
        return sessionId
    }

    /// Runs one maintenance batch in the hidden maintainer session. The
    /// controller owns candidate selection, the prompt, budgets and the
    /// post-run checks; the runtime only provides the isolated turn.
    public func runMaintenanceTurn(prompt: String, batchID: String) async throws -> BotRemoteTurnResult {
        let sessionId = try await ensureMaintenanceSession()
        await runtime.beginMaintenanceTurn(sessionId: sessionId, batchID: batchID)
        do {
            let result = try await startCoordinatedTurn(
                sessionId: sessionId, kind: .maintainer, prompt: prompt,
                hidden: true, held: false,
                attemptId: UUID().uuidString.lowercased(),
                requestId: "maintenance:\(batchID)",
                origin: BotTurnOrigin(rpcId: nil))
            await runtime.endMaintenanceTurn(sessionId: sessionId)
            return result
        } catch {
            await runtime.endMaintenanceTurn(sessionId: sessionId)
            throw error
        }
    }

    public func maintenanceSessionIdentifier() -> String? { maintainerSessionId }

    /// Cancels the active maintenance turn, if any. Called when the user starts
    /// a main-chat turn; the controller still checks whatever was committed.
    public func cancelMaintenanceTurn() async {
        guard let maintainerSessionId else { return }
        try? await cancelTurn(sessionId: maintainerSessionId, includeQueued: true)
    }

    /// Issues the registry token for a session first, then hands exactly that
    /// token to `phone/botClaimSession`; the reverse order would leave the
    /// Worker without a credential for the first turn. A Worker that predates
    /// the claim method is tolerated only for `gb-` ids, and the missing token
    /// then fails identity registration closed.
    private func issueAndClaimSession(_ sessionId: String, kind: BotSessionKind,
                                      capabilities: [String] = []) async throws -> BotGatewayPrincipal {
        let issued = try await runtime.issueSessionToken(
            botId: botId, sessionId: sessionId, kind: kind, capabilities: capabilities)
        let acknowledged = try await claimOwnedSession(sessionId, sessionToken: issued.token)
        sessions[sessionId] = SessionCredential(
            token: issued.token, principal: issued.principal,
            claimGeneration: claimGeneration, claimAcknowledged: acknowledged)
        return issued.principal
    }

    /// Re-claims every session this runtime still considers active into the
    /// current Worker. A foreground resume replaces the Worker (and its
    /// in-memory credential map) without a host process restart; this is the
    /// App half of the recovery, before the next turn starts. A token that no
    /// longer resolves (revoked, expired, or a rebuilt token registry) is
    /// reissued with the same kind/capabilities and claimed first.
    @discardableResult
    public func reclaimOwnedSessions() async -> Int {
        var reclaimed = 0
        for sessionId in Array(sessions.keys) {
            if await reclaimSessionForIdentity(sessionId, suppliedToken: "") {
                reclaimed += 1
            }
        }
        return reclaimed
    }

    /// Host-side recovery seam for one rejected `/identity/register`. The App
    /// only re-claims a session it already owns; the request's `sessionId`
    /// never authenticates by itself and the token is never returned to the
    /// caller. A supplied token that resolves to a different session is an
    /// impersonation attempt and is not healed. Returns whether the Worker
    /// acknowledged the claim.
    @discardableResult
    public func reclaimSessionForIdentity(_ sessionId: String,
                                          suppliedToken: String) async -> Bool {
        guard let credential = sessions[sessionId] else { return false }
        if !suppliedToken.isEmpty,
           let resolved = await runtime.gateway.tokens.lookup(suppliedToken),
           resolved.sessionId != sessionId {
            return false
        }
        if let current = await runtime.gateway.tokens.lookup(credential.token),
           current.sessionId == sessionId,
           let live = await runtime.gateway.tokens.lookupSession(sessionId),
           live.incarnation == current.incarnation {
            guard let acknowledged = try? await claimOwnedSession(
                sessionId, sessionToken: credential.token) else { return false }
            if acknowledged {
                sessions[sessionId] = SessionCredential(
                    token: credential.token, principal: current,
                    claimGeneration: claimGeneration, claimAcknowledged: true)
            }
            return acknowledged
        }
        // The host's copy no longer resolves: issue a fresh token for the same
        // session incarnation and claim it. This is the rebuilt-token-registry
        // path; it does not extend the TTL.
        guard let principal = try? await issueAndClaimSession(
            sessionId, kind: credential.principal.kind,
            capabilities: credential.principal.capabilities) else { return false }
        _ = principal
        return sessions[sessionId]?.claimAcknowledged ?? false
    }

    /// Claims one Bot session for the current Worker generation. Returns
    /// whether the Worker acknowledged the claim; an unacknowledged `gb-` claim
    /// is retried before the next turn rather than treated as authenticated.
    private func claimOwnedSession(_ sessionId: String, sessionToken: String) async throws -> Bool {
        // The App-side registry mirrors every id this runtime creates,
        // recovers or claims so the DSH pages can hide legacy non-`gb-` ids.
        onSessionRegistered?(sessionId)
        var fields: [String: BotJSONValue] = ["sessionId": .string(sessionId)]
        if !sessionToken.isEmpty { fields["sessionToken"] = .string(sessionToken) }
        let response: BotJSONValue
        do {
            response = try await boundedTransportCall("phone/botClaimSession", args: .object([
                "request": .object(fields),
            ]), sessionId: sessionId)
        } catch {
            if sessionId.hasPrefix("gb-") { return false }
            throw error
        }
        guard response["ok"]?.boolValue == true else {
            // An unacknowledged claim can never make a legacy id safe.
            if sessionId.hasPrefix("gb-") { return false }
            throw BotMCPError.unavailable("Bot session ownership was not acknowledged for \(sessionId)")
        }
        return true
    }

    private func ensureSession(sessionId: String, kind: BotSessionKind) async throws -> BotGatewayPrincipal {
        if let existing = sessions[sessionId] {
            if existing.claimGeneration == claimGeneration, existing.claimAcknowledged {
                return existing.principal
            }
            // A replaced Worker lost its in-memory map but the host may still
            // hold the current incarnation. Re-claim that exact token instead
            // of rotating for availability; a re-sign/rotate/revoke in the
            // meantime no longer resolves and falls through to a fresh issue.
            if let current = await runtime.gateway.tokens.lookup(existing.token),
               current.sessionId == sessionId,
               let live = await runtime.gateway.tokens.lookupSession(sessionId),
               live.incarnation == current.incarnation {
                let acknowledged = try await claimOwnedSession(
                    sessionId, sessionToken: existing.token)
                sessions[sessionId] = SessionCredential(
                    token: existing.token, principal: current,
                    claimGeneration: claimGeneration, claimAcknowledged: acknowledged)
                return current
            }
        } else {
            guard try await validateRemoteSession(sessionId) else {
                throw BotMCPError.unavailable("session/page could not resume \(sessionId)")
            }
        }
        // New session or no current incarnation: issue first, then claim.
        // A restored task session derives its subset from the durable task
        // state; starting with an empty capability list would silently tighten
        // every restored task to "no writes".
        let restoredTaskCapabilities = taskStates.values
            .first { $0.record.sessionId == sessionId }?.authorization.capabilities
        return try await issueAndClaimSession(
            sessionId, kind: kind,
            capabilities: sessions[sessionId]?.principal.capabilities
                ?? restoredTaskCapabilities ?? [])
    }

    /// Throws the retryable human error when the App's bounded rebind wait
    /// expires. Outside the App composition there is no probe and this is a
    /// no-op, which keeps the library/test behavior unchanged.
    private func awaitRuntimeReadiness() async throws {
        guard await runtime.waitUntilRuntimeReady() else {
            throw BotMCPError.unavailable(BotMCPRuntime.runtimeRecoveringMessage)
        }
    }

    /// Number of user messages held in the pre-accept admission window for
    /// one session. The frozen cap is 16; this is an observability seam for the
    /// App/tests, not a wire field.
    func pendingAdmissionCount(sessionId: String) -> Int {
        waitingAdmissions[sessionId] ?? 0
    }

    /// Test seam: internal admission bookkeeping sizes. A settled send must
    /// leave no steer tail and no cancelled-waiter entry behind; these are the
    /// two collections the review flagged as append-only. Not a wire/UI
    /// contract.
    func admissionBookkeepingSnapshot() -> (waiting: Int, cancelledWaiters: Int, steerTails: Int) {
        (waitingAdmissions.values.reduce(0, +), cancelledAdmissionWaiters.count, steerTails.count)
    }

    private func canSteer(sessionId: String) -> Bool {
        // A queued turn is no reason to refuse steering: once the active turn
        // accepted its first prompt, every later user message belongs to that
        // same turn. The admission window (prompt not accepted yet) is handled
        // by `enqueueSteer` before this check.
        guard let active = coordinators[sessionId],
              active.generation == transportGeneration,
              active.promptAccepted, !active.cancelRequested, !active.terminal,
              active.kind == .chat, !active.hidden else { return false }
        return true
    }

    /// A supplemental message that was waiting for the active turn when the
    /// turn ended, was stopped, or its transport was replaced. The caller
    /// falls back to the normal/queued path with the same requestId; it is not
    /// reported as a completed turn.
    private struct AdmissionAborted: Error {}

    private func assignAdmissionOrder(lane: String) -> UInt64 {
        let order = nextAdmissionOrder[lane] ?? 0
        nextAdmissionOrder[lane] = order &+ 1
        return order
    }

    private func advanceAdmissionOrder(lane: String, order: UInt64) {
        var served = servedAdmissionOrder[lane] ?? 0
        guard order >= served else { return }
        var settled = settledAdmissionOrders[lane] ?? []
        settled.insert(order)
        while settled.contains(served) {
            settled.remove(served)
            served &+= 1
        }
        settledAdmissionOrders[lane] = settled
        servedAdmissionOrder[lane] = served
        var waiters = admissionWaiters[lane] ?? []
        let ready = waiters.filter { $0.order <= served }
        waiters.removeAll { $0.order <= served }
        admissionWaiters[lane] = waiters
        for waiter in ready { waiter.continuation.resume() }
    }

    /// Wait until this lane's admission order reaches `order`. Every waiter is
    /// registered with an id and a cancellation handler; cancelling a waiter
    /// removes and resumes exactly that continuation (or records the
    /// pre-registration cancellation). The wait is scoped to one lane, so a
    /// blocked chat never blocks any other session.
    private func waitForAdmissionOrder(lane: String, order: UInt64) async {
        while (servedAdmissionOrder[lane] ?? 0) < order {
            if Task.isCancelled { return }
            let id = UUID()
            await withTaskCancellationHandler {
                await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                    if Task.isCancelled || cancelledAdmissionWaiters.remove(id) != nil {
                        continuation.resume()
                    } else {
                        admissionWaiters[lane, default: []].append((id, order, continuation))
                    }
                }
            } onCancel: {
                Task { await self.cancelAdmissionWaiter(id: id, lane: lane, order: order) }
            }
        }
    }

    private func cancelAdmissionWaiter(id: UUID, lane: String, order: UInt64) {
        if var waiters = admissionWaiters[lane],
           let index = waiters.firstIndex(where: { $0.id == id }) {
            let waiter = waiters.remove(at: index)
            admissionWaiters[lane] = waiters
            waiter.continuation.resume()
            return
        }
        // A late cancel after the order was served can never register a
        // waiter again (the loop exits), so it must not leave an entry behind
        // forever. Only a cancel that can still beat registration is recorded.
        if order > (servedAdmissionOrder[lane] ?? 0) {
            cancelledAdmissionWaiters.insert(id)
        }
    }

    /// Admit one supplemental message into the active chat turn. The per
    /// session tail is claimed *before* the gate wait, so two sends keep the
    /// order in which the runtime accepted them even though actor resumption
    /// order is not FIFO. At the actual send point the turn is re-checked:
    /// if it ended/stopped/was replaced while this message waited, the caller
    /// gets `AdmissionAborted` and opens a normal turn instead of sending a
    /// steer into a turn that no longer exists.
    private func enqueueSteer(sessionId: String, coordinator: TurnCoordinator,
                              prompt: String, requestId: String,
                              admissionLane: String?, admissionOrder: UInt64?) async throws {
        let held = (waitingAdmissions[sessionId] ?? 0) + 1
        guard held <= 16 else {
            throw BotMCPError.invalidRequest("too_many_pending_messages")
        }
        waitingAdmissions[sessionId] = held
        let previous = steerTails[sessionId]
        let task = Task { [weak self] () throws -> Void in
            do {
                if let previous { _ = try? await previous.value }
                guard let self else { throw AdmissionAborted() }
                if let admissionLane, let admissionOrder {
                    await self.waitForAdmissionOrder(lane: admissionLane, order: admissionOrder)
                    if Task.isCancelled { throw AdmissionAborted() }
                }
                guard await coordinator.admission.wait() else {
                    throw AdmissionAborted()
                }
                guard await self.steerTargetIsCurrent(
                    sessionId: sessionId, attemptId: coordinator.attemptId,
                    generation: coordinator.generation) else {
                    throw AdmissionAborted()
                }
                try await self.sendPrompt(
                    sessionId: sessionId, prompt: prompt, mode: "steer", requestId: requestId)
                // The pre-check above and this send are two actor hops apart,
                // so the turn can end while the transport call is in flight.
                // DSH turns an idle steer into the *next* turn's first message
                // (agent.steer -> next-step + wake), which this collector does
                // not read. Reporting the finished turn's result for this
                // message would attribute another turn's answer to it, so abort
                // and let the caller re-admit the prompt under the same
                // requestId; DSH dedupes by requestId, so no duplicate lands.
                guard await self.steerTargetIsCurrent(
                    sessionId: sessionId, attemptId: coordinator.attemptId,
                    generation: coordinator.generation) else {
                    throw AdmissionAborted()
                }
                await self.finishAdmission(sessionId: sessionId)
            } catch {
                if let self { await self.finishAdmission(sessionId: sessionId) }
                throw error
            }
        }
        steerTails[sessionId] = task
        let token = UUID()
        steerTailTokens[sessionId] = token
        // The message is now admitted and ordered. Settle at entry, not after
        // the (possibly blocked) send, so a later message may enter the gate
        // while the first prompt is still pending; `steerTails` still sends in
        // this order. A later cancel/abort cannot strand the next order.
        if let admissionLane, let admissionOrder {
            advanceAdmissionOrder(lane: admissionLane, order: admissionOrder)
        }
        // Cancelling the caller must cancel the chained send too; a detached
        // `Task.value` does not propagate cancellation on its own.
        defer {
            // One tail per session was previously kept forever. Drop this
            // entry once its send settled, unless a newer send already
            // replaced it.
            if steerTailTokens[sessionId] == token {
                steerTails.removeValue(forKey: sessionId)
                steerTailTokens.removeValue(forKey: sessionId)
            }
        }
        try await withTaskCancellationHandler {
            try await task.value
        } onCancel: {
            task.cancel()
        }
    }

    private func steerTargetIsCurrent(sessionId: String, attemptId: String,
                                      generation: UInt64) -> Bool {
        guard let current = coordinators[sessionId],
              current.attemptId == attemptId,
              current.generation == transportGeneration,
              current.generation == generation,
              current.promptAccepted, !current.cancelRequested, !current.terminal,
              current.kind == .chat, !current.hidden else { return false }
        return true
    }

    private func finishAdmission(sessionId: String) {
        let next = max(0, (waitingAdmissions[sessionId] ?? 1) - 1)
        if next == 0 { waitingAdmissions.removeValue(forKey: sessionId) }
        else { waitingAdmissions[sessionId] = next }
    }

    private func cancelTurn(sessionId: String, includeQueued: Bool = false) async throws {
        if includeQueued, var queued = queuedTurns[sessionId] {
            queued.cancelled = true
            queuedTurns[sessionId] = queued
        }
        guard var active = coordinators[sessionId] else {
            if includeQueued, let queued = queuedTurns[sessionId] {
                queued.work.cancel()
                _ = try? await queued.work.value
                queuedTurns.removeValue(forKey: sessionId)
            }
            return
        }
        active.cancelRequested = true
        coordinators[sessionId] = active
        _ = try await boundedTransportCall("session/cancel", args: .object(["request": .object([
            "sessionId": .string(sessionId),
            "cause": .object(["kind": .string("user")]),
        ])]), sessionId: sessionId)
        await waitForCancellation(active)
        if includeQueued, let queued = queuedTurns[sessionId] {
            queued.work.cancel()
            _ = try? await queued.work.value
            queuedTurns.removeValue(forKey: sessionId)
        }
    }

    private func waitForCancellation(_ coordinator: TurnCoordinator) async {
        let completed = await withTaskGroup(of: Bool.self) { group in
            group.addTask {
                _ = try? await coordinator.work.value
                return true
            }
            group.addTask {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                return false
            }
            let result = await group.next() ?? false
            group.cancelAll()
            return result
        }
        if !completed {
            await coordinator.admission.fail()
            coordinator.work.cancel()
            if coordinators[coordinator.sessionId]?.attemptId == coordinator.attemptId {
                coordinators.removeValue(forKey: coordinator.sessionId)
            }
        }
    }

    /// P26 §2.9 ledger mapping: a verifier's model spend is a
    /// `completion-check`, never a `worker-turn`. Maintainer keeps its own
    /// purpose; chat is the user-facing front turn.
    /// Bounded wait for a dying attempt to publish its outcome (including the
    /// single-flight rebuild). Only used after an admission abort, where the
    /// turn is already ending; a running turn is not awaited indefinitely.
    private static func settleDyingAttempt(_ work: Task<BotRemoteTurnResult, Error>) async {
        await withTaskGroup(of: Void.self) { group in
            group.addTask { _ = try? await work.value }
            group.addTask { try? await Task.sleep(nanoseconds: 1_000_000_000) }
            await group.next()
            group.cancelAll()
        }
    }

    static func ledgerPurpose(for kind: BotSessionKind) -> BotModelPurpose {
        switch kind {
        case .chat: return .frontTurn
        case .maintainer: return .memoryMaintenance
        case .verifier: return .completionCheck
        default: return .workerTurn
        }
    }

    private func runTurn(sessionId: String, kind: BotSessionKind,
                         prompt: String, requestId: String,
                         allowSteer: Bool = true,
                         admissionLane: String? = nil,
                         admissionOrder: UInt64? = nil) async throws -> BotRemoteTurnResult {
        if let admissionLane, let admissionOrder {
            await waitForAdmissionOrder(lane: admissionLane, order: admissionOrder)
        }
        if Task.isCancelled { throw CancellationError() }
        _ = try await ensureSession(sessionId: sessionId, kind: kind)
        let origin = BotTurnOrigin(rpcId: requestId)
        let hidden = origin.hidden
        let held = origin.held
        // Never steer into, or queue behind, an attempt opened on a transport
        // this runtime already replaced: that stream may never settle. The
        // fence drops it (recording its interrupted marker) so this turn can
        // start on the current transport.
        await fenceSupersededTurnState(sessionId: sessionId)
        if allowSteer, kind == .chat, !hidden,
           let active = coordinators[sessionId],
           active.generation == transportGeneration,
           !active.terminal,
           active.kind == .chat, !active.hidden {
            do {
                try await enqueueSteer(
                    sessionId: sessionId, coordinator: active,
                    prompt: prompt, requestId: requestId,
                    admissionLane: admissionLane, admissionOrder: admissionOrder)
                let result = try await active.work.value
                // The turn never opened (sealed/dead session). The sender
                // rebuilds it; this message must not be left with the old
                // session's failure — re-admit it against the replacement with
                // the same requestId.
                if result.status != "completed", result.error == "turn_not_started",
                   kind == .chat, !hidden {
                    // The sender may already have rebuilt; only the first
                    // observer creates the replacement.
                    if mainSessionId == sessionId || mainSessionId == nil {
                        _ = try? await rebuildMainSessionOnce(from: sessionId)
                    }
                    let target = await liveMainChatSession(
                        for: sessionId, kind: kind, hidden: hidden)
                    if target != sessionId {
                        return try await runTurn(
                            sessionId: target, kind: kind, prompt: prompt,
                            requestId: requestId)
                    }
                }
                return result
            } catch is AdmissionAborted {
                // A cancelled send must not start a second turn behind the
                // user's back.
                if Task.isCancelled { throw CancellationError() }
                // The turn may be finishing (and rebuilding) right now. Wait
                // for that bounded decision so this message does not open a
                // turn on the session that is being sealed.
                await Self.settleDyingAttempt(active.work)
                // The turn ended/stopped/was replaced while this message
                // waited. Fall through to the normal/queued path, preserving
                // the same requestId; never report an undelivered message as
                // a completed turn.
            }
        }
        // The fence above normally leaves only current-generation entries. If
        // a rebind landed while it was suspended, never await the leftover:
        // its stream belongs to the replaced transport and may never settle.
        let predecessorSettlement = queuedTurns[sessionId]?.settlement
            ?? coordinators[sessionId]?.settlement
        let predecessorGeneration = queuedTurns[sessionId]?.generation
            ?? coordinators[sessionId]?.generation
        if let predecessorSettlement, let predecessorGeneration {
            guard predecessorGeneration == transportGeneration else {
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: nil, status: "interrupted",
                    text: "", error: "transport_replaced")
            }
            let attemptId = UUID().uuidString.lowercased()
            let settlement = BotTurnSettlement()
            let queuedGeneration = predecessorGeneration
            let work = Task { () throws -> BotRemoteTurnResult in
                let result: BotRemoteTurnResult
                do {
                    result = try await self.performQueuedTurn(
                        sessionId: sessionId, kind: kind, prompt: prompt, hidden: hidden,
                        held: held, attemptId: attemptId, requestId: requestId, origin: origin,
                        predecessorSettlement: predecessorSettlement,
                        queuedGeneration: queuedGeneration)
                } catch {
                    await settlement.finish()
                    throw error
                }
                await settlement.finish()
                return result
            }
            if let admissionLane, let admissionOrder {
                advanceAdmissionOrder(lane: admissionLane, order: admissionOrder)
            }
            queuedTurns[sessionId] = QueuedTurn(
                attemptId: attemptId, generation: queuedGeneration,
                settlement: settlement, work: work, cancelled: false)
            return try await work.value
        }
        let liveMain = await liveMainChatSession(for: sessionId, kind: kind, hidden: hidden)
        if liveMain != sessionId {
            return try await runTurn(
                sessionId: liveMain, kind: kind, prompt: prompt, requestId: requestId)
        }
        return try await startCoordinatedTurn(
            sessionId: sessionId, kind: kind, prompt: prompt, hidden: hidden, held: held,
            attemptId: UUID().uuidString.lowercased(), requestId: requestId, origin: origin,
            admissionLane: admissionLane, admissionOrder: admissionOrder)
    }

    private func performQueuedTurn(
        sessionId: String, kind: BotSessionKind, prompt: String, hidden: Bool, held: Bool,
        attemptId: String, requestId: String, origin: BotTurnOrigin,
        predecessorSettlement: BotTurnSettlement, queuedGeneration: UInt64
    ) async throws -> BotRemoteTurnResult {
        let outcome = await waitForPredecessor(
            predecessorSettlement, generation: queuedGeneration)
        let entry = queuedTurns[sessionId]
        let ownsEntry = entry?.attemptId == attemptId
        let callerCancelled = ownsEntry && entry?.cancelled == true
        if ownsEntry { queuedTurns.removeValue(forKey: sessionId) }
        // A rebind while this turn waited belongs to the replaced transport
        // even if the predecessor happened to settle; the caller retries and
        // re-claims the session first.
        if transportGeneration != queuedGeneration {
            return BotRemoteTurnResult(
                sessionId: sessionId, turnId: nil, status: "interrupted",
                text: "", error: "transport_replaced")
        }
        if callerCancelled { return Self.cancelledTurnResult(sessionId: sessionId) }
        switch outcome {
        case .settled:
            let target = await liveMainChatSession(
                for: sessionId, kind: kind, hidden: hidden)
            if target != sessionId {
                return try await runTurn(
                    sessionId: target, kind: kind, prompt: prompt, requestId: requestId)
            }
            return try await startCoordinatedTurn(
                sessionId: sessionId, kind: kind, prompt: prompt, hidden: hidden, held: held,
                attemptId: attemptId, requestId: requestId, origin: origin)
        case .superseded:
            return BotRemoteTurnResult(
                sessionId: sessionId, turnId: nil, status: "interrupted",
                text: "", error: "transport_replaced")
        case .cancelled:
            return Self.cancelledTurnResult(sessionId: sessionId)
        }
    }

    private static func cancelledTurnResult(sessionId: String) -> BotRemoteTurnResult {
        BotRemoteTurnResult(
            sessionId: sessionId, turnId: nil, status: "cancelled", text: "", error: "cancelled")
    }

    private func startCoordinatedTurn(sessionId: String, kind: BotSessionKind,
                                      prompt: String, hidden: Bool, held: Bool,
                                      attemptId: String, requestId: String,
                                      origin: BotTurnOrigin,
                                      admissionLane: String? = nil,
                                      admissionOrder: UInt64? = nil) async throws -> BotRemoteTurnResult {
        let generation = transportGeneration
        let settlement = BotTurnSettlement()
        let work = Task { () throws -> BotRemoteTurnResult in
            do {
                let result = try await self.performCoordinatedTurn(
                    sessionId: sessionId, kind: kind, prompt: prompt, hidden: hidden, held: held,
                    attemptId: attemptId, requestId: requestId, origin: origin)
                await settlement.finish()
                return result
            } catch {
                await settlement.finish()
                throw error
            }
        }
        coordinators[sessionId] = TurnCoordinator(
            sessionId: sessionId, attemptId: attemptId, kind: kind, hidden: hidden,
            generation: generation, requestId: requestId, settlement: settlement, work: work,
            admission: BotAdmissionGate(),
            cancelRequested: false, promptAccepted: false, interruption: nil)
        // The turn now exists. Later messages may observe it and steer; the
        // admission order advances here, not when the long turn finishes.
        if let admissionLane, let admissionOrder {
            advanceAdmissionOrder(lane: admissionLane, order: admissionOrder)
        }
        return try await work.value
    }

    private func performCoordinatedTurn(sessionId: String, kind: BotSessionKind,
                                        prompt: String, hidden: Bool, held: Bool,
                                        attemptId: String, requestId: String,
                                        origin: BotTurnOrigin) async throws -> BotRemoteTurnResult {
        await runtime.beginTurn(sessionId: sessionId, hidden: hidden, held: held, origin: origin)
        var mux: (any DSHMuxConnection)?
        do {
            let opened = try await boundedOpenMux(sessionId: sessionId)
            mux = opened
            try await boundedMuxSend(.object([
                "type": .string("open"), "streamId": .string("follow"),
                "endpoint": .string("session/follow"),
                "payload": .object(["args": .object(["request": .object([
                    "address": .object(["kind": .string("session"), "sessionId": .string(sessionId)]),
                    "maxMessages": .number(64), "assistantStream": .bool(true),
                ])])]),
            ]), mux: opened, sessionId: sessionId)
            try await waitForSnapshot(mux: opened, sessionId: sessionId)
            if coordinators[sessionId]?.attemptId != attemptId {
                await opened.close()
                await finishCoordinatedTurn(sessionId: sessionId, attemptId: attemptId)
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: nil, status: "cancelled", text: "", error: "stale turn attempt")
            }
            if coordinators[sessionId]?.cancelRequested == true {
                await opened.close()
                await finishCoordinatedTurn(sessionId: sessionId, attemptId: attemptId)
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: nil, status: "cancelled", text: "", error: "cancelled")
            }
            try await sendPrompt(sessionId: sessionId, prompt: prompt, mode: "queue", requestId: requestId)
            coordinators[sessionId]?.promptAccepted = true
            // Wake every message that arrived in the pre-accept window; they
            // now steer into this same turn instead of opening a second one.
            await coordinators[sessionId]?.admission.open()
            let result = try await collectTurn(
                mux: opened, sessionId: sessionId, kind: kind, hidden: hidden, attemptId: attemptId)
            // Mark terminal BEFORE any post-turn suspension (`rebuildMainSessionOnce`,
            // `opened.close()`) so back-to-back prompts queue for a fresh `follow`
            // instead of steering into this already-ended turn.
            await markTurnTerminal(sessionId: sessionId, attemptId: attemptId)
            // The visible main turn never opened: the session is sealed or
            // dead. Rebuild it here, before the result reaches anyone waiting
            // on this attempt, so every supplemental message observes the one
            // replacement id instead of racing the sender into the old one.
            if result.status != "completed", result.error == "turn_not_started",
               kind == .chat, !hidden,
               rebuiltTurnNotStartedGeneration != transportGeneration {
                rebuiltTurnNotStartedGeneration = transportGeneration
                _ = try? await rebuildMainSessionOnce(from: sessionId)
            }
            await opened.close()
            if result.status == "interrupted" {
                await recordInterruptedTurnNoticeIfNeeded(
                    sessionId: sessionId, coordinator: coordinators[sessionId].flatMap {
                        $0.attemptId == attemptId ? $0 : nil
                    })
            }
            await finishCoordinatedTurn(sessionId: sessionId, attemptId: attemptId)
            return result
        } catch {
            await markTurnTerminal(sessionId: sessionId, attemptId: attemptId)
            if let mux { await mux.close() }
            // A transport replacement, or the bounded adoption wait, ends the
            // attempt with an explicit interruption. That is not a lost turn:
            // the caller gets a typed result it can retry with the same
            // requestId, instead of a generic cancellation.
            let attempt = coordinators[sessionId].flatMap {
                $0.attemptId == attemptId ? $0 : nil
            }
            await finishCoordinatedTurn(sessionId: sessionId, attemptId: attemptId)
            if let reason = attempt?.interruption {
                await recordInterruptedTurnNoticeIfNeeded(
                    sessionId: sessionId, coordinator: attempt)
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: nil, status: "interrupted",
                    text: "", error: reason)
            }
            // A teardown detaches the unit first, then cancels the attempt. The
            // caller already aborted the visible turn, so cancellation is
            // reported as the same explicit `cancelled` result as before the
            // transport awaits became cancellation-aware.
            if error is CancellationError, !transportIsAttached {
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: nil, status: "cancelled",
                    text: "", error: "cancelled")
            }
            throw error
        }
    }

    private func markTurnTerminal(sessionId: String, attemptId: String) async {
        guard var current = coordinators[sessionId], current.attemptId == attemptId else { return }
        if !current.terminal {
            current.terminal = true
            coordinators[sessionId] = current
            await current.admission.fail()
        }
    }

    private func finishCoordinatedTurn(sessionId: String, attemptId: String) async {
        guard coordinators[sessionId]?.attemptId == attemptId else { return }
        await markTurnTerminal(sessionId: sessionId, attemptId: attemptId)
        await runtime.endTurn(sessionId: sessionId)
        coordinators.removeValue(forKey: sessionId)
    }

    private func sendPrompt(sessionId: String, prompt: String, mode: String,
                            requestId: String) async throws {
        _ = try await boundedTransportCall("session/prompt", args: .object(["request": .object([
            "requestId": .string(requestId), "sessionId": .string(sessionId), "mode": .string(mode),
            "content": .array([.object(["type": .string("text"), "text": .string(prompt)])]),
        ])]), sessionId: sessionId,
            defaultMilliseconds: BotTransportDeadline.promptMilliseconds)
    }

    /// Waiting for the follow stream's snapshot is a handshake: a transport
    /// that accepted `openMux` but never answers must fail here, not leave the
    /// attempt suspended on its next receive.
    private func waitForSnapshot(mux: any DSHMuxConnection,
                                 sessionId: String) async throws {
        try await boundedTransport(
            defaultMilliseconds: BotTransportDeadline.snapshotMilliseconds,
            sessionId: sessionId
        ) {
            while true {
                guard let frame = try await mux.receive() else {
                    throw BotMCPError.unavailable("session/follow ended before its snapshot")
                }
                if frame["type"]?.stringValue == "error" {
                    throw BotMCPError.unavailable(frame["error"]?["message"]?.stringValue ?? "session/follow failed")
                }
                guard frame["type"]?.stringValue == "item",
                      frame["streamId"]?.stringValue == "follow" else { continue }
                let value = frame["value"] ?? .null
                if value["type"]?.stringValue == "snapshot" { return }
                if value["type"]?.stringValue == "end" {
                    throw BotMCPError.unavailable("session/follow ended before its snapshot")
                }
            }
        }
    }

    private func collectTurn(mux: any DSHMuxConnection, sessionId: String,
                             kind: BotSessionKind, hidden: Bool,
                             attemptId: String) async throws -> BotRemoteTurnResult {
        var currentTurn: String?
        var sawTurnStart = false
        var stepStartedAt: Int64?
        var firstDeltaAt: Int64?
        var headerModel: String?
        var headerProvider: String?
        var texts: [String] = []
        var resultTexts: [String] = []
        var toolNames: [String: String] = [:]
        var toolFinals: [String: Bool] = [:]
        var toolWritePaths: [String: String] = [:]
        var toolWriteCreatorSHA: [String: String] = [:]
        var toolCallRecordRefs: [String: String] = [:]
        var toolWriteFullContent: [String: Bool] = [:]
        var currentUserSourceRef: String?
        var recordRefs: [String] = []
        var suppressWrapUp = false
        var lastVisibleSeq: Int?
        var streamReasoningEmitted = false
        var streamToolName = ""
        var streamToolBytes = 0
        var streamToolLastReportedKB = -1
        let live = kind == .chat && !hidden
        func publish(_ frameKind: BotLiveTurnFrame.Kind) {
            guard live else { return }
            publishLiveFrame(BotLiveTurnFrame(
                sessionId: sessionId, turnId: currentTurn, kind: frameKind))
        }
        while true {
            guard coordinators[sessionId]?.attemptId == attemptId else {
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: currentTurn, status: "cancelled",
                    text: "", error: "stale turn attempt")
            }
            // The bounded adoption wait cancels an attempt that a replaced
            // transport never settled. If this attempt was marked interrupted,
            // report that precise outcome instead of a bare cancellation.
            if Task.isCancelled {
                if let interruption = coordinators[sessionId]?.interruption {
                    return BotRemoteTurnResult(
                        sessionId: sessionId, turnId: currentTurn,
                        status: "interrupted", text: texts.joined(),
                        error: interruption)
                }
                throw CancellationError()
            }
            // Idle bound only: a model step may think for minutes before its
            // next frame, but a stream that produced nothing at all for the
            // configured idle budget is a dead connection, not a slow turn.
            let frame: JSONValue?
            do {
                frame = try await BotTransportDeadline.run(
                    milliseconds: sawTurnStart
                        ? BotTransportDeadline.defaultIdleMilliseconds
                        : (turnStartDeadlineOverrideMilliseconds
                            ?? BotTransportDeadline.turnStartMilliseconds)
                ) {
                    try await mux.receive()
                }
            } catch is BotTransportDeadline.Expired {
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: currentTurn,
                    status: "failed", text: texts.joined(), error: "turn_not_started")
            }
            guard let frame else {
                if let interruption = coordinators[sessionId]?.interruption {
                    return BotRemoteTurnResult(
                        sessionId: sessionId, turnId: currentTurn,
                        status: "interrupted", text: texts.joined(),
                        error: interruption)
                }
                if hostParkExpected {
                    return BotRemoteTurnResult(
                        sessionId: sessionId, turnId: currentTurn,
                        status: "interrupted", text: texts.joined(),
                        error: "worker_restarted")
                }
                return BotRemoteTurnResult(sessionId: sessionId, turnId: currentTurn,
                                           status: "failed", text: texts.joined(),
                                           error: "session/follow ended before turn/end")
            }
            if frame["type"]?.stringValue == "error" {
                if let interruption = coordinators[sessionId]?.interruption {
                    return BotRemoteTurnResult(
                        sessionId: sessionId, turnId: currentTurn,
                        status: "interrupted", text: texts.joined(),
                        error: interruption)
                }
                if hostParkExpected {
                    return BotRemoteTurnResult(
                        sessionId: sessionId, turnId: currentTurn,
                        status: "interrupted", text: texts.joined(),
                        error: "worker_restarted")
                }
                return BotRemoteTurnResult(sessionId: sessionId, turnId: currentTurn,
                                           status: "failed", text: texts.joined(),
                                           error: frame["error"]?["message"]?.stringValue ?? "session/follow failed")
            }
            guard frame["type"]?.stringValue == "item",
                  frame["streamId"]?.stringValue == "follow" else { continue }
            let value = frame["value"] ?? .null
            if value["type"]?.stringValue == "assistant-stream" {
                if coordinators[sessionId]?.cancelRequested == true { continue }
                let streamFrame = value["frame"]
                if streamFrame?["type"]?.stringValue == "start" {
                    streamReasoningEmitted = false
                    streamToolName = ""
                    streamToolBytes = 0
                    streamToolLastReportedKB = -1
                    publish(.streamStart)
                }
                if let chunk = streamFrame?["chunk"],
                   let chunkType = chunk["type"]?.stringValue {
                    switch chunkType {
                    case "text-delta":
                        if let text = chunk["text"]?.stringValue, !text.isEmpty {
                            if firstDeltaAt == nil {
                                firstDeltaAt = Int64((value["time"]?.numberValue ?? Double(now())).rounded())
                            }
                            if !suppressWrapUp { publish(.textDelta(text)) }
                        }
                    case "reasoning-delta":
                        if let text = chunk["text"]?.stringValue, !text.isEmpty, !streamReasoningEmitted {
                            streamReasoningEmitted = true
                            publish(.reasoningStarted)
                        }
                    case "block-start":
                        let blockType = chunk["blockType"]?.stringValue?.lowercased() ?? ""
                        if blockType == "reasoning", !streamReasoningEmitted {
                            streamReasoningEmitted = true
                            publish(.reasoningStarted)
                        } else if ["tool_call", "tool-call", "tool_use", "tool-use"].contains(blockType) {
                            let blockName = chunk["name"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                            if !blockName.isEmpty && blockName != streamToolName {
                                streamToolName = blockName
                                streamToolBytes = 0
                                streamToolLastReportedKB = 0
                                publish(.toolCallProgress(name: streamToolName, bytes: 0))
                            }
                        }
                    case "tool-call-delta":
                        let incomingName = chunk["name"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                        let deltaText = chunk["argumentsDelta"]?.stringValue ?? chunk["delta"]?.stringValue ?? ""
                        let deltaLen = deltaText.utf8.count
                        if !incomingName.isEmpty && incomingName != streamToolName {
                            streamToolName = incomingName
                            streamToolBytes = deltaLen
                            streamToolLastReportedKB = streamToolBytes / 1024
                            publish(.toolCallProgress(name: streamToolName, bytes: streamToolBytes))
                        } else {
                            streamToolBytes += deltaLen
                            let kb = streamToolBytes / 1024
                            if !streamToolName.isEmpty && kb > streamToolLastReportedKB {
                                streamToolLastReportedKB = kb
                                publish(.toolCallProgress(name: streamToolName, bytes: streamToolBytes))
                            }
                        }
                    default:
                        break
                    }
                }
                continue
            }
            guard value["type"]?.stringValue == "event", let event = value["event"],
                  let type = event["type"]?.stringValue,
                  let seq = event["seq"]?.intValue else { continue }
            let data = event["data"] ?? .null
            if ["user/message", "assistant/message", "tool/call", "tool/result"].contains(type) {
                let ref = "record://session/\(sessionId)#\(seq)"
                if !recordRefs.contains(ref) { recordRefs.append(ref) }
            }
            let eventTurn = data["turn"]?.intValue.map(String.init)
            if let currentTurn, let eventTurn, currentTurn != eventTurn { continue }
            if coordinators[sessionId]?.cancelRequested == true, type != "turn/end" { continue }
            let eventTime = Int64((event["time"]?.numberValue ?? Double(now())).rounded())
            if type == "turn/start" || type == "user/message" {
                sawTurnStart = true
            }
            if type == "turn/start" { currentTurn = eventTurn ?? currentTurn }
            if ["turn/start", "step/start", "tool/call", "tool/result", "turn/end"].contains(type)
                || (type == "assistant/message" && !suppressWrapUp) {
                publish(.event(event))
            }
            switch type {
            case "turn/start":
                currentTurn = eventTurn ?? currentTurn
                currentUserSourceRef = nil
                if let currentTurn { await runtime.updateTurn(sessionId: sessionId, turnId: currentTurn) }
                stepStartedAt = eventTime
                firstDeltaAt = nil
                let unit = currentTurn ?? "unknown"
                _ = await watchdog.startUnit(
                    kind: watchdogKind(kind), id: "\(sessionId):\(unit)",
                    botId: botId, sessionId: sessionId, startedAt: eventTime, at: eventTime)
            case "request/header":
                if let config = data["header"]?["config"] {
                    if let parsedModel = config["model"]?.stringValue?
                        .trimmingCharacters(in: .whitespacesAndNewlines),
                       !parsedModel.isEmpty {
                        headerModel = parsedModel
                        if kind == .chat { model = parsedModel }
                    }
                    if let parsedProvider = config["provider"]?.stringValue?
                        .trimmingCharacters(in: .whitespacesAndNewlines),
                       !parsedProvider.isEmpty {
                        headerProvider = parsedProvider
                        if kind == .chat { providerName = parsedProvider }
                    }
                }
            case "step/start":
                stepStartedAt = eventTime
                firstDeltaAt = nil
            case "user/message":
                if data["source"]?["kind"]?.stringValue == "user" {
                    if suppressWrapUp {
                        suppressWrapUp = false
                        await runtime.unsuppressText(sessionId: sessionId)
                    }
                }
                await runtime.observeUserMessage(
                    sessionId: sessionId, seq: seq, source: data["source"]?.objectValue)
                if let injected = BotDecisionContextInjectionDetector.detect(
                    eventData: data, sessionID: sessionId, botID: botId,
                    turnID: currentTurn.map { "\(sessionId)#\($0)" }) {
                    await runtime.noteInjectedDecisionMaterial(injected)
                }
                if !hidden {
                    let userCommitSeq = try await appendConversation(
                        type: "conversation.user_message", sessionId: sessionId, seq: seq,
                        data: data, principalKind: kind, time: eventTime, attemptId: attemptId)
                    if userCommitSeq > 0,
                       data["source"]?["kind"]?.stringValue == "user" {
                        currentUserSourceRef = "record://event/\(userCommitSeq)"
                        userSourceRefs[sessionId] = currentUserSourceRef
                    }
                }
            case "assistant/message":
                let text = textBlocks(data["message"]?["content"])
                let usage = data["usage"]
                let duration = max(0, eventTime - (stepStartedAt ?? eventTime))
                let ttft = firstDeltaAt.map { max(0, $0 - (stepStartedAt ?? $0)) }
                let record = BotLLMLedgerRecord(
                    ts: BotLLMLedgerRecord.timestamp(Date(timeIntervalSince1970: Double(eventTime) / 1_000)),
                    botId: botId, sessionId: sessionId,
                    purpose: Self.ledgerPurpose(for: kind),
                    model: data["model"]?.stringValue ?? headerModel ?? model,
                    provider: data["provider"]?.stringValue ?? headerProvider ?? providerName,
                    inputTokens: usage?["inputTokens"]?.intValue ?? 0,
                    outputTokens: usage?["outputTokens"]?.intValue ?? 0,
                    cacheReadTokens: usage?["cacheReadTokens"]?.intValue ?? 0,
                    cacheWriteTokens: usage?["cacheWriteTokens"]?.intValue ?? 0,
                    ttftMs: ttft.map(Int.init), durationMs: Int(duration), status: "ok", errorKind: nil)
                _ = try await ledger.append(record)
                _ = await watchdog.observeUsage(
                    kind: watchdogKind(kind), id: "\(sessionId):\(currentTurn ?? "unknown")",
                    tokens: record.inputTokens + record.outputTokens + record.cacheReadTokens + record.cacheWriteTokens,
                    at: eventTime)
                if !text.isEmpty, !suppressWrapUp {
                    resultTexts.append(text)
                    if !hidden {
                        texts.append(text)
                        lastVisibleSeq = seq
                        _ = try await appendConversation(
                            type: "conversation.assistant_message", sessionId: sessionId, seq: seq,
                            data: .object(["text": .string(text), "role": .string("assistant")]),
                            principalKind: kind, time: eventTime, attemptId: attemptId)
                    }
                }
            case "tool/call":
                let callId = data["callId"]?.stringValue ?? ""
                let name = data["name"]?.stringValue ?? ""
                toolNames[callId] = name
                if name == "write" || name == "edit",
                   let path = Self.toolWritePath(from: data),
                   let relative = Self.workspaceRelativePath(path, root: botRoot()) {
                    toolWritePaths[callId] = relative
                }
                if isContentCardTool(name), let final = contentCardFinal(in: data["arguments"]) {
                    toolFinals[callId] = final
                }
                _ = await watchdog.observeToolCall(
                    kind: watchdogKind(kind), id: "\(sessionId):\(currentTurn ?? "unknown")",
                    name: name, callId: callId, at: eventTime)
                let callCommitSeq = try await appendConversation(
                    type: "conversation.tool_call", sessionId: sessionId, seq: seq,
                    data: data, principalKind: kind, time: eventTime, attemptId: attemptId)
                if callCommitSeq > 0 {
                    toolCallRecordRefs[callId] = "record://event/\(callCommitSeq)"
                }
                if name == "write", let content = Self.toolWriteContent(from: data) {
                    toolWriteFullContent[callId] = true
                    toolWriteCreatorSHA[callId] = Self.contentSHA256(content)
                }
            case "tool/result":
                let callId = data["message"]?["toolCallId"]?.stringValue ?? ""
                let name = toolNames[callId] ?? ""
                let failed = data["message"]?["isError"]?.boolValue == true || data["error"] != nil
                let finalCard = isContentCardTool(name) && toolFinals[callId] == true
                toolFinals.removeValue(forKey: callId)
                if (isQuestionTool(name) || finalCard), !failed {
                    // `final:true` content cards reuse the ask_user seam. This
                    // only drops the rest of the turn's visible text; it never
                    // cancels the turn or rewrites the tool result.
                    suppressWrapUp = true
                    await runtime.suppressText(sessionId: sessionId)
                }
                _ = await watchdog.observeToolResult(
                    kind: watchdogKind(kind), id: "\(sessionId):\(currentTurn ?? "unknown")",
                    name: name, status: failed ? "error" : "ok", callId: callId, at: eventTime)
                var resultData = data
                var writeSources = currentUserSourceRef.map {
                    [BotDerivationSource(record: $0, role: .trigger)]
                } ?? []
                var creatorRecord: String?
                var creatorSHA: String?
                if !failed, name == "write",
                   let callRef = toolCallRecordRefs[callId],
                   let contentSHA = toolWriteCreatorSHA[callId] {
                    creatorRecord = callRef
                    creatorSHA = contentSHA
                    writeSources.append(BotDerivationSource(record: callRef, role: .creator))
                }
                if !failed, let path = toolWritePaths[callId],
                   (currentUserSourceRef != nil || creatorRecord != nil),
                   case var .object(object) = data {
                    object["derivation"] = Self.workspaceFileDerivation(
                        path: path, botID: botId, userRecord: currentUserSourceRef,
                        creatorRecord: creatorRecord)
                    resultData = .object(object)
                }
                toolWritePaths.removeValue(forKey: callId)
                let resultCommitSeq = try await appendConversation(
                    type: "conversation.tool_result", sessionId: sessionId, seq: seq,
                    data: resultData, principalKind: kind, time: eventTime, attemptId: attemptId)
                toolCallRecordRefs.removeValue(forKey: callId)
                toolWriteFullContent.removeValue(forKey: callId)
                toolWriteCreatorSHA.removeValue(forKey: callId)
                if resultCommitSeq > 0,
                   let trace = Self.redactionTrace(in: data),
                   !trace.rules.isEmpty {
                    let record = "record://event/\(resultCommitSeq)"
                    let sessionRecord = "record://session/\(sessionId)#\(seq)"
                    _ = try? await appendConversation(
                        type: "redaction.applied", sessionId: sessionId, seq: seq,
                        data: .object([
                            "sessionId": .string(sessionId),
                            "seq": .number(Double(seq)),
                            "record": .string(record),
                            "sessionRecord": .string(sessionRecord),
                            "rules": .array(trace.rules.map { rule in
                                .object(["rule": .string(rule.name),
                                         "count": .number(Double(rule.count))])
                            }),
                        ]), principalKind: kind, time: eventTime, attemptId: attemptId)
                }
            case "turn/end":
                await markTurnTerminal(sessionId: sessionId, attemptId: attemptId)
                await watchdog.finishUnit(kind: watchdogKind(kind), id: "\(sessionId):\(currentTurn ?? "unknown")")
                let reason = data["reason"]?["kind"]?.stringValue ?? "completed"
                let cancelled = coordinators[sessionId]?.cancelRequested == true
                    || reason == "aborted" || reason == "interrupted"
                let status = cancelled ? "cancelled" : reason == "completed" ? "completed" : "failed"
                let errorReason: String?
                if status == "completed" {
                    errorReason = nil
                } else if status == "cancelled" {
                    errorReason = "cancelled"
                } else {
                    errorReason = data["reason"]?["error"]?["message"]?.stringValue ?? reason
                }
                if kind == .chat, !hidden, !completionObservers.isEmpty {
                    let completion = BotTurnCompletion(
                        sessionId: sessionId,
                        turn: currentTurn ?? eventTurn ?? String(seq),
                        status: status, finalText: texts.last, finalSeq: lastVisibleSeq)
                    for observer in Array(completionObservers.values) { observer(completion) }
                }
                return BotRemoteTurnResult(
                    sessionId: sessionId, turnId: currentTurn ?? eventTurn, status: status,
                    text: kind == .chat && hidden ? "" : resultTexts.joined(),
                    error: errorReason,
                    recordRefs: recordRefs, finalText: resultTexts.last)
            default:
                continue
            }
        }
    }

    private func publishLiveFrame(_ frame: BotLiveTurnFrame) {
        guard !liveObservers.isEmpty else { return }
        for observer in Array(liveObservers.values) { observer(frame) }
    }

    private func isQuestionTool(_ name: String) -> Bool {
        ["ask_user", "show_next_steps", BotDeviceDiscoveryToolNames.discoverDevices].contains { bare in
            name == bare || name.hasSuffix("__\(bare)")
        }
    }

    private func isContentCardTool(_ name: String) -> Bool {
        BotToolCatalog.contentCardNames.contains { bare in
            name == bare || name.hasSuffix("__\(bare)")
        }
    }

    /// Reads `final` from the recorded `tool/call` arguments. DSH records the
    /// model's arguments as a JSON string; accepting an object as well keeps
    /// the projection stable for tests and older recordings. A missing,
    /// non-boolean or unparseable value means "not final" here; the host MCP
    /// validation still rejects a non-boolean call before any card is sent.
    private func contentCardFinal(in value: BotJSONValue?) -> Bool? {
        let object: [String: BotJSONValue]?
        if case .object(let fields)? = value {
            object = fields
        } else if let text = value?.stringValue,
                  let parsed = try? BotJSONValue.parse(Data(text.utf8)),
                  case .object(let fields) = parsed {
            object = fields
        } else {
            object = nil
        }
        guard case .bool(let final)? = object?["final"] else { return nil }
        return final
    }

    static func toolWritePath(from data: BotJSONValue) -> String? {
        var arguments = data["arguments"]
        if case let .string(text)? = arguments {
            arguments = try? BotJSONValue.parse(Data(text.utf8))
        }
        guard let object = arguments?.objectValue else { return nil }
        return object["file_path"]?.stringValue ?? object["path"]?.stringValue
    }

    /// The write tool's durable arguments contain the exact content. An edit
    /// contains only a patch and is therefore not a content source here.
    static func toolWriteContent(from data: BotJSONValue) -> String? {
        var arguments = data["arguments"]
        if case let .string(text)? = arguments {
            arguments = try? BotJSONValue.parse(Data(text.utf8))
        }
        guard let object = arguments?.objectValue,
              let content = object["content"]?.stringValue,
              !content.isEmpty else { return nil }
        return content
    }

    /// Only a path inside this Bot's root becomes a workspaceFile id. The id
    /// is normalized bot-root-relative with no leading slash, empty segment or
    /// `..`; an absolute path outside the root is ignored (no derivation).
    static func workspaceRelativePath(_ raw: String, root: String) -> String? {
        var value = raw
        let prefix = root.hasSuffix("/") ? root : root + "/"
        if value.hasPrefix(prefix) {
            value = String(value.dropFirst(prefix.count))
        } else if value.hasPrefix("/") {
            return nil
        }
        guard !value.isEmpty, !value.hasPrefix("/"), !value.contains("\\") else {
            return nil
        }
        let parts = value.split(separator: "/", omittingEmptySubsequences: false)
        guard !parts.isEmpty else { return nil }
        for part in parts {
            guard !part.isEmpty, part != ".", part != ".." else { return nil }
            guard !part.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) else {
                return nil
            }
        }
        return parts.joined(separator: "/")
    }

    /// Frozen workspaceFile derivation: artifact id is the relative path, no
    /// monotonic version; the real current user turn is the evidence source.
    /// A missing user source never produces a derivation.
    /// SHA-256 over the exact write bytes. The deleted skill producer used to
    /// own this helper; workspace-file derivation still needs the creator
    /// content digest.
    private static func contentSHA256(_ text: String) -> String {
        let digest = SHA256.hash(data: Data(text.utf8))
        return "sha256:" + digest.map { String(format: "%02x", $0) }.joined()
    }

    static func workspaceFileDerivation(path: String, botID: String,
                                        userRecord: String?,
                                        creatorRecord: String? = nil) -> BotJSONValue {
        var sources: [BotJSONValue] = []
        if let userRecord {
            sources.append(.object([
                "record": .string(userRecord),
                "role": .string("trigger"),
                "resource": .object([
                    "kind": .string("workspace-file"),
                    "key": .string(path),
                    "owner": .string(botID),
                    "scope": .string("agent"),
                ]),
            ]))
        }
        if let creatorRecord {
            sources.append(.object([
                "record": .string(creatorRecord),
                "role": .string("creator"),
                "resource": .object([
                    "kind": .string("workspace-file"),
                    "key": .string(path),
                    "owner": .string(botID),
                    "scope": .string("agent"),
                ]),
            ]))
        }
        return .object([
            "artifact": .object([
                "kind": .string("workspaceFile"),
                "id": .string(path),
            ]),
            "sources": .array(sources),
        ])
    }

    private func appendConversation(type: String, sessionId: String, seq: Int,
                                    data originalData: BotJSONValue, principalKind: BotSessionKind,
                                    time eventTime: Int64? = nil,
                                    attemptId: String) async throws -> Int {
        guard coordinators[sessionId]?.attemptId == attemptId else { return -1 }
        let principal = try await ensureSession(sessionId: sessionId, kind: principalKind)
        guard coordinators[sessionId]?.attemptId == attemptId else { return -1 }
        let data: BotJSONValue
        if type == "conversation.tool_result" {
            data = await BotObservationGrantCarrier.enrich(
                originalData,
                callId: originalData["message"]?["toolCallId"]?.stringValue,
                attribution: runtime.grantAttribution)
        } else {
            data = originalData
        }
        return try await runtime.eventWriter.append(
            type: type, principal: principal, data: data,
            eventId: "dsh:\(sessionId):\(seq):\(type)", origin: .dsh(sessionId: sessionId, seq: seq),
            time: eventTime ?? now())
    }

    private func watchdogKind(_ kind: BotSessionKind) -> BotWatchdogUnitKind {
        switch kind {
        case .chat: return .turn
        case .task: return .task
        case .routine: return .routine
        case .verifier, .team, .proactive, .watchdog, .maintainer: return .turn
        }
    }

    private struct RedactionTrace {
        var rules: [(name: String, count: Int)]
    }

    /// Parses the one trace line the Worker appends after redacting a Bot tool
    /// result. The line carries rule names and counts only; the original text
    /// never becomes an event field.
    private static func redactionTrace(in data: BotJSONValue) -> RedactionTrace? {
        let content = data["message"]?["content"]?.arrayValue ?? []
        let text = content.compactMap { block -> String? in
            block["type"]?.stringValue == "text" ? block["text"]?.stringValue : nil
        }.joined(separator: "\n")
        let pattern = #"\[pdsh-redaction rules=((?:[a-z0-9-]+:[0-9]+)(?:,[a-z0-9-]+:[0-9]+)*)\]"#
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: text, range: NSRange(location: 0, length: (text as NSString).length)),
              match.numberOfRanges == 2 else { return nil }
        let rulesText = (text as NSString).substring(with: match.range(at: 1))
        var rules: [(String, Int)] = []
        for entry in rulesText.split(separator: ",") {
            let parts = entry.split(separator: ":", maxSplits: 1)
            guard parts.count == 2, let count = Int(parts[1]), count > 0 else { continue }
            rules.append((String(parts[0]), count))
        }
        rules.sort { $0.0 < $1.0 }
        return rules.isEmpty ? nil : RedactionTrace(rules: rules)
    }

    private func textBlocks(_ content: BotJSONValue?) -> String {
        (content?.arrayValue ?? []).compactMap { block in
            block["type"]?.stringValue == "text" ? block["text"]?.stringValue : nil
        }.joined()
    }
}

/// The completion signal of one turn attempt. It is deliberately separate from
/// the attempt's `Task`: a turn queued behind another must never suspend on
/// `predecessor.value`, because an attempt whose Worker transport was replaced
/// may never settle and would then hold every later send on that session.
/// Polling this flag lets the waiter react to a transport generation change and
/// to its own cancellation as well.
private actor BotTurnSettlement {
    private(set) var isFinished = false

    func finish() {
        isFinished = true
    }
}

/// One active chat turn's admission window. Messages that arrive before the
/// turn's first prompt is accepted wait here; `open` releases them to steer
/// into the same turn, `fail` releases them to the normal/queued path. The
/// gate is fail-safe: once failed, later waiters return false and never hang.
actor BotAdmissionGate {
    private enum State {
        case pending
        case open
        case failed
    }

    private var state: State = .pending
    private var waiters: [BotGateWaiter] = []

    /// Test/observation seam: waiters are released by open/fail; a late
    /// cancellation must never leave an entry behind.
    var waiterCount: Int { waiters.count }

    func wait() async -> Bool {
        switch state {
        case .open: return true
        case .failed: return false
        case .pending:
            break
        }
        let waiter = BotGateWaiter()
        waiters.append(waiter)
        let result = await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                waiter.install(continuation)
            }
        } onCancel: {
            waiter.cancel()
        }
        // Whatever resolved the waiter (open/fail/cancel), the gate must not
        // retain it. A late cancel after this removal is a no-op on the box,
        // so neither the array nor any UUID set can grow.
        waiters.removeAll { $0 === waiter }
        return result
    }

    func open() {
        guard case .pending = state else { return }
        state = .open
        let pending = waiters
        waiters.removeAll()
        for waiter in pending { waiter.resolve(true) }
    }

    func fail() {
        guard case .pending = state else { return }
        state = .failed
        let pending = waiters
        waiters.removeAll()
        for waiter in pending { waiter.resolve(false) }
    }
}

/// One admission-gate continuation. `install` may run after a cancellation or
/// after `open`/`fail` resolved the waiter; the lock keeps exactly one value
/// and resumes the continuation at most once. A late cancellation after the
/// resolution is a no-op, so no UUID/state set can grow.
private final class BotGateWaiter: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Bool, Never>?
    private var resolved: Bool?
    private var cancelled = false

    func install(_ continuation: CheckedContinuation<Bool, Never>) {
        lock.lock()
        if let resolved {
            lock.unlock()
            continuation.resume(returning: resolved)
            return
        }
        if cancelled {
            cancelled = false
            lock.unlock()
            continuation.resume(returning: false)
            return
        }
        self.continuation = continuation
        lock.unlock()
    }

    func resolve(_ value: Bool) {
        lock.lock()
        guard resolved == nil else { lock.unlock(); return }
        resolved = value
        let continuation = self.continuation
        self.continuation = nil
        lock.unlock()
        continuation?.resume(returning: value)
    }

    func cancel() {
        lock.lock()
        guard resolved == nil else { lock.unlock(); return }
        resolved = false
        let continuation = self.continuation
        self.continuation = nil
        if continuation == nil { cancelled = true }
        lock.unlock()
        continuation?.resume(returning: false)
    }
}
