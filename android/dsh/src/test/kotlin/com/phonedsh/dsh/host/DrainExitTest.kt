// phone-dsh — :dsh unit test: the drain's exit and the foreground return (P10).
// SPDX-License-Identifier: MIT
//
// The defect these tests pin down: `scenePhase(background)` moved the host to
// `Draining`, nothing performed the row's actions (no epoch close, no worker
// stop, no `DrainCompleted`), and the later `scenePhase(active)` was refused
// with `ILLEGAL_TRANSITION`, so the App stayed unusable until a force-stop
// (P5 measured it, P10 reproduced it on emulator API 35, 2026-11-01).
//
// What is asserted here, and nothing weaker:
//   * a background switch ends in `Parked` through the `Draining -> Parked` row,
//     with the epoch closed exactly once and the worker stopped;
//   * a foreground return from `Parked` returns to `Running` with admission
//     open, i.e. the App is usable again;
//   * a foreground return *while* the epoch close is still running (the gate)
//     is not an `ILLEGAL_TRANSITION`: the drain finishes, the same signal is
//     re-fed afterwards, and no data is lost — the close still runs to
//     completion and the WAL body list is untouched;
//   * `ILLEGAL_TRANSITION` never appears in the log for these signals. That is
//     the exact line the device evidence showed.
//
// Allocation: pure JVM, `FakePlatform` for Clock/LifecycleSignals/Notifier/engine
// and `FakeHostWal` for the WAL seam. `Dispatchers.Unconfined` makes the drain
// run inline, so an `emit` returns with the drain where the fake left it.

package com.phonedsh.dsh.host

