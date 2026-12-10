// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.bot.state.BotActivity
import com.phonedsh.ui.bot.state.BotActivityCategory
import com.phonedsh.ui.bot.state.BotActivityPacer
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import kotlinx.coroutines.delay

private val suppressedBubblePlaceholders: Set<String> = setOf(
    "等待响应",
    "等待响应…",
    "等待响应...",
    "等待模型响应",
    "等待模型响应…",
    "等待模型响应...",
    "思考中",
    "思考中…",
    "思考中...",
    "正在思考",
    "正在思考…",
    "正在思考...",
    "整理思绪",
    "整理思绪…",
    "整理思绪...",
    "准备下一步",
    "准备下一步…",
    "准备下一步...",
    "正在回复",
    "正在回复…",
    "正在回复...",
    "组织语言",
    "组织语言…",
    "组织语言...",
    "写回复中",
    "写回复中…",
    "写回复中...",
    "正在输入",
    "正在输入…",
    "正在输入...",
    "Thinking",
    "Thinking…",
    "Thinking...",
    "Replying",
    "Replying…",
    "Replying...",
    "Typing",
    "Typing…",
    "Typing...",
)

/**
 * Filters out generic thinking/replying placeholders (`"等待响应"`, `"思考中"`,
 * `"正在回复…"`, `"正在输入…"`, etc.) so nothing renders above the composer when no
 * concrete task phrase, approval (`"等你确认"`), or problem notice is present.
 */
internal fun botActivityDisplayText(
    text: String,
    category: BotActivityCategory?,
    problem: Boolean,
): String {
    val trimmed = text.trim()
    if (problem || trimmed.isEmpty()) return trimmed
    val (body, _) = splitActivityDurationSuffix(trimmed)
    val cleanBody = body.trim()
    if (cleanBody in suppressedBubblePlaceholders) return ""
    if (category == BotActivityCategory.THINKING || category == BotActivityCategory.REPLYING) {
        val stripped = cleanBody.trimEnd('.', '…')
        if (stripped in suppressedBubblePlaceholders) return ""
    }
    return trimmed
}

/**
 * Scales the reserved activity band height with `fontScale` matching iOS
 * `BotActivityBubble.bandHeight(forLineHeight:)` (`max(38, scaledLineBox + 16)`).
 */
internal fun botActivityBandHeightDp(fontScale: Float): Float =
    maxOf(
        BotChatMetrics.ACTIVITY_BUBBLE_HEIGHT_PT,
        BotChatMetrics.ACTIVITY_BUBBLE_LINE_PT * fontScale.coerceAtLeast(1f) + 16f,
    )

/**
 * Seamless comet sweep start offset `(-1.5 + 2.0 * u) * width` for `u in [0, 1]`.
 * With a `2 * width` gradient band whose active stops lie inside `[0.25, 0.75]`,
 * both `u = 0` (`[-1.0 * width, 0]`) and `u = 1` (`[+1.0 * width, +2.0 * width]`)
 * place the active comet strictly outside `[0, width]` so wrap has zero jump.
 */
internal fun botActivitySweepStartX(u: Float, widthPx: Float): Float =
    (-1.5f + 2.0f * u) * widthPx

/** Split a trailing ` · N 分钟` suffix so the timer stays static and never truncates. */
internal fun splitActivityDurationSuffix(text: String): Pair<String, String?> {
    val sepIdx = text.lastIndexOf(" · ")
    if (sepIdx < 0) return text to null
    val tail = text.substring(sepIdx)
    val afterDot = text.substring(sepIdx + 3)
    if (!afterDot.endsWith(" 分钟")) return text to null
    val digits = afterDot.removeSuffix(" 分钟")
    if (digits.isEmpty() || !digits.all { it.isDigit() }) return text to null
    return text.substring(0, sepIdx) to tail
}

/**
 * Fixed-height reserved bottom-leading activity slot above `BotComposer`
 * (mirrors iOS `BotChatPage.activityBubbleBand`).
 *
 * The band height stays pinned at [botActivityBandHeightDp] for the current
 * `fontScale` whether idle, suppressed, or active so starting/settling a turn
 * never shifts messages or the composer. Generic thinking/replying placeholders
 * resolve to `""` and render nothing inside the band.
 */
