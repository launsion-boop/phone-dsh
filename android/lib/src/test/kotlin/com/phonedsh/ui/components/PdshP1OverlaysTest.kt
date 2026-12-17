// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.icon.PdshIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshP1OverlaysTest {
    @get:Rule val compose = createComposeRule()

    /** Reduced motion keeps the spinner/skeleton from running an endless animation under the test clock. */
    @Before
    fun reduceMotion() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    }

    @Test
    fun `dialog confirm and dismiss fire and buttons are 48 dp`() {
        var confirms = 0
        var dismisses = 0
        compose.setThemed {
            PdshDialog("Delete bot?", "Delete", { confirms++ }, "Cancel", { dismisses++ }, message = "This cannot be undone.", isDestructive = true)
        }
        compose.onNodeWithTag(PdshDsTags.DIALOG_TITLE).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithTag(PdshDsTags.DIALOG_MESSAGE).assertExists()
        assertTrue(compose.onNodeWithTag(PdshDsTags.DIALOG_CONFIRM).getUnclippedBoundsInRoot().height >= 48.dp)
        compose.onNodeWithTag(PdshDsTags.DIALOG_CONFIRM).performClick()
        compose.onNodeWithTag(PdshDsTags.DIALOG_DISMISS).performClick()
        compose.runOnIdle { assertEquals(1, confirms); assertEquals(1, dismisses) }
    }

    @Test
    fun `dialog loading blocks both buttons`() {
        var confirms = 0
        var dismisses = 0
        compose.setThemed {
            PdshDialog("Working", "OK", { confirms++ }, "Cancel", { dismisses++ }, isLoading = true)
        }
        compose.onNodeWithTag(PdshDsTags.DIALOG_CONFIRM).performClick()
        compose.onNodeWithTag(PdshDsTags.DIALOG_DISMISS).assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, confirms); assertEquals(0, dismisses) }
    }

    @Test
    fun `menu rows close first then act once and rows are 48 dp`() {
        var expanded by mutableStateOf(true)
        var acted = 0
        compose.setThemed {
            Box {
                PdshMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    items = listOf(
                        PdshMenuItem("Rename", { acted++ }, icon = PdshIcon.PLUS),
                        PdshMenuItem("Delete", { acted += 10 }, isDestructive = true, dividerBefore = true),
                        PdshMenuItem("Off", { acted += 100 }, isEnabled = false),
                        PdshMenuItem("Explains", isInfo = true),
                    ),
                )
            }
        }
        assertTrue(compose.onNodeWithTag(PdshDsTags.menuItem(0)).getUnclippedBoundsInRoot().height >= 48.dp)
        compose.onNodeWithTag(PdshDsTags.MENU_DIVIDER).assertExists()
        compose.onNodeWithTag(PdshDsTags.menuItem(2)).assertIsNotEnabled()
        compose.onNodeWithTag(PdshDsTags.menuItem(3)).assertExists()
        compose.onNodeWithTag(PdshDsTags.menuItem(0)).performClick()
        compose.runOnIdle { assertEquals(1, acted); assertTrue(!expanded) }
    }

    @Test
    fun `menu anchor long press opens and tap runs onClick`() {
        var taps = 0
        compose.setThemed {
            PdshMenuAnchor(items = listOf(PdshMenuItem("Pin")), onClick = { taps++ }, modifier = Modifier.testTag("anchor")) { BasicText("Row") }
        }
        compose.onNodeWithTag(PdshDsTags.menuItem(0)).assertDoesNotExist()
        compose.onNodeWithTag("anchor").performClick()
        compose.runOnIdle { assertEquals(1, taps) }
        compose.onNodeWithTag("anchor").performTouchInput { longClick() }
        compose.onNodeWithTag(PdshDsTags.menuItem(0)).assertExists()
    }

    @Test
    fun `skeleton rows match the list row height and hide from accessibility`() {
        compose.setThemed { PdshLoading(rows = 2, modifier = Modifier.testTag("sk")) }
        val root = compose.onNodeWithTag("sk").getUnclippedBoundsInRoot()
        assertTrue("h=${root.height}", root.height >= 96.dp)
        compose.onNodeWithTag("sk").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
        compose.onAllNodesWithTagCount(PdshDsTags.LOADING_ROW, 2)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String, n: Int) {
        assertEquals(n, onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `skeleton row height equals a real list row with a subtitle`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshLoading(rows = 1, modifier = Modifier.testTag("sk"))
                PdshListRow("Title", subtitle = "Subtitle", variant = PdshListRowVariant.Value, modifier = Modifier.testTag("row"))
            }
        }
        val sk = compose.onNodeWithTag("sk").getUnclippedBoundsInRoot().height
        val row = compose.onNodeWithTag("row").getUnclippedBoundsInRoot().height
        assertEquals("row=$row sk=$sk", row.value, sk.value, 1.5f)
    }

    @Test
    fun `inline and page loading expose a label and the progress bar clamps`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshLoading(variant = PdshLoadingVariant.Inline, label = "Syncing", modifier = Modifier.testTag("in"))
                PdshProgressBar(150, modifier = Modifier.testTag("p"))
            }
        }
        compose.onNodeWithTag(PdshDsTags.LOADING_LABEL, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("in").assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Syncing")))
        compose.onNodeWithTag("p").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals(androidx.compose.ui.semantics.ProgressBarRangeInfo(100f, 0f..100f), compose.onNodeWithTag("p").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo])
    }

    @Test
    fun `page loading fills and the reveal delay hides it first`() {
        compose.mainClock.autoAdvance = false
        compose.setThemed { PdshLoading(variant = PdshLoadingVariant.Page, revealDelayMs = PdshLoadingDefaults.REVEAL_DELAY_MS) }
        compose.onNodeWithTag(PdshDsTags.LOADING_PAGE).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(PdshLoadingDefaults.REVEAL_DELAY_MS + 50)
        compose.onNodeWithTag(PdshDsTags.LOADING_PAGE).assertExists()
    }
}
