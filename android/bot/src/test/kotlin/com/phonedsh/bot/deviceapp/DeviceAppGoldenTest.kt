// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.GoldenFixture
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real `:bot` `DeviceAppRules`, `DeviceAppValidator`, `DeviceAppPythonLexer`,
 * and `DeviceAppsPageModel` icon functions with `spec/device/v1/golden/device-app.jsonl`
 * and `spec/device/v1/golden/device-app-icon.json`.
 */
class DeviceAppGoldenTest {
    private fun loadAppVectors(): List<JsonObject> {
        val path = GoldenFixture.repoRoot.resolve("spec/device/v1/golden/device-app.jsonl")
        return Files.readAllLines(path, StandardCharsets.UTF_8)
            .filter { it.isNotBlank() }
            .map { JsonValue.parse(it) as JsonObject }
    }

    @Test
    fun everyDeviceAppGoldenVectorRunsThroughRealCode() {
        val vectors = loadAppVectors()
        assertTrue("expected >= 80 vectors in device-app.jsonl", vectors.size >= 80)
        val counts = HashMap<String, Int>()
        val seenCheckCodes = HashSet<String>()
        for (v in vectors) {
            val id = (v["id"] as JsonString).value
            val kind = (v["kind"] as JsonString).value
            counts[kind] = (counts[kind] ?: 0) + 1
            when (kind) {
                "name" -> assertEquals(id, (v["valid"] as JsonBool).value, DeviceAppRules.isValidName((v["value"] as JsonString).value))
                "path" -> assertEquals(id, (v["valid"] as JsonBool).value, DeviceAppRules.isValidPath((v["value"] as JsonString).value))
                "title" -> assertEquals(id, (v["valid"] as JsonBool).value, DeviceAppRules.isValidTitle((v["value"] as JsonString).value))
                "manifest" -> assertEquals(
                    id,
                    (v["valid"] as JsonBool).value,
                    DeviceAppRules.isValidManifest(
                        appName = (v["app_name"] as JsonString).value,
                        json = (v["json"] as JsonString).value,
                    ),
                )
                "digest" -> {
                    val entries = (v["files"] as JsonArray).values.map { item ->
                        val obj = item as JsonObject
                        DeviceAppFileEntry(
                            path = (obj["path"] as JsonString).value,
                            size = (obj["size"] as JsonNumber).asLongOrNull()!!.toInt(),
                            sha256 = (obj["sha256"] as JsonString).value,
                        )
                    }
                    assertEquals(id, (v["digest"] as JsonString).value, DeviceAppRules.manifestDigest(entries))
                }
                "check" -> {
                    val files = (v["files"] as JsonObject).members.mapValues { (_, content) -> (content as JsonString).value }
                    val perms = (v["perms"] as JsonArray).values.map { (it as JsonString).value }
                    val got = DeviceAppValidator.check(files, perms)
                    if ((v["ok"] as JsonBool).value) {
                        assertNull(id, got)
                    } else {
                        val codeWire = (v["code"] as JsonString).value
                        seenCheckCodes.add(codeWire)
                        val expectedCode = DeviceAppCheckFailure.Code.entries.first { it.wire == codeWire }
                        val expected = DeviceAppCheckFailure(
                            code = expectedCode,
                            path = (v["path"] as JsonString).value,
                            line = (v["line"] as JsonNumber).asLongOrNull()!!.toInt(),
                        )
                        assertEquals(id, expected, got)
                    }
                }
                "put" -> Unit // device-side app.put session rule
                else -> error("$id: unknown vector kind $kind")
            }
        }
        for (required in listOf("name", "path", "title", "manifest", "digest", "check")) {
            assertTrue("missing kind $required", (counts[required] ?: 0) > 0)
        }
        assertEquals(DeviceAppCheckFailure.Code.entries.map { it.wire }.toSet(), seenCheckCodes)
    }

