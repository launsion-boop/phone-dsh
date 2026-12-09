// Shared floating-surface and icon button primitives (BUG-AND-702).
// SPDX-License-Identifier: MIT
//
// Mirrors iOS `HomeFloatingSurfaceButtonStyle<S>` and enforces strict
// `.clip(shape)` before `.clickable(...)` so the root `PdshPressIndication`
// 6% overlay always follows circular/capsule contours instead of overflowing
// into a rectangular press block.
package com.phonedsh.ui.surface

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.theme.LocalUiTokens

/**
 * Floating surface button (`tokens.colors.surface` + `tokens.shadow.floating*`)
 * clipped cleanly to [shape] before attaching `.clickable(...)`.
 */
@Composable
public fun PdshFloatingSurfaceButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    enabled: Boolean = true,
    contentDescription: String? = null,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val tokens = LocalUiTokens.current
    val shadowColor = Color.Black.copy(alpha = tokens.shadow.floatingOpacity)
    Box(
        modifier = modifier
            .shadow(
                elevation = tokens.shadow.floatingRadius,
                shape = shape,
                clip = false,
                ambientColor = shadowColor,
                spotColor = shadowColor,
            )
            .clip(shape)
            .background(tokens.colors.surface, shape)
            .border(tokens.stroke.hairline, tokens.colors.borderList, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * Borderless icon button that always clips to [shape] before `.clickable(...)`
 * so press feedback matches circular/capsule geometry.
 */
@Composable
public fun PdshIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp? = null,
    shape: Shape = CircleShape,
    enabled: Boolean = true,
    contentDescription: String? = null,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .then(if (size != null) Modifier.size(size) else Modifier)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
        contentAlignment = contentAlignment,
        content = content,
    )
}
