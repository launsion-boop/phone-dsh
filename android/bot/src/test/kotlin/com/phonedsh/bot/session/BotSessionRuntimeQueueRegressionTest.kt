// SPDX-License-Identifier: MIT
package com.phonedsh.bot.session

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for BUG-AND-201:
 * - Multiple turns queued behind an active turn must not self-deadlock on the
 *   newly-created `QueuedTurn` latch and must execute strictly in FIFO order.
 * - A predecessor `ActiveTurn` failure must not abort queued turns behind it.
 * - `workerReplaced()` must cancel every queued turn cleanly without deadlock.
 */
class BotSessionRuntimeQueueRegressionTest {
    @Test
    fun twoQueuedTurnsBehindActiveTurnCompleteInFifoOrderWithoutDeadlock() {
        val transport = GatedSessionTransport()
        val t1PromptSent = transport.promptLatch("task-settled:t1")
        val t1Gate = transport.turnGate("task-settled:t1")
        val runtime = BotSessionRuntime(
            transport = transport,
            retryDelayMillis = 0,
            now = { 1_000L },
        )
        assertEquals("gb-main", runtime.startMainSession())

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit<BotSessionTurnResult> {
                runtime.sendHiddenInteraction("first", "task-settled:t1")
            }
            assertTrue("T1 prompt must be sent", t1PromptSent.await(5, TimeUnit.SECONDS))
            assertTrue("main turn must be busy while T1 is active", runtime.isMainTurnBusy())

            val t2Thread = AtomicReference<Thread>()
            val t2Started = CountDownLatch(1)
            val f2 = pool.submit<BotSessionTurnResult> {
                t2Thread.set(Thread.currentThread())
                t2Started.countDown()
                runtime.sendHeldInteraction("second", "held:t2")
            }
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t2Thread.get(), "T2 did not enter queue wait")

            val t3Thread = AtomicReference<Thread>()
            val t3Started = CountDownLatch(1)
            val f3 = pool.submit<BotSessionTurnResult> {
                t3Thread.set(Thread.currentThread())
                t3Started.countDown()
                runtime.sendUserMessage("third", requestId = "bot-t3")
            }
            assertTrue(t3Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t3Thread.get(), "T3 did not enter queue wait")

            // Release T1; T2 and T3 must drain in order without self-deadlock.
            t1Gate.countDown()

            val r1 = f1.get(5, TimeUnit.SECONDS)
            val r2 = f2.get(5, TimeUnit.SECONDS)
            val r3 = f3.get(5, TimeUnit.SECONDS)

