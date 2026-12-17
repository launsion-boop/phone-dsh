// G4/G5: render key pages in English and prove no Chinese reaches the screen or TalkBack (i18n v1, README section 6).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import androidx.compose.foundation.layout.Box
import com.phonedsh.ui.page.phonePermissionSummaryText
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.page.PermissionDefaultsPage
import com.phonedsh.ui.page.PermissionDefaultsState
import com.phonedsh.ui.page.PermissionTier
import com.phonedsh.ui.page.SettingsFacts
import com.phonedsh.ui.page.SettingsLanguage
import com.phonedsh.ui.page.SettingsPageMode
import com.phonedsh.ui.page.SettingsPage
import com.phonedsh.ui.page.SettingsPreferences
import com.phonedsh.ui.state.EngineLifecycleFacts
import com.phonedsh.ui.state.EngineLifecycleStatus
import com.phonedsh.ui.page.SettingsScreenState
import com.phonedsh.ui.page.TonoAccountFacts
import com.phonedsh.ui.page.TonoAccountPage
import com.phonedsh.ui.page.TonoCloudTasksStatus
import com.phonedsh.ui.page.AboutFacts
import com.phonedsh.ui.page.AboutPage
import com.phonedsh.ui.page.AboutScreenState
import com.phonedsh.ui.page.ArchivedSessionsPage
import com.phonedsh.ui.page.ArchivedSessionsPageState
import com.phonedsh.ui.page.AutomationFacts
import com.phonedsh.ui.page.AutomationScreenState
import com.phonedsh.ui.page.ConnectorsPage
import com.phonedsh.ui.page.EgressAllowListFacts
import com.phonedsh.ui.page.EgressAllowListPage
import com.phonedsh.ui.page.EgressAllowListScreenState
import com.phonedsh.ui.page.EgressRule
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.GeneralDisplaySettingsPage
import com.phonedsh.ui.page.NativeAutomationPage
import com.phonedsh.ui.page.PhonePermissionsFacts
import com.phonedsh.ui.page.PhonePermissionsPage
import com.phonedsh.ui.page.PhonePermissionsScreenState
import com.phonedsh.ui.page.SessionListing
import com.phonedsh.ui.page.WorkspaceFolder
import com.phonedsh.ui.page.WorkspaceFoldersPage
import com.phonedsh.ui.page.WorkspaceFoldersScreenState
import com.phonedsh.ui.page.WorkspaceFoldersSnapshot
import java.time.ZoneId
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
import com.phonedsh.ui.SpecFixtures
import com.phonedsh.ui.bot.driver.BotChatModel
import com.phonedsh.ui.bot.driver.FixtureBotChatDriver
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.page.chat.BotChatPage
import com.phonedsh.ui.bot.page.chat.WithBotPageActive
import com.phonedsh.ui.bot.page.drawer.BotPageFixtures
import com.phonedsh.ui.bot.page.drawer.BotDrawer
import com.phonedsh.ui.bot.state.BotUiContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * English sweep. Each test mounts one page under `PdshTheme(languageId = "en")` with fixture
 * facts, reads every node of the UNMERGED semantics tree (text, editable text, content
 * description, state description, error) and fails on any CJK character that is not part of a
 * user-data string the fixture itself put there (the per-page allowlist).
 *
 * Only pages that pass belong here; do not add `@Ignore`. Phase C grows the list.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class EnglishSweepTest {
    @get:Rule
    val compose = createComposeRule()

    private fun isCjk(c: Char): Boolean =
        c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF || c.code in 0x3000..0x303F ||
            c.code in 0xFF00..0xFFEF || c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF

    private fun everyString(): List<String> {
        val nodes = compose.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes()
        return nodes.flatMap { node ->
            val config = node.config
            buildList {
                config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
                config.getOrNull(SemanticsProperties.EditableText)?.let { add(it.text) }
                config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { add(it) }
                config.getOrNull(SemanticsProperties.StateDescription)?.let { add(it) }
                config.getOrNull(SemanticsProperties.Error)?.let { add(it) }
            }
        }
    }

    private fun assertEnglishOnly(page: String, userData: Set<String> = emptySet(), content: @Composable () -> Unit) {
        compose.setContent { PdshTheme(languageId = "en") { content() } }
        compose.waitForIdle()
        val strings = everyString()
        assertTrue("$page rendered no text at all", strings.any { it.isNotBlank() })
        // User data the fixture put on the page may sit inside a localized sentence ("Restore <title>"),
        // so it is removed before looking for CJK; any other CJK character is still an offender.
        val offenders = strings.filter { text ->
            userData.fold(text) { rest, data -> rest.replace(data, "") }.any(::isCjk)
        }.distinct()
        if (offenders.isNotEmpty()) System.err.println("G4-CJK page=$page ${offenders.joinToString(" | ")}")
        assertTrue("$page shows Chinese in English mode: $offenders", offenders.isEmpty())
    }

    @Test
    fun `account signed out`() = assertEnglishOnly("TonoAccount.signedOut") {
        TonoAccountPage(
            facts = TonoAccountFacts(available = true),
            onBack = {}, onRequestCode = {}, onSignIn = {}, onSignOut = {}, languageId = "en",
        )
    }

    @Test
    fun `account signed in`() = assertEnglishOnly("TonoAccount.signedIn") {
        TonoAccountPage(
            facts = TonoAccountFacts(
                available = true,
                signedIn = true,
                phoneHint = "1234",
                creditsShown = true,
                creditsAvailable = "10.00",
                creditsClaimable = true,
                cloudTasksEnabled = true,
                cloudTasksStatusKind = TonoCloudTasksStatus.ON,
            ),
            onBack = {}, onRequestCode = {}, onSignIn = {}, onSignOut = {}, languageId = "en",
        )
    }

    @Test
    fun `me tab`() = assertEnglishOnly("Settings.meTab") {
        SettingsPage(
            state = SettingsScreenState.from(
                SettingsFacts(
                    preferences = SettingsPreferences(language = SettingsLanguage.EN),
                    providerSetupRequired = true,
                    phonePermissionSummary = phonePermissionSummaryText(1, 5),
                    engineLifecycle = EngineLifecycleFacts(status = EngineLifecycleStatus.RUNNING),
                ),
            ),
            onNavigate = {}, onToggleBackgroundKeepAlive = {}, onSelectBusyEnterMode = {}, onBack = {},
            onOpenPhonePermissions = {}, onOpenArchivedSessions = {},
            mode = SettingsPageMode.TAB, connectedComputerValue = "未配对", onOpenConnectedComputer = {},
        )
    }

    @Test
    fun `permission defaults`() = assertEnglishOnly("PermissionDefaults") {
        PermissionDefaultsPage(
            state = PermissionDefaultsState.from(
                selected = PermissionTier.VIEW_ONLY,
                languageId = "en",
                availableTiers = setOf(PermissionTier.VIEW_ONLY, PermissionTier.WORKSPACE_WRITE),
                writable = true,
            ),
            onSelect = {}, onBack = {},
        )
    }

    private fun settingsState(): SettingsScreenState = SettingsScreenState.from(
        SettingsFacts(
            preferences = SettingsPreferences(language = SettingsLanguage.EN),
            providerSetupRequired = true,
            engineLifecycle = EngineLifecycleFacts(status = EngineLifecycleStatus.RUNNING),
        ),
    )

    @Test
    fun `more settings`() = assertEnglishOnly("Settings.more") {
        SettingsPage(
            state = settingsState(),
            onNavigate = {}, onToggleBackgroundKeepAlive = {}, onSelectBusyEnterMode = {}, onBack = {},
            onOpenPhonePermissions = {}, onOpenArchivedSessions = {},
            mode = SettingsPageMode.MORE,
        )
    }

    @Test
    fun `general and display`() = assertEnglishOnly("Settings.generalDisplay") {
        GeneralDisplaySettingsPage(
            state = settingsState(),
            onNavigate = {}, onToggleBackgroundKeepAlive = {}, onSelectBusyEnterMode = {}, onBack = {},
        )
    }

    @Test
    fun `network access with rules`() = assertEnglishOnly("Egress.rules") {
        EgressAllowListPage(
            state = EgressAllowListScreenState.from(
                EgressAllowListFacts(
                    rules = listOf(
                        EgressRule(id = "r1", host = "api.deepseek.com", scheme = "https"),
                        EgressRule(id = "r2", host = "*.example.com", scheme = "https", port = 8443),
                    ),
                    writable = FactState.YES,
                ),
            ),
            onBack = {}, onToggleSection = {},
            onToggleAllowAll = {}, onRestoreDefaults = {}, onAddRule = {}, onRemoveRule = {},
        )
    }

    @Test
    fun `network access read only and deny all`() = assertEnglishOnly("Egress.denyAll") {
        EgressAllowListPage(
            state = EgressAllowListScreenState.from(EgressAllowListFacts(rules = emptyList())),
            onBack = {}, onToggleSection = {},
        )
    }

    @Test
    fun `phone permissions`() = assertEnglishOnly("PhonePermissions") {
        PhonePermissionsPage(
            state = PhonePermissionsScreenState.from(PhonePermissionsFacts()),
        )
    }

    @Test
    fun `folders empty`() = assertEnglishOnly("Folders.empty") {
        WorkspaceFoldersPage(
            state = WorkspaceFoldersScreenState.from(WorkspaceFoldersSnapshot(folders = emptyList())),
            onBack = {}, onOpenFiles = {}, onSwitch = {}, onBeginCreate = {}, onDraftChange = {},
            onCancelCreate = {}, onCreate = {}, onDeleteRequest = {}, onDeleteConfirm = {}, onDeleteCancel = {},
        )
    }

    @Test
    fun `folders with user named folder`() =
        assertEnglishOnly("Folders.list", userData = setOf("项目甲")) {
            WorkspaceFoldersPage(
                state = WorkspaceFoldersScreenState.from(
                    WorkspaceFoldersSnapshot(
                        folders = listOf(WorkspaceFolder(id = "f1", name = "项目甲", sessionCount = 3)),
                        selectedID = "f1",
                        writable = FactState.NO,
                    ),
                ),
                onBack = {}, onOpenFiles = {}, onSwitch = {}, onBeginCreate = {}, onDraftChange = {},
                onCancelCreate = {}, onCreate = {}, onDeleteRequest = {}, onDeleteConfirm = {}, onDeleteCancel = {},
            )
        }

    @Test
    fun `scheduled tasks empty`() = assertEnglishOnly("Automation.empty") {
        NativeAutomationPage(
            state = AutomationScreenState.from(AutomationFacts()),
            onBack = {}, onOpenDetail = {}, onOpenHistory = {}, onBackToCatalog = {},
            onNewSchedule = {}, onRefresh = {},
        )
    }

    @Test
    fun `about`() = assertEnglishOnly("About") {
        AboutPage(
            state = AboutScreenState.from(AboutFacts(version = "0.1.0", buildNumber = "42")),
            onToggleSection = {}, onBack = {}, onOpenLicenses = {}, onOpenDeveloper = {},
        )
    }

    @Test
    fun `archived sessions empty and listed`() = assertEnglishOnly("Archived", userData = setOf("旧会话")) {
        ArchivedSessionsPage(
            state = ArchivedSessionsPageState.from(
                sessions = listOf(SessionListing(id = "s1", title = "旧会话", updatedAtMs = 1_700_000_000_000L)),
                nowMs = 1_700_100_000_000L,
                zone = ZoneId.of("UTC"),
            ),
            onBack = {}, onRestore = {},
        )
    }

    @Test
    fun `archived sessions none`() = assertEnglishOnly("Archived.none") {
        ArchivedSessionsPage(
            state = ArchivedSessionsPageState.from(
                sessions = emptyList(), nowMs = 1_700_100_000_000L, zone = ZoneId.of("UTC"),
            ),
            onBack = {},
        )
    }

    @Test
    fun `discover devices`() = assertEnglishOnly("Discover.devices") {
        ConnectorsPage(onOpen = {}, onOpenPluginsTools = {}, languageId = "en")
    }

    private val fishSlot: BotFishSlot = { _, _, crowned, size, _, modifier ->
        Box(modifier.size(size).testTag(if (crowned) "sweep.fish.crowned" else "sweep.fish"))
    }

    @Test
    fun `bot drawer`() {
        val entry = BotPageFixtures.rosterEntry()
        assertEnglishOnly("Bot.drawer", userData = setOf(entry.name, entry.description)) {
            BotDrawer(
                entries = listOf(entry),
                selection = null,
                onIntent = {},
                fish = fishSlot,
                now = BotPageFixtures.pinnedNow,
                error = null,
                persistent = false,
                onClose = {},
            )
        }
    }

    @Test
    fun `bot chat welcome`() {
        val fixtures = SpecFixtures.repoJson("spec/ui/v1/bot/golden/fixtures.json")
        val model = BotChatModel(
            context = BotUiContext(botID = "main", botName = "Bot"),
            driver = FixtureBotChatDriver.fromJson(fixtures = fixtures, scenario = "empty", actionResults = emptyList()),
            clock = { 1_760_000_000_000L },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        )
        model.start()
        assertEnglishOnly("Bot.chatWelcome") {
            val state by model.state.collectAsState()
            WithBotPageActive(true) {
                BotChatPage(
                    state = state, fish = fishSlot,
                    onDraftChange = model::setDraft, onSend = model::send, onStop = model::stop,
                    onAnswer = model::answer, onDismiss = model::dismiss, onApproval = model::decide,
                    onChecklistProgress = model::noteChecklistProgress, onChecklistSend = model::sendChecklist,
                    onLoadHistory = model::loadHistory, onTick = { model.tick() },
                    onInteraction = model::noteInteraction, onOpenInfo = {}, onConnectDevice = {},
                    onAttach = {}, onRemoveAttachment = model::removeDraftAttachment,
                    onDismissAttachmentNotice = model::dismissAttachmentNotice,
                )
            }
        }
    }

    // Mutation checks: the sweep must be able to fail, or a green run proves nothing.

    @Test(expected = AssertionError::class)
    fun `sweep fails on Chinese visible text`() = assertEnglishOnly("probe.text") {
        Text("Hello")
        Text("新建")
    }

    @Test(expected = AssertionError::class)
    fun `sweep fails on Chinese content description`() = assertEnglishOnly("probe.a11y") {
        Box(Modifier.semantics { contentDescription = "返回" }) { Text("Back") }
    }

    @Test
    fun `sweep accepts a fixture user data string on the allowlist and nothing else`() =
        assertEnglishOnly("probe.userData", userData = setOf("日常")) {
            Text("日常")
            Text("Daily")
        }
}
