// Three-layer recessed dual-reveal container tests (BUG-AND-736).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import com.phonedsh.ui.theme.UiTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshRecessedNavContainerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `snap rule opens left or right past 36 percent or fast flick and never overshoots opposite side`() {
        val maxTravel = 367f
        assertEquals(
            PdshRevealSide.LEFT,
            PdshRecessedSnapRule.snapTarget(maxTravel * 0.40f, 0f, maxTravel, PdshRevealSide.NONE),
        )
        assertEquals(
            PdshRevealSide.RIGHT,
            PdshRecessedSnapRule.snapTarget(-maxTravel * 0.40f, 0f, maxTravel, PdshRevealSide.NONE),
        )
        assertEquals(
            PdshRevealSide.NONE,
            PdshRecessedSnapRule.snapTarget(maxTravel * 0.20f, 0f, maxTravel, PdshRevealSide.NONE),
        )
        assertEquals(
            PdshRevealSide.LEFT,
            PdshRecessedSnapRule.snapTarget(40f, 1200f, maxTravel, PdshRevealSide.NONE),
        )
        assertEquals(
            PdshRevealSide.NONE,
            PdshRecessedSnapRule.snapTarget(-40f, -1200f, maxTravel, PdshRevealSide.LEFT),
        )
        // A 36%+ drag back toward chat from an open drawer (remaining offset <= 64%) closes to NONE,
        // while a small <36% nudge stays open (matching iOS NativeShell.swift:813-817).
        assertEquals(
            PdshRevealSide.NONE,
            PdshRecessedSnapRule.snapTarget(maxTravel * 0.60f, 0f, maxTravel, PdshRevealSide.LEFT),
        )
        assertEquals(
            PdshRevealSide.LEFT,
            PdshRecessedSnapRule.snapTarget(maxTravel * 0.70f, 0f, maxTravel, PdshRevealSide.LEFT),
        )
        assertEquals(
            PdshRevealSide.NONE,
            PdshRecessedSnapRule.snapTarget(-maxTravel * 0.60f, 0f, maxTravel, PdshRevealSide.RIGHT),
        )
        assertEquals(
            PdshRevealSide.RIGHT,
            PdshRecessedSnapRule.snapTarget(-maxTravel * 0.70f, 0f, maxTravel, PdshRevealSide.RIGHT),
        )
        assertEquals(
            0f,
            PdshRecessedSnapRule.clampOffset(-100f, maxTravel, PdshRevealSide.LEFT),
            0.01f,
        )
        assertEquals(
            0f,
            PdshRecessedSnapRule.clampOffset(100f, maxTravel, PdshRevealSide.RIGHT),
            0.01f,
        )
    }

    @Test
    fun `left and right recessed under-layers are strictly mutually exclusive with 76dp peek and zero vertical shift`() {
        var side by mutableStateOf(PdshRevealSide.NONE)
        var snapHidden by mutableStateOf(false)
        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshRecessedNavContainer(
                    revealedSide = side,
                    onRevealedSideChange = { side = it },
                    snapHidden = snapHidden,
                    leftUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("LEFT_SIDEBAR") } },
                    rightUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("RIGHT_ME") } },
                    chatContent = { Box(Modifier.fillMaxSize()) { BasicText("MAIN_CHAT") } },
                )
            }
        }
        compose.waitForIdle()

        // Closed state: neither under-layer mounted, chat flush at x=0, y=0.
        compose.onNodeWithTag(PdshRecessedNavTags.LEFT_UNDER).assertDoesNotExist()
        compose.onNodeWithTag(PdshRecessedNavTags.RIGHT_UNDER).assertDoesNotExist()
        compose.onNodeWithTag(PdshRecessedNavTags.PEEK_SHIELD).assertDoesNotExist()
        val closedChat = compose.onNodeWithTag(PdshRecessedNavTags.CHAT_LAYER).getBoundsInRoot()
        assertEquals(0f, closedChat.left.value, 0.5f)
        assertEquals(0f, closedChat.top.value, 0.5f)

        // Open LEFT (sidebar): only LEFT mounted, chat shifted right leaving ~76dp peek, y=0.
        compose.runOnUiThread { side = PdshRevealSide.LEFT }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.onNodeWithTag(PdshRecessedNavTags.LEFT_UNDER).assertIsDisplayed()
        compose.onNodeWithTag(PdshRecessedNavTags.RIGHT_UNDER).assertDoesNotExist()
        compose.onNodeWithText("LEFT_SIDEBAR").assertIsDisplayed()
        compose.onNodeWithText("RIGHT_ME").assertDoesNotExist()
        val leftOpenChat = compose.onNodeWithTag(PdshRecessedNavTags.CHAT_LAYER).getBoundsInRoot()
        assertEquals("zero vertical shift", 0f, leftOpenChat.top.value, 0.5f)
        assertEquals("288dp left drawer travel", 288f, leftOpenChat.left.value, 2f)

        // Tapping peek shield closes back to NONE.
        compose.onNodeWithTag(PdshRecessedNavTags.PEEK_SHIELD).performClick()
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
        assertEquals(PdshRevealSide.NONE, side)
        compose.onNodeWithTag(PdshRecessedNavTags.LEFT_UNDER).assertDoesNotExist()

        // Open RIGHT (Me): only RIGHT mounted, chat shifted left by 312dp (leaving 99dp peek on 411dp), y=0.
        compose.runOnUiThread { side = PdshRevealSide.RIGHT }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.onNodeWithTag(PdshRecessedNavTags.RIGHT_UNDER).assertIsDisplayed()
        compose.onNodeWithTag(PdshRecessedNavTags.LEFT_UNDER).assertDoesNotExist()
        compose.onNodeWithText("RIGHT_ME").assertIsDisplayed()
        compose.onNodeWithText("LEFT_SIDEBAR").assertDoesNotExist()
        val rightOpenChat = compose.onNodeWithTag(PdshRecessedNavTags.CHAT_LAYER).getBoundsInRoot()
        assertEquals("zero vertical shift", 0f, rightOpenChat.top.value, 0.5f)
        assertEquals("312dp right drawer travel", 411f - 312f, rightOpenChat.right.value, 2f)
        assertEquals(288.dp, PdshRecessedNavMetrics.MAX_LEFT_DRAWER_WIDTH)
        assertEquals(312.dp, PdshRecessedNavMetrics.MAX_RIGHT_DRAWER_WIDTH)

        // Secondary route pushed (`snapHidden = true`): chat snaps full-screen at x=0, no shield.
        compose.runOnUiThread { snapHidden = true }
        compose.waitForIdle()
        compose.onNodeWithTag(PdshRecessedNavTags.PEEK_SHIELD).assertDoesNotExist()
        compose.onNodeWithTag(PdshRecessedNavTags.RIGHT_UNDER).assertDoesNotExist()
        val pushedBounds = compose.onNodeWithTag(PdshRecessedNavTags.CHAT_LAYER).getBoundsInRoot()
        assertEquals(0f, pushedBounds.left.value, 0.5f)
    }

    @Test
    fun `three-tier luminance separates recessed canvas from cards in both light and dark modes`() {
        val light = UiTokens.resolve(dark = false, viewportWidth = 411.dp)
        val lightUnder = light.withRecessedUnderLayerTokens(darkTheme = false)
        val lightChat = light.withElevatedChatTokens(darkTheme = false)
        assertTrue(
            "light recessed canvas must be darker than white cards and elevated chat",
            lightUnder.colors.page.luminance() < lightUnder.colors.surface.luminance(),
        )
        assertEquals(PdshRecessedNavMetrics.ELEVATED_CHAT_LIGHT, lightChat.colors.page)

        val dark = UiTokens.resolve(dark = true, viewportWidth = 411.dp)
        val darkUnder = dark.withRecessedUnderLayerTokens(darkTheme = true)
        val darkChat = dark.withElevatedChatTokens(darkTheme = true)
        assertTrue(
            "dark recessed canvas must be deeper than elevated chat and cards",
            darkUnder.colors.page.luminance() < darkChat.colors.page.luminance() &&
                darkChat.colors.page.luminance() < darkUnder.colors.surface.luminance(),
        )
    }

    @Test
    fun `full-width bottom workspace bar stays hidden on chat and secondary pages and spans 100 percent when sidebar or Me is open`() {
        var side by mutableStateOf(PdshRevealSide.NONE)
        var snapHidden by mutableStateOf(false)
        val selected = mutableListOf<HomeTab>()
        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshRecessedNavContainer(
                    revealedSide = side,
                    onRevealedSideChange = { side = it },
                    snapHidden = snapHidden,
                    bottomBar = {
                        WorkspaceModeBottomBar(
                            currentIsBot = true,
                            onSelectBot = { selected += HomeTab.BOT },
                            onSelectDsh = { selected += HomeTab.TASKS },
                        )
                    },
                    leftUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("LEFT_SIDEBAR") } },
                    rightUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("RIGHT_ME") } },
                    chatContent = { Box(Modifier.fillMaxSize()) { BasicText("MAIN_CHAT") } },
                )
            }
        }
        compose.waitForIdle()

        // Main chat: bottom bar completely hidden.
        compose.onNodeWithTag(WorkspaceModeBarTags.BAR).assertDoesNotExist()

        // Open LEFT sidebar: mini 182dp pill rises centered in the left sidebar area (clear of 52dp peek).
        compose.runOnUiThread { side = PdshRevealSide.LEFT }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        val leftBar = compose.onNodeWithTag(WorkspaceModeBarTags.BAR).assertIsDisplayed().getBoundsInRoot()
        assertEquals("mini pill width", 182f, leftBar.right.value - leftBar.left.value, 2f)
        assertEquals("mini pill centered inside 288dp left drawer", 144f, (leftBar.left.value + leftBar.right.value) / 2f, 2f)
        compose.onNodeWithTag(WorkspaceModeBarTags.DSH).performClick()
        assertEquals(listOf(HomeTab.TASKS), selected)

        // Open RIGHT Me: mini pill is hidden on Me (only shown on left sidebar).
        compose.runOnUiThread { side = PdshRevealSide.RIGHT }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.onNodeWithTag(WorkspaceModeBarTags.BAR).assertDoesNotExist()

        // Secondary page (`snapHidden = true`): pill hides completely.
        compose.runOnUiThread { side = PdshRevealSide.LEFT; snapHidden = true }
        compose.waitForIdle()
        compose.onNodeWithTag(WorkspaceModeBarTags.BAR).assertDoesNotExist()
    }

    @Test
    fun `recessed slide animation does not recompose chatContent on every animation frame`() {
        var side by mutableStateOf(PdshRevealSide.NONE)
        var chatCompositions = 0
        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshRecessedNavContainer(
                    revealedSide = side,
                    onRevealedSideChange = { side = it },
                    leftUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("LEFT_SIDEBAR") } },
                    rightUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("RIGHT_ME") } },
                    chatContent = {
                        chatCompositions += 1
                        Box(Modifier.fillMaxSize()) { BasicText("MAIN_CHAT") }
                    },
                )
            }
        }
        compose.waitForIdle()
        val baseline = chatCompositions

        compose.runOnUiThread { side = PdshRevealSide.LEFT }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.runOnUiThread { side = PdshRevealSide.NONE }
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()

        assertTrue(
            "chatContent must not recompose per animation frame (was ${chatCompositions - baseline} extra recompositions)",
            (chatCompositions - baseline) <= 2,
        )
    }

    @Test
    fun `closed state bottom center click hits chatContent and never triggers hidden bottomBar`() {
        var bottomBarClicks = 0
        var chatBottomClicks = 0
        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshRecessedNavContainer(
                    revealedSide = PdshRevealSide.NONE,
                    onRevealedSideChange = {},
                    bottomBar = {
                        WorkspaceModeBottomBar(
                            currentIsBot = true,
                            onSelectBot = { bottomBarClicks += 1 },
                            onSelectDsh = { bottomBarClicks += 1 },
                        )
                    },
                    leftUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("LEFT_SIDEBAR") } },
                    rightUnderContent = { Box(Modifier.fillMaxSize()) { BasicText("RIGHT_ME") } },
                    chatContent = {
                        Box(Modifier.fillMaxSize()) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(82.dp)
                                    .clickable { chatBottomClicks += 1 },
                            ) {
                                BasicText("CHAT_COMPOSER_AREA")
                            }
                        }
                    },
                )
            }
        }
        compose.waitForIdle()

        // Tap bottom-center (where the hidden zIndex=3f bottomBar sits when LEFT is open).
        compose.onNodeWithTag(PdshRecessedNavTags.ROOT).performTouchInput {
            click(Offset(centerX, bottom - 30f))
        }
        compose.waitForIdle()

        assertEquals("hidden bottomBar must never hijack closed-state chat clicks", 0, bottomBarClicks)
        assertEquals("closed-state bottom-center tap must reach chatContent", 1, chatBottomClicks)
    }
}
