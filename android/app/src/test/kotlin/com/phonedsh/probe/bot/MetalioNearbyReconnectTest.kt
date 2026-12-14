// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.probe.metalio.MetalioTransferException
import com.phonedsh.probe.opendevice.OpenDeviceLanException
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
}
