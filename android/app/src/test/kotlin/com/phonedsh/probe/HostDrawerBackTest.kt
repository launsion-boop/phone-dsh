// In-window DSH + Bot drawer back-press path in the host shape (BUG-AND-701).
// SPDX-License-Identifier: MIT
//
// Both `HomeDrawer` and `BotDrawer` render in-window via `PdshSlideDrawerOverlay`
// inside the host's root `Box` above `HomeTabBar` (no secondary `Dialog` window)
// and share the single `BackCoordinator` `PushOverlay.DRAWER` layer.
package com.phonedsh.probe

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.phonedsh.ui.bot.page.drawer.BotDrawer
import com.phonedsh.ui.nav.BackCoordinator
import com.phonedsh.ui.nav.HomeDrawer
import com.phonedsh.ui.nav.HomeDrawerFacts
import com.phonedsh.ui.nav.PushBackState
import com.phonedsh.ui.nav.PushOverlay
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class HostDrawerBackTest {
    private lateinit var activity: ComponentActivity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `in-window HomeDrawer back reaches coordinator without spawning a Dialog`() {
        var closed = false
        var mounted = true
        var chain by mutableStateOf(
            HostBackChain(pushBack = PushBackState(overlays = listOf(PushOverlay.DRAWER))),
        )

        activity.setContent {
            PdshTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    BackCoordinator(
                        state = chain.pushBack,
                        onStateChange = { next -> chain = chain.applyPushState(next) },
                    )
                    if (chain.drawerOpen || mounted) {
                        HomeDrawer(
                            facts = HomeDrawerFacts(),
                            isOpen = chain.drawerOpen,
                            handleBack = false,
                            onClose = {
                                chain = chain.closeDrawer()
                                mounted = false
                                closed = true
                            },
                        )
                    }
                }
            }
        }
        idle()

        assertNull("HomeDrawer must render in-window, never via Dialog", ShadowDialog.getLatestDialog())
        activity.onBackPressedDispatcher.onBackPressed()
        idle()

        assertFalse("the coordinator consumed the DRAWER layer", chain.drawerOpen)
        assertTrue("onClose is the component's end-of-motion notification", closed)
        assertFalse("the host may unmount after onClose", mounted)
    }

    @Test
    fun `in-window BotDrawer shares the same PushOverlay DRAWER coordinator layer`() {
        var closed = false
        var mounted = true
        var chain by mutableStateOf(
            HostBackChain(pushBack = PushBackState(overlays = listOf(PushOverlay.DRAWER))),
        )

        activity.setContent {
            PdshTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    BackCoordinator(
                        state = chain.pushBack,
                        onStateChange = { next -> chain = chain.applyPushState(next) },
                    )
                    if (chain.drawerOpen || mounted) {
                        BotDrawer(
                            entries = emptyList(),
                            selection = null,
                            onIntent = {},
                            fish = { _, _, _, _, _, modifier -> Box(modifier) },
                            isOpen = chain.drawerOpen,
                            handleBack = false,
                            onClose = {
                                chain = chain.closeDrawer()
                                mounted = false
                                closed = true
                            },
                        )
                    }
                }
            }
        }
        idle()

        assertNull("BotDrawer must render in-window, never via Dialog", ShadowDialog.getLatestDialog())
        activity.onBackPressedDispatcher.onBackPressed()
        idle()

        assertFalse("the coordinator consumed the DRAWER layer for BotDrawer", chain.drawerOpen)
        assertTrue("BotDrawer onClose fires after close motion", closed)
        assertFalse("the host unmounts BotDrawer after onClose", mounted)
    }
}
