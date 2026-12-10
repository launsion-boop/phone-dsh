// The installed launch stack uses the native conversation as its floor.
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import java.io.File
import com.phonedsh.ui.nav.HomeTab
import com.phonedsh.ui.nav.PdshRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostHomeRouteTest {
    @Test
    fun normalLaunchUsesChatAsTheRootAndLeavesTheProbeExplicit() {
        val product = initialHostNavState(probeFaceOnLaunch = false)
        assertEquals(PdshRoute.Chat, product.current)
        assertFalse(product.canGoBack)
        val fixture = File(System.getProperty("pdsh.repo.root"), "spec/ui/v1/fixtures/mobile-entry.json")
        val cases = JsonValue.parse(fixture.readText()) as JsonObject
        fun tab(key: String) = ((cases[key] as JsonObject)["selectedTab"] as JsonString).value
        assertEquals(tab("product"), product.selectedTab.name)
        assertTrue(product.selectedTab.name != tab("invalidProduct"))
        assertEquals(product.selectedTab, HostBackChain(product).pushBack.selectedTab)

        val diagnostic = initialHostNavState(probeFaceOnLaunch = true)
        assertEquals(tab("diagnostics"), diagnostic.selectedTab.name)
        assertEquals(PdshRoute.Home, diagnostic.current)
        assertTrue(diagnostic.current != PdshRoute.Sessions)
    }

    @Test
    fun coldStartLoadingKeepsBotTabVisibleAndShowsPlaceholderInsteadOfDshChat() {
        val showBot = shouldShowBotTab(hasBotPlatform = false, status = BotPlatformStatus.LOADING)
        assertTrue(showBot)
        assertEquals(HomeTab.BOT, resolveHomeTabBarSelection(HomeTab.BOT, showBot))
        assertTrue(
            shouldShowBotLoadingPlaceholder(
                selectedTab = HomeTab.BOT,
                currentRoute = PdshRoute.Chat,
                hasBotPlatform = false,
                status = BotPlatformStatus.LOADING,
            ),
        )
        assertFalse(
            shouldShowBotLoadingPlaceholder(
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.Chat,
                hasBotPlatform = false,
                status = BotPlatformStatus.LOADING,
            ),
        )
        assertFalse(
            shouldShowBotLoadingPlaceholder(
                selectedTab = HomeTab.BOT,
                currentRoute = PdshRoute.Chat,
                hasBotPlatform = true,
                status = BotPlatformStatus.READY,
            ),
        )
    }

    @Test
    fun unavailableBotFallsBackFromHiddenBotTabToTasksAndPreservesUserTabChoice() {
        val showBot = shouldShowBotTab(hasBotPlatform = false, status = BotPlatformStatus.UNAVAILABLE)
        assertFalse(showBot)
        assertEquals(HomeTab.TASKS, resolveHomeTabBarSelection(HomeTab.BOT, showBot))
        assertFalse(
            shouldShowBotLoadingPlaceholder(
                selectedTab = HomeTab.BOT,
                currentRoute = PdshRoute.Chat,
                hasBotPlatform = false,
                status = BotPlatformStatus.UNAVAILABLE,
            ),
        )

        val onBot = HostBackChain(nav = initialHostNavState(probeFaceOnLaunch = false))
        val fallenBack = onBot.fallbackFromUnavailableBot()
        assertEquals(HomeTab.TASKS, fallenBack.nav.selectedTab)
        assertEquals(HomeTab.TASKS, fallenBack.pushBack.selectedTab)
        assertEquals(PdshRoute.Chat, fallenBack.nav.current)

        val userChoseMe = onBot.selectTab(HomeTab.ME)
        assertEquals(userChoseMe, userChoseMe.fallbackFromUnavailableBot())
    }

    @Test
    fun hostImeHidingTabBarTracksLiveAnimatedHeightWithoutDismissFlash() {
        // Tab bar occupies 56dp + 24dp navBar = 80dp (~240px at 3x density).
        val tabBarAllowancePx = 240
        // Resting & rising behind the tab bar: bar stays visible and consumes the allowance.
        assertFalse(isHostImeHidingTabBar(imeBottomPx = 0, tabBarTotalHeightPx = tabBarAllowancePx))
        assertFalse(isHostImeHidingTabBar(imeBottomPx = 120, tabBarTotalHeightPx = tabBarAllowancePx))
        assertFalse(isHostImeHidingTabBar(imeBottomPx = tabBarAllowancePx, tabBarTotalHeightPx = tabBarAllowancePx))

        // Keyboard rises past the tab bar and while dismissing from 900px down to 241px:
        // bar must remain hidden so HomeTabBar never stacks beneath a descending IME.
        assertTrue(isHostImeHidingTabBar(imeBottomPx = tabBarAllowancePx + 1, tabBarTotalHeightPx = tabBarAllowancePx))
        assertTrue(isHostImeHidingTabBar(imeBottomPx = 900, tabBarTotalHeightPx = tabBarAllowancePx))

        // Zero-height fallback (e.g. unit/test edge case): any positive IME hides the bar.
        assertFalse(isHostImeHidingTabBar(imeBottomPx = 0, tabBarTotalHeightPx = 0))
        assertTrue(isHostImeHidingTabBar(imeBottomPx = 1, tabBarTotalHeightPx = 0))
    }

    @Test
    fun workspaceModeSwitchFromMeClearsMeAndLandsOnTargetChatRoot() {
        val start = HostBackChain(nav = initialHostNavState(probeFaceOnLaunch = false))
        assertEquals(HomeTab.BOT, start.nav.selectedTab)

        // Opening MeTab from chat root reveals recessed RIGHT under-layer (BUG-AND-736).
        val inMeFromBot = start.push(PdshRoute.MeTab)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.RIGHT, inMeFromBot.revealedSide)
        assertEquals(PdshRoute.Chat, inMeFromBot.nav.current)
        assertEquals("recessed Me from Bot keeps selectedTab = BOT", HomeTab.BOT, inMeFromBot.nav.selectedTab)
        assertTrue("system back must be consumed while recessed Me is open", inMeFromBot.pushBack.canConsumeBack)

        // Pushing a secondary route from recessed Me remembers RIGHT, suspends DRAWER so
        // system back pops the secondary page first, then restores DRAWER on recessed Me.
        val inModel = inMeFromBot.push(PdshRoute.ModelProvider)
        assertEquals(PdshRoute.ModelProvider, inModel.nav.current)
        assertEquals(1, inModel.depth)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.RIGHT, inModel.revealedSide)
        assertTrue(inModel.pushBack.canConsumeBack)

        val backToMe = inModel.applyPushState(inModel.pushBack.copy(stackDepths = emptyMap()))
        assertEquals(PdshRoute.Chat, backToMe.nav.current)
        assertEquals(0, backToMe.depth)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.RIGHT, backToMe.revealedSide)
        assertTrue("returning to recessed Me re-arms system back", backToMe.pushBack.canConsumeBack)

        val closedToBot = backToMe.applyPushState(backToMe.pushBack.closeOverlay(com.phonedsh.ui.nav.PushOverlay.DRAWER))
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.NONE, closedToBot.revealedSide)
        assertEquals(HomeTab.BOT, closedToBot.nav.selectedTab)
        assertFalse(closedToBot.pushBack.canConsumeBack)

        val switchedToDsh = inMeFromBot.switchWorkspaceMode(HomeTab.TASKS)
        assertEquals(HomeTab.TASKS, switchedToDsh.nav.selectedTab)
        assertEquals(PdshRoute.Chat, switchedToDsh.nav.current)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.NONE, switchedToDsh.revealedSide)
        assertEquals(0, switchedToDsh.depth)
        assertFalse(switchedToDsh.nav.canGoBack)

        val inMeFromDsh = switchedToDsh.push(PdshRoute.MeTab)
        assertEquals(HomeTab.TASKS, inMeFromDsh.nav.selectedTab)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.RIGHT, inMeFromDsh.revealedSide)
        assertTrue(inMeFromDsh.pushBack.canConsumeBack)

        val backToBot = inMeFromDsh.switchWorkspaceMode(HomeTab.BOT)
        assertEquals(HomeTab.BOT, backToBot.nav.selectedTab)
        assertEquals(PdshRoute.Chat, backToBot.nav.current)
        assertEquals(com.phonedsh.ui.nav.PdshRevealSide.NONE, backToBot.revealedSide)
        assertEquals(0, backToBot.depth)
        assertFalse(backToBot.nav.canGoBack)
    }

    @Test
    fun discoverAndMePushedFromBotStayInBotOnHeaderBackAndSystemBack() {
        val botRoot = HostBackChain(nav = initialHostNavState(probeFaceOnLaunch = false))

        val inDiscover = botRoot.push(PdshRoute.Discover)
        assertEquals(HomeTab.BOT, inDiscover.nav.selectedTab)
        assertEquals(1, inDiscover.depth)
        assertTrue("Discover must consume system back instead of exiting app", inDiscover.pushBack.canConsumeBack)

        val headerBack = inDiscover.pop()
        assertEquals(HomeTab.BOT, headerBack.nav.selectedTab)
        assertEquals(PdshRoute.Bot, headerBack.nav.current)
        assertEquals(0, headerBack.depth)
        assertFalse(headerBack.pushBack.canConsumeBack)

        val systemBack = inDiscover.applyPushState(inDiscover.pushBack.copy(stackDepths = emptyMap()))
        assertEquals(HomeTab.BOT, systemBack.nav.selectedTab)
        assertEquals(PdshRoute.Bot, systemBack.nav.current)
        assertEquals(0, systemBack.depth)

        val inBluetooth = inDiscover.push(PdshRoute.Bluetooth)
        assertEquals(HomeTab.BOT, inBluetooth.nav.selectedTab)
        assertEquals(2, inBluetooth.depth)
        val backToDiscover = inBluetooth.pop()
        assertEquals(HomeTab.BOT, backToDiscover.nav.selectedTab)
        assertEquals(PdshRoute.Discover, backToDiscover.nav.current)
        assertEquals(1, backToDiscover.depth)
    }
}
