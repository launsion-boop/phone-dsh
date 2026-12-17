// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.bot.state.BotFailedTurn
import com.phonedsh.ui.bot.state.BotFailedTurns
import com.phonedsh.ui.components.DsSize
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.components.PdshButtonSize
import com.phonedsh.ui.components.PdshButtonVariant
import com.phonedsh.ui.components.height
import com.phonedsh.ui.components.PdshDs
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

/**
 * The row is as tall as its content (the transcript rhythm owns the whitespace).
 * The 48dp touch target comes from Compose's minimum touch-target expansion on the
 * clickable / button nodes, not from layout height.
 *
 * The failed-turn line under the user's message (`bot-chat.md` 「失败回合行」):
 * danger icon, 「回复失败」, 「 · 原因」 (one line, tap to expand) and, on the latest
 * failure only, Retry (+ Settings for the 401 hint). [onRetry] receives the
 * original user text and must go through the composer's normal send path.
 */
@Composable
internal fun BotTurnFailedRow(
    turn: BotFailedTurn,
    onRetry: (String) -> Unit,
    onSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = PdshDs.colors
    val type = PdshDs.type
    var expanded by remember(turn.rowID) { mutableStateOf(false) }
    val title = pdshText("回复失败", "Reply failed")
    val reason = remember(turn.reason) { turn.reason }
    val localizedReason = if (reason.isEmpty()) "" else {
        pdshLocalize("${BotFailedTurns.PREFIX}：$reason")
            .removePrefix(BotFailedTurns.PREFIX).removePrefix("Turn failed").removePrefix("：").removePrefix(":").trim()
    }
    val announce = if (localizedReason.isEmpty()) title else "$title, $localizedReason"
    val retriedLabel = pdshText("已重试", "Retried")
    val hasButtons = !turn.retried && turn.retryText != null
    // PdshButton's tappable box is 48dp around a 38dp pill. The extra 10dp is not
    // whitespace of this row: the row lays out at the pill height and the button's
    // box overflows it equally above and below (hit area kept, nothing painted there).
    val overflow = (DsSize.touchTarget - PdshButtonSize.Compact.height).coerceAtLeast(DsSpace.s0)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(BotChatTags.TURN_FAILED)
            .then(
                if (hasButtons) {
                    Modifier.layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        val trimmed = (placeable.height - overflow.roundToPx()).coerceAtLeast(0)
                        layout(placeable.width, trimmed) {
                            placeable.place(0, (trimmed - placeable.height) / 2)
                        }
                    }
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DsSpace.s6),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = announce
                }
                .then(
                    if (localizedReason.isNotEmpty()) {
                        Modifier.clickable { expanded = !expanded }
                    } else {
                        Modifier
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DsSpace.s6),
        ) {
            PdshIconView(PdshIcon.WARNING, DsSize.iconSmall, colors.statusDanger, null)
            BasicText(
                text = buildAnnotatedString {
                    pushStyle(SpanStyle(color = colors.textSecondary, fontWeight = FontWeight.Medium))
                    append(if (turn.retried) retriedLabel else title)
                    pop()
                    if (localizedReason.isNotEmpty() && !turn.retried) {
                        pushStyle(SpanStyle(color = colors.textSecondary))
                        append(" · ")
                        append(localizedReason)
                        pop()
                    }
                },
                style = type.secondary.copy(color = colors.textSecondary),
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (!turn.retried && turn.retryText != null) {
            if (turn.apiKeyHint && onSettings != null) {
                PdshButton(
                    title = pdshText("去设置", "Settings"),
                    onClick = onSettings,
                    variant = PdshButtonVariant.Tertiary,
                    size = PdshButtonSize.Compact,
                    modifier = Modifier.testTag(BotChatTags.TURN_FAILED_SETTINGS),
                )
            }
            PdshButton(
                title = pdshText("重试", "Retry"),
                onClick = { onRetry(turn.retryText) },
                variant = PdshButtonVariant.Secondary,
                size = PdshButtonSize.Compact,
                modifier = Modifier.testTag(BotChatTags.TURN_FAILED_RETRY),
            )
        }
    }
}
