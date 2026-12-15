// 新会话默认权限页。
// SPDX-License-Identifier: MIT
//
// Pilot page of design system v1 (pattern P1, settings sub-page): built only from
// `com.phonedsh.ui.ds` components and roles, with no raw dp/sp/colour/shape.
package com.phonedsh.ui.page

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.ds.DsSize
import com.phonedsh.ui.ds.PdshBanner
import com.phonedsh.ui.ds.PdshBannerVariant
import com.phonedsh.ui.ds.PdshDs
import com.phonedsh.ui.ds.PdshListRow
import com.phonedsh.ui.ds.PdshListRowVariant
import com.phonedsh.ui.ds.PdshPage
import com.phonedsh.ui.ds.PdshSection
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

/** Preset choices for future sessions; an unread current value leaves all choices unselected. */
@Composable
public fun PermissionDefaultsPage(
    state: PermissionDefaultsState,
    onSelect: ((PermissionTier) -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    val selectedLabel = pdshText("已选择", "Selected")
    PdshPage(
        title = pdshLocalize(UiStrings.PERMISSION_DEFAULTS_TITLE),
        onBack = onBack,
        embedded = embedded,
        modifier = modifier,
        rootTag = PERMISSION_DEFAULTS_PAGE_TAG,
    ) {
        state.statusMessage?.let { message ->
            // A read/write failure has no retry callback on this page, so it is a
            // warning banner rather than a Danger one (which must carry a retry).
            PdshBanner(
                body = message,
                variant = if (state.failure != null) PdshBannerVariant.Warning else PdshBannerVariant.Info,
                modifier = Modifier.testTag(PERMISSION_DEFAULTS_STATUS_TAG),
            )
        }
        PdshSection(
            title = pdshText("默认权限", "Default permission"),
            footnoteTag = PERMISSION_DEFAULTS_NOTE_TAG,
            footnote = pdshLocalize(
                UiStrings.settingsNativeText(
                    state.languageId,
                    UiStrings.PERMISSION_DEFAULTS_NOTE,
                    UiStrings.PERMISSION_DEFAULTS_SCOPE_EN,
                ),
            ),
        ) {
            state.options.forEachIndexed { index, option ->
                PdshListRow(
                    title = option.title,
                    variant = PdshListRowVariant.Custom,
                    isEnabled = onSelect != null && state.writable && !state.busy && option.enabled,
                    onClick = onSelect?.let { callback -> ({ callback(option.tier) }) },
                    role = Role.RadioButton,
                    stateDescription = if (option.selected) selectedLabel else null,
                    dividerBelow = index != state.options.lastIndex,
                    trailing = {
                        if (option.selected) {
                            PdshIconView(PdshIcon.CHECK, DsSize.iconLarge, PdshDs.colors.textPrimary, selectedLabel)
                        }
                    },
                    modifier = Modifier.testTag("$PERMISSION_DEFAULTS_OPTION_PREFIX${option.tier.name}"),
                )
            }
        }
    }
}

internal const val PERMISSION_DEFAULTS_PAGE_TAG: String = "pdsh.settings.permission-defaults"
internal const val PERMISSION_DEFAULTS_NOTE_TAG: String = "pdsh.settings.permission-defaults.note"
internal const val PERMISSION_DEFAULTS_STATUS_TAG: String = "pdsh.settings.permission-defaults.status"
internal const val PERMISSION_DEFAULTS_OPTION_PREFIX: String = "pdsh.settings.permission-defaults.option."
