// PdshAvatar: hardware avatar, fish slot or monogram.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.layout.Box
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.icon.HardwareAvatar
import com.phonedsh.ui.icon.HardwareAvatarBrand
import com.phonedsh.ui.icon.HardwareAvatarSpec

/** Token-backed avatar sizes (`geometry.dsAvatar*`). */
public enum class PdshAvatarSize {
    Small, Medium, Large,

    /** 76: a device Bot's hardware avatar on its empty chat (iOS `BotChatPage.swift:1023`). */
    Hero;

    public val dp: Dp
        get() = when (this) {
            Small -> DsSize.avatarSmall
            Medium -> DsSize.avatarMedium
            Large -> DsSize.avatarLarge
            Hero -> DsSize.avatarHero
        }
}

/** What an avatar shows. */
public sealed interface PdshAvatarContent {
    /** A device's official mark (or its default/monogram fallback). */
    public data class Hardware(public val spec: HardwareAvatarSpec) : PdshAvatarContent

    /** The Bot fish (or any art): drawn by [slot] at the requested size. */
    public class Fish(public val slot: @Composable (Dp) -> Unit) : PdshAvatarContent

    /** Initials on a deterministic palette chosen from [seed] (the hardware monogram badge). */
    public data class Monogram(public val text: String, public val seed: String = text) : PdshAvatarContent
}

/**
 * A round (or hardware rounded-square when [circular] is false) avatar.
 *
 * Spec:
 * - Single implementation per kind: `HardwareAvatar` draws Hardware and
 *   Monogram (its palette is theme-independent brand art); the fish is
 *   supplied by the caller's `BotFishView` through the slot, so this layer
 *   does not depend on the bot package and the fish keeps its own frame clock
 *   and reduced-motion handling.
 * - Sizes: Small 28, Medium 32, Large 96 (tokens). The avatar is not an
 *   interactive element; make a tappable avatar a `PdshIconButton`/row.
 * - Accessibility: with [contentDescription] the avatar is an image node;
 *   without, it is decorative (hidden), which is right inside a row whose
 *   title already names the device.
 */
@Composable
public fun PdshAvatar(
    content: PdshAvatarContent,
    modifier: Modifier = Modifier,
    size: PdshAvatarSize = PdshAvatarSize.Medium,
    circular: Boolean = true,
    contentDescription: String? = null,
) {
    val spokenDescription = contentDescription?.let { pdshLocalize(it) }
    val semanticsModifier = if (spokenDescription != null) {
        Modifier.semantics {
            this.contentDescription = spokenDescription
            role = Role.Image
        }
    } else {
        Modifier.clearAndSetSemantics {}
    }
    Box(modifier = modifier.size(size.dp).then(semanticsModifier), contentAlignment = Alignment.Center) {
        when (content) {
            is PdshAvatarContent.Hardware -> HardwareAvatar(content.spec, size.dp, circular = circular)
            is PdshAvatarContent.Monogram -> HardwareAvatar(
                spec = HardwareAvatarSpec(HardwareAvatarBrand.MONOGRAM, content.text, content.text, content.seed),
                size = size.dp,
                modifier = Modifier.testTag(PdshDsTags.AVATAR_MONOGRAM),
                circular = circular,
            )
            is PdshAvatarContent.Fish -> Box(
                Modifier.size(size.dp).clip(CircleShape).testTag(PdshDsTags.AVATAR_FISH),
                contentAlignment = Alignment.Center,
            ) { content.slot(size.dp) }
        }
    }
}