@Composable
internal fun BotActivityBubbleBand(
    visible: Boolean,
    text: String,
    category: BotActivityCategory?,
    quiet: Boolean,
    problem: Boolean,
    pageActive: Boolean,
    modifier: Modifier = Modifier,
    activity: BotActivity? = null,
    turnActive: Boolean = visible && !quiet && !problem,
) {
    val reducedMotion = systemReducedMotion(pageActive to quiet to problem)
    val fadeMs = if (reducedMotion || !pageActive) 0 else BotChatMetrics.ACTIVITY_BUBBLE_FADE_MS
    val bandHeight = botActivityBandHeightDp(LocalDensity.current.fontScale).dp

    // Grok-Bot-parity pacing (`BotActivityPacer`): 800ms dwell, 800ms gap hold,
    // 2.5s thinking / 5s generic quiet window, 220ms exit freeze, 60s timer.
    // Without a pacer this band showed the raw reducer step, so a concrete tool
    // phrase was replaced mid-step by rotation and dropped to blank during the
    // gap between two tools.
    val pacer = remember { BotActivityPacer() }
    var tickVersion by remember { mutableIntStateOf(0) }
    val effectiveActivity = if (visible) activity else null

    // Re-drive the pacer synchronously ONLY when upstream inputs change; timer
    // ticks call `tick` below so a periodic recomposition cannot reset dwell.
    remember(effectiveActivity, turnActive, quiet, problem) {
        pacer.receive(
            rawNext = effectiveActivity,
            turnActive = turnActive,
            urgent = quiet || problem,
            problem = problem,
            now = System.currentTimeMillis(),
        )
        Unit
    }
    // Subscribe this composition to the earliest wake deadline the pacer holds.
    val observedTick = tickVersion
    val nextDeadline = pacer.nextDeadline
    LaunchedEffect(pageActive, nextDeadline, observedTick) {
        if (!pageActive || nextDeadline == null) return@LaunchedEffect
        val waitMs = (nextDeadline - System.currentTimeMillis()).coerceAtLeast(1L)
        delay(waitMs)
        pacer.tick(System.currentTimeMillis())
        tickVersion += 1
    }

    val rawDisplay = if (activity != null || pacer.isExiting) {
        pdshLocalize(pacer.displayText)
    } else {
        botActivityDisplayText(text = text, category = category, problem = problem)
    }
    val showBubble = if (activity != null || pacer.isExiting) {
        pacer.isVisible && (problem || rawDisplay.isNotEmpty())
    } else {
        visible && (rawDisplay.isNotEmpty() || problem)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = HomeMetrics.contentInset)
            .padding(top = BotChatMetrics.ACTIVITY_BUBBLE_TOP_PAD_PT.dp)
            .height(bandHeight)
            .testTag(BotChatTags.ACTIVITY_BAND),
        contentAlignment = Alignment.CenterStart,
    ) {
        AnimatedVisibility(
            visible = showBubble,
            enter = fadeIn(animationSpec = tween(fadeMs)),
            exit = fadeOut(animationSpec = tween(fadeMs)),
            label = "bot-activity-band-fade",
        ) {
            BotActivityLine(
                text = rawDisplay,
                quiet = quiet,
                problem = problem,
                pageActive = pageActive,
                category = pacer.shown?.category ?: category,
            )
        }
    }
}

/**
 * The one live-status bubble in the Bot chat, matching iOS `BotActivityBubble`:
 * - Generic thinking/replying placeholders resolve to `""` and render nothing.
 * - Concrete task phrases, `"等你确认"`, and problem notices render inside the
 *   Bot surface bubble (`tokens.colors.surface` + `0.5.dp` `tokens.colors.borderList`
 *   + `RoundedCornerShape(18.dp, 18.dp, 18.dp, 5.dp)`) with the `2200ms` seamless
 *   asymmetric comet shimmer and static tabular-num ` · N 分钟` duration suffix.
 */
