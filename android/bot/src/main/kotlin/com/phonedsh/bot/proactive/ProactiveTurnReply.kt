// SPDX-License-Identifier: MIT
package com.phonedsh.bot.proactive

/**
 * The turn-reply candidate (`spec/bot/v2/README.md` §3.0 "回合回复候选",
 * PC-20261215-bot-reply-notifications). A completed Bot turn whose reply the
 * user is not viewing becomes a `task-done` candidate; the admission chain is
 * the unchanged [ProactiveEngine]. The visibility gate and the choice of the
 * last visible `assistant/message` belong to the host, not to this builder.
 */
public object ProactiveTurnReply {
    private val whitespace = Regex("[\\s\\p{Z}]+")

    /** Title prefix shared with the default `task-done` copy. */
    public const val TITLE_PREFIX: String = "XiaoZhi Bot · "

    /**
     * @param turn `turn/end.data.turn`, or the `turn/end` seq when absent.
     * @param rowSeq seq of the chosen `assistant/message` (the row id seq).
     * @return null when [text] has no visible content.
     */
    public fun candidate(
        botId: String,
        botName: String?,
        sessionId: String,
        turn: Long,
        text: String,
        rowSeq: Long,
        createdAt: Long,
    ): ProactiveCandidate? {
        val body = text.replace(whitespace, " ").trim()
        if (body.isEmpty()) return null
        val name = botName?.trim().orEmpty()
        val key = "task-done:reply:$sessionId:$turn"
        return ProactiveCandidate(
            kind = ProactiveKind.TASK_DONE,
            botId = botId,
            createdAt = createdAt,
            id = key,
            dedupeKey = key,
            trigger = "turn.end",
            title = if (name.isEmpty()) null else TITLE_PREFIX + name,
            body = body,
            taskId = "reply:$sessionId:$turn",
            status = "completed",
            rowId = "e-$sessionId-$rowSeq",
        )
    }
}
