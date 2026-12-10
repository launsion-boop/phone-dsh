// phone-dsh — :dsh / com.phonedsh.dsh.host: the facade that connects the layers.
// SPDX-License-Identifier: MIT
//
// ---- what the facade is for -------------------------------------------------
// Every layer below this file is individually finished and individually tested:
// `:platform` owns the SPIs, `:net` owns the loopback origin and the gateway,
// `:controller` owns the D14 table, `:engine` owns the WebView, `:core` owns the
// wire codec. None of them may import another lane's implementation, so somebody
// has to hold the instances, translate between their vocabularies and answer the
// handshake. That somebody is [DefaultPhoneDshHost], and it is exactly two
// things: a serialiser of controller signals and an owner of the host HELLO.
//
// ---- dependency inversion, or this file would be a second :app --------------
// Everything that has an implementation in another module arrives as a
// constructor parameter typed by its `:platform` / `:net` interface: `EngineHost`
// (not `DemoEngine`), `LoopbackServer`, `GatewaySession`, `Clock`,
// `LifecycleSignals`, `Notifier`. That is why :dsh's build file no longer has
// `api(project(":engine"))`: the facade only knows the interface, and the App is
// the one place that can still name `createDemoEngine`.
//
// ---- what it deliberately does not do yet -----------------------------------
// * It does not bind an origin. `:engine`'s `WebViewEngine` binds its own
//   `LoopbackServer` with the `allowQueryTokenOnChannel` configuration the page
//   needs; a second `start()` here would open a port nothing loads. The injected
//   [loopback] is the handle for the step where the facade owns the origin, and
//   for reading `metrics()`/`lastFailure()` when it does.
// * It does not exchange gateway requests: [gateway] is held so the exec/API lane
//   can find the one session, but nothing in this lane calls `exchange`.
// * It owns the WAL seam and the exec seam, not their internals. `start()` runs
//   `WorkspaceLog.recover()` through [HostWal] before the engine starts; only a
//   successful recovery with a §4.1-legal watermark turns `wal/1` on, and
//   [WalUplink] is the only value that can carry that capability-next-to-
//   watermark pair. `exec/1` comes from [HostExec.defaultTools] / an injected
//   [ExecBridge], and its capability set is non-empty by type, so the HELLO
//   cannot advertise it without a real `phone info` accelerator.
//
// ---- the drain's exit (P10) ------------------------------------------------
// `scenePhase(background)` is a real D14 row (`Running -> Draining`), and
// `Draining` is only survivable if its exit is performed: the epoch close, the
// worker stop, and the `DrainCompleted` signal that makes `Draining -> Parked`
// the next row. This facade owns that exit through [DrainLane] and owns the
// `START_WORKER` / `RESTART_WORKER` effects so `Parked -> Recovering` can reach
// an engine that is actually there. A foreground return while draining is never
// handed to the machine as-is (there is no `Draining -> Running` row): the drain
// finishes and the same `scenePhase(active)` is re-fed afterwards, so the round
// trip stays inside budgets.md §2 instead of growing an edge the contract does
// not have.
//
// ---- the window that guards that drain (L49, completed by L53) --------------
// The D14 row's premise is "no background window". While the platform holds a
// UIDT job or a dataSync foreground service for this turn it has *granted*
// execution authority, and plan §7.9 promises "尽量完成" there; draining then
// abandons a turn the OS was still running (L39 measured exactly that:
// `APP_TURN_FAILED reason=channel_lost` while job 8401 was in its execution
// slot). So `scenePhase(background)` is offered to [WindowHold] first: a
// measured window defers the edge, the edge is fed when the window ends (turn
// complete, 停止本轮, platform stop) or when the bounded hold expires, and an
// unreadable window is treated as no window — a failed reading can cost a turn,
// it can never exempt one. [TurnWindowRead] is the reading; nothing here
// hard-codes `true`.
//
// L53 extended "window" to the phase before the component runs: a UIDT job that
// `JobScheduler.schedule()` accepted but that is still pending on its network
// constraint is a window in place (`TurnWindowPhase.SCHEDULED`), so an early
// HOME after a cold boot no longer drains a turn the platform promised to run.
// The bound is unchanged: [WINDOW_HOLD_MAX_MILLIS] is measured from the
// background edge, so a `SCHEDULED` phase that never starts still expires.

package com.phonedsh.dsh.host

