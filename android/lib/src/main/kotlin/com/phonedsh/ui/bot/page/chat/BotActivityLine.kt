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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.bot.state.BotActivityCategory
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import kotlin.math.PI
import kotlin.math.sin

/**
 * Matches iOS `BotActivityBubble` (`BotActivityBubble.swift:61-62`): non-problem
 * thinking/replying (or blank) phases render the compact three-dot pulse cue,
 * while concrete tool phases, waiting notices and errors display the sentence.
 */
internal fun botActivityShowsDots(
    category: BotActivityCategory?,
    problem: Boolean,
    text: String,
): Boolean = !problem && (
    text.isEmpty() ||
        category == BotActivityCategory.THINKING ||
        category == BotActivityCategory.REPLYING
    )

/**
 * Fixed-height reserved bottom-leading activity slot above `BotComposer`
 * (mirrors iOS `BotChatPage.activityBubbleBand`, `BotChatPage.swift:335-358`,
 * BUG-AND-717).
 *
 * The band height stays pinned at [BotChatMetrics.ACTIVITY_BUBBLE_HEIGHT_PT]
 * whether idle or active so starting/settling a turn never shifts messages or
 * the composer. Touch events pass straight through.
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
) {
    val reducedMotion = systemReducedMotion(pageActive to quiet to problem)
    val fadeMs = if (reducedMotion || !pageActive) 0 else BotChatMetrics.ACTIVITY_BUBBLE_FADE_MS
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = HomeMetrics.contentInset)
            .padding(top = BotChatMetrics.ACTIVITY_BUBBLE_TOP_PAD_PT.dp)
            .height(BotChatMetrics.ACTIVITY_BUBBLE_HEIGHT_PT.dp)
            .testTag(BotChatTags.ACTIVITY_BAND),
        contentAlignment = Alignment.CenterStart,
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(animationSpec = tween(fadeMs)),
            exit = fadeOut(animationSpec = tween(fadeMs)),
            label = "bot-activity-band-fade",
        ) {
            BotActivityLine(
                text = text,
                quiet = quiet,
                problem = problem,
                pageActive = pageActive,
                category = category,
            )
        }
    }
}

/**
 * The one live-status bubble in the Bot chat, aligned with iOS
 * `BotActivityBubble` (`BotActivityBubble.swift:24-150`, BUG-AND-717):
 * left-aligned rounded surface bubble with hairline border, hugging content up
 * to 94% of the transcript column, rendering 3 bouncing/breathing dots in
 * `THINKING`/`REPLYING` and a single-line shimmering phrase for tool/waiting
 * states.
 *
 * Keeps `testTag = BotChatTags.ACTIVITY_LINE` and `contentDescription = text`
 * so accessibility and existing unit tests observe the same single semantic
 * label. Waiting, problem, inactive and reduced-motion states never create an
 * infinite animation.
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
    val tokens = LocalUiTokens.current
    val silverInk = if (LocalUiDarkTheme.current) Color(0xFFB8BEC7) else Color(0xFF69717C)
    val ink = if (problem) tokens.colors.pageDanger else silverInk
    val reducedMotion = systemReducedMotion(pageActive to quiet to problem)
    val animated = pageActive && !quiet && !problem && !reducedMotion
    val showDots = botActivityShowsDots(category = category, problem = problem, text = text)
    val bubbleShape = RoundedCornerShape(
        topStart = HomeMetrics.bubbleRadius,
        topEnd = HomeMetrics.bubbleRadius,
        bottomEnd = HomeMetrics.bubbleRadius,
        bottomStart = 0.dp,
    )
    val swapMs = if (animated) BotChatMetrics.ACTIVITY_BUBBLE_SWAP_MS else 0
    val bubbleTextStyle = LocalUiType.current.body.copy(
        fontSize = BotChatMetrics.ACTIVITY_BUBBLE_FONT_PT.sp,
        lineHeight = BotChatMetrics.ACTIVITY_BUBBLE_LINE_PT.sp,
        fontWeight = FontWeight.Medium,
        color = ink,
    )

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterStart,
    ) {
        val bubbleMaxWidth = maxWidth * BotChatMetrics.ACTIVITY_BUBBLE_MAX_WIDTH_RATIO
        Box(
            modifier = Modifier
                .widthIn(max = bubbleMaxWidth)
                .height(BotChatMetrics.ACTIVITY_BUBBLE_HEIGHT_PT.dp)
                .clip(bubbleShape)
                .background(tokens.colors.surface, bubbleShape)
                .border(BotChatMetrics.HAIRLINE_PT.dp, tokens.colors.borderList, bubbleShape)
                .then(
                    if (animated) Modifier.animateContentSize(animationSpec = tween(swapMs))
                    else Modifier,
                )
                .clearAndSetSemantics {
                    contentDescription = text
                    testTag = BotChatTags.ACTIVITY_LINE
                }
                .padding(horizontal = BotChatMetrics.ACTIVITY_BUBBLE_PAD_H_PT.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            AnimatedContent(
                targetState = if (showDots) null else text,
                transitionSpec = {
                    if (!animated) {
                        ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)))
                    } else {
                        fadeIn(tween(swapMs)) togetherWith fadeOut(tween(swapMs))
                    }
                },
                label = "bot-activity-bubble-content",
            ) { sentence ->
                if (sentence == null) {
                    BotActivityDots(ink = silverInk, animated = animated)
                } else {
                    var textWidthPx by remember(sentence) { mutableIntStateOf(0) }
                    Box(contentAlignment = Alignment.CenterStart) {
                        BasicText(
                            text = sentence,
                            style = bubbleTextStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { textWidthPx = it.size.width },
                        )
                        if (animated) {
                            ActivitySweep(
                                text = sentence,
                                ink = ink,
                                baseStyle = bubbleTextStyle,
                                textWidthPx = textWidthPx,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Three-dot breathing & gentle vertical bounce cue (`BotActivityBubble.swift:124-150`). */
