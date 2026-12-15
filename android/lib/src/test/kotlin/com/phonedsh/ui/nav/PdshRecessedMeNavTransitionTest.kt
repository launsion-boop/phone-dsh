// Recessed Me route transition & state-preservation contracts (BUG-AND-756).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.UiTags
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.ModelProviderFacts
import com.phonedsh.ui.page.ProviderConnectionTestFact
import com.phonedsh.ui.page.ProviderKeyFact
import com.phonedsh.ui.page.ProviderKeyStatus
import com.phonedsh.ui.page.ProviderModelDraft
import com.phonedsh.ui.page.ProviderProfile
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
    fun `updating facts on ModelProvider route preserves open editor state without recreating composable`() {
        val profile = ProviderProfile(
            id = "ds",
            name = "DeepSeek",
            model = "deepseek-flash",
            endpoint = "https://api.deepseek.com/anthropic",
            key = ProviderKeyFact(ProviderKeyStatus.CONFIGURED, "sk-1234-9f3a"),
            selected = true,
            models = listOf(ProviderModelDraft(id = "deepseek-flash", imageInput = true)),
        )
        val factsState = mutableStateOf(
            PdshNavFacts(
                modelProvider = ModelProviderFacts(
                    profiles = listOf(profile),
                    engineStarted = FactState.YES,
                    writable = FactState.YES,
                ),
            ),
        )
        compose.setContent {
            PdshTheme(languageId = "zh") {
                PdshNavHost(
                    nav = PdshNavState(listOf(PdshRoute.Chat, PdshRoute.ModelProvider)),
                    facts = factsState.value,
                    onNavigate = {},
                    onBack = {},
                    onHome = {},
                    onHostAction = {},
                    home = { BasicText("home") },
                    webSurface = {},
                    meRevealed = true,
                )
            }
        }
        compose.waitForIdle()

        // Single-page ModelProvider opens directly into the editor; edit provider name locally.
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_ROOT).assertIsDisplayed()
        val nameField = compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_FIELD_NAME}")
        nameField.performTextClearance()
        nameField.performTextInput("DeepSeek Edited")

        // Simulate host facts refresh (connection test finishes).
        compose.runOnIdle {
            factsState.value = factsState.value.copy(
                modelProvider = factsState.value.modelProvider.copy(
                    connectionTest = ProviderConnectionTestFact(
                        profileId = "ds",
                        isNew = false,
                        isTesting = false,
                        succeeded = true,
                        message = "连接正常",
                    ),
                ),
            )
        }
        compose.waitForIdle()

        // Editor must stay open with unsaved local text intact.
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_ROOT).assertIsDisplayed()
        compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_FIELD_NAME}")
            .assertIsDisplayed()
            .assertTextEquals("DeepSeek Edited")
    }

    @Test
    fun `recessed Me panel routes the six core entries to live destinations or local overlays`() {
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
            "me.modelProvider" to PdshRoute.ModelProvider,
            "me.schedules" to PdshRoute.Automation,
            "me.phonePermissions" to PdshRoute.PhonePermissions,
            "me.moreSettings" to PdshRoute.SettingsMore,
        )
        routeRows.forEach { (id, expected) ->
            clickRow(id)
            assertEquals("row $id must route to $expected", expected, navigated.lastOrNull())
        }
        assertEquals(routeRows.map { it.second }, navigated)

        // 通用与显示 moved into 更多设置 (iOS parity): 我的 opens no local overlay.
        compose.onNodeWithTag(UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.generalDisplay").assertDoesNotExist()
        assertEquals(emptyList<PdshMeLocalOverlay>(), overlays)
    }

    /** Regression (emulator 2026-12-15): the panel showed 会议录音与纪要 / Agent 浏览器 disabled. */
    @Test
    fun `recessed Me panel opens meeting recording and the agent browser when the host wires them`() {
        var meetings = 0
        var browsers = 0
        compose.setContent {
            PdshTheme(languageId = "zh") {
                PdshRecessedMePanel(
                    facts = PdshNavFacts(),
                    onClose = {},
                    onNavigate = {},
                    onHostAction = {},
                    onOpenLocalOverlay = {},
                    onOpenMeetingRecording = { meetings++ },
                    meetingRecordingSummary = "录音中",
                    onOpenBuiltInBrowser = { browsers++ },
                )
            }
        }
        compose.waitForIdle()
        listOf("me.meetingRecording", "me.builtInBrowser").forEach { id ->
            val tag = UiPageTags.SETTINGS_INDEX_ROW_PREFIX + id
            compose.onNodeWithTag(UiTags.SETTINGS_LIST).performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).assertIsEnabled().performClick()
        }
        assertEquals(1, meetings)
        assertEquals(1, browsers)
        compose.onNodeWithText("录音中", useUnmergedTree = true).assertExists()
    }
}
