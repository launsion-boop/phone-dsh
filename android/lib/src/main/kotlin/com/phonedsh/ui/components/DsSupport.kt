// Shared internals of the shared components.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
 * rotation, nothing that keeps drawing frames.
 */
@Composable
internal fun DsSpinner(tint: Color, tag: String, modifier: Modifier = Modifier, style: TextStyle = PdshDs.type.secondary) {
    if (rememberDsReducedMotion()) {
        Box(modifier.size(DsSize.iconSmall).testTag(tag), contentAlignment = Alignment.Center) {
            BasicText("…", style = style.copy(color = tint))
        }
    } else {
        CircularProgressIndicator(
            modifier = modifier.size(DsSize.iconSmall).testTag(tag),
            color = tint,
            strokeWidth = DsSpace.s2,
        )
    }
}
