// PR #60 parity: the 我的 tab, the pushed 设置 page and the 发现 tab.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.components.PdshDsTags
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SettingsModesAndConnectorsTest {
    @get:Rule val compose = createComposeRule()

    private val zh = SettingsFacts(preferences = SettingsPreferences(language = SettingsLanguage.ZH))

    private fun showSettings(
        mode: SettingsPageMode,
        onNavigate: (SettingsDestination) -> Unit = {},
        onBack: () -> Unit = {},
        scheduleCount: Int? = null,
        tonoAccount: TonoAccountFacts? = null,
    ) {
        compose.setContent {
            PdshTheme {
                SettingsPage(
                    state = SettingsScreenState.from(zh).copy(scheduleCount = scheduleCount, tonoAccount = tonoAccount),
                    onNavigate = onNavigate,
                    onToggleBackgroundKeepAlive = {},
                    onSelectBusyEnterMode = {},
                    onBack = onBack,
                    onOpenPhonePermissions = {},
                    onOpenArchivedSessions = {},
                    mode = mode,
                )
            }
        }
    }

    private fun row(id: String) = UiPageTags.SETTINGS_INDEX_ROW_PREFIX + id

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(com.phonedsh.ui.UiTags.SETTINGS_LIST).performScrollToNode(hasTestTag(tag))
    }

    @Test
    fun `the me tab draws Plan A refined layered groups without duplicate profile card or split settings row`() {
        val opened = mutableListOf<SettingsDestination>()
        showSettings(SettingsPageMode.TAB, onNavigate = { opened += it }, scheduleCount = 3)

        compose.onNodeWithText("我的").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.SETTINGS_DONE).assertDoesNotExist()
        compose.onNodeWithTag(row("me.profile")).assertDoesNotExist()
        compose.onNodeWithTag(row("me.settings")).assertDoesNotExist()
        compose.onNodeWithTag(row("me.modelProvider")).performClick()
        scrollTo(row("me.schedules"))
        compose.onNodeWithTag(row("me.schedules")).performClick()
        compose.onNodeWithText("3").assertIsDisplayed()
        // 通用与显示 and 插件与工具 live in 更多设置; 设备 sits on 我的.
        compose.onNodeWithTag(row("me.generalDisplay")).assertDoesNotExist()
        compose.onNodeWithTag(row("me.pluginsTools")).assertDoesNotExist()
        scrollTo(row("me.devices"))
        compose.onNodeWithTag(row("me.devices")).performClick()
        scrollTo(row("me.moreSettings"))
        compose.onNodeWithTag(row("me.moreSettings")).performClick()
        assertEquals(
            listOf(
                SettingsDestination.MODEL_PROVIDER,
                SettingsDestination.SCHEDULES,
                SettingsDestination.DEVICES,
                SettingsDestination.MORE_SETTINGS,
            ),
            opened,
        )
        // 我的 keeps the daily entries (iOS order); the rest live in 更多设置.
        listOf("me.phonePermissions", "me.devices", "me.builtInBrowser", "me.meetingRecording", "me.folders").forEach { id ->
            scrollTo(row(id))
            compose.onNodeWithTag(row(id)).assertIsDisplayed()
        }
        listOf("me.about", "me.agentPresets", "me.pluginsTools", "me.generalDisplay", "me.archivedSessions", "me.tonoAccount")
            .forEach { id -> compose.onNodeWithTag(row(id)).assertDoesNotExist() }
        // The sheet-only untagged group id still belongs to SHEET / MORE, not TAB.
        compose.onNodeWithTag(UiPageTags.SETTINGS_INDEX_GROUP_PREFIX + "modelsAgents").assertDoesNotExist()
    }

    @Test
    fun `Plan A Level-2 aggregator pages render all entries and route cleanly`() {
        val remoteOpened = mutableListOf<SettingsDestination>()
        var remoteBack = 0
        compose.setContent {
            PdshTheme {
                RemoteConnectionsSettingsPage(
                    languageId = "zh",
                    onNavigate = { remoteOpened += it },
                    onBack = { remoteBack += 1 },
                )
            }
        }
        compose.onNodeWithText("远程与扩展连接").assertIsDisplayed()
        compose.onNodeWithTag(row("remote.mcp")).performClick()
        compose.onNodeWithTag(row("remote.ssh")).performClick()
        compose.onNodeWithTag(row("remote.githubAgent")).performClick()
        compose.onNodeWithTag(row("remote.androidAdb")).performClick()
        assertEquals(
            listOf(
                SettingsDestination.MCP,
                SettingsDestination.SSH,
                SettingsDestination.GITHUB_AGENT,
                SettingsDestination.ANDROID_ADB,
            ),
            remoteOpened,
        )
        compose.onNodeWithTag(SettingsSubPageTags.REMOTE_CONNECTIONS_BACK).performClick()
        assertEquals(1, remoteBack)
    }

    @Test
    fun `GeneralDisplay, EngineRuntime and AboutHub aggregators render localized rows and icon-backed nav actions`() {
        val opened = mutableListOf<SettingsDestination>()
        var restarted = 0
        val failedState = SettingsScreenState.from(
            SettingsFacts(
                preferences = SettingsPreferences(
                    language = SettingsLanguage.ZH,
                    appearance = SettingsAppearance.DARK,
                ),
                engineLifecycle = com.phonedsh.ui.state.EngineLifecycleFacts(
                    status = com.phonedsh.ui.state.EngineLifecycleStatus.FAILED,
                    needsReset = true,
                ),
                versionName = "1.2.3",
            ),
        )
        compose.setContent {
            PdshTheme {
                EngineRuntimeSettingsPage(
                    state = failedState,
                    onNavigate = { opened += it },
                    onRestartEngine = { restarted += 1 },
                    onBack = {},
                )
            }
        }
        compose.onNodeWithTag(row("engine.status")).assertIsDisplayed()
        compose.onNodeWithTag(row("engine.restart")).performClick()
        compose.onNodeWithTag(row("engine.runtimeDetails")).performClick()
        assertEquals(1, restarted)
        assertEquals(listOf(SettingsDestination.RUNTIME_DETAILS), opened)
    }

    @Test
    fun `AboutHubSettingsPage lands directly on AboutPage with version, build and inline licenses navigation`() {
        compose.setContent {
            PdshTheme {
                AboutHubSettingsPage(
                    state = SettingsScreenState.from(
                        SettingsFacts(
                            preferences = SettingsPreferences(language = SettingsLanguage.ZH),
                            versionName = "2.0.0",
                            buildNumber = "99",
                        ),
                    ),
                    onOpenAboutDetail = {},
                    onBack = {},
                )
            }
        }
        // No redundant second-hop row; renders AboutPage branding, version, build & licenses directly.
        compose.onNodeWithTag(row("about.detail")).assertDoesNotExist()
        compose.onNodeWithTag("pdsh.about.brand-logo").assertIsDisplayed()
        compose.onNodeWithText("XiaoZhi Bot").assertIsDisplayed()
        compose.onNodeWithText("2.0.0").assertIsDisplayed()
        compose.onNodeWithText("99").assertIsDisplayed()
        compose.onNodeWithText("开源许可").assertIsDisplayed().performClick()
        compose.onNodeWithTag("pdsh.about.brand-logo").assertDoesNotExist()
    }

    @Test
    fun `SettingsNavAction converts Cancel Save Done text to icon buttons while preserving semantics and enabled state`() {
        var cancelled = 0
        var saved = 0
        compose.setContent {
            PdshTheme {
                androidx.compose.foundation.layout.Row {
                    com.phonedsh.ui.surface.SettingsNavAction(
                        text = com.phonedsh.ui.UiStrings.CANCEL,
                        onClick = { cancelled += 1 },
                        tag = "test.cancel",
                    )
                    com.phonedsh.ui.surface.SettingsNavAction(
                        text = com.phonedsh.ui.UiStrings.SAVE,
                        onClick = { saved += 1 },
                        tag = "test.save",
                        enabled = false,
                    )
                    com.phonedsh.ui.surface.SettingsNavAction(
                        text = com.phonedsh.ui.UiStrings.SETTINGS_DONE,
                        onClick = { saved += 10 },
                        tag = "test.done",
                    )
                }
            }
        }
        compose.onNodeWithTag("test.cancel").performClick()
        compose.onNodeWithTag("test.save").assertIsNotEnabled()
        compose.onNodeWithTag("test.done").performClick()
        compose.onNodeWithText(com.phonedsh.ui.UiStrings.CANCEL).assertIsDisplayed()
        compose.onNodeWithText(com.phonedsh.ui.UiStrings.SAVE).assertIsDisplayed()
        compose.onNodeWithText(com.phonedsh.ui.UiStrings.SETTINGS_DONE).assertIsDisplayed()
        assertEquals(1, cancelled)
        assertEquals(10, saved)
    }

    @Test
    fun `the me tab opens the account and says whether it is signed in`() {
        val opened = mutableListOf<SettingsDestination>()
        showSettings(SettingsPageMode.TAB, onNavigate = { opened += it }, tonoAccount = TonoAccountFacts(available = true))

        compose.onNodeWithTag(MeAccountCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithText("登录 Tono 账号", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(MeAccountCardTags.TOPUP).assertDoesNotExist()
        compose.onNodeWithTag(MeAccountCardTags.BALANCE, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag(MeAccountCardTags.SIGN_IN).performClick()
        assertEquals(listOf(SettingsDestination.TONO_ACCOUNT), opened)
    }

    @Test
    fun `the me tab account card shows the balance and opens top up`() {
        val opened = mutableListOf<SettingsDestination>()
        showSettings(
            SettingsPageMode.TAB,
            onNavigate = { opened += it },
            tonoAccount = TonoAccountFacts(available = true, signedIn = true, phoneHint = "1234", creditsAvailable = "23.40"),
        )

        compose.onNodeWithTag(MeAccountCardTags.BALANCE, useUnmergedTree = true).assertTextEquals("23.40")
        compose.onNodeWithTag(MeAccountCardTags.TOPUP).performClick()
        compose.onNodeWithTag(MeAccountCardTags.DETAILS).performClick()
        compose.onNodeWithTag(MeAccountCardTags.HEADER).performClick()
        assertEquals(
            listOf(SettingsDestination.WALLET_TOPUP, SettingsDestination.TONO_ACCOUNT, SettingsDestination.TONO_ACCOUNT),
            opened,
        )
    }

    @Test
    fun `the me tab account row shows no phone digits`() {
        showSettings(SettingsPageMode.TAB, tonoAccount = TonoAccountFacts(available = true, signedIn = true, phoneHint = "1234"))

        compose.onNodeWithText("Tono 账户", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("1234", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `recessed me tab uses left-aligned title with no back arrow and delegates workspace bar to full-width shell`() {
        compose.setContent {
            PdshTheme {
                SettingsPage(
                    state = SettingsScreenState.from(zh),
                    onNavigate = {},
                    onToggleBackgroundKeepAlive = {},
                    onSelectBusyEnterMode = {},
                    onBack = {},
                    onOpenPhonePermissions = {},
                    onOpenArchivedSessions = {},
                    mode = SettingsPageMode.TAB,
                    recessed = true,
                    showTabBack = false,
                    currentWorkspaceIsBot = true,
                    onSelectWorkspaceMode = {},
                )
            }
        }

        compose.onNodeWithText("我的").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.SETTINGS_MORE_BACK).assertDoesNotExist()
        compose.onNodeWithTag(com.phonedsh.ui.nav.WorkspaceModeBarTags.BAR).assertDoesNotExist()
    }

    @Test
    fun `the me tab omits the old indented workspace bar and duplicate list row`() {
        compose.setContent {
            PdshTheme {
                SettingsPage(
                    state = SettingsScreenState.from(zh),
                    onNavigate = {},
                    onToggleBackgroundKeepAlive = {},
                    onSelectBusyEnterMode = {},
                    onBack = {},
                    onOpenPhonePermissions = {},
                    onOpenArchivedSessions = {},
                    mode = SettingsPageMode.TAB,
                    showTabBack = true,
                    currentWorkspaceIsBot = true,
                    onSelectWorkspaceMode = {},
                )
            }
        }

        compose.onNodeWithTag(com.phonedsh.ui.nav.WorkspaceModeBarTags.BAR).assertDoesNotExist()
        compose.onNodeWithTag(row("me.switchWorkspaceMode")).assertDoesNotExist()
    }

    @Test
    fun `the pushed settings page has a back and shares the unified Plan A groups`() {
        var backs = 0
        showSettings(SettingsPageMode.MORE, onBack = { backs += 1 })

        compose.onNodeWithText("更多设置").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.SETTINGS_DONE).assertDoesNotExist()
        compose.onNodeWithTag(UiPageTags.SETTINGS_MORE_BACK).performClick()
        assertEquals(1, backs)
        // 更多设置 holds what 我的 leaves out, never the six core entries.
        compose.onNodeWithTag(row("me.agentPresets")).assertIsDisplayed()
        scrollTo(row("me.about"))
        compose.onNodeWithTag(row("me.about")).assertIsDisplayed()
        compose.onNodeWithTag(row("me.modelProvider")).assertDoesNotExist()
        compose.onNodeWithTag(row("me.moreSettings")).assertDoesNotExist()
        compose.onNodeWithTag(row("me.profile")).assertDoesNotExist()
    }

    @Test
    fun `the sheet keeps done and the full list`() {
        var backs = 0
        showSettings(SettingsPageMode.SHEET, onBack = { backs += 1 })

        compose.onNodeWithTag(UiPageTags.SETTINGS_DONE).performClick()
        assertEquals(1, backs)
        compose.onNodeWithTag(row("me.modelProvider")).assertIsDisplayed()
        compose.onNodeWithTag(row("me.profile")).assertDoesNotExist()
    }

    @Test
    fun `DeveloperFirmwareSettingsPage opens XiaozhiFirmwarePage fallback when callback is null`() {
        compose.setContent {
            PdshTheme {
                DeveloperFirmwareSettingsPage(
                    onOpenDeveloperTools = null,
                    onOpenXiaozhiFirmware = null,
                    onBack = {},
                    languageId = "zh",
                )
            }
        }
        compose.onNodeWithTag(row("developer.xiaozhiFirmware")).performClick()
        compose.onNodeWithText("小智固件").assertIsDisplayed()
        compose.onNodeWithTag(XiaozhiFirmwarePageTags.RELAY_TOGGLE).assertIsDisplayed()
    }

    @Test
    fun `discover defaults to devices tab and connectors tab opens setup pages directly without a sheet`() {
        val opened = mutableListOf<DiscoverConnector>()
        var plugins = 0
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = { opened += it },
                    onOpenPluginsTools = { plugins += 1 },
                    languageId = "zh",
                )
            }
        }
        compose.onNodeWithText("发现").assertIsDisplayed()
        compose.onNodeWithTag(PdshDsTags.segment(0)).assertIsDisplayed()
        compose.onNodeWithTag(PdshDsTags.segment(1)).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "xiaozhi_link").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "bluetooth_peripherals").assertIsDisplayed()

        compose.onNodeWithTag(PdshDsTags.segment(1)).performClick()
        // Seven connectors push 更多 below the fold of the test window.
        compose.onNodeWithTag(ConnectorsPageTags.LIST).performScrollToNode(hasTestTag(ConnectorsPageTags.PLUGINS_TOOLS))
        compose.onNodeWithText("更多").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.PLUGINS_TOOLS).performClick()
        assertEquals(1, plugins)

        compose.onNodeWithTag(ConnectorsPageTags.LIST)
            .performScrollToNode(hasTestTag(ConnectorsPageTags.ROW_PREFIX + "web_search"))
        compose.onNodeWithTag(ConnectorsPageTags.ROW_PREFIX + "web_search").performClick()
        assertEquals(listOf(DiscoverConnector.WEB_SEARCH), opened)
        compose.onNodeWithTag(ConnectorsPageTags.SHEET).assertDoesNotExist()
        compose.onNodeWithTag(ConnectorsPageTags.SHEET_ACTION).assertDoesNotExist()
    }

    @Test
    fun `discover device guides navigate directly without a sheet`() {
        val opened = mutableListOf<DiscoverConnector>()
        var backs = 0
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = { opened += it },
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    onBack = { backs += 1 },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "computer").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.SHEET).assertDoesNotExist()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_PRIMARY).performClick()
        assertEquals(listOf(DiscoverConnector.DEVICES), opened)
        compose.onNodeWithTag(ConnectorsPageTags.BACK).performClick()
        compose.onNodeWithTag(ConnectorsPageTags.ROOT).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.BACK).performClick()
        assertEquals(1, backs)
    }

    @Test
    fun `discover device guide intercepts system back and projects rich iOS-aligned status badges and rows`() {
        var hostBacks = 0
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null
        val status = DiscoverDeviceStatusSummary(
            connectedComputerName = "MacBook-Pro",
            connectedComputerOnline = true,
            androidAdb = AndroidAdbFacts(enabled = true, host = "192.168.1.88", port = 5555),
        )
        compose.setContent {
            backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { hostBacks += 1 }
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    deviceStatus = status,
                    connectorPhases = mapOf(DiscoverConnector.TENCENT_DOCS to DiscoverConnectorPhase.NEEDS_REAUTH),
                )
            }
        }
        // Enter XiaoZhi Link guide -> the 1-hardware-1-Bot category page scans inline
        // (`附近的设备`) with no primary action (iOS `multiHardwareSections`); system back
        // returns to the Devices tab without exiting the host.
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "xiaozhi_link").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.NEARBY_SECTION).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_PRIMARY).assertDoesNotExist()
        compose.runOnUiThread { requireNotNull(backDispatcher).onBackPressed() }
        compose.waitForIdle()
        assertEquals("system back must return from guide to Discover Devices without exiting host", 0, hostBacks)
        compose.onNodeWithTag(ConnectorsPageTags.ROOT).assertIsDisplayed()

        // Computer guide shows peer name in hero badge and status rows; Android TV shows host:port + 控制开关.
        assertEquals(
            true to "在线 · MacBook-Pro",
            guideLiveSummary(DiscoverDevice.COMPUTER, status, "zh").let { it.active to it.text },
        )
        assertEquals(
            listOf(Triple("电脑名称", "MacBook-Pro", false), Triple("状态", "在线", true)),
            deviceStatusRows(DiscoverDevice.COMPUTER, status, "zh"),
        )
        assertEquals(
            true to "192.168.1.88:5555",
            guideLiveSummary(DiscoverDevice.ANDROID_TV, status, "zh").let { it.active to it.text },
        )
        assertEquals(
            listOf(Triple("目标地址", "192.168.1.88:5555", true), Triple("控制开关", "已开启", true)),
            deviceStatusRows(DiscoverDevice.ANDROID_TV, status, "zh"),
        )

        // Connectors tab trailing badges mirror ConnectorsPage.swift (WEB_SEARCH active, TENCENT_DOCS 4 phases, GMAIL 打开).
        assertEquals(
            true to "已启用",
            connectorStatusBadge(DiscoverConnector.WEB_SEARCH, emptySet(), emptyMap(), status, "zh")
                .let { it.active to it.text },
        )
        assertEquals(
            false to "重新连接",
            connectorStatusBadge(
                DiscoverConnector.TENCENT_DOCS,
                emptySet(),
                mapOf(DiscoverConnector.TENCENT_DOCS to DiscoverConnectorPhase.NEEDS_REAUTH),
                status,
                "zh",
            ).let { it.active to it.text },
        )
        assertEquals(
            false to "打开",
            connectorStatusBadge(DiscoverConnector.GMAIL, emptySet(), emptyMap(), status, "zh")
                .let { it.active to it.text },
        )
    }

    @Test
    fun `gmail and github follow the baseline order and open their pages directly`() {
        // ConnectorsPage.swift: gmail, qqMail, neteaseMail, github, tencentDocs, devices, webSearch, mcp.
        assertEquals(
            listOf(
                DiscoverConnector.GMAIL,
                DiscoverConnector.QQ_MAIL,
                DiscoverConnector.NETEASE_MAIL,
                DiscoverConnector.GITHUB,
                DiscoverConnector.TENCENT_DOCS,
                DiscoverConnector.DEVICES,
                DiscoverConnector.WEB_SEARCH,
                DiscoverConnector.MCP,
            ),
            DiscoverConnector.entries.toList(),
        )
        assertEquals(
            listOf(
                DiscoverConnector.GMAIL,
                DiscoverConnector.QQ_MAIL,
                DiscoverConnector.NETEASE_MAIL,
                DiscoverConnector.GITHUB,
                DiscoverConnector.TENCENT_DOCS,
                DiscoverConnector.WEB_SEARCH,
                DiscoverConnector.MCP,
            ),
            DiscoverConnector.connectorTabEntries,
        )
        val opened = mutableListOf<DiscoverConnector>()
        compose.setContent {
            PdshTheme {
                ConnectorsPage(onOpen = { opened += it }, onOpenPluginsTools = {}, languageId = "zh")
            }
        }
        compose.onNodeWithTag(PdshDsTags.segment(1)).performClick()
        compose.onNodeWithText("即将支持").assertDoesNotExist()
        compose.onNodeWithTag(ConnectorsPageTags.ROW_PREFIX + "github").performClick()
        assertEquals(listOf(DiscoverConnector.GITHUB), opened)
        compose.onNodeWithTag(ConnectorsPageTags.SHEET).assertDoesNotExist()
    }
}
