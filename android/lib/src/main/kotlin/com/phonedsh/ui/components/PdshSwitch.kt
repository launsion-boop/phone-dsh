// PdshSwitch: the on/off control.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.layout.Box
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.phonedsh.ui.surface.SettingsSwitch

/**
 * A stand-alone switch. The track and thumb are drawn by the single legacy
 * implementation (`SettingsSwitch`, the baseline's 63 x 29.67 control); this
 * wrapper adds the tappable box and the semantics.
 *
 * Spec:
 * - Purpose: an immediate boolean setting. Inside a list use
 *   `PdshListRow(variant = Toggle)` (the row is the target); use this only
 *   where no row exists (a card header, a sheet).
 * - Anatomy: track + thumb inside a box of at least `touchTarget` x `touchTarget`.
 * - States: off, on, disabled (track dimmed by `SettingsSwitch`). No loading
 *   state: a switch whose result is pending stays at the host-reported value.
 * - Accessibility: Role.Switch with on/off state; [label] is the spoken name
 *   and is required, because a bare switch has no text of its own.
 * - Known gap: off-track `border.list` and the on-track green do not reach the
 *   3:1 non-text contrast against `surface.card`; that is
 *   the baseline's drawn look (spec gap reported with this change).
 */
@Composable
public fun PdshSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    label: String,
    modifier: Modifier = Modifier,
    isEnabled: Boolean = true,
) {
    val spokenLabel = pdshLocalize(label)
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = DsSize.touchTarget, minHeight = DsSize.touchTarget)
            .then(
                if (onCheckedChange != null) {
                    Modifier.toggleable(
                        value = checked,
                        enabled = isEnabled,
                        role = Role.Switch,
                        onValueChange = onCheckedChange,
                    )
                } else {
                    Modifier
                },
            )
            .semantics(mergeDescendants = true) { contentDescription = spokenLabel },
        contentAlignment = Alignment.Center,
    ) {
        SettingsSwitch(
            checked = checked,
            enabled = isEnabled,
            modifier = Modifier.testTag(PdshDsTags.SWITCH_TRACK),
        )
    }
}
