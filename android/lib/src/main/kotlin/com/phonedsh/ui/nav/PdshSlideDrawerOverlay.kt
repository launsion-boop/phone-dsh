// Shared in-window full-screen slide drawer overlay container (BUG-AND-701).
// SPDX-License-Identifier: MIT
//
// Renders inside the host Activity's own root window (no secondary `Dialog`
// window), inheriting `enableEdgeToEdge()`, full `WindowInsets`, status/nav bar
// glyph polarity, `DropdownMenu` anchoring and the host's `BackCoordinator`.
// Unifies panel width capping, `DrawerGesture` drag/velocity handling,
// open/close/settle motion, right-edge trailing corners, drop shadow and scrim
// across both `HomeDrawer` (DSH) and `BotDrawer` (Bot).
package com.phonedsh.ui.nav

import androidx.activity.compose.BackHandler
import com.phonedsh.ui.i18n.DRAWER_DISMISS_LABEL
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.UiShadow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * In-window full-screen slide drawer overlay shared by `HomeDrawer` and `BotDrawer`.
 *
 * Mount inside the host's outermost full-size `Box` (above `PdshNavHost` and
 * `HomeTabBar`) so opening either drawer covers the bottom tab bar without
 * unmounting it or triggering a secondary `Dialog` window.
 *
 * @param isOpen host open flag; turning `false` runs the contract 220 ms close
 *   motion before invoking [onClose].
 * @param onClose invoked once after the close motion finishes.
 * @param paneTitle accessibility pane title for the overlay.
 * @param scrimTag test tag applied to the uncovered scrim hit strip.
 * @param minPageStrip minimum uncovered page strip on narrow windows.
 * @param handleBack installs a local [BackHandler] for standalone mounts; set
 *   `false` when the host's `BackCoordinator` owns `PushOverlay.DRAWER`.
 * @param startClosed when `true`, frame 0 starts at `drawer.closedOffset` and
 *   slides to `0` over `motion.drawerOpen`.
 * @param onOpening side-effect hook invoked when transitioning into open.
 * @param onClosing side-effect hook invoked when a close motion starts.
 * @param overlayContent optional in-overlay layers (toasts, inline editors).
 * @param panelContent draws the drawer body inside the sliding panel container.
 */
@Composable
public fun PdshSlideDrawerOverlay(
    isOpen: Boolean,
    onClose: () -> Unit,
    paneTitle: String,
    scrimTag: String,
    modifier: Modifier = Modifier,
    minPageStrip: Dp = HomeMetrics.NAV_BUTTON_PT.dp,
    fullWidth: Boolean = false,
    handleBack: Boolean = true,
    startClosed: Boolean = true,
    onOpening: () -> Unit = {},
    onClosing: () -> Unit = {},
    overlayContent: @Composable BoxScope.(requestClose: () -> Unit) -> Unit = {},
    panelContent: @Composable (
        panelModifier: Modifier,
        panelShape: Shape,
        requestClose: () -> Unit,
    ) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val drawer = tokens.drawer
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .semantics {
                this.paneTitle = paneTitle
                isTraversalGroup = true
            },
    ) {
        val panelWidth = if (fullWidth) maxWidth else minOf(drawer.width, (maxWidth - minPageStrip).coerceAtLeast(0.dp))
        val panelShape = if (fullWidth) {
            RoundedCornerShape(0.dp)
        } else {
            RoundedCornerShape(
                topEnd = drawer.panelTrailingRadius,
                bottomEnd = drawer.panelTrailingRadius,
            )
        }
        val closedOffset = if (fullWidth) -panelWidth.value else drawer.closedOffset.value

        PdshSlideDrawerOverlayContent(
            isOpen = isOpen,
            onClose = onClose,
            scrimTag = scrimTag,
            maxWidth = maxWidth,
            panelWidth = panelWidth,
            panelShape = panelShape,
            closedOffset = closedOffset,
            fullWidth = fullWidth,
            handleBack = handleBack,
            startClosed = startClosed,
            onOpening = onOpening,
            onClosing = onClosing,
            overlayContent = overlayContent,
            panelContent = panelContent,
        )
    }
}

