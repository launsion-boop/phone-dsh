// Three-layer recessed dual-reveal navigation container (BUG-AND-736).
// SPDX-License-Identifier: MIT
//
// Implements the Discord / ChatGPT style 3-tier depth architecture specified in
// `dshbot-nav-prototype.html` (aligned with iOS BUG-IOS-320):
//   - Layer 1 (bottom, recessed `#E4E7EC` / `#0A0B0E`): mutually exclusive left
//     sidebar (BotDrawer / HomeDrawer, 68dp right safe inset) or right Me/Settings
//     panel (SettingsPage, 68dp left safe inset), with ~16% horizontal parallax
//     and dimming veil fading out as the layer reveals.
//   - Layer 2 (top, elevated `#FFFFFF` / `#1B1D22`): main chat surface translating
//     purely horizontally (zero Y shift, zero scale) to leave a 44dp dimmed
//     peeking strip with 24dp peeking-edge corner radius, soft drop shadow, 1dp
//     elevated edge border, subtle grab bar and tap/drag-to-close shield.
package com.phonedsh.ui.nav

import androidx.compose.animation.core.CubicBezierEasing
import com.phonedsh.lib.R
import com.phonedsh.ui.i18n.localizedDescription
import com.phonedsh.ui.i18n.pdshString
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.UiTokens
import com.phonedsh.ui.theme.generated.UiTokenData
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Full-screen modal host owned by [PdshRecessedNavContainer] at zIndex=10f (BUG-AND-747). */
public class PdshModalHost {
    internal var content: (@Composable () -> Unit)? by mutableStateOf(null)
}

/** Provides the enclosing [PdshRecessedNavContainer]'s full-screen modal overlay layer. */
public val LocalPdshModalHost: ProvidableCompositionLocal<PdshModalHost?> =
    compositionLocalOf { null }

/**
 * Mounts [content] into the enclosing [PdshRecessedNavContainer]'s full-screen `zIndex = 10f`
 * layer when [visible] is true, preventing dialogs opened from 288dp/312dp recessed drawers
 * from being clipped or covered by the chat layer / bottom pill. Falls back to in-place
 * rendering when mounted standalone in unit tests.
 */
@Composable
public fun PdshModalOverlaySlot(
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    val host = LocalPdshModalHost.current
    if (host == null) {
        if (visible) content()
        return
    }
    val latestContent by rememberUpdatedState(content)
    DisposableEffect(host, visible) {
        if (visible) {
            host.content = { latestContent() }
        }
        onDispose {
            host.content = null
        }
    }
}

/** Which recessed under-layer is currently revealed behind the elevated chat surface. */
public enum class PdshRevealSide {
    NONE,
    LEFT,
    RIGHT,
}

/** Frozen visual & gesture constants resolved from `HomeMetrics.shell*` and `UiTokens` (P09). */
public object PdshRecessedNavMetrics {
    /** Visible peeking strip of the elevated main chat surface when a side is open. */
    public val PEEK_WIDTH: Dp get() = HomeMetrics.shellPeekWidth

    /** Safe under-layer inset so controls never tuck under the peeking chat edge. */
    public val SAFE_CONTENT_INSET: Dp get() = HomeMetrics.shellUnderSafeInset

    /** Maximum drawer width caps from `HomeSpec.shellSidebarMaxWidth` / `shellSettingsMaxWidth`. */
    public val MAX_LEFT_DRAWER_WIDTH: Dp get() = HomeMetrics.shellSidebarMaxWidth
    public val MAX_RIGHT_DRAWER_WIDTH: Dp get() = HomeMetrics.shellSettingsMaxWidth

    /** Height reserved at the bottom of the left sidebar for the floating mini Bot|DSH pill. */
    public val BOTTOM_BAR_HEIGHT: Dp get() = HomeMetrics.shellFloatingBarScrollInset

    /** Corner radius along the peeking edge of the elevated chat surface at progress = 1. */
    public val CHAT_CORNER_RADIUS: Dp get() = HomeMetrics.shellCornerRadius

