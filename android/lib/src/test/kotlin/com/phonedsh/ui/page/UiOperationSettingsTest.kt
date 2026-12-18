// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class UiOperationSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `model service tabs expose all four tabs including UI 操作`() {
        val selected = mutableStateOf(ModelServiceKind.CHAT)
        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelServiceTabs(selected = selected.value, onSelect = { selected.value = it })
            }
        }
        compose.onNodeWithTag(VoiceServiceTags.TAB_PREFIX + "chat").assertIsDisplayed()
        compose.onNodeWithTag(VoiceServiceTags.TAB_PREFIX + "asr").assertIsDisplayed()
        compose.onNodeWithTag(VoiceServiceTags.TAB_PREFIX + "tts").assertIsDisplayed()
        compose.onNodeWithTag(VoiceServiceTags.TAB_PREFIX + "ui_action").performClick()
        assertEquals(ModelServiceKind.UI_ACTION, selected.value)
    }

    @Test
    fun `UI 操作 tab edits vision endpoint, saves, tests and opens Android accessibility settings`() {
        val actions = mutableListOf<PdshHostAction>()
        compose.setContent {
            PdshTheme(languageId = "zh") {
                VoiceServicePage(
                    kind = ModelServiceKind.UI_ACTION,
                    facts = VoiceServiceFacts(
                        ui = UiOperationFacts(
                            baseUrl = "",
                            model = UiOperationFacts.DEFAULT_MODEL,
                            hasKey = false,
                            accessibilityEnabled = false,
                            apiSupported = true,
                        ),
                    ),
                    onBack = {},
                    onAction = { actions += it },
                    tabs = { ModelServiceTabs(ModelServiceKind.UI_ACTION) {} },
                )
            }
        }

        // Entering the tab refreshes live AccessibilityService state.
        assertTrue(actions.any { it == PdshHostAction.RefreshUiOperation })

        compose.onNodeWithTag(VoiceServiceTags.UI_URL).performTextInput("https://vision.example.com/v1")
        compose.onNodeWithTag(VoiceServiceTags.UI_KEY).performTextInput("sk-vision-secret-1234")
        compose.onNodeWithTag(VoiceServiceTags.UI_MODEL).performClick()
        compose.onNodeWithText("minicpm-ocr · OCR").performClick()

        compose.onNodeWithTag(VoiceServiceTags.UI_SAVE).performClick()
        compose.waitForIdle()
        val save = actions.filterIsInstance<PdshHostAction.SaveUiOperation>().single()
        assertEquals("https://vision.example.com/v1", save.baseUrl)
        assertEquals("minicpm-ocr", save.model)
        assertEquals("sk-vision-secret-1234", save.apiKey)
        assertFalse(save.clearKey)
        assertFalse("key must never appear in toString()", save.toString().contains("sk-vision-secret"))

        // Accessibility card shows 未开启 and opens system accessibility settings.
        compose.onNodeWithTag(VoiceServiceTags.UI_ACCESSIBILITY_STATUS).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("未开启").assertIsDisplayed()
        compose.onNodeWithTag(VoiceServiceTags.UI_ACCESSIBILITY_OPEN).performScrollTo().performClick()
        assertTrue(actions.any { it == PdshHostAction.OpenAccessibilitySettings })
    }

    @Test
    fun `UI 操作 tab shows 已开启 when AccessibilityService is connected and offers key deletion`() {
        val actions = mutableListOf<PdshHostAction>()
        compose.setContent {
            PdshTheme(languageId = "zh") {
                VoiceServicePage(
                    kind = ModelServiceKind.UI_ACTION,
                    facts = VoiceServiceFacts(
                        ui = UiOperationFacts(
                            baseUrl = "https://vision.example.com/v1",
                            model = "ui-venus-2-9b",
                            hasKey = true,
                            accessibilityEnabled = true,
                            apiSupported = true,
                        ),
                    ),
                    onBack = {},
                    onAction = { actions += it },
                    tabs = { ModelServiceTabs(ModelServiceKind.UI_ACTION) {} },
                )
            }
        }

        compose.onNodeWithTag(VoiceServiceTags.UI_ACCESSIBILITY_STATUS).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已开启").assertIsDisplayed()

        compose.onNodeWithTag(VoiceServiceTags.MORE).performClick()
        compose.onNodeWithTag(VoiceServiceTags.CLEAR_KEY).performClick()
        compose.waitForIdle()
        val clear = actions.filterIsInstance<PdshHostAction.SaveUiOperation>().single()
        assertTrue(clear.clearKey)
    }
}
