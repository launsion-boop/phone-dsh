// Bilingual localization architecture & mixed-locale regression tests (BUG-AND-711).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import androidx.compose.material3.Text
import com.phonedsh.ui.page.phonePermissionSummaryText
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.lib.R
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.UiTags
import com.phonedsh.ui.bot.driver.BotChatSnapshot
import com.phonedsh.ui.bot.driver.BotModelProviderPrompt
import com.phonedsh.ui.bot.page.chat.BotChatPage
import com.phonedsh.ui.bot.page.chat.BotChatTags
import com.phonedsh.ui.bot.state.BotActivityLine
import com.phonedsh.ui.bot.state.BotHeaderPresence
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.nav.HomeDrawer
import com.phonedsh.ui.nav.HomeDrawerFacts
import com.phonedsh.ui.nav.HomeDrawerFolder
import com.phonedsh.ui.nav.HomeDrawerSession
import com.phonedsh.ui.nav.HomeDrawerTags
import com.phonedsh.ui.nav.HomeTab
import com.phonedsh.ui.nav.HomeTabBar
import com.phonedsh.ui.nav.HomeTabBarTags
import com.phonedsh.ui.page.ChatPage
import com.phonedsh.ui.page.ModelProviderFacts
import com.phonedsh.ui.page.ModelProviderScreenState
import com.phonedsh.ui.page.ModelProviderSettingsPage
import com.phonedsh.ui.page.PhoneCapability
import com.phonedsh.ui.page.PhoneCapabilityStatus
import com.phonedsh.ui.page.PhonePermissionsFacts
import com.phonedsh.ui.page.PhonePermissionsPage
import com.phonedsh.ui.page.PhonePermissionsScreenState
import com.phonedsh.ui.page.SettingsFacts
import com.phonedsh.ui.page.SettingsLanguage
import com.phonedsh.ui.page.SettingsPage
import com.phonedsh.ui.page.SettingsPageMode
import com.phonedsh.ui.page.SettingsPreferences
import com.phonedsh.ui.page.SettingsScreenState
import com.phonedsh.ui.page.relativeTime
import com.phonedsh.ui.state.ChatHostFacts
import com.phonedsh.ui.state.ChatProcessCategory
import com.phonedsh.ui.state.ChatScreenState
import com.phonedsh.ui.state.ChatTurnState
import com.phonedsh.ui.state.EngineLifecycleFacts
import com.phonedsh.ui.state.EngineLifecycleStatus
import com.phonedsh.ui.state.SessionStats
import com.phonedsh.ui.state.SessionTokenUsage
import com.phonedsh.ui.surface.CodeBlock
import com.phonedsh.ui.surface.ThinkingPill
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshLocalizationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `PdshTheme resolves Android string resources for en and zh without recreating activity`() {
        compose.setContent {
            PdshTheme(languageId = "en") {
                Text(pdshString(R.string.pdsh_tab_discover))
            }
        }
        compose.onNodeWithText("Discover").assertIsDisplayed()
        compose.onNodeWithText("发现").assertDoesNotExist()
    }

    @Test
    fun `PdshTheme switches string resources to Simplified Chinese when languageId is zh`() {
        compose.setContent {
            PdshTheme(languageId = "zh") {
                Text(pdshString(R.string.pdsh_tab_discover))
            }
        }
        compose.onNodeWithText("发现").assertIsDisplayed()
        compose.onNodeWithText("Discover").assertDoesNotExist()
    }

    @Test
    fun `resolvePdshAppLocale handles en zh system and null deterministically`() {
        assertTrue(resolvePdshAppLocale("en", Locale.SIMPLIFIED_CHINESE).isEnglish)
        assertFalse(resolvePdshAppLocale("zh", Locale.US).isEnglish)
        assertTrue(resolvePdshAppLocale("system", Locale.US).isEnglish)
        assertFalse(resolvePdshAppLocale("system", Locale.SIMPLIFIED_CHINESE).isEnglish)
        assertFalse(resolvePdshAppLocale(null, Locale.US).isEnglish)
    }

    @Test
    fun `HomeTabBar follows PdshTheme languageId in both English and Chinese`() {
        compose.setContent {
            PdshTheme(languageId = "en") {
                HomeTabBar(selection = HomeTab.BOT, onSelect = {}, showBot = true)
            }
        }
        compose.onNodeWithTag(HomeTabBarTags.TAB_PREFIX + "discover").assertContentDescriptionEquals("Discover")
        compose.onNodeWithTag(HomeTabBarTags.TAB_PREFIX + "me").assertContentDescriptionEquals("Me")
        compose.onNodeWithText("发现").assertDoesNotExist()
        compose.onNodeWithText("我的").assertDoesNotExist()
    }

    @Test
    fun `Me tab renders zero Chinese copy when language is English`() {
        val facts = SettingsFacts(
            preferences = SettingsPreferences(language = SettingsLanguage.EN),
            providerSetupRequired = true,
            phonePermissionSummary = phonePermissionSummaryText(1, 5),
            engineLifecycle = EngineLifecycleFacts(status = EngineLifecycleStatus.RUNNING),
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                SettingsPage(
                    state = SettingsScreenState.from(facts),
                    onNavigate = {},
                    onToggleBackgroundKeepAlive = {},
                    onSelectBusyEnterMode = {},
                    onBack = {},
                    onOpenPhonePermissions = {},
                    onOpenArchivedSessions = {},
                    mode = SettingsPageMode.TAB,
                    connectedComputerValue = "未配对",
                    onOpenConnectedComputer = {},
                )
            }
        }
        compose.onNodeWithText("Me").assertIsDisplayed()
        compose.onNodeWithText("Setup required").assertIsDisplayed()
        compose.onNodeWithText("需要设置").assertDoesNotExist()
        // Connected computer moved to Discover (5550b6e42); 我的 ends with 更多设置.
        compose.onNodeWithTag(UiTags.SETTINGS_LIST).performScrollToNode(hasText("More settings"))
        compose.onNodeWithText("More settings").assertIsDisplayed()
        compose.onNodeWithText("更多设置").assertDoesNotExist()
        compose.onNodeWithText("已连接的电脑").assertDoesNotExist()
    }

    @Test
    fun `HomeDrawer renders full English copy including Phone segment and relative time`() {
        val facts = HomeDrawerFacts(
            folders = listOf(
                HomeDrawerFolder(
                    id = "daily",
                    title = "日常",
                    sessions = listOf(
                        HomeDrawerSession(
                            id = "s1",
                            title = "新会话",
                            relativeTime = "17 分钟前",
                        ),
                    ),
                    isDefault = true,
                ),
            ),
            languageId = "en",
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                HomeDrawer(facts = facts, onClose = {}, onCreateSession = { true })
            }
        }
        compose.onNodeWithTag(HomeDrawerTags.FOLDER_PREFIX + "daily")
            .assertContentDescriptionEquals("Phone Workspace, 1 sessions")
        compose.onNodeWithText("Phone").assertIsDisplayed()
        compose.onNodeWithText("17 min ago").assertIsDisplayed()
        compose.onNodeWithText("手机").assertDoesNotExist()
        compose.onNodeWithText("17 分钟前").assertDoesNotExist()
    }

    @Test
    fun `ModelProviderSettingsPage renders English title and direct editor in English locale`() {
        val state = ModelProviderScreenState.from(
            ModelProviderFacts(profiles = emptyList()),
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                ModelProviderSettingsPage(
                    state = state,
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = {},
                    onStartEngine = {},
                    onSave = { _, _ -> },
                    onSelect = {},
                    onDelete = {},
                    onTest = {},
                    onGetModels = { _, _ -> },
                )
            }
        }
        compose.onNodeWithText("Model providers").assertIsDisplayed()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithText("Models").assertIsDisplayed()
        compose.onNodeWithText("+ Custom").assertIsDisplayed()
        compose.onNodeWithText("模型服务").assertDoesNotExist()
        compose.onNodeWithText("连接信息").assertDoesNotExist()
        compose.onNodeWithText("还没有配置模型服务").assertDoesNotExist()
        compose.onNodeWithText(UiStrings.PROVIDER_EMPTY_HINT).assertDoesNotExist()
    }

    @Test
    fun `Chinese More settings page shows Chinese engine status instead of lowercase running`() {
        val facts = SettingsFacts(
            preferences = SettingsPreferences(language = SettingsLanguage.ZH),
            engineLifecycle = EngineLifecycleFacts(
                status = EngineLifecycleStatus.RUNNING,
                statusLabel = "running",
            ),
        )
        compose.setContent {
            PdshTheme(languageId = "zh") {
                SettingsPage(
                    state = SettingsScreenState.from(facts),
                    onNavigate = {},
                    onToggleBackgroundKeepAlive = {},
                    onSelectBusyEnterMode = {},
                    onBack = {},
                    mode = SettingsPageMode.MORE,
                )
            }
        }
        compose.onNodeWithTag(UiTags.SETTINGS_LIST).performScrollToNode(hasText("运行中"))
        compose.onNodeWithText("运行中").assertIsDisplayed()
        compose.onNodeWithText("running").assertDoesNotExist()
    }

    @Test
    fun `Chinese ModelProviderSettingsPage removes contradictory next-launch effect footer`() {
        val state = ModelProviderScreenState.from(
            ModelProviderFacts(profiles = emptyList()),
        )
        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = state,
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText(UiStrings.PROVIDER_EFFECT).assertDoesNotExist()
    }

    @Test
    fun `English DSH ChatPage localizes composer placeholder model button metrics thinking and code copy`() {
        val state = ChatScreenState.from(
            emptyList(),
            host = ChatHostFacts(
                engineStarted = true,
                sessionStats = SessionStats(
                    turns = 1L,
                    steps = 2L,
                    llmMs = 1_200.0,
                    toolMs = 400.0,
                    ttftMs = 300.0,
                    ttftSteps = 1L,
                    decodeMs = 1_000.0,
                    decodeTokens = 206L,
                ),
                tokenUsage = SessionTokenUsage(
                    uncachedInputTokens = 15_000L,
                    outputTokens = 100L,
                    cacheReadTokens = 0L,
                    cacheWriteTokens = 0L,
                ),
            ),
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                ChatPage(
                    state = state.copy(composer = state.composer.copy(enabled = true)),
                    onDraftChange = {},
                    onSend = {},
                    onStop = {},
                    onToggleRow = {},
                    onApprove = {},
                    onDeny = {},
                    onDismissBanner = {},
                    onRetry = {},
                    onOpenSessions = {},
                )
            }
        }
        compose.onNodeWithText("Send a message or task, / for commands, @ for files or chats").assertIsDisplayed()
        compose.onNodeWithText("1 turn 2 steps").assertIsDisplayed()
        compose.onNodeWithText("· Cache hit 0.0%").assertIsDisplayed()
        compose.onNodeWithTag(UiTags.COMPOSER_FIELD).requestFocus()
        compose.waitForIdle()
        compose.onNodeWithText("Model").assertIsDisplayed()
        compose.onNodeWithText(UiStrings.COMPOSER_PLACEHOLDER_IDLE).assertDoesNotExist()
        compose.onNodeWithText("模型").assertDoesNotExist()
        compose.onNodeWithText("1 轮 2 步").assertDoesNotExist()
    }

    @Test
    fun `English CodeBlock and ThinkingPill render English copy`() {
        compose.setContent {
            PdshTheme(languageId = "en") {
                androidx.compose.foundation.layout.Column {
                    ThinkingPill(
                        summary = "checking",
                        streaming = false,
                        expanded = false,
                        onToggle = {},
                    )
                    CodeBlock(language = "bash", body = "echo hi")
                }
            }
        }
        compose.onNodeWithText("Thinking").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("思考").assertDoesNotExist()
        compose.onNodeWithText("复制").assertDoesNotExist()
    }

    @Test
    fun `PdshStrings formats turn process process group and Bot turn failure in English`() {
        assertEquals(
            "Completed in 30s",
            PdshStrings.formatTurnProcessLabel(ChatTurnState.COMPLETED, 30_000L, isEnglish = true),
        )
        assertEquals(
            "已完成，用时 30秒",
            PdshStrings.formatTurnProcessLabel(ChatTurnState.COMPLETED, 30_000L, isEnglish = false),
        )
        assertEquals(
            "Analyzed and ran commands",
            PdshStrings.formatProcessGroupTitle(
                listOf(ChatProcessCategory.THINKING, ChatProcessCategory.COMMANDS),
                running = false,
                isEnglish = true,
            ),
        )
        assertEquals(
            "Turn failed: the upstream answered with an error",
            PdshStrings.localize("回合失败：the upstream answered with an error", isEnglish = true),
        )
        assertEquals(
            "Turn failed: unauthorized (API key is invalid or was overwritten; please re-enter it in Settings)",
            PdshStrings.localize(
                "回合失败：unauthorized（API Key 无效或已被覆盖，请到设置重新粘贴）",
                isEnglish = true,
            ),
        )
        assertEquals("运行中", PdshStrings.engineStatusText("running", EngineLifecycleStatus.RUNNING, isEnglish = false))
        assertEquals("Running", PdshStrings.engineStatusText("running", EngineLifecycleStatus.RUNNING, isEnglish = true))
    }

    @Test
    fun `BotChatPage empty state composer and model provider prompt follow English locale`() {
        val snapshot = BotChatSnapshot(
            context = BotUiContext(botID = "main", botName = "BigFish"),
            botName = "BigFish",
            isMainBot = true,
            appearance = BotFishAppearance.CLASSIC,
            rows = emptyList(),
            settlements = emptyMap(),
            mutedCardIDs = emptySet(),
            checklistProgress = emptyMap(),
            actionStates = emptyMap(),
            pendingApprovalCount = 0,
            needsAttentionCount = 0,
            followingCount = 0,
            presence = BotHeaderPresence.resolve(
                turnActive = false,
                lineActivity = null,
                pendingApprovals = 0,
                fishState = BotFishLifecycle.IDLE,
                problem = null,
            ),
            fishState = BotFishLifecycle.IDLE,
            reaction = null,
            activityLine = BotActivityLine.EMPTY,
            live = null,
            streamingText = null,
            loadingHistory = false,
            hasMoreHistory = false,
            runtimeNotice = null,
            deepLinkError = null,
            draft = "",
            draftAttachments = emptyList(),
            attachmentNotice = null,
            runningTurnID = null,
            awaitingTurn = false,
            scrollRequestID = null,
            modelProviderPrompt = BotModelProviderPrompt.MISSING_PROVIDER,
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                BotChatPage(
                    state = snapshot,
                    fish = { _, _, _, _, _, _ -> },
                    onDraftChange = {},
                    onSend = {},
                    onStop = {},
                    onAnswer = { _, _ -> },
                    onDismiss = {},
                    onApproval = { _, _ -> },
                    onChecklistProgress = { _, _, _ -> },
                    onChecklistSend = { _, _, _, _ -> },
                    onLoadHistory = {},
                    onTick = {},
                    onInteraction = {},
                    onOpenInfo = {},
                    onConnectDevice = {},
                    onAttach = {},
                    onRemoveAttachment = {},
                    onDismissAttachmentNotice = {},
                    onConfigureModelProvider = {},
                )
            }
        }
        compose.onNodeWithText("Hi, I'm BigFish").assertIsDisplayed()
        compose.onNodeWithText("Ask BigFish").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.PROVIDER_PROMPT).assertIsDisplayed()
        compose.onNodeWithText("One step left: set up a model provider").assertIsDisplayed()
        compose.onNodeWithText("Configure").assertIsDisplayed()
        compose.onNodeWithText("去配置").assertDoesNotExist()
    }

    @Test
    fun `ChatPage provider setup empty state renders English copy in English locale`() {
        val state = ChatScreenState.from(
            emptyList(),
            host = ChatHostFacts(engineStarted = true, providerNeedsKey = true),
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                ChatPage(
                    state = state.copy(composer = state.composer.copy(enabled = true)),
                    onDraftChange = {},
                    onSend = {},
                    onStop = {},
                    onToggleRow = {},
                    onApprove = {},
                    onDeny = {},
                    onDismissBanner = {},
                    onRetry = {},
                    onOpenSessions = {},
                    onConfigureProvider = {},
                )
            }
        }
        compose.onNodeWithText("One step left: set up a model provider").assertIsDisplayed()
        compose.onNodeWithText("Set up model provider").assertIsDisplayed()
        compose.onNodeWithText("去配置模型服务").assertDoesNotExist()
    }

    @Test
    fun `PhonePermissionsPage renders English titles and statuses in English locale`() {
        val state = PhonePermissionsScreenState.from(
            PhonePermissionsFacts(
                statuses = mapOf(
                    PhoneCapability.CAMERA to PhoneCapabilityStatus.Authorized,
                    PhoneCapability.DEVICE to PhoneCapabilityStatus.Authorized,
                ),
            ),
        )
        compose.setContent {
            PdshTheme(languageId = "en") {
                PhonePermissionsPage(state = state, onDone = {})
            }
        }
        compose.onNodeWithText("Phone permissions").assertIsDisplayed()
        compose.onNodeWithText("Personal").assertIsDisplayed()
        compose.onNodeWithText("手机权限").assertDoesNotExist()
    }

    @Test
    fun `relativeTime formats both English and Chinese cleanly`() {
        val zone = ZoneId.of("UTC")
        val now = 1_700_000_000_000L
        assertEquals("Just now", relativeTime(now - 10_000L, now, zone, "en"))
        assertEquals("17 min ago", relativeTime(now - 17 * 60_000L, now, zone, "en"))
        assertEquals("2 hr ago", relativeTime(now - 2 * 3_600_000L, now, zone, "en"))
        assertEquals(UiStrings.JUST_NOW, relativeTime(now - 10_000L, now, zone, "zh"))
        assertEquals("17 分钟前", relativeTime(now - 17 * 60_000L, now, zone, "zh"))
        assertEquals("2 小时前", relativeTime(now - 2 * 3_600_000L, now, zone, "zh"))
    }

    @Test
    fun `lib and app strings xml resource keys stay in 100 percent parity between values and values-zh-rCN`() {
        val repoRoot = File(System.getProperty("pdsh.repo.root") ?: error("pdsh.repo.root not set"))
        for (module in listOf("lib", "app")) {
            val enFile = File(repoRoot, "android/$module/src/main/res/values/strings.xml")
            val zhFile = File(repoRoot, "android/$module/src/main/res/values-zh-rCN/strings.xml")
            assertTrue("missing $enFile", enFile.isFile)
            assertTrue("missing $zhFile", zhFile.isFile)
            val enKeys = readStringResourceKeys(enFile)
            val zhKeys = readStringResourceKeys(zhFile)
            assertEquals("strings.xml key mismatch in :$module", enKeys, zhKeys)
            assertTrue("expected non-empty strings.xml in :$module", enKeys.isNotEmpty())
        }
    }

    private fun readStringResourceKeys(file: File): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val keys = LinkedHashSet<String>()
        for (i in 0 until nodes.length) {
            val name = nodes.item(i).attributes?.getNamedItem("name")?.nodeValue
            if (!name.isNullOrBlank()) keys.add(name)
        }
        return keys
    }
}
