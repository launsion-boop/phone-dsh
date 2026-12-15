// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.fish

import android.content.res.AssetManager
import com.phonedsh.lib.R
import com.phonedsh.ui.i18n.localizedDescription
import com.phonedsh.ui.i18n.pdshString
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ambient pause signal matching iOS `@Environment(\.botFishPaused)` (BUG-AND-748).
 * When `true`, [BotFishView] draws one static frame and exits its `withFrameNanos`
 * loop so background drawers and mid-swipe transitions trigger zero bitmap uploads.
 */
public val LocalBotFishPaused: ProvidableCompositionLocal<Boolean> =
    compositionLocalOf { false }

/**
 * Recomposition-free frame-skip gate (BUG-AND-750).
 * Checked inside [BotFishView]'s `withFrameNanos` loop so transient drag/spring
 * motion can pause bitmap uploads without toggling a CompositionLocal value.
 */
public val LocalBotFishShouldSkipFrame: ProvidableCompositionLocal<() -> Boolean> =
    compositionLocalOf { { false } }

private object BotFishRendererCache {
    private var cachedAssets: AssetManager? = null
    private var cachedRenderer: BotFishRenderer? = null

    fun get(assets: AssetManager): BotFishRenderer {
        val current = cachedRenderer
        if (current != null && cachedAssets === assets) return current
        return BotFishRenderer(assets).also {
            cachedAssets = assets
            cachedRenderer = it
        }
    }

    fun trimMemory() {
        cachedRenderer?.trimMemory()
    }
}

/** Trims process-wide [BotFishRenderer] bitmap caches in response to `ComponentCallbacks2.onTrimMemory`. */
public fun trimBotFishCaches() {
    BotFishRendererCache.trimMemory()
}

private data class BotFishRenderState(
    val frame: BotFishFrame,
    val layers: BotFishLayers,
)

/**
 * The Compose BotFish view. Its frozen inputs mirror the iOS façade in
 * `spec/ui/v1/bot/fish/fish.md` §2.1: lifecycle, size, appearance and crown.
 * `paused` is the Android equivalent of the environment pause key and keeps
 * one frozen frame; `still`, `reducedMotion`, `reaction`, `motionProfile` and
 * `workStyle` are the same optional view inputs the iOS view exposes.
 *
 * The requested frame ceiling follows fish.md §3.1: 15 fps for standard
 * avatars <= 40 pt, 20 fps above, 30 fps for `.lively`. It is a ceiling, not a
 * promise of delivery.
 */