import com.phonedsh.controller.ControllerEffect
import com.phonedsh.controller.ControllerFailure
import com.phonedsh.controller.ControllerSignal
import com.phonedsh.controller.ControllerStateMachine
import com.phonedsh.controller.ControllerBudgets
import com.phonedsh.controller.HostState
import com.phonedsh.controller.NetworkPathStatus
import com.phonedsh.controller.ScenePhase
import com.phonedsh.controller.SignalOutcome
import com.phonedsh.dsh.exec.ExecBridge
import com.phonedsh.dsh.exec.ExecCapability
import com.phonedsh.dsh.exec.ExecControl
import com.phonedsh.dsh.exec.ExecControlOutcome
import com.phonedsh.dsh.exec.ExecEvent
import com.phonedsh.dsh.exec.ExecRequest
import com.phonedsh.dsh.journal.JournalException
import com.phonedsh.dsh.journal.JournalSink
import com.phonedsh.dsh.journal.JournalStore
import com.phonedsh.gateway.GatewaySession
import com.phonedsh.loopback.LoopbackChannelHandler
import com.phonedsh.loopback.LoopbackServer
import com.phonedsh.platform.AppForeground
import com.phonedsh.platform.Clock
import com.phonedsh.platform.DurabilityLevel
import com.phonedsh.platform.EngineHost
import com.phonedsh.platform.EngineHostState
import com.phonedsh.platform.LifecycleSignal
import com.phonedsh.platform.LifecycleSnapshot
import com.phonedsh.platform.LifecycleSignals
import com.phonedsh.platform.NetworkPath
import com.phonedsh.platform.Notifier
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one host facade the App (or a future Activity/view model) holds.
 *
 * It aggregates the engine, the D14 machine, the one channel and the platform
 * ports, and it is the only object that answers the worker HELLO.
 *
 * [state] is the D14 nine-state value (`:controller`'s `HostState`), not the
 * engine's lifecycle: the engine state is an input, the controller state is the
 * host's truth. [start] and [stop] are idempotent and thread-safe.
 */
interface PhoneDshHost {
    /** The D14 host state, hot, always has a value (the boot mapping's state). */
    val state: StateFlow<HostState>

    /** The one WebView host, seen through the `:platform` interface. */
    val engine: EngineHost

    /** The D14 machine this facade drives; read-only to callers. */
    val controller: ControllerStateMachine

    /** The host side of the channel: the HELLO responder. */
    val channel: HostChannel

    /** The HELLO this boot sends; the same value the channel encodes. */
    val hello: HostHello

    /**
     * Whether `start()`'s preparation has finished: recovery was attempted, the
     * HELLO is final and the engine has been started.
     *
     * `start()` returns immediately and does this work on the facade's scope, so
     * a caller that must wait (a test, a splash screen, a boot gate) observes
     * this flow instead of guessing how long recovery takes. It is `false`
     * before `start()`, during recovery and after `stop()`; it becomes `true`
     * even when recovery failed, because the host is then ready with `wal/1` off
     * (see [hello]).
     */
    val ready: StateFlow<Boolean>

    /**
     * The WAL's durability claim, verbatim from the injected [HostWal], or
     * `null` when no WAL is attached at all.
     *
     * Never promoted: on the bench-absent device this is
     * [DurabilityLevel.LEVEL_2_POWER_LOSS_UNVERIFIED], which means the
     * mechanism exists but the power-loss claim is not measured — treat it
     * exactly like level 1. Whether writes are actually accepted is
     * [hello]`.wal`, not this number.
     */
    val durability: DurabilityLevel?

    /**
     * Closes the current WAL epoch in the D18 order and emits the level-2
     * `VFS_ACK`.
     *
     * Level 2 may be produced only here (channel.md §3.2, D18). A caller that
     * needs the durable point waits for this call; a `VFS_BARRIER` that wants
     * level 2 is answered when it returns.
     *
     * @return the close record's `durable_upto`, or `null` when no WAL/VFS sink
     *   is attached or the sink never opened.
     */
    suspend fun closeEpoch(): Long?

    /** The process boot identity behind [hello] (`boot_id` + wall-clock start). */
    val boot: HostBoot

    /** The one upstream exchange, when a transport and a credential provider exist. */
    val gateway: GatewaySession?

    /** The origin handle, when the facade owns the origin; `null` while `:engine` does. */
    val loopback: LoopbackServer?

    /**
     * The frame consumer `:engine` must be constructed with:
     * `createDemoEngine(context, channelHandler = host.channelHandler, ...)`.
     *
     * `:net`'s `LoopbackChannelHandler` is the one seam the engine takes from its
     * host; exposing it here is what makes "the host answers HELLO" testable
     * without a WebView.
     */
    val channelHandler: LoopbackChannelHandler get() = channel

    /**
     * Starts preparation asynchronously; returns immediately.
     *
     * The facade recovers the WAL, finalizes [hello], subscribes to the engine
     * and the OS signals, then starts the engine. Observe [ready] for the point
     * where all of that has happened; a worker HELLO is not answered before it.
     */
    fun start()

    /** Stops the engine and the subscriptions; idempotent. */
    fun stop()

    /**
     * Queues an explicit failure acknowledgement. Returns false unless D14 is
     * currently `Failed`, and true when a reset request is accepted. The actual
     * D14 `UserReset` signal and recovery run on the facade scope after start
     * preparation is ready; callers never edit controller state directly.
     */
    fun resetFailure(): Boolean
}

/**
 * The production facade.
 *
 * Construction is pure: it mints the boot id, builds the initial HELLO and
 * creates the channel, but starts nothing and runs no I/O. [start] returns
 * immediately and launches one preparation job: recovery first, then the final
 * HELLO, the collectors and `engine.start()`. [ready] flips to `true` at the end
 * of that job, and the channel refuses to answer a worker HELLO before it.
 *
 * @param engine the one WebView host; `DemoEngine` satisfies this through
 *   `:platform.EngineHost` without this module naming `:engine`.
 * @param controller the D14 machine, usually `ControllerStateMachine.boot(...)`.
 * @param clock the only time source; every controller signal is stamped with
 *   `monotonicMillis()` because D14 deadlines are durations.
 * @param signals the flattened scene/thermal/battery/network/app-foreground
 *   stream.
 * @param notifier the user-visible surface for the effects this lane owns.
 * @param gateway held for the exec/API lane; `null` until a transport exists.
 * @param loopback held for the origin-ownership step; `null` while `:engine`
 *   binds its own origin.
 * @param wal the WAL seam; production passes
 *   `WorkspaceLog(paths, durability, clock).asHostWal()`. `null` (no log at all)
 *   is honest for tests and for a build without a workspace: `wal/1` stays off
 *   and the watermark stays not-wired.
 * @param journal the journal store (`journal/` in the same workspace), or
 *   `null` for a build with no workspace. It is recovered in [start] before the
 *   HELLO is final and before the engine starts; only a store that recovered
 *   leaves the sink open, and only an open sink accepts `JOURNAL`. There is no
 *   host journal capability to advertise (`channel.md` §4.1), so the HELLO is
 *   identical whether or not this is present.
 * @param exec the `exec/1` bridge. The default builds the `phone` accelerator
 *   ([HostExec.defaultTools]); pass `null` to advertise no `exec/1` (the type-level
 *   zero-tool case) or a prebuilt bridge for a larger tool set.
 * @param lease the `Recovering -> Running` guard; [LeaseProbe.LocalOnly] is the
 *   current single-process topology.
 * @param sessionEpoch the host session incarnation of §4.1. No persisted session
 *   counter exists yet, so the default 0 means "none established" rather than a
 *   plausible-looking number.
 * @param logger the facade's log seam; [HostLog.Println] by default because the
 *   `mseq-watermark` provenance and the `wal/1` on/off reason must be visible.
 * @param onWorkerConsole optional observer for `CONSOLE` text; the App uses it
 *   for the Worker's `XL_DSH_READY` announcement.
 * @param scope where the boot job and the collectors run. Tests inject
 *   `CoroutineScope(Dispatchers.Unconfined)` for determinism; production uses the
 *   default dispatcher and only ever collects `StateFlow`s and one hot stream.
 * @param retryProbe the "one probe succeeded" seam of `Backoff -> Running`
 *   (budgets.md §2). It defaults to one lease check — the only check that row's
 *   Actions column names — through the same [LeaseProbe] the `Recovering ->
 *   Running` guard uses; see [RetryProbe] for why it is not the NWPath check.
 * @param retryPolicy the retry schedule of one `Backoff` entry.
 * @param stateStore `host-state.json` (`PERSIST_HOST_STATE`). `null` keeps the
 *   pre-P15 behaviour — every boot is a cold start — which is honest for a
 *   build with no workspace; the App passes a store so a `Parked` host survives
 *   a kill and the §3 boot mapping is reachable.
 * @param turnWindow the measured answer to "does the OS hold a window for the
 *   running turn"; it guards `Running -> Draining` (plan §7.9). Defaults to
 *   [TurnWindowRead.Platform]; see [WindowHold] for why an unreadable window is
 *   not a window.
 * @param windowHoldMaxMillis the bound on that guard ([WINDOW_HOLD_MAX_MILLIS]).
 * @param windowWatchIntervalMillis how often the window is re-read while the
 *   edge is deferred ([WINDOW_WATCH_INTERVAL_MILLIS]).
 */
class DefaultPhoneDshHost(
    override val engine: EngineHost,
    override val controller: ControllerStateMachine,
    private val clock: Clock,
    private val signals: LifecycleSignals,
    private val notifier: Notifier,
    override val gateway: GatewaySession? = null,
    override val loopback: LoopbackServer? = null,
    private val wal: HostWal? = null,
    private val journal: JournalStore? = null,
    private val lease: LeaseProbe = LeaseProbe.LocalOnly,
    sessionEpoch: Long = 0L,
    random: SecureRandom = SecureRandom(),
    private val logger: HostLog = HostLog.Println,
    private val exec: ExecBridge? = HostExec.defaultTools(clock, controller, wal, logger),
    private val onWorkerConsole: ((String) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val retryProbe: RetryProbe = RetryProbe.leaseCheck(lease),
    private val retryPolicy: RetryPolicy = RetryPolicy.DEFAULT,
    private val stateStore: HostStateStore? = null,
    /**
     * This boot's budgets.md §4 row, selected once from the physical memory
     * ceiling by [HostBudgetTier] (the App reads `MemoryInfo.totalMem`).
     *
     * It is a parameter rather than something the facade measures because the
     * facade has no `Context`: the composition root owns the device and this
     * class owns the budget the device may use.
     *
     * The default is the **smallest** row, [HostBudgetTier.UNMEASURED] (`≤ 3 GiB`
     * → 16 MiB), not the §4 8 GiB row. budgets.md:95-97 only maps a *known*
     * ceiling and never states the unknown case, so "no measurement" gets the
     * same answer as a failed reading: the side that can only shrink a quota.
     * A default of 8 GiB here would have re-opened this lane's own bug for every
     * caller that forgot to measure — a `≤ 3 GiB` device with an 8× file quota.
     */
    private val deviceBudgets: ControllerBudgets = HostBudgetTier.UNMEASURED,
    /**
     * The turn-window reading that guards `Running -> Draining` (plan §7.9).
     *
     * Defaults to [TurnWindowRead.Platform], the `:dsh` background lane's own
     * record, because that is the only reading available without a `Context` and
     * the App's composition root cannot pass one. A composition with no background
     * lane passes [TurnWindowRead.NoBackgroundLane] and says so; no composition
     * hard-codes "the window is there". A read that throws is turned into
     * [TurnWindow.Unreadable] by [WindowHold], and therefore into no window.
     */
    private val turnWindow: TurnWindowRead = TurnWindowRead.Platform,
    /**
     * The longest a measured window may defer `Running -> Draining`.
     *
     * See [WINDOW_HOLD_MAX_MILLIS] for the value and why it is this one. It is a
     * parameter so the bound is testable without waiting minutes.
     */
    private val windowHoldMaxMillis: Long = WINDOW_HOLD_MAX_MILLIS,
    /**
     * How often the window is re-read while the edge is deferred.
     *
     * See [WINDOW_WATCH_INTERVAL_MILLIS]; tests pass a value that never fires and
     * drive [checkWindowHold] themselves.
     */
    private val windowWatchIntervalMillis: Long = WINDOW_WATCH_INTERVAL_MILLIS,
    /**
     * How often a `Running` host closes a WAL epoch (`wal.md` §5.2: every
     * 30–60 s). It is a constructor parameter so the JVM test can prove the
     * timer without waiting the product interval.
     */
    private val epochCloseIntervalMillis: Long = EPOCH_CLOSE_INTERVAL_MILLIS,
) : PhoneDshHost {
    override val boot: HostBoot = HostBoot.generate(clock, random)

    /** The exec lane's contribution to the HELLO; empty when no bridge exists. */
    private val execCapability: ExecCapability =
        exec?.capability ?: ExecCapability.Unavailable

    /**
     * The HELLO value. It starts as the honest "recovery has not run" value and
     * is replaced once, in [start], by one whose [WalUplink] comes from
     * recovery. [HostChannel] reads this property at send time.
     */
    @Volatile
    private var helloState: HostHello = HostHello(
        bootId = boot.bootId,
        sessionEpoch = sessionEpoch,
        fence = HostFence.LOCAL,
        wal = WalUplink.down("recovery has not run; start() not called"),
        exec = execCapability,
    )

    /**
     * The host's actually registered read-only shell accelerators, excluding the
     * phone tool and the remote-effect native accelerators (`ssh` / `scp` /
     * `adb`, exec.md §3), which the shell page must not offer as read-only.
     */
    fun readOnlyAcceleratorNames(): List<String> =
        exec?.capability?.names?.filterNot { it == "phone" || it in REMOTE_EFFECT_ACCELERATORS }.orEmpty()

    /**
     * Runs through the same validated `exec/1` bridge used for Worker EXEC_REQ.
     * This host UI seam cannot create a process or bypass the bridge's admission,
     * idempotency ledger, mounted roots, deadline, or output limits.
     */
    fun runReadOnlyAccelerator(request: ExecRequest): Flow<ExecEvent> {
        val bridge = exec ?: return flow {
            emit(ExecEvent.Error(
                execId = request.execId,
                seq = ExecEvent.SEQUENCE_START,
                code = "unsupported",
                message = "read-only execution is not available on this host",
            ))
        }
        return bridge.onRequest(request)
    }

    /** Cancels one UI-owned execution through the same live ExecBridge control path. */
    fun cancelReadOnlyAccelerator(execId: String): ExecControlOutcome? =
        exec?.onControl(ExecControl.Cancel(execId))

    /** The ordered WAL watermark required by an interactive shell-page request. */
    fun appliedWorkspaceMseq(): Long = wal?.appliedMseq() ?: 0L

    /**
     * The HELLO value, with the WAL numbers read from the live allocator.
     *
     * [helloState] is the boot-time value (recovery's report); this getter
     * refreshes its watermark on every read, and [HostChannel] reads it once per
     * HELLO send. `channel.md` §4.1 derives `next_mseq` from the WAL tail and
     * §9.2 makes the Worker adopt it per connection, so a cached pair is wrong
     * the moment anything else writes the log \u2014 which the App's import lane
     * does. The refresh is skipped (keeping the previous, legal value) when the
     * live pair would violate §4.1, e.g. before recovery has run.
     */
    override val hello: HostHello get() = liveHello()

    private fun liveHello(): HostHello {
        val current = helloState
        val up = current.wal as? WalUplink.Up ?: return current
        val seam = wal ?: return current
        val allocator = seam.allocator()
        val durable = minOf(vfsSink?.durableWatermark ?: 0L, allocator.lastMseq)
        val observed = MseqWatermark.Observed(
            nextMseq = allocator.nextMseq,
            ackedMseq = allocator.lastMseq,
            durableMseq = durable,
        )
        if (!observed.satisfiesHelloRules) {
            logger.warn(
                "live mseq watermark would violate channel.md §4.1 " +
                    "(next_mseq=${observed.nextMseq}, acked_mseq=${observed.ackedMseq}, " +
                    "durable_mseq=${observed.durableMseq}); keeping the boot-time value",
            )
            return current
        }
        return current.copy(wal = up.refreshed(observed))
    }

    private val readyState = MutableStateFlow(false)

    override val ready: StateFlow<Boolean> = readyState.asStateFlow()

    /**
     * The one place a durable write failure becomes a D14 failure.
     *
     * [VfsSink] and [HostChannel] report the attributable store codes here;
     * [handle] turns each report into `ControllerSignal.FailureRaised`, so the
     * transition table closes admission and records the condition instead of
     * only the transport closing. Declared before the sinks because they hold
     * it. It is invoked only after construction (no frame exists before
     * [start] and a channel attachment), so [effects] and [mutableState] are
     * initialized by the time it can run.
     */
    private val writeFailures: WriteFailureSink = WriteFailureSink { reason, detail ->
        handle(ControllerSignal.FailureRaised(reason = reason, detail = detail))
    }

    /**
     * The VFS sink behind `wal/1`; created even when recovery later fails,
     * because the channel needs a place to send a protocol error. It is only
     * [VfsSink.open]ed on a successful recovery, and only then can it mint the
     * proof that allows `wal/1` into the HELLO.
     *
     * It takes no admission gate: channel.md §7 item 6 keeps "flushing and
     * in-flight work" running while admission is closed, so the durability path
     * of a frame the worker already emitted is not a new side effect (P26).
     */
    private val vfsSink: VfsSink? = wal?.let {
        VfsSink(
            wal = it,
            logger = logger,
            failures = writeFailures,
            // budgets.md §4's `single_file_limit` for this device tier; the sink
            // refuses an over-limit mutation with `VFS_REFUSED` (channel.md §8).
            singleFileLimitBytes = deviceBudgets.singleFileBytes,
        )
    }

    /**
     * The journal lane behind `JOURNAL`; `null` when no journal store was
     * injected.
     *
     * Opening it is what lets `HostChannel` persist a record; without it those
     * frames are logged and ignored, never acknowledged. `channel.md` §4.1 has
     * no host journal capability, so this sink's state changes no HELLO member:
     * the open flag is only the dispatch gate, and inventing a capability string
     * for it would be refused by [HostCapabilities] anyway.
     */
    private val journalSink: JournalSink? = journal?.let { JournalSink(it, logger) }

    override val channel: HostChannel = HostChannel(
        hello = { hello },
        logger = logger,
        vfs = vfsSink,
        journal = journalSink,
        exec = exec,
        ready = { readyState.value },
        onConsole = onWorkerConsole,
        failures = writeFailures,
    )

    /** The WAL's own claim, verbatim; `null` when no log was injected. */
    override val durability: DurabilityLevel? = wal?.durabilityClaim()

    private val effects = ControllerEffects(notifier, logger)

    /**
     * The owner of `Draining -> Parked`, i.e. of the drain's exit.
     *
     * budgets.md §2 lists the row's actions (close the epoch, fsync, stop the
     * worker) and returns; before this lane existed no main source set performed
     * them and nothing ever fed `DrainCompleted`, so one `scenePhase(background)`
     * left the host in `Draining` for the life of the process and every return
     * to the foreground was an `ILLEGAL_TRANSITION` (P5/P10). See [DrainLane]
     * for what it performs and for why the deadline is a bound rather than a
     * wait.
     */
    private val drain = DrainLane(
        scope = scope,
        clock = clock,
        closeEpoch = { closeEpoch() },
        waitForResyncs = { remainingMillis ->
            vfsSink?.awaitResyncsSettled(remainingMillis) ?: true
        },
        stopWorker = { stopWorkerForDrain() },
        awaitWorkerStopped = { awaitWorkerStopped() },
        onDeadlineElapsed = { handle(ControllerSignal.DrainDeadlineElapsed) },
        onDrained = { outcome -> onDrained(outcome) },
        logger = logger,
    )

    /**
     * The owner of `Backoff -> Running`, i.e. of the retry schedule's two
     * signals.
     *
     * budgets.md §2's `Running -> Backoff` Actions column says "start the retry
     * schedule" and the `Backoff -> Running` guard needs "Retry-After elapsed
     * ... one probe succeeded"; before this lane existed neither
     * `RetryAfterElapsed` nor `RetryProbeSucceeded` had a producer in any main
     * source set, so one network loss parked the host in `Backoff` for the life
     * of the process (P15 reproduced it on emulator API 35, 2026-11-01). See
     * [RetryLane] for what it performs and for the contract hole it documents.
     */
    private val retry = RetryLane(
        scope = scope,
        clock = clock,
        probe = retryProbe,
        policy = retryPolicy,
        onRetryAfterElapsed = { attempt ->
            logger.info(
                "retry: window elapsed (${attempt.entry.wireName}, attempt ${attempt.attempt}); " +
                    "feeding RetryAfterElapsed",
            )
            handle(ControllerSignal.RetryAfterElapsed)
        },
        onProbeSucceeded = { attempt ->
            logger.info(
                "retry: probe succeeded (${attempt.entry.wireName}, attempt ${attempt.attempt}); " +
                    "feeding RetryProbeSucceeded(leaseVerified=true)",
            )
            handle(ControllerSignal.RetryProbeSucceeded(leaseVerified = true))
        },
        logger = logger,
    )

    /**
     * The guard on `Running -> Draining`: the window (plan §7.9) that defers the
     * background edge, and the bound that ends the deferral.
     *
     * While a window is in place the host keeps `Running` and the turn keeps its
     * execution authority; [checkWindowHold] re-reads the window on
     * [windowWatchIntervalMillis] and feeds the queued edge when it ends. The
     * reading is [turnWindow], a measurement — [WindowHold] converts a failed
     * read into "no window", so the fail-safe direction is the drain.
     */
    private val hold = WindowHold(
        clock = clock,
        window = turnWindow,
        maxHoldMillis = windowHoldMaxMillis,
        logger = logger,
    )

    /** The coroutine that re-reads the window while a background edge is held. */
    private var holdWatch: Job? = null

    /**
     * `true` when a foreground return arrived while the host was `Draining` and
     * the resume is waiting for the drain to finish.
     *
     * §2 has no `Draining -> Running` row, so the facade must not hand that
     * signal to the machine; it re-feeds the same signal after
     * `Draining -> Parked` has been recorded, which is the one legal path back.
     * Guarded by [signalLock] together with [controller] state and [drainArmed].
     */
    private var resumeAfterDrain: Boolean = false

    /**
     * `true` while a [DrainLane] completion is expected for the current
     * `Draining` entry. Guarded by [signalLock] so a foreground return that
     * arrives after [DrainLane] clears `isDraining` and before [onDrained]
     * enters [signalLock] still records [resumeAfterDrain] without arming a
     * second drain.
     */
    private var drainArmed: Boolean = false

    private val mutableState = MutableStateFlow(controller.state)

    override val state: StateFlow<HostState> = mutableState.asStateFlow()

    private val started = AtomicBoolean(false)
    private val resetQueued = AtomicBoolean(false)

    /**
     * Invalidates a boot job that was launched by a previous [start] when
     * [stop] (or a later start) intervened. `started` alone cannot tell an old
     * job from a new one after stop/start.
     */
    private val bootGeneration = AtomicLong(0L)

    /** Serialises `ControllerStateMachine.handle` (the machine is not thread-safe). */
    private val signalLock = Any()

    /**
     * Serialises every epoch close this facade issues: the periodic lane, the
     * planned restart and the drain. A close is a D18 fsync/manifest sequence,
     * so two of them must never interleave; the drain then waits for an
     * in-flight periodic close instead of tearing the same epoch.
     */
    private val epochCloseGate = Mutex()
    private val jobsLock = Any()
    private val jobs = mutableListOf<Job>()

    /**
     * The last `AppForeground`. Starts `true` because a cold start shows an
     * Activity; the first real event overwrites it. Only used to label an engine
     * termination, never to drive a transition on its own.
     */
    @Volatile
    private var foreground: Boolean = true

    /**
     * The last network-path reading the OS reported, or `null` before any.
     *
     * `budgets.md` §2's `Backoff -> Running` guard needs a *satisfied network
     * path*: a fact about now, not a change event. `Running -> Backoff` clears the
     * machine's flag to force a fresh fact, and for a path-driven entry the event
     * that caused it is that fact's successor. For the **upstream 429/5xx** entry
     * the path never changed, so nothing would ever arrive to satisfy the guard
     * and admission stayed closed for the life of the process (every `EXEC_REQ`
     * answered `admission_closed` while the chat kept working). This field lets
     * the facade hand the machine the observation it already has.
     */
    @Volatile
    private var lastPathStatus: NetworkPathStatus? = null

    override fun start() {
        if (synchronized(signalLock) { erasurePark }) return
        if (!started.compareAndSet(false, true)) {
            logger.info("start ignored: the host facade is already started")
            return
        }
        readyState.value = false
        val generation = bootGeneration.incrementAndGet()
        // start() returns here; the expensive part (one cold recovery scan) runs
        // on the facade's scope. The HELLO is not final until the job has built
        // it, so HostChannel refuses worker HELLOs while ready is false.
        val bootJob = scope.launch {
            if (!current(generation)) return@launch
            val uplink = recoverWal()
            if (wal?.hasPendingSessionRewrite() == true) return@launch
            if (!current(generation)) return@launch
            helloState = helloState.copy(wal = uplink)
            openJournal()
            if (!current(generation)) return@launch
            logBoot()
            effects.onBoot(controller)
            // The boot mapping's own effects: the retry schedule first — its
            // remaining window is read from the record this boot consumed — and
            // then a fresh record so the next boot reads this boot's state.
            // `Backoff` is the one booted state whose only exit needs a producer
            // in this process.
            armRetryAfterBoot()
            resumeParkedAfterBoot()
            persistHostState()
            if (!current(generation)) return@launch
            val engineJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                engine.state.collect { onEngineState(it) }
            }
            val signalsJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                signals.events.collect { onLifecycleSignal(it) }
            }
            // The App's own workspace writes (an attachment import) are
            // host-lane mutations: `wal.md` line 3 makes the Worker's in-memory
            // VFS the authority while it runs, so a live Worker cannot see them
            // and its next mseq is one the log already spent. The collector
            // re-establishes the invariant by restarting the Worker at the next
            // boundary (the D14 planned-restart row), which re-anchors its
            // numbering on a live HELLO and re-reads the overlay (wal.md §8).
            val hostLaneJob = launch {
                wal?.hostLaneAppends?.collect { mseq -> onHostLaneAppend(mseq) }
            }
            val epochCloseJob = scope.launch { periodicEpochClose(generation) }
            if (!current(generation)) {
                engineJob.cancel()
                signalsJob.cancel()
                epochCloseJob.cancel()
                return@launch
            }
            synchronized(jobsLock) {
                jobs += engineJob
                jobs += signalsJob
                jobs += hostLaneJob
                jobs += epochCloseJob
            }
            engine.start()
            if (!current(generation)) {
                engine.stop()
                return@launch
            }
            readyState.value = true
            logger.info("host ready: recovery done, HELLO final, engine started")
        }
        synchronized(jobsLock) { jobs += bootJob }
    }

    override fun stop() {
        if (!started.compareAndSet(true, false)) {
            logger.info("stop ignored: the host facade is not started")
            return
        }
        bootGeneration.incrementAndGet()
        readyState.value = false
        retry.release()
        // A stop is not a turn outcome: the deferred background edge is dropped,
        // and a later start must be allowed to defer a fresh one.
        hold.releaseForForeground("the host is stopping")
        val cancelled = synchronized(jobsLock) { jobs.toList().also { jobs.clear() } }
        cancelled.forEach { it.cancel() }
        engine.stop()
        notifier.cancel(ControllerEffects.BOOT_RECOVERY_NOTIFICATION_ID)
        logger.info("host stopped: engine stopped, subscriptions cancelled")
    }

    /**
     * Explicit `Failed -> Recovering` acknowledgement (`D14 UserReset`).
     *
     * Start preparation first, then feed the same serialized signal path as
     * lifecycle/controller events. This keeps the final HELLO/recovery context
     * ready before reset effects boot a replacement worker.
     */
    override fun resetFailure(): Boolean {
        if (controller.state != HostState.FAILED) return false
        if (!resetQueued.compareAndSet(false, true)) return false
        if (!started.get()) {
            try {
                start()
            } catch (failure: Exception) {
                resetQueued.set(false)
                logger.warn("user reset not accepted: host start threw ${failure.javaClass.simpleName}")
                return false
            }
        }
        val generation = bootGeneration.get()
        val job = scope.launch {
            try {
                val isReady = readyState.value || withTimeoutOrNull(USER_RESET_READY_TIMEOUT_MILLIS) {
                    readyState.first { it }
                    true
                } == true
                if (!isReady || !current(generation)) {
                    logger.warn("user reset not applied: boot preparation did not become ready")
                    return@launch
                }
                if (controller.state != HostState.FAILED) {
                    logger.warn("user reset not applied: host left Failed before the reset signal")
                    return@launch
                }
                logger.info("user acknowledged the failed host; feeding D14 UserReset")
                handle(ControllerSignal.UserReset)
            } finally {
                resetQueued.set(false)
            }
        }
        synchronized(jobsLock) { jobs += job }
        job.invokeOnCompletion { synchronized(jobsLock) { jobs.remove(job) } }
        return true
    }

    /** `true` while [generation] is the boot job the facade still wants. */
    private fun current(generation: Long): Boolean =
        started.get() && bootGeneration.get() == generation

    private var erasurePark = false

    /** A §5.3 lease covers the WAL rewrite and the subsequent Bot-store commit. */
    suspend fun acquireErasurePark(shouldResume: () -> Boolean): AutoCloseable {
        synchronized(signalLock) {
            check(started.get() && !erasurePark && controller.state in setOf(HostState.RUNNING, HostState.PARKED)) {
                "引擎当前无法停止写入，请稍后重试"
            }
            erasurePark = true
        }
        fun release() {
            synchronized(signalLock) { erasurePark = false }
            if (started.get() && shouldResume()) handle(ControllerSignal.ScenePhaseChanged(ScenePhase.ACTIVE))
        }
        val owner = Any()
        try {
            if (controller.state == HostState.RUNNING) dispatch(ControllerSignal.ScenePhaseChanged(ScenePhase.BACKGROUND))
            kotlinx.coroutines.withTimeout(30000) {
                state.first { it == HostState.PARKED }
                engine.state.first { it is EngineHostState.Stopped }
                epochCloseGate.lock(owner)
            }
            check(controller.state == HostState.PARKED && engine.state.value is EngineHostState.Stopped)
        } catch (failure: Throwable) {
            if (epochCloseGate.holdsLock(owner)) epochCloseGate.unlock(owner)
            release()
            throw failure
        }
        return AutoCloseable {
            epochCloseGate.unlock(owner)
            release()
        }
    }

    override suspend fun closeEpoch(): Long? = epochCloseGate.withLock { closeEpochUnderGate() }

    /** The gate-held close body, so the periodic lane does not re-lock. */
    private suspend fun closeEpochUnderGate(): Long? = vfsSink?.closeEpoch()

    /**
     * Diagnostic: `true` while the drain of the current `Draining` entry is still
     * performing its row (epoch close / worker stop).
     *
     * Exposed for the JVM tests so "the drain has an exit" is asserted on the
     * facade's own state rather than inferred from a log line.
     */
    internal fun isDrainInFlight(): Boolean = drain.isDraining

    /**
     * Diagnostic: `true` while `scenePhase(background)` is deferred for a measured
     * turn window (plan §7.9).
     *
     * Exposed for the JVM tests, which assert that a window in place keeps the
     * host `Running` instead of inferring it from a log line.
     */
    internal fun isBackgroundEdgeHeld(): Boolean = hold.isHeld

    // ---- wiring -----------------------------------------------------------------

    /**
     * One engine lifecycle observation.
     *
     * The engine state is fed to the machine on every change (so D14 records the
     * termination edge and the facade can see `Running`), and a reachable engine
     * is the trigger for the lease probe that lets `Recovering -> Running` fire.
     */
    internal fun onEngineState(state: EngineHostState) {
        logger.info("engine state: ${describe(state)}")
        handle(HostSignalMapping.engine(state, foreground))
        if (state is EngineHostState.Running) maybeVerifyLease()
    }

    /**
     * One OS lifecycle observation, translated and fed to the machine.
     *
     * `LifecycleSignals` promises exactly one `LifecycleSnapshot` as the first
     * frame of a subscription; its members are expanded here, in the adapter's
     * order, before any single change event. A snapshot is a batch, not a state.
     */
    internal fun onLifecycleSignal(signal: LifecycleSignal) {
        if (signal is LifecycleSnapshot) {
            logger.debug("lifecycle snapshot: ${signal.signals.size} signal(s)")
            for (member in signal.signals) applySignal(member)
            maybeVerifyLease()
            return
        }
        applySignal(signal)
        maybeVerifyLease()
    }

    private fun applySignal(signal: LifecycleSignal) {
        if (signal is AppForeground) {
            // It never drives a transition on its own (see the field). It does end
            // the refusal an *expired* window hold installs: the next background
            // spell is a fresh window. The live hold is released by
            // `scenePhase(active)`, which always follows a real return.
            if (signal.foreground) hold.onForeground()
            foreground = signal.foreground
            logger.debug("app foreground: ${signal.foreground}")
            return
        }
        if (signal is NetworkPath) {
            lastPathStatus = if (signal.available) {
                NetworkPathStatus.SATISFIED
            } else {
                NetworkPathStatus.UNSATISFIED
            }
        }
        val mapped = HostSignalMapping.from(signal) ?: return
        logger.debug("lifecycle signal: ${mapped.label}")
        handle(mapped)
    }

    /**
     * Feeds one signal at monotonic time and publishes the resulting D14 state.
     *
     * `handle` is synchronised because the machine documents that it is not
     * thread-safe: Ktor closes a channel on one thread, the UI pushes scene
     * phases on another.
     *
     * A foreground return while `Draining` is the one signal this facade never
     * hands to the machine as-is. §2 has no `Draining -> Running` row, so the
     * machine would refuse it (`ILLEGAL_TRANSITION`) and the App would stay
     * unusable until a force-stop — exactly the P5/P10 defect. The facade lets
     * the drain finish and then re-feeds the same `scenePhase(active)`, which
     * *is* a row (`Parked -> Recovering`), so the round trip stays inside the
     * table instead of adding an edge to it.
     *
     * A *background* edge is queued the same way when the measured turn window
     * is in place: §2's `Running -> Draining` row has "no background window" as
     * its premise (plan §7.9), so [WindowHold] defers it until the window ends or
     * the bounded hold expires. The machine still owns the row; the facade only
     * decides when its guard is satisfied.
     *
     * `internal` because it is the facade's one signal entry point and two
     * callers are not `LifecycleSignals`: the retry lane (in this module) and a
     * future model edge, whose `UpstreamUnavailable(429)` is a D14 signal with
     * no OS observation behind it. The machine stays the only place that decides
     * what a signal means.
     */
    internal fun handle(signal: ControllerSignal) {
        if (signal is ControllerSignal.ScenePhaseChanged) {
            if (signal.phase == ScenePhase.BACKGROUND) {
                val isRunning = synchronized(signalLock) { controller.state == HostState.RUNNING }
                if (isRunning && holdBackgroundEdge()) return
            } else if (signal.phase == ScenePhase.ACTIVE) {
                var armMissingDrain = false
                var missingDrainDeadline: Long? = null
                var startRecoveringWorker = false
                var handled = false
                var logForegroundInDraining = false
                synchronized(signalLock) {
                    when (controller.state) {
                        HostState.RUNNING -> {
                            if (hold.releaseForForeground("the app came back to the foreground")) {
                                logger.info(
                                    "window: scenePhase(active) in Running released the held background edge; " +
                                        "no D14 edge is taken (none exists out of Running, and none is needed)",
                                )
                                handled = true
                            }
                        }

                        HostState.DRAINING -> {
                            resumeAfterDrain = true
                            logForegroundInDraining = true
                            if (!drainArmed) {
                                // No drain was ever armed for this Draining entry
                                // (a boot mapping cannot produce this, but a
                                // composition that armed nothing would). Arm one
                                // now so the exit is taken instead of waiting.
                                drainArmed = true
                                armMissingDrain = true
                                missingDrainDeadline = controller.drainDeadlineAtMillis
                            }
                            handled = true
                        }

                        HostState.RECOVERING -> {
                            startRecoveringWorker = true
                        }

                        else -> Unit
                    }
                }
                if (logForegroundInDraining) {
                    logger.info("scenePhase(active) in Draining: the drain finishes first, then the resume")
                    if (armMissingDrain) {
                        logger.warn("no drain was in flight in Draining; arming it now to take the exit")
                        drain.arm(missingDrainDeadline)
                        if (drain.isDraining) drain.foregroundReturn()
                    } else {
                        drain.foregroundReturn()
                    }
                }
                if (handled) return
                if (startRecoveringWorker) {
                    // `Parked -> Recovering` starts the worker; an already-Recovering
                    // host has no such row, so a return here must not stall in a
                    // state whose only exit is the lease check.
                    startWorker("foreground return in Recovering")
                }
            }
        }
        dispatch(signal)
    }

    /**
     * Offers one `scenePhase(background)` to the measured turn window.
     *
     * A `SCHEDULED` window (accepted by the platform, component not started yet)
     * defers the edge exactly like a `RUNNING` one: the drain's premise is "no
     * background window", and an accepted UIDT job or foreground-service start is
     * a window. The log names the phase so the two readings are distinguishable.
     *
     * @return `true` when the edge is deferred (the caller must not feed it), i.e.
     *   a window is in place. `false` for no window, an unreadable window and a
     *   hold that already expired — all three feed the edge, which is the
     *   fail-safe direction.
     */
    private fun holdBackgroundEdge(): Boolean {
        val heldWindow = hold.hold() ?: return false
        startHoldWatch()
        logger.info(
            "window: scenePhase(background) with a ${heldWindow.backend.wireName} window in place " +
                "(phase=${heldWindow.phase.wireName}); keeping Running (plan §7.9). The window " +
                "watch feeds the edge when the window ends, and at the latest after " +
                "$windowHoldMaxMillis ms",
        )
        return true
    }

    /**
     * The coroutine behind a held edge: re-read the window on the facade's scope
     * until [checkWindowHold] says the hold is gone.
     *
     * Armed once per hold; a second `scenePhase(background)` while one is held
     * does not start a second watch. The job is in [jobs], so [stop] cancels it.
     */
    private fun startHoldWatch() {
        synchronized(jobsLock) {
            if (holdWatch?.isActive == true) return
            val job = scope.launch {
                while (true) {
                    delay(windowWatchIntervalMillis)
                    if (!checkWindowHold()) return@launch
                }
            }
            holdWatch = job
            jobs += job
            job.invokeOnCompletion { synchronized(jobsLock) { jobs.remove(job) } }
        }
    }

    /**
     * One look at a held window.
     *
     * @return `true` while the hold is still in place (the watch keeps polling).
     *
     * `internal` so the JVM tests drive the transition deterministically instead
     * of waiting on a wall clock: the fake window changes, one call here, and the
     * deferred edge is fed inline.
     */
    internal fun checkWindowHold(): Boolean {
        val release = hold.check() ?: return hold.isHeld
        onWindowReleased(release)
        return false
    }

    /**
     * Feeds the deferred `scenePhase(background)` once the window is gone (or the
     * bound expired).
     *
     * The row it takes is the ordinary `Running -> Draining`, so the drain's exit
     * — epoch close, worker stop, `Draining -> Parked` — is unchanged; this method
     * only decides *when* it is fed. A host that has already left `Running` (a
     * racing engine termination, a failure) does not have that row any more, and a
     * visible app makes the queued edge stale: both drop it with a log line
     * instead of inventing an edge.
     */
    private fun onWindowReleased(release: WindowHold.Release) {
        if (controller.state != HostState.RUNNING) {
            logger.warn(
                "window: the hold ended (${release.reason.wireName}) but the host is now " +
                    "${controller.state.wireName}; the deferred edge has no row from there",
            )
            return
        }
        if (foreground) {
            logger.info(
                "window: the hold ended (${release.reason.wireName}) with the app visible again; " +
                    "the deferred scenePhase(background) is dropped",
            )
            return
        }
        logger.info(
            "window: feeding the deferred scenePhase(background) " +
                "(reason=${release.reason.wireName}, window=${release.backend.wireName}/" +
                "${release.phase.wireName}, held ${release.heldMillis} ms); " +
                "the ordinary Draining -> Parked exit runs now",
        )
        dispatch(ControllerSignal.ScenePhaseChanged(ScenePhase.BACKGROUND))
    }

    private fun dispatch(signal: ControllerSignal) {
        val atMillis = clock.monotonicMillis()
        val outcome = synchronized(signalLock) {
            if (erasurePark && controller.state == HostState.PARKED) return
            controller.handle(signal, atMillis).also { result ->
                mutableState.value = controller.state
                updateDrainTrackingLocked(result)
            }
        }
        finishDispatch(outcome, signal)
    }

    private fun dispatchIfState(expectedState: HostState, signal: ControllerSignal) {
        val atMillis = clock.monotonicMillis()
        val outcome = synchronized(signalLock) {
            if (controller.state != expectedState) return
            if (erasurePark && controller.state == HostState.PARKED) return
            controller.handle(signal, atMillis).also { result ->
                mutableState.value = controller.state
                updateDrainTrackingLocked(result)
            }
        }
        finishDispatch(outcome, signal)
    }

    private fun updateDrainTrackingLocked(outcome: SignalOutcome) {
        if (outcome !is SignalOutcome.Transitioned) return
        val record = outcome.record
        if (record.to == HostState.DRAINING) {
            resumeAfterDrain = false
            drainArmed = ControllerEffect.ARM_DRAIN_DEADLINE in record.effects
        } else if (record.from == HostState.DRAINING) {
            drainArmed = false
            resumeAfterDrain = false
        }
    }

    private fun finishDispatch(outcome: SignalOutcome, signal: ControllerSignal) {
        report(outcome)
        effects.onOutcome(outcome, controller)
        applyHostEffects(outcome, signal)
        // The machine records an NWPath observation in `Backoff` without taking
        // an edge ("network path recorded for the Backoff guard"); the retry
        // lane is what turns that observation into a probe. It only *waits* on
        // this value — the D14 signal was the one fed above.
        if (signal is ControllerSignal.NetworkPathChanged && controller.state == HostState.BACKOFF) {
            retry.onNetworkPath(signal.status == NetworkPathStatus.SATISFIED)
            return
        }
        // An entry into `Backoff` that did not come from the path (an upstream
        // 429/5xx) has no path event behind the guard. `budgets.md` §2's guard is
        // about the path *now*, and the last reading is the host's observation of
        // it, so feed that one instead of waiting for a change that will not
        // come. Only a SATISFIED reading reopens anything: an unsatisfied one has
        // nothing to add, and `null` (never observed) stays unknown.
        if (controller.state == HostState.BACKOFF && lastPathStatus == NetworkPathStatus.SATISFIED) {
            logger.info(
                "Backoff guard: the last observed network path is satisfied; " +
                    "recording that observation so the retry probe can run",
            )
            handle(ControllerSignal.NetworkPathChanged(NetworkPathStatus.SATISFIED))
        }
    }

    /**
     * Performs the effects of a row that belong to this facade rather than to the
     * notifier surface.
     *
     * Two groups are owned here:
     * * `ARM_DRAIN_DEADLINE` — the drain's exit ([drain]); `START_BACKGROUND_TASK`
     *   is reported by it as "in-process, no window opened by the drain", never as
     *   a silent drop. The APK *does* declare the background service: the merged
     *   `:dsh` manifest ships `TurnForegroundService` / `TurnJobService` /
     *   `TurnStopReceiver` / `BootReceiver`, and `aapt2` shows them in the packaged
     *   APK. Whether a window is *in place for this turn* is a reading
     *   ([TurnWindowRead]), and the drain row is only fed when that reading says
     *   no window is there;
     * * `START_WORKER` / `RESTART_WORKER` — the `:engine` seam. Without these the
     *   resume path `Parked -> Recovering` would reach `Recovering` with a
     *   stopped worker, and `Recovering -> Running` waits for an engine that
     *   nobody started. That would be the same dead end one state later.
     *
     * Two more are owned by the lanes this facade holds, added by P15:
     * * `START_RETRY_SCHEDULE` — [retry], armed once per `Backoff` entry. It is
     *   the only producer of the two signals that end that state;
     * * `PERSIST_HOST_STATE` — [stateStore], so the §3 boot mapping has a file
     *   to read.
     *
     * `CLOSE_EPOCH` / `FSYNC_MATERIALIZED` / `STOP_WORKER` on `Draining -> Parked`
     * are *not* performed here: the drain lane performed them before it fed
     * `DrainCompleted`, and a second close would tear the epoch it just closed.
     */
    private fun applyHostEffects(outcome: SignalOutcome, signal: ControllerSignal) {
        when (outcome) {
            is SignalOutcome.Transitioned -> {
                val record = outcome.record
                if (ControllerEffect.FORCE_DRAIN_DEADLINE in record.effects) {
                    abortInFlightWork("forced by the drain deadline")
                }
                if (ControllerEffect.RE_RUN_RECOVERY in record.effects) {
                    readyState.value = false
                    notifier.cancel(ControllerEffects.HOST_FAILURE_NOTIFICATION_ID)
                    resetFailedHostWorker(record.signal)
                }
                if (ControllerEffect.ARM_DRAIN_DEADLINE in record.effects) {
                    drain.arm(controller.drainDeadlineAtMillis)
                }
                if (ControllerEffect.RESTART_WORKER in record.effects) {
                    // A restart must stop the page it is replacing; `startWorker`
                    // alone is a no-op while the engine is Running, which is why
                    // the planned-restart row used to leave the old Worker (and
                    // its stale VFS) in place.
                    restartWorker(record.signal)
                } else if (ControllerEffect.START_WORKER in record.effects) {
                    startWorker(record.signal)
                }
                if (record.to == HostState.RECOVERING &&
                    ControllerEffect.RESTART_WORKER !in record.effects &&
                    ControllerEffect.RE_RUN_RECOVERY !in record.effects
                ) {
                    // Re-check lease when entering Recovering in case StateFlow conflated a rapid
                    // Running -> Stopped -> Running transition before the engine collector resumed.
                    // Skip when RESTART_WORKER or RE_RUN_RECOVERY is stopping the old Worker asynchronously.
                    maybeVerifyLease()
                }
                if (record.from == HostState.BACKOFF && record.to != HostState.BACKOFF) {
                    // The exit was taken (or another row took the state): no
                    // window of the old entry may fire in the new state.
                    retry.release()
                }
                if (ControllerEffect.START_RETRY_SCHEDULE in record.effects) {
                    armRetry(record.signal, signal)
                }
                if (ControllerEffect.PERSIST_HOST_STATE in record.effects) persistHostState()
                if (record.from == HostState.DRAINING) {
                    logger.debug(
                        "drain actions already performed by the drain lane (${record.signal}); " +
                            "no second epoch close here",
                    )
                }
            }

            is SignalOutcome.Observed -> {
                // The machine records the force on the drain; the abort itself is
                // the transport teardown below (the worker stop), which is the
                // only "in-flight request" surface this host has per connection.
                if (ControllerEffect.FORCE_DRAIN_DEADLINE in outcome.effects) {
                    abortInFlightWork("forced by the drain deadline signal")
                }
            }

            is SignalOutcome.Rejected -> Unit
        }
    }

    /**
     * Arms the retry schedule of a `Backoff` entry.
     *
     * The entry decides whether a `Retry-After` exists at all: an NWPath
     * unsatisfied row has no HTTP response behind it (the contract hole
     * [RetryLane] documents), an upstream 429/5xx may have one — but nothing in
     * this composition produces `UpstreamUnavailable` yet, so no hint is ever
     * available here and the schedule's own delay is the window. The branch
     * stays explicit so the model edge can pass a hint the day it exists.
     */
    private fun armRetry(label: String, signal: ControllerSignal) {
        val entry = when (signal) {
            is ControllerSignal.NetworkPathChanged -> RetryLane.Entry.NETWORK_PATH
            is ControllerSignal.UpstreamUnavailable -> RetryLane.Entry.UPSTREAM
            // Only those two rows carry the effect; anything else would mean the
            // table grew a third Backoff entry and this switch must learn it.
            else -> null
        }
        if (entry == null) {
            logger.warn("START_RETRY_SCHEDULE on '$label' is not a Backoff entry this facade knows")
            return
        }
        retry.arm(entry)
    }

    /**
     * Arms the retry schedule when the boot mapping itself restored `Backoff`
     * (budgets.md §3: persisted `Backoff` -> `Backoff`).
     *
     * The boot mapping emits `START_RETRY_SCHEDULE` as an initial effect, and
     * that state has no other exit: without this call a host killed in
     * `Backoff` would boot into the same dead end. The remainder of the window
     * comes from `host-state.json`'s `backoff_until_ms` (the Swift reference
     * persists the same field), so a restart does not restart the schedule; a
     * missing or already-past deadline arms the ordinary first window instead
     * of trapping the host.
     */
    /**
     * A cold start happens in the foreground, so a host that booted from the
     * persisted `Parked` must be fed `scenePhase(active)` — otherwise nothing in
     * the D14 table is a legal edge out of `Parked`, admission stays closed, and
     * every `exec` is refused until the user backgrounds the app and returns.
     *
     * Measured 2026-11-02: kill the app after a turn that finished in the
     * background, relaunch, and the run button is disabled with
     * "宿主不可用：Parked" while `exec refused: admission closed` repeats. A
     * HOME round trip then drove `Parked -> Recovering -> Running`, which is
     * exactly the edge this call supplies at the moment it is already true.
     */
    private fun resumeParkedAfterBoot() {
        if (controller.state != HostState.PARKED) return
        logger.info(
            "boot restored Parked: the app starts in the foreground, " +
                "so feeding scenePhase(active) to take the one legal exit",
        )
        handle(ControllerSignal.ScenePhaseChanged(ScenePhase.ACTIVE))
    }

    private fun armRetryAfterBoot() {
        if (controller.state != HostState.BACKOFF) return
        val remaining = stateStore?.load()?.backoffUntilMillis?.let { deadline ->
            (deadline - clock.nowMillis()).coerceAtLeast(0L)
        }
        logger.info(
            "boot restored Backoff: arming the retry schedule " +
                "(${remaining?.let { "remaining window $it ms" } ?: "the schedule's first delay"})",
        )
        retry.arm(RetryLane.Entry.BOOT, firstWindowMillis = remaining)
    }

    /**
     * One App-lane workspace write: the Worker's VFS is now behind the WAL.
     *
     * `wal.md` line 3 is the rule: "the in-memory VFS of the worker is the single
     * authority while it runs". A host-lane write is therefore only representable
     * when no Worker holds the VFS — so a live one is restarted, which is the D14
     * `PlannedRestartRequested` row (`Running -> Recovering`, "close admission,
     * close the epoch, restart WebContent at a tool-call boundary"). The fresh
     * Worker boots from the re-packed overlay (so it sees the imported file) and
     * adopts the live `next_mseq` from its HELLO (`channel.md` §9.2), which is
     * what stops the next `VFS_MUT` from colliding with the mseq the App took.
     *
     * Outside `Running` there is nothing to re-anchor: `Parked` has no Worker,
     * `Recovering` is about to boot one (its HELLO is live), and `Backoff` /
     * `Failed` / `Remote` do not run tool work.
     */
    internal fun onHostLaneAppend(mseq: Long) {
        val state = controller.state
        logger.info(
            "host-lane workspace write at mseq $mseq (the App's own VFS lane); " +
                "worker state=${state.wireName}",
        )
        if (state != HostState.RUNNING) {
            logger.info(
                "no live Worker to re-anchor for mseq $mseq " +
                    "(next Worker boot adopts the live allocator from its HELLO)",
            )
            return
        }
        logger.info(
            "planned restart: a host-lane write left the live Worker's VFS and numbering stale, " +
                "so the Worker is restarted at this boundary (budgets.md §2 planned-restart row)",
        )
        handle(ControllerSignal.PlannedRestartRequested)
    }

    /**
     * Performs `PERSIST_HOST_STATE` (budgets.md §2's Actions column, emitted on
     * every transition and on the boot mapping).
     *
     * A failed write is logged, not raised: §2 has no row for it, the D14 state
     * has already been recorded, and the next transition writes again.
     */
    private fun persistHostState() {
        val store = stateStore
        if (store == null) {
            logger.debug("effect 'persist host-state.json atomically' has no store in this composition")
            return
        }
        store.save(controller, retry.backoffUntilMillis)
    }

    /**
     * Ends the in-flight channel work of a drain: admission is already closed
     * (no new `VFS_MUT` is accepted), and the connection is torn down by the
     * worker stop that follows. Logged so the effect has a visible owner.
     */
    private fun abortInFlightWork(reason: String) {
        logger.warn("drain aborts in-flight channel work ($reason): admission is closed, the worker is stopped")
    }

    /**
     * Starts the engine for a row that asks for a worker (`START_WORKER`,
     * `RESTART_WORKER`, or a foreground return in `Recovering`).
     *
     * `EngineHost.start()` is idempotent and ignores a start while Starting or
     * Running, so this is safe to call on every such row; the log line is what
     * makes a refused start visible instead of a silent no-op.
     */
    private fun startWorker(reason: String) {
        when (val current = engine.state.value) {
            is EngineHostState.Running, EngineHostState.Starting -> logger.info(
                "worker already up (${describe(current)}); no second start for '$reason'",
            )

            EngineHostState.Recovering -> logger.info(
                "engine is recovering on its own; the restart is the engine's, not a second start ('$reason')",
            )

            EngineHostState.Stopped, is EngineHostState.Failed -> {
                logger.info("worker start requested by '$reason' from ${describe(current)}")
                if (wal?.hasPendingSessionRewrite() == true) {
                    val generation = bootGeneration.get()
                    scope.launch {
                        try {
                            epochCloseGate.withLock { wal.recoverSessionRewrite() }
                            if (current(generation) && engine.state.value is EngineHostState.Stopped) engine.start()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            handle(ControllerSignal.FailureRaised(ControllerFailure.HOST_DEFECT, "closed-session rewrite recovery failed"))
                        }
                    }
                } else engine.start()
            }
        }
    }

    /**
     * Stops a live Worker and boots a fresh one (the `RESTART_WORKER` effect).
     *
     * Runs on the facade's scope because the stop is asynchronous: the engine
     * must report `Stopped` before `start()` is meaningful (`EngineHost.start()`
     * ignores a start while the previous page is still shutting down). The epoch
     * is closed in between, which is the row's `CLOSE_EPOCH` action and what
     * makes the imported bytes durable before the new Worker reads the overlay.
     */
    private fun restartWorker(reason: String) {
        scope.launch {
            val current = engine.state.value
            val live = current is EngineHostState.Running ||
                current is EngineHostState.Starting ||
                current === EngineHostState.Recovering
            if (live) {
                logger.info("planned restart ($reason): stopping the live Worker")
                engine.stop()
                if (!awaitWorkerStopped()) {
                    logger.warn(
                        "planned restart ($reason): the Worker did not report stopped within " +
                            "$WORKER_STOP_BOUND_MILLIS ms; the fresh start follows anyway",
                    )
                }
            }
            closeEpochForRestart(reason)
            if (controller.state == HostState.RECOVERING) {
                startWorker("planned restart ($reason)")
            } else {
                logger.info(
                    "planned restart ($reason): the host is ${controller.state.wireName}, " +
                        "so the Worker is not started from here",
                )
            }
        }
    }

    /** Performs the host-owned `RE_RUN_RECOVERY` action for D14 UserReset. */
    private fun resetFailedHostWorker(reason: String) {
        val generation = bootGeneration.get()
        val job = scope.launch {
            try {
                val currentEngine = engine.state.value
                val engineMayOwnWorker = currentEngine is EngineHostState.Running ||
                    currentEngine is EngineHostState.Starting || currentEngine is EngineHostState.Recovering
                if (engineMayOwnWorker) {
                    logger.info("user reset ($reason): stopping the failed Worker before recovery")
                    engine.stop()
                    if (!awaitWorkerStopped()) {
                        logger.warn(
                            "user reset ($reason): Worker did not report stopped within " +
                                "$WORKER_STOP_BOUND_MILLIS ms; recovery continues",
                        )
                    }
                }
                if (!current(generation) || controller.state != HostState.RECOVERING) return@launch

                // budgets.md §2's Failed -> Recovering action is "re-run
                // recovery", not a planned restart: it does not close the
                // epoch. A close here is what deadlocked the device, because
                // the only party that could repair the held resync was the
                // Worker this reset had just stopped. The log's cached outcome
                // and sticky fatal are cleared so this pass is a real recovery
                // (the first recover() of a process returns the boot outcome
                // and closeEpoch() makes every later write throw).
                val seam = wal
                if (seam != null) {
                    seam.resetForRecovery()
                    if (!current(generation) || controller.state != HostState.RECOVERING) return@launch
                }

                // The controller effect is a real recovery pass, not only a
                // state transition: reseed the VFS proof and HELLO before the
                // replacement Worker starts.
                val uplink = recoverWal()
                helloState = helloState.copy(wal = uplink)
                if (seam != null && uplink !is WalUplink.Up) {
                    logger.warn(
                        "user reset ($reason): recovery did not reopen wal/1; " +
                            "the replacement Worker is not started and the host stays Failed",
                    )
                    return@launch
                }
                openJournal()
                if (!current(generation) || controller.state != HostState.RECOVERING) return@launch
                startWorker("user reset ($reason)")
                readyState.value = true
                logger.info("user reset recovery complete: replacement Worker start requested")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("user reset recovery failed (${failure.javaClass.simpleName}); returning to Failed")
                handle(
                    ControllerSignal.FailureRaised(
                        reason = ControllerFailure.HOST_DEFECT,
                        detail = "user reset recovery failed",
                    ),
                )
            }
        }
        synchronized(jobsLock) { jobs += job }
        job.invokeOnCompletion { synchronized(jobsLock) { jobs.remove(job) } }
    }

    /** The row's `CLOSE_EPOCH`: reported, never fatal to the restart itself. */
    private suspend fun closeEpochForRestart(reason: String) {
        if (vfsSink == null) return
        try {
            closeEpoch()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // VfsSink already reported it through the write-failure lane when the
            // code was attributable (D14 failure); the restart still proceeds so
            // the host does not stay in Recovering behind a bad epoch.
            logger.warn(
                "planned restart ($reason): the epoch close failed " +
                    "(${failure.javaClass.simpleName}); continuing with the restart",
            )
        }
    }

    /** `STOP_WORKER` of the `Draining -> Parked` row: the drain lane's own seam. */
    private fun stopWorkerForDrain() {
        logger.info("drain stops the worker (STOP_WORKER of Draining -> Parked)")
        engine.stop()
    }

    /**
     * Waits for the worker to really be gone: `Parked` means "WebContent stopped"
     * (§1), so the drain must not report the completion before that is true.
     *
     * Bounded: a stop that never reports must not hold the host in `Draining`
     * either, which is the dead end this lane exists to remove.
     */
    private suspend fun awaitWorkerStopped(): Boolean = withTimeoutOrNull(WORKER_STOP_BOUND_MILLIS) {
        engine.state.first { it is EngineHostState.Stopped || it is EngineHostState.Failed }
        true
    } ?: false

    /** The drain lane's one completion: `Draining -> Parked`, then any resume. */
    private fun onDrained(outcome: DrainLane.DrainOutcome) {
        logger.info(
            "drain of this Draining entry is complete (${outcome.reason.wireName}, " +
                "durable_upto=${outcome.durableUpto ?: -1}, worker_stopped=${outcome.workerStopped})",
        )
        val atMillis = clock.monotonicMillis()
        val signal = ControllerSignal.DrainCompleted
        var shouldResume = false
        var resumeBlockedInState: HostState? = null
        val signalOutcome = synchronized(signalLock) {
            if (erasurePark && controller.state == HostState.PARKED) return
            drainArmed = false
            controller.handle(signal, atMillis).also {
                mutableState.value = controller.state
                if (resumeAfterDrain) {
                    resumeAfterDrain = false
                    if (controller.state == HostState.PARKED) {
                        shouldResume = true
                    } else {
                        resumeBlockedInState = controller.state
                    }
                }
            }
        }
        finishDispatch(signalOutcome, signal)
        val blockedState = resumeBlockedInState
        if (blockedState != null) {
            logger.warn(
                "a foreground return was queued while Draining, but the drain ended in " +
                    "${blockedState.wireName}; the resume is not taken from there",
            )
            return
        }
        if (!shouldResume) return
        logger.info("the drain finished: re-feeding scenePhase(active) as Parked -> Recovering")
        dispatchIfState(HostState.PARKED, ControllerSignal.ScenePhaseChanged(ScenePhase.ACTIVE))
    }

    private fun report(outcome: SignalOutcome) {
        when (outcome) {
            is SignalOutcome.Transitioned -> {
                val record = outcome.record
                logger.info(
                    "D14 ${record.from.wireName} -> ${record.to.wireName} via ${record.signal} " +
                        "at ${record.atMillis} ms (admission=${record.admission.wireName}, " +
                        "effects=${record.effects.size})",
                )
            }

            is SignalOutcome.Observed ->
                logger.debug("D14 observed ${outcome.signal}: ${outcome.note}")

            is SignalOutcome.Rejected ->
                logger.warn(
                    "D14 rejected ${outcome.signal} in ${outcome.from.wireName} " +
                        "(${outcome.reason.name}): ${outcome.detail}",
                )
        }
    }

    /**
     * The `Recovering -> Running` guard (budgets.md §2).
     *
     * Only runs while the machine is in `Recovering` *and* the engine has reached
     * `Running`: a lease check before the worker is up would be a guess dressed as
     * a check. A probe that throws is treated as unverified, not as a pass — the
     * host then stays in `Recovering` and says so.
     */
    private fun maybeVerifyLease() {
        if (synchronized(signalLock) { controller.state != HostState.RECOVERING }) return
        val engineState = engine.state.value
        if (engineState !is EngineHostState.Running) return
        val verified = try {
            lease.verify()
        } catch (failure: Exception) {
            logger.warn("lease probe threw ${failure.javaClass.simpleName}; treating it as unverified")
            false
        }
        logger.info("lease probe: verified=$verified (engine Running on port ${engineState.port})")
        dispatchIfState(HostState.RECOVERING, ControllerSignal.LeaseCheckResult(verified))
    }

    /**
     * Recovers the injected WAL and decides whether `wal/1` may be advertised.
     *
     * The capability is on only when [HostWal.recover] returned
     * [WalRecovery.Recovered], its numbers are a §4.1-legal HELLO watermark, and
     * the VFS sink opened on those numbers (which is what mints the
     * `VfsSink.Wired` proof [WalUplink.up] requires). A missing seam, a thrown
     * failure, a [WalRecovery.Failed] and an illegal watermark all produce
     * [WalUplink.Down], so the HELLO keeps the channel-only capability set and
     * the not-wired zero watermark. The reason logged here is a code or a class
     * name — never an exception message, a path or a token.
     */
    private suspend fun recoverWal(): WalUplink {
        val hostWal = wal ?: return WalUplink.down("no HostWal injected")
        val recovered = try {
            hostWal.recover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val kind = failure.javaClass.simpleName
            // A thrown recovery is a host defect under budgets.md §2 and must
            // be recorded, not only logged: otherwise the next process boots
            // the persisted Failed with no reason (`UNRECORDED`). The class
            // name is the only safe detail here; an arbitrary exception message
            // can carry an absolute path (HostWalWiringTest pins that rule).
            logger.warn("workspace log recovery threw $kind; wal/1 stays off")
            handle(
                ControllerSignal.FailureRaised(
                    reason = ControllerFailure.HOST_DEFECT,
                    detail = "workspace log recovery threw $kind",
                ),
            )
            return WalUplink.down("recovery threw $kind")
        }
        return when (recovered) {
            is WalRecovery.Recovered -> recoveredUplink(recovered)

            is WalRecovery.Failed -> {
                logger.warn(
                    "workspace log recovery failed (${recovered.code}): ${recovered.detail}; " +
                        "wal/1 stays off",
                )
                // budgets.md §2: a WAL_CORRUPT/recovery refusal is an any-state
                // Failed condition, and the reason must be recorded, not only
                // logged. UNREPAIRED_BASE_MISMATCH is the closed-vocabulary name
                // for the resync refusal; everything else is a host defect.
                val reason = when (recovered.code) {
                    "WAL_CORRUPT" -> ControllerFailure.WAL_CORRUPT
                    "WAL_RESYNC_UNREPAIRED" -> ControllerFailure.UNREPAIRED_BASE_MISMATCH
                    else -> ControllerFailure.HOST_DEFECT
                }
                handle(ControllerSignal.FailureRaised(reason = reason, detail = recovered.detail))
                WalUplink.down("recovery failed (${recovered.code})")
            }
        }
    }

    /**
     * The recovered numbers, if and only if they can legally appear in a HELLO
     * and the VFS sink could be opened on them.
     *
     * `Observed` rejects negatives and [WalUplink.up] re-checks the §4.1
     * relations, but the rule is written out here as well so a bad log is turned
     * into the honest `Down` value (with a log line) rather than an exception
     * thrown out of the boot job.
     */
    private suspend fun recoveredUplink(recovered: WalRecovery.Recovered): WalUplink {
        if (recovered.fullReconcile) {
            logger.info(
                "workspace log recovery rebuilt the materialized tree from the retained WAL " +
                    "(wal.md §7.2); resync=${recovered.resync.size}",
            )
        }
        val next = recovered.nextMseq
        val acked = recovered.ackedMseq
        val durable = recovered.durableMseq
        val legal = next >= MseqWatermark.MIN_NEXT_MSEQ &&
            next > acked &&
            acked >= 0L &&
            durable >= 0L &&
            durable <= acked
        if (!legal) {
            logger.warn(
                "workspace log recovered a watermark outside channel.md §4.1 " +
                    "(next_mseq=$next, acked_mseq=$acked, durable_mseq=$durable); " +
                    "wal/1 stays off",
            )
            handle(
                ControllerSignal.FailureRaised(
                    reason = ControllerFailure.HOST_DEFECT,
                    detail = "recovered watermark violates channel.md §4.1 " +
                        "(next_mseq=$next, acked_mseq=$acked, durable_mseq=$durable)",
                ),
            )
            return WalUplink.down("recovered watermark violates channel.md §4.1")
        }
        // The sink must be opened before the HELLO claims wal/1: its proof is
        // the only way to construct WalUplink.Up, and opening it seeds the VFS
        // watermarks from the same recovery report.
        val wired = vfsSink?.open(recovered)
        if (wired == null) {
            logger.warn("WAL recovered but there is no VFS sink; wal/1 stays off")
            return WalUplink.down("no VFS sink attached")
        }
        return WalUplink.up(
            MseqWatermark.Observed(nextMseq = next, ackedMseq = acked, durableMseq = durable),
            wired,
        )
    }

    /**
     * Recovers the journal store and opens the sink, or leaves the lane off.
     *
     * `channel.md` §4.1 defines no host journal capability, so there is nothing
     * in the HELLO that could claim this lane either way. What the store's
     * recovery decides is whether `HostChannel` may persist a `JOURNAL` frame:
     * an absent store, a thrown failure or a `JOURNAL_CORRUPT` leaves the sink
     * closed, and the channel then logs and ignores those frames instead of
     * answering them. It never acks a record it did not fsync — that lie was the
     * N1 test seam, and it is exactly what this facade must not reproduce.
     *
     * A failure here does not fail the boot: the rest of the host (WAL, exec,
     * the engine) is independent, and the controller's `Failed` state is driven
     * by a journal *write* failure, not by a recovery that found nothing usable.
     */
    private suspend fun openJournal() {
        val store = journal
        val sink = journalSink
        if (store == null || sink == null) {
            logger.info("journal: off (no JournalStore injected; JOURNAL frames are ignored)")
            return
        }
        // A `start()` after `stop()` re-runs recovery; until this boot's store is
        // open again, no frame may be accepted on the previous boot's state.
        sink.close()
        val recovered = try {
            store.recover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: JournalException) {
            logger.warn("journal: recovery failed (${failure.failure.code}); the lane stays off")
            return
        } catch (failure: Exception) {
            logger.warn(
                "journal: recovery threw ${failure.javaClass.simpleName}; the lane stays off",
            )
            return
        }
        sink.open(recovered)
    }

    private fun logBoot() {
        logger.info(
            "host boot: boot_id=${boot.bootId}, started_at=${boot.startedAtMillis} ms, " +
                "session_epoch=${hello.sessionEpoch}, caps=${hello.capabilities.describe()}",
        )
        when (val uplink = hello.wal) {
            is WalUplink.Up ->
                logger.info("wal/1: on (workspace log recovered; watermark is observed)")

            is WalUplink.Down -> logger.warn("wal/1: off (${uplink.reason})")
        }
        logger.info(
            "host HELLO watermark: next_mseq=${hello.watermark.nextMseq}, " +
                "acked_mseq=${hello.watermark.ackedMseq}, durable_mseq=${hello.watermark.durableMseq} " +
                "(${hello.watermark.provenance})",
        )
        logger.info("durability claim: ${durability?.name ?: "none (no WAL attached)"}")
        // budgets.md §4: the tier is selected once per boot; print the selected
        // row and the derived single_file_limit so a device whose ceiling landed
        // in a smaller row is visible in the field, not only in a test.
        logger.info(
            "budget tier: ${deviceBudgets.tier.displayName} (budgets.md §4), " +
                "single_file_limit: ${deviceBudgets.singleFileBytes} bytes " +
                "(${deviceBudgets.singleFileBytes / ControllerBudgets.MIB} MiB), " +
                "workspace: ${deviceBudgets.workspaceBytes} bytes, " +
                "VFS logical: ${deviceBudgets.vfsLogicalBytes} bytes, " +
                "engine heap: ${deviceBudgets.engineHeapBytes} bytes",
        )
        val journalLane = journalSink?.takeIf { it.isOpen }
        if (journalLane == null) {
            logger.info("journal: off (no store opened this boot; JOURNAL frames are ignored)")
        } else {
            logger.info(
                "journal: on (${journalLane.watermarks().size} session(s), fsync before every ACK)",
            )
        }
        if (!hello.watermark.satisfiesHelloRules) {
            logger.warn(
                "host HELLO watermark violates channel.md §4.1 (next_mseq >= 1 and " +
                    "next_mseq > acked_mseq): ${hello.watermark.provenance}; " +
                    "the packaged worker answers BAD_PAYLOAD to such a HELLO",
            )
        }
        if (HostCapabilities.EXEC !in hello.capabilities.values) {
            logger.info(
                "exec/1: off (no ExecBridge); the packaged worker requires it too, " +
                    "so the channel's capability gate does not pass this boot",
            )
        }
        if (loopback == null) {
            logger.info("origin: bound by :engine; the facade holds no LoopbackServer this boot")
        } else {
            logger.info("origin: the facade holds its own LoopbackServer")
        }
        if (gateway == null) {
            logger.debug("gateway: not wired into the facade yet")
        }
    }

    private fun describe(state: EngineHostState): String = when (state) {
        EngineHostState.Stopped -> "Stopped"
        EngineHostState.Starting -> "Starting"
        is EngineHostState.Running -> "Running(port=${state.port})"
        EngineHostState.Recovering -> "Recovering"
        is EngineHostState.Failed -> "Failed(${state.reason})"
    }

    /**
     * `wal.md` §5.2's periodic epoch close: every [epochCloseIntervalMillis]
     * while `Running`, and never while the drain owns the close.
     *
     * An outstanding §5.1 resync defers the close instead of failing it. The
     * closure would be fail-loud (`wal.md` §5.2), and the repair may still be
     * in flight on a live Worker; the alternative, closing and entering
     * `Failed`, leaves the user with an unrecoverable host. The reason and the
     * held path/mseq are logged, so the deferral is observable rather than
     * silent. A tick skipped because the host is not `Running` (or the drain
     * owns the close) is logged at debug level for the same reason: a lane that
     * quietly did nothing for nine minutes looks exactly like a lane that was
     * never started. A real failure of the close itself still reports through
     * [VfsSink] and moves D14 to `Failed`.
     */
    private suspend fun periodicEpochClose(generation: Long) {
        logger.debug(
            "periodic epoch close: lane started (every $epochCloseIntervalMillis ms, " +
                "generation=$generation)",
        )
        while (current(generation)) {
            delay(epochCloseIntervalMillis)
            if (!current(generation)) {
                logger.debug(
                    "periodic epoch close: lane stopped (generation $generation is no longer current)",
                )
                return
            }
            // Read the published StateFlow, not the machine's field: this lane
            // runs outside the signal lock, and the StateFlow write is the
            // visibility edge every dispatch publishes.
            val hostState = state.value
            if (hostState != HostState.RUNNING || drain.isDraining) {
                logger.debug(
                    "periodic epoch close skipped: host state=${hostState.wireName}" +
                        (if (drain.isDraining) ", drain in flight" else "") +
                        " (wal.md §5.2 closes only while Running and never while the drain owns the close)",
                )
                continue
            }
            val pending = wal?.pendingResync()
            if (pending != null) {
                logger.warn(
                    "periodic epoch close skipped: the base mismatch at ${pending.path} " +
                        "(mseq ${pending.mseq}) is still unrepaired; a close now would " +
                        "enter Failed (wal.md §5.2)",
                )
                continue
            }
            try {
                val durable = epochCloseGate.withLock {
                    // Re-check under the close gate: a drain or a new mismatch
                    // may have arrived while this coroutine waited.
                    val underGate = state.value
                    if (underGate != HostState.RUNNING || drain.isDraining) {
                        logger.debug(
                            "periodic epoch close skipped: host state=${underGate.wireName}" +
                                (if (drain.isDraining) ", drain in flight" else "") +
                                " arrived while waiting for the close gate",
                        )
                        null
                    } else {
                        wal?.pendingResync()?.let { held ->
                            logger.warn(
                                "periodic epoch close skipped: the base mismatch at ${held.path} " +
                                    "(mseq ${held.mseq}) is still unrepaired; a close now would " +
                                    "enter Failed (wal.md §5.2)",
                            )
                            null
                        } ?: closeEpochUnderGate()
                    }
                }
                if (durable != null) {
                    logger.info("periodic epoch close: durable_upto=$durable (wal.md §5.2)")
                } else {
                    logger.debug(
                        "periodic epoch close skipped: the VFS sink is not open in this boot, " +
                            "so there is no epoch to close",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(
                    "periodic epoch close failed (${failure.javaClass.simpleName}); " +
                        "the VfsSink failure path owns the D14 transition",
                )
            }
        }
    }

    companion object {
        /** exec.md §3: accelerators whose effect lands on a remote server or device. */
        val REMOTE_EFFECT_ACCELERATORS: Set<String> = setOf("ssh", "scp", "adb")

        /**
         * The notification id the facade cancels on [stop]; mirrors
         * [ControllerEffects.BOOT_RECOVERY_NOTIFICATION_ID] for callers outside
         * the module that need to correlate the notification.
         */
        const val BOOT_RECOVERY_NOTIFICATION_ID: Int = ControllerEffects.BOOT_RECOVERY_NOTIFICATION_ID

        /**
         * How long the drain waits for `EngineHost.stop()` to report `Stopped`
         * before it reports `Parked` anyway.
         *
         * `Parked` claims "WebContent stopped" (§1), so the drain waits; but a
         * stop that never reports must not become the dead end this lane exists
         * to remove, hence the bound and the warning.
         */
        const val WORKER_STOP_BOUND_MILLIS: Long = 5_000L
        /** Bound for the boot preparation that resetFailure must await before feeding UserReset. */
        const val USER_RESET_READY_TIMEOUT_MILLIS: Long = 30_000L

        /**
         * The longest a measured turn window may defer `Running -> Draining`.
         *
         * Plan §7.9 says "尽量完成" while a window is in place, and a hold with no
         * bound would leave a wedged turn (a dead network, a model that never
         * answers) holding the host in `Running` forever. 600 s is the bound the
         * exec lane already gives one command
         * (`UbuntuExecRequest.DEFAULT_JOB_TIMEOUT_MS`), so a turn cannot hold the
         * host longer than its own job would have been allowed to run. On UIDT the
         * platform's execution slot is shorter than this and ends first: the
         * window then reads absent and the ordinary drain runs without waiting for
         * the bound.
         *
         * The clock starts when the background edge is held, never when the window
         * starts (L53): a `SCHEDULED` window whose job never enters its execution
         * slot is bounded by this same value, and a later
         * `SCHEDULED -> RUNNING` transition does not restart it.
         */
        const val WINDOW_HOLD_MAX_MILLIS: Long = 600_000L

        /**
         * How often the window is re-read while the edge is held.
         *
         * 250 ms is the price of noticing a 停止本轮 press (which ends the window
         * with no callback into the host) quickly enough that the drain is not
         * delayed by a human-visible amount, and it is a read of a process-local
         * snapshot — no I/O, no allocation. Only a host with a held background
         * edge polls at all.
         */
        const val WINDOW_WATCH_INTERVAL_MILLIS: Long = 250L

        /**
         * `wal.md` §5.2: an epoch closes every 30–60 s while the host runs.
         *
         * 45 s is the midpoint and matches the Swift reference's
         * `defaultEpochIntervalSeconds` (45), which had no caller on either
         * port before this lane.
         */
        const val EPOCH_CLOSE_INTERVAL_MILLIS: Long = 45_000L
    }
}
