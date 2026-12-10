// SPDX-License-Identifier: MIT
// Robolectric unit tests for MetalioTransferController bound-device IO refresh and selective forget (PR #253 §3.6).
package com.phonedsh.probe.metalio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.metalio.MetalioEnrollmentBundle
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.probe.AndroidLanPinStore
import com.phonedsh.probe.LanCertificatePin
import java.net.InetAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetalioTransferControllerTest {
    private class InMemorySecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        private val map = LinkedHashMap<String, ByteArray>()

        override suspend fun put(key: String, value: ByteArray) {
            map[key] = value.copyOf()
        }

        override suspend fun get(key: String): SecureLookup =
            map[key]?.let { SecureLookup.Found(it.copyOf()) } ?: SecureLookup.Absent

        override suspend fun delete(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun `refreshBoundDevicesNow loads pins off main thread and forgetOpenDeviceNow preserves sibling devices`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pinFile = Files.createTempDirectory("pdsh-metalio-ctrl-test").resolve("lan-pins.json").toFile()
        val store = AndroidLanPinStore(file = pinFile, secureStore = InMemorySecureStore())
        val client = MetalioOpenDeviceClient(
            pinStore = store,
            hostResolver = { InetAddress.getLoopbackAddress() },
        )

        val pinA = LanCertificatePin.fromSpkiDer("metalio-device-a".toByteArray()).value
        val pinB = LanCertificatePin.fromSpkiDer("metalio-device-b".toByteArray()).value
        val urlA = "https://metalio-000001.local:8443/mcp"
        val urlB = "https://metalio-a1b2c3.local:8443/mcp"
        client.enroll(
            MetalioEnrollmentBundle(
                version = 1,
                url = urlA,
                host = "metalio-000001.local",
                port = 8443,
                pins = listOf(pinA),
                token = "fixture-token-a-0123456789abcdef",
            ),
        )
        client.enroll(
            MetalioEnrollmentBundle(
                version = 1,
                url = urlB,
                host = "metalio-a1b2c3.local",
                port = 8443,
                pins = listOf(pinB),
                token = "fixture-token-b-0123456789abcdef",
            ),
        )

        val controller = MetalioTransferController(
            context = context,
            firmwareBuilder = AndroidFirmwareBuilder(context),
            pinStoreOverride = store,
            openDeviceClientOverride = client,
        )

        controller.refreshBoundDevicesNow()
        val initial = controller.state.value.boundDevices
        assertEquals(2, initial.size)
        val devA = initial.first { it.host == "metalio-000001.local" }
        val devB = initial.first { it.host == "metalio-a1b2c3.local" }
        assertEquals(MetalioTransferController.DEFAULT_DEVICE_NAME, devA.name)
        assertEquals(MetalioTransferController.DEFAULT_DEVICE_NAME, devB.name)

        controller.forgetOpenDeviceNow(urlA)
        val remaining = controller.state.value.boundDevices
        assertEquals(1, remaining.size)
        assertEquals("metalio-a1b2c3.local", remaining.single().host)
        assertFalse(store.hasCredential(urlA))
        assertTrue(store.hasCredential(urlB))
    }
}
