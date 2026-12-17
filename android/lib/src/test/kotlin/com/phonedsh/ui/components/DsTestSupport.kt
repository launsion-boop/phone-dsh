// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.phonedsh.ui.theme.PdshTheme

internal fun ComposeContentTestRule.setThemed(dark: Boolean = false, content: @Composable () -> Unit) {
    setContent { PdshTheme(darkTheme = dark, languageId = "en") { content() } }
}
