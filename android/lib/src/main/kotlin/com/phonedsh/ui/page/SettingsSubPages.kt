// Plan A Level-2 settings aggregator pages (BUG-AND-737).
// SPDX-License-Identifier: MIT
//
// Full-screen secondary surfaces opened from the recessed Me panel:
//   - RemoteConnectionsSettingsPage (MCP / SSH / GitHub Agent / Android ADB)
//   - GeneralDisplaySettingsPage (Appearance / Language / Font size / Work process / Shortcuts / Platform)
//   - EngineRuntimeSettingsPage (Engine status / Runtime details / Conditional restart)
//   - AboutHubSettingsPage (About XiaoZhi Bot / Version / Open-source licenses)
//
// All rows keep linear vector icons on a transparent background (no colored
// icon tiles) and read bilingual copy from values/strings.xml + values-zh-rCN/strings.xml.
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.phonedsh.lib.R
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.LocalAppLocale
import com.phonedsh.ui.i18n.LocalLocalizedResources
import com.phonedsh.ui.i18n.PdshStrings
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.pdshString
import com.phonedsh.ui.i18n.resolvePdshAppLocale
import com.phonedsh.ui.i18n.withPdshLocale
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.nav.RouteBackLevel
import com.phonedsh.ui.state.EngineLifecycleStatus
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.SettingsCardGap
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsNavAction
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsRootFirstSectionHeight
import com.phonedsh.ui.surface.SettingsRootTitledSectionGap
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageGroupedTopInset
import com.phonedsh.ui.theme.LocalUiTokens

/** Stable test tags for the Plan A Level-2 settings aggregator pages (BUG-AND-737). */
public object SettingsSubPageTags {
    public const val REMOTE_CONNECTIONS_ROOT: String = "pdsh.settings.remoteConnections.root"
    public const val REMOTE_CONNECTIONS_LIST: String = "pdsh.settings.remoteConnections.list"
    public const val REMOTE_CONNECTIONS_BACK: String = "pdsh.settings.remoteConnections.back"
    public const val GENERAL_DISPLAY_ROOT: String = "pdsh.settings.generalDisplay.root"
    public const val GENERAL_DISPLAY_LIST: String = "pdsh.settings.generalDisplay.list"
    public const val GENERAL_DISPLAY_BACK: String = "pdsh.settings.generalDisplay.back"
    public const val ENGINE_RUNTIME_ROOT: String = "pdsh.settings.engineRuntime.root"
    public const val ENGINE_RUNTIME_LIST: String = "pdsh.settings.engineRuntime.list"
    public const val ENGINE_RUNTIME_BACK: String = "pdsh.settings.engineRuntime.back"
    public const val ABOUT_HUB_ROOT: String = "pdsh.settings.aboutHub.root"
    public const val ABOUT_HUB_LIST: String = "pdsh.settings.aboutHub.list"
    public const val ABOUT_HUB_BACK: String = "pdsh.settings.aboutHub.back"
    public const val DEVELOPER_FIRMWARE_ROOT: String = "pdsh.settings.developerFirmware.root"
    public const val DEVELOPER_FIRMWARE_LIST: String = "pdsh.settings.developerFirmware.list"
    public const val DEVELOPER_FIRMWARE_BACK: String = "pdsh.settings.developerFirmware.back"
}

/**
 * Ensures [pdshString] respects an explicit [languageId] carried by [SettingsPreferences]
 * even when mounted inside a default `PdshTheme` in standalone tests.
 */
@Composable
internal fun WithSettingsLocale(
    languageId: String?,
    content: @Composable () -> Unit,
) {
    val currentLocale = LocalAppLocale.current
    if (languageId == null || languageId == currentLocale.languageId) {
        content()
        return
    }
    val resolved = resolvePdshAppLocale(languageId)
    if (resolved.locale == currentLocale.locale && LocalLocalizedResources.current != null) {
        CompositionLocalProvider(LocalAppLocale provides resolved, content = content)
        return
    }
    val baseContext = LocalContext.current
    val baseConfig = LocalConfiguration.current
    val localizedResources = remember(baseContext, baseConfig, resolved.locale) {
        baseContext.createConfigurationContext(baseConfig.withPdshLocale(resolved.locale)).resources
    }
    CompositionLocalProvider(
        LocalAppLocale provides resolved,
        LocalLocalizedResources provides localizedResources,
        content = content,
    )
}

