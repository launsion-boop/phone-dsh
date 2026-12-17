// PR22 grouped settings index interactions.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.foundation.text.BasicText
import com.phonedsh.ui.i18n.PdshText
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.disclosure.PdshDisclosureTags
import com.phonedsh.ui.state.EngineLifecycleFacts
import com.phonedsh.ui.state.EngineLifecycleStatus
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SettingsPageTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var originalLocale: java.util.Locale

    @Before
    fun useChineseSystemLocaleForNativeCopy() {
        originalLocale = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.SIMPLIFIED_CHINESE)
    }

    @After
    fun restoreSystemLocale() {
        java.util.Locale.setDefault(originalLocale)
    }

    private fun show(
        facts: SettingsFacts = SettingsFacts(preferences = SettingsPreferences(language = SettingsLanguage.ZH)),
        onNavigate: (SettingsDestination) -> Unit = {},
        onSelectPreference: ((SettingsPreferenceChoice) -> Unit)? = null,
        onRestartEngine: (() -> Unit)? = null,
        onBack: () -> Unit = {},
        onSelectDefaultPermission: ((PermissionTier) -> Unit)? = null,
        onSelectFontFamily: ((String, String) -> Unit)? = null,
        onToggleBackgroundKeepAlive: (Boolean) -> Unit = {},
        licenseEntries: List<AndroidLicenseNotice>? = null,
        onOpenAgentPresets: (() -> Unit)? = null,
        onOpenPhonePermissions: (() -> Unit)? = null,
        onOpenPluginsTools: (() -> Unit)? = null,
        onOpenFolders: (() -> Unit)? = null,
        onOpenArchivedSessions: (() -> Unit)? = null,
        meetingRecordingSummary: String? = null,
        tab: SettingsTab = SettingsTab.GENERAL,
        tabContent: (@Composable (SettingsTab) -> Unit)? = null,
    ) {
        compose.setContent {
            PdshTheme {
                SettingsPage(
                    state = SettingsScreenState.from(facts),
                    onNavigate = onNavigate,
                    onToggleBackgroundKeepAlive = onToggleBackgroundKeepAlive,
                    onSelectBusyEnterMode = {},
                    onBack = onBack,
                    onSelectPreference = onSelectPreference,
                    onSelectFontFamily = onSelectFontFamily,
                    onSelectDefaultPermission = onSelectDefaultPermission,
                    onRestartEngine = onRestartEngine,
                    onOpenAgentPresets = onOpenAgentPresets,
                    onOpenPhonePermissions = onOpenPhonePermissions,
                    onOpenPluginsTools = onOpenPluginsTools,
                    onOpenFolders = onOpenFolders,
                    onOpenArchivedSessions = onOpenArchivedSessions,
                    meetingRecordingSummary = meetingRecordingSummary,
                    licenseEntries = licenseEntries,
                    tab = tab,
                    tabContent = tabContent,
                )
            }
        }
    }

    private fun scrollTo(label: String) {
        compose.onNodeWithTag(com.phonedsh.ui.UiTags.SETTINGS_LIST).performScrollToNode(hasText(label))
    }

    private fun scrollToTag(tag: String) {
        compose.onNodeWithTag(com.phonedsh.ui.UiTags.SETTINGS_LIST).performScrollToNode(androidx.compose.ui.test.hasTestTag(tag))
    }

    private fun openGeneralDisplay() {
        scrollToTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.generalDisplay")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.generalDisplay").performClick()
    }

    private fun scrollGeneralTo(label: String) {
        compose.onNodeWithTag(SettingsSubPageTags.GENERAL_DISPLAY_LIST).performScrollToNode(hasText(label))
    }

    private fun scrollGeneralToTag(tag: String) {
        compose.onNodeWithTag(SettingsSubPageTags.GENERAL_DISPLAY_LIST).performScrollToNode(androidx.compose.ui.test.hasTestTag(tag))
    }

    @Test
    fun `index has Plan A section inventory and no segmented tab shell`() {
        show()
        listOf("模型与智能体", "常用", "更多与关于", "开发者（仅 DEBUG）").forEach {
            scrollTo(it)
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        listOf("Tono 账号", "模型服务", "Agent 预设", "插件与工具", "会议录音与纪要",
            "定时任务", "已归档会话", "手机权限", "通用与显示",
            "文件夹", "新会话默认权限", "网络访问", "远程与扩展连接", "引擎与运行状态", "关于 XiaoZhi Bot", "板子与固件工具").forEach {
            scrollTo(it)
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("通用").assertDoesNotExist()
        scrollTo("手机权限")
        compose.onNodeWithText("手机权限").assertIsDisplayed()
    }

    @Test
    fun `saved English language selects the matching NativeText Settings copy`() {
        show(facts = SettingsFacts(
            preferences = SettingsPreferences(language = SettingsLanguage.EN),
        ))
        scrollTo("Models & agents")
        compose.onNodeWithText("Models & agents").assertIsDisplayed()
        scrollTo(UiStrings.SETTINGS_ROW_ARCHIVED_SESSIONS_EN)
        compose.onNodeWithText(UiStrings.SETTINGS_ROW_ARCHIVED_SESSIONS_EN).assertIsDisplayed()
        openGeneralDisplay()
        scrollGeneralTo(UiStrings.SETTINGS_ROW_WORK_DETAILS_EN)
        compose.onNodeWithText(UiStrings.SETTINGS_ROW_WORK_DETAILS_EN).assertIsDisplayed()
    }

    @Test
    fun `unreported preferences remain unset instead of selecting the first option`() {
        val state = SettingsScreenState.from(SettingsFacts())
        assertEquals(null, state.preferences.language)
        assertEquals(null, state.preferences.appearance)
        assertEquals(UiStrings.SETTINGS_PERMISSION_UNSET, state.row(SettingsScreenState.LANGUAGE_ROW_ID)?.value)
        assertEquals(UiStrings.SETTINGS_PERMISSION_UNSET, state.row(SettingsScreenState.APPEARANCE_ROW_ID)?.value)
        show(facts = SettingsFacts(), onSelectPreference = {})
        openGeneralDisplay()
        scrollGeneralTo("语言")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language")
            .assertTextContains(UiStrings.SETTINGS_PERMISSION_UNSET)
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language").performClick()
        scrollGeneralToTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language.option.system")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language.option.system").assertIsDisplayed()
        compose.onNodeWithContentDescription("已选择").assertDoesNotExist()
    }

    @Test
    fun `menu body expands through the shared disclosure and closes before writing`() {
        val writes = mutableListOf<SettingsPreferenceChoice>()
        show(
            facts = SettingsFacts(preferences = SettingsPreferences(
                appearance = SettingsAppearance.SYSTEM,
                language = SettingsLanguage.SYSTEM,
            )),
            onSelectPreference = { writes += it },
        )
        openGeneralDisplay()
        val rowTag = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.appearance"
        val disclosureTag = rowTag + ".disclosure"
        scrollGeneralTo("外观")
        compose.onNodeWithTag(PdshDisclosureTags.body(disclosureTag)).assertDoesNotExist()
        compose.onNodeWithTag(rowTag).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PdshDisclosureTags.body(disclosureTag)).assertExists()
        val optionTag = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.appearance.option.dark"
        scrollGeneralToTag(optionTag)
        compose.onNodeWithTag(optionTag).assertIsDisplayed()
        compose.onNodeWithTag(optionTag).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PdshDisclosureTags.body(disclosureTag)).assertDoesNotExist()
        assertEquals(
            listOf(SettingsPreferenceChoice(SettingsScreenState.APPEARANCE_ROW_ID, "dark")),
            writes,
        )
    }

    @Test
    fun `menu pickers write selected appearance and language values`() {
        val writes = mutableListOf<SettingsPreferenceChoice>()
        show(
            facts = SettingsFacts(preferences = SettingsPreferences(
                appearance = SettingsAppearance.SYSTEM,
                language = SettingsLanguage.SYSTEM,
            )),
            onSelectPreference = { writes += it },
        )
        openGeneralDisplay()
        scrollGeneralTo("外观")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.appearance").performClick()
        scrollGeneralToTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.appearance.option.dark")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.appearance.option.dark").performClick()
        scrollGeneralTo("语言")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language").performClick()
        scrollGeneralToTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language.option.en")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language.option.en").assertIsDisplayed()
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "general.language.option.en").performClick()
        assertEquals(
            listOf(
                SettingsPreferenceChoice(SettingsScreenState.APPEARANCE_ROW_ID, "dark"),
                SettingsPreferenceChoice(SettingsScreenState.LANGUAGE_ROW_ID, "en"),
            ),
            writes,
        )
    }

    @Test
    fun `host counts and permission summary are shown as supplied`() {
        show(
            facts = SettingsFacts(
                providerSetupRequired = true,
                folderCount = 3,
                archivedSessionCount = 2,
                phonePermissionSummary = phonePermissionSummaryText(2, 4),
                versionName = "0.1.0",
            ),
            onOpenPhonePermissions = {},
            onOpenFolders = {},
            onOpenArchivedSessions = {},
        )
        scrollTo("模型服务")
        compose.onNodeWithText("需要设置").assertIsDisplayed()
        // The 手机权限 row carries no "X / Y 已允许" count (matches iOS).
        compose.onNodeWithText("2 / 4 已允许").assertDoesNotExist()
        scrollTo("文件夹")
        compose.onNodeWithText("3", substring = false).assertIsDisplayed()
        scrollTo("已归档会话")
        compose.onNodeWithText("2", substring = false).assertIsDisplayed()
        scrollTo("关于 XiaoZhi Bot")
        compose.onNodeWithText("0.1.0").assertIsDisplayed()
    }

    @Test
    // Legacy Robolectric text measures one dp per glyph; native metrics reproduce the device's value width.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a long row value moves under the title whole and leaves the title visible`() {
        // The 手机权限 row has no value any more; the wrap rule is exercised on
        // another row whose value the host supplies.
        val summary = "Recording now · 12 minutes into the weekly planning meeting"
        show(
            facts = SettingsFacts(
                preferences = SettingsPreferences(language = SettingsLanguage.EN),
            ),
            meetingRecordingSummary = summary,
        )
        scrollTo("Meeting recording")
        val rowTag = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.meetingRecording"
        val row = compose.onNodeWithTag(rowTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val value = compose.onNodeWithTag(
            com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_VALUE_PREFIX + "me.meetingRecording",
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        val title = compose.onNodeWithText("Meeting recording", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val rowHeight = row.bottom - row.top
        val titleWidth = title.right - title.left
        compose.onNodeWithTag(rowTag).assertTextContains(summary)
        compose.onNodeWithTag(rowTag).assertTextContains("Meeting recording")
        // A value that does not fit beside the title goes under it (iOS LabeledContent
        // wraps), so neither is cut: the value line starts below the title, inside the row.
        assertTrue("value top ${value.top} must sit under the title bottom ${title.bottom}", value.top >= title.bottom - 1.dp)
        assertTrue("value must stay inside the row", value.right <= row.right && value.bottom <= row.bottom + 1.dp)
        val valueNode = compose.onNodeWithTag(
            com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_VALUE_PREFIX + "me.meetingRecording",
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        valueNode.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val shown = layouts.single()
        assertTrue("the moved value is shown whole, not ellipsised", !shown.isLineEllipsized(shown.lineCount - 1))
        assertTrue("title width $titleWidth collapsed", titleWidth >= 48.dp)
        assertTrue("row height $rowHeight is the unbounded-value blank row", rowHeight <= 120.dp)
    }

    @Test
    fun `engine restart is visible only when host reports it is required`() {
        show()
        scrollTo("引擎与运行状态")
        compose.onNodeWithText("重新启动引擎").assertDoesNotExist()
    }

    @Test
    fun `required engine restart invokes the host and explains no auto-retry`() {
        var restartCount = 0
        show(
            facts = SettingsFacts(engineLifecycle = EngineLifecycleFacts(
                status = EngineLifecycleStatus.FAILED,
                statusLabel = "failed",
                needsReset = true,
            )),
            onRestartEngine = { restartCount += 1 },
        )
        scrollTo("重新启动引擎")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.engineRestart").performClick()
        scrollTo(UiStrings.SETTINGS_ENGINE_RESET_FOOTER)
        compose.onNodeWithText(UiStrings.SETTINGS_ENGINE_RESET_FOOTER).assertIsDisplayed()
        assertEquals(1, restartCount)
    }

    @Test
    fun `deep entry still renders the requested tab page`() {
        show(tab = SettingsTab.PRESETS, tabContent = { BasicText("preset-page") })
        compose.onNodeWithText("preset-page").assertIsDisplayed()
        compose.onNodeWithText("模型与智能体").assertDoesNotExist()
    }

    @Test
    fun `unwired host destinations and unknown Android facts are unavailable`() {
        show()
        scrollTo("不可用")
        val agentPresetsRow = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.agentPresets"
        compose.onNodeWithTag(agentPresetsRow).assertIsDisplayed()
        compose.onNodeWithTag(agentPresetsRow).assertHasNoClickAction()
        scrollTo("文件夹")
        val foldersRow = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "me.folders"
        compose.onNodeWithTag(foldersRow).assertHasNoClickAction()
        openGeneralDisplay()
        scrollGeneralTo(UiStrings.SETTINGS_ROW_BACKGROUND)
        val backgroundRow = com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "platform.backgroundKeepAlive"
        compose.onNodeWithTag(backgroundRow).assertHasNoClickAction()
        compose.onNodeWithTag(backgroundRow).assertTextContains(UiStrings.UNKNOWN)
    }

    @Test
    fun `background switch and platform facts dispatch real actions and preserve warning precedence`() {
        val backgroundWrites = mutableListOf<Boolean>()
        val navigated = mutableListOf<SettingsDestination>()
        show(
            facts = SettingsFacts(
                backgroundKeepAlive = FactState.YES,
                engineStarted = FactState.YES,
                networkConfigurationChanged = true,
                didSave = true,
                searchLaunchWarning = "provider warning",
                platform = SettingsPlatformFacts(
                    notifications = FactState.NO,
                    batteryExemption = FactState.YES,
                    predictiveBack = FactState.YES,
                ),
            ),
            onNavigate = { navigated += it },
            onToggleBackgroundKeepAlive = { backgroundWrites += it },
        )
        openGeneralDisplay()
        scrollGeneralTo("平台差异")
        scrollGeneralToTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "platform.backgroundKeepAlive")
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "platform.backgroundKeepAlive")
            .performClick()
        assertEquals(listOf(false), backgroundWrites)
        scrollGeneralTo(UiStrings.SETTINGS_NOTIFICATIONS)
        compose.onNodeWithText(UiStrings.SETTINGS_NOTIFICATIONS_DEGRADED).assertIsDisplayed()
        scrollGeneralTo("provider warning")
        compose.onNodeWithText("provider warning").assertIsDisplayed()
        compose.onNodeWithText(UiStrings.SETTINGS_FOOTER_RESTART).assertDoesNotExist()
        compose.onNodeWithText(UiStrings.SETTINGS_FOOTER_SAVED).assertDoesNotExist()
        scrollGeneralTo(UiStrings.SETTINGS_ROW_EXPORT)
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_INDEX_ROW_PREFIX + "platform.exportDiagnostics").performClick()
        assertEquals(listOf(SettingsDestination.EXPORT_DIAGNOSTICS), navigated)
    }

    @Test
    fun `engine restart notice outranks saved notice when no warning exists`() {
        show(facts = SettingsFacts(
            engineStarted = FactState.YES,
            networkConfigurationChanged = true,
            didSave = true,
        ))
        openGeneralDisplay()
        scrollGeneralTo(UiStrings.SETTINGS_FOOTER_RESTART)
        compose.onNodeWithText(UiStrings.SETTINGS_FOOTER_RESTART).assertIsDisplayed()
        compose.onNodeWithText(UiStrings.SETTINGS_FOOTER_SAVED).assertDoesNotExist()
    }

    @Test
    fun `saved status is shown only when warning and restart notice are absent`() {
        show(facts = SettingsFacts(didSave = true))
        openGeneralDisplay()
        scrollGeneralTo(UiStrings.SETTINGS_FOOTER_SAVED)
        compose.onNodeWithText(UiStrings.SETTINGS_FOOTER_SAVED).assertIsDisplayed()
    }

    @Test
    fun `done and child back actions remain reachable`() {
        var done = 0
        show(onBack = { done += 1 })
        compose.onNodeWithTag(com.phonedsh.ui.page.UiPageTags.SETTINGS_DONE).performClick()
        assertEquals(1, done)
        openGeneralDisplay()
        compose.onNodeWithTag(SettingsSubPageTags.GENERAL_DISPLAY_BACK).performClick()
        scrollTo("模型与智能体")
        compose.onNodeWithText("模型与智能体").assertIsDisplayed()
    }
}
