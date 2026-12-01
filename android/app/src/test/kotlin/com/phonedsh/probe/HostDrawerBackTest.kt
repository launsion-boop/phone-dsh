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
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.ui.bot.page.drawer.BotDrawer
import com.phonedsh.ui.bot.state.BotDrawerIntent
import com.phonedsh.ui.nav.BackCoordinator
import com.phonedsh.ui.nav.HomeDrawer
import com.phonedsh.ui.nav.HomeDrawerFacts
import com.phonedsh.ui.nav.HomeTab
import com.phonedsh.ui.nav.PdshMeLocalOverlay
import com.phonedsh.ui.nav.PdshNavState
import com.phonedsh.ui.nav.PdshRevealSide
import com.phonedsh.ui.nav.PdshRoute
import com.phonedsh.ui.nav.PushBackState
import com.phonedsh.ui.nav.PushOverlay
import com.phonedsh.ui.nav.dispatchBack
import com.phonedsh.ui.page.PcDrawerBackend
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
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

    @Test
    fun `BotDrawer select and create dismiss recessed left sidebar while management actions keep it open`() {
        assertTrue(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Select("bot-2")))
        assertTrue(
            shouldDismissLeftSidebarForBotIntent(
                BotDrawerIntent.Create("Helper", BotFishColor.WHITE, BotFishHairstyle.LONG),
            ),
        )
        assertTrue(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Close))
        assertTrue(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Appearance("bot-2")))

        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Rename("bot-2", "Renamed")))
        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.SetMain("bot-2")))
        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.SetHidden("bot-2", true)))
        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Delete("bot-2")))
        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Manage))
        assertFalse(shouldDismissLeftSidebarForBotIntent(BotDrawerIntent.Retry))
    }

    @Test
    fun `resetTo Chat from recessed left DSH sidebar clears revealedSide and drawer back layer`() {
        val leftOpen = HostBackChain(nav = PdshNavState(listOf(PdshRoute.Chat)))
            .openSide(PdshRevealSide.LEFT)
        assertEquals(PdshRevealSide.LEFT, leftOpen.revealedSide)
        assertTrue(leftOpen.drawerOpen)
        assertTrue(PushOverlay.DRAWER in leftOpen.pushBack.overlays)

        val landed = leftOpen.resetTo(PdshRoute.Chat)
        assertEquals(PdshRevealSide.NONE, landed.revealedSide)
        assertFalse(landed.drawerOpen)
        assertTrue(landed.pushBack.overlays.isEmpty())
        assertNull(landed.meLocalOverlay)
        assertEquals(PdshRoute.Chat, landed.nav.current)
        assertEquals(0, landed.depth)
    }

    @Test
    fun `direct Me level-2 routes return to recessed Me and preserve Bot workspace on both header and system back`() {
        val routes = listOf(
            PdshRoute.ModelProvider,
            PdshRoute.Automation,
            PdshRoute.PhonePermissions,
            PdshRoute.WorkspaceFolders,
            PdshRoute.Bluetooth,
            PdshRoute.ConnectedComputer,
            PdshRoute.TonoAccount,
            PdshRoute.Configuration,
            PdshRoute.AgentPresets,
        )
        for (startTab in listOf(HomeTab.BOT, HomeTab.TASKS)) {
            val meOpen = HostBackChain(
                nav = PdshNavState(stacks = mapOf(startTab to listOf(PdshRoute.Chat)), selectedTab = startTab),
            ).openSide(PdshRevealSide.RIGHT)

            for (route in routes) {
                val pushed = meOpen.pushFromMe(route)
                assertEquals(route, pushed.nav.current)
                assertEquals(1, pushed.depth)
                assertEquals(PdshRevealSide.RIGHT, pushed.revealedSide)
                assertNull(pushed.meLocalOverlay)
                assertFalse(PushOverlay.DRAWER in pushed.pushBack.overlays)

                // Header back (<) returns to recessed Me with DRAWER re-armed and original tab preserved.
                val afterHeaderBack = pushed.pop()
                assertEquals(PdshRoute.Chat, afterHeaderBack.nav.current)
                assertEquals(0, afterHeaderBack.depth)
                assertEquals(PdshRevealSide.RIGHT, afterHeaderBack.revealedSide)
                assertEquals(startTab, afterHeaderBack.nav.selectedTab)
                assertTrue(PushOverlay.DRAWER in afterHeaderBack.pushBack.overlays)

                // System back behaves identically, then a second system back closes Me to Chat.
                val sysPop = dispatchBack(pushed.pushBack)
                assertFalse(sysPop.exited)
                val afterSysBack1 = pushed.applyPushState(sysPop.state)
                assertEquals(PdshRoute.Chat, afterSysBack1.nav.current)
                assertEquals(PdshRevealSide.RIGHT, afterSysBack1.revealedSide)
                assertEquals(startTab, afterSysBack1.nav.selectedTab)
                assertTrue(PushOverlay.DRAWER in afterSysBack1.pushBack.overlays)

                val sysCloseMe = dispatchBack(afterSysBack1.pushBack)
                assertFalse(sysCloseMe.exited)
                val afterSysBack2 = afterSysBack1.applyPushState(sysCloseMe.state)
                assertEquals(PdshRevealSide.NONE, afterSysBack2.revealedSide)
                assertEquals(startTab, afterSysBack2.nav.selectedTab)
                assertFalse(afterSysBack2.drawerOpen)
            }
        }
    }

    @Test
    fun `multi-level Me overlay to level-3 and level-4 routes unwinds step by step back to overlay then Me then Chat`() {
        val meOpen = HostBackChain(nav = initialHostNavState(probeFaceOnLaunch = false))
            .openSide(PdshRevealSide.RIGHT)

        // Level 2: Me -> 远程与扩展连接 (local overlay)
        val remoteOverlay = meOpen.openMeLocalOverlay(PdshMeLocalOverlay.REMOTE_CONNECTIONS)
        assertEquals(PdshRevealSide.RIGHT, remoteOverlay.revealedSide)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, remoteOverlay.meLocalOverlay)
        assertEquals(PdshRoute.Chat, remoteOverlay.nav.current)

        // Level 3: 远程与扩展连接 -> MCP (and Level 4 -> McpEditor)
        val onMcp = remoteOverlay.pushFromMeOverlay(PdshRoute.Mcp)
        assertEquals(PdshRoute.Mcp, onMcp.nav.current)
        assertEquals(1, onMcp.depth)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, onMcp.meLocalOverlay)
        assertEquals(PdshRevealSide.RIGHT, onMcp.revealedSide)

        val onEditor = onMcp.navigateFromDrawer(PdshRoute.McpEditor(null))
        assertEquals(PdshRoute.McpEditor(null), onEditor.nav.current)
        assertEquals(2, onEditor.depth)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, onEditor.meLocalOverlay)

        // Unwind via header back (<): McpEditor -> MCP -> REMOTE_CONNECTIONS -> Me -> Chat
        val backToMcp = onEditor.pop()
        assertEquals(PdshRoute.Mcp, backToMcp.nav.current)
        assertEquals(1, backToMcp.depth)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, backToMcp.meLocalOverlay)

        val backToOverlay = backToMcp.pop()
        assertEquals(PdshRoute.Chat, backToOverlay.nav.current)
        assertEquals(0, backToOverlay.depth)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, backToOverlay.meLocalOverlay)
        assertEquals(PdshRevealSide.RIGHT, backToOverlay.revealedSide)
        assertTrue(PushOverlay.DRAWER in backToOverlay.pushBack.overlays)

        val backToMe = backToOverlay.closeMeLocalOverlay()
        assertNull(backToMe.meLocalOverlay)
        assertEquals(PdshRevealSide.RIGHT, backToMe.revealedSide)
        assertTrue(PushOverlay.DRAWER in backToMe.pushBack.overlays)

        val backToChat = backToMe.pop()
        assertEquals(PdshRevealSide.NONE, backToChat.revealedSide)
        assertNull(backToChat.meLocalOverlay)
        assertEquals(HomeTab.BOT, backToChat.nav.selectedTab)

        // Unwind the same stack via Android system back (BackCoordinator / dispatchBack)
        val sys1 = onEditor.applyPushState(dispatchBack(onEditor.pushBack).state)
        assertEquals(PdshRoute.Mcp, sys1.nav.current)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, sys1.meLocalOverlay)

        val sys2 = sys1.applyPushState(dispatchBack(sys1.pushBack).state)
        assertEquals(PdshRoute.Chat, sys2.nav.current)
        assertEquals(PdshMeLocalOverlay.REMOTE_CONNECTIONS, sys2.meLocalOverlay)
        assertEquals(PdshRevealSide.RIGHT, sys2.revealedSide)

        val sys3 = sys2.applyPushState(dispatchBack(sys2.pushBack).state)
        assertNull(sys3.meLocalOverlay)
        assertEquals(PdshRevealSide.RIGHT, sys3.revealedSide)
        assertTrue(PushOverlay.DRAWER in sys3.pushBack.overlays)

        val sys4 = sys3.applyPushState(dispatchBack(sys3.pushBack).state)
        assertEquals(PdshRevealSide.NONE, sys4.revealedSide)
        assertFalse(sys4.drawerOpen)
        assertEquals(HomeTab.BOT, sys4.nav.selectedTab)
    }

    @Test
    fun `sidebar Bot and DSH switching keeps recessed left sidebar open and syncs drawer kind`() {
        val botLeft = HostBackChain(nav = initialHostNavState(probeFaceOnLaunch = false))
            .openSide(PdshRevealSide.LEFT)
        assertEquals(HomeTab.BOT, botLeft.nav.selectedTab)
        assertEquals(PdshRevealSide.LEFT, botLeft.revealedSide)
        assertEquals(HostDrawerKind.BOT, drawerKindForTab(botLeft.nav.selectedTab))

        // Bot -> DSH inside the open left sidebar keeps revealedSide == LEFT and switches drawer kind to DSH.
        val dshLeft = botLeft.switchWorkspaceModeFromSidebar(HomeTab.TASKS)
        assertEquals(HomeTab.TASKS, dshLeft.nav.selectedTab)
        assertEquals(PdshRevealSide.LEFT, dshLeft.revealedSide)
        assertTrue(dshLeft.drawerOpen)
        assertTrue(PushOverlay.DRAWER in dshLeft.pushBack.overlays)
        assertEquals(HostDrawerKind.DSH, drawerKindForTab(dshLeft.nav.selectedTab))

        // DSH -> Bot inside the open left sidebar keeps revealedSide == LEFT and switches drawer kind to BOT.
        val backToBotLeft = dshLeft.switchWorkspaceModeFromSidebar(HomeTab.BOT)
        assertEquals(HomeTab.BOT, backToBotLeft.nav.selectedTab)
        assertEquals(PdshRevealSide.LEFT, backToBotLeft.revealedSide)
        assertTrue(backToBotLeft.drawerOpen)
        assertEquals(HostDrawerKind.BOT, drawerKindForTab(backToBotLeft.nav.selectedTab))

        // Re-tapping the currently selected workspace closes the sidebar back to chat.
        val closed = backToBotLeft.switchWorkspaceModeFromSidebar(HomeTab.BOT)
        assertEquals(PdshRevealSide.NONE, closed.revealedSide)
        assertFalse(closed.drawerOpen)
    }

    @Test
    fun `PC workspace chat placeholder activates only on DSH chat root with PC backend selected`() {
        assertTrue(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = false,
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.Chat,
                pcBackend = PcDrawerBackend.PC,
                probeOpen = false,
            ),
        )
        assertFalse(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = false,
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.Chat,
                pcBackend = PcDrawerBackend.PHONE,
                probeOpen = false,
            ),
        )
        assertFalse(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = false,
                selectedTab = HomeTab.BOT,
                currentRoute = PdshRoute.Chat,
                pcBackend = PcDrawerBackend.PC,
                probeOpen = false,
            ),
        )
        assertFalse(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = false,
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.PcPairing,
                pcBackend = PcDrawerBackend.PC,
                probeOpen = false,
            ),
        )
        assertFalse(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = true,
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.Chat,
                pcBackend = PcDrawerBackend.PC,
                probeOpen = false,
            ),
        )
        assertFalse(
            shouldShowPcWorkspaceChatPlaceholder(
                showBotPlaceholder = false,
                selectedTab = HomeTab.TASKS,
                currentRoute = PdshRoute.Chat,
                pcBackend = PcDrawerBackend.PC,
                probeOpen = true,
            ),
        )
    }
}
