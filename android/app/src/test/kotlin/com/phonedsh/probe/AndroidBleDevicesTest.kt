// Robolectric tests for AndroidBleDevices + AndroidBleScan real-device UX (BUG-AND-758).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.BluetoothDevicePhase
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private class FakeBlePlatform : BleScanPlatform {
    var permitted = true
    var startedCallback: BleScanPlatform.Callback? = null
    override fun supported() = true
    override fun enabled() = true
    override fun permitted() = permitted
    override fun requestPermission(key: String) = Unit
    override fun start(callback: BleScanPlatform.Callback, completion: (Boolean) -> Unit) {
        startedCallback = callback
        completion(true)
    }
    override fun stop(callback: BleScanPlatform.Callback, completion: (Boolean) -> Unit) {
        completion(true)
    }
    override fun now() = 0L
    override fun timeout(action: () -> Unit): () -> Unit = {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidBleDevicesTest {
    private lateinit var app: Application
    private lateinit var platform: FakeBlePlatform
    private lateinit var coordinator: BleScanCoordinator
    private lateinit var host: BleScanCoordinator.Host
    private lateinit var device: BluetoothDevice
    private var connectPermissionRequests = 0
    private var connectGattCalls = 0
    private var returnNullGatt = false
    private var lastGatt: BluetoothGatt? = null
    private var lastCallback: BluetoothGattCallback? = null
    private lateinit var ble: AndroidBleDevices

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        val manager = app.getSystemService(BluetoothManager::class.java)
        device = manager.adapter.getRemoteDevice("00:11:22:33:44:55")
        platform = FakeBlePlatform()
        coordinator = BleScanCoordinator(BleScanMachine(platform))
        host = coordinator.host { }.also { it.hostStarted() }
        connectPermissionRequests = 0
        connectGattCalls = 0
        returnNullGatt = false
        lastGatt = null
        lastCallback = null
        ble = AndroidBleDevices(app) { target, ctx, cb ->
            connectGattCalls++
            lastCallback = cb
            if (returnNullGatt) {
                null
            } else {
                target.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE).also { lastGatt = it }
            }
        }
        ble.attachHost(host) { connectPermissionRequests++ }
        ble.handle(PdshHostAction.BluetoothPageVisible(true))
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun discoverOne(name: String = "Mi Band Sensor", rssi: Int = -58): String {
        ble.handle(PdshHostAction.BluetoothScan(start = true))
        platform.startedCallback!!.result(device, name, rssi)
        ble.handle(PdshHostAction.BluetoothScan(start = false))
        idleMain()
        return ble.facts.value.devices.single().id
    }

    @Test
    fun `granting BLUETOOTH_CONNECT automatically continues pending one-tap connect`() {
        val id = discoverOne()
        assertEquals(0, connectPermissionRequests)
        assertEquals(0, connectGattCalls)

        // First tap without BLUETOOTH_CONNECT requests permission and records pendingConnectId.
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertEquals(1, connectPermissionRequests)
        assertEquals(0, connectGattCalls)
        assertEquals("正在请求蓝牙连接权限…", ble.facts.value.message)

        // Simulate system permission dialog causing transient ON_STOP -> ON_START.
        host.hostStopped()
        host.hostStarted()
        idleMain()
        assertEquals("candidates stay retained across transient permission dialog", 1, ble.facts.value.devices.size)

        // Grant BLUETOOTH_CONNECT and deliver result -> immediately connects without second tap.
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        ble.connectPermissionResult()
        idleMain()

        assertEquals(1, connectGattCalls)
        val row = ble.facts.value.devices.single { it.id == id }
        assertEquals(BluetoothDevicePhase.CONNECTING, row.phase)
        assertEquals("Mi Band Sensor", row.name)
        assertEquals(-58, row.rssi)
        assertEquals("", ble.facts.value.message)
    }

    @Test
    fun `denying BLUETOOTH_CONNECT reports error once and never retries prompt`() {
        val id = discoverOne()
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertEquals(1, connectPermissionRequests)

        ble.connectPermissionResult()
        idleMain()

        assertEquals(1, connectPermissionRequests)
        assertEquals(0, connectGattCalls)
        assertEquals("未获得蓝牙连接权限", ble.facts.value.message)

        // Subsequent permission callback with no pending target must not connect.
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        ble.connectPermissionResult()
        idleMain()
        assertEquals(0, connectGattCalls)
    }

    @Test
    fun `closing page clears pending connect and retained candidates`() {
        val id = discoverOne()
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertEquals(1, connectPermissionRequests)

        ble.handle(PdshHostAction.BluetoothPageVisible(false))
        idleMain()
        assertTrue(ble.facts.value.devices.isEmpty())

        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        ble.connectPermissionResult()
        idleMain()
        assertEquals("closed page must not auto-connect on late permission result", 0, connectGattCalls)
    }

    @Test
    fun `transient host stop preserves discovered candidates until a fresh scan starts`() {
        val id = discoverOne("Desk Thermometer", -62)
        assertEquals(listOf(id), ble.facts.value.devices.map { it.id })

        host.hostStopped()
        idleMain()
        assertEquals(
            "brief HOST_INACTIVE must keep valid lease candidates visible",
            listOf(id),
            ble.facts.value.devices.map { it.id },
        )

        host.hostStarted()
        idleMain()
        assertEquals(listOf(id), ble.facts.value.devices.map { it.id })

        // Starting a new scan clears retained candidates immediately.
        ble.handle(PdshHostAction.BluetoothScan(start = true))
        idleMain()
        assertTrue(ble.facts.value.devices.isEmpty())
    }

    @Test
    fun `gatt failures and timeouts surface actionable facts message and clear on retry or disconnect`() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val id = discoverOne("Heart Sensor", -55)

        // 1. connectGatt returning null surfaces failure message.
        returnNullGatt = true
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertEquals("Heart Sensor：连接请求未提交", ble.facts.value.message)

        // 2. Starting a new connect clears stale message, and 20s timeout surfaces timeout message.
        returnNullGatt = false
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertEquals("", ble.facts.value.message)
        assertEquals(BluetoothDevicePhase.CONNECTING, ble.facts.value.devices.single().phase)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AndroidBleDevices.CONNECT_TIMEOUT_MS))
        assertEquals("Heart Sensor：连接或服务发现超时", ble.facts.value.message)
        assertEquals(BluetoothDevicePhase.IDLE, ble.facts.value.devices.single().phase)

        // 3. Non-zero GATT disconnect status surfaces failure message.
        ble.handle(PdshHostAction.BluetoothConnect(id))
        assertNotNull(lastGatt)
        assertNotNull(lastCallback)
        lastCallback!!.onConnectionStateChange(lastGatt!!, 133, BluetoothProfile.STATE_DISCONNECTED)
        idleMain()
        assertEquals("Heart Sensor：连接断开（GATT 状态 133）", ble.facts.value.message)

        // 4. Service discovery non-zero status surfaces failure message.
        ble.handle(PdshHostAction.BluetoothConnect(id))
        lastCallback!!.onServicesDiscovered(lastGatt!!, 129)
        idleMain()
        assertEquals("Heart Sensor：服务发现失败（GATT 状态 129）", ble.facts.value.message)

        // 5. Service changed closes connection and writes message.
        ble.handle(PdshHostAction.BluetoothConnect(id))
        lastCallback!!.onServiceChanged(lastGatt!!)
        idleMain()
        assertEquals("Heart Sensor：设备服务已变化，请重新连接", ble.facts.value.message)

        // 6. Explicit disconnect / fresh scan clears stale message.
        ble.handle(PdshHostAction.BluetoothDisconnect(id))
        assertEquals("", ble.facts.value.message)

        ble.handle(PdshHostAction.BluetoothConnect(id))
        lastCallback!!.onServiceChanged(lastGatt!!)
        idleMain()
        assertTrue(ble.facts.value.message.isNotEmpty())
        ble.handle(PdshHostAction.BluetoothScan(start = true))
        assertEquals("", ble.facts.value.message)
    }

    @Test
    fun `resolveBleScanName prefers advertisement name and safely falls back to cached GAP name`() {
        var gapLookups = 0
        assertEquals(
            "Adv Name",
            resolveBleScanName("Adv Name", sdkInt = 34, hasConnectPermission = true) {
                gapLookups++
                "Gap Name"
            },
        )
        assertEquals("non-blank advertisement name must not query device.name", 0, gapLookups)

        assertNull(
            resolveBleScanName(null, sdkInt = 34, hasConnectPermission = false) {
                gapLookups++
                "Gap Name"
            },
        )
        assertEquals("API 31+ without BLUETOOTH_CONNECT must not query device.name", 0, gapLookups)

        assertEquals(
            "Gap Name",
            resolveBleScanName("   ", sdkInt = 34, hasConnectPermission = true) {
                gapLookups++
                "Gap Name"
            },
        )
        assertEquals(1, gapLookups)

        assertEquals(
            "Legacy Gap",
            resolveBleScanName(null, sdkInt = 30, hasConnectPermission = false) {
                gapLookups++
                "Legacy Gap"
            },
        )
        assertEquals(2, gapLookups)

        assertNull(
            resolveBleScanName(null, sdkInt = 34, hasConnectPermission = true) {
                throw SecurityException("revoked")
            },
        )
    }
}
