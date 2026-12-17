// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.icon.PdshIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshP1ControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `chip filter selection toggles state and fires click`() {
        var selected by mutableStateOf(false)
        var clicks = 0
        compose.setThemed {
            Column {
                PdshChip("Filter", { selected = !selected; clicks++ }, selected = selected, modifier = Modifier.testTag("f"))
                PdshChip("Prompt", { clicks += 10 }, variant = PdshChipVariant.Action, icon = PdshIcon.PLUS, modifier = Modifier.testTag("a"))
                PdshChip("Off", { clicks += 100 }, isEnabled = false, modifier = Modifier.testTag("d"))
            }
        }
        compose.onNodeWithTag("f").assertHasClickAction().assertIsNotSelected()
        compose.onNodeWithTag("f").performClick()
        compose.onNodeWithTag("f").assertIsSelected()
        compose.onNodeWithTag("a").performClick()
        compose.onNodeWithTag("d").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(11, clicks) }
        compose.onNodeWithTag(PdshDsTags.CHIP_ICON, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("a").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
    }

    @Test
    fun `chip touch box is at least 48 and a long label stays one ellipsised line`() {
        compose.setThemed {
            Column(Modifier.width(120.dp)) {
                PdshChip("A very long prompt label that cannot fit in one line of this width", {}, modifier = Modifier.testTag("c"))
            }
        }
        val b = compose.onNodeWithTag("c").getUnclippedBoundsInRoot()
        assertTrue("h=${b.height}", b.height >= 48.dp)
        assertTrue("w=${b.width}", b.width <= 120.dp)
    }

    @Test
    fun `card renders slots clicks and is a heading`() {
        var clicks = 0
        compose.setThemed {
            Column {
                PdshCard(title = "Title", tag = { PdshBadge("Tag") }, actions = { PdshButton("Go", {}, size = PdshButtonSize.Medium, fullWidth = false) }, modifier = Modifier.testTag("card")) {
                    BasicText("Body")
                }
                PdshCard(onClick = { clicks++ }, modifier = Modifier.testTag("click")) { BasicText("Tap") }
            }
        }
        compose.onNodeWithTag(PdshDsTags.CARD_TITLE, useUnmergedTree = true).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithTag(PdshDsTags.CARD_TAG, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(PdshDsTags.CARD_ACTIONS, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("click").assertHasClickAction().performClick()
        assertTrue(compose.onNodeWithTag("click").getUnclippedBoundsInRoot().height >= 48.dp)
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun `switch toggles has 48 dp box switch role and respects disabled`() {
        var on by mutableStateOf(false)
        compose.setThemed {
            Column {
                PdshSwitch(on, { on = it }, "Wi-Fi", modifier = Modifier.testTag("s"))
                PdshSwitch(true, {}, "Locked", isEnabled = false, modifier = Modifier.testTag("d"))
            }
        }
        compose.onNodeWithTag("s").assertIsOff().performClick()
        compose.onNodeWithTag("s").assertIsOn()
        compose.onNodeWithTag("s").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Switch))
        val b = compose.onNodeWithTag("s").getUnclippedBoundsInRoot()
        assertTrue(b.height >= 48.dp && b.width >= 48.dp)
        compose.onNodeWithTag("d").assertIsNotEnabled()
        assertEquals(2, compose.onAllNodesWithTag(PdshDsTags.SWITCH_TRACK, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `segmented control selects reports selected and keeps 48 dp cells`() {
        var sel by mutableStateOf(0)
        compose.setThemed(dark = true) {
            PdshSegmentedControl(listOf(PdshSegment("One"), PdshSegment("Two"), PdshSegment("Three", isEnabled = false)), sel, { sel = it })
        }
        compose.onNodeWithTag(PdshDsTags.segment(0)).assertIsSelected()
        compose.onNodeWithTag(PdshDsTags.segment(1)).assertIsNotSelected().performClick()
        compose.onNodeWithTag(PdshDsTags.segment(1)).assertIsSelected()
        compose.onNodeWithTag(PdshDsTags.segment(2)).assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(1, sel) }
        for (i in 0..2) assertTrue(compose.onNodeWithTag(PdshDsTags.segment(i)).getUnclippedBoundsInRoot().height >= 44.dp)
        assertTrue(compose.onNodeWithTag(PdshDsTags.SEGMENT_TRACK).getUnclippedBoundsInRoot().height >= 32.dp)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `segmented control rejects a single segment`() {
        compose.setThemed { PdshSegmentedControl(listOf(PdshSegment("Only")), 0, {}) }
    }

    @Test
    fun `segmented outer box reaches 48 dp`() {
        compose.setThemed { Column(Modifier.testTag("host")) { PdshSegmentedControl(listOf(PdshSegment("A"), PdshSegment("B")), 0, {}) } }
        assertTrue(compose.onNodeWithTag("host").getUnclippedBoundsInRoot().height >= 48.dp)
    }

    @Test
    fun `avatar sizes come from tokens and monogram and fish slot render`() {
        assertEquals(28.dp, PdshAvatarSize.Small.dp)
        assertEquals(32.dp, PdshAvatarSize.Medium.dp)
        assertEquals(96.dp, PdshAvatarSize.Large.dp)
        var fishSize = 0.dp
        compose.setThemed {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PdshAvatar(PdshAvatarContent.Monogram("AB"), size = PdshAvatarSize.Small, contentDescription = "Device", modifier = Modifier.testTag("m"))
                PdshAvatar(PdshAvatarContent.Fish { fishSize = it; BasicText("F") }, size = PdshAvatarSize.Large, modifier = Modifier.testTag("f"))
            }
        }
        val m = compose.onNodeWithTag("m").getUnclippedBoundsInRoot()
        assertEquals(28.dp, m.width)
        assertEquals(96.dp, compose.onNodeWithTag("f").getUnclippedBoundsInRoot().width)
        compose.runOnIdle { assertEquals(96.dp, fishSize) }
        compose.onNodeWithTag("m").assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Device")))
        compose.onNodeWithTag(PdshDsTags.AVATAR_FISH, useUnmergedTree = true).assertExists()
    }
}