import com.phonedsh.controller.Admission
import com.phonedsh.controller.ControllerBudgets
import com.phonedsh.controller.ControllerFailure
import com.phonedsh.controller.ControllerSignal
import com.phonedsh.controller.ControllerStateMachine
import com.phonedsh.controller.HostState
import com.phonedsh.platform.EngineHostState
import com.phonedsh.platform.ScenePhase
import com.phonedsh.platform.testing.FakePlatform
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrainExitTest {
    private val logger = RecordingHostLog()

    @Test
    fun backgroundParksThroughTheDrainExitWithOneEpochCloseAndTheWorkerStopped() {
        val platform = FakePlatform()
        val wal = FakeHostWal()
        val host = newHost(platform, wal)
        host.start()
        platform.engine.setState(RUNNING)
        assertEquals(HostState.RUNNING, host.controller.state)

        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))

        // The row is taken, and its exit is taken: Draining is not terminal.
        assertEquals(HostState.PARKED, host.controller.state)
        assertEquals(HostState.PARKED, host.state.value)
        assertEquals(Admission.CLOSED, host.controller.admission)
        assertEquals(
            listOf(HostState.DRAINING, HostState.PARKED),
            host.controller.transitions.map { it.to }.drop(1),
        )
        assertEquals("the epoch is closed exactly once", 1, wal.closeCalls)
        assertEquals("the worker is stopped by the drain row", 1, platform.engine.stopCount)
        assertFalse("no drain is left in flight", host.isDrainInFlight())
        assertNoIllegalTransition()
    }

    @Test
    fun aForegroundReturnFromParkedReturnsToRunningWithAdmissionOpen() {
        val platform = FakePlatform()
        val host = newHost(platform, FakeHostWal())
        host.start()
        platform.engine.setState(RUNNING)
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))
        assertEquals(HostState.PARKED, host.controller.state)

        platform.emit(ScenePhase(ScenePhase.Phase.ACTIVE))

        // `Parked -> Recovering` is the spec row; it starts the worker it parked.
        assertEquals(HostState.RECOVERING, host.controller.state)
        assertEquals("the resume starts the worker", 2, platform.engine.startCount)

        // The worker comes back and the lease check opens admission.
        platform.engine.setState(RUNNING)

        assertEquals(HostState.RUNNING, host.controller.state)
        assertEquals(Admission.OPEN, host.controller.admission)
        assertEquals(HostState.RUNNING, host.state.value)
        assertNoIllegalTransition()
    }

    @Test
    fun aForegroundReturnWhileTheEpochCloseRunsFinishesTheDrainAndResumesWithoutLosingBytes() {
        val platform = FakePlatform()
        val closeGate = CompletableDeferred<Unit>()
        val wal = FakeHostWal(closeGate = closeGate)
        val host = newHost(platform, wal)
        host.start()
        platform.engine.setState(RUNNING)
        assertEquals(HostState.RUNNING, host.controller.state)
        val appendedBefore = wal.appendedBodies.size

        // The close is still running, so the host is genuinely `Draining` when
        // the user comes back — the state the device evidence was stuck in.
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))
        assertEquals(HostState.DRAINING, host.controller.state)
        assertTrue("the epoch close is inside the WAL seam", wal.isClosing)
        // The 20 s deadline of §1 is armed from the injected monotonic clock, not
        // from a wall clock this test does not control.
        assertEquals(
            ControllerBudgets.DRAIN_DEADLINE_MILLIS,
            host.controller.drainDeadlineAtMillis!! - host.controller.drainStartedAtMillis!!,
        )

        platform.emit(ScenePhase(ScenePhase.Phase.ACTIVE))

        // Not refused, not routed through an invented edge: still Draining, with
        // the resume queued behind the drain.
        assertEquals(HostState.DRAINING, host.controller.state)
        assertEquals(Admission.CLOSED, host.controller.admission)
        assertNoIllegalTransition()

        // The close finishes; its fsync was not cancelled by the return.
        closeGate.complete(Unit)

        assertEquals(
            "the queued resume ran after the drain",
            HostState.RECOVERING,
            host.controller.state,
        )
        assertEquals(
            listOf(HostState.DRAINING, HostState.PARKED, HostState.RECOVERING),
            host.controller.transitions.map { it.to }.drop(1),
        )
        assertEquals("exactly one epoch close", 1, wal.closeCalls)
        assertEquals("no durable byte is added or dropped", appendedBefore, wal.appendedBodies.size)

        platform.engine.setState(RUNNING)

        assertEquals(HostState.RUNNING, host.controller.state)
        assertEquals(Admission.OPEN, host.controller.admission)
        assertNoIllegalTransition()
    }

    @Test
    fun aSecondBackgroundWhileDrainingDoesNotCloseASecondEpoch() {
        val platform = FakePlatform()
        val closeGate = CompletableDeferred<Unit>()
        val wal = FakeHostWal(closeGate = closeGate)
        val host = newHost(platform, wal)
        host.start()
        platform.engine.setState(RUNNING)
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))
        assertEquals(HostState.DRAINING, host.controller.state)

        // A duplicated background frame while the first drain runs is rejected by
        // the machine and must not arm a second close.
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))
        assertEquals(1, wal.closeCalls)

        closeGate.complete(Unit)
        assertEquals(HostState.PARKED, host.controller.state)
        assertEquals("one close per Draining entry", 1, wal.closeCalls)
    }

    @Test
    fun aForegroundReturnFromFailedDoesNotInventAnExit() {
        val platform = FakePlatform()
        val host = newHost(platform, FakeHostWal())
        host.start()
        platform.engine.setState(RUNNING)
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))

        // A WAL failure is the one condition with no automatic exit (§1).
        host.controller.handle(
            ControllerSignal.FailureRaised(reason = ControllerFailure.WAL_CORRUPT, detail = null),
            atMillis = platform.monotonicMillis(),
        )
        platform.emit(ScenePhase(ScenePhase.Phase.ACTIVE))

        assertEquals("Failed has no automatic exit (budgets.md §1)", HostState.FAILED, host.controller.state)
        assertEquals(Admission.CLOSED, host.controller.admission)
    }

    @Test
    fun aForegroundReturnInRecoveringRestartsTheWorkerSoTheLeaseCanOpen() {
        val platform = FakePlatform()
        val host = newHost(platform, FakeHostWal())
        // The boot mapping for a new workspace is Recovering, and the fake engine
        // does not move on its own: this is a host whose worker never came up.
        host.start()
        assertEquals(HostState.RECOVERING, host.controller.state)
        assertEquals(Admission.CLOSED, host.controller.admission)

        // A background switch here is not a row (§2 has no Recovering -> Draining)
        // and must leave the host exactly where it was.
        platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))
        assertEquals(HostState.RECOVERING, host.controller.state)

        platform.emit(ScenePhase(ScenePhase.Phase.ACTIVE))
        assertEquals("the return re-starts the worker the host is waiting for", 2, platform.engine.startCount)

        platform.engine.setState(RUNNING)
        assertEquals(HostState.RUNNING, host.controller.state)
        assertEquals(Admission.OPEN, host.controller.admission)
    }

    @Test
    fun drainLaneClearsInFlightStateBeforeOnDrainedRuns() {
        val clock = FakePlatform()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        var drainingInsideCallback = true
        var foregroundReturnInsideCallback = true
        lateinit var lane: DrainLane
        lane = DrainLane(
            scope = scope,
            clock = clock,
            closeEpoch = { 11L },
            stopWorker = {},
            awaitWorkerStopped = { true },
            onDeadlineElapsed = {},
            onDrained = {
                drainingInsideCallback = lane.isDraining
                foregroundReturnInsideCallback = lane.foregroundReturn()
            },
            logger = logger,
        )
        try {
            lane.arm(clock.monotonicMillis() + 30_000L)
            assertFalse("DrainLane must not report isDraining inside onDrained", drainingInsideCallback)
            assertFalse(
                "DrainLane.foregroundReturn() must not return true inside onDrained",
                foregroundReturnInsideCallback,
            )
        } finally {
            clock.close()
        }
    }

    @Test
    fun foregroundReturnAtDrainCompletionBoundaryAlwaysResumesToRecovering() {
        for (triggerSubstring in listOf("drain done:", "D14 Draining -> Parked")) {
            val platform = FakePlatform()
            val wal = FakeHostWal()
            val fired = AtomicBoolean(false)
            lateinit var host: DefaultPhoneDshHost
            val interceptingLog = object : HostLog {
                override fun debug(message: String) = logger.debug(message)
                override fun info(message: String) {
                    logger.info(message)
                    if (message.contains(triggerSubstring) && fired.compareAndSet(false, true)) {
                        host.handle(
                            ControllerSignal.ScenePhaseChanged(com.phonedsh.controller.ScenePhase.ACTIVE),
                        )
                    }
                }
                override fun warn(message: String) = logger.warn(message)
                override fun error(message: String) = logger.error(message)
            }
            host = DefaultPhoneDshHost(
                engine = platform.engine,
                controller = ControllerStateMachine.boot(persistedState = null),
                clock = platform,
                signals = platform,
                notifier = platform,
                wal = wal,
                scope = CoroutineScope(Dispatchers.Unconfined),
                logger = interceptingLog,
            )
            try {
                host.start()
                platform.engine.setState(RUNNING)
                assertEquals(HostState.RUNNING, host.controller.state)

                platform.emit(ScenePhase(ScenePhase.Phase.BACKGROUND))

                assertTrue("expected hook '$triggerSubstring' to fire", fired.get())
                assertEquals(
                    "foreground return at '$triggerSubstring' must not strand host in PARKED",
                    HostState.RECOVERING,
                    host.controller.state,
                )
                assertEquals("exactly one epoch close", 1, wal.closeCalls)
                assertFalse("no drain left in flight", host.isDrainInFlight())

                platform.engine.setState(RUNNING)
                assertEquals(HostState.RUNNING, host.controller.state)
                assertEquals(Admission.OPEN, host.controller.admission)
                assertNoIllegalTransition()
            } finally {
                host.stop()
                platform.close()
            }
        }
    }

    @Test
    fun concurrentDrainCompletionAndForegroundReturnNeverStrandsHostInParked() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        try {
            repeat(40) { iteration ->
                val trigger = if (iteration % 2 == 0) "drain done:" else "D14 Draining -> Parked"
                val platform = FakePlatform()
                val closeGate = CompletableDeferred<Unit>()
                val wal = FakeHostWal(closeGate = closeGate)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val iterLog = RecordingHostLog()
                val barrier = CyclicBarrier(2)
                val fired = AtomicBoolean(false)
                lateinit var host: DefaultPhoneDshHost
                val racingLog = object : HostLog {
                    override fun debug(message: String) = iterLog.debug(message)
                    override fun info(message: String) {
                        iterLog.info(message)
                        if (message.contains(trigger) && fired.compareAndSet(false, true)) {
                            barrier.await(5, TimeUnit.SECONDS)
                        }
                    }
                    override fun warn(message: String) = iterLog.warn(message)
                    override fun error(message: String) = iterLog.error(message)
                }
                host = DefaultPhoneDshHost(
                    engine = platform.engine,
                    controller = ControllerStateMachine.boot(persistedState = null),
                    clock = platform,
                    signals = platform,
                    notifier = platform,
                    wal = wal,
                    scope = scope,
                    logger = racingLog,
                )
                try {
                    host.start()
                    withTimeout(5_000) { host.ready.first { it } }
                    platform.engine.setState(RUNNING)
                    withTimeout(5_000) { host.state.first { it == HostState.RUNNING } }

                    host.handle(
                        ControllerSignal.ScenePhaseChanged(com.phonedsh.controller.ScenePhase.BACKGROUND),
                    )
                    assertEquals(HostState.DRAINING, host.controller.state)

                    val foregroundTask = executor.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        host.handle(
                            ControllerSignal.ScenePhaseChanged(com.phonedsh.controller.ScenePhase.ACTIVE),
                        )
                    }
                    closeGate.complete(Unit)
                    foregroundTask.get(5, TimeUnit.SECONDS)

                    withTimeout(5_000) { host.state.first { it == HostState.RECOVERING } }
                    assertEquals(
                        "iteration $iteration ($trigger) must leave PARKED for RECOVERING",
                        HostState.RECOVERING,
                        host.controller.state,
                    )
                    assertEquals("iteration $iteration must close epoch once", 1, wal.closeCalls)
                    assertFalse("iteration $iteration must finish drain", host.isDrainInFlight())

                    // A restarted engine binds a fresh loopback port; using a distinct Running
                    // state prevents StateFlow equality conflation when Dispatchers.Default has
                    // not yet collected the intermediate Stopped/Starting transitions.
                    platform.engine.setState(EngineHostState.Running("http://127.0.0.1:41235", 41235))
                    withTimeout(5_000) { host.state.first { it == HostState.RUNNING } }
                    assertEquals(Admission.OPEN, host.controller.admission)

                    val illegal = iterLog.messages.filter { it.contains("ILLEGAL_TRANSITION") }
                    assertTrue("iteration $iteration logged ILLEGAL_TRANSITION: $illegal", illegal.isEmpty())
                } finally {
                    host.stop()
                    scope.cancel()
                    platform.close()
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun assertNoIllegalTransition() {
        val illegal = logger.messages.filter { it.contains("ILLEGAL_TRANSITION") }
        assertTrue(
            "a background/foreground round trip must not be refused: $illegal",
            illegal.isEmpty(),
        )
    }

    private fun newHost(platform: FakePlatform, wal: HostWal): DefaultPhoneDshHost =
        DefaultPhoneDshHost(
            engine = platform.engine,
            controller = ControllerStateMachine.boot(persistedState = null),
            clock = platform,
            signals = platform,
            notifier = platform,
            wal = wal,
            scope = CoroutineScope(Dispatchers.Unconfined),
            logger = logger,
        )

    private companion object {
        /** A live origin; the port is what channel.md §1 would carry. */
        val RUNNING: EngineHostState = EngineHostState.Running("http://127.0.0.1:41234", 41234)
    }
}
