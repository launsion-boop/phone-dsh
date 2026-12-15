// Semantics helpers that localize accessibility text at render time (i18n v1, README section 4 rule 6).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * Sets the accessibility description to [description] after the compatibility bridge has
 * translated it (idempotent: English text and user data pass through unchanged).
 *
 * Use it instead of `semantics { contentDescription = UiStrings.X }`; the semantics lambda is
 * not composable, so the locale-dependent lookup has to happen before it.
 */
@Composable
public fun Modifier.localizedDescription(description: String): Modifier {
    val spoken = pdshLocalize(description)
    return semantics { contentDescription = spoken }
}

/**
 * Localizes a line that a state builder joined from separately translatable parts
 * (`"<phrase> · <detail>"`): each part goes through the bridge on its own, so a user-data
 * detail such as a file name passes through unchanged while the phrase translates.
 */
@Composable
public fun pdshLocalizeJoined(text: String, separator: String = " · "): String {
    if (!text.contains(separator)) return pdshLocalize(text)
    return text.split(separator).map { pdshLocalize(it) }.joinToString(separator)
}

/**
 * The drawer scrim's accessibility label. It lives with the bridge (not in a page) so the Chinese
 * text stays out of page code; English comes from the bridge table, and no resource lookup is
 * needed, so host unit tests that run without Android resources still compose the drawer.
 */
internal const val DRAWER_DISMISS_LABEL: String = "关闭抽屉"
