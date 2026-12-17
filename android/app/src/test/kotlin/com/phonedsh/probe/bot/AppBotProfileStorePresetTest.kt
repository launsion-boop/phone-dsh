// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.bot.profile.BotProfile
import com.phonedsh.bot.profile.BotRoster
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppBotProfileStorePresetTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("pdsh-bot-preset-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun mainBotWithRetiredDefaultNameReadsAsNewDefault() {
        File(tempDir, "agents-index.json").writeText(
            """{"schemaVersion":3,"agents":[""" +
                """{"schema":3,"id":"main","name":"大肥鱼","name_explicit":false,"created_at":1,"updated_at":1},""" +
                """{"schema":3,"id":"agent-x","name":"大肥鱼","name_explicit":true,"created_at":2,"updated_at":2}]}""",
        )
        val bots = AppBotProfileStore(tempDir) { 5L }.read().bots
        assertEquals(BotProfile.DEFAULT_MAIN_NAME, bots.first { it.id == "main" }.name)
        // Only the main Bot is migrated; another Bot keeps its chosen name.
        assertEquals("大肥鱼", bots.first { it.id == "agent-x" }.name)
    }

    @Test
    fun firstLaunchSeedsDeviceHubPresetImmediatelyAfterMainAndIsIdempotent() {
        var now = 10_000L
        val store = AppBotProfileStore(tempDir) { now }

        assertTrue(store.bootstrapDeviceHubPresetIfNeeded())
        val first = store.read()
        assertEquals(listOf("main", BotProfile.DEVICE_HUB_PRESET_ID), first.bots.map { it.id })

        val deviceHub = first.bots[1]
        assertEquals("我的设备", deviceHub.name)
        assertEquals(BotFishColor.TEAL, deviceHub.fishColor)
        assertEquals(BotFishHairstyle.BOB, deviceHub.fishHairstyle)
        assertFalse(deviceHub.nameExplicit)
        assertEquals(BotProfile.DEVICE_HUB_DESCRIPTION, deviceHub.description)
        assertEquals(10_000L, deviceHub.createdAt)

        val settingsJson = JsonValue.parse(File(tempDir, "runtime-settings.json").readText()) as JsonObject
        val seeded = (settingsJson["seededPresets"] as? JsonArray)?.values
            ?.mapNotNull { (it as? JsonString)?.value }
            .orEmpty()
        assertEquals(listOf(BotProfile.DEVICE_HUB_PRESET_ID), seeded)

        // Second launch is a no-op and does not duplicate
        now = 20_000L
        assertFalse(store.bootstrapDeviceHubPresetIfNeeded())
        assertEquals(listOf("main", BotProfile.DEVICE_HUB_PRESET_ID), store.read().bots.map { it.id })
    }

    @Test
    fun existingInstallSeedsDeviceHubAfterMainAndPreservesExistingBotsAndSettings() {
        val store = AppBotProfileStore(tempDir) { 5_000L }
        val custom = BotProfile(id = "custom-1", name = "翻译助手", nameExplicit = true, createdAt = 1_000L, updatedAt = 1_000L)
        store.write(BotRoster(bots = listOf(AppBotRoster.profile(), custom), mainBotID = "main"))
        store.setMain("main")

        assertTrue(store.bootstrapDeviceHubPresetIfNeeded())
        val roster = store.read()
        assertEquals(listOf("main", BotProfile.DEVICE_HUB_PRESET_ID, "custom-1"), roster.bots.map { it.id })
        assertEquals("main", roster.mainBotID)
    }

    @Test
    fun deletingDeviceHubPresetNeverResurrectsOnSubsequentLaunches() {
        val store = AppBotProfileStore(tempDir) { 1_000L }
        assertTrue(store.bootstrapDeviceHubPresetIfNeeded())
        val seededRoster = store.read()
        assertNotNull(seededRoster.bots.firstOrNull { it.id == BotProfile.DEVICE_HUB_PRESET_ID })

        // Simulate user deleting the preset Bot
        val afterDelete = seededRoster.copy(bots = seededRoster.bots.filterNot { it.id == BotProfile.DEVICE_HUB_PRESET_ID })
        store.write(afterDelete)
        assertEquals(listOf("main"), store.read().bots.map { it.id })

        // Subsequent launch must NOT re-create "device-hub"
        assertFalse(store.bootstrapDeviceHubPresetIfNeeded())
        assertEquals(listOf("main"), store.read().bots.map { it.id })
    }
}
