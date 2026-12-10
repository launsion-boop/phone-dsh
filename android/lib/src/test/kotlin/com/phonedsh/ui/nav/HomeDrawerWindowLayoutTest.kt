// SPDX-License-Identifier: MIT
// Regression test for BUG-AND-701: HomeDrawer renders in-window via
// PdshSlideDrawerOverlay (no secondary Dialog window), starts flush at x = 0
// without left-shift clipping, and spans the full edge-to-edge viewport height.
package com.phonedsh.ui.nav

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class HomeDrawerWindowLayoutTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `drawer renders in-window without spawning a Dialog and sits flush at left edge`() {
        compose.setContent {
            PdshTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    HomeDrawer(HomeDrawerFacts(), onClose = {}, onCreateSession = { true })
                }
            }
        }
        compose.waitForIdle()

        assertNull(
            "HomeDrawer must render in-window via PdshSlideDrawerOverlay, never via Dialog",
            ShadowDialog.getLatestDialog(),
        )
        val panel = compose.onNodeWithTag(HomeDrawerTags.PANEL).getBoundsInRoot()
        val scrim = compose.onNodeWithTag(HomeDrawerTags.SCRIM).getBoundsInRoot()

        assertEquals("open panel must align flush to x = 0 (zero left-shift clipping)", 0f, panel.left.value, 0.5f)
        assertEquals("open panel must start at top of host viewport", 0f, panel.top.value, 0.5f)
        assertEquals("panel and scrim must share full viewport height", scrim.bottom.value, panel.bottom.value, 0.5f)
        assertTrue("scrim strip sits strictly to the right of the panel", scrim.left.value >= panel.right.value - 0.5f)
        compose.onNodeWithTag(HomeDrawerTags.CLOSE).assertDoesNotExist()
    }
}
