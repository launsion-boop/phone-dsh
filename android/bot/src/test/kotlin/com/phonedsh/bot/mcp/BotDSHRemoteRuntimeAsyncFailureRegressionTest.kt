// SPDX-License-Identifier: MIT
package com.phonedsh.bot.mcp

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.wake.BotTurnOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for BUG-AND-205:
 * When a task's `transport.runTurn(...)` throws a non-cancellation exception
 * outside host park, the runtime must still append `task.settled` and wake an
 * asynchronous CHAT parent session with the failure details.
 */
class BotDSHRemoteRuntimeAsyncFailureRegressionTest {
    private class FailingChildTaskTransport(
        private val childError: Throwable,
    ) : BotTaskTransport {
        private val created = AtomicInteger(0)
        val prompts = CopyOnWriteArrayList<TaskPromptRecord>()

        override suspend fun createSession(
            kind: BotSessionKind,
            capabilities: List<String>,
        ): String = "gb-created-${created.incrementAndGet()}"

        override suspend fun runTurn(
            sessionId: String,
            kind: BotSessionKind,
            prompt: String,
            requestId: String,
        ): BotTaskTurnResult {
            prompts += TaskPromptRecord(sessionId, kind, prompt, requestId)
            if (kind == BotSessionKind.TASK) throw childError
            return BotTaskTurnResult(sessionId = sessionId, status = "completed", text = "ack")
        }

        override suspend fun cancelTurn(sessionId: String, includeQueued: Boolean): Boolean = true

        override suspend fun ensureSession(sessionId: String, kind: BotSessionKind): Boolean = true

        override suspend fun currentMainSession(): String = "gb-main"

        override suspend fun cancelApproval(approvalId: String, reason: String): Boolean = true

        override suspend fun durableApprovalDecision(approvalId: String): BotTaskApprovalDecision? = null
    }

    @Test
    fun asyncTaskTransportExceptionAppendsTaskSettledAndWakesParentChat() {
        TaskSqliteStore.open().use { sqlite ->
            val transport = FailingChildTaskTransport(IllegalStateException("rpc channel broken"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val remote = BotDSHRemoteRuntime(
                store = sqlite.store,
                transport = transport,
                botId = "main",
                botRoot = "/tmp/bot/main",
                now = { 2_000L },
                scope = scope,
                incarnationOf = { "inc-${it.sessionId}" },
            )
            try {
                val started = runBlocking {
                    remote.start(
                        BotTaskRequest(
                            parent = taskCaller("gb-main", BotSessionKind.CHAT),
                            title = "Nightly sync",
                            prompt = "run sync",
                            asynchronous = true,
                            timeoutMs = 30_000,
                        ),
                    )
                }
                val expectedWakeId = BotTurnOrigin.taskSettledRequestId(started.taskId)
                runBlocking {
                    withTimeout(3_000) {
                        while (remote.recordFor(started.taskId)?.status != "failed" ||
                            transport.prompts.none { it.requestId == expectedWakeId }
                        ) {
                            delay(5)
                        }
                    }
                }

                val failed = remote.recordFor(started.taskId)!!
                assertEquals("failed", failed.status)
                assertEquals("rpc channel broken", failed.error)

                val events = sqlite.store.events(0, 1_000)
                assertTrue(
                    "task.updated(failed) must be persisted",
                    events.any { it.type == "task.updated" && it.eventId == "persisted:failed:${started.taskId}" },
                )
                val settledEvent = events.firstOrNull {
                    it.type == "task.settled" && it.eventId == "settled:${started.taskId}"
                }
                assertNotNull("task.settled must be appended on transport exception", settledEvent)
                val settledData = settledEvent!!.data as JsonObject
                assertEquals(JsonString("failed"), settledData.members["status"])
                assertEquals(JsonString("rpc channel broken"), settledData.members["error"])

                val wake = transport.prompts.first { it.requestId == expectedWakeId }
                assertEquals("gb-main", wake.sessionId)
                assertEquals(BotSessionKind.CHAT, wake.kind)
                assertTrue(wake.prompt.contains("Nightly sync"))
                assertTrue(wake.prompt.contains("failed"))
                assertTrue(wake.prompt.contains(started.taskId))
                assertTrue(wake.prompt.contains("rpc channel broken"))
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun syncTaskTransportExceptionAppendsTaskSettledWithoutParentWake() {
        TaskSqliteStore.open().use { sqlite ->
            val transport = FailingChildTaskTransport(IllegalStateException("sync rpc timeout"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val remote = BotDSHRemoteRuntime(
                store = sqlite.store,
                transport = transport,
                botId = "main",
                botRoot = "/tmp/bot/main",
                now = { 2_000L },
                scope = scope,
                incarnationOf = { "inc-${it.sessionId}" },
            )
            try {
                val failed = runBlocking {
                    remote.start(
                        BotTaskRequest(
                            parent = taskCaller("gb-main", BotSessionKind.CHAT),
                            title = "Sync probe",
                            prompt = "run probe",
                            asynchronous = false,
                            timeoutMs = 30_000,
                        ),
                    )
                }
                assertEquals("failed", failed.status)
                assertEquals("sync rpc timeout", failed.error)

                val events = sqlite.store.events(0, 1_000)
                assertTrue(
                    "sync failure must still append task.settled",
                    events.any { it.type == "task.settled" && it.eventId == "settled:${failed.taskId}" },
                )
                assertFalse(
                    "sync task must not wake parent chat",
                    transport.prompts.any { it.requestId == BotTurnOrigin.taskSettledRequestId(failed.taskId) },
                )
            } finally {
                scope.cancel()
            }
        }
    }
}
