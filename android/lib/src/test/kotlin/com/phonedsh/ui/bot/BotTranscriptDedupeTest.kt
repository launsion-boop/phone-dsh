// Regression tests for BUG-AND-722: local-<nonce> optimistic user bubble reconciliation race.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot

import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotRowBatch
import com.phonedsh.bot.rows.BotRowBody
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotRowKind
import com.phonedsh.bot.rows.BotRowProvenance
import com.phonedsh.ui.bot.state.BotTranscriptState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BotTranscriptDedupeTest {

    @Test
    fun `watch batch arriving before perform updates local row replaces local bubble by chatActionNonce`() {
        val nonce = "nonce-race-1"
        val optimistic = BotRow(
            id = "${BotTranscriptState.LOCAL_PREFIX}$nonce",
            botID = "main",
            seq = 1L,
            updatedSeq = 1L,
            kind = BotRowKind.SEND_MESSAGE,
            role = "user",
            body = BotRowBody(
                type = BotRowBodyType.TEXT,
                additionalProperties = mapOf("text" to JsonString("Give 12 numbered tips for Android UX.")),
            ),
            provenance = BotRowProvenance(
                eventIDs = listOf("local:$nonce"),
                trust = BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            streaming = false,
            createdAt = 1_000L,
            chatActionNonce = nonce,
        )
        val projected = BotRow(
            id = "e-gb-main-1000000000000",
            botID = "main",
            seq = 1_000_000L,
            updatedSeq = 1_000_000L,
            kind = BotRowKind.MESSAGE,
            role = "user",
            body = BotRowBody(
                type = BotRowBodyType.TEXT,
                additionalProperties = mapOf("text" to JsonString("Give 12 numbered tips for Android UX.")),
            ),
            provenance = BotRowProvenance(
                eventIDs = listOf("evt-action-real-1"),
                trust = BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            streaming = false,
            createdAt = 1_000L,
            chatActionNonce = nonce,
        )

        val initial = BotTranscriptState(rows = listOf(optimistic))
        val afterWatch = initial.apply(
            BotRowBatch(rows = listOf(projected), deletes = emptyList(), cursor = 1L, reset = false),
        )

        assertEquals("projected row must replace local-<nonce> in place without duplicating", 1, afterWatch.rows.size)
        assertEquals(projected.id, afterWatch.rows.single().id)
        assertFalse(afterWatch.rows.single().id.startsWith(BotTranscriptState.LOCAL_PREFIX))
    }

    @Test
    fun `legacy local row without chatActionNonce field still reconciles via local-prefix id`() {
        val nonce = "nonce-legacy-2"
        val optimisticWithoutField = BotRow(
            id = "${BotTranscriptState.LOCAL_PREFIX}$nonce",
            botID = "main",
            seq = 1L,
            updatedSeq = 1L,
            kind = BotRowKind.SEND_MESSAGE,
            role = "user",
            body = BotRowBody(
                type = BotRowBodyType.TEXT,
                additionalProperties = mapOf("text" to JsonString("ping_old_session")),
            ),
            provenance = BotRowProvenance(
                eventIDs = listOf("local:$nonce"),
                trust = BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            streaming = false,
            createdAt = 2_000L,
            chatActionNonce = null,
        )
        val projected = optimisticWithoutField.copy(
            id = "e-gb-main-42",
            kind = BotRowKind.MESSAGE,
            provenance = BotRowProvenance(
                eventIDs = listOf("evt-action-real-2"),
                trust = BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            chatActionNonce = nonce,
        )

        val afterWatch = BotTranscriptState(rows = listOf(optimisticWithoutField)).apply(
            BotRowBatch(rows = listOf(projected), deletes = emptyList(), cursor = 2L, reset = false),
        )
        assertEquals(1, afterWatch.rows.size)
        assertEquals("e-gb-main-42", afterWatch.rows.single().id)
    }
}
