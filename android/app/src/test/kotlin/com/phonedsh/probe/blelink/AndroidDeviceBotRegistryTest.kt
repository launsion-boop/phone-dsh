// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotOutcome
import com.phonedsh.bot.devicebot.DeviceBotRosterEntry
import com.phonedsh.bot.devicebot.DeviceBotText
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

        // Standard GATT peripheral created once; deleting Bot while connected does not resurrect on auto-poll.
        val gattUuid = "12345678-1234-1234-1234-1234567890ab"
        val created = registry.ensureConnectedGatt(gattUuid, "AirPods Pro", listOf("battery"))
        assertEquals(DeviceBotOutcome.Created("bot-1"), created)
        host.bots.removeAll { it.id == "bot-1" }
        assertNull(registry.ensureConnectedGatt(gattUuid, "AirPods Pro", listOf("battery")))
        assertEquals(1, host.createCount)

        // Explicit user toggle bypasses connection gate and creates again.
        val explicit = registry.gattGrantTurnedOn(gattUuid, "AirPods Pro", listOf("battery", "alert"))
        assertEquals(DeviceBotOutcome.Created("bot-2"), explicit)
        assertEquals(2, host.createCount)

        // Foreign JSON entries survived SharedPreferences round-trip intact.
        val rawBindings = JSONObject(prefs.getString(DeviceBotMapStore.BINDINGS_KEY, "{}")!!)
        assertTrue(rawBindings.get("future:obj") is JSONObject)
        assertEquals(1, rawBindings.getJSONObject("future:obj").getInt("v"))
        val rawIntents = JSONObject(prefs.getString(DeviceBotMapStore.INTENTS_KEY, "{}")!!)
        assertEquals(42, rawIntents.getInt("future:num"))
    }
}