@Composable
internal fun BotActivityLine(
    text: String,
    quiet: Boolean,
    problem: Boolean,
    pageActive: Boolean,
    category: BotActivityCategory? = null,
    modifier: Modifier = Modifier,
) {
    val displayText = botActivityDisplayText(text = text, category = category, problem = problem)
    if (displayText.isEmpty() && !problem) return

    val tokens = LocalUiTokens.current
    val reducedMotion = systemReducedMotion(pageActive to quiet to problem)
    val ambient = pageActive && !quiet && !problem && !reducedMotion
    // WCAG AA (>= 4.5:1) tokens against surface (#FFFFFF light, #1C1C1E dark):
    // textTertiary (#717171 / #9C9CA2) = 4.88:1 / 6.23:1 during ambient shimmer;
    // textSecondary (#555555 / #B8B8BD) = 7.46:1 / 8.61:1 when !ambient ("等你确认" / Reduce Motion).
    val dimInk = tokens.colors.textTertiary
    val baseInk = when {
        problem -> tokens.colors.pageDanger
        !ambient -> tokens.colors.textSecondary
        else -> dimInk
    }
    val highlightInk = tokens.colors.textPrimary
    val timerInk = when {
        problem -> tokens.colors.pageDanger
        !ambient -> tokens.colors.textSecondary
        else -> tokens.colors.textTertiary
    }
    val swapMs = if (ambient) BotChatMetrics.ACTIVITY_BUBBLE_SWAP_MS else 0
    val bandHeight = botActivityBandHeightDp(LocalDensity.current.fontScale).dp
    val bubbleShape = RoundedCornerShape(
        topStart = BotChatMetrics.ACTIVITY_BUBBLE_CORNER_PT.dp,
        topEnd = BotChatMetrics.ACTIVITY_BUBBLE_CORNER_PT.dp,
        bottomEnd = BotChatMetrics.ACTIVITY_BUBBLE_CORNER_PT.dp,
        bottomStart = BotChatMetrics.ACTIVITY_BUBBLE_TAIL_CORNER_PT.dp,
    )
    val bubbleTextStyle = LocalUiType.current.body.copy(
        fontSize = BotChatMetrics.ACTIVITY_BUBBLE_FONT_PT.sp,
        lineHeight = BotChatMetrics.ACTIVITY_BUBBLE_LINE_PT.sp,
        fontWeight = FontWeight.Normal,
        color = baseInk,
    )

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterStart,
    ) {
        val bubbleMaxWidth = maxWidth * BotChatMetrics.ACTIVITY_BUBBLE_MAX_WIDTH_RATIO
        Box(
            modifier = Modifier
                .widthIn(max = bubbleMaxWidth)
                .height(bandHeight)
                .semantics(mergeDescendants = true) {
                    contentDescription = displayText
                    testTag = BotChatTags.ACTIVITY_LINE
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .testTag(BotChatTags.ACTIVITY_BUBBLE)
                    .height(bandHeight)
                    .clip(bubbleShape)
                    .background(tokens.colors.surface, bubbleShape)
                    .border(
                        BotChatMetrics.HAIRLINE_PT.dp,
                        tokens.colors.borderList,
                        bubbleShape,
                    )
                    .then(
                        if (ambient) {
                            Modifier.animateContentSize(animationSpec = tween(swapMs))
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = BotChatMetrics.ACTIVITY_BUBBLE_PAD_H_PT.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                AnimatedContent(
                    targetState = displayText,
                    transitionSpec = {
                        if (!ambient) {
                            ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)))
                        } else {
                            fadeIn(tween(swapMs)) togetherWith fadeOut(tween(swapMs))
                        }
                    },
                    label = "bot-activity-bubble-content",
                ) { sentence ->
                    val (bodyText, durationSuffix) = splitActivityDurationSuffix(sentence)
                    var textWidthPx by remember(bodyText) { mutableIntStateOf(0) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier.weight(1f, fill = false),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            BasicText(
                                text = bodyText,
                                style = bubbleTextStyle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                onTextLayout = { textWidthPx = it.size.width },
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                            if (ambient && bodyText.isNotEmpty()) {
                                ActivitySweep(
                                    text = bodyText,
                                    dimInk = dimInk,
                                    highlightInk = highlightInk,
                                    baseStyle = bubbleTextStyle,
                                    textWidthPx = textWidthPx,
                                )
                            }
                        }
                        if (durationSuffix != null) {
                            BasicText(
                                text = durationSuffix,
                                style = bubbleTextStyle.copy(
                                    color = timerInk,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivitySweep(
    text: String,
    dimInk: Color,
    highlightInk: Color,
    baseStyle: androidx.compose.ui.text.TextStyle,
    textWidthPx: Int,
) {
    val transition = rememberInfiniteTransition(label = "bot-activity-sweep")
    val u by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(BotChatMetrics.ACTIVITY_SHIMMER_MS, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "sweep",
    )
    val distance = textWidthPx.coerceAtLeast(1).toFloat()
    val startX = botActivitySweepStartX(u, distance)
    val bandWidth = distance * 2f
    BasicText(
        text = text,
        style = baseStyle.copy(
            brush = Brush.linearGradient(
                0.00f to dimInk,
                0.25f to dimInk,
                0.60f to highlightInk,
                0.75f to dimInk,
                1.00f to dimInk,
                start = Offset(startX, 0f),
                end = Offset(startX + bandWidth, 0f),
            ),
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clearAndSetSemantics {},
    )
}

@Composable
private fun systemReducedMotion(key: Any?): Boolean {
    val context = LocalContext.current
    return remember(key, context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}
