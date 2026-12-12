// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the one toast style (iOS `HomeToast.swift`): a short
// line in a capsule at the top that leaves on its own. Pages call
// [PdshToastCenter.show] and draw [PdshToastHost] once over their content.
package com.phonedsh.ui.surface

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.ToastMetrics
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import kotlinx.coroutines.delay

public object PdshToastCenter {
    public data class Toast(val id: Long, val text: String, val failed: Boolean, val busy: Boolean)

    public var current: Toast? by mutableStateOf(null)
        private set
    private var next = 0L

    /** Shows [text] for two seconds; a busy toast stays until replaced or cleared. */
    public fun show(text: String, failed: Boolean = false, busy: Boolean = false) {
        current = Toast(++next, text, failed, busy)
    }

    public fun clear() {
        current = null
    }

    internal fun expire(id: Long) {
        if (current?.id == id) current = null
    }
}

public const val PDSH_TOAST_TAG: String = "pdsh.toast"

/** Draws the toast over the parent `Box`, at its top. */
@Composable
public fun PdshToastHost(modifier: Modifier = Modifier) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val toast = PdshToastCenter.current
    LaunchedEffect(toast?.id) {
        val shown = toast ?: return@LaunchedEffect
        if (!shown.busy) {
            delay(ToastMetrics.DURATION_MS)
            PdshToastCenter.expire(shown.id)
        }
    }
    Box(modifier.fillMaxWidth().padding(horizontal = ToastMetrics.outerInset, vertical = ToastMetrics.topInset), contentAlignment = Alignment.TopCenter) {
        AnimatedVisibility(
            visible = toast != null,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
        ) {
            val shown = toast ?: return@AnimatedVisibility
            val capsule = RoundedCornerShape(percent = 50)
            Row(
                modifier = Modifier
                    .shadow(ToastMetrics.shadow, capsule)
                    .background(tokens.colors.surface, capsule)
                    .border(tokens.stroke.hairline, tokens.colors.borderList, capsule)
                    .heightIn(min = ToastMetrics.minHeight)
                    .padding(horizontal = ToastMetrics.innerInset)
                    .testTag(PDSH_TOAST_TAG),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ToastMetrics.gap),
            ) {
                if (!shown.busy) {
                    PdshIconView(
                        if (shown.failed) PdshIcon.INFO else PdshIcon.CHECK,
                        ToastMetrics.icon,
                        if (shown.failed) tokens.colors.danger else tokens.colors.success,
                        null,
                    )
                }
                BasicText(
                    text = shown.text,
                    style = type.body.copy(fontSize = ToastMetrics.textSize, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
                    maxLines = 2,
                )
            }
        }
    }
}
