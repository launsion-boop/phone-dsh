// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.driver

import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotRowBatch
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.ui.bot.state.BotRuntimePresentation
import com.phonedsh.ui.bot.state.BotUIHistoryPage
import com.phonedsh.ui.bot.state.BotUiContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotChatModelStopRegressionTest {
    private class FakeDriver(
        private val initialCachedRows: List<com.phonedsh.bot.rows.BotRow> = emptyList(),
        var historyReady: Boolean = true,
    ) : BotChatDriver {
        val stopCalls = mutableListOf<String?>()
        var turnProcessesCalls = 0
        val live = MutableSharedFlow<BotLiveFrame>(extraBufferCapacity = 32)
        val pres = MutableStateFlow(BotRuntimePresentation())
        val batches = MutableSharedFlow<BotRowBatch>(extraBufferCapacity = 32)

        override suspend fun history(before: String?, limit: Int) = BotUIHistoryPage(emptyList(), null, false)
        override fun watch(cursor: Long): Flow<BotRowBatch> = batches
        override suspend fun perform(action: BotUserAction): BotActionResult = BotActionResult.Accepted("evt-${action.nonce}")
        override suspend fun stopCurrentTurn(turnID: String?) {
            stopCalls += turnID
        }
        override suspend fun turnProcesses(): Map<Int, BotTurnProcess> {
            turnProcessesCalls += 1
            return emptyMap()
        }
        override fun liveFrames(): Flow<BotLiveFrame> = live
        override fun presentation(): Flow<BotRuntimePresentation> = pres
        override fun cachedRowsSnapshot(): List<com.phonedsh.bot.rows.BotRow> = initialCachedRows
        override val initialHistoryLoaded: Boolean get() = historyReady
    }

    @Test
    fun stopDuringAwaitingTurnStillForwardsCancelAndBlocksLateFrames() {
        val driver = FakeDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("main", "Bot", 0),
            driver = driver,
            scope = scope,
        )
        model.start()

        // User sends a message -> awaitingTurn=true, runningTurnID=null
        model.send("long prompt")
        assertTrue(model.state.value.awaitingTurn)
        assertNull(model.state.value.runningTurnID)

        // User taps Stop before turn/start arrives -> must forward stopCurrentTurn(null)
        model.stop()
        assertFalse(model.state.value.awaitingTurn)
        assertEquals(listOf<String?>(null), driver.stopCalls)

        // Late untagged TextDelta after stop must be ignored (no zombie live turn)
        driver.live.tryEmit(BotLiveFrame.TextDelta("ghost delta"))
        assertNull(model.state.value.live)
        assertNull(model.state.value.runningTurnID)
        model.close()
    }

    @Test
    fun staleDurableSnapshotAfterTurnEndDoesNotResurrectTurn() {
        val driver = FakeDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("main", "Bot", 0),
            driver = driver,
            scope = scope,
        )
        model.start()

        driver.live.tryEmit(
            BotLiveFrame.Event(
                JsonObject(
                    linkedMapOf(
                        "type" to JsonString("turn/start"),
                        "time" to JsonNumber("1000"),
                        "data" to JsonObject(linkedMapOf("turn" to JsonNumber("7"))),
                    ),
                ),
            ),
        )
        assertEquals("turn-7", model.state.value.runningTurnID)

        driver.live.tryEmit(
            BotLiveFrame.Event(
                JsonObject(
                    linkedMapOf(
                        "type" to JsonString("turn/end"),
                        "time" to JsonNumber("1100"),
                        "data" to JsonObject(linkedMapOf("turn" to JsonNumber("7"))),
                    ),
                ),
            ),
        )
        assertNull(model.state.value.runningTurnID)

        // Settle live via watch batches, then push a lagging durable snapshot for turn-7
        repeat(4) {
            driver.batches.tryEmit(BotRowBatch(emptyList(), emptyList(), it.toLong() + 1, false))
        }
        assertNull(model.state.value.live)

        model.applyPresentation(BotRuntimePresentation(fishState = BotFishLifecycle.THINKING, runningTurnID = "turn-7"))
        assertNull("lagging durable snapshot must not resurrect ended turn-7", model.state.value.runningTurnID)
        model.close()
    }

    @Test
    fun textDeltaBurstCoalescesUntilFlushAndFlushesCleanlyOnTurnEnd() {
        val driver = FakeDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("main", "Bot", 0),
            driver = driver,
            scope = scope,
        )
        model.start()

        driver.live.tryEmit(
            BotLiveFrame.Event(
                JsonObject(
                    linkedMapOf(
                        "type" to JsonString("turn/start"),
                        "time" to JsonNumber("1000"),
                        "data" to JsonObject(linkedMapOf("turn" to JsonNumber("9"))),
                    ),
                ),
            ),
        )
        // Burst 5 deltas within a single 80ms flush window; buffer remains empty until flush/turn-end
        // and all 5 chunks are preserved in order on turn/end.
        listOf("Hello", ", ", "world", "!", " 123").forEach { chunk ->
            driver.live.tryEmit(BotLiveFrame.TextDelta(chunk))
        }
        driver.live.tryEmit(
            BotLiveFrame.Event(
                JsonObject(
                    linkedMapOf(
                        "type" to JsonString("turn/end"),
                        "time" to JsonNumber("1050"),
                        "data" to JsonObject(linkedMapOf("turn" to JsonNumber("9"))),
                    ),
                ),
            ),
        )
        val segments = model.state.value.live?.segments.orEmpty()
        assertEquals(listOf(BotLiveSegment.Text("Hello, world! 123")), segments)
        assertNull(model.state.value.runningTurnID)
        model.close()
    }

    @Test
    fun coldDriverSuppressesEmptyStateUntilInitialHistoryLoadsAndWatchSkipsTurnProcesses() {
        val driver = FakeDriver(historyReady = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("cold-bot", "Cold Bot", 0),
            driver = driver,
            scope = scope,
        )
        // Before initialHistoryLoaded flips true, empty state must NOT flash.
        assertTrue(model.state.value.awaitingInitialHistory)
        assertFalse(model.state.value.isEmpty)

        model.start()
        driver.historyReady = true
        driver.batches.tryEmit(BotRowBatch(emptyList(), emptyList(), 1L, false))

        assertFalse(model.state.value.awaitingInitialHistory)
        assertTrue(model.state.value.isEmpty)
        assertEquals("watch loop must not invoke dead turnProcesses()", 0, driver.turnProcessesCalls)
        model.close()
    }

    @Test
    fun warmDriverCachedRowsSeedFrameZeroWithoutEmptyFlash() {
        val row = com.phonedsh.bot.rows.BotRow(
            id = "row-1",
            botID = "warm-bot",
            kind = com.phonedsh.bot.rows.BotRowKind.MESSAGE,
            seq = 1L,
            updatedSeq = 1L,
            createdAt = 1_000L,
            role = "user",
            body = com.phonedsh.bot.rows.BotRowBody(
                type = com.phonedsh.bot.rows.BotRowBodyType.TEXT,
                additionalProperties = mapOf("text" to JsonString("hello")),
            ),
            provenance = com.phonedsh.bot.rows.BotRowProvenance(
                eventIDs = listOf("evt-1"),
                trust = com.phonedsh.bot.rows.BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            streaming = false,
        )
        val driver = FakeDriver(initialCachedRows = listOf(row), historyReady = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("warm-bot", "Warm Bot", 0),
            driver = driver,
            scope = scope,
        )
        assertFalse(model.state.value.awaitingInitialHistory)
        assertFalse(model.state.value.isEmpty)
        assertEquals(listOf("row-1"), model.state.value.rows.map { it.id })
        model.close()
    }

    @Test
    fun midTurnDurablePresentationClearExitsToolRunningAfterWorkerPark() {
        val driver = FakeDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = BotChatModel(
            context = BotUiContext("park-bot", "Park Bot", 0),
            driver = driver,
            scope = scope,
        )
        model.start()

        // Turn starts and runs a live bash tool call while driver publishes runningTurnID.
        driver.pres.value = BotRuntimePresentation(runningTurnID = "turn-12")
        driver.live.tryEmit(
            BotLiveFrame.Event(
                JsonObject(
                    linkedMapOf(
                        "type" to JsonString("turn/start"),
                        "seq" to JsonNumber("1"),
                        "data" to JsonObject(linkedMapOf("turn" to JsonNumber("12"))),
                    ),
                ),
            ),
        )
        driver.live.tryEmit(BotLiveFrame.ToolCallProgress(name = "bash", bytes = 48))
        assertEquals("turn-12", model.state.value.runningTurnID)
        assertTrue("live turn should be active before park", model.state.value.live != null)

        // Worker parks/restarts mid-turn: no `turn/end` live frame arrives; driver clears runningTurnID -> null.
        driver.pres.value = BotRuntimePresentation(runningTurnID = null)

        assertNull("runningTurnID must clear on worker park without turn/end", model.state.value.runningTurnID)
        assertNull("stale live turn must tear down instead of wedging in TOOL_RUNNING", model.state.value.live)
        assertNull("activity line must clear back to idle", model.state.value.presence.line)
        model.close()
    }
}
