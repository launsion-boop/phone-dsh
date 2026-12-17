// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshTextFieldTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `empty field shows a single line ellipsised placeholder under its visible label`() {
        compose.setThemed { PdshTextField("", {}, placeholder = "Phone number", label = "Phone") }
        compose.onNodeWithTag(PdshDsTags.FIELD_PLACEHOLDER).assertTextEquals("Phone number")
        compose.onNodeWithTag(PdshDsTags.FIELD_LABEL).assertTextEquals("Phone")
    }

    @Test
    fun `an external label stands in for the visible one`() {
        compose.setThemed { PdshTextField("", {}, placeholder = "Phone number", labelledExternally = true) }
        compose.onNodeWithTag(PdshDsTags.FIELD_LABEL, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Phone number")),
        )
    }

    @Test
    fun `a field with neither a visible label nor an external label is rejected`() {
        val error = assertThrows(Throwable::class.java) {
            compose.setThemed { PdshTextField("", {}, placeholder = "Only a placeholder") }
            compose.waitForIdle()
        }
        assertTrue(generateSequence(error) { it.cause }.any { it.message?.contains("visible label") == true })
    }

    @Test
    fun `typing reports text and hides the placeholder`() {
        var text by mutableStateOf("")
        compose.setThemed { PdshTextField(text, { text = it }, placeholder = "P", label = "Name") }
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).performTextInput("abc")
        compose.runOnIdle { assertEquals("abc", text) }
        compose.onNodeWithTag(PdshDsTags.FIELD_PLACEHOLDER).assertDoesNotExist()
    }

    @Test
    fun `label is the spoken name`() {
        compose.setThemed { PdshTextField("", {}, placeholder = "P", label = "Name") }
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Name")),
        )
    }

    @Test
    fun `error replaces helper, is announced and marks the field`() {
        var error by mutableStateOf<String?>(null)
        compose.setThemed { PdshTextField("x", {}, placeholder = "P", label = "L", helper = "Helps", error = error) }
        compose.onNodeWithTag(PdshDsTags.FIELD_HELPER).assertTextEquals("Helps")
        compose.onNodeWithTag(PdshDsTags.FIELD_ERROR).assertDoesNotExist()
        error = "Bad"
        compose.waitForIdle()
        compose.onNodeWithTag(PdshDsTags.FIELD_HELPER).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.FIELD_ERROR).assertTextEquals("Bad")
        compose.onNodeWithTag(PdshDsTags.FIELD_ERROR).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    @Test
    fun `secure field masks the draft marks a password and toggles visibility`() {
        compose.setThemed { PdshTextField("secret", {}, placeholder = "Key", label = "Key", keyboard = PdshKeyboard.Password) }
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(
            SemanticsMatcher("masked") { node ->
                val shown = node.config.getOrNull(SemanticsProperties.EditableText)?.text
                shown != null && shown.isNotEmpty() && shown.all { it != 's' }
            },
        )
        compose.onNodeWithTag(PdshDsTags.FIELD_SECURE_TOGGLE).assertExists().performClick()
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assert(
            SemanticsMatcher("revealed") { it.config.getOrNull(SemanticsProperties.EditableText) == AnnotatedString("secret") },
        )
    }

    @Test
    fun `plain field has no secure toggle and a trailing action renders and is a 48 touch target`() {
        var tapped = 0
        compose.setThemed {
            PdshTextField(
                "", {}, placeholder = "P", label = "L",
                trailingAction = {
                    PdshButton("Get Code", { tapped++ }, size = PdshButtonSize.Inline, fullWidth = false, modifier = Modifier.testTag("get"))
                },
            )
        }
        compose.onNodeWithTag(PdshDsTags.FIELD_SECURE_TOGGLE).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.FIELD_TRAILING).assertExists()
        compose.onNodeWithTag("get").assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f)).performClick()
        compose.runOnIdle { assertEquals(1, tapped) }
    }

    @Test
    fun `the secure toggle is a 48 touch target`() {
        compose.setThemed { PdshTextField("s", {}, placeholder = "P", label = "L", isSecure = true) }
        compose.onNodeWithTag(PdshDsTags.FIELD_SECURE_TOGGLE).assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
    }

    @Test
    fun `disabled field refuses input in dark mode`() {
        compose.setThemed(dark = true) { PdshTextField("locked", {}, placeholder = "P", label = "L", isEnabled = false) }
        compose.onNodeWithTag(PdshDsTags.FIELD_INPUT).assertIsNotEnabled()
    }
}
