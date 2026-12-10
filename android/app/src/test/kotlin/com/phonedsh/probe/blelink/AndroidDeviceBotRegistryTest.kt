// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotKey
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotOutcome
import com.phonedsh.bot.devicebot.DeviceBotRosterEntry
import com.phonedsh.bot.devicebot.DeviceBotText
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidDeviceBotRegistryTest {
    private class FakeHost : DeviceBotHost {
        val bots = ArrayList<DeviceBotRosterEntry>()
        val created = LinkedHashMap<String, String>()
        var createCount = 0

        override suspend fun roster(): List<DeviceBotRosterEntry> = bots.toList()
        override suspend fun createdBots(): Map<String, String> = created.toMap()
        override suspend fun createDeviceBot(name: String, description: String, key: String, creationId: String): String {
            createCount++
            val id = "bot-$createCount"
            bots.add(DeviceBotRosterEntry(id, name))
            created[creationId] = id
            return id
        }
    }

    @Test
    fun sharedPrefsPreservesForeignEntriesAndRegistryGatesConnections() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("device-bot-test-${System.nanoTime()}", Context.MODE_PRIVATE)
        prefs.edit()
            .putString(DeviceBotMapStore.BINDINGS_KEY, """{"future:obj":{"v":1},"tonolink:phoneagent-ab12":"bot-legacy"}""")
            .putString(DeviceBotMapStore.INTENTS_KEY, """{"future:num":42}""")
            .commit()

        val storage = SharedPreferencesDeviceBotMapStorage(prefs)
        val store = DeviceBotMapStore(storage)
        val host = FakeHost().apply {
            bots.add(DeviceBotRosterEntry("bot-legacy", DeviceBotText.BOARD_NAME))
        }
        val registry = AndroidDeviceBotRegistry(store = store, host = host)

        // TonoLink board alias moves legacy binding to Link key without creating a duplicate Bot.
        val aliased = registry.ensureLink(
            deviceId = "LINK-BOARD-01",
            deviceName = "PhoneAgent-AB12",
            linkTools = listOf("light.set"),
            isTonoLinkBoard = true,
        )
        assertEquals(DeviceBotOutcome.Bound("bot-legacy"), aliased)
        assertEquals("bot-legacy", registry.botId("link-board-01"))
        assertEquals("link-board-01", registry.deviceId("bot-legacy"))
        assertEquals(0, host.createCount)

        // Link device created once; deleting Bot while connected does not resurrect until disconnected.
        val created = registry.ensureLink(
            deviceId = "LINK-DEV-02",
            deviceName = "Timer Device",
            linkTools = listOf("app.info"),
            isTonoLinkBoard = false,
        )
        assertEquals(DeviceBotOutcome.Created("bot-1"), created)
        host.bots.removeAll { it.id == "bot-1" }
        assertNull(
            registry.ensureLink(
                deviceId = "LINK-DEV-02",
                deviceName = "Timer Device",
                linkTools = listOf("app.info"),
                isTonoLinkBoard = false,
            ),
        )
        assertEquals(1, host.createCount)

        // After disconnect, reconnecting creates a new Bot.
        registry.markDisconnected("link-dev-02")
        val recreated = registry.ensureLink(
            deviceId = "LINK-DEV-02",
            deviceName = "Timer Device",
            linkTools = listOf("app.info"),
            isTonoLinkBoard = false,
        )
        assertEquals(DeviceBotOutcome.Created("bot-2"), recreated)
        assertEquals(2, host.createCount)

        // Foreign JSON entries survived SharedPreferences round-trip intact.
        val rawBindings = JSONObject(prefs.getString(DeviceBotMapStore.BINDINGS_KEY, "{}")!!)
        assertTrue(rawBindings.get("future:obj") is JSONObject)
        assertEquals(1, rawBindings.getJSONObject("future:obj").getInt("v"))
        val rawIntents = JSONObject(prefs.getString(DeviceBotMapStore.INTENTS_KEY, "{}")!!)
        assertEquals(42, rawIntents.getInt("future:num"))
    }

    @Test
    fun twoXiaozhiLinksCreateTwoDistinctBotsWithHardwareSuffixes() = runBlocking {
        val store = DeviceBotMapStore()
        val host = FakeHost()
        val registry = AndroidDeviceBotRegistry(store = store, host = host)

        val botA = registry.ensureBoard("PhoneAgent-7356")
        val botB = registry.ensureBoard("PhoneAgent-9A02")
        assertEquals("bot-1", botA)
        assertEquals("bot-2", botB)
        assertNotEquals(botA, botB)

        assertEquals("小智Link-7356", host.bots.first { it.id == botA }.name)
        assertEquals("小智Link-9A02", host.bots.first { it.id == botB }.name)
        assertEquals(botA, registry.tonoLinkBotId("PhoneAgent-7356"))
        assertEquals(botB, registry.tonoLinkBotId("PhoneAgent-9A02"))
        assertEquals(listOf(botA, botB), registry.allTonoLinkBotIds())
        assertTrue(registry.isTonoLinkBot(botA!!))
        assertTrue(registry.isTonoLinkBot(botB!!))

        registry.markBoardConnected("PhoneAgent-7356")
        registry.markBoardConnected("PhoneAgent-9A02")
        assertEquals(setOf("PhoneAgent-7356", "PhoneAgent-9A02"), registry.connectedBoardNames)

        // Deleting board A leaves board B completely intact.
        val unbound = registry.unbindDeviceKey(DeviceBotKey.tonolink("PhoneAgent-7356")!!)
        assertEquals(botA, unbound)
        assertNull(registry.tonoLinkBotId("PhoneAgent-7356"))
        assertEquals(botB, registry.tonoLinkBotId("PhoneAgent-9A02"))
        assertEquals(listOf(botB), registry.allTonoLinkBotIds())
        assertEquals(setOf("PhoneAgent-9A02"), registry.connectedBoardNames)
    }

    @Test
    fun ensureLinkForTonoLinkBoardsUsesHardwareSuffixNaming() = runBlocking {
        val store = DeviceBotMapStore()
        val host = FakeHost()
        val registry = AndroidDeviceBotRegistry(store = store, host = host)

        val out1 = registry.ensureLink(
            deviceId = "link-7356",
            deviceName = "PhoneAgent-7356",
            linkTools = listOf("light.set"),
            isTonoLinkBoard = true,
        )
        val out2 = registry.ensureLink(
            deviceId = "link-9a02",
            deviceName = "PhoneAgent-9A02",
            linkTools = listOf("light.set"),
            isTonoLinkBoard = true,
        )
        assertEquals(DeviceBotOutcome.Created("bot-1"), out1)
        assertEquals(DeviceBotOutcome.Created("bot-2"), out2)
        assertEquals("小智Link-7356", host.bots.first { it.id == "bot-1" }.name)
        assertEquals("小智Link-9A02", host.bots.first { it.id == "bot-2" }.name)
        assertEquals("bot-1", registry.tonoLinkBotId("PhoneAgent-7356"))
        assertEquals("bot-2", registry.tonoLinkBotId("PhoneAgent-9A02"))
    }
}
