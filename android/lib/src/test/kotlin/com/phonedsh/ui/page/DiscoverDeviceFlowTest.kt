// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 发现 › 设备 follows iOS `DevicesHubPage` / `DiscoverDeviceGuidePage`: entry
 * points, per-kind page shape, and what each tap does.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class DiscoverDeviceFlowTest {
    @get:Rule val compose = createComposeRule()

    private fun tv(botId: String, online: Boolean = false) = BoundHardwareInstance(
        device = DiscoverDevice.ANDROID_TV,
        deviceKey = "androidtv:$botId",
        botId = botId,
        displayName = "客厅电视",
        online = online,
    )

    private fun metalio(botId: String, online: Boolean) = BoundHardwareInstance(
        device = DiscoverDevice.METALIO_EINK,
        deviceKey = "metalio:$botId",
        botId = botId,
        displayName = "墨水屏",
        online = online,
    )

    @Test
    fun `bound units make their kind 我的设备 like iOS isSetUp`() {
        val base = DiscoverDeviceStatusSummary()
        assertFalse(isDeviceSetUp(DiscoverDevice.ANDROID_TV, base))
        assertFalse(isDeviceSetUp(DiscoverDevice.METALIO_EINK, base))
        val status = base.withBoundUnits(
            listOf(
                tv("tv1"),
                metalio("m1", online = true),
                BoundHardwareInstance(DiscoverDevice.XIAOZHI_LINK, "tonolink:a", "x1", "小智"),
            ),
        )
        assertTrue(isDeviceSetUp(DiscoverDevice.ANDROID_TV, status))
        assertTrue(isDeviceSetUp(DiscoverDevice.METALIO_EINK, status))
        assertTrue(isDeviceSetUp(DiscoverDevice.XIAOZHI_LINK, status))
        assertEquals(1, status.androidTvBoundCount)
        assertTrue(status.metalioOnline)
        assertEquals(1, status.xiaozhiBoundCount)
    }

    @Test
    fun `xiaozhi voice host armed reads as connected on the hub`() {
        val status = DiscoverDeviceStatusSummary(xiaozhiVoiceArmed = true)
        compose.setContent {
            PdshTheme {
                ConnectorsPage(onOpen = {}, onOpenPluginsTools = {}, languageId = "zh", deviceStatus = status)
            }
        }
        compose.onNodeWithText("我的设备").assertIsDisplayed()
        compose.onNodeWithText("已连接").assertIsDisplayed()
    }

    @Test
    fun `empty nearby chips open the Bluetooth and Android TV device pages`() {
        val opened = mutableListOf<DiscoverDevice>()
        var rescans = 0
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    onOpenDevice = { opened += it },
                    onNearbyRescan = { rescans += 1 },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.NEARBY_BLUETOOTH).performClick()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT).assertIsDisplayed()
        compose.onAllNodesWithText("蓝牙外设").onFirst().assertIsDisplayed()
        assertEquals("蓝牙 chip opens a page, it does not rescan", 0, rescans)
        compose.onNodeWithTag(ConnectorsPageTags.BACK).performClick()

        compose.onNodeWithTag(ConnectorsPageTags.NEARBY_MANUAL_IP).performClick()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT).assertIsDisplayed()
        compose.onAllNodesWithText("Android 电视 / 设备").onFirst().assertIsDisplayed()
        assertEquals("手动 IP stays in 发现 instead of the ADB settings route", emptyList<DiscoverDevice>(), opened)
    }

    @Test
    fun `hub nearby pill says 连接 and a connected candidate says 去对话`() {
        val taps = mutableListOf<DiscoverNearbyCandidate>()
        val metalioCandidate = DiscoverNearbyCandidate(id = "m", name = "Metalio-1", category = "metalio", transport = "open_device")
        val connected = DiscoverNearbyCandidate(
            id = "t", name = "电视", category = "tv", transport = "adb", address = "192.0.2.9", connectedBotId = "bot-tv",
        )
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    nearbyCandidates = listOf(metalioCandidate, connected),
                    onConnectNearby = { taps += it },
                )
            }
        }
        compose.onNodeWithText("配对连接").assertDoesNotExist()
        compose.onNodeWithText("去对话").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.NEARBY_CONNECT_PREFIX + "t").performClick()
        assertEquals(listOf("t"), taps.map { it.id })
    }

    @Test
    fun `tv page has one nearby list, no primary button, inline manual entry and per-unit actions`() {
        val reconnected = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        var remotes = 0
        val adbActions = AndroidAdbInlineActions(
            onScan = {}, onConnect = {}, onCancelConnection = {}, onSave = {}, onCheck = {}, onCancel = {},
        )
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    boundUnits = listOf(tv("tv1")),
                    deviceStatus = DiscoverDeviceStatusSummary(androidTvBoundCount = 1),
                    onReconnectBoundUnit = { reconnected += it.botId },
                    onDeleteBoundUnit = { deleted += it.botId },
                    onOpenBoundBot = {},
                    androidAdbActions = adbActions,
                    onOpenTvMotionController = { remotes += 1 },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "android_tv").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_SECTION).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_PRIMARY).assertDoesNotExist()
        compose.onNodeWithText("附近的电视").assertDoesNotExist()

        compose.onNodeWithTag(ConnectorsPageTags.BOUND_RECONNECT_PREFIX + "tv1").performClick()
        assertEquals(listOf("tv1"), reconnected)
        // 遥控器 and 删除设备 are in the row's long-press menu (iOS context menu).
        compose.onAllNodesWithTag(ConnectorsPageTags.BOUND_TV_REMOTE_PREFIX + "tv1").assertCountEquals(0)
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_ROW_PREFIX + "tv1").performTouchInput { longClick() }
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_TV_REMOTE_PREFIX + "tv1").performClick()
        assertEquals(1, remotes)
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_ROW_PREFIX + "tv1").performTouchInput { longClick() }
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_DELETE_PREFIX + "tv1").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_DELETE_CONFIRM).performClick()
        assertEquals(listOf("tv1"), deleted)

        // Manual IP entry is gone; the scan finds the TV.
        compose.onNodeWithText("手动输入 IP / 端口").assertDoesNotExist()
    }

    @Test
    fun `metalio 断开 disconnects instead of reconnecting, and nearby pairs inline`() {
        val disconnected = mutableListOf<String>()
        val reconnected = mutableListOf<String>()
        val paired = mutableListOf<String>()
        val connected = mutableListOf<String>()
        val secondary = mutableListOf<DiscoverDevice>()
        var cancels = 0
        val candidate = DiscoverNearbyCandidate(
            id = "m2", name = "Metalio-2", category = "metalio", transport = "open_device", address = "metalio-2.local", port = 443,
        )
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    boundUnits = listOf(metalio("m1", online = true)),
                    deviceStatus = DiscoverDeviceStatusSummary(metalioBoundCount = 1, metalioOnline = true),
                    onReconnectBoundUnit = { reconnected += it.botId },
                    onDisconnectBoundUnit = { disconnected += it.botId },
                    nearbyCandidates = listOf(candidate),
                    onConnectNearby = { connected += it.id },
                    onPairMetalioNearby = { paired += it.id },
                    onDiscoverSecondary = { secondary += it },
                    metalioPairingStatus = "请在墨水屏上点「允许」完成配对",
                    onCancelMetalioPairing = { cancels += 1 },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "metalio_eink").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_ROW_PREFIX + "m1").performTouchInput { longClick() }
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_DISCONNECT_PREFIX + "m1").performClick()
        assertEquals(listOf("m1"), disconnected)
        assertEquals(emptyList<String>(), reconnected)

        compose.onNodeWithTag(ConnectorsPageTags.METALIO_PAIRING).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.METALIO_PAIRING_CANCEL).performClick()
        assertEquals(1, cancels)

        compose.onNodeWithText("配对连接").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.NEARBY_CONNECT_PREFIX + "m2").performClick()
        assertEquals(listOf("m2"), paired)
        assertEquals(emptyList<String>(), connected)

        compose.onNodeWithText("手动输入地址").assertDoesNotExist()
        assertEquals(emptyList<DiscoverDevice>(), secondary)
    }

    @Test
    fun `guide is always shown on multi-hardware pages, titles only`() {
        compose.setContent {
            PdshTheme {
                ConnectorsPage(onOpen = {}, onOpenPluginsTools = {}, languageId = "zh")
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "metalio_eink").performClick()
        val step = DiscoverDevice.METALIO_EINK.guideSteps("zh").first()
        compose.onNodeWithText("接入指引").assertExists()
        compose.onNodeWithText(step.title).assertIsDisplayed()
        compose.onNodeWithText(step.detail).assertDoesNotExist()
    }

    @Test
    fun `single-instance pages change with the connection phase`() {
        val unpaired = DiscoverDeviceStatusSummary()
        val online = DiscoverDeviceStatusSummary(connectedComputerName = "Mac", connectedComputerOnline = true)
        val offline = DiscoverDeviceStatusSummary(connectedComputerName = "Mac", connectedComputerOnline = false)
        assertEquals(DiscoverConnectionPhase.UNPAIRED, discoverConnectionPhase(DiscoverDevice.COMPUTER, unpaired))
        assertEquals(DiscoverConnectionPhase.CONNECTED, discoverConnectionPhase(DiscoverDevice.COMPUTER, online))
        assertEquals(DiscoverConnectionPhase.PAIRED_OFFLINE, discoverConnectionPhase(DiscoverDevice.COMPUTER, offline))
        assertEquals("扫码配对新电脑", discoverPrimaryLabel(DiscoverDevice.COMPUTER, DiscoverConnectionPhase.UNPAIRED, "zh"))
        assertEquals("管理已连接的电脑", discoverPrimaryLabel(DiscoverDevice.COMPUTER, DiscoverConnectionPhase.CONNECTED, "zh"))
        assertEquals("重新连接", discoverPrimaryLabel(DiscoverDevice.COMPUTER, DiscoverConnectionPhase.PAIRED_OFFLINE, "zh"))
        assertEquals("没找到？输入 IP 添加", multiHardwareFooterLabel(DiscoverDevice.ANDROID_TV, hasBoundUnits = false, languageId = "zh"))
        assertNull(multiHardwareFooterLabel(DiscoverDevice.XIAOZHI_LINK, hasBoundUnits = false, languageId = "zh"))
        assertEquals("蓝牙与控制设置", multiHardwareFooterLabel(DiscoverDevice.XIAOZHI_LINK, hasBoundUnits = true, languageId = "zh"))
    }

    @Test
    fun `paired computer page offers 删除设备 and folds the guide`() {
        val deleted = mutableListOf<DiscoverDevice>()
        val status = DiscoverDeviceStatusSummary(connectedComputerName = "Mac", connectedComputerOnline = true)
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    deviceStatus = status,
                    onDeleteDevice = { deleted += it },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "computer").performClick()
        compose.onNodeWithText("管理已连接的电脑").assertIsDisplayed()
        compose.onNodeWithText("实时连接信息").assertIsDisplayed()
        compose.onNodeWithText("连接提示").assertDoesNotExist()
        compose.onNode(hasTestTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT)).assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_DELETE).performClick()
        compose.onNodeWithTag(ConnectorsPageTags.BOUND_DELETE_CONFIRM).performClick()
        assertEquals(listOf(DiscoverDevice.COMPUTER), deleted)
    }

    @Test
    fun `inline tv candidate keeps its id when it runs the discovery connect`() {
        val adb = AndroidAdbCandidate(
            id = "adb-1",
            host = "192.0.2.40",
            port = 5555,
            displayName = "电视",
            kind = AndroidAdbCandidateKind.ANDROID_TV,
            controllable = true,
        )
        val nearby = discoverCandidateForAdb(adb)
        assertEquals("adb-1", nearby.id)
        assertEquals("tv", nearby.category)
        assertEquals("adb", nearby.transport)
        assertEquals("192.0.2.40:5555", nearby.endpoint)
    }

    @Test
    fun `unpaired computer guide jumps straight to QR pairing without ConnectedComputer hop`() {
        var pairingOpened = 0
        var deviceOpened = 0
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    onOpenDevice = { deviceOpened += 1 },
                    onOpenComputerPairing = { pairingOpened += 1 },
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "computer").performClick()
        compose.onNodeWithText("扫码配对新电脑").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_GUIDE_PRIMARY).performClick()
        assertEquals(1, pairingOpened)
        assertEquals(0, deviceOpened)
    }

    @Test
    fun `bluetooth guide scans and connects inline, and shows 去设置 when blocked`() {
        val connected = mutableListOf<String>()
        val disconnected = mutableListOf<String>()
        var openedSettings = 0
        var scans = 0
        val blockedFacts = BluetoothFacts(
            available = false,
            status = "蓝牙未开启",
            scanning = false,
        )
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    bluetoothActions = BluetoothInlineActions(
                        facts = blockedFacts,
                        onVisible = {},
                        onScan = { if (it) scans += 1 },
                        onConnect = { connected += it },
                        onDisconnect = { disconnected += it },
                        onOpenSettings = { openedSettings += 1 },
                    ),
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "bluetooth_peripherals").performClick()
        compose.onNodeWithTag(ConnectorsPageTags.BLE_OPEN_SETTINGS).assertIsDisplayed().performClick()
        assertEquals(1, openedSettings)
        assertEquals("blocked bluetooth should not auto-start scan", 0, scans)
    }

    @Test
    fun `bluetooth guide shows added and nearby peripherals inline without extra page hop`() {
        val connected = mutableListOf<String>()
        val disconnected = mutableListOf<String>()
        val readyFacts = BluetoothFacts(
            available = true,
            status = "可以扫描附近 BLE 设备",
            scanning = false,
            devices = listOf(
                BluetoothDeviceFact(id = "d-conn", name = "Sensor-A", rssi = -52, phase = BluetoothDevicePhase.CONNECTED, state = "已连接"),
                BluetoothDeviceFact(id = "d-idle", name = "Band-B", rssi = -65, phase = BluetoothDevicePhase.IDLE, state = "未连接"),
            ),
        )
        compose.setContent {
            PdshTheme {
                ConnectorsPage(
                    onOpen = {},
                    onOpenPluginsTools = {},
                    languageId = "zh",
                    bluetoothActions = BluetoothInlineActions(
                        facts = readyFacts,
                        onVisible = {},
                        onScan = {},
                        onConnect = { connected += it },
                        onDisconnect = { disconnected += it },
                        onOpenSettings = {},
                    ),
                )
            }
        }
        compose.onNodeWithTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + "bluetooth_peripherals").performClick()
        compose.onNodeWithText("已添加").assertIsDisplayed()
        compose.onNodeWithText("Sensor-A").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.BLE_ADDED_DISCONNECT_PREFIX + "d-conn").performClick()
        assertEquals(listOf("d-conn"), disconnected)

        compose.onNodeWithText("Band-B").assertIsDisplayed()
        compose.onNodeWithTag(ConnectorsPageTags.BLE_NEARBY_CONNECT_PREFIX + "d-idle").performClick()
        assertEquals(listOf("d-idle"), connected)
    }
}
