// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

// PC-20261215-bot-message-actions (spec/ui/v1/pages/bot-chat.md): the long-press
// menu with Share / Regenerate, and the 「回到最新」 jump button.
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.ui.bot.state.BotUIRendering
import com.phonedsh.ui.components.DsSize
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshDs
import com.phonedsh.ui.components.PdshIconButton
import com.phonedsh.ui.components.PdshIconButtonVariant
import com.phonedsh.ui.components.PdshMenuAnchor
import com.phonedsh.ui.components.PdshMenuItem
import com.phonedsh.ui.components.rememberDsReducedMotion
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.menu.ContextMenuModel
import com.phonedsh.ui.menu.ContextMenuRowState
import kotlinx.coroutines.launch

/** `ACTION_SEND` chooser carrying the message's plain text (no extra share target). */
internal fun botShareChooser(text: String, title: String): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        },
        title,
    )

internal fun shareBotText(context: Context, text: String, title: String) {
    val chooser = botShareChooser(text, title)
    if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(chooser)
    } catch (_: ActivityNotFoundException) {
        // No share target installed: nothing to show, the menu already closed.
    }
}

/**
 * Long-press menu of one message row. Copy and View source come from the frozen
 * `botMessageRow` catalog; Share and (latest answer only) Regenerate are added
 * here. Rendered by the shared `PdshMenu`.
 *
 * @param onRegenerate non-null only on the latest Agent answer with no turn running.
 */
@Composable
internal fun BotMessageContextMenu(
    row: BotRow,
    onViewSource: (BotRow) -> Unit,
    onRegenerate: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val english = pdshIsEnglish()
    val shareLabel = pdshLocalize(BotChatCopy.MESSAGE_SHARE)
    val catalog = ContextMenuModel.items("botMessageRow", ContextMenuRowState.unconditional)
    val items = buildList {
        catalog.forEachIndexed { index, item ->
            add(
                PdshMenuItem(
                    label = pdshLocalize(item.label),
                    onClick = {
                        when (item.label) {
                            "复制" -> clipboard.setText(AnnotatedString(BotUIRendering.copyText(row)))
                            "查看来源" -> onViewSource(row)
                        }
                    },
                    dividerBefore = item.dividerBefore,
                ),
            )
            if (index == 0) {
                add(PdshMenuItem(label = shareLabel, onClick = {
                    shareBotText(context, BotUIRendering.copyText(row), shareLabel)
                }))
                if (onRegenerate != null) {
                    add(
                        PdshMenuItem(
                            label = if (english) BotChatCopy.MESSAGE_REGENERATE_EN else BotChatCopy.MESSAGE_REGENERATE,
                            onClick = onRegenerate,
                        ),
                    )
                }
            }
        }
    }
    PdshMenuAnchor(
        items = items,
        modifier = Modifier.testTag(BotChatTags.row(row.id)),
        content = content,
    )
}

/**
 * True when the transcript sits more than about one viewport above its end:
 * the unseen height (rest of the last visible item plus the remaining items at
 * the visible average) exceeds the viewport.
 */
private fun LazyListState.awayFromBottom(): Boolean {
    val info = layoutInfo
    val total = info.totalItemsCount
    val visible = info.visibleItemsInfo
    val last = visible.lastOrNull() ?: return false
    if (total == 0) return false
    val viewport = info.viewportEndOffset - info.viewportStartOffset
    if (viewport <= 0) return false
    val hiddenInLast = (last.offset + last.size - info.viewportEndOffset).coerceAtLeast(0)
    val average = visible.sumOf { it.size } / visible.size
    return hiddenInLast + (total - 1 - last.index) * average > viewport
}

/**
 * Scrolls to the very bottom. `scrollToItem(last)` alone aligns the *top* of
 * the last row with the viewport top, which stops a long answer (taller than
 * the screen) short of its end; the rest of that row is scrolled after.
 */
internal suspend fun LazyListState.scrollToTrueEnd(animate: Boolean) {
    val end = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
    if (animate) animateScrollToItem(end) else scrollToItem(end)
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return
    val rest = (last.offset + last.size - info.viewportEndOffset).toFloat()
    if (rest > 0f) if (animate) animateScrollBy(rest) else scrollBy(rest)
}

/**
 * 「回到最新」 (`bot.scroll.latest`): a circular filled icon button at the
 * trailing edge above the composer, shown only while scrolled away from the
 * bottom. A dot marks rows that arrived while it was shown.
 *
 * Scroll offsets are read here, in a derived state, so the page itself does not
 * recompose on every scroll tick.
 */
@Composable
internal fun BotJumpToLatest(
    state: LazyListState,
    rowCount: Int,
    modifier: Modifier = Modifier,
) {
    val away by remember(state) { derivedStateOf { state.awayFromBottom() } }
    var baseline by remember { mutableIntStateOf(rowCount) }
    LaunchedEffect(away, rowCount) { if (!away) baseline = rowCount }
    // Both are taken before the early return: the button hides itself once the
    // list is within a viewport of the end, and a scope created below the return
    // would be cancelled then, abandoning the scroll it launched.
    val reduced = rememberDsReducedMotion()
    val scope = rememberCoroutineScope()
    if (!away) return
    val label = if (pdshIsEnglish()) BotChatCopy.SCROLL_LATEST_EN else BotChatCopy.SCROLL_LATEST
    Box(modifier) {
        PdshIconButton(
            icon = PdshIcon.ARROW_DOWN,
            contentDescription = label,
            onClick = {
                scope.launch { state.scrollToTrueEnd(animate = !reduced) }
            },
            variant = PdshIconButtonVariant.Filled,
            modifier = Modifier.testTag(BotChatTags.SCROLL_LATEST),
        )
        if (rowCount > baseline) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(DsSpace.s8)
                    .size(DsSize.statusDot)
                    .background(PdshDs.colors.fillPrimary, CircleShape)
                    .testTag(BotChatTags.SCROLL_LATEST_DOT)
                    .clearAndSetSemantics {},
            )
        }
    }
}