            assertEquals("completed", r1.status)
            assertEquals("completed", r2.status)
            assertEquals("completed", r3.status)
            assertEquals("reply:held:t2", r2.text)
            assertEquals("reply:bot-t3", r3.text)
            assertEquals(
                listOf("task-settled:t1", "held:t2", "bot-t3"),
                transport.promptOrder.toList(),
            )
            assertFalse("main turn must be idle after queue drains", runtime.isMainTurnBusy())
        } finally {
            t1Gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun hasAnyBusyTurnTracksActiveAndQueuedTurnsAndNotifiesOnDrain() {
        val transport = GatedSessionTransport()
        val t1PromptSent = transport.promptLatch("task-settled:busy-1")
        val t1Gate = transport.turnGate("task-settled:busy-1")
        val idleNotifications = AtomicInteger(0)
        val idleLatch = CountDownLatch(1)
        val runtime = BotSessionRuntime(
            transport = transport,
            retryDelayMillis = 0,
            now = { 1_000L },
            onAllTurnsIdle = {
                idleNotifications.incrementAndGet()
                idleLatch.countDown()
            },
        )
        assertFalse(runtime.hasAnyBusyTurn())
        assertEquals("gb-main", runtime.startMainSession())

        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<BotSessionTurnResult> {
                runtime.sendHiddenInteraction("first", "task-settled:busy-1")
            }
            assertTrue(t1PromptSent.await(5, TimeUnit.SECONDS))
            assertTrue("hasAnyBusyTurn must be true while active", runtime.hasAnyBusyTurn())
            assertEquals(0, idleNotifications.get())

            val t2Thread = AtomicReference<Thread>()
            val t2Started = CountDownLatch(1)
            val f2 = pool.submit<BotSessionTurnResult> {
                t2Thread.set(Thread.currentThread())
                t2Started.countDown()
                runtime.sendUserMessage("second", requestId = "bot-busy-2")
            }
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t2Thread.get(), "T2 did not enter queue wait")
            assertTrue("hasAnyBusyTurn must be true with queued turn", runtime.hasAnyBusyTurn())

            t1Gate.countDown()
            assertEquals("completed", f1.get(5, TimeUnit.SECONDS).status)
            assertEquals("completed", f2.get(5, TimeUnit.SECONDS).status)

            assertTrue("onAllTurnsIdle must fire once all turns drain", idleLatch.await(5, TimeUnit.SECONDS))
            assertFalse("hasAnyBusyTurn must be false after drain", runtime.hasAnyBusyTurn())
            assertTrue(idleNotifications.get() >= 1)
        } finally {
            t1Gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun predecessorActiveTurnExceptionDoesNotAbortQueuedTurns() {
        val transport = GatedSessionTransport()
        val firstFollowOpened = CountDownLatch(1)
        val releaseFirstSnapshot = CountDownLatch(1)
        transport.onFirstSnapshotWait = {
            firstFollowOpened.countDown()
            releaseFirstSnapshot.await(5, TimeUnit.SECONDS)
            null // Causes waitForSnapshot() to throw BotSessionException.
        }
        val runtime = BotSessionRuntime(
            transport = transport,
            retryDelayMillis = 0,
            now = { 1_000L },
        )
        assertEquals("gb-main", runtime.startMainSession())

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit<Throwable?> {
                runCatching {
                    runtime.sendHiddenInteraction("failing", "task-settled:fail")
                }.exceptionOrNull()
            }
            assertTrue("T1 must open follow stream", firstFollowOpened.await(5, TimeUnit.SECONDS))

            val t2Thread = AtomicReference<Thread>()
            val t2Started = CountDownLatch(1)
            val f2 = pool.submit<BotSessionTurnResult> {
                t2Thread.set(Thread.currentThread())
                t2Started.countDown()
                runtime.sendUserMessage("second", requestId = "bot-after-fail-1")
            }
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t2Thread.get(), "T2 did not park behind T1")

            val t3Thread = AtomicReference<Thread>()
            val t3Started = CountDownLatch(1)
            val f3 = pool.submit<BotSessionTurnResult> {
                t3Thread.set(Thread.currentThread())
                t3Started.countDown()
                runtime.sendUserMessage("third", requestId = "bot-after-fail-2")
            }
            assertTrue(t3Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t3Thread.get(), "T3 did not park behind T2")

            releaseFirstSnapshot.countDown()

            val t1Error = f1.get(5, TimeUnit.SECONDS)
            assertNotNull("T1 must propagate its transport failure", t1Error)
            assertTrue(t1Error is BotSessionException)

            val r2 = f2.get(5, TimeUnit.SECONDS)
            val r3 = f3.get(5, TimeUnit.SECONDS)
            assertEquals("completed", r2.status)
            assertEquals("reply:bot-after-fail-1", r2.text)
            assertEquals("completed", r3.status)
            assertEquals("reply:bot-after-fail-2", r3.text)
            assertEquals(
                listOf("bot-after-fail-1", "bot-after-fail-2"),
                transport.promptOrder.toList(),
            )
            assertFalse(runtime.isMainTurnBusy())
        } finally {
            releaseFirstSnapshot.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun workerReplacedCancelsEveryQueuedTurnWithoutDeadlock() {
        val transport = GatedSessionTransport()
        val t1PromptSent = transport.promptLatch("task-settled:t1")
        val t1Gate = transport.turnGate("task-settled:t1")
        val runtime = BotSessionRuntime(
            transport = transport,
            retryDelayMillis = 0,
            now = { 1_000L },
        )
        assertEquals("gb-main", runtime.startMainSession())

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit<BotSessionTurnResult> {
                runtime.sendHiddenInteraction("first", "task-settled:t1")
            }
            assertTrue(t1PromptSent.await(5, TimeUnit.SECONDS))

            val t2Thread = AtomicReference<Thread>()
            val t2Started = CountDownLatch(1)
            val f2 = pool.submit<BotSessionTurnResult> {
                t2Thread.set(Thread.currentThread())
                t2Started.countDown()
                runtime.sendHeldInteraction("second", "held:t2")
            }
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t2Thread.get(), "T2 did not park")

            val t3Thread = AtomicReference<Thread>()
            val t3Started = CountDownLatch(1)
            val f3 = pool.submit<BotSessionTurnResult> {
                t3Thread.set(Thread.currentThread())
                t3Started.countDown()
                runtime.sendHeldInteraction("third", "held:t3")
            }
            assertTrue(t3Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t3Thread.get(), "T3 did not park")

            runtime.workerReplaced()
            t1Gate.countDown()

            val r1 = f1.get(5, TimeUnit.SECONDS)
            val r2 = f2.get(5, TimeUnit.SECONDS)
            val r3 = f3.get(5, TimeUnit.SECONDS)

            assertEquals("cancelled", r1.status)
            assertEquals("cancelled", r2.status)
            assertEquals("cancelled", r3.status)
            assertEquals(listOf("task-settled:t1"), transport.promptOrder.toList())
        } finally {
            t1Gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun cancellingQueuedTurnAfterActiveFinishesFiresOnAllTurnsIdleExactlyOnce() {
        val transport = GatedSessionTransport()
        val t1PromptSent = transport.promptLatch("task-settled:idle-t1")
        val t1Gate = transport.turnGate("task-settled:idle-t1")
        val idleCalls = AtomicInteger(0)
        val idleFired = CountDownLatch(1)
        val runtime = BotSessionRuntime(
            transport = transport,
            retryDelayMillis = 0,
            now = { 1_000L },
            onAllTurnsIdle = {
                idleCalls.incrementAndGet()
                idleFired.countDown()
            },
        )
        assertEquals("gb-main", runtime.startMainSession())

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit<BotSessionTurnResult> {
                runtime.sendHiddenInteraction("first", "task-settled:idle-t1")
            }
            assertTrue(t1PromptSent.await(5, TimeUnit.SECONDS))

            val t2Thread = AtomicReference<Thread>()
            val t2Started = CountDownLatch(1)
            val f2 = pool.submit<BotSessionTurnResult> {
                t2Thread.set(Thread.currentThread())
                t2Started.countDown()
                runtime.sendHeldInteraction("second", "held:idle-t2")
            }
            assertTrue(t2Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t2Thread.get(), "T2 did not park")

            val t3Thread = AtomicReference<Thread>()
            val t3Started = CountDownLatch(1)
            val f3 = pool.submit<BotSessionTurnResult> {
                t3Thread.set(Thread.currentThread())
                t3Started.countDown()
                runtime.sendHeldInteraction("third", "held:idle-t3")
            }
            assertTrue(t3Started.await(5, TimeUnit.SECONDS))
            waitForThreadWaiting(t3Thread.get(), "T3 did not park")

            assertTrue(runtime.hasAnyBusyTurn())
            assertEquals(0, idleCalls.get())

            // Cancel active + queued turns; T1 finishes while T2 and T3 are still in the queue,
            // so only the final cancelled queued turn leaving the queue makes the runtime idle.
            runtime.workerReplaced()
            t1Gate.countDown()

            val r1 = f1.get(5, TimeUnit.SECONDS)
            val r2 = f2.get(5, TimeUnit.SECONDS)
            val r3 = f3.get(5, TimeUnit.SECONDS)

            assertEquals("cancelled", r1.status)
            assertEquals("cancelled", r2.status)
            assertEquals("cancelled", r3.status)
            assertTrue("onAllTurnsIdle must fire when cancelled queued turns drain", idleFired.await(5, TimeUnit.SECONDS))
            assertEquals("onAllTurnsIdle must fire exactly once", 1, idleCalls.get())
            assertFalse(runtime.hasAnyBusyTurn())
        } finally {
            t1Gate.countDown()
            pool.shutdownNow()
        }
    }

    private fun waitForThreadWaiting(thread: Thread, message: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.WAITING || thread.state == Thread.State.TIMED_WAITING) {
                return
            }
            Thread.sleep(2)
        }
        throw AssertionError("$message (state=${thread.state})")
    }

    private class GatedSessionTransport : BotSessionTransport {
        val promptOrder = CopyOnWriteArrayList<String>()
        private val promptLatches = HashMap<String, CountDownLatch>()
        private val turnGates = HashMap<String, CountDownLatch>()
        private val turnCounter = AtomicInteger(0)
        private val activeMux = AtomicReference<GatedFollowConnection?>()
        @Volatile
        var onFirstSnapshotWait: (() -> JsonObject?)? = null

        @Synchronized
        fun promptLatch(requestId: String): CountDownLatch =
            promptLatches.getOrPut(requestId) { CountDownLatch(1) }

        @Synchronized
        fun turnGate(requestId: String): CountDownLatch =
            turnGates.getOrPut(requestId) { CountDownLatch(1) }

        override fun call(endpoint: String, args: JsonObject): JsonObject {
            val request = (args["request"] as? JsonObject)?.members ?: emptyMap()
            return when (endpoint) {
                "session/create" -> {
                    val sessionId = (request["sessionId"] as? JsonString)?.value ?: "gb-main"
                    val preset = (request["agentPreset"] as? JsonString)?.value ?: "phone-bot"
                    JsonObject(
                        linkedMapOf(
                            "sessionId" to JsonString(sessionId),
                            "agentPreset" to JsonString(preset),
                        ),
                    )
                }
                "phone/botClaimSession" -> JsonObject(linkedMapOf("ok" to JsonBool(true)))
                "session/prompt" -> {
                    val requestId = (request["requestId"] as? JsonString)?.value ?: ""
                    promptOrder += requestId
                    activeMux.get()?.attachRequest(requestId)
                    synchronized(this) { promptLatches[requestId] }?.countDown()
                    JsonObject(linkedMapOf("ok" to JsonBool(true)))
                }
                "session/cancel" -> {
                    activeMux.get()?.markCancelled()
                    JsonObject(linkedMapOf("ok" to JsonBool(true)))
                }
                else -> JsonObject(linkedMapOf("ok" to JsonBool(true)))
            }
        }

        override fun openFollow(): BotFollowConnection {
            val turnNum = turnCounter.incrementAndGet()
            val snapshotOverride = if (turnNum == 1) onFirstSnapshotWait else null
            val mux = GatedFollowConnection(turnNum, snapshotOverride)
            activeMux.set(mux)
            return mux
        }

        private inner class GatedFollowConnection(
            private val turnNumber: Int,
            private val snapshotOverride: (() -> JsonObject?)?,
        ) : BotFollowConnection {
            private var step = 0
            @Volatile
            private var requestId: String = ""
            @Volatile
            private var cancelled: Boolean = false
            private val closeSignal = CountDownLatch(1)

            fun attachRequest(id: String) {
                requestId = id
            }

            fun markCancelled() {
                cancelled = true
                synchronized(this@GatedSessionTransport) { turnGates[requestId] }?.countDown()
            }

            override fun send(frame: JsonObject) = Unit

            override fun receive(): JsonObject? {
                val currentStep = step++
                if (currentStep == 0) {
                    if (snapshotOverride != null) return snapshotOverride.invoke()
                    return JsonObject(
                        linkedMapOf(
                            "type" to JsonString("item"),
                            "streamId" to JsonString("follow"),
                            "value" to JsonObject(linkedMapOf("type" to JsonString("snapshot"))),
                        ),
                    )
                }
                if (currentStep == 1) {
                    val gate = synchronized(this@GatedSessionTransport) { turnGates[requestId] }
                    gate?.await(5, TimeUnit.SECONDS)
                    if (closeSignal.count == 0L) return null
                    return JsonObject(
                        linkedMapOf(
                            "type" to JsonString("item"),
                            "streamId" to JsonString("follow"),
                            "value" to JsonObject(
                                linkedMapOf(
                                    "type" to JsonString("event"),
                                    "event" to JsonObject(
                                        linkedMapOf(
                                            "type" to JsonString("assistant/message"),
                                            "seq" to JsonNumber((turnNumber * 10 + 1).toString()),
                                            "data" to JsonObject(
                                                linkedMapOf(
                                                    "turn" to JsonNumber(turnNumber.toString()),
                                                    "message" to JsonObject(
                                                        linkedMapOf(
                                                            "content" to JsonArray(
                                                                listOf(
                                                                    JsonObject(
                                                                        linkedMapOf(
                                                                            "type" to JsonString("text"),
                                                                            "text" to JsonString("reply:$requestId"),
                                                                        ),
                                                                    ),
                                                                ),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                if (currentStep == 2) {
                    val reasonKind = if (cancelled) "aborted" else "completed"
                    return JsonObject(
                        linkedMapOf(
                            "type" to JsonString("item"),
                            "streamId" to JsonString("follow"),
                            "value" to JsonObject(
                                linkedMapOf(
                                    "type" to JsonString("event"),
                                    "event" to JsonObject(
                                        linkedMapOf(
                                            "type" to JsonString("turn/end"),
                                            "seq" to JsonNumber((turnNumber * 10 + 2).toString()),
                                            "data" to JsonObject(
                                                linkedMapOf(
                                                    "turn" to JsonNumber(turnNumber.toString()),
                                                    "reason" to JsonObject(
                                                        linkedMapOf("kind" to JsonString(reasonKind)),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                return null
            }

            override fun close() {
                closeSignal.countDown()
                synchronized(this@GatedSessionTransport) { turnGates[requestId] }?.countDown()
            }
        }
    }
}
