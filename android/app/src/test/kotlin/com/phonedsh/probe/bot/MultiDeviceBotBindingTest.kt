// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotKey
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotRosterEntry
import com.phonedsh.probe.blelink.AndroidDeviceBotRegistry
import com.phonedsh.probe.blelink.SharedPreferencesDeviceBotMapStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Multi-instance hardware binding (`spec/device/v1/device-bot.md`): 1 physical unit <-> 1 Bot,
 * scoped keys per unit, legacy constant alias migrated only for the first unit, and deleting one
 * unit never touches its siblings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiDeviceBotBindingTest {
    private class FakeHost : DeviceBotHost {
        val bots = ArrayList<DeviceBotRosterEntry>()
        var createCount = 0

        override suspend fun roster(): List<DeviceBotRosterEntry> = bots.toList()
        override suspend fun createdBots(): Map<String, String> = emptyMap()
        override suspend fun createDeviceBot(
            name: String,
            description: String,
            key: String,
            creationId: String,
        ): String {
            createCount++
            val id = "bot-$createCount"
            bots.add(DeviceBotRosterEntry(id, name))
            return id
        }
    }

    private fun registry(): Pair<AndroidDeviceBotRegistry, FakeHost> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("multi-device-${System.nanoTime()}", Context.MODE_PRIVATE)
        val store = DeviceBotMapStore(SharedPreferencesDeviceBotMapStorage(prefs))
        val host = FakeHost()
        return AndroidDeviceBotRegistry(store = store, host = host) to host
    }

    @Test
    fun androidTvKeepsOneScopedBotPerTvAndMigratesTheLegacyAliasOnce() = runBlocking {
        val (registry, _) = registry()
        val first = registry.ensureAndroidTvBot("192.168.1.10:5555", "客厅电视")
        assertNotNull(first)
        // The first unit migrates the legacy constant alias onto its scoped key.
        assertEquals(first, registry.androidTvBotId())

        val second = registry.ensureAndroidTvBot("192.168.1.22:5555", "卧室电视")
        assertNotNull(second)
        assertNotEquals(first, second)
        assertEquals(listOf(first, second), registry.allAndroidTvBotIds())
        assertTrue(registry.isAndroidTvBot(first!!))
        assertEquals("192.168.1.10-5555", registry.androidTvDeviceId(first))
        assertEquals("192.168.1.22-5555", registry.androidTvDeviceId(second!!))
        assertTrue(DeviceBotKey.isAndroidTvKey(DeviceBotKey.androidTv("192.168.1.22:5555")!!))
        assertFalse(DeviceBotKey.isAndroidTvKey(DeviceBotKey.METALIO))
        // Re-running the same unit is idempotent (no duplicate Bot).
        assertEquals(second, registry.ensureAndroidTvBot("192.168.1.22:5555", "卧室电视"))
    }

    @Test
    fun deletingOneTvUnbindsOnlyThatUnitAndKeepsTheSibling() = runBlocking {
        val (registry, _) = registry()
        val first = registry.ensureAndroidTvBot("192.168.1.10:5555", "客厅电视")!!
        val second = registry.ensureAndroidTvBot("192.168.1.22:5555", "卧室电视")!!

        registry.unbindBot(first)
        assertTrue(registry.keys(first).isEmpty())
        assertEquals(listOf(second), registry.allAndroidTvBotIds())
        assertEquals(second, registry.botId(DeviceBotKey.androidTv("192.168.1.22:5555")!!))

        // Removing a single scoped key never deletes the Bot itself.
        val removed = registry.unbindDeviceKey(DeviceBotKey.androidTv("192.168.1.22:5555")!!)
        assertEquals(second, removed)
        assertTrue(registry.allAndroidTvBotIds().isEmpty())
    }

    @Test
    fun tonoLinkBoardsProjectOneUnitPerBoundBoard() = runBlocking {
        val (registry, _) = registry()
        val first = registry.ensureBoard("PhoneAgent-7356")!!
        val second = registry.ensureBoard("PhoneAgent-9A02")!!
        registry.markBoardConnected("PhoneAgent-7356")
        registry.markBoardConnected("PhoneAgent-9A02")
        assertEquals(setOf("PhoneAgent-7356", "PhoneAgent-9A02"), registry.connectedBoardNames)
        assertEquals(listOf(first, second), registry.allTonoLinkBotIds())
        assertEquals("phoneagent-9a02", registry.tonoLinkBoardName(second))

        registry.markBoardDisconnected("PhoneAgent-7356")
        assertEquals(setOf("PhoneAgent-9A02"), registry.connectedBoardNames)
        assertEquals(listOf(first, second), registry.allTonoLinkBotIds())
    }
}
