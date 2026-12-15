// SPDX-License-Identifier: MIT

package com.phonedsh.bot.profile

import org.junit.Assert.assertEquals
import org.junit.Test

/** bot-drawer.md §2: the device-hub preset never wins automatic main selection while a regular Bot exists. */
class BotRosterDeviceHubMainTest {
    private val hub = BotProfile.DEVICE_HUB_PRESET_ID

    @Test
    fun missingPointerSkipsThePreset() {
        assertEquals("agent-a", BotRosterRules.repairMainBotID(listOf(hub, "agent-a"), null))
        assertEquals("agent-a", BotRosterRules.repairMainBotID(listOf(hub, "agent-a"), "gone"))
    }

    @Test
    fun presetAloneIsMainAndExplicitChoiceIsKept() {
        assertEquals(hub, BotRosterRules.repairMainBotID(listOf(hub), null))
        assertEquals(hub, BotRosterRules.repairMainBotID(listOf("agent-a", hub), hub))
    }

    @Test
    fun deletingMainSkipsThePreset() {
        val outcome = BotRosterRules.delete(listOf("agent-a", hub, "agent-b"), "agent-a", "agent-a")
        assertEquals("agent-b", (outcome as BotRosterDeleteOutcome.Deleted).mainBotID)
    }
}
