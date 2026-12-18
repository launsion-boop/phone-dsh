// Shared internals of the shared components.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle

/**
 * "reduce motion" is the platform animator duration scale
 * reaching zero (the same single input `PdshDisclosure` reads).
 */
@Composable
internal fun rememberDsReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

/**
 * The in-place progress mark. Under reduced motion it is a static ellipsis: no
 * rotation, nothing that keeps drawing frames. Otherwise renders a constant
 * 270° rotating arc so it never collapses to a 1–2px dot at cycle troughs.
 */
@Composable
internal fun DsSpinner(tint: Color, tag: String, modifier: Modifier = Modifier, style: TextStyle = PdshDs.type.secondary) {
    if (rememberDsReducedMotion()) {
        Box(modifier.size(DsSize.iconSmall).testTag(tag), contentAlignment = Alignment.Center) {
            BasicText("…", style = style.copy(color = tint))
        }
    } else {
        val transition = rememberInfiniteTransition(label = "ds-spinner")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "ds-spinner-angle",
        )
        Canvas(modifier = modifier.size(DsSize.iconSmall).testTag(tag)) {
            val strokePx = DsSpace.s2.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = tint.copy(alpha = 0.22f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx),
            )
            drawArc(
                color = tint,
                startAngle = angle - 90f,
                sweepAngle = 240f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
    }
}
