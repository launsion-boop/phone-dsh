// D6: text parameters of DS components and SettingsChrome are localized at render time (i18n v1, README section 3.1).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.components.PdshBadge
import com.phonedsh.ui.components.PdshBanner
import com.phonedsh.ui.components.PdshBannerVariant
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.components.PdshIconButton
import com.phonedsh.ui.components.PdshListRow
import com.phonedsh.ui.components.PdshSection
import com.phonedsh.ui.components.PdshSwitch
import com.phonedsh.ui.components.PdshTextField
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupedRow
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A legacy Chinese constant handed to a DS component or a settings-chrome row renders English in
 * English mode and is untouched in Chinese mode; text that is not in the table (English copy, user
 * data such as a session or host name) passes through unchanged in both.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class PdshSinkLocalizationTest {
    @get:Rule
    val compose = createComposeRule()

    /** A user-chosen name that is not a catalog string. */
    private val userName = "周报小队"

    private fun everyString(): List<String> =
        compose.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node ->
                buildList {
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { add(it) }
                    node.config.getOrNull(SemanticsProperties.StateDescription)?.let { add(it) }
                    node.config.getOrNull(SemanticsProperties.Error)?.let { add(it) }
                }
            }

    private fun show(languageId: String, content: @Composable () -> Unit) {
        compose.setContent { PdshTheme(languageId = languageId) { Column { content() } } }
        compose.waitForIdle()
    }

    @Composable
    private fun everySink() {
        PdshListRow(title = UiStrings.SAVE, subtitle = UiStrings.CANCEL, value = UiStrings.RETRY)
        PdshListRow(title = userName)
        PdshSection(title = UiStrings.SETTINGS_NOTIFICATIONS, footnote = UiStrings.UNKNOWN) {}
        PdshBadge(text = UiStrings.SESSION_DELETE)
        PdshBanner(body = UiStrings.DISMISS, title = UiStrings.BACK, variant = PdshBannerVariant.Info)
        PdshButton(title = UiStrings.RENAME_SAVE, onClick = {})
        PdshIconButton(icon = PdshIcon.CHEVRON_LEFT, contentDescription = UiStrings.BACK, onClick = {})
        PdshSwitch(checked = true, onCheckedChange = {}, label = UiStrings.SETTINGS_BATTERY)
        PdshTextField(text = "", onTextChange = {}, label = UiStrings.RENAME_FIELD, placeholder = UiStrings.SESSION_SEARCH)
        SettingsGroupedRow(title = UiStrings.SETTINGS_ROW_ARCHIVED_SESSIONS, value = UiStrings.UNKNOWN, subtitle = userName)
        SettingsFootnoteRow(text = UiStrings.SETTINGS_UNKNOWN_HINT)
        SettingsSectionLabel(title = UiStrings.SETTINGS_BATTERY)
    }

    @Test
    fun `legacy constants render English in English mode and user data is untouched`() {
        show("en") { everySink() }
        val strings = everyString()
        val expected = listOf(
            "Save", "Cancel", "Retry", "Notifications", "Unknown", "Delete", "Close", "Back",
            "Archived sessions", "Battery optimization",
        )
        for (english in expected) {
            assertTrue("missing '$english' in $strings", strings.any { it.contains(english) })
        }
        assertEquals(2, compose.onAllNodesWithText(userName, useUnmergedTree = true).fetchSemanticsNodes().size)
        // Nothing but the user-data string may still contain Chinese.
        val chinese = strings.filter { text -> text.replace(userName, "").any { it.code in 0x4E00..0x9FFF } }
        assertEquals("Chinese left in English mode: $chinese", emptyList<String>(), chinese)
    }

    @Test
    fun `the same constants stay Chinese in Chinese mode`() {
        show("zh") { everySink() }
        val strings = everyString()
        for (zh in listOf("保存", "取消", "重试", "通知权限", "未知", "删除", "已归档会话")) {
            assertTrue("missing '$zh' in $strings", strings.any { it.contains(zh) })
        }
        assertEquals(2, compose.onAllNodesWithText(userName, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `English text passes through English mode unchanged`() {
        show("en") {
            PdshListRow(title = "Already English", subtitle = "Plain subtitle")
            PdshButton(title = "Get code", onClick = {})
        }
        val strings = everyString()
        assertTrue(strings.contains("Already English"))
        assertTrue(strings.contains("Plain subtitle"))
        assertTrue(strings.contains("Get code"))
    }
}