/** Full-screen Level-2 aggregator: 远程与扩展连接 (MCP / SSH / GitHub Agent / Android ADB). */
@Composable
public fun RemoteConnectionsSettingsPage(
    onNavigate: (SettingsDestination) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
) {
    WithSettingsLocale(languageId) {
        val tokens = LocalUiTokens.current
        val sections = listOf(
            SettingsIndexSection(
                id = "remote.protocols",
                title = pdshString(R.string.pdsh_settings_remote_section_protocols),
                entries = listOf(
                    SettingsIndexEntry(
                        id = "remote.mcp",
                        title = pdshString(R.string.pdsh_settings_row_mcp),
                        icon = PdshIcon.SERVER_RACK,
                        callback = { onNavigate(SettingsDestination.MCP) },
                    ),
                    SettingsIndexEntry(
                        id = "remote.ssh",
                        title = pdshString(R.string.pdsh_settings_row_ssh),
                        icon = PdshIcon.TERMINAL,
                        callback = { onNavigate(SettingsDestination.SSH) },
                    ),
                ),
            ),
            SettingsIndexSection(
                id = "remote.bridges",
                title = pdshString(R.string.pdsh_settings_remote_section_bridges),
                entries = listOf(
                    SettingsIndexEntry(
                        id = "remote.githubAgent",
                        title = pdshString(R.string.pdsh_settings_row_github_agent),
                        icon = PdshIcon.CODE,
                        callback = { onNavigate(SettingsDestination.GITHUB_AGENT) },
                    ),
                    SettingsIndexEntry(
                        id = "remote.androidAdb",
                        title = pdshString(R.string.pdsh_settings_row_android_adb),
                        icon = PdshIcon.DEVICE,
                        callback = { onNavigate(SettingsDestination.ANDROID_ADB) },
                    ),
                ),
            ),
        ).map { section ->
            section.copy(entries = section.entries.filter {
                com.phonedsh.ui.nav.ProductSurface.showsSettingsRow(it.id)
            })
        }.filter { it.entries.isNotEmpty() }
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(tokens.colors.page)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag(SettingsSubPageTags.REMOTE_CONNECTIONS_ROOT),
        ) {
            SettingsNavBar(
                title = pdshString(R.string.pdsh_settings_row_remote_connections),
                onBack = onBack,
                backTag = SettingsSubPageTags.REMOTE_CONNECTIONS_BACK,
            )
            SettingsAggregatorSectionList(
                sections = sections,
                listTag = SettingsSubPageTags.REMOTE_CONNECTIONS_LIST,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

private enum class GeneralDisplaySubPage { ROOT, FONT_SIZE, CONVERSATION }

/**
 * Full-screen Level-2 aggregator: 通用与显示
 * (外观 / 语言 / 字号 / 工作过程 / 快捷键 + Android 平台差异).
 */
@Composable
public fun GeneralDisplaySettingsPage(
    state: SettingsScreenState,
    onNavigate: (SettingsDestination) -> Unit,
    onToggleBackgroundKeepAlive: (Boolean) -> Unit,
    onSelectBusyEnterMode: (BusyEnterMode) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectPreference: ((SettingsPreferenceChoice) -> Unit)? = null,
    onSelectFontFamily: ((rowId: String, family: String) -> Unit)? = null,
    onToggleDeveloperTools: ((Boolean) -> Unit)? = null,
    backLevel: PdshBackLevel? = null,
) {
    val languageId = state.preferences.language?.id ?: LocalAppLocale.current.languageId
    WithSettingsLocale(state.preferences.language?.id) {
        val tokens = LocalUiTokens.current
        val isEnglish = pdshIsEnglish(languageId)
        var subPage by remember { mutableStateOf(GeneralDisplaySubPage.ROOT) }
        RouteBackLevel(backLevel, subPage != GeneralDisplaySubPage.ROOT) {
            subPage = GeneralDisplaySubPage.ROOT
        }

        val preferences = state.preferences
        val systemLabel = pdshString(R.string.pdsh_settings_system)
        val notSetLabel = pdshString(R.string.pdsh_common_not_set)
        val unknownLabel = pdshString(R.string.pdsh_common_unknown)
        val lightLabel = pdshString(R.string.pdsh_settings_appearance_light)
        val darkLabel = pdshString(R.string.pdsh_settings_appearance_dark)

        val appearanceValue = when (preferences.appearance?.id) {
            "system" -> systemLabel
            "light" -> lightLabel
            "dark" -> darkLabel
            else -> notSetLabel
        }
        val languageValue = when (preferences.language?.id) {
            "zh" -> UiStrings.SETTINGS_LANGUAGE_ZH
            "en" -> UiStrings.SETTINGS_LANGUAGE_EN
            "system" -> systemLabel
            else -> notSetLabel
        }
        val fontSizeValue = preferences.fontSizeConversation?.toString() ?: unknownLabel

        fun native(zh: String, en: String): String = if (isEnglish) en else zh
        val navTitle = when (subPage) {
            GeneralDisplaySubPage.ROOT -> native("通用与显示", "General & display")
            GeneralDisplaySubPage.FONT_SIZE -> native("字号大小", "Text size")
            GeneralDisplaySubPage.CONVERSATION -> native(UiStrings.SETTINGS_ROW_WORK_DETAILS, UiStrings.SETTINGS_ROW_WORK_DETAILS_EN)
        }
        val sections = listOf(
            SettingsIndexSection(
                id = "general.ui",
                title = native("界面与语言", "Interface & language"),
                entries = listOf(
                    SettingsIndexEntry.menu(
                        id = "general.appearance",
                        title = native("外观", "Appearance"),
                        icon = PdshIcon.APPEARANCE_HALF_CIRCLE,
                        value = appearanceValue,
                        options = listOf(
                            SettingsMenuOption("system", systemLabel),
                            SettingsMenuOption("light", lightLabel),
                            SettingsMenuOption("dark", darkLabel),
                        ),
                        rowId = SettingsScreenState.APPEARANCE_ROW_ID,
                        selectedOptionId = preferences.appearance?.id,
                        onSelect = onSelectPreference,
                    ),
                    SettingsIndexEntry.menu(
                        id = "general.language",
                        title = native("语言", "Language"),
                        icon = PdshIcon.GLOBE,
                        value = languageValue,
                        options = listOf(
                            SettingsMenuOption("system", systemLabel),
                            SettingsMenuOption("zh", UiStrings.SETTINGS_LANGUAGE_ZH),
                            SettingsMenuOption("en", UiStrings.SETTINGS_LANGUAGE_EN),
                        ),
                        rowId = SettingsScreenState.LANGUAGE_ROW_ID,
                        selectedOptionId = preferences.language?.id,
                        onSelect = onSelectPreference,
                    ),
                    SettingsIndexEntry(
                        id = "general.fontSize",
                        title = native("字号大小", "Text size"),
                        icon = PdshIcon.TEXT_SIZE,
                        value = fontSizeValue,
                        callback = { subPage = GeneralDisplaySubPage.FONT_SIZE },
                    ),
                ),
            ),
            SettingsIndexSection(
                id = "general.conversation",
                title = native("对话与操作", "Conversation & actions"),
                entries = buildList {
                    add(
                        SettingsIndexEntry(
                            id = "general.workDetails",
                            title = native(UiStrings.SETTINGS_ROW_WORK_DETAILS, UiStrings.SETTINGS_ROW_WORK_DETAILS_EN),
                            icon = PdshIcon.LIST,
                            callback = { subPage = GeneralDisplaySubPage.CONVERSATION },
                        ),
                    )
                    if (state.showShortcuts) {
                        add(
                            SettingsIndexEntry(
                                id = "general.shortcuts",
                                title = native("快捷键", "Shortcuts"),
                                icon = PdshIcon.COMMAND,
                                callback = { onNavigate(SettingsDestination.SHORTCUTS) },
                            ),
                        )
                    }
                },
            ),
            androidSettingsSection(
                state = state,
                onNavigate = onNavigate,
                onToggleBackgroundKeepAlive = onToggleBackgroundKeepAlive,
                isEnglish = isEnglish,
            ),
        )

        Column(
            modifier = modifier
                .fillMaxSize()
                .background(tokens.colors.page)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag(SettingsSubPageTags.GENERAL_DISPLAY_ROOT),
        ) {
            SettingsNavBar(
                title = navTitle,
                onBack = if (subPage == GeneralDisplaySubPage.ROOT) onBack else null,
                backTag = SettingsSubPageTags.GENERAL_DISPLAY_BACK,
                leading = if (subPage == GeneralDisplaySubPage.ROOT) null else {
                    {
                        SettingsNavAction(
                            text = BACK_GLYPH,
                            onClick = { subPage = GeneralDisplaySubPage.ROOT },
                            tag = "pdsh.settings.generalDisplay.subBack",
                            description = pdshString(R.string.pdsh_common_back),
                        )
                    }
                },
            )
            androidx.compose.foundation.layout.Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (subPage) {
                    GeneralDisplaySubPage.ROOT -> SettingsAggregatorSectionList(
                        sections = sections,
                        listTag = SettingsSubPageTags.GENERAL_DISPLAY_LIST,
                        modifier = Modifier.fillMaxSize(),
                    )
                    GeneralDisplaySubPage.FONT_SIZE -> FontSizeSettingsPage(
                        preferences = preferences,
                        languageId = preferences.language?.id,
                        onSelectPreference = onSelectPreference,
                        onSelectFontFamily = onSelectFontFamily,
                    )
                    GeneralDisplaySubPage.CONVERSATION -> ConversationSettingsPage(
                        preferences = preferences,
                        languageId = preferences.language?.id,
                        busyEnterMode = state.busyEnterMode,
                        onSelectPreference = onSelectPreference,
                        onSelectBusyEnterMode = onSelectBusyEnterMode,
                        onToggleDeveloperTools = onToggleDeveloperTools,
                    )
                }
            }
        }
    }
}

/** Full-screen Level-2 aggregator: 引擎与运行状态. */
@Composable
public fun EngineRuntimeSettingsPage(
    state: SettingsScreenState,
    onNavigate: (SettingsDestination) -> Unit,
    onRestartEngine: (() -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val languageId = state.preferences.language?.id ?: LocalAppLocale.current.languageId
    WithSettingsLocale(state.preferences.language?.id) {
        val tokens = LocalUiTokens.current
        val isEnglish = pdshIsEnglish(languageId)
        val engineLabel = PdshStrings.engineStatusText(
            rawLabel = state.engineLifecycle?.statusLabel,
            status = state.engineLifecycle?.status,
            isEnglish = isEnglish,
        )
        val unavailableLabel = pdshString(R.string.pdsh_common_unavailable)
        val needsReset = state.engineLifecycle?.needsReset == true
        val sections = listOf(
            SettingsIndexSection(
                id = "engine.runtime",
                title = pdshString(R.string.pdsh_settings_row_engine_runtime),
                entries = buildList {
                    add(
                        SettingsIndexEntry(
                            id = "engine.status",
                            title = pdshString(R.string.pdsh_settings_row_engine_status),
                            icon = PdshIcon.BOLT,
                            value = engineLabel,
                        ),
                    )
                    if (needsReset) {
                        add(
                            SettingsIndexEntry(
                                id = "engine.restart",
                                title = pdshString(R.string.pdsh_settings_row_restart_engine),
                                icon = PdshIcon.REFRESH,
                                value = if (onRestartEngine == null) unavailableLabel else null,
                                enabled = onRestartEngine != null,
                                callback = onRestartEngine,
                            ),
                        )
                    }
                    add(
                        SettingsIndexEntry(
                            id = "engine.runtimeDetails",
                            title = pdshString(R.string.pdsh_settings_row_runtime_details),
                            icon = PdshIcon.WAVEFORM,
                            callback = { onNavigate(SettingsDestination.RUNTIME_DETAILS) },
                        ),
                    )
                },
                footer = if (needsReset) pdshString(R.string.pdsh_settings_engine_reset_footer) else null,
            ),
        )
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(tokens.colors.page)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag(SettingsSubPageTags.ENGINE_RUNTIME_ROOT),
        ) {
            SettingsNavBar(
                title = pdshString(R.string.pdsh_settings_row_engine_runtime),
                onBack = onBack,
                backTag = SettingsSubPageTags.ENGINE_RUNTIME_BACK,
            )
            SettingsAggregatorSectionList(
                sections = sections,
                listTag = SettingsSubPageTags.ENGINE_RUNTIME_LIST,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

private enum class AboutHubSubPage { ROOT, LICENSES }

/** Full-screen Level-2 aggregator: 关于 XiaoZhi Bot (关于 XiaoZhi Bot / 版本 / 开源许可). */
@Composable
public fun AboutHubSettingsPage(
    state: SettingsScreenState,
    onOpenAboutDetail: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    licenseEntries: List<AndroidLicenseNotice>? = null,
    onReplayOnboarding: (() -> Unit)? = null,
    backLevel: PdshBackLevel? = null,
) {
    val languageId = state.preferences.language?.id ?: LocalAppLocale.current.languageId
    WithSettingsLocale(state.preferences.language?.id) {
        val tokens = LocalUiTokens.current
        val isEnglish = pdshIsEnglish(languageId)
        var subPage by remember { mutableStateOf(AboutHubSubPage.ROOT) }
        RouteBackLevel(backLevel, subPage != AboutHubSubPage.ROOT) {
            subPage = AboutHubSubPage.ROOT
        }
        val unknownLabel = pdshString(R.string.pdsh_common_unknown)
        val versionValue = state.versionName?.let { PdshStrings.localize(it, isEnglish) } ?: unknownLabel
        val aboutTitle = pdshString(R.string.pdsh_settings_about_app)
        val licensesTitle = pdshString(R.string.pdsh_settings_licenses)
        val sections = listOf(
            SettingsIndexSection(
                id = "about.hub",
                title = "",
                entries = listOfNotNull(
                    SettingsIndexEntry(
                        id = "about.detail",
                        title = aboutTitle,
                        icon = PdshIcon.INFO,
                        callback = onOpenAboutDetail,
                    ),
                    SettingsIndexEntry(
                        id = "about.version",
                        title = pdshString(R.string.pdsh_settings_version),
                        icon = PdshIcon.NUMBER,
                        value = versionValue,
                    ),
                    SettingsIndexEntry(
                        id = "about.licenses",
                        title = licensesTitle,
                        icon = PdshIcon.DOCUMENT,
                        callback = { subPage = AboutHubSubPage.LICENSES },
                    ),
                    onReplayOnboarding?.let { replay ->
                        SettingsIndexEntry(
                            id = "about.replayOnboarding",
                            title = if (isEnglish) "Replay onboarding" else "重新体验新手引导",
                            icon = PdshIcon.SPARKLE,
                            callback = replay,
                        )
                    },
                ),
            ),
        )
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(tokens.colors.page)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag(SettingsSubPageTags.ABOUT_HUB_ROOT),
        ) {
            SettingsNavBar(
                title = if (subPage == AboutHubSubPage.ROOT) aboutTitle else licensesTitle,
                onBack = if (subPage == AboutHubSubPage.ROOT) onBack else null,
                backTag = SettingsSubPageTags.ABOUT_HUB_BACK,
                leading = if (subPage == AboutHubSubPage.ROOT) null else {
                    {
                        SettingsNavAction(
                            text = BACK_GLYPH,
                            onClick = { subPage = AboutHubSubPage.ROOT },
                            tag = "pdsh.settings.aboutHub.subBack",
                            description = pdshString(R.string.pdsh_common_back),
                        )
                    }
                },
            )
            androidx.compose.foundation.layout.Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (subPage) {
                    AboutHubSubPage.ROOT -> SettingsAggregatorSectionList(
                        sections = sections,
                        listTag = SettingsSubPageTags.ABOUT_HUB_LIST,
                        modifier = Modifier.fillMaxSize(),
                    )
                    AboutHubSubPage.LICENSES -> LicensesPage(
                        entries = licenseEntries,
                        embedded = true,
                        onBack = { subPage = AboutHubSubPage.ROOT },
                    )
                }
            }
        }
    }
}

@Composable
public fun DeveloperFirmwareSettingsPage(
    onOpenDeveloperTools: (() -> Unit)? = null,
    onOpenXiaozhiFirmware: (() -> Unit)? = null,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
) {
    WithSettingsLocale(languageId) {
        val tokens = LocalUiTokens.current
        val resolvedLang = languageId ?: LocalAppLocale.current.languageId
        fun t(zh: String, en: String) = UiStrings.settingsNativeText(resolvedLang, zh, en)
        var showingXiaozhi by remember { mutableStateOf(false) }
        if (showingXiaozhi) {
            XiaozhiFirmwarePage(
                facts = XiaozhiFirmwareFacts(),
                onBack = { showingXiaozhi = false },
                languageId = resolvedLang,
            )
            return@WithSettingsLocale
        }
        val sections = listOf(
            SettingsIndexSection(
                id = "developer.boards",
                title = t("硬件板子工具", "Hardware board tools"),
                entries = listOf(
                    SettingsIndexEntry(
                        id = "developer.xiaozhiFirmware",
                        title = t("小智固件（仅 DEBUG）", "Xiaozhi firmware (DEBUG)"),
                        icon = PdshIcon.DEVICE_RADIO,
                        callback = {
                            if (onOpenXiaozhiFirmware != null) {
                                onOpenXiaozhiFirmware()
                            } else {
                                showingXiaozhi = true
                            }
                        },
                    ),
                    SettingsIndexEntry(
                        id = "developer.tools",
                        title = t("开发者工具", "Developer tools"),
                        icon = PdshIcon.TERMINAL,
                        enabled = onOpenDeveloperTools != null,
                        callback = onOpenDeveloperTools,
                    ),
                ),
            ),
        )
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(tokens.colors.page)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag(SettingsSubPageTags.DEVELOPER_FIRMWARE_ROOT),
        ) {
            SettingsNavBar(
                title = t("板子与固件工具", "Board and firmware tools"),
                onBack = onBack,
                backTag = SettingsSubPageTags.DEVELOPER_FIRMWARE_BACK,
            )
            SettingsAggregatorSectionList(
                sections = sections,
                listTag = SettingsSubPageTags.DEVELOPER_FIRMWARE_LIST,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SettingsAggregatorSectionList(
    sections: List<SettingsIndexSection>,
    listTag: String,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        contentPadding = PaddingValues(bottom = com.phonedsh.ui.HomeMetrics.chromeInset),
        modifier = modifier
            .navigationBarsPadding()
            .testTag(listTag),
    ) {
        sections.forEach { section ->
            item(key = section.id) {
                val firstSection = section === sections.first()
                val titled = section.title.isNotBlank()
                val topGap = when {
                    titled -> null
                    firstSection -> SettingsSubPageGroupedTopInset
                    else -> SettingsCardGap
                }
                Column(
                    modifier = if (topGap != null) Modifier.padding(top = topGap) else Modifier,
                ) {
                    if (titled) {
                        SettingsSectionLabel(
                            section.title,
                            tag = UiPageTags.SETTINGS_INDEX_GROUP_PREFIX + section.id,
                            bandHeight = if (firstSection) SettingsRootFirstSectionHeight else SettingsRootTitledSectionGap,
                        )
                    }
                    SettingsGroupCard {
                        section.entries.forEachIndexed { index, entry ->
                            SettingsIndexRow(entry, dividerBelow = index != section.entries.lastIndex)
                        }
                    }
                    section.footer?.let { SettingsFootnoteRow(text = it) }
                }
            }
        }
    }
}
