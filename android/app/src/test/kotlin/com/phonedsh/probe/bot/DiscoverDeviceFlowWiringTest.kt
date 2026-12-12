// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotRosterEntry
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.probe.blelink.AndroidDeviceBotRegistry
import com.phonedsh.probe.blelink.SharedPreferencesDeviceBotMapStorage
import com.phonedsh.probe.discoverHandoffRoute
import com.phonedsh.probe.discoverMetalioPairingStatus
import com.phonedsh.ui.bot.state.BotRosterEntry
import com.phonedsh.ui.bot.state.BotRosterRuntimeState
import com.phonedsh.ui.nav.PdshRoute
import com.phonedsh.ui.page.DiscoverDevice
import com.phonedsh.ui.page.DiscoverNearbyCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app half of 发现 › 设备 following iOS: bound-unit actions, nearby 去对话, handoff routes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiscoverDeviceFlowWiringTest {
    private class FakeHost : DeviceBotHost {
        val bots = ArrayList<DeviceBotRosterEntry>()
        override suspend fun roster(): List<DeviceBotRosterEntry> = bots.toList()
        override suspend fun createdBots(): Map<String, String> = emptyMap()
        override suspend fun createDeviceBot(name: String, description: String, key: String, creationId: String): String {
            val id = "bot-${bots.size + 1}"
            bots.add(DeviceBotRosterEntry(id, name))
            return id
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun registry(): Pair<AndroidDeviceBotRegistry, FakeHost> {
        val prefs = context.getSharedPreferences("discover-flow-${System.nanoTime()}", Context.MODE_PRIVATE)
        val host = FakeHost()
        return AndroidDeviceBotRegistry(store = DeviceBotMapStore(SharedPreferencesDeviceBotMapStorage(prefs)), host = host) to host
    }

    private fun entry(id: String, name: String) = BotRosterEntry(
        id = id,
        name = name,
        description = "",
        appearance = BotFishAppearance.CLASSIC,
        isMainBot = false,
        isHidden = false,
        unreadCount = 0,
        lastMessageAt = null,
        runtime = BotRosterRuntimeState(),
    )

    private fun wiring(
        registry: AndroidDeviceBotRegistry,
        host: FakeHost,
        metalioActiveHost: String? = null,
    ) = AndroidDeviceDiscoveryWiring(
        appContext = context,
        discoveryHost = AndroidDeviceDiscoveryHost(
            bleDevicesProvider = { null },
            adbFactsProvider = { null },
            lanDiscoveryProvider = { null },
            tvScanner = { emptyList() },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        ),
        deviceBotRegistryProvider = { registry },
        rosterProvider = { host.bots.map { entry(it.id, it.name) } },
        androidAdbHostProvider = { null },
        bleDevicesProvider = { null },
        lanDiscoveryProvider = { null },
        metalioActiveHostProvider = { metalioActiveHost },
        pollIntervalMs = 1L,
    )

    @Test
    fun aConnectedNearbyRowOpensItsBotInsteadOfConnectingAgain() {
        val (registry, host) = registry()
        val wiring = wiring(registry, host)
        val opened = mutableListOf<String>()
        val handoffs = mutableListOf<AndroidDeviceDiscoveryWiring.DeviceConnectHandoff>()
        wiring.connectNearby(
            DiscoverNearbyCandidate(id = "tv", name = "电视", category = "tv", transport = "adb", address = "192.0.2.5", connectedBotId = "bot-9"),
            onConnectedBot = { opened += it },
            onHandoff = { handoffs += it },
        )
        assertEquals(listOf("bot-9"), opened)
        assertTrue(handoffs.isEmpty())
        assertTrue(wiring.connectPhases.value.isEmpty())
    }

    @Test
    fun theOnlyMetalioBotIsOnlineWhileASessionIsLive() = runBlocking {
        val (registry, host) = registry()
        registry.ensureMetalioBot(host = "metalio-a1.local", label = "墨水屏")
        val offline = wiring(registry, host).boundUnits().single { it.device == DiscoverDevice.METALIO_EINK }
        assertFalse(offline.online)
        val online = wiring(registry, host, metalioActiveHost = "metalio-a1.local")
            .boundUnits().single { it.device == DiscoverDevice.METALIO_EINK }
        assertTrue(online.online)
    }

    @Test
    fun deletingATvUnitDeletesOnlyItsBotAndBinding() = runBlocking {
        val (registry, host) = registry()
        val first = registry.ensureAndroidTvBot("192.0.2.10:5555", "客厅电视")!!
        val second = registry.ensureAndroidTvBot("192.0.2.22:5555", "卧室电视")!!
        val wiring = wiring(registry, host)
        val unit = wiring.boundUnits().single { it.botId == first }
        val deleted = mutableListOf<String>()
        wiring.deleteBoundUnit(unit, deleteBot = { deleted += it })
        assertEquals(listOf(first), deleted)
        assertEquals(listOf(second), registry.allAndroidTvBotIds())
    }

    @Test
    fun deletingTheLastMetalioUnitClearsTheSavedHost() = runBlocking {
        val (registry, host) = registry()
        val bot = registry.ensureMetalioBot(host = "metalio-a1.local", label = "墨水屏")!!
        val wiring = wiring(registry, host)
        var cleared = 0
        wiring.deleteBoundUnit(
            wiring.boundUnits().single { it.botId == bot },
            deleteBot = {},
            onLastMetalioRemoved = { cleared += 1 },
        )
        assertEquals(1, cleared)
    }

    @Test
    fun aFailedReconnectIsShownOnThatUnitOnly() = runBlocking {
        val (registry, host) = registry()
        val bot = registry.ensureMetalioBot(host = "metalio-a1.local", label = "墨水屏")!!
        val wiring = wiring(registry, host)
        val unit = wiring.boundUnits().single { it.botId == bot }
        wiring.reconnectBoundUnit(unit) { "墨水屏不在线" }!!.join()
        val after = wiring.boundUnits().single { it.botId == bot }
        assertFalse(after.reconnecting)
        // The row says what to check in plain words, not the raw reason.
        assertEquals("没连上墨水屏，请确认它已开机，并和手机在同一 Wi‑Fi。", after.reconnectError)

        wiring.reconnectBoundUnit(after) { null }!!.join()
        assertNull(wiring.boundUnits().single { it.botId == bot }.reconnectError)
    }

    @Test
    fun handoffsGoWhereIosSendsThem() {
        assertEquals(PdshRoute.Mcp, discoverHandoffRoute("lan"))
        assertEquals(PdshRoute.Bluetooth, discoverHandoffRoute("ble"))
        assertEquals(PdshRoute.AndroidAdb, discoverHandoffRoute("tv"))
    }

    @Test
    fun metalioPairingCardFollowsThePairingTurn() {
        assertNull(discoverMetalioPairingStatus(null, awaitingDevice = false, languageId = "zh"))
        assertEquals("正在发起配对…", discoverMetalioPairingStatus("metalio-a1.local", awaitingDevice = false, languageId = "zh"))
        assertEquals(
            "请在墨水屏上点「允许」完成配对",
            discoverMetalioPairingStatus("metalio-a1.local", awaitingDevice = true, languageId = "zh"),
        )
    }
}
