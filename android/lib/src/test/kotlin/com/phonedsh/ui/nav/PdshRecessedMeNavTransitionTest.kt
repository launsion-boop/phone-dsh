// Recessed Me route transition & state-preservation contracts (BUG-AND-756).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiTags
import com.phonedsh.ui.page.SettingsScreenState
import com.phonedsh.ui.page.UiPageTags
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshRecessedMeNavTransitionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `recessed Me root push and pop disable horizontal slide while level-2 to level-3 keeps push and pop`() {
        // From recessed Me: Chat (depth 1) -> ModelProvider (depth 2) must NOT slide Chat over Me.
        assertEquals(
            NavRouteTransitionKind.NONE,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Chat,
                fromTab = HomeTab.BOT,
                fromStackDepth = 1,
                fromIsBotChat = true,
                fromSheetPageId = null,
                fromMeRevealed = true,
                toRoute = PdshRoute.ModelProvider,
                toTab = HomeTab.BOT,
                toStackDepth = 2,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = true,
            ),
        )
        // Pop back to Chat (depth 2 -> 1) while recessed Me is open must NOT clip exiting route at -312dp.
        assertEquals(
            NavRouteTransitionKind.NONE,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.ModelProvider,
                fromTab = HomeTab.BOT,
                fromStackDepth = 2,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = true,
                toRoute = PdshRoute.Chat,
                toTab = HomeTab.BOT,
                toStackDepth = 1,
                toIsBotChat = true,
                toSheetPageId = null,
                toMeRevealed = true,
            ),
        )
        // Level-2 <-> Level-3 (Ssh depth 2 <-> SshEditor depth 3) while Me is open keeps smooth GPU push/pop.
        assertEquals(
            NavRouteTransitionKind.PUSH,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Ssh,
                fromTab = HomeTab.BOT,
                fromStackDepth = 2,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = true,
                toRoute = PdshRoute.SshEditor(null),
                toTab = HomeTab.BOT,
                toStackDepth = 3,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = true,
            ),
        )
        assertEquals(
            NavRouteTransitionKind.POP,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.SshEditor(null),
                fromTab = HomeTab.BOT,
                fromStackDepth = 3,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = true,
                toRoute = PdshRoute.Ssh,
                toTab = HomeTab.BOT,
                toStackDepth = 2,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = true,
            ),
        )
        // Non-recessed chat root -> Discover (depth 1 <-> 2) keeps smooth GPU push/pop.
        assertEquals(
            NavRouteTransitionKind.PUSH,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Chat,
                fromTab = HomeTab.TASKS,
                fromStackDepth = 1,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = false,
                toRoute = PdshRoute.Discover,
                toTab = HomeTab.TASKS,
                toStackDepth = 2,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = false,
            ),
        )
        assertEquals(
            NavRouteTransitionKind.POP,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Discover,
                fromTab = HomeTab.TASKS,
                fromStackDepth = 2,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = false,
                toRoute = PdshRoute.Chat,
                toTab = HomeTab.TASKS,
                toStackDepth = 1,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = false,
            ),
        )
        // Sheet swaps and workspace switches never run horizontal slide.
        assertEquals(
            NavRouteTransitionKind.NONE,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Chat,
                fromTab = HomeTab.TASKS,
                fromStackDepth = 1,
                fromIsBotChat = false,
                fromSheetPageId = null,
                fromMeRevealed = false,
                toRoute = PdshRoute.Automation,
                toTab = HomeTab.TASKS,
                toStackDepth = 2,
                toIsBotChat = false,
                toSheetPageId = "automation",
                toMeRevealed = false,
            ),
        )
        assertEquals(
            NavRouteTransitionKind.NONE,
            resolveNavRouteTransition(
                fromRoute = PdshRoute.Chat,
                fromTab = HomeTab.BOT,
                fromStackDepth = 1,
                fromIsBotChat = true,
                fromSheetPageId = null,
                fromMeRevealed = false,
                toRoute = PdshRoute.Chat,
                toTab = HomeTab.TASKS,
                toStackDepth = 1,
                toIsBotChat = false,
                toSheetPageId = null,
                toMeRevealed = false,
            ),
        )
    }

    @Test
    fun `recessed Me panel routes all 15 entries to live destinations or local overlays`() {
        val navigated = mutableListOf<PdshRoute>()
        val overlays = mutableListOf<PdshMeLocalOverlay>()
        compose.setContent {
            PdshTheme(languageId = "zh") {
                PdshRecessedMePanel(
                    facts = PdshNavFacts(),
                    onClose = {},
                    onNavigate = { navigated += it },
                    onHostAction = {},
                    onOpenLocalOverlay = { overlays += it },
                )
            }
        }
        compose.waitForIdle()

        fun clickRow(id: String) {
            val tag = UiPageTags.SETTINGS_INDEX_ROW_PREFIX + id
            compose.onNodeWithTag(UiTags.SETTINGS_LIST).performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performClick()
        }

        val routeRows = listOf(
            "me.tonoAccount" to PdshRoute.TonoAccount,
            "me.modelProvider" to PdshRoute.ModelProvider,
            "me.agentPresets" to PdshRoute.AgentPresets,
            "me.pluginsTools" to PdshRoute.Configuration,
            "me.devices" to PdshRoute.Bluetooth,
            SettingsScreenState.CONNECTED_COMPUTER_ROW_ID to PdshRoute.ConnectedComputer,
            "me.schedules" to PdshRoute.Automation,
            "me.folders" to PdshRoute.WorkspaceFolders,
            "me.phonePermissions" to PdshRoute.PhonePermissions,
            "me.network" to PdshRoute.Egress,
        )
        routeRows.forEach { (id, expected) ->
            clickRow(id)
            assertEquals("row $id must route to $expected", expected, navigated.lastOrNull())
        }
        assertEquals(routeRows.map { it.second }, navigated)

        val overlayRows = listOf(
            "me.remoteConnections" to PdshMeLocalOverlay.REMOTE_CONNECTIONS,
            "me.archivedSessions" to PdshMeLocalOverlay.ARCHIVED_SESSIONS,
            "me.permissionDefaults" to PdshMeLocalOverlay.PERMISSION_DEFAULTS,
            "me.generalDisplay" to PdshMeLocalOverlay.GENERAL_DISPLAY,
            "me.engineRuntime" to PdshMeLocalOverlay.ENGINE_RUNTIME,
            "me.about" to PdshMeLocalOverlay.ABOUT_HUB,
        )
        overlayRows.forEach { (id, expected) ->
            clickRow(id)
            assertEquals("row $id must open overlay $expected", expected, overlays.lastOrNull())
        }
        assertEquals(overlayRows.map { it.second }, overlays)
    }
}