    /** Subtle horizontal parallax factor (~16%) for the revealed under-layer. */
    public const val PARALLAX_FRACTION: Float = 0.16f

    /** Open / close motion durations from `tokens.json#interaction.drawer`. */
    public val OPEN_DURATION_MS: Int get() = UiTokenData.drawer.openMotion.durationMs
    public val CLOSE_DURATION_MS: Int get() = UiTokenData.drawer.closeMotion.durationMs

    /** Drag release displacement ratio (`interaction.drawer.closeThreshold`) & velocity lookahead. */
    public val SNAP_FRACTION: Float get() = UiTokenData.drawer.closeThresholdFraction
    public const val VELOCITY_PROJECTION_SEC: Float = 0.14f
    public val DRAG_SLOP: Dp get() = UiTokenData.drawer.dragMinimumDistancePt.dp
    public const val HORIZONTAL_LOCK_RATIO: Float = 1.15f

    /**
     * Band above the IME that belongs to the composer: a horizontal drag that starts
     * there (text-selection handles, cursor drag inside the focused field) must never
     * open the left/right drawer.
     */
    public val COMPOSER_GUARD_BAND: Dp = 180.dp

    /** Width of the gradient edge shadow drawn under the peeking chat strip. */
    public val EDGE_SHADOW_WIDTH: Dp = 14.dp

    private val lightTokens: UiTokens by lazy { UiTokens.resolve(dark = false) }
    private val darkTokens: UiTokens by lazy { UiTokens.resolve(dark = true) }

    /** Three-tier luminance palette resolved strictly from `UiTokens.colors`. */
    public val RECESSED_BG_LIGHT: Color get() = lightTokens.colors.recessedPage
    public val RECESSED_BG_DARK: Color get() = darkTokens.colors.recessedPage
    public val CARD_SURFACE_LIGHT: Color get() = lightTokens.colors.recessedCard
    public val CARD_SURFACE_DARK: Color get() = darkTokens.colors.recessedCard
    public val ELEVATED_CHAT_LIGHT: Color get() = lightTokens.colors.elevatedChat
    public val ELEVATED_CHAT_DARK: Color get() = darkTokens.colors.elevatedChat

    public val CHAT_DIM_LIGHT: Color get() = lightTokens.colors.chatPeekDim
    public val CHAT_DIM_DARK: Color get() = darkTokens.colors.chatPeekDim
    public val UNDER_VEIL_LIGHT: Color get() = lightTokens.colors.underLayerVeil
    public val UNDER_VEIL_DARK: Color get() = darkTokens.colors.underLayerVeil
    public val ELEVATED_EDGE_LIGHT: Color get() = lightTokens.colors.elevatedEdge
    public val ELEVATED_EDGE_DARK: Color get() = darkTokens.colors.elevatedEdge

    public val EASE_OPEN: Easing get() = lightTokens.motion.drawerOpenEasing
    public val EASE_CLOSE: Easing get() = lightTokens.motion.drawerCloseEasing
}

/** Stable test tags for [PdshRecessedNavContainer]. */
public object PdshRecessedNavTags {
    public const val ROOT: String = "pdsh.recessed.root"
    public const val LEFT_UNDER: String = "pdsh.recessed.leftUnder"
    public const val RIGHT_UNDER: String = "pdsh.recessed.rightUnder"
    public const val CHAT_LAYER: String = "pdsh.recessed.chatLayer"
    public const val PEEK_SHIELD: String = "pdsh.recessed.peekShield"
}

/** Pure release-snap rules shared by interactive drag and unit tests. */
public object PdshRecessedSnapRule {
    public fun clampOffset(
        candidatePx: Float,
        maxTravelPx: Float,
        startSide: PdshRevealSide,
    ): Float = when (startSide) {
        PdshRevealSide.NONE -> candidatePx.coerceIn(-maxTravelPx, maxTravelPx)
        PdshRevealSide.LEFT -> candidatePx.coerceIn(0f, maxTravelPx)
        PdshRevealSide.RIGHT -> candidatePx.coerceIn(-maxTravelPx, 0f)
    }

