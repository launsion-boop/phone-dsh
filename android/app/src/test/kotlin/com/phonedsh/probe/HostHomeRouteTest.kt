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
}
