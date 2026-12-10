// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.projection.BotSessionLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotActivityPacerAndSetStatusTest {

    private fun event(
        seq: Long,
        type: String,
        time: Long,
        vararg pairs: Pair<String, com.phonedsh.agentcore.JsonValue>,
    ): BotSessionLogRecord = BotSessionLogRecord(
        seq = seq,
        type = type,
        time = time,
        data = linkedMapOf(*pairs),
    )

    @Test
    fun setStatusSanitizesAndPersistsAcrossToolResultUntilTurnEnd() {
        assertEquals("Checking flight prices", BotActivityReducer.cleanSetStatus("is checking flight prices."))
        assertEquals("正在查东京周五航班", BotActivityReducer.cleanSetStatus("  正在查东京周五航班。 "))
        assertNull(BotActivityReducer.cleanSetStatus("Bearer sk-test123456"))

        val events = listOf(
            event(1, "turn/start", 1_000L),
            event(
                2,
                "tool/call",
                1_100L,
                "callId" to JsonString("c-status-1"),
                "name" to JsonString("mcp__phone__SetStatus"),
                "arguments" to JsonObject(mapOf("status" to JsonString("正在查东京周五航班。"))),
            ),
            event(
                3,
                "tool/result",
                1_110L,
                "callId" to JsonString("c-status-1"),
            ),
            event(4, "step/start", 1_200L),
        )

        val act = BotActivityReducer.activity(events)
        assertEquals(BotActivityStatus.TOOL_RUNNING, act?.status)
        assertEquals("正在查东京周五航班", act?.detail)
        assertEquals(1_100L, act?.startedAt)
    }

    @Test
    fun runningVisibleToolOverridesSetStatusAndReturnsToReviewing() {
        val events = listOf(
            event(1, "turn/start", 1_000L),
            event(
                2,
                "tool/call",
                1_100L,
                "callId" to JsonString("c-status-1"),
                "name" to JsonString("mcp__phone__SetStatus"),
                "arguments" to JsonObject(mapOf("status" to JsonString("准备搜索航班"))),
            ),
            event(3, "tool/result", 1_110L, "callId" to JsonString("c-status-1")),
            event(
                4,
                "tool/call",
                1_200L,
                "callId" to JsonString("c-web-1"),
                "name" to JsonString("browser_navigate"),
                "arguments" to JsonObject(mapOf("url" to JsonString("https://example.com/flights"))),
            ),
        )
        val duringTool = BotActivityReducer.activity(events)
        assertEquals(BotActivityCategory.BROWSING, duringTool?.category)
        assertEquals("正在打开网页 · example.com", duringTool?.detail)

        val afterTool = BotActivityReducer.activity(
            events + event(5, "tool/result", 2_000L, "callId" to JsonString("c-web-1")),
        )
        assertEquals(BotActivityStatus.TOOL_RUNNING, afterTool?.status)
        assertEquals(BotActivityCategory.GENERIC, afterTool?.category)
        assertEquals("准备搜索航班", afterTool?.detail)
    }

    @Test
    fun successfulToolResultWithoutSetStatusCarriesForwardToolPhrase() {
        val events = listOf(
            event(1, "turn/start", 1_000L),
            event(
                2,
                "tool/call",
                1_200L,
                "callId" to JsonString("c-web-1"),
                "name" to JsonString("browser_navigate"),
                "arguments" to JsonObject(mapOf("url" to JsonString("https://example.com/flights"))),
            ),
            event(3, "tool/result", 2_000L, "callId" to JsonString("c-web-1")),
        )
        val afterTool = BotActivityReducer.activity(events)
        assertEquals(BotActivityStatus.TOOL_RUNNING, afterTool?.status)
        assertEquals(BotActivityCategory.BROWSING, afterTool?.category)
        assertEquals("正在打开网页 · example.com", afterTool?.detail)
    }

    @Test
    fun pacerAppliesQuietWindowInstantToolRevealDwellGapHoldAndExitFreeze() {
        val pacer = BotActivityPacer()
        val thinking = BotActivity(
            status = BotActivityStatus.THINKING,
            detail = "正在思考…",
            category = BotActivityCategory.THINKING,
            startedAt = 1_000L,
        )

        // 1. Pure thinking stays quiet during the first 2,500ms.
        pacer.receive(thinking, turnActive = true, now = 1_000L)
        assertFalse(pacer.isVisible)
        assertEquals(3_500L, pacer.nextDeadline)

        // 2. Concrete tool / SetStatus at +400ms bypasses quiet window and shows immediately at 0ms.
        val status1 = BotActivity(
            status = BotActivityStatus.TOOL_RUNNING,
            detail = "正在查东京周五航班",
            category = BotActivityCategory.GENERIC,
            startedAt = 1_400L,
        )
        pacer.receive(status1, turnActive = true, now = 1_400L)
        assertTrue(pacer.isVisible)
        assertEquals("正在查东京周五航班", pacer.displayText)

        // 3. Another concrete tool within 800ms queues instead of flickering.
        val status2 = BotActivity(
            status = BotActivityStatus.TOOL_RUNNING,
            detail = "正在打开网页 · example.com",
            category = BotActivityCategory.BROWSING,
            startedAt = 1_600L,
        )
        pacer.receive(status2, turnActive = true, now = 1_600L)
        assertEquals("正在查东京周五航班", pacer.displayText)
        assertEquals(2_200L, pacer.nextDeadline)

        // At 2,200ms (800ms dwell elapsed), queued step promotes cleanly.
        pacer.tick(2_200L)
        assertEquals("正在打开网页 · example.com", pacer.displayText)

        // 4. Transient drop back to generic thinking while turnActive holds concrete text for 800ms.
        pacer.receive(thinking, turnActive = true, now = 3_000L)
        assertTrue(pacer.isVisible)
        assertEquals("正在打开网页 · example.com", pacer.displayText)
        assertEquals(3_800L, pacer.nextDeadline)

        // 5. Same step with updated startedAt preserves original step timer & 60s elapsed suffix.
        val status2Again = status2.copy(startedAt = 3_500L)
        pacer.receive(status2Again, turnActive = true, now = 62_200L)
        assertEquals("正在打开网页 · example.com · 1 分钟", pacer.displayText)

        // 6. Turn ends -> 220ms exit freeze keeps last displayText intact while fading out.
        pacer.receive(null, turnActive = false, now = 62_300L)
        assertFalse(pacer.isVisible)
        assertTrue(pacer.isExiting)
        assertEquals("正在打开网页 · example.com · 1 分钟", pacer.displayText)
        assertEquals(62_520L, pacer.nextDeadline)

        // After 220ms exit freeze, clears cleanly to idle.
        pacer.tick(62_520L)
        assertFalse(pacer.isVisible)
        assertFalse(pacer.isExiting)
        assertEquals("", pacer.displayText)
    }
}
