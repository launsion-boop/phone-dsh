// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.ds.DsSpace

/** Who a transcript row belongs to, for list-level spacing only. */
internal enum class BotRowSender { USER, BOT, PEER, STATUS }

/**
 * One transcript rhythm (design-system pattern, `DsSpace.transcript*`): the gap is
 * decided from the previous row, so no row carries its own vertical padding.
 *
 * - first row: 0 (the list's content padding already sits above it);
 * - a status row (failed turn) hugs the message it belongs to: same-sender gap;
 * - anything after a status row, or at a sender change: the turn gap;
 * - consecutive rows of one sender: the same-sender gap.
 */
internal fun botTranscriptGap(previous: BotRowSender?, current: BotRowSender): Dp = when {
    previous == null -> DsSpace.s0
    current == BotRowSender.STATUS -> DsSpace.transcriptSameSender
    previous == BotRowSender.STATUS -> DsSpace.transcriptTurnGap
    previous == current -> DsSpace.transcriptSameSender
    else -> DsSpace.transcriptTurnGap
}

/** Gap above each transcript item, in list order: rows, then the live turn and streaming text. */
internal class BotTranscriptGaps(val rows: List<Dp>, val live: Dp, val streaming: Dp)

/**
 * Resolves [botTranscriptGap] across the whole list. The live turn and the streaming
 * text sit at [liveSplit] (between the rows before and after it) and count as BOT.
 */
internal fun botTranscriptGaps(
    senders: List<BotRowSender>,
    liveSplit: Int,
    liveContent: Boolean,
    streamingContent: Boolean,
): BotTranscriptGaps {
    val split = liveSplit.coerceIn(0, senders.size)
    val rows = ArrayList<Dp>(senders.size)
    var previous: BotRowSender? = null
    var live = DsSpace.s0
    var streaming = DsSpace.s0
    fun placeLive() {
        if (liveContent) { live = botTranscriptGap(previous, BotRowSender.BOT); previous = BotRowSender.BOT }
        if (streamingContent) { streaming = botTranscriptGap(previous, BotRowSender.BOT); previous = BotRowSender.BOT }
    }
    senders.forEachIndexed { i, sender ->
        if (i == split) placeLive()
        rows += botTranscriptGap(previous, sender)
        previous = sender
    }
    if (split == senders.size) placeLive()
    return BotTranscriptGaps(rows, live, streaming)
}