    public fun snapTarget(
        offsetPx: Float,
        velocityPxPerSec: Float,
        maxTravelPx: Float,
        startSide: PdshRevealSide,
    ): PdshRevealSide {
        if (maxTravelPx <= 0f) return PdshRevealSide.NONE
        val projected = offsetPx + velocityPxPerSec * PdshRecessedNavMetrics.VELOCITY_PROJECTION_SEC
        val openThreshold = maxTravelPx * PdshRecessedNavMetrics.SNAP_FRACTION
        val retainThreshold = maxTravelPx * (1f - PdshRecessedNavMetrics.SNAP_FRACTION)
        return when (startSide) {
            PdshRevealSide.LEFT -> if (projected > retainThreshold) PdshRevealSide.LEFT else PdshRevealSide.NONE
            PdshRevealSide.RIGHT -> if (projected < -retainThreshold) PdshRevealSide.RIGHT else PdshRevealSide.NONE
            PdshRevealSide.NONE -> when {
                projected > openThreshold -> PdshRevealSide.LEFT
                projected < -openThreshold -> PdshRevealSide.RIGHT
                else -> PdshRevealSide.NONE
            }
        }
    }
}

/** Recessed under-layer token override resolved from `UiColors.recessedPage` and `recessedCard`. */
public fun UiTokens.withRecessedUnderLayerTokens(darkTheme: Boolean = dark): UiTokens {
    val resolved = if (darkTheme == dark) this else UiTokens.resolve(darkTheme)
    val recessedBg = resolved.colors.recessedPage
    val cardSurface = resolved.colors.recessedCard
    return copy(
        colors = colors.copy(
            page = recessedBg,
            background = recessedBg,
            selector = recessedBg,
            surface = cardSurface,
            sessionSurface = cardSurface,
        ),
    )
}

/** Elevated main chat token override resolved from `UiColors.elevatedChat`. */
public fun UiTokens.withElevatedChatTokens(darkTheme: Boolean = dark): UiTokens {
    val resolved = if (darkTheme == dark) this else UiTokens.resolve(darkTheme)
    val chatBg = resolved.colors.elevatedChat
    return copy(
        colors = colors.copy(
            page = chatBg,
            background = chatBg,
        ),
    )
}

/**
 * Three-layer recessed dual-side reveal container:
 * - Left under-layer (`LEFT`): BotDrawer or HomeDrawer (`68dp` trailing safe inset).
 * - Right under-layer (`RIGHT`): Me / Settings (`68dp` leading safe inset).
 * - Top elevated layer: main chat surface translating purely horizontally (`±(width - 44dp)`).
 *
 * When [snapHidden] is `true` (a pushed secondary route such as ModelProvider,
 * Discover, or SettingsMore is active inside [chatContent]), the top layer snaps
 * to `0px` full-screen with `0dp` corners and no peek shield while preserving
 * [revealedSide] so returning from the secondary route lands right back where
 * the user left off.
 */