@Composable
private fun PdshSlideDrawerOverlayContent(
    isOpen: Boolean,
    onClose: () -> Unit,
    scrimTag: String,
    maxWidth: Dp,
    panelWidth: Dp,
    panelShape: Shape,
    closedOffset: Float,
    fullWidth: Boolean,
    handleBack: Boolean,
    startClosed: Boolean,
    onOpening: () -> Unit,
    onClosing: () -> Unit,
    overlayContent: @Composable BoxScope.(requestClose: () -> Unit) -> Unit,
    panelContent: @Composable (
        panelModifier: Modifier,
        panelShape: Shape,
        requestClose: () -> Unit,
    ) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val drawer = tokens.drawer
    var visible by remember { mutableStateOf(isOpen) }
    var panelOffset by remember {
        mutableFloatStateOf(if (startClosed) closedOffset else if (isOpen) 0f else closedOffset)
    }
    var closing by remember { mutableStateOf(false) }
    var dismissedLocally by remember { mutableStateOf(false) }
    var motionJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val latestOnClose by rememberUpdatedState(onClose)
    val latestOnOpening by rememberUpdatedState(onOpening)
    val latestOnClosing by rememberUpdatedState(onClosing)

    suspend fun animatePanel(target: Float, durationMs: Int, easing: Easing) {
        animate(
            initialValue = panelOffset,
            targetValue = target,
            animationSpec = tween(durationMillis = durationMs, easing = easing),
        ) { value, _ -> panelOffset = value }
    }

    fun requestClose() {
        if (!visible || closing) return
        closing = true
        dismissedLocally = true
        latestOnClosing()
        motionJob?.cancel()
        motionJob = scope.launch {
            try {
                animatePanel(closedOffset, tokens.motion.drawerCloseMs, tokens.motion.drawerCloseEasing)
                visible = false
                closing = false
                latestOnClose()
            } finally {
                closing = false
            }
        }
    }

    fun settleBack() {
        motionJob?.cancel()
        motionJob = scope.launch {
            animatePanel(0f, tokens.motion.drawerSettleMs, tokens.motion.drawerSettleEasing)
        }
    }

    LaunchedEffect(isOpen) {
        if (isOpen) {
            dismissedLocally = false
            if (closing) {
                motionJob?.cancel()
                closing = false
            }
            if (!visible) {
                visible = true
                panelOffset = closedOffset
            }
            latestOnOpening()
            if (panelOffset < 0f) {
                motionJob?.cancel()
                motionJob = scope.launch {
                    animatePanel(0f, tokens.motion.drawerOpenMs, tokens.motion.drawerOpenEasing)
                }
            }
        } else if (visible && !closing && !dismissedLocally) {
            closing = true
            dismissedLocally = true
            latestOnClosing()
            motionJob?.cancel()
            try {
                animatePanel(closedOffset, tokens.motion.drawerCloseMs, tokens.motion.drawerCloseEasing)
                visible = false
                closing = false
                latestOnClose()
            } finally {
                closing = false
            }
        }
    }

    if (!visible && !isOpen) return

    if (handleBack) {
        BackHandler(enabled = visible && !closing && !dismissedLocally) {
            requestClose()
        }
    }

    val dismissLabel = pdshLocalize(DRAWER_DISMISS_LABEL)
    val visiblePanelRight = (panelWidth + panelOffset.dp).coerceIn(0.dp, maxWidth)
    val scrimHitWidth = (maxWidth - visiblePanelRight).coerceAtLeast(0.dp)
    val scrimAlpha = if (fullWidth) {
        (1f + panelOffset / panelWidth.value.coerceAtLeast(1f)).coerceIn(0f, 1f) * drawer.scrimMaxOpacity
    } else {
        DrawerGesture.scrimAlpha(panelOffset)
    }

    Box(Modifier.fillMaxSize()) {
        // Full-viewport visual scrim behind the panel (visible while sliding/dragging).
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha)),
        )
        // Uncovered scrim strip to the right of the panel: handles tap & drag-to-close
        // without ever overlapping the panel hit area.
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .width(scrimHitWidth)
                .pointerInput(drawer) {
                    pdshDrawerDrag(
                        dragMinimumDistance = drawer.dragMinimumDistance,
                        initialOffset = { panelOffset },
                        onOffset = {
                            if (!closing && !dismissedLocally) {
                                motionJob?.cancel()
                                panelOffset = it
                            }
                        },
                        onRelease = { dx, velocity ->
                            if (!closing && !dismissedLocally) {
                                when (DrawerGesture.release(dx, velocity)) {
                                    DrawerRelease.Close -> requestClose()
                                    DrawerRelease.Settle -> settleBack()
                                }
                            }
                        },
                        onTap = ::requestClose,
                    )
                }
                .semantics {
                    contentDescription = dismissLabel
                    role = Role.Button
                    onClick(label = dismissLabel) { requestClose(); true }
                }
                .testTag(scrimTag),
        )
        val panelModifier = Modifier
            .align(Alignment.TopStart)
            .width(panelWidth)
            .fillMaxHeight()
            .offset { IntOffset(panelOffset.dp.roundToPx(), 0) }
            .then(if (!fullWidth) Modifier.pdshDrawerShadow(tokens.shadow, panelShape) else Modifier)
            .pdshDrawerClipToShape(panelShape)
            .pointerInput(drawer) {
                pdshDrawerDrag(
                    dragMinimumDistance = drawer.dragMinimumDistance,
                    initialOffset = { panelOffset },
                    onOffset = {
                        if (!closing && !dismissedLocally) {
                            motionJob?.cancel()
                            panelOffset = it
                        }
                    },
                    onRelease = { dx, velocity ->
                        if (!closing && !dismissedLocally) {
                            when (DrawerGesture.release(dx, velocity)) {
                                DrawerRelease.Close -> requestClose()
                                DrawerRelease.Settle -> settleBack()
                            }
                        }
                    },
                )
            }
        panelContent(panelModifier, panelShape, ::requestClose)
        overlayContent(::requestClose)
    }
}

