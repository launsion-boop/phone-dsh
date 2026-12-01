// Shared full-height chat scaffold with 5-stop chrome edge fades & unified IME insets (BUG-AND-704).
// SPDX-License-Identifier: MIT
//
// Aligns Android's `BotChatPage` and `ChatPage` with iOS `HomeChromeEdgeFade`
// (`HomeSpec.swift:174-212`, BUG-IOS-208/209):
//  - Transcript fills the full root height behind floating top & bottom chrome.
//  - Top & bottom non-blocking 5-stop `tokens.colors.page` gradients soften
//    scrolled bubbles instead of hard horizontal clipping.
//  - Bottom chrome uses `WindowInsets.ime.union(WindowInsets.navigationBars)`
//    so keyboard show/hide never stacks navBar + IME or double-jumps when
//    `HostShell` toggles `HomeTabBar`.
//  - Top chrome stays pinned at `Alignment.TopCenter` (`statusBarsPadding()`
//    inside the header) and is never pushed off-screen by the keyboard.
package com.phonedsh.ui.surface

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.theme.LocalUiTokens

/** Which vertical edge a [PdshChromeEdgeFade] softens. */
public enum class PdshChromeFadeEdge {
    TOP,
    BOTTOM,
}

/** Shared feather distances for top and bottom chrome fades (BUG-AND-704 / BUG-AND-724). */
public object PdshChatScaffoldMetrics {
    public val TOP_FADE_EXTENSION: Dp = 28.dp
    public val BOTTOM_FADE_EXTENSION: Dp = 24.dp
}

/** Stable test tags for [PdshChatScaffold] chrome & fade layers. */
public object PdshChatScaffoldTags {
    public const val TOP_FADE: String = "pdsh.chat.fade.top"
    public const val BOTTOM_FADE: String = "pdsh.chat.fade.bottom"
    public const val TOP_CHROME: String = "pdsh.chat.chrome.top"
    public const val BOTTOM_CHROME: String = "pdsh.chat.chrome.bottom"
}

/**
 * Pure 5-stop colour stops for [PdshChromeEdgeFade] in vertical top-to-bottom order
 * (BUG-AND-704 / BUG-AND-724).
 *
 * Keeps near-opaque backing behind the status bar, header title (`0.00..0.62`) and
 * bottom composer/tab-bar seam (`0.50..1.00`) so scrolled text never collides with
 * chrome labels or peeks through gaps, while smoothly feathering over the extension
 * zones into the transcript.
 */
public fun pdshChromeEdgeFadeStops(
    pageColor: Color,
    edge: PdshChromeFadeEdge,
): Array<Pair<Float, Color>> = when (edge) {
    PdshChromeFadeEdge.TOP -> arrayOf(
        0.00f to pageColor.copy(alpha = 1.00f),
        0.62f to pageColor.copy(alpha = 0.98f),
        0.78f to pageColor.copy(alpha = 0.86f),
        0.90f to pageColor.copy(alpha = 0.42f),
        1.00f to pageColor.copy(alpha = 0.00f),
    )

    PdshChromeFadeEdge.BOTTOM -> arrayOf(
        0.00f to pageColor.copy(alpha = 0.00f),
        0.14f to pageColor.copy(alpha = 0.38f),
        0.30f to pageColor.copy(alpha = 0.84f),
        0.50f to pageColor.copy(alpha = 0.98f),
        1.00f to pageColor.copy(alpha = 1.00f),
    )
}

/**
 * Non-interactive 5-stop vertical fade over [LocalUiTokens.current.colors.page].
 *
 * Touch events pass straight through to the full-height transcript behind it.
 */
@Composable
public fun PdshChromeEdgeFade(
    edge: PdshChromeFadeEdge,
    modifier: Modifier = Modifier,
    pageColor: Color = LocalUiTokens.current.colors.page,
) {
    val stops = remember(pageColor, edge) { pdshChromeEdgeFadeStops(pageColor, edge) }
    Spacer(
        modifier = modifier.background(Brush.verticalGradient(colorStops = stops)),
    )
}

private enum class ChatScaffoldSlot {
    TopChrome,
    BottomChrome,
    TopFade,
    BottomFade,
    Content,
}

