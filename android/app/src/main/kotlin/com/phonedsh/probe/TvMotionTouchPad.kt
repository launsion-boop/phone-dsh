// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun TvMotionTouchPad(
    enabled: Boolean,
    height: Dp,
    padFeedback: String,
    languageId: String?,
    onGestureKey: (keyCode: Int, feedback: String) -> Unit,
) {
    val thresholdPx = with(LocalDensity.current) { 24.dp.toPx() }
    val haptic = LocalHapticFeedback.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(28.dp))
            .background(TvMotionPalette.Surface)
            .border(1.dp, TvMotionPalette.Border, RoundedCornerShape(28.dp))
            .alpha(if (enabled) 1f else 0.45f)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val start = down.position
                    var end = start
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        end = change.position
                        change.consume()
                        if (!change.pressed) break
                    }
                    val dx = end.x - start.x
                    val dy = end.y - start.y
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (abs(dx) < thresholdPx && abs(dy) < thresholdPx) {
                        onGestureKey(23, "OK")
                    } else if (abs(dx) > abs(dy)) {
                        if (dx > 0) onGestureKey(22, "▶") else onGestureKey(21, "◀")
                    } else {
                        if (dy > 0) onGestureKey(20, "▼") else onGestureKey(19, "▲")
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (padFeedback.isNotEmpty()) {
                BasicText(
                    text = padFeedback,
                    style = TextStyle(
                        color = Color.White.copy(alpha = 0.88f),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            } else {
                BasicText(
                    text = TvMotionStrings.touchpadHint(languageId),
                    style = TextStyle(color = Color.White.copy(alpha = 0.36f), fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

@Composable
internal fun TvAdbScreenTab(
    state: TvAdbRemoteUiState,
    languageId: String?,
    onCapture: () -> Unit,
    onToggleAutoRefresh: () -> Unit,
    onTap: (Double, Double) -> Unit,
    onSwipe: (Double, Double, Double, Double, Int) -> Unit,
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var rippleRatio by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    LaunchedEffect(rippleRatio) {
        if (rippleRatio != null) {
            delay(420)
            rippleRatio = null
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF22293A))
                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(10.dp))
                    .clickable(enabled = state.host.isNotBlank() && !state.screenshotLoading) { onCapture() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                BasicText(
                    text = if (state.screenshotLoading) {
                        TvMotionStrings.capturingScreenShort(languageId)
                    } else {
                        TvMotionStrings.refreshScreen(languageId)
                    },
                    style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (state.autoRefresh) Color(0xFF408FF5) else Color(0xFF22293A))
                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(10.dp))
                    .clickable(enabled = state.host.isNotBlank()) { onToggleAutoRefresh() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                BasicText(
                    text = if (state.autoRefresh) {
                        TvMotionStrings.autoRefreshOn(languageId)
                    } else {
                        TvMotionStrings.autoRefresh(languageId)
                    },
                    style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            if (state.screenWidth > 0 && state.screenHeight > 0) {
                BasicText(
                    text = "${state.screenWidth} × ${state.screenHeight}",
                    style = TextStyle(color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp, fontFamily = FontFamily.Monospace),
                )
            }
        }

        val bitmap = state.screenshotBitmap
        val ratio = if (bitmap != null && bitmap.height > 0) {
            (bitmap.width.toFloat() / bitmap.height.toFloat()).coerceIn(0.45f, 2.4f)
        } else {
            16f / 9f
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(ratio)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF171C28))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(16.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(bitmap, boxSize) {
                    if (bitmap == null || boxSize.width <= 0 || boxSize.height <= 0) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val startPos = down.position
                        val startTime = SystemClock.uptimeMillis()
                        var endPos = startPos
                        var completed = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            endPos = change.position
                            if (change.isConsumed && !change.pressed) break
                            change.consume()
                            if (!change.pressed) {
                                completed = true
                                break
                            }
                        }
                        if (!completed) return@awaitEachGesture
                        val x1 = (startPos.x / boxSize.width.toFloat()).toDouble().coerceIn(0.0, 1.0)
                        val y1 = (startPos.y / boxSize.height.toFloat()).toDouble().coerceIn(0.0, 1.0)
                        val x2 = (endPos.x / boxSize.width.toFloat()).toDouble().coerceIn(0.0, 1.0)
                        val y2 = (endPos.y / boxSize.height.toFloat()).toDouble().coerceIn(0.0, 1.0)
                        val dist = hypot(x2 - x1, y2 - y1)
                        if (dist < 0.03) {
                            rippleRatio = x2 to y2
                            onTap(x2, y2)
                        } else {
                            val dur = (SystemClock.uptimeMillis() - startTime).toInt().coerceIn(120, 800)
                            onSwipe(x1, y1, x2, y2, dur)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = TvMotionStrings.liveScreenContentDesc(languageId),
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
                rippleRatio?.let { (rx, ry) ->
                    if (boxSize.width > 0 && boxSize.height > 0) {
                        val ringPx = with(LocalDensity.current) { 30.dp.toPx() }
                        val ox = (rx * boxSize.width - ringPx / 2f).roundToInt()
                        val oy = (ry * boxSize.height - ringPx / 2f).roundToInt()
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset { IntOffset(ox, oy) }
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(0x44408FF5))
                                .border(2.dp, Color(0xFF408FF5), CircleShape),
                        )
                    }
                }
            } else if (state.screenshotLoading) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = Color(0xFF408FF5))
                    BasicText(
                        text = TvMotionStrings.capturingTvScreen(languageId),
                        style = TextStyle(color = Color.White.copy(alpha = 0.65f), fontSize = 12.5.sp),
                    )
                }
            } else {
                BasicText(
                    text = if (state.connected) {
                        TvMotionStrings.screenConnectedPrompt(languageId)
                    } else {
                        TvMotionStrings.screenDisconnectedPrompt(languageId)
                    },
                    style = TextStyle(color = Color.White.copy(alpha = 0.55f), fontSize = 12.5.sp, textAlign = TextAlign.Center),
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }

        BasicText(
            text = TvMotionStrings.screenGestureHint(languageId),
            style = TextStyle(color = Color.White.copy(alpha = 0.5f), fontSize = 12.sp, textAlign = TextAlign.Center),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
