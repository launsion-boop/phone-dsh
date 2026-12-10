// phone-dsh — :engine JVM unit test: BUG-AND-404 stop/start/restart serialization.
// SPDX-License-Identifier: MIT
//
// Drives the production [EngineLifecycleCoordinator] on the JVM with gated
// `shutdown()` and `runStart()` hooks to verify:
//   1. Back-to-back `stop(); start()` never runs the old `shutdown()` concurrently
//      with or after the new `runStart()`; old resources are torn down strictly
//      before the new start begins, leaving the new generation `Running` and intact.
//   2. `start(); stop(); start()` while the first start is suspended in I/O
//      cancels the first start cleanly without letting its cancellation cleanup
//      stop or tear down the second start.
//   3. `restartForChannelReopen()` is serialized against external `stop()`: an
//      external `stop()` during `shutdown()` or `runStart()` keeps the engine
//      `Stopped` with zero live resources instead of resurrecting it.
//   4. Rapid `stop(); start(); stop()` never allows an earlier `stop()` to run
//      after a later `start()` or leave orphaned resources.

package com.phonedsh.engine

import com.phonedsh.platform.EngineHostState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewEngineLifecycleRaceTest {
    @Test
    fun backToBackStopThenStartWaitsForShutdownBeforeStartingNewInstance() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logger = RecordingEngineLogger()
            val lifecycle = EngineLifecycle(logger)
            val events = CopyOnWriteArrayList<String>()
            val activeOps = AtomicInteger(0)
            val maxConcurrentOps = AtomicInteger(0)
            val liveResource = AtomicReference<String?>(null)
            val stopShutdownEntered = CompletableDeferred<Unit>()
            val allowStopShutdownFinish = CompletableDeferred<Unit>()
            val startCount = AtomicInteger(0)

            lateinit var coordinator: EngineLifecycleCoordinator
            coordinator = EngineLifecycleCoordinator(
                scope = scope,
                lifecycle = lifecycle,
                logger = logger,
                runStart = { gen ->
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        val n = startCount.incrementAndGet()
                        events.add("start-$n-begin")
                        assertEquals(
                            "previous stop's shutdown must have cleared old resource before new start",
                            null,
                            liveResource.get(),
                        )
                        liveResource.set("webview-$n")
                        assertTrue(coordinator.isCurrentGeneration(gen))
                        assertTrue(lifecycle.markRunning("http://127.0.0.1:${40000 + n}", 40000 + n))
                        events.add("start-$n-end")
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                shutdown = {
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        val destroying = liveResource.get()
                        events.add("shutdown-begin($destroying)")
                        if (destroying == "webview-1") {
                            stopShutdownEntered.complete(Unit)
                            allowStopShutdownFinish.await()
                        }
                        liveResource.set(null)
                        events.add("shutdown-end($destroying)")
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                recoveryContext = Dispatchers.Default,
            )

            // Boot generation 1 to Running.
            assertTrue(coordinator.start())
            withTimeout(5_000) { coordinator.awaitIdle() }
            assertEquals("webview-1", liveResource.get())
            assertTrue(lifecycle.snapshot() is EngineHostState.Running)

            // Back-to-back stop() + start() (the exact restartChatEngine() race).
            assertTrue(coordinator.stop())
            assertTrue(coordinator.start())

            // Wait until the first stop's shutdown is in flight on the background thread,
            // then release it. The second start must NOT have started yet.
            withTimeout(5_000) { stopShutdownEntered.await() }
            assertEquals("second start must wait for first stop's shutdown", 1, startCount.get())
            allowStopShutdownFinish.complete(Unit)

            withTimeout(5_000) { coordinator.awaitIdle() }
            assertEquals("never run shutdown and start concurrently", 1, maxConcurrentOps.get())
            assertEquals("new WebView must survive intact", "webview-2", liveResource.get())
            assertEquals(EngineHostState.Running("http://127.0.0.1:40002", 40002), lifecycle.snapshot())

            val shutdownEndIdx = events.indexOf("shutdown-end(webview-1)")
            val start2BeginIdx = events.indexOf("start-2-begin")
            assertTrue(
                "shutdown-end(webview-1) must precede start-2-begin; events=$events",
                shutdownEndIdx >= 0 && start2BeginIdx > shutdownEndIdx,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingInFlightStartDoesNotStopOrDestroyTheSubsequentStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logger = RecordingEngineLogger()
            val lifecycle = EngineLifecycle(logger)
            val activeOps = AtomicInteger(0)
            val maxConcurrentOps = AtomicInteger(0)
            val liveResource = AtomicReference<String?>(null)
            val start1InIo = CompletableDeferred<Unit>()
            val start1Gate = CompletableDeferred<Unit>()
            val startCount = AtomicInteger(0)

            lateinit var coordinator: EngineLifecycleCoordinator
            coordinator = EngineLifecycleCoordinator(
                scope = scope,
                lifecycle = lifecycle,
                logger = logger,
                runStart = { gen ->
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        val n = startCount.incrementAndGet()
                        liveResource.set("res-$n")
                        if (n == 1) {
                            start1InIo.complete(Unit)
                            start1Gate.await() // Cancelled by stop()
                        }
                        if (coordinator.isCurrentGeneration(gen)) {
                            lifecycle.markRunning("http://127.0.0.1:${41000 + n}", 41000 + n)
                        }
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                shutdown = {
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        liveResource.set(null)
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                recoveryContext = Dispatchers.Default,
            )

            assertTrue(coordinator.start())
            withTimeout(5_000) { start1InIo.await() }

            // Stop cancels start-1, then immediately start-2 is requested.
            assertTrue(coordinator.stop())
            assertTrue(coordinator.start())

            withTimeout(5_000) { coordinator.awaitIdle() }
            assertEquals("serialized operations only", 1, maxConcurrentOps.get())
            assertEquals("start-2 resource must remain live", "res-2", liveResource.get())
            assertEquals(EngineHostState.Running("http://127.0.0.1:41002", 41002), lifecycle.snapshot())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun externalStopDuringChannelReopenRestartPreventsResurrection() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logger = RecordingEngineLogger()
            val lifecycle = EngineLifecycle(logger)
            val activeOps = AtomicInteger(0)
            val maxConcurrentOps = AtomicInteger(0)
            val liveResource = AtomicReference<String?>(null)
            val restartShutdownEntered = CompletableDeferred<Unit>()
            val allowRestartShutdownFinish = CompletableDeferred<Unit>()
            val startCount = AtomicInteger(0)
            val inRestartPhase = AtomicInteger(0)

            lateinit var coordinator: EngineLifecycleCoordinator
            coordinator = EngineLifecycleCoordinator(
                scope = scope,
                lifecycle = lifecycle,
                logger = logger,
                runStart = { gen ->
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        val n = startCount.incrementAndGet()
                        liveResource.set("worker-$n")
                        if (coordinator.isCurrentGeneration(gen)) {
                            lifecycle.markRunning("http://127.0.0.1:${42000 + n}", 42000 + n)
                        }
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                shutdown = {
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        if (inRestartPhase.get() == 1 && !restartShutdownEntered.isCompleted) {
                            restartShutdownEntered.complete(Unit)
                            allowRestartShutdownFinish.await()
                        }
                        liveResource.set(null)
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                recoveryContext = Dispatchers.Default,
            )

            // Start -> Running -> Recovering (as ChannelReopenLane puts it).
            assertTrue(coordinator.start())
            withTimeout(5_000) { coordinator.awaitIdle() }
            assertTrue(lifecycle.markRecovering())

            inRestartPhase.set(1)
            val restartDeferred = async {
                coordinator.restartForChannelReopen(
                    onFailure = { reason -> lifecycle.markFailed(reason) },
                )
            }
            withTimeout(5_000) { restartShutdownEntered.await() }

            // External stop() arrives while restartForChannelReopen is shutting down.
            assertTrue(coordinator.stop())
            allowRestartShutdownFinish.complete(Unit)

            val restarted = withTimeout(5_000) { restartDeferred.await() }
            withTimeout(5_000) { coordinator.awaitIdle() }

            assertFalse("restart must report false when stopped externally", restarted)
            assertEquals("no new start may run after external stop()", 1, startCount.get())
            assertEquals(EngineHostState.Stopped, lifecycle.snapshot())
            assertEquals("no leaked resource after stop", null, liveResource.get())
            assertEquals("strictly serialized", 1, maxConcurrentOps.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rapidStopStartStopNeverLeavesEarlierStopAfterLaterStartOrLeaksResources() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logger = RecordingEngineLogger()
            val lifecycle = EngineLifecycle(logger)
            val activeOps = AtomicInteger(0)
            val maxConcurrentOps = AtomicInteger(0)
            val liveResource = AtomicReference<String?>(null)
            val stop1Entered = CompletableDeferred<Unit>()
            val allowStop1 = CompletableDeferred<Unit>()
            val shutdownCalls = AtomicInteger(0)
            val startCalls = AtomicInteger(0)

            lateinit var coordinator: EngineLifecycleCoordinator
            coordinator = EngineLifecycleCoordinator(
                scope = scope,
                lifecycle = lifecycle,
                logger = logger,
                runStart = { gen ->
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        val n = startCalls.incrementAndGet()
                        liveResource.set("gen-$gen-run-$n")
                        if (coordinator.isCurrentGeneration(gen)) {
                            lifecycle.markRunning("http://127.0.0.1:${43000 + n}", 43000 + n)
                        }
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                shutdown = {
                    val current = activeOps.incrementAndGet()
                    maxConcurrentOps.accumulateAndGet(current, ::maxOf)
                    try {
                        if (shutdownCalls.incrementAndGet() == 1) {
                            stop1Entered.complete(Unit)
                            allowStop1.await()
                        }
                        liveResource.set(null)
                    } finally {
                        activeOps.decrementAndGet()
                    }
                },
                recoveryContext = Dispatchers.Default,
            )

            assertTrue(coordinator.start())
            withTimeout(5_000) { coordinator.awaitIdle() }

            // Rapid stop -> start -> stop -> start while stop-1 is held open.
            assertTrue(coordinator.stop())
            withTimeout(5_000) { stop1Entered.await() }
            assertTrue(coordinator.start())
            assertTrue(coordinator.stop())
            assertTrue(coordinator.start())

            allowStop1.complete(Unit)
            withTimeout(5_000) { coordinator.awaitIdle() }

            assertEquals("no concurrent overlap across rapid churn", 1, maxConcurrentOps.get())
            assertTrue("final state must be Running", lifecycle.snapshot() is EngineHostState.Running)
            assertTrue("final resource must be live", liveResource.get() != null)
        } finally {
            scope.cancel()
        }
    }
}
