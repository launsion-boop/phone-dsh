// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The optional slots added for the Discover migration: section header action, row value content. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshSlotsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a section header action renders beside the title and is clickable`() {
        var taps = 0
        compose.setThemed {
            PdshSection(
                title = "Nearby devices",
                headerAction = {
                    PdshButton(
                        "Rescan", { taps++ },
                        variant = PdshButtonVariant.Tertiary,
                        size = PdshButtonSize.Small,
                        fullWidth = false,
                        modifier = Modifier.testTag("rescan"),
                    )
                },
            ) { BasicText("row") }
        }
        compose.onNodeWithText("Nearby devices").assertIsDisplayed()
        compose.onNodeWithTag("rescan").assertIsDisplayed().performClick()
        assertEquals(1, taps)
        // The title and the action share one header row.
        val title = compose.onNodeWithText("Nearby devices").fetchSemanticsNode().boundsInRoot
        val action = compose.onNodeWithTag("rescan").fetchSemanticsNode().boundsInRoot
        assert(action.left > title.right) { "action must be trailing the title" }
        assert(action.top < title.bottom && action.bottom > title.top) { "action must share the title row" }
    }

    @Test
    fun `a section without a header action renders its title as before`() {
        compose.setThemed { PdshSection(title = "Add a device") { BasicText("row") } }
        compose.onNodeWithText("Add a device").assertIsDisplayed()
    }

    @Test
    fun `navigation row value content replaces the value text`() {
        compose.setThemed {
            PdshListRow(
                title = "Metalio",
                value = "should not show",
                valueContent = { BasicText("● Connected", modifier = Modifier.testTag("badge")) },
                onClick = {},
            )
        }
        compose.onNodeWithTag("badge", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTextCount("should not show"))
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size
}
