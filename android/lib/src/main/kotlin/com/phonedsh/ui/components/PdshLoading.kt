// PdshLoading: skeleton rows, inline progress, full-page loading.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.animation.core.LinearEasing
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.i18n.pdshText
import kotlinx.coroutines.delay

public enum class PdshLoadingVariant { Skeleton, Inline, Page }

/** Defaults for [PdshLoading]. */
public object PdshLoadingDefaults {
    /** Data that arrives within 300 ms never shows a loading state. */
    public const val REVEAL_DELAY_MS: Long = 300L
}

/**
 * Loading feedback.
 *
 * Spec:
 * - `Skeleton`: [rows] placeholder list rows. Each has the final row's size: min
 *   height `listRowMin` (`listRowCompactMin` when [compact]) with the same
 *   padding, a title bar the height of `type.listItem` and (when
 *   [withSubtitle]) a subtitle bar the height of `type.caption`, so content
 *   replacing it does not move. Bars are `surface.muted`.
 * - `Inline`: the in-place spinner (`DsSpinner`) with an optional [label].
 * - `Page`: spinner + label centred in the available area.
 * - Motion: skeletons pulse opacity only (drawn in the graphics layer, no
 *   layout change); with reduced motion they are static, and the spinner
 *   becomes a static ellipsis.
 * - [revealDelayMs]: nothing is drawn for that long (use
 *   [PdshLoadingDefaults.REVEAL_DELAY_MS] for first loads, P6).
 * - Accessibility: one polite live-region node whose description is [label]
 *   or the default "Loading"; skeleton bars are hidden from accessibility.
 */
@Composable
public fun PdshLoading(
    modifier: Modifier = Modifier,
    variant: PdshLoadingVariant = PdshLoadingVariant.Skeleton,
    rows: Int = 3,
    compact: Boolean = false,
    withSubtitle: Boolean = true,
    label: String? = null,
    revealDelayMs: Long = 0L,
) {
    var visible by remember(revealDelayMs) { mutableStateOf(revealDelayMs <= 0L) }
    if (!visible) {
        LaunchedEffect(revealDelayMs) {
            delay(revealDelayMs)
            visible = true
        }
        return
    }
    val spoken = label?.let { pdshLocalize(it) } ?: pdshText("正在加载", "Loading")
    val live = Modifier.semantics(mergeDescendants = true) {
        contentDescription = spoken
        liveRegion = LiveRegionMode.Polite
    }
    when (variant) {
        PdshLoadingVariant.Skeleton -> SkeletonRows(modifier.then(live), rows, compact, withSubtitle)
        PdshLoadingVariant.Inline -> Row(
            modifier = modifier.then(live).heightIn(min = DsSize.touchTarget).testTag(PdshDsTags.LOADING_INLINE),
            horizontalArrangement = Arrangement.spacedBy(DsSpace.gapIconText),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DsSpinner(tint = PdshDs.colors.textSecondary, tag = PdshDsTags.LOADING_INLINE + ".spinner")
            if (label != null) {
                BasicText(pdshLocalize(label), style = PdshDs.type.secondary.copy(color = PdshDs.colors.textSecondary), modifier = Modifier.testTag(PdshDsTags.LOADING_LABEL))
            }
        }
        PdshLoadingVariant.Page -> Box(
            modifier = modifier.then(live).fillMaxSize().testTag(PdshDsTags.LOADING_PAGE),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DsSpace.gapRelated)) {
                DsSpinner(tint = PdshDs.colors.textSecondary, tag = PdshDsTags.LOADING_PAGE + ".spinner")
                if (label != null) {
                    BasicText(pdshLocalize(label), style = PdshDs.type.secondary.copy(color = PdshDs.colors.textSecondary), modifier = Modifier.testTag(PdshDsTags.LOADING_LABEL))
                }
            }
        }
    }
}

@Composable
private fun SkeletonRows(modifier: Modifier, rows: Int, compact: Boolean, withSubtitle: Boolean) {
    val reduced = rememberDsReducedMotion()
    val pulse = if (reduced) {
        null
    } else {
        rememberInfiniteTransition(label = "pdsh-skeleton").animateFloat(
            initialValue = 1f,
            targetValue = DsOpacity.disabled * 2f,
            animationSpec = infiniteRepeatable(tween(DsMotion.standard.durationMs * 4, easing = LinearEasing), RepeatMode.Reverse),
            label = "pdsh-skeleton-alpha",
        )
    }
    val type = PdshDs.type
    Column(modifier = modifier.fillMaxWidth().graphicsLayer { alpha = pulse?.value ?: 1f }) {
        repeat(rows) {
            Row(
                modifier = Modifier
                    .testTag(PdshDsTags.LOADING_ROW)
                    .fillMaxWidth()
                    .heightIn(min = if (compact) DsSize.listRowCompactMin else DsSize.listRowMin)
                    .padding(horizontal = DsSpace.s16, vertical = DsSpace.s6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
              Box(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(DsSpace.s0)) {
                    SkeletonBar(0.55f, type.listItem, DsSpace.s4)
                    if (withSubtitle) {
                        SkeletonBar(0.35f, type.caption, DsSpace.s2)
                    }
                }
              }
            }
        }
    }
}

/**
 * A placeholder bar whose box is measured from an invisible line of [style], so
 * the skeleton row is exactly as tall as the text row that replaces it.
 */
@Composable
private fun SkeletonBar(fraction: Float, style: androidx.compose.ui.text.TextStyle, trim: Dp) {
    Box(Modifier.fillMaxWidth(fraction)) {
        Box(
            Modifier
                .matchParentSize()
                .padding(vertical = trim)
                .clip(RoundedCornerShape(DsRadius.chip))
                .background(PdshDs.colors.surfaceMuted),
        )
        BasicText("\u00A0", style = style.copy(color = androidx.compose.ui.graphics.Color.Transparent))
    }
}

/**
 * A determinate progress bar: a [DsSpace.s4] track (`surface.muted`) with a
 * [color] fill, [percent] 0..100 (clamped), announced as a progress range.
 * It is the ds home for `BotCardProgressBar`'s bar; the trailing percent text
 * stays the caller's.
 */
@Composable
public fun PdshProgressBar(
    percent: Int,
    modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = PdshDs.colors.textPrimary,
) {
    val clamped = percent.coerceIn(0, 100)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DsSpace.s4)
            .clip(CircleShape)
            .background(PdshDs.colors.surfaceMuted)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(clamped.toFloat(), 0f..100f) },
    ) {
        Box(
            Modifier
                .fillMaxWidth(clamped / 100f)
                .height(DsSpace.s4)
                .background(color)
                .testTag(PdshDsTags.PROGRESS_FILL),
        )
    }
}
