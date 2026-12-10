// SPDX-License-Identifier: MIT
package com.phonedsh.bot.authz

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.GoldenFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real classifier with the merged `tool-effects` fixture. The
 * `.phone.json` overlay replaces upstream display strings, so this is the
 * phone consumer's view; no expected effect is copied into the test.
 */
class BotToolEffectsGoldenTest {
    @Test
    fun validInvalidAndNativeMcpEffectsMatchTheMergedGolden() {
        val fixture = GoldenFixture.mergedObject("tool-effects")
        val calls = GoldenFixture.objects(fixture, "valid") +
            GoldenFixture.objects(fixture, "invalid") +
            GoldenFixture.objects(fixture, "nativeMcp")
        assertTrue("tool-effects must carry cases", calls.isNotEmpty())
        for (call in calls) {
            val name = GoldenFixture.requireString(call, "name")
            val args = GoldenFixture.at(call, "args")!!
            val expectedPolicy = GoldenFixture.requireString(call, "policy")
            val expected = GoldenFixture.objectValue(call, "effect")
            val actual = BotToolEffectClassifier.effect(name, args)
            assertEquals("$name policy", expectedPolicy, actual.policy.wire)
            assertJsonEquals("$name effect", expected, actual.toJson())
        }
    }

    @Test
    fun browserToolsOnlyAskForClearDataAndMatchSharedGolden() {
        val vector = GoldenFixture.rawObject("tool-effects.phone")
        val entries = (vector["nativeMcp"] as JsonArray).values
            .map { it as JsonObject }
            .filter { (it["name"] as JsonString).value.startsWith("mcp__phone__browser_") }
        assertEquals(20, entries.size)
        for (entry in entries) {
            val name = (entry["name"] as JsonString).value
            val args = entry["args"] as JsonObject
            val expectedPolicy = (entry["policy"] as JsonString).value
            val expected = entry["effect"] as JsonObject
            val actual = BotToolEffectClassifier.effect(name, args)
            assertEquals("policy mismatch for $name", expectedPolicy, actual.policy.wire)
            assertEquals("tool mismatch for $name", (expected["tool"] as JsonString).value, actual.tool)
            assertEquals("operation mismatch for $name", (expected["operation"] as JsonString).value, actual.operation)
            assertEquals("resource mismatch for $name", (expected["resource"] as JsonString).value, actual.resource)
            assertEquals("mutability mismatch for $name", (expected["mutability"] as JsonString).value, actual.mutability.wire)
            assertEquals("label mismatch for $name", (expected["label"] as JsonString).value, actual.label)
            assertEquals("detail mismatch for $name", (expected["detail"] as JsonString).value, actual.detail)
            assertTrue(actual.known)
            assertTrue(actual.isMcp)
            if (name == "mcp__phone__browser_clear_data") {
                assertEquals(BotToolPolicy.ASK, actual.policy)
                assertEquals(BotToolMutability.DESTRUCTIVE, actual.mutability)
                assertEquals(null, actual.grantResource)
                assertFalse(actual.canUseStandingGrant)
            } else {
                assertEquals("$name must run auto without card", BotToolPolicy.AUTO, actual.policy)
            }
        }
    }

    @Test
    fun unknownToolsAreWriteClassAskAndNotKnown() {
        val effect = BotToolEffectClassifier.effect("GenerateImage", JsonObject(emptyMap()))
        assertFalse(effect.known)
        assertEquals("tool.unclassified", effect.operation)
        assertEquals(BotToolPolicy.ASK, effect.policy)
        assertEquals(BotToolMutability.WRITE, effect.mutability)
    }

    @Test
    fun int64BoundaryNumbersDoNotThrow() {
        val effect = BotToolEffectClassifier.effect(
            "RecallMemory",
            jsonObject("limit" to JsonNumber("9223372036854775808")),
        )
        assertTrue(effect.detail.contains("limit="))
    }
}
