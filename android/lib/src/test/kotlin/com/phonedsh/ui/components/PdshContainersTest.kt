// Section, page, divider.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.icon.PdshIcon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshContainersTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `section renders title card rows and footnote`() {
        compose.setThemed {
            PdshSection(title = "Group", footnote = "Foot") {
                PdshListRow("One", variant = PdshListRowVariant.Value, value = "1")
            }
        }
        compose.onNodeWithTag(PdshDsTags.SECTION_TITLE).assertTextEquals("Group")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithTag(PdshDsTags.SECTION_CARD).assertExists()
        compose.onNodeWithTag(PdshDsTags.SECTION_FOOTNOTE).assertTextEquals("Foot")
    }

    @Test
    fun `section without title or footnote draws only the card`() {
        compose.setThemed { PdshSection { PdshListRow("One", variant = PdshListRowVariant.Value) } }
        compose.onNodeWithTag(PdshDsTags.SECTION_TITLE).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.SECTION_FOOTNOTE).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.SECTION_CARD).assertExists()
    }

    @Test
    fun `divider is a hairline`() {
        compose.setThemed { PdshDivider(inset = androidx.compose.ui.unit.Dp(16f)) }
        compose.onNodeWithTag(PdshDsTags.DIVIDER).assertHeightIsEqualTo(0.5.dp)
    }

    @Test
    fun `page shows back title actions content and bottom action`() {
        var back = 0
        var saved = 0
        compose.setThemed {
            PdshPage(
                title = "Settings", onBack = { back++ },
                actions = { PdshIconButton(PdshIcon.MORE, "More", {}) },
                bottomAction = { PdshButton("Save", { saved++ }, modifier = Modifier.testTag("save")) },
                rootTag = "page",
            ) {
                PdshSection(title = "G") { PdshListRow("Row", variant = PdshListRowVariant.Value) }
            }
        }
        compose.onNodeWithTag("page").assertExists()
        compose.onNodeWithContentDescription("Back").assertExists().performClick()
        compose.onNodeWithContentDescription("More").assertExists()
        compose.onNodeWithTag(PdshDsTags.PAGE_BOTTOM_ACTION).assertExists()
        compose.onNodeWithTag("save").performClick()
        compose.runOnIdle { assertEquals(1, back); assertEquals(1, saved) }
    }

    @Test
    fun `embedded page and a page without back draw no bar controls`() {
        compose.setThemed { PdshPage(title = "T", onBack = {}, embedded = true) { PdshDivider() } }
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }

    @Test
    fun `page title is a heading`() {
        compose.setThemed { PdshPage(title = "Heading") { PdshDivider() } }
        compose.onNodeWithTag(PdshDsTags.PAGE_ROOT).assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNode(m: SemanticsMatcher) = onNode(m, useUnmergedTree = false)
}
