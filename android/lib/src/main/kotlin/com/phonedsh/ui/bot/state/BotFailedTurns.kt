// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotRowBodyType

/**
 * One failed-turn row (`spec/ui/v1/pages/bot-chat.md` 「失败回合行」,
 * PC-20261215-bot-failed-turn-inline-retry).
 *
 * @property reason the notice text after 「回合失败」, in the projector's Chinese;
 *   localised by the page. Blank when the turn failed without a message.
 * @property retryText the originating user message, only when Retry is offered.
 * @property retried a newer user message already re-sent this turn's text.
 */
public data class BotFailedTurn(
    public val rowID: String,
    public val reason: String,
    public val retryText: String?,
    public val retried: Boolean,
    public val apiKeyHint: Boolean,
)

/**
 * The latest Agent answer and the user message that produced it
 * (PC-20261215-bot-message-actions: 「重新生成」).
 *
 * @property userText the preceding user message, resent verbatim as a normal chat message.
 */
public data class BotRegeneration(
    public val answerRowID: String,
    public val userText: String,
)

public object BotFailedTurns {
    public const val PREFIX: String = "回合失败"
    public const val API_KEY_HINT: String = "API Key 无效或已被覆盖"

    /** The error notice the projector writes on a failed `turn/end`; denials never match. */
    public fun isFailure(row: BotRow): Boolean {
        if (row.body.type != BotRowBodyType.NOTICE) return false
        val tone = JsonSupport.string(row.body["tone"]) ?: "error"
        if (tone != "error") return false
        return (JsonSupport.string(row.body["text"]) ?: "").trim().startsWith(PREFIX)
    }

    public fun reason(row: BotRow): String =
        (JsonSupport.string(row.body["text"]) ?: "").trim()
            .removePrefix(PREFIX).removePrefix("：").removePrefix(":").trim()

    /**
     * Resolves every failure row in [rows] (display order). The turn's user text
     * is the nearest preceding user text row; it is withheld (no Retry) when that
     * message carries attachments, is blank, or another failure sits between.
     * Retry is offered only on the last failure while no user message follows it.
     */
    public fun derive(rows: List<BotRow>): Map<String, BotFailedTurn> {
        val out = LinkedHashMap<String, BotFailedTurn>()
        val lastFailure = rows.indexOfLast { isFailure(it) }
        var lastUserIndex = -1
        for ((index, row) in rows.withIndex()) {
            if (isUserText(row)) {
                lastUserIndex = index
                continue
            }
            if (!isFailure(row)) continue
            val user = if (lastUserIndex >= 0 &&
                rows.subList(lastUserIndex + 1, index).none { isFailure(it) }
            ) rows[lastUserIndex] else null
            val text = user?.let { userText(it) }
            val next = rows.drop(index + 1).firstOrNull { isUserText(it) }
            val nextText = next?.let { JsonSupport.string(it.body["text"])?.trim() }
            val reason = reason(row)
            out[row.id] = BotFailedTurn(
                rowID = row.id,
                reason = reason,
                retryText = if (index == lastFailure && next == null) text else null,
                retried = text != null && nextText == text,
                apiKeyHint = reason.contains(API_KEY_HINT),
            )
        }
        return out
    }

    /**
     * Resolves 「重新生成」 for [rows] (display order): the last non-blank Agent
     * text answer, only while no user message or failure follows it. Its user
     * text is resolved exactly like the failed-turn retry text (nearest preceding
     * user text row, none when it has attachments, is blank, or a failure sits
     * between). Null hides the action.
     */
    public fun regeneration(rows: List<BotRow>): BotRegeneration? {
        val answerIndex = rows.indexOfLast {
            it.role == "assistant" && it.body.type == BotRowBodyType.TEXT &&
                !JsonSupport.string(it.body["text"]).isNullOrBlank()
        }
        if (answerIndex < 0) return null
        val after = rows.subList(answerIndex + 1, rows.size)
        if (after.any { isUserText(it) || isFailure(it) }) return null
        val userIndex = rows.subList(0, answerIndex).indexOfLast { isUserText(it) }
        if (userIndex < 0) return null
        if (rows.subList(userIndex + 1, answerIndex).any { isFailure(it) }) return null
        val text = userText(rows[userIndex]) ?: return null
        return BotRegeneration(rows[answerIndex].id, text)
    }

    private fun isUserText(row: BotRow): Boolean =
        row.role == "user" && row.body.type == BotRowBodyType.TEXT

    private fun userText(row: BotRow): String? {
        val attachments = row.body["attachments"]
        if (BotUIAttachmentParser.parseList(attachments).isNotEmpty()) return null
        return JsonSupport.string(row.body["text"])?.trim()?.takeIf { it.isNotEmpty() }
    }
}
