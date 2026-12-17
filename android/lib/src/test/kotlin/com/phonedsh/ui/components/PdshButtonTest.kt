// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshButtonTest {
    @get:Rule val compose = createComposeRule()
    private val root = "btn"

    @Test
    fun `every variant and size renders its label`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                for (v in PdshButtonVariant.entries) for (s in PdshButtonSize.entries) {
                    PdshButton("${v.name}-${s.name}", {}, variant = v, size = s, modifier = Modifier.testTag("b-${v.name}-${s.name}"))
                }
            }
        }
        for (v in PdshButtonVariant.entries) for (s in PdshButtonSize.entries) {
            compose.onNodeWithTag("b-${v.name}-${s.name}").assertExists().assertHasClickAction()
        }
    }

    @Test
    fun `heights come from the size tokens and the tappable box is at least 48`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshButton("L", {}, size = PdshButtonSize.Large, modifier = Modifier.testTag("L"))
                PdshButton("M", {}, size = PdshButtonSize.Medium, modifier = Modifier.testTag("M"))
                PdshButton("S", {}, size = PdshButtonSize.Small, modifier = Modifier.testTag("S"))
                PdshButton("I", {}, size = PdshButtonSize.Inline, modifier = Modifier.testTag("I"))
            }
        }
        compose.onNodeWithTag("L").assertHeightIsEqualTo(50.dp)
        compose.onNodeWithTag("M").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("S").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("I").assertHeightIsEqualTo(48.dp)
    }

    @Test
    fun `touch bounds are at least 48 for every size and the visuals keep their token heights`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                for (s in PdshButtonSize.entries) {
                    PdshButton("x", {}, size = s, fullWidth = false, modifier = Modifier.testTag("t-$s"))
                }
            }
        }
        for (s in PdshButtonSize.entries) {
            val bounds = compose.onNodeWithTag("t-$s").getUnclippedBoundsInRoot()
            org.junit.Assert.assertTrue("$s height ${bounds.height}", bounds.height >= 48.dp)
        }
        assertEquals(32.dp, PdshButtonSize.Small.height)
        assertEquals(38.dp, PdshButtonSize.Inline.height)
        assertEquals(38.dp, PdshButtonSize.Compact.height)
    }

    @Test
    fun `enabled click fires and disabled click does not`() {
        var clicks = 0
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshButton("On", { clicks++ }, modifier = Modifier.testTag("on"))
                PdshButton("Off", { clicks += 100 }, isEnabled = false, modifier = Modifier.testTag("off"))
            }
        }
        compose.onNodeWithTag("on").assertIsEnabled().performClick()
        compose.onNodeWithTag("off").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun `loading keeps the width blocks clicks and shows the spinner under reduced motion`() {
        // Reduced motion (animator scale 0) swaps the spinner for a static ellipsis, so
        // no infinite animation keeps the test clock busy while the state flips.
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        var loading by mutableStateOf(false)
        var clicks = 0
        compose.setThemed {
            PdshButton("Sign In", { clicks++ }, size = PdshButtonSize.Medium, fullWidth = false, isLoading = loading, modifier = Modifier.testTag(root))
        }
        val idle = compose.onNodeWithTag(root).getUnclippedBoundsInRoot()
        compose.onNodeWithTag(PdshDsTags.BUTTON_SPINNER, useUnmergedTree = true).assertDoesNotExist()
        loading = true
        compose.waitForIdle()
        compose.onNodeWithTag(PdshDsTags.BUTTON_SPINNER, useUnmergedTree = true).assertExists()
        val busy = compose.onNodeWithTag(root).getUnclippedBoundsInRoot()
        assertEquals(idle.width, busy.width)
        assertEquals("idle=$idle busy=$busy", idle.height, busy.height)
        compose.onNodeWithTag(root).performClick()
        compose.runOnIdle { assertEquals(0, clicks) }
        compose.onNodeWithTag(root).assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription),
        )
    }

    @Test
    fun `loading from the first frame shows the animated spinner`() {
        compose.mainClock.autoAdvance = false
        compose.setThemed {
            PdshButton("Sign In", {}, isLoading = true, modifier = Modifier.testTag(root))
        }
        compose.onNodeWithTag(PdshDsTags.BUTTON_SPINNER, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `label is the accessibility text and dark mode renders`() {
        compose.setThemed(dark = true) {
            PdshButton("Connect", {}, variant = PdshButtonVariant.Destructive, size = PdshButtonSize.Small, modifier = Modifier.testTag(root))
        }
        compose.onNodeWithTag(PdshDsTags.BUTTON_LABEL, useUnmergedTree = true).assertTextEquals("Connect")
        compose.onNodeWithTag(root).assertIsDisplayed()
    }

    @Test
    fun `fullWidth fills the container and a content button wraps`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column(Modifier.testTag("col")) {
                PdshButton("Wide", {}, modifier = Modifier.testTag("wide"))
                PdshButton("Narrow", {}, size = PdshButtonSize.Medium, fullWidth = false, modifier = Modifier.testTag("narrow"))
            }
        }
        compose.onNodeWithTag("wide").assertWidthIsEqualTo(411.dp)
        val narrow = compose.onNodeWithTag("narrow").getUnclippedBoundsInRoot().width
        org.junit.Assert.assertTrue(narrow < 411.dp)
    }
}
