// PdshIconButton: the single icon-only button.
// SPDX-License-Identifier: MIT
//
// `PdshIconButtonFrame` is the one place a clipped, clickable, described icon
// target is built. The older `surface.PdshIconButton` slot primitive delegates
// to it, so there is a single implementation of "clip before clickable".
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

public enum class PdshIconButtonVariant { Plain, Filled, Primary }

/** `Small` is 36 with an 18 icon; `Large` is 44 with a 22 icon. */
public enum class PdshIconButtonSize { Small, Large }

/**
 * The clip -> clickable -> semantics chain every icon button shares. [size] null
 * leaves measurement to the caller (the legacy primitive's behaviour).
 */
@Composable
internal fun PdshIconButtonFrame(
    onClick: () -> Unit,
    modifier: Modifier,
    size: Dp?,
    shape: Shape,
    enabled: Boolean,
    contentDescription: String?,
    contentAlignment: Alignment,
    content: @Composable BoxScope.() -> Unit,
) {
    val spokenDescription = contentDescription?.let { pdshLocalize(it) }
    Box(
        modifier = modifier
            .then(if (size != null) Modifier.size(size) else Modifier)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (spokenDescription != null) {
                    Modifier.semantics { this.contentDescription = spokenDescription }
                } else {
                    Modifier
                },
            ),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * An icon-only button. [contentDescription] is required: an icon button with no
 * spoken label is not accepted by this API. The tappable area is always at least
 * 44 (`Small` is a 36 visual inside a 44 box). `isLoading` swaps the icon for a
 * spinner without changing size and blocks clicks.
 */
@Composable
public fun PdshIconButton(
    icon: PdshIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PdshIconButtonVariant = PdshIconButtonVariant.Plain,
    size: PdshIconButtonSize = PdshIconButtonSize.Large,
    isEnabled: Boolean = true,
    isLoading: Boolean = false,
) {
    val colors = PdshDs.colors
    val ink = variant.ink(colors)
    PdshIconButton(
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        variant = variant,
        size = size,
        isEnabled = isEnabled,
        isLoading = isLoading,
    ) {
        if (isLoading) {
            DsSpinner(tint = ink, tag = PdshDsTags.ICON_BUTTON_SPINNER)
        } else {
            PdshIconView(icon, size.iconSize, ink, null)
        }
    }
}

/** Slot overload for glyphs that are not a registered [PdshIcon] (a drawn back chevron, a count). */
@Composable
public fun PdshIconButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PdshIconButtonVariant = PdshIconButtonVariant.Plain,
    size: PdshIconButtonSize = PdshIconButtonSize.Large,
    isEnabled: Boolean = true,
    isLoading: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = PdshDs.colors
    val visual = size.diameter
    val fill = variant.fill(colors)
    Box(
        modifier = modifier.size(maxOf(visual, DsSize.touchTarget)),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconButtonFrame(
            onClick = onClick,
            modifier = Modifier
                .alpha(if (isEnabled) 1f else DsOpacity.disabled)
                .background(fill, CircleShape),
            size = visual,
            shape = CircleShape,
            enabled = isEnabled && !isLoading,
            contentDescription = contentDescription,
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

internal val PdshIconButtonSize.diameter: Dp
    get() = when (this) {
        PdshIconButtonSize.Small -> DsSize.iconButtonSmall
        PdshIconButtonSize.Large -> DsSize.iconButtonLarge
    }

internal val PdshIconButtonSize.iconSize: Dp
    get() = when (this) {
        PdshIconButtonSize.Small -> DsSize.iconSmall
        PdshIconButtonSize.Large -> DsSize.iconLarge
    }

private fun PdshIconButtonVariant.fill(colors: DsColors): Color = when (this) {
    PdshIconButtonVariant.Plain -> Color.Transparent
    PdshIconButtonVariant.Filled -> colors.surfaceMuted
    PdshIconButtonVariant.Primary -> colors.fillPrimary
}

private fun PdshIconButtonVariant.ink(colors: DsColors): Color = when (this) {
    PdshIconButtonVariant.Plain, PdshIconButtonVariant.Filled -> colors.textPrimary
    PdshIconButtonVariant.Primary -> colors.inkOnPrimary
}