@Composable
public fun PdshRecessedNavContainer(
    revealedSide: PdshRevealSide,
    onRevealedSideChange: (PdshRevealSide) -> Unit,
    modifier: Modifier = Modifier,
    gesturesEnabled: Boolean = true,
    snapHidden: Boolean = false,
    bottomBar: (@Composable () -> Unit)? = null,
    leftUnderContent: @Composable (dismiss: () -> Unit) -> Unit,
    rightUnderContent: @Composable (dismiss: () -> Unit) -> Unit,
    chatContent: @Composable () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val darkTheme = LocalUiDarkTheme.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val recessedBg = tokens.colors.recessedPage
    val underVeilColor = tokens.colors.underLayerVeil
    val chatDimColor = tokens.colors.chatPeekDim
    val edgeStrokeColor = tokens.colors.elevatedEdge
    val underTokens = remember(tokens, darkTheme) { tokens.withRecessedUnderLayerTokens(darkTheme) }
    val elevatedChatTokens = remember(tokens, darkTheme) { tokens.withElevatedChatTokens(darkTheme) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(recessedBg)
            .testTag(PdshRecessedNavTags.ROOT),
    ) {
        val leftRevealWidth = minOf(
            (maxWidth - PdshRecessedNavMetrics.PEEK_WIDTH).coerceAtLeast(0.dp),
            PdshRecessedNavMetrics.MAX_LEFT_DRAWER_WIDTH,
        )
        val rightRevealWidth = minOf(
            (maxWidth - PdshRecessedNavMetrics.PEEK_WIDTH).coerceAtLeast(0.dp),
            PdshRecessedNavMetrics.MAX_RIGHT_DRAWER_WIDTH,
        )
        val leftPeekWidth = (maxWidth - leftRevealWidth).coerceAtLeast(PdshRecessedNavMetrics.PEEK_WIDTH)
        val rightPeekWidth = (maxWidth - rightRevealWidth).coerceAtLeast(PdshRecessedNavMetrics.PEEK_WIDTH)
        val leftTravelPx = with(density) { leftRevealWidth.toPx() }
        val rightTravelPx = with(density) { rightRevealWidth.toPx() }
        val maxTravelPx = maxOf(leftTravelPx, rightTravelPx)
        val leftParallaxPx = leftTravelPx * PdshRecessedNavMetrics.PARALLAX_FRACTION
        val rightParallaxPx = rightTravelPx * PdshRecessedNavMetrics.PARALLAX_FRACTION
        val dragSlopPx = with(density) { PdshRecessedNavMetrics.DRAG_SLOP.toPx() }

        fun targetOffsetFor(side: PdshRevealSide): Float = when (side) {
            PdshRevealSide.NONE -> 0f
            PdshRevealSide.LEFT -> leftTravelPx
            PdshRevealSide.RIGHT -> -rightTravelPx
        }

        var offsetPx by remember(maxTravelPx) {
            mutableFloatStateOf(if (snapHidden) 0f else targetOffsetFor(revealedSide))
        }
        var isDragging by remember { mutableStateOf(false) }
        var animJob by remember { mutableStateOf<Job?>(null) }
        var wasSnapHidden by remember { mutableStateOf(snapHidden) }

        val latestRevealedSide by rememberUpdatedState(revealedSide)
        val latestOnSideChange by rememberUpdatedState(onRevealedSideChange)
        val latestGesturesEnabled by rememberUpdatedState(gesturesEnabled)
        val latestSnapHidden by rememberUpdatedState(snapHidden)

        fun animateToSide(target: PdshRevealSide, initialVelocityPxPerSec: Float = 0f) {
            val targetPx = if (latestSnapHidden) 0f else targetOffsetFor(target)
            val stiffness = if (abs(initialVelocityPxPerSec) > 1f) 850f else 780f
            animJob?.cancel()
            animJob = scope.launch {
                animate(
                    initialValue = offsetPx,
                    targetValue = targetPx,
                    initialVelocity = initialVelocityPxPerSec,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = stiffness,
                    ),
                ) { value, _ -> offsetPx = value }
            }
        }

        LaunchedEffect(revealedSide, snapHidden, maxTravelPx) {
            if (snapHidden) {
                animJob?.cancel()
                offsetPx = 0f
                wasSnapHidden = true
            } else if (wasSnapHidden) {
                // Returning from a pushed secondary route restores the remembered
                // recessed position immediately without an extra cross-slide flash.
                animJob?.cancel()
                offsetPx = targetOffsetFor(revealedSide)
                wasSnapHidden = false
            } else if (!isDragging) {
                animateToSide(revealedSide)
            }
        }

        val elevatedChatShape = remember { RoundedCornerShape(PdshRecessedNavMetrics.CHAT_CORNER_RADIUS) }
        val grabBarColor = tokens.colors.textPrimary.copy(alpha = 0.24f)
        // The IME + a 180dp band above it is the composer: a drag that starts there
        // belongs to the focused text field (selection handles, cursor drag), never
        // to the shell drawer swipe. Measured once per layout, read from the
        // gesture coroutine through `rememberUpdatedState`.
        val containerHeightPx = with(density) { maxHeight.toPx() }
        val composerGuardBandPx = with(density) { PdshRecessedNavMetrics.COMPOSER_GUARD_BAND.toPx() }
        val latestContainerHeightPx by rememberUpdatedState(containerHeightPx)
        val latestImeBottomPx by rememberUpdatedState(WindowInsets.ime.getBottom(density))

        fun readEffectiveOffsetPx(): Float = if (latestSnapHidden) 0f else offsetPx
        fun readProgress(): Float {
            val off = readEffectiveOffsetPx()
            val denom = if (off >= 0f) leftTravelPx else rightTravelPx
            return if (denom > 0f) (abs(off) / denom).coerceIn(0f, 1f) else 0f
        }

        // Recomposition-free frame-skip gate for BotFishView during drag/spring motion (BUG-AND-750).
        val shouldSkipFishFrame: () -> Boolean = remember(leftTravelPx, rightTravelPx) {
            {
                isDragging || (
                    !latestSnapHidden &&
                        abs(offsetPx) > 0.5f &&
                        abs(offsetPx - leftTravelPx) > 0.5f &&
                        abs(offsetPx + rightTravelPx) > 0.5f
                    )
            }
        }

        val dismissToChat: () -> Unit = {
            if (latestRevealedSide != PdshRevealSide.NONE) {
                latestOnSideChange(PdshRevealSide.NONE)
            } else {
                animateToSide(PdshRevealSide.NONE)
            }
        }

        // Stagger initial composition of hidden under-layers off frame 0 so cold
        // launch does not pay for both drawers synchronously, while warming them
        // shortly afterward (or immediately on reveal/drag) for jank-free swipes.
        var leftWarmed by remember { mutableStateOf(revealedSide == PdshRevealSide.LEFT) }
        var rightWarmed by remember { mutableStateOf(revealedSide == PdshRevealSide.RIGHT) }
        if (revealedSide == PdshRevealSide.LEFT && !leftWarmed) leftWarmed = true
        if (revealedSide == PdshRevealSide.RIGHT && !rightWarmed) rightWarmed = true
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(700L)
            leftWarmed = true
            kotlinx.coroutines.delay(300L)
            rightWarmed = true
        }

        val gestureModifier = if (gesturesEnabled && !snapHidden && maxTravelPx > 0f) {
            Modifier.pointerInput(maxTravelPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!latestGesturesEnabled || latestSnapHidden) return@awaitEachGesture
                    val startSide = latestRevealedSide
                    if (startSide == PdshRevealSide.NONE) {
                        // When the IME is visible, ignore drags starting in the composer band
                        // above the keyboard so dragging text-selection handles inside the
                        // focused input box never opens the left/right drawers.
                        val imeBottom = latestImeBottomPx
                        if (imeBottom > 0 &&
                            down.position.y >= latestContainerHeightPx - imeBottom - composerGuardBandPx
                        ) {
                            return@awaitEachGesture
                        }
                    }
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    val baseOffset = offsetPx
                    var totalDx = 0f
                    var totalDy = 0f
                    var axisLocked = 0 // 0 = undecided, 1 = horizontal, -1 = vertical

                    while (true) {
                        val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        tracker.addPosition(change.uptimeMillis, change.position)
                        if (!change.pressed) {
                            if (axisLocked == 1) {
                                isDragging = false
                                val velocityX = tracker.calculateVelocity().x
                                val target = PdshRecessedSnapRule.snapTarget(
                                    offsetPx = offsetPx,
                                    velocityPxPerSec = velocityX,
                                    maxTravelPx = maxTravelPx,
                                    startSide = startSide,
                                )
                                if (target != latestRevealedSide) {
                                    latestOnSideChange(target)
                                }
                                animateToSide(target, initialVelocityPxPerSec = velocityX)
                            }
                            break
                        }
                        val delta: Offset = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        if (axisLocked == 0) {
                            val absX = abs(totalDx)
                            val absY = abs(totalDy)
                            if (absX < dragSlopPx && absY < dragSlopPx) continue
                            if (absX > absY * PdshRecessedNavMetrics.HORIZONTAL_LOCK_RATIO) {
                                // Only claim drags that can move the surface in a valid direction.
                                val validDirection = when (startSide) {
                                    PdshRevealSide.NONE -> true
                                    PdshRevealSide.LEFT -> totalDx < 0f
                                    PdshRevealSide.RIGHT -> totalDx > 0f
                                }
                                if (!validDirection) {
                                    axisLocked = -1
                                    break
                                }
                                axisLocked = 1
                                isDragging = true
                                animJob?.cancel()
                            } else {
                                axisLocked = -1
                                break
                            }
                        }
                        if (axisLocked == 1) {
                            val clamped = PdshRecessedSnapRule.clampOffset(
                                candidatePx = baseOffset + totalDx,
                                maxTravelPx = maxTravelPx,
                                startSide = startSide,
                            )
                            offsetPx = clamped
                            if (clamped > 0.5f && !leftWarmed) leftWarmed = true
                            if (clamped < -0.5f && !rightWarmed) rightWarmed = true
                            change.consume()
                        }
                    }
                }
            }
        } else {
            Modifier
        }

        val underBottomClearance = if (bottomBar != null) PdshRecessedNavMetrics.BOTTOM_BAR_HEIGHT else 0.dp
        var bottomBarHeightPx by remember { mutableIntStateOf(0) }
        val modalHost = remember { PdshModalHost() }

        CompositionLocalProvider(
            LocalPdshModalHost provides modalHost,
            com.phonedsh.ui.bot.fish.LocalBotFishShouldSkipFrame provides shouldSkipFishFrame,
        ) {
        Box(Modifier.fillMaxSize().then(gestureModifier)) {
            // LAYER 1: Both recessed under-layers stay permanently warm in the composition tree
            // (never destroyed/recreated on swipe, eliminating the 200-700ms first-frame UI stall
            // in BUG-AND-746). Off-screen layout placement (BUG-AND-754) physically removes hidden
            // layers from Compose pointer hit-testing with ZERO recompositions.
            val leftSettled = !snapHidden && revealedSide == PdshRevealSide.LEFT
            val rightSettled = !snapHidden && revealedSide == PdshRevealSide.RIGHT
            CompositionLocalProvider(LocalUiTokens provides underTokens) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (leftSettled) 1f else 0f)
                        .placeOffscreenUnless {
                            val off = readEffectiveOffsetPx()
                            !latestSnapHidden &&
                                (off > 0.5f || (abs(off) <= 0.5f && latestRevealedSide == PdshRevealSide.LEFT))
                        }
                        .graphicsLayer {
                            val off = readEffectiveOffsetPx()
                            val visible = !latestSnapHidden &&
                                (off > 0.5f || (abs(off) <= 0.5f && latestRevealedSide == PdshRevealSide.LEFT))
                            alpha = if (visible) 1f else 0f
                        }
                        .background(recessedBg)
                        .pointerInput(Unit) {
                            awaitEachGesture { awaitFirstDown(requireUnconsumed = false) }
                        }
                        .blockPointerWhen {
                            latestSnapHidden || latestRevealedSide != PdshRevealSide.LEFT || isDragging
                        }
                        .padding(end = leftPeekWidth + 4.dp, bottom = underBottomClearance)
                        .then(
                            if (leftSettled) Modifier.testTag(PdshRecessedNavTags.LEFT_UNDER)
                            else Modifier.clearAndSetSemantics {},
                        ),
                ) {
                    CompositionLocalProvider(
                        com.phonedsh.ui.bot.fish.LocalBotFishPaused provides !leftSettled,
                    ) {
                        if (leftWarmed || leftSettled) {
                            leftUnderContent(dismissToChat)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (rightSettled) 1f else 0f)
                        .placeOffscreenUnless {
                            val off = readEffectiveOffsetPx()
                            !latestSnapHidden &&
                                (off < -0.5f || (abs(off) <= 0.5f && latestRevealedSide == PdshRevealSide.RIGHT))
                        }
                        .graphicsLayer {
                            val off = readEffectiveOffsetPx()
                            val visible = !latestSnapHidden &&
                                (off < -0.5f || (abs(off) <= 0.5f && latestRevealedSide == PdshRevealSide.RIGHT))
                            alpha = if (visible) 1f else 0f
                        }
                        .background(recessedBg)
                        .pointerInput(Unit) {
                            awaitEachGesture { awaitFirstDown(requireUnconsumed = false) }
                        }
                        .blockPointerWhen {
                            latestSnapHidden || latestRevealedSide != PdshRevealSide.RIGHT || isDragging
                        }
                        .padding(start = rightPeekWidth + 6.dp)
                        .then(
                            if (rightSettled) Modifier.testTag(PdshRecessedNavTags.RIGHT_UNDER)
                            else Modifier.clearAndSetSemantics {},
                        ),
                ) {
                    if (rightWarmed || rightSettled) {
                        rightUnderContent(dismissToChat)
                    }
                }
            }

            // LAYER 2: Elevated main chat surface (pure horizontal translation, zero Y shift/scale).
            // Hardware GPU RenderNode clip + constant shadowElevation while elevated (BUG-AND-746 / 750).
            val chatTokens = if (snapHidden) tokens else elevatedChatTokens
            val isSettledRevealed = !snapHidden && revealedSide != PdshRevealSide.NONE

            CompositionLocalProvider(
                LocalUiTokens provides chatTokens,
                com.phonedsh.ui.bot.fish.LocalBotFishPaused provides isSettledRevealed,
            ) {
                // Lightweight gradient edge shadow painted directly in drawBehind (zero full-screen
                // 3D HWUI shadowElevation tessellation on a 1080×2400 CHAT_LAYER at 120Hz), so the
                // peeking strip keeps its depth cue while the sheet translates.
                val edgeShadowColor = if (darkTheme) {
                    Color.Black.copy(alpha = 0.28f)
                } else {
                    Color.Black.copy(alpha = 0.12f)
                }
                val edgeShadowWidthPx = with(density) { PdshRecessedNavMetrics.EDGE_SHADOW_WIDTH.toPx() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(2f)
                        .drawBehind {
                            val off = readEffectiveOffsetPx()
                            if (off > 0.5f) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, edgeShadowColor),
                                        startX = off - edgeShadowWidthPx,
                                        endX = off,
                                    ),
                                    topLeft = Offset(off - edgeShadowWidthPx, 0f),
                                    size = Size(edgeShadowWidthPx, size.height),
                                )
                            } else if (off < -0.5f) {
                                val rightEdge = size.width + off
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(edgeShadowColor, Color.Transparent),
                                        startX = rightEdge,
                                        endX = rightEdge + edgeShadowWidthPx,
                                    ),
                                    topLeft = Offset(rightEdge, 0f),
                                    size = Size(edgeShadowWidthPx, size.height),
                                )
                            }
                        }
                        .graphicsLayer {
                            val off = readEffectiveOffsetPx()
                            val elevated = abs(off) > 0.5f
                            translationX = off
                            if (elevated) {
                                shape = elevatedChatShape
                                clip = true
                            } else {
                                clip = false
                            }
                        }
                        .testTag(PdshRecessedNavTags.CHAT_LAYER),
                ) {
                    // Matches iOS NativeShell.swift:248 .allowsHitTesting(panelState == .chat && !isDraggingShell)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (!snapHidden) {
                                    Modifier.border(0.6.dp, tokens.colors.elevatedEdge, elevatedChatShape)
                                } else {
                                    Modifier
                                },
                            )
                            .blockPointerWhen {
                                !latestSnapHidden && (latestRevealedSide != PdshRevealSide.NONE || isDragging)
                            },
                    ) {
                        chatContent()
                    }

                    // Permanently mounted lightweight dimming veil: updates purely in drawBehind
                    // with zero composition-scope branching during swipe (BUG-AND-750).
                    Spacer(
                        modifier = Modifier
                            .fillMaxSize()
                            .drawBehind {
                                val prog = readProgress()
                                if (prog > 0.005f) {
                                    drawRect(chatDimColor.copy(alpha = chatDimColor.alpha * prog))
                                }
                            },
                    )

                    // Interactive peeking-strip dismiss shield: mounted only on the exposed peek
                    // strip when settled on LEFT/RIGHT (BUG-AND-754).
                    if (isSettledRevealed) {
                        val settledLeft = revealedSide == PdshRevealSide.LEFT
                        Box(
                            modifier = Modifier
                                .align(if (settledLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                .width(if (settledLeft) leftPeekWidth else rightPeekWidth)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClick = dismissToChat,
                                )
                                .localizedDescription(pdshString(R.string.pdsh_nav_back_to_chat_a11y))
                                .testTag(PdshRecessedNavTags.PEEK_SHIELD),
                        )
                    }
                }
            }

            // LAYER 3: Scheme 3 mini centered frosted pill, shown ONLY while LEFT sidebar is open (BUG-AND-742 / 745 / 750 / 754).
            // Layout-phase off-screen placement physically removes the pill from pointer hit-testing
            // whenever closed, dragging, or <= 50% revealed (matching iOS NativeShell.swift:294).
            if (bottomBar != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxSize()
                        .zIndex(3f)
                        .placeOffscreenUnless {
                            !latestSnapHidden &&
                                readEffectiveOffsetPx() > leftTravelPx * 0.5f &&
                                !isDragging
                        }
                        .padding(end = leftPeekWidth + 4.dp)
                        .then(
                            if (leftSettled) Modifier
                            else Modifier.clearAndSetSemantics {},
                        ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .onSizeChanged { bottomBarHeightPx = it.height }
                            .graphicsLayer {
                                val off = readEffectiveOffsetPx()
                                val showLeftBar = !latestSnapHidden && off > leftTravelPx * 0.5f && !isDragging
                                if (showLeftBar) {
                                    val prog = readProgress()
                                    translationY = if (bottomBarHeightPx > 0) {
                                        bottomBarHeightPx * (1f - prog)
                                    } else {
                                        0f
                                    }
                                    alpha = prog
                                } else {
                                    alpha = 0f
                                }
                            },
                    ) {
                        bottomBar()
                    }
                }
            }

            // LAYER 4: Full-screen modal overlay host (BUG-AND-747).
            modalHost.content?.let { modal ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(10f),
                ) {
                    modal()
                }
            }
        }
        }
    }
}

/**
 * Places the node at `(-100_000, -100_000)` during the layout placement phase when [visible] is
 * false, physically removing it from Compose pointer hit-testing with zero recompositions (BUG-AND-754).
 */
private fun Modifier.placeOffscreenUnless(visible: () -> Boolean): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            if (visible()) {
                placeable.place(0, 0)
            } else {
                placeable.place(-100_000, -100_000)
            }
        }
    }

/**
 * Consumes pointer events in [PointerEventPass.Initial] when [blocked] is true, preventing
 * child controls from receiving accidental clicks during swipe transitions or while occluded,
 * without triggering recomposition (BUG-AND-754).
 */
private fun Modifier.blockPointerWhen(blocked: () -> Boolean): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (blocked()) {
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }


