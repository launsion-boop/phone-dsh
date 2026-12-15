// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.probe.metalio.MetalioTransferException
import com.phonedsh.probe.opendevice.OpenDeviceLanException
import com.phonedsh.ui.page.BoundHardwareInstance
import com.phonedsh.ui.page.DiscoverDevice
import com.phonedsh.ui.page.DiscoverNearbyCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发现 → 附近设备: an already-paired Metalio reconnects in place; only a unit that
 * rejects the saved pairing goes back to the pairing page (iOS
 * `DeviceDiscoveryCoordinator.connectEnrolledMetalioCandidate`).
 */
class MetalioNearbyReconnectTest {
    private fun needsPairing(error: Throwable?) =
        AndroidDeviceDiscoveryWiring.metalioNeedsPairing(error)

    @Test
    fun `a 401 or 403 from the device means pair again`() {
        assertTrue(needsPairing(OpenDeviceLanException("auth", httpStatus = 401, errorCode = "unauthorized")))
        assertTrue(needsPairing(OpenDeviceLanException("auth", httpStatus = 403, errorCode = "forbidden")))
    }

    @Test
    fun `a pin mismatch, even wrapped, means pair again`() {
        val pin = OpenDeviceLanException("tls", tlsDiagnosticCode = "spki_pin_mismatch")
        assertTrue(needsPairing(pin))
        assertTrue(needsPairing(RuntimeException("wrapped", pin)))
    }

    @Test
    fun `a missing saved pin or token means pair again`() {
        assertTrue(needsPairing(MetalioTransferException("设备尚未注册 SPKI 公钥指纹，请粘贴 pdsh-enroll-v1 注册包完成配对")))
        assertTrue(needsPairing(MetalioTransferException("未找到已保存的设备鉴权令牌，请重新粘贴 pdsh-enroll-v1 注册包")))
    }

    @Test
    fun `a network failure stays on the row as a retryable error`() {
        assertFalse(needsPairing(OpenDeviceLanException("设备未响应 HTTPS 请求", errorCode = "empty_response")))
        assertFalse(needsPairing(java.net.SocketTimeoutException("connect timed out")))
        assertFalse(needsPairing(null))
    }

    @Test
    fun `already connected devices are hidden from nearby candidates`() {
        val metalioConnected = DiscoverNearbyCandidate(
            id = "lan:metalio:192.168.1.40",
            name = "Metalio E-Ink 4",
            category = "metalio",
            transport = "lan",
            address = "192.168.1.40",
        )
        val metalioOther = DiscoverNearbyCandidate(
            id = "lan:metalio:192.168.1.99",
            name = "Metalio E-Ink Study",
            category = "metalio",
            transport = "lan",
            address = "192.168.1.99",
        )
        val tvConnected = DiscoverNearbyCandidate(
            id = "tv:192.168.1.50",
            name = "Living Room TV",
            category = "tv",
            transport = "lan",
            address = "192.168.1.50",
        )
        val bleConnected = DiscoverNearbyCandidate(
            id = "ble:AA:BB:CC:DD:EE:FF",
            name = "PhoneAgent-01",
            category = "board",
            transport = "ble",
            peripheralId = "AA:BB:CC:DD:EE:FF",
        )
        val bleUnconnected = DiscoverNearbyCandidate(
            id = "ble:11:22:33:44:55:66",
            name = "PhoneAgent-02",
            category = "board",
            transport = "ble",
            peripheralId = "11:22:33:44:55:66",
        )

        val visible = AndroidDeviceDiscoveryWiring.filterOutConnectedNearby(
            candidates = listOf(metalioConnected, metalioOther, tvConnected, bleConnected, bleUnconnected),
            activeMetalioHost = "192.168.1.40",
            activeAdbHost = "192.168.1.50",
            connectedBleIds = setOf("aa:bb:cc:dd:ee:ff"),
            onlineBoundUnits = listOf(
                BoundHardwareInstance(
                    device = DiscoverDevice.METALIO_EINK,
                    deviceKey = "metalio:192.168.1.40",
                    botId = "bot-m1",
                    displayName = "Metalio 墨水屏",
                    hardwareLabel = "192.168.1.40",
                    online = true,
                ),
            ),
        )
        assertEquals(listOf("lan:metalio:192.168.1.99", "ble:11:22:33:44:55:66"), visible.map { it.id })
    }
}
