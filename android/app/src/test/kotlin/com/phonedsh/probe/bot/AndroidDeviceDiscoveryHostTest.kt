// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest
import com.phonedsh.bot.profile.BotProfile
import com.phonedsh.domain.connector.ble.BleScanPhase
import com.phonedsh.probe.AndroidBleDevices
import com.phonedsh.probe.BleScanCoordinator
import com.phonedsh.probe.BleScanMachine
import com.phonedsh.probe.BleScanPlatform
import com.phonedsh.probe.BleScanPermissionState
import com.phonedsh.probe.LanScanDriver
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.AndroidAdbCandidate
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import com.phonedsh.ui.page.AndroidAdbConnectPhase
import com.phonedsh.ui.page.AndroidAdbFacts
import com.phonedsh.ui.page.LanDiscoveryFacts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
class AndroidDeviceDiscoveryHostTest {
    private class FakeBlePlatform : BleScanPlatform {
        var hasHardware = true
        var powered = true
        var granted = true
        var nowMs = 0L
        var starts = 0
        var stops = 0
        var callback: BleScanPlatform.Callback? = null
        var autoCompleteStart = true
        var autoCompleteStop = true

        override fun supported() = hasHardware
        override fun enabled() = powered
        override fun permitted() = granted
        override fun requestPermission(key: String) = Unit
        override fun start(callback: BleScanPlatform.Callback, completion: (Boolean) -> Unit) {
            this.callback = callback
            starts++
            if (autoCompleteStart) completion(true)
        }

        override fun stop(callback: BleScanPlatform.Callback, completion: (Boolean) -> Unit) {
            stops++
            if (autoCompleteStop) completion(true)
        }

        override fun now() = nowMs
        override fun timeout(action: () -> Unit): () -> Unit = {}
    }

    private class FakeLanDriver : LanScanDriver {
        private val mutable = MutableStateFlow(LanDiscoveryFacts())
        override val facts: StateFlow<LanDiscoveryFacts> = mutable
        val actions = ArrayList<PdshHostAction>()

        override fun handle(action: PdshHostAction) {
            actions += action
            if (action is PdshHostAction.LanScan) {
                mutable.value = mutable.value.copy(scanning = action.start)
            }
        }
    }

    private class FakeScheduler {
        data class Entry(val dueMs: Long, val runnable: Runnable, var cancelled: Boolean = false)
        val entries = ArrayList<Entry>()
        fun schedule(now: () -> Long, delayMs: Long, runnable: Runnable): () -> Unit {
            val entry = Entry(now() + delayMs, runnable)
            entries += entry
            return { entry.cancelled = true }
        }

        fun runDue(nowMs: Long) {
            val due = entries.filter { !it.cancelled && it.dueMs <= nowMs }.toList()
            for (entry in due) {
                entry.cancelled = true
                entry.runnable.run()
            }
        }
    }

