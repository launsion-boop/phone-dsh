// SPDX-License-Identifier: MIT
package com.phonedsh.bot.proactive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProactiveTurnReplyTest {
    @Test
    fun buildsTheFrozenTaskDoneCandidate() {
        val c = ProactiveTurnReply.candidate(
            botId = "bot-b", botName = "  小智 ", sessionId = "sess-1", turn = 3,
            text = "  明天上海多云，\n\n18–24°C。 \t", rowSeq = 41, createdAt = 1778587200000,
        )!!
        assertEquals(ProactiveKind.TASK_DONE, c.kind)
        assertEquals("task-done:reply:sess-1:3", c.id)
        assertEquals("task-done:reply:sess-1:3", c.dedupeKey)
        assertEquals("turn.end", c.trigger)
        assertEquals("reply:sess-1:3", c.taskId)
        assertEquals("completed", c.status)
        assertEquals("XiaoZhi Bot · 小智", c.title)
        assertEquals("明天上海多云， 18–24°C。", c.body)
        assertEquals("e-sess-1-41", c.rowId)
    }

    @Test
    fun blankNameOmitsTitleAndEmptyTextYieldsNoCandidate() {
        val c = ProactiveTurnReply.candidate("b", "   ", "s", 1, "hi", 2, 0)!!
        assertNull(c.title)
        assertNull(ProactiveTurnReply.candidate("b", "n", "s", 1, " \n ", 2, 0))
        assertNull(ProactiveTurnReply.candidate("b", null, "s", 1, "", 2, 0))
    }

    @Test
    fun candidateDeliversWithBotTitleAndRowLink() {
        val sent = ArrayList<ProactiveNotification>()
        val engine = ProactiveEngine(
            settingsProvider = { ProactiveSettings(mode = ProactiveMode.ON, quietStart = "00:00", quietEnd = "00:00") },
            nowProvider = { 1_000L },
            deliverer = { n -> sent += n; ProactiveDeliveryResult(true, n.channel) },
        )
        val decision = engine.consider(
            ProactiveTurnReply.candidate("bot-b", "小智", "sess-1", 3, "好", 41, 1_000L)!!,
        )
        assertEquals(ProactiveReason.DELIVERED, decision.reason)
        assertEquals("XiaoZhi Bot · 小智", sent.single().title)
        assertEquals("phonedsh://bot/bot-b/row/e-sess-1-41", sent.single().deepLink)
    }
}