/**
 * Unified full-height chat scaffold for `BotChatPage` and `ChatPage`.
 *
 * Uses [SubcomposeLayout] to measure [topChrome] and [bottomChrome] (including
 * live IME/navigation-bar insets) and deliver their exact heights as
 * `chromePadding` to [content] and the 5-stop [PdshChromeEdgeFade] layers in
 * the **same frame**, preventing any 1-frame transcript or fade jump when the
 * keyboard opens/dismisses or `HostShell` hands off `HomeTabBar` (BUG-AND-716).
 */
@Composable
public fun PdshChatScaffold(
    modifier: Modifier = Modifier,
    pageColor: Color = LocalUiTokens.current.colors.page,
    topFadeExtension: Dp = PdshChatScaffoldMetrics.TOP_FADE_EXTENSION,
    bottomFadeExtension: Dp = PdshChatScaffoldMetrics.BOTTOM_FADE_EXTENSION,
    topChrome: @Composable ColumnScope.() -> Unit,
    bottomChrome: @Composable BoxScope.() -> Unit,
    content: @Composable BoxScope.(chromePadding: PaddingValues) -> Unit,
) {
    val surfaceModifier = if (pageColor.isSpecified) Modifier.background(pageColor) else Modifier

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(surfaceModifier),
    ) {
        SubcomposeLayout(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        ) { constraints ->
            val layoutWidth = constraints.maxWidth
            val layoutHeight = constraints.maxHeight
            val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)

            val topChromePlaceables = subcompose(ChatScaffoldSlot.TopChrome) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(PdshChatScaffoldTags.TOP_CHROME),
                    content = topChrome,
                )
            }.map { it.measure(looseConstraints) }
            val topChromeHeightPx = topChromePlaceables.maxOfOrNull { it.height } ?: 0

            val bottomChromePlaceables = subcompose(ChatScaffoldSlot.BottomChrome) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                        .testTag(PdshChatScaffoldTags.BOTTOM_CHROME),
                    content = bottomChrome,
                )
            }.map { it.measure(looseConstraints) }
            val bottomChromeHeightPx = bottomChromePlaceables.maxOfOrNull { it.height } ?: 0

            val topChromeHeight = topChromeHeightPx.toDp()
            val bottomChromeHeight = bottomChromeHeightPx.toDp()
            val chromePadding = PaddingValues(top = topChromeHeight, bottom = bottomChromeHeight)

            val topFadePlaceables = if (pageColor.isSpecified) {
                subcompose(ChatScaffoldSlot.TopFade) {
                    PdshChromeEdgeFade(
                        edge = PdshChromeFadeEdge.TOP,
                        pageColor = pageColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(topChromeHeight + topFadeExtension)
                            .testTag(PdshChatScaffoldTags.TOP_FADE),
                    )
                }.map { it.measure(looseConstraints) }
            } else {
                emptyList()
            }

            val bottomFadePlaceables = if (pageColor.isSpecified) {
                subcompose(ChatScaffoldSlot.BottomFade) {
                    PdshChromeEdgeFade(
                        edge = PdshChromeFadeEdge.BOTTOM,
                        pageColor = pageColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(bottomChromeHeight + bottomFadeExtension)
                            .testTag(PdshChatScaffoldTags.BOTTOM_FADE),
                    )
                }.map { it.measure(looseConstraints) }
            } else {
                emptyList()
            }

            val contentPlaceables = subcompose(ChatScaffoldSlot.Content) {
                Box(modifier = Modifier.fillMaxSize()) {
                    content(chromePadding)
                }
            }.map { it.measure(constraints) }

            layout(layoutWidth, layoutHeight) {
                contentPlaceables.forEach { it.placeRelative(0, 0) }
                topFadePlaceables.forEach { it.placeRelative(0, 0) }
                topChromePlaceables.forEach { it.placeRelative(0, 0) }
                bottomFadePlaceables.forEach {
                    it.placeRelative(0, (layoutHeight - it.height).coerceAtLeast(0))
                }
                bottomChromePlaceables.forEach {
                    it.placeRelative(0, (layoutHeight - it.height).coerceAtLeast(0))
                }
            }
        }
    }
}