/**
 * Draw-time clipping for the panel: unlike `Modifier.clip`, it avoids creating
 * a graphics layer that swallows injected JVM touches while still clipping the
 * panel background and scrolling content to the trailing rounded shape.
 */
internal fun Modifier.pdshDrawerClipToShape(shape: Shape): Modifier = drawWithContent {
    val drawScope = this
    val path = Path().apply { addOutline(shape.createOutline(size, layoutDirection, drawScope)) }
    clipPath(path) { drawScope.drawContent() }
}

/**
 * Contract drawer shadow mapped from `UiShadow`'s opacity, blur radius and x/y offset.
 */
internal fun Modifier.pdshDrawerShadow(shadow: UiShadow, shape: Shape): Modifier = drawBehind {
    val drawScope = this
    val path = Path().apply { addOutline(shape.createOutline(size, layoutDirection, drawScope)) }
    val paint = Paint().apply {
        color = Color.Black
        isAntiAlias = true
    }
    paint.asFrameworkPaint().setShadowLayer(
        shadow.drawerRadius.toPx(),
        shadow.drawerX.toPx(),
        shadow.drawerY.toPx(),
        Color.Black.copy(alpha = shadow.drawerOpacity).toArgb(),
    )
    drawIntoCanvas { canvas -> canvas.drawPath(path, paint) }
}

/**
 * Shared drawer drag recognizer (`interaction.md` §1 rules 3/4/6): starts only
 * after `dragMinimumDistance`, follows horizontally dominant motion, and leaves
 * vertical scrolling untouched.
 */
internal suspend fun PointerInputScope.pdshDrawerDrag(
    dragMinimumDistance: Dp,
    initialOffset: () -> Float,
    onOffset: (Float) -> Unit,
    onRelease: (dx: Float, velocity: Float) -> Unit,
    onTap: (() -> Unit)? = null,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var total = Offset.Zero
        var started = false
        var followed = false
        var lastOffset = 0f
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            tracker.addPosition(change.uptimeMillis, change.position)
            if (!change.pressed) {
                if (followed) {
                    onRelease(total.x / density, tracker.calculateVelocity().x / density)
                } else if (!started && onTap != null) {
                    onTap()
                }
                break
            }
            total += change.positionChange()
            if (!started && total.getDistance() >= dragMinimumDistance.toPx()) {
                started = true
                lastOffset = initialOffset()
            }
            if (!started) continue
            if (abs(total.x) <= abs(total.y)) continue
            followed = true
            lastOffset = DrawerGesture.followOffset(total.x / density, total.y / density, lastOffset)
            onOffset(lastOffset)
            change.consume()
        }
    }
}
