// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshListRowTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `navigation row shows value and chevron and clicks`() {
        var clicks = 0
        compose.setThemed {
            PdshListRow("Network", subtitle = "Sub", value = "Wi-Fi", onClick = { clicks++ }, modifier = Modifier.testTag("row"))
        }
        compose.onNodeWithTag(PdshDsTags.ROW_TITLE, useUnmergedTree = true).assertTextEquals("Network")
        compose.onNodeWithTag(PdshDsTags.ROW_SUBTITLE, useUnmergedTree = true).assertTextEquals("Sub")
        compose.onNodeWithTag(PdshDsTags.ROW_VALUE, useUnmergedTree = true).assertTextEquals("Wi-Fi")
        compose.onNodeWithTag(PdshDsTags.ROW_CHEVRON, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("row").assertHasClickAction().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun `row is one accessibility node that reads title subtitle and value`() {
        compose.setThemed {
            PdshListRow("Network", subtitle = "Sub", value = "Wi-Fi", onClick = {}, modifier = Modifier.testTag("row"))
        }
        compose.onNodeWithTag("row").assert(
            SemanticsMatcher("merged text") { node ->
                val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: ""
                text.contains("Network") && text.contains("Sub") && text.contains("Wi-Fi")
            },
        )
    }

    @Test
    fun `value row without a handler is read only`() {
        compose.setThemed { PdshListRow("Version", variant = PdshListRowVariant.Value, value = "1.0", modifier = Modifier.testTag("row")) }
        compose.onNodeWithTag(PdshDsTags.ROW_VALUE, useUnmergedTree = true).assertTextEquals("1.0")
        compose.onNodeWithTag(PdshDsTags.ROW_CHEVRON, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("row").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
    }

    @Test
    fun `toggle row flips by tapping the whole row and exposes switch state`() {
        var on by mutableStateOf(false)
        compose.setThemed {
            PdshListRow("Notify", variant = PdshListRowVariant.Toggle, checked = on, onCheckedChange = { on = it }, modifier = Modifier.testTag("row"))
        }
        compose.onNodeWithTag("row").assertIsOff().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        compose.onNodeWithTag("row").performClick()
        compose.onNodeWithTag("row").assertIsOn()
        compose.runOnIdle { assertEquals(true, on) }
    }

    @Test
    fun `action row clicks and destructive variant renders`() {
        var clicks = 0
        compose.setThemed {
            PdshListRow("Sign Out", variant = PdshListRowVariant.Action, isDestructive = true, onClick = { clicks++ }, modifier = Modifier.testTag("row"))
        }
        compose.onNodeWithTag("row").performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
        compose.onNodeWithTag(PdshDsTags.ROW_CHEVRON, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `disabled row does not click and reports not enabled`() {
        var clicks = 0
        compose.setThemed { PdshListRow("Locked", isEnabled = false, onClick = { clicks++ }, modifier = Modifier.testTag("row")) }
        compose.onNodeWithTag("row").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, clicks) }
    }

    @Test
    fun `custom row hosts its trailing content and carries role and state`() {
        compose.setThemed {
            PdshListRow(
                "Choice", variant = PdshListRowVariant.Custom, onClick = {}, role = Role.RadioButton, stateDescription = "Selected",
                trailing = { PdshBadge("New", modifier = Modifier.testTag("badge")) }, modifier = Modifier.testTag("row"),
            )
        }
        compose.onNodeWithTag("badge", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("row")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Selected"))
    }

    @Test
    fun `compact row may be shorter than the default and the divider is drawn when asked`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshListRow("A", variant = PdshListRowVariant.Value, compact = true, dividerBelow = true, modifier = Modifier.testTag("a"))
                PdshListRow("B", variant = PdshListRowVariant.Value, modifier = Modifier.testTag("b"))
            }
        }
        compose.onNodeWithTag("a").assertHeightIsAtLeast(44.dp)
        compose.onNodeWithTag(PdshDsTags.DIVIDER, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `dark theme renders every variant`() {
        compose.setThemed(dark = true) {
            androidx.compose.foundation.layout.Column {
                for (v in PdshListRowVariant.entries) PdshListRow(v.name, variant = v, onClick = {}, onCheckedChange = {}, trailing = {}, modifier = Modifier.testTag("r-$v"))
            }
        }
        for (v in PdshListRowVariant.entries) compose.onNodeWithTag("r-$v").assertExists()
    }
}
