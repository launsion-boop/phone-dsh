// BluetoothDevicesPage: two-level UI, visibility partitioning, status alerts, grants, and back stack.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class BluetoothDevicesPageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `top bar scan capsule toggles start and stop and disables when unavailable`() {
        val scanEvents = mutableListOf<Boolean>()
        val state = mutableStateOf(
            BluetoothFacts(
                available = false,
                status = "蓝牙不可用",
                scanning = false,
            ),
        )
        compose.setContent {
            PdshTheme(languageId = "zh") {
                BluetoothDevicesPage(
                    facts = state.value,
                    onBack = {},
                    onScan = { scanEvents += it },
                    onConnect = {},
                    onDisconnect = {},
                    onGrantRead = { _, _ -> },
                    onGrantAlert = { _, _ -> },
                    onRead = { _, _ -> },
                    onAlert = { _, _ -> },
                )
            }
        }

        compose.onNodeWithTag(UiPageTags.BLUETOOTH_ROOT).assertIsDisplayed()
        compose.onNodeWithText("蓝牙设备").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_SCAN).assertIsNotEnabled()
        compose.onNodeWithTag(BLUETOOTH_STATUS_ALERT_TAG).assertDoesNotExist()
        compose.onNodeWithText("蓝牙暂不可用").assertIsDisplayed()
        compose.onAllNodesWithText("支持范围", substring = true).assertCountEquals(0)

        state.value = BluetoothFacts(available = true, status = "可以扫描附近 BLE 设备", scanning = false)
        compose.waitForIdle()
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_SCAN).assertIsEnabled().performClick()
        assertEquals(listOf(true), scanEvents)

        state.value = state.value.copy(scanning = true, status = "正在扫描（最多 15 秒）· 已发现 0 个")
        compose.waitForIdle()
        compose.onNodeWithText("停止").assertIsDisplayed()
        compose.onNodeWithText("正在寻找附近的蓝牙设备…").assertIsDisplayed()
        compose.onNodeWithTag(BLUETOOTH_STATUS_ALERT_TAG).assertDoesNotExist()
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_SCAN).performClick()
        assertEquals(listOf(true, false), scanEvents)
    }

    @Test
    fun `status alert suppresses routine lines and surfaces real errors plus level 1 message`() {
        assertNull(statusAlertMessage("打开此页后可扫描"))
        assertNull(statusAlertMessage("蓝牙不可用"))
        assertNull(statusAlertMessage("可以扫描附近 BLE 设备"))
        assertNull(statusAlertMessage("等待蓝牙扫描授权"))
        assertNull(statusAlertMessage("正在启动扫描"))
        assertNull(statusAlertMessage("正在扫描（最多 15 秒）· 已发现 3 个"))
        assertNull(statusAlertMessage("正在停止扫描"))
        assertNull(statusAlertMessage("扫描已停止 · 共 3 个"))

        assertEquals("蓝牙已关闭", statusAlertMessage("蓝牙已关闭"))
        assertEquals("未获得蓝牙扫描权限", statusAlertMessage("未获得蓝牙扫描权限"))
        assertEquals("此设备不支持 BLE", statusAlertMessage("此设备不支持 BLE"))
        assertEquals("扫描失败（code=2）", statusAlertMessage("扫描失败（code=2）"))
        assertEquals("另一个页面正在使用蓝牙扫描", statusAlertMessage("另一个页面正在使用蓝牙扫描"))
        assertEquals("应用不在前台，暂不扫描", statusAlertMessage("应用不在前台，暂不扫描"))

        compose.setContent {
            PdshTheme(languageId = "zh") {
                BluetoothDevicesPage(
                    facts = BluetoothFacts(
                        available = true,
                        status = "蓝牙已关闭",
                        message = "未获得蓝牙连接权限",
                    ),
                    onBack = {},
                    onScan = {},
                    onConnect = {},
                    onDisconnect = {},
                    onGrantRead = { _, _ -> },
                    onGrantAlert = { _, _ -> },
                    onRead = { _, _ -> },
                    onAlert = { _, _ -> },
                )
            }
        }

        compose.onNodeWithTag(BLUETOOTH_STATUS_ALERT_TAG).assertIsDisplayed()
        compose.onNodeWithText("蓝牙已关闭").assertIsDisplayed()
        compose.onNodeWithTag(BLUETOOTH_MESSAGE_TAG).assertIsDisplayed()
        compose.onNodeWithText("未获得蓝牙连接权限").assertIsDisplayed()
    }

    @Test
    fun `named standard devices and priority boards appear in discovered while unnamed beacons collapse`() {
        val connectedIds = mutableListOf<String>()
        val devices = listOf(
            BluetoothDeviceFact(id = "named-weak", name = "Mi Temp Sensor", rssi = -82),
            BluetoothDeviceFact(id = "board-link", name = "TonoLink-01", rssi = -68),
            BluetoothDeviceFact(id = "board-xz", name = "小智开发板", rssi = -55),
            BluetoothDeviceFact(id = "unnamed-1", name = UNNAMED_BLE_DEVICE, rssi = -50),
            BluetoothDeviceFact(
                id = "my-conn",
                name = "PDSH-Desk",
                rssi = -48,
                phase = BluetoothDevicePhase.CONNECTED,
                state = "已连接",
                profiles = listOf("battery", "alert"),
            ),
        )

        val partition = partitionBluetoothDevices(devices)
        assertEquals(listOf("my-conn"), partition.myDevices.map { it.id })
        assertEquals(listOf("board-xz", "board-link", "named-weak"), partition.discovered.map { it.id })
        assertEquals(listOf("unnamed-1"), partition.other.map { it.id })

        compose.setContent {
            PdshTheme(languageId = "zh") {
                BluetoothDevicesPage(
                    facts = BluetoothFacts(available = true, status = "扫描已停止 · 共 5 个", devices = devices),
                    onBack = {},
                    onScan = {},
                    onConnect = { connectedIds += it },
                    onDisconnect = {},
                    onGrantRead = { _, _ -> },
                    onGrantAlert = { _, _ -> },
                    onRead = { _, _ -> },
                    onAlert = { _, _ -> },
                )
            }
        }

        compose.onNodeWithText("我的设备").assertIsDisplayed()
        compose.onNodeWithText("PDSH-Desk").assertIsDisplayed()
        compose.onNodeWithText("已连接 · 2 项能力").assertIsDisplayed()

        compose.onNodeWithText("发现的设备").assertIsDisplayed()
        compose.onNodeWithText("小智开发板").assertIsDisplayed()
        compose.onNodeWithText("TonoLink-01").assertIsDisplayed()
        compose.onNodeWithText("Mi Temp Sensor").assertIsDisplayed()

        // First discovered connect button carries UiPageTags.BLUETOOTH_CONNECT.
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_CONNECT).performClick()
        assertEquals(listOf("board-xz"), connectedIds)

        // Unnamed beacon is collapsed until toggled.
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_LIST).performScrollToNode(hasTestTag(BLUETOOTH_OTHER_DISCLOSURE_TAG))
        compose.onNodeWithTag(BLUETOOTH_OTHER_DISCLOSURE_TAG).assertIsDisplayed()
        compose.onNodeWithText("其他附近设备（1）").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.bluetooth.device.unnamed-1").assertDoesNotExist()

        compose.onNodeWithTag(BLUETOOTH_OTHER_DISCLOSURE_TAG).performClick()
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_LIST).performScrollToNode(hasTestTag("pdsh.bluetooth.device.unnamed-1"))
        compose.onNodeWithTag("pdsh.bluetooth.device.unnamed-1").assertIsDisplayed()
        compose.onNodeWithTag("${UiPageTags.BLUETOOTH_CONNECT}.unnamed-1").performClick()
        assertEquals(listOf("board-xz", "unnamed-1"), connectedIds)
    }

    @Test
    fun `tapping connected device opens level 2 detail with grants, quick tests, logs, back stack and disconnect`() {
        var readGrant: Pair<String, Boolean>? = null
        var alertGrant: Pair<String, Boolean>? = null
        var readCall: Pair<String, String>? = null
        var alertCall: Pair<String, Int>? = null
        var disconnectedId: String? = null
        var routeBackCount = 0
        val backLevel = PdshBackLevel()

        val device = BluetoothDeviceFact(
            id = "item-1",
            name = "PDSH-Sensor",
            rssi = -54,
            phase = BluetoothDevicePhase.CONNECTED,
            state = "已连接",
            profiles = listOf("battery", "alert"),
            readings = mapOf("battery" to "92%"),
            allowRead = true,
            allowAlert = true,
            events = listOf("已连接 GATT", "发现 2 项标准服务"),
        )
        val unavailable = BluetoothDeviceFact(
            id = "item-bad",
            name = "Stale-Sensor",
            rssi = -70,
            phase = BluetoothDevicePhase.UNAVAILABLE,
            state = "正在等待系统断开，暂不可重连",
        )
        val state = mutableStateOf(
            BluetoothFacts(
                available = true,
                status = "可以扫描附近 BLE 设备",
                devices = listOf(device, unavailable),
                message = "电量 92%",
            ),
        )

        compose.setContent {
            PdshTheme(languageId = "zh") {
                BluetoothDevicesPage(
                    facts = state.value,
                    onBack = { routeBackCount++ },
                    onScan = {},
                    onConnect = {},
                    onDisconnect = { disconnectedId = it },
                    onGrantRead = { id, on -> readGrant = id to on },
                    onGrantAlert = { id, on -> alertGrant = id to on },
                    onRead = { id, profile -> readCall = id to profile },
                    onAlert = { id, level -> alertCall = id to level },
                    backLevel = backLevel,
                )
            }
        }

        // Unavailable device row stays read-only and does not push detail.
        compose.onNodeWithTag("pdsh.bluetooth.device.item-bad").performClick()
        compose.waitForIdle()
        assertFalse(backLevel.available)
        compose.onNodeWithTag(BLUETOOTH_DETAIL_ROOT_TAG).assertDoesNotExist()

        // Tapping connected device pushes Level 2 detail and registers RouteBackLevel.
        compose.onNodeWithTag("pdsh.bluetooth.device.item-1").performClick()
        compose.waitForIdle()
        assertTrue(backLevel.available)
        compose.onNodeWithTag(BLUETOOTH_DETAIL_ROOT_TAG).assertIsDisplayed()
        compose.onNodeWithText("PDSH-Sensor").assertIsDisplayed()
        compose.onNodeWithTag(BLUETOOTH_DETAIL_RESULT_TAG).assertIsDisplayed()
        compose.onNodeWithText("电量 92%").assertIsDisplayed()

        // Toggle grants.
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_GRANT_READ).performClick()
        assertEquals("item-1" to false, readGrant)
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_GRANT_ALERT).performClick()
        assertEquals("item-1" to false, alertGrant)

        // Trigger read and alert actions.
        compose.onNodeWithTag(BLUETOOTH_DETAIL_LIST_TAG).performScrollToNode(hasTestTag("${UiPageTags.BLUETOOTH_READ}.battery"))
        compose.onNodeWithTag("${UiPageTags.BLUETOOTH_READ}.battery").performClick()
        assertEquals("item-1" to "battery", readCall)
        compose.onNodeWithTag(BLUETOOTH_DETAIL_LIST_TAG).performScrollToNode(hasTestTag("pdsh.bluetooth.alert.2"))
        compose.onNodeWithTag("pdsh.bluetooth.alert.2").performClick()
        assertEquals("item-1" to 2, alertCall)

        // Connection logs collapsed by default; expand to view.
        compose.onNodeWithText("发现 2 项标准服务").assertDoesNotExist()
        compose.onNodeWithTag(BLUETOOTH_DETAIL_LIST_TAG).performScrollToNode(hasTestTag(BLUETOOTH_LOGS_DISCLOSURE_TAG))
        compose.onNodeWithTag(BLUETOOTH_LOGS_DISCLOSURE_TAG).performClick()
        compose.onNodeWithText("发现 2 项标准服务").assertIsDisplayed()

        // System back consumes detail first without exiting route.
        compose.runOnIdle { assertTrue(backLevel.consume()) }
        compose.waitForIdle()
        assertFalse(backLevel.available)
        assertEquals(0, routeBackCount)
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_ROOT).assertIsDisplayed()

        // Re-enter detail and tap Disconnect -> invokes callback and pops back to Level 1.
        compose.onNodeWithTag("pdsh.bluetooth.device.item-1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(BLUETOOTH_DETAIL_LIST_TAG).performScrollToNode(hasTestTag(UiPageTags.BLUETOOTH_DISCONNECT))
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_DISCONNECT).performClick()
        compose.waitForIdle()
        assertEquals("item-1", disconnectedId)
        compose.onNodeWithTag(UiPageTags.BLUETOOTH_ROOT).assertIsDisplayed()
        assertFalse(backLevel.available)

        // Back button on Level 1 exits route.
        compose.onNodeWithContentDescription(UiStrings.BACK).performClick()
        assertEquals(1, routeBackCount)
    }

    @Test
    fun `empty idle card offers start scan action`() {
        var started = 0
        compose.setContent {
            PdshTheme(languageId = "zh") {
                BluetoothDevicesPage(
                    facts = BluetoothFacts(available = true, status = "可以扫描附近 BLE 设备"),
                    onBack = {},
                    onScan = { if (it) started += 1 },
                    onConnect = {},
                    onDisconnect = {},
                    onGrantRead = { _, _ -> },
                    onGrantAlert = { _, _ -> },
                    onRead = { _, _ -> },
                    onAlert = { _, _ -> },
                )
            }
        }

        compose.onNodeWithTag(BLUETOOTH_EMPTY_TAG).assertIsDisplayed()
        compose.onNodeWithText("暂未发现可连接的硬件").assertIsDisplayed()
        compose.onNodeWithTag(BLUETOOTH_EMPTY_SCAN_TAG).performClick()
        assertEquals(1, started)
    }
}
