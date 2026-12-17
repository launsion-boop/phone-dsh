// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceskills

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.GoldenFixture
import com.phonedsh.bot.mcp.BotMCPPrincipalKind
import com.phonedsh.bot.metalio.MetalioAuthoringGuide
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** spec/device/v1/device-skills.md §6: the shared vectors judge the real parser, resolver and renderer. */
class DeviceSkillsGoldenTest {
    private val kind = "metalio-eink4"
    private val golden: JsonObject = JsonValue.parse(
        Files.readString(GoldenFixture.repoRoot.resolve("spec/device/v1/golden/device-skills.json")),
    ) as JsonObject

    private fun cases(key: String): List<JsonObject> = (golden[key] as JsonArray).values.map { it as JsonObject }
    private fun JsonObject.str(key: String): String = (this[key] as JsonString).value
    private fun name(c: JsonObject) = c.str("name")

    @Test
    fun validation() {
        val all = cases("validation")
        assertTrue(all.size > 20)
        for (c in all) {
            val expect = (c["expectValid"] as JsonBool).value
            assertEquals(name(c), expect, DeviceSkill.parse(c["skill"], DeviceSkill.Source.DEVICE) != null)
        }
    }

    @Test
    fun deviceResponses() {
        for (c in cases("responses")) {
            val got = DeviceSkills.parseDeviceResponse(c["response"], kind).map { it.id to it.version }
            val want = (c["expect"] as JsonArray).values.map { (it as JsonObject).let { o -> o.str("id") to o.str("version") } }
            assertEquals(name(c), want, got)
        }
    }

    @Test
    fun responseTextPath() {
        val skill = """{"id":"eink-app-design","version":"1.2.0","title":"t","targets":["metalio-eink4"],"body":"b"}"""
        assertEquals(listOf("1.2.0"), DeviceSkills.parseDeviceResponse("""{"v":1,"skills":[$skill]}""", kind).map { it.version })
        assertEquals(emptyList<DeviceSkill>(), DeviceSkills.parseDeviceResponse("""{"v":1.0,"skills":[$skill]}""", kind))
        assertEquals(emptyList<DeviceSkill>(), DeviceSkills.parseDeviceResponse("""{"v":true,"skills":[$skill]}""", kind))
        assertEquals(emptyList<DeviceSkill>(), DeviceSkills.parseDeviceResponse("not json", kind))
        assertEquals(emptyList<DeviceSkill>(), DeviceSkills.parseDeviceResponse(" ".repeat(64 * 1024 + 1), kind))
    }

    @Test
    fun resolution() {
        for (c in cases("resolution")) {
            val builtin = (c["builtin"] as JsonArray).values.map { assertNotNull(DeviceSkill.parse(it, DeviceSkill.Source.BUILTIN)); DeviceSkill.parse(it, DeviceSkill.Source.BUILTIN)!! }
            val device = (c["device"] as JsonArray).values.map { DeviceSkill.parse(it, DeviceSkill.Source.DEVICE)!! }
            val got = DeviceSkills.resolve(builtin, device, kind).map { Triple(it.id, it.version, it.source.wire) }
            val want = (c["expect"] as JsonArray).values.map {
                val o = it as JsonObject
                Triple(o.str("id"), o.str("version"), o.str("source"))
            }
            assertEquals(name(c), want, got)
        }
    }

    @Test
    fun rendering() {
        for (c in cases("rendering")) {
            val skills = (c["skills"] as JsonArray).values.map {
                val o = it as JsonObject
                val source = DeviceSkill.Source.entries.first { s -> s.wire == o.str("source") }
                DeviceSkill.parse(o["skill"], source)!!
            }
            val budget = (c["budget"] as JsonNumber).raw.toInt()
            assertEquals(name(c), c.str("expect"), DeviceSkills.render(c.str("base"), skills, budget))
        }
    }

    @Test
    fun embeddedBuiltinsEqualSpecFiles() {
        val dir = GoldenFixture.repoRoot.resolve("spec/device/v1/skills")
        val files = Files.list(dir).use { s -> s.filter { it.toString().endsWith(".json") }.toList() }
        assertEquals(files.size, BuiltinDeviceSkills.all.size)
        for (file in files) {
            val spec = DeviceSkill.parse(JsonValue.parse(Files.readString(file)), DeviceSkill.Source.BUILTIN)
            assertNotNull(file.fileName.toString(), spec)
            assertEquals(file.fileName.toString(), spec, BuiltinDeviceSkills.all.first { it.id == spec!!.id })
        }
    }

    @Test
    fun metalioPersonaFitsGuideAndBuiltinSkill() {
        val decorated = DeviceSkills.decorate(
            persona = MetalioAuthoringGuide.decorate(
                persona = { _, _, _ -> "你的名字是Metalio 墨水屏。用户问起名字时如实回答。" },
                isMetalioBot = { true },
            ),
            kind = { DeviceSkills.kindForBindingKey("metalio:abc") },
            deviceSkills = { emptyList() },
        )
        val text = decorated("bot", "s", BotMCPPrincipalKind.entries.first())
        assertTrue(text.contains("【Metalio 墨水屏"))
        assertTrue(text.contains("## 墨水屏应用美学与显示效果（eink-app-design v1.1.0，来源：内置）"))
        assertTrue(DeviceSkill.scalars(text) <= DeviceSkills.PERSONA_BUDGET)
    }

    @Test
    fun newerDeviceSkillReplacesBuiltin() {
        val newer = DeviceSkill(
            id = "eink-app-design", version = "1.2.0", title = "设备版美学",
            targets = listOf(kind), body = "设备给的新规则", source = DeviceSkill.Source.DEVICE,
        )
        val decorated = DeviceSkills.decorate(
            persona = { _, _, _ -> "base" }, kind = { kind }, deviceSkills = { listOf(newer) },
        )
        val text = decorated("bot", "s", BotMCPPrincipalKind.entries.first())
        assertTrue(text.contains("## 设备版美学（eink-app-design v1.2.0，来源：设备）\n设备给的新规则"))
        assertFalse(text.contains("来源：内置"))
    }

    @Test
    fun botWithoutKindIsUnchanged() {
        val decorated = DeviceSkills.decorate(persona = { _, _, _ -> "base" }, kind = { null }, deviceSkills = { emptyList() })
        assertEquals("base", decorated("bot", "s", BotMCPPrincipalKind.entries.first()))
        assertEquals(null, DeviceSkills.kindForBindingKey("xiaozhi:1"))
    }

    @Test
    fun cacheIsPerNormalizedDevice() {
        val cache = DeviceSkillCache()
        cache.store(BuiltinDeviceSkills.all, " ABC ")
        assertEquals(1, cache.skills("abc").size)
        cache.remove("Abc")
        assertEquals(emptyList<DeviceSkill>(), cache.skills("abc"))
    }
}