    @Test
    fun deviceAppIconGoldenMatchesPaletteTintAndGlyph() {
        val path = GoldenFixture.repoRoot.resolve("spec/device/v1/golden/device-app-icon.json")
        val doc = JsonValue.parse(Files.readString(path, StandardCharsets.UTF_8)) as JsonObject
        val palette = (doc["palette"] as JsonArray).values
        assertEquals(palette.size, DeviceAppsPageModel.ICON_PALETTE.size)
        for (entry in palette) {
            val obj = entry as JsonObject
            val idx = (obj["index"] as JsonNumber).asLongOrNull()!!.toInt()
            val srgb = (obj["srgb"] as JsonString).value.removePrefix("#").toLong(16)
            assertEquals("palette[$idx]", srgb, DeviceAppsPageModel.ICON_PALETTE[idx])
        }
        val tints = (doc["tint"] as JsonArray).values
        assertTrue(tints.isNotEmpty())
        for (entry in tints) {
            val obj = entry as JsonObject
            val id = (obj["id"] as JsonString).value
            val name = (obj["name"] as JsonString).value
            val expectedIndex = (obj["index"] as JsonNumber).asLongOrNull()!!.toInt()
            assertEquals(id, expectedIndex, DeviceAppsPageModel.iconTint(name, DeviceAppsPageModel.ICON_PALETTE.size))
        }
        val glyphs = (doc["glyph"] as JsonArray).values
        assertTrue(glyphs.isNotEmpty())
        for (entry in glyphs) {
            val obj = entry as JsonObject
            val id = (obj["id"] as JsonString).value
            val title = (obj["title"] as JsonString).value
            val expectedGlyph = (obj["glyph"] as JsonString).value
            assertEquals(id, expectedGlyph, DeviceAppsPageModel.iconGlyph(title))
        }
    }

    @Test
    fun nfkcNormalizationLexerAndSecurityEdges() {
        val tail = "keys.get(1)\n"
        // Fullwidth `ｅxec` and `ｏs` must be caught via NFKC normalization.
        assertEquals(
            DeviceAppCheckFailure(DeviceAppCheckFailure.Code.NAME, "main.py", 2),
            DeviceAppValidator.check(mapOf("main.py" to "import keys\n\uFF45xec('1')\n$tail"), emptyList()),
        )
        assertEquals(
            DeviceAppCheckFailure(DeviceAppCheckFailure.Code.IMPORT, "main.py", 2),
            DeviceAppValidator.check(mapOf("main.py" to "import keys\nimport \uFF4Fs\n$tail"), emptyList()),
        )
        // Backslash continuation cannot hide import os.
        assertEquals(
            DeviceAppCheckFailure(DeviceAppCheckFailure.Code.IMPORT, "main.py", 3),
            DeviceAppValidator.check(mapOf("main.py" to "import keys\nimport time, \\\n    os\n$tail"), emptyList()),
        )
        // Bare except / BaseException / KeyboardInterrupt rejected.
        assertEquals(
            DeviceAppCheckFailure(DeviceAppCheckFailure.Code.EXCEPT, "main.py", 4),
            DeviceAppValidator.check(mapOf("main.py" to "import keys\ntry:\n    pass\nexcept (OSError, BaseException):\n    pass\n$tail"), emptyList()),
        )
        // F-string prefixes all rejected.
        for (prefix in listOf("f", "F", "rf", "fR", "Rf", "FR")) {
            assertEquals(
                DeviceAppCheckFailure(DeviceAppCheckFailure.Code.FSTRING, "main.py", 2),
                DeviceAppValidator.check(mapOf("main.py" to "import keys\nx = $prefix'a'\n$tail"), emptyList()),
            )
        }
        // Manifest rejects float version, duplicate keys, lone surrogates, and trailing garbage.
        assertFalse(DeviceAppRules.isValidManifest("clock", """{"name":"clock","title":"x","version":1.0,"perms":[]}"""))
        assertFalse(DeviceAppRules.isValidManifest("clock", """{"name":"clock","title":"x","version":1,"perms":[],"perms":[]}"""))
        assertFalse(DeviceAppRules.isValidManifest("clock", """{"name":"clock","title":"\ud800","version":1,"perms":[]}"""))
        assertTrue(DeviceAppRules.isValidManifest("clock", """{"name":"clock","title":"\u65f6\u949f","version":12345678901234567890,"perms":["mic","audio","battery"]}"""))
    }
}
