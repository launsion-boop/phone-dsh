// Regression test for BUG-AND-501: HomeDrawer's Dialog window must clear
// system-bar fitInsetsTypes and draw edge-to-edge so it never slices the bottom bar.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import android.graphics.Color
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun `drawer dialog spans full edge-to-edge viewport without system-bar fit insets`() {
        compose.setContent {
            PdshTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    HomeDrawer(HomeDrawerFacts(), onClose = {}, onCreateSession = { true })
                }
            }
        }
        compose.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("drawer dialog must be presented", dialog)
        val window = dialog.window
        assertNotNull("drawer dialog must have a window", window)
        val attrs = window!!.attributes

        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, attrs.width)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, attrs.height)
        assertTrue(
            "drawer dialog must draw behind system bars",
            (attrs.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0,
        )
        assertTrue(
            "drawer dialog must lay out in screen",
            (attrs.flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0,
        )
        assertEquals(
            "drawer dialog must not apply platform dim behind",
            0,
            attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND,
        )
        if (Build.VERSION.SDK_INT >= 30) {
            assertEquals("fitInsetsTypes must be 0 so bottom bar is not exposed", 0, attrs.fitInsetsTypes)
            assertEquals("fitInsetsSides must be 0 so all edges are covered", 0, attrs.fitInsetsSides)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            assertFalse("navigation bar contrast scrim must be disabled", window.isNavigationBarContrastEnforced)
        }
        assertEquals(Color.TRANSPARENT, window.statusBarColor)
        assertEquals(Color.TRANSPARENT, window.navigationBarColor)
    }
}