@Composable
public fun BotFishView(
    lifecycle: BotFishLifecycle,
    appearance: BotFishAppearance = BotFishAppearance.CLASSIC,
    crowned: Boolean = false,
    size: Dp,
    paused: Boolean = false,
    modifier: Modifier = Modifier,
    still: Boolean = false,
    reducedMotion: Boolean = false,
    reaction: BotFishReaction? = null,
    motionProfile: BotFishMotionProfile = BotFishMotionProfile.STANDARD,
    workStyle: BotFishWorkStyle = BotFishWorkStyle.GENERIC,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val appAssets = context.applicationContext?.assets ?: context.assets
    val renderer = remember(appAssets) { BotFishRendererCache.get(appAssets) }
    val engine = remember { BotFishEngine() }
    val effectivePaused = paused || LocalBotFishPaused.current
    val shouldSkipFrame = LocalBotFishShouldSkipFrame.current
    // Single holder read exclusively inside Canvas's draw scope so ticking frames
    // never recompose BotFishView or invalidate graphicsLayer/semantics trees.
    val renderState = remember { mutableStateOf<BotFishRenderState?>(null) }

    val sizePt = size.value.toDouble()
    val displayScale = density.density.toDouble()

    LaunchedEffect(
        effectivePaused, lifecycle, appearance, crowned, size, still, reducedMotion,
        reaction?.id, motionProfile, workStyle, displayScale,
    ) {
        suspend fun drawFrame(deltaMs: Double) {
            val next = engine.advanceBy(
                deltaMs = deltaMs,
                state = lifecycle,
                still = still,
                reducedMotion = reducedMotion,
                sizePt = sizePt,
                displayScale = displayScale,
                appearance = appearance,
                crowned = crowned,
                reaction = reaction,
                profile = motionProfile,
                workStyle = workStyle,
            )
            val rendered = renderer.renderIfCached(
                frame = next,
                sizePt = sizePt,
                appearance = appearance,
                crowned = crowned,
                profile = motionProfile,
            ) ?: withContext(Dispatchers.Default) {
                renderer.render(
                    frame = next,
                    sizePt = sizePt,
                    displayScale = displayScale,
                    appearance = appearance,
                    crowned = crowned,
                    profile = motionProfile,
                )
            }
            if (rendered != null) {
                val previous = renderState.value
                if (previous == null ||
                    previous.layers.base !== rendered.base ||
                    previous.layers.face !== rendered.face ||
                    hasVisiblePoseDelta(previous.frame, next, displayScale)
                ) {
                    renderState.value = BotFishRenderState(next, rendered)
                }
            }
        }

        if (effectivePaused || still || reducedMotion) {
            // One frozen frame. The next recomposition only replaces it when
            // an input above changes, so a paused avatar schedules nothing.
            engine.resetClock()
            drawFrame(0.0)
            return@LaunchedEffect
        }

        engine.resetClock()
        val intervalMs = BotFishFrameClock.intervalMilliseconds(sizePt, motionProfile)
        val intervalNanos = (intervalMs * 1_000_000).toLong()
        // Sleep between target ticks instead of polling withFrameNanos at 120 Hz,
        // so idle avatars do not keep Choreographer pinned to display refresh rate.
        val sleepMs = (intervalMs - 4.0).toLong().coerceAtLeast(1L)
        var lastDrawNanos = 0L
        while (isActive) {
            var deltaToDraw: Double? = null
            var skipped = false
            withFrameNanos { now ->
                if (shouldSkipFrame()) {
                    skipped = true
                    return@withFrameNanos
                }
                if (lastDrawNanos == 0L || now - lastDrawNanos >= intervalNanos) {
                    deltaToDraw = if (lastDrawNanos == 0L) {
                        0.0
                    } else {
                        (now - lastDrawNanos) / 1_000_000.0
                    }
                    lastDrawNanos = now
                }
            }
            val delta = deltaToDraw
            if (delta != null) {
                drawFrame(delta)
                delay(sleepMs)
            } else if (skipped) {
                delay(sleepMs)
            }
        }
    }

    Canvas(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .localizedDescription(pdshString(R.string.pdsh_bot_avatar_a11y)),
    ) {
        val current = renderState.value ?: return@Canvas
        val currentFrame = current.frame
        val currentLayers = current.layers
        val alpha = currentFrame.alpha.toFloat().coerceIn(0f, 1f)
        if (alpha <= 0.001f) return@Canvas

        val side = this.size.minDimension
        val target = side.roundToInt().coerceAtLeast(1)
        val pivot = Offset(
            x = side / 2f,
            y = side * (if (crowned) (340.0 / 448.0) else (320.0 / 416.0)).toFloat(),
        )
        val offsetX = (currentFrame.pose.offsetX * density.density).toFloat()
        val offsetY = (currentFrame.pose.offsetY * density.density).toFloat()

        withTransform({
            translate(offsetX + pivot.x, offsetY + pivot.y)
            rotate(currentFrame.pose.roll.toFloat())
            scale(currentFrame.pose.scaleX.toFloat(), currentFrame.pose.scaleY.toFloat())
            translate(-pivot.x, -pivot.y)
        }) {
            drawImage(
                image = currentLayers.base,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(target, target),
                alpha = alpha,
            )
            drawImage(
                image = currentLayers.face,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(target, target),
                alpha = alpha,
            )
        }
    }
}

private fun hasVisiblePoseDelta(
    previous: BotFishFrame,
    next: BotFishFrame,
    displayScale: Double,
): Boolean {
    if (abs(previous.alpha - next.alpha) >= 1.0 / 255.0) return true
    val sidePx = next.pixelSide.coerceAtLeast(1).toDouble()
    val prevPose = previous.pose
    val nextPose = next.pose
    if (abs(prevPose.offsetX - nextPose.offsetX) * displayScale >= 0.25) return true
    if (abs(prevPose.offsetY - nextPose.offsetY) * displayScale >= 0.25) return true
    if (abs(prevPose.roll - nextPose.roll) >= 0.05) return true
    if (abs(prevPose.scaleX - nextPose.scaleX) * sidePx >= 0.25) return true
    if (abs(prevPose.scaleY - nextPose.scaleY) * sidePx >= 0.25) return true
    return false
}