@Composable
private fun BotActivityDots(
    ink: Color,
    animated: Boolean,
) {
    val phase = if (animated) {
        val transition = rememberInfiniteTransition(label = "bot-activity-dots")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = BotChatMetrics.ACTIVITY_DOT_CYCLE_MS,
                    easing = LinearEasing,
                ),
                repeatMode = RepeatMode.Restart,
            ),
            label = "bot-activity-dots-phase",
        )
        value
    } else {
        0f
    }

    Row(
        modifier = Modifier.height(BotChatMetrics.ACTIVITY_BUBBLE_LINE_PT.dp),
        horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.ACTIVITY_DOT_SPACING_PT.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (index in 0 until 3) {
            val pulse = if (animated) {
                sin((phase - index * 0.65f).toDouble()).toFloat().coerceAtLeast(0f)
            } else {
                0f
            }
            val dotAlpha = if (animated) 0.75f + 0.25f * pulse else 1f
            val dotOffsetY = if (animated) (-pulse * BotChatMetrics.ACTIVITY_DOT_BOUNCE_PT).dp else 0.dp
            Spacer(
                modifier = Modifier
                    .offset(y = dotOffsetY)
                    .size(BotChatMetrics.ACTIVITY_DOT_DIAMETER_PT.dp)
                    .alpha(dotAlpha)
                    .background(ink, CircleShape),
            )
        }
    }
}

@Composable
private fun ActivitySweep(
    text: String,
    ink: Color,
    baseStyle: androidx.compose.ui.text.TextStyle,
    textWidthPx: Int,
) {
    val transition = rememberInfiniteTransition(label = "bot-activity-sweep")
    val x by transition.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(BotChatMetrics.ACTIVITY_SHIMMER_MS),
            RepeatMode.Restart,
        ),
        label = "sweep",
    )
    val distance = textWidthPx.coerceAtLeast(1).toFloat()
    BasicText(
        text = text,
        style = baseStyle.copy(
            brush = Brush.linearGradient(
                0f to Color.Transparent,
                0.4f to ink.copy(alpha = 0f),
                0.5f to Color.White.copy(alpha = 0.65f),
                0.6f to ink.copy(alpha = 0f),
                1f to Color.Transparent,
                start = Offset(x * distance, 0f),
                end = Offset((x + 1f) * distance, 0f),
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