    private fun createBleDevices(
        platform: FakeBlePlatform,
        scheduler: FakeScheduler = FakeScheduler(),
        now: () -> Long = { platform.nowMs },
        scanPermitted: () -> Boolean = { true },
        locationEnabled: () -> Boolean = { true },
        sdkInt: Int = 34,
    ): Pair<AndroidBleDevices, BleScanCoordinator.Host> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ble = AndroidBleDevices(
            context = context,
            clock = now,
            scheduleDelayed = { delayMs, runnable -> scheduler.schedule(now, delayMs, runnable) },
            scanPermittedOverride = scanPermitted,
            locationEnabledOverride = locationEnabled,
            sdkInt = sdkInt,
            scope = scope,
        )
        val coordinator = BleScanCoordinator(BleScanMachine(platform))
        val host = coordinator.host { }.also { it.hostStarted() }
        ble.attachHost(host) { }
        return ble to host
    }

    @Test
    fun bleScanLeaseOpensCoordinatorStartsScanAndClosesIdempotently() {
        val platform = FakeBlePlatform()
        val (ble, _) = createBleDevices(platform)

        assertFalse(ble.hasActiveScanLease())
        assertEquals(0, platform.starts)

        val leaseA = ble.acquireScan(reason = "discover_devices", ttlMs = 4_000L)
        assertTrue(leaseA.active)
        assertTrue(ble.hasActiveScanLease())
        assertEquals(1, platform.starts)
        assertEquals(BleScanPhase.SCANNING, ble.scanSnapshot.value.phase)

        // Second overlapping lease keeps the scan open when first lease closes twice (idempotently).
        val leaseB = ble.acquireScan(reason = "second_caller", ttlMs = 4_000L)
        leaseA.close()
        leaseA.close()
        assertFalse(leaseA.active)
        assertTrue(leaseB.active)
        assertTrue(ble.hasActiveScanLease())
        assertEquals(0, platform.stops)

        leaseB.close()
        assertFalse(leaseB.active)
        assertFalse(ble.hasActiveScanLease())
        assertEquals(1, platform.stops)
    }

    @Test
    fun bleScanLeaseTtlAutoExpiryClosesScanWithoutCallerClose() {
        val platform = FakeBlePlatform()
        val scheduler = FakeScheduler()
        val (ble, _) = createBleDevices(platform, scheduler = scheduler, now = { platform.nowMs })

        val lease = ble.acquireScan(reason = "ttl_test", ttlMs = 2_000L)
        assertTrue(lease.active)
        assertEquals(1, platform.starts)
        assertEquals(0, platform.stops)

        platform.nowMs = 2_000L
        scheduler.runDue(platform.nowMs)

        assertFalse(lease.active)
        assertFalse(ble.hasActiveScanLease())
        assertEquals(1, platform.stops)
    }

    @Test
    fun bleScanLeaseCoexistsWithVisibleBluetoothRoute() {
        val platform = FakeBlePlatform()
        val (ble, _) = createBleDevices(platform)

        // Open Bluetooth page first, then acquire & release a lease; page remains open.
        ble.handle(PdshHostAction.BluetoothPageVisible(visible = true))
        val lease = ble.acquireScan(reason = "discover_devices", ttlMs = 3_000L)
        assertEquals(1, platform.starts)
        lease.close()
        assertFalse(ble.hasActiveScanLease())
        assertEquals(0, platform.stops)

        // Leaving Bluetooth page tears down the coordinator page cleanly.
        ble.handle(PdshHostAction.BluetoothPageVisible(visible = false))
        assertEquals(1, platform.stops)
    }

    @Test
    fun missingBlePermissionOnApi31ReturnsExplicitPermissionRequiredTroubleshooting() = runBlocking {
        val platform = FakeBlePlatform()
        val (ble, _) = createBleDevices(platform, scanPermitted = { false }, sdkInt = 31)
        assertEquals(BleScanPermissionState.PERMISSION_REQUIRED, ble.scanPermissionState())

        val host = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { ble },
            adbFactsProvider = { null },
            lanDiscoveryProvider = { null },
            tvScanner = { emptyList() },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val snapshot = host.discover(BotDeviceDiscoveryRequest(categories = listOf("ble"), timeoutMs = 1_500))
        assertEquals(0, platform.starts)
        assertTrue(snapshot.candidates.isEmpty())
        val troubleshooting = snapshot.troubleshooting.orEmpty()
        assertEquals(1, troubleshooting.size)
        assertEquals("permission_required", troubleshooting.single().code)
        assertEquals("open_ble_settings", troubleshooting.single().action)
    }

    @Test
    fun disabledLocationOnApi30ReturnsExplicitPermissionRequiredTroubleshooting() = runBlocking {
        val platform = FakeBlePlatform()
        val (ble, _) = createBleDevices(
            platform,
            scanPermitted = { true },
            locationEnabled = { false },
            sdkInt = 30,
        )
        assertEquals(BleScanPermissionState.LOCATION_DISABLED, ble.scanPermissionState())

        val host = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { ble },
            adbFactsProvider = { null },
            lanDiscoveryProvider = { null },
            tvScanner = { emptyList() },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val snapshot = host.discover(BotDeviceDiscoveryRequest(categories = listOf("ble"), timeoutMs = 1_500))
        assertEquals(0, platform.starts)
        val troubleshooting = snapshot.troubleshooting.orEmpty()
        assertEquals(1, troubleshooting.size)
        assertEquals("permission_required", troubleshooting.single().code)
        assertEquals("open_ble_settings", troubleshooting.single().action)
    }

    @Test
    fun liveBleScanDiscoversSupportedBoardViaLeaseWhenBluetoothPageClosed() = runBlocking {
        val platform = FakeBlePlatform()
        val (ble, _) = createBleDevices(platform)

        val host = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { ble },
            adbFactsProvider = { null },
            lanDiscoveryProvider = { null },
            tvScanner = { emptyList() },
            bleSettleWindowMs = 0L,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val deferred = async(Dispatchers.Default) {
            host.discover(BotDeviceDiscoveryRequest(categories = listOf("ble"), timeoutMs = 2_000))
        }
        // Wait briefly for acquireScan to start the BLE scan, then emit one supported and one unsupported advertisement.
        val deadline = System.currentTimeMillis() + 1_000L
        while (platform.callback == null && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        platform.callback?.result("platform-airpods", "AirPods Pro", -50)
        platform.callback?.result("platform-board-1", "TonoLink-01", -42)

        val snapshot = deferred.await()
        assertFalse("Lease must be released in finally after discover()", ble.hasActiveScanLease())
        assertEquals(1, platform.stops)
        assertEquals(1, snapshot.candidates.size)
        val candidate = snapshot.candidates.single()
        assertFalse(candidate.peripheralId.isNullOrBlank())
        assertEquals("ble:${candidate.peripheralId}", candidate.id)
        assertEquals("TonoLink-01", candidate.name)
        assertEquals("board", candidate.category)
        assertEquals("ble", candidate.transport)
        assertEquals(true, candidate.online)
    }

    @Test
    fun connectedOnlyReportsLiveActiveConnectionsAndExcludesOfflineSavedAdb() = runBlocking {
        val savedOfflineAdb = AndroidAdbFacts(
            enabled = true,
            host = "192.168.1.9",
            port = 5555,
            candidates = listOf(
                AndroidAdbCandidate(
                    id = "tv-offline",
                    displayName = "书房电视",
                    host = "192.168.1.9",
                    port = 5555,
                    kind = AndroidAdbCandidateKind.ANDROID_TV,
                    controllable = true,
                ),
                AndroidAdbCandidate(
                    id = "tv-live",
                    displayName = "客厅电视",
                    host = "192.168.1.20",
                    port = 5555,
                    kind = AndroidAdbCandidateKind.ANDROID_TV,
                    controllable = true,
                ),
            ),
            connectionPhases = mapOf(
                "tv-offline" to AndroidAdbConnectPhase.Failed("offline"),
                "tv-live" to AndroidAdbConnectPhase.Connected(model = "MiTV-Living"),
            ),
        )
        val host = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { null },
            adbFactsProvider = { savedOfflineAdb },
            lanDiscoveryProvider = { null },
            tvScanner = { emptyList() },
            boundBotIdLookup = { id -> if (id == "adb:192.168.1.20:5555") "bot-tv-living" else null },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val snapshot = host.discover(BotDeviceDiscoveryRequest(categories = listOf("tv"), timeoutMs = 1_500))
        // Offline saved ADB target MUST NOT appear in connected[]; ONLY live Connected phase appears.
        assertEquals(1, snapshot.connected.size)
        val live = snapshot.connected.single()
        assertEquals("adb:192.168.1.20:5555", live.id)
        assertEquals("MiTV-Living", live.name)
        assertEquals("bot-tv-living", live.botId)
        assertEquals(true, live.bound)
        assertEquals(true, live.online)
    }

    @Test
    fun scanLanCancellationAlwaysStopsScanInNonCancellableFinally() = runBlocking {
        val fakeLan = FakeLanDriver()
        val host = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { null },
            adbFactsProvider = { null },
            lanDiscoveryProvider = { fakeLan },
            tvScanner = { emptyList() },
            lanScanDurationMs = 5_000L,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
        )
        val job = async {
            host.discover(BotDeviceDiscoveryRequest(categories = listOf("lan"), timeoutMs = 5_000))
        }
        val deadline = System.currentTimeMillis() + 1_000L
        while (fakeLan.actions.none { it == PdshHostAction.LanScan(start = true) } &&
            System.currentTimeMillis() < deadline
        ) {
            delay(10L)
        }
        assertTrue(fakeLan.facts.value.scanning)
        job.cancel()
        runCatching { job.await() }

        assertEquals(
            listOf(PdshHostAction.LanScan(start = true), PdshHostAction.LanScan(start = false)),
            fakeLan.actions,
        )
        assertFalse(fakeLan.facts.value.scanning)
    }

    @Test
    fun deviceHubPersonaReflectsRenamedBotProfile() {
        val persona = BotProfile.deviceHubStewardPersona("我的智能中枢")
        assertTrue(persona.contains("你是「我的智能中枢」"))
        assertFalse(persona.contains("你是「我的设备」"))
    }
}
