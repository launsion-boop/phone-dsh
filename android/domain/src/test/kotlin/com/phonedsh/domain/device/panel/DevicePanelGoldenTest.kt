// SPDX-License-Identifier: MIT
package com.phonedsh.domain.device.panel

import com.phonedsh.domain.connector.ble.BleLinkCodec
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runtime conformance for `spec/device/v1/device-panel.md` §2 & §4.2
 * and GAP-16 hello capability guard on [BleLinkCodec].
 *
 * Reads the real repository golden files (`device-panel-mapping.jsonl` and
 * `device-panel-descriptor-cases.jsonl`) directly via `pdsh.repo.root`.
 */
class DevicePanelGoldenTest {
    private val repoRoot: Path = Path.of(requireNotNull(System.getProperty("pdsh.repo.root")) {
        "pdsh.repo.root system property must be set"
    })
    private val goldenDir: Path = repoRoot.resolve("spec/device/v1/golden")

    private fun readJsonl(fileName: String): List<DevicePanelJsonValue.Obj> {
        val lines = Files.readAllLines(goldenDir.resolve(fileName), StandardCharsets.UTF_8)
            .filter { it.isNotBlank() }
        return lines.map { line ->
            val parsed = DevicePanelJson.parse(line)
            assertTrue("$fileName row must parse as JSON object: $line", parsed is DevicePanelJsonValue.Obj)
            parsed as DevicePanelJsonValue.Obj
        }
    }

    private sealed interface VectorEditor {
        data class Toggle(val arg: String, val required: Boolean) : VectorEditor
        data class Slider(
            val arg: String,
            val required: Boolean,
            val integer: Boolean,
            val min: Double,
            val max: Double,
        ) : VectorEditor
        data class Picker(val arg: String, val required: Boolean, val options: List<String>) : VectorEditor
    }

    private fun toVectorEditor(value: DevicePanelJsonValue): VectorEditor? {
        val obj = (value as? DevicePanelJsonValue.Obj)?.members ?: return null
        val keys = obj.keys - "title"
        val arg = (obj["arg"] as? DevicePanelJsonValue.Str)?.value ?: return null
        val kind = (obj["kind"] as? DevicePanelJsonValue.Str)?.value ?: return null
        val required = (obj["required"] as? DevicePanelJsonValue.Bool)?.value ?: return null
        return when (kind) {
            "toggle" -> if (keys == setOf("arg", "kind", "required")) VectorEditor.Toggle(arg, required) else null
            "slider" -> {
                if (keys != setOf("arg", "kind", "required", "integer", "min", "max")) return null
                val integer = (obj["integer"] as? DevicePanelJsonValue.Bool)?.value ?: return null
                val min = (obj["min"] as? DevicePanelJsonValue.Number)?.value ?: return null
                val max = (obj["max"] as? DevicePanelJsonValue.Number)?.value ?: return null
                VectorEditor.Slider(arg, required, integer, min, max)
            }
            "picker" -> {
                if (keys != setOf("arg", "kind", "required", "options")) return null
                val opts = (obj["options"] as? DevicePanelJsonValue.Arr)?.items?.map {
                    (it as? DevicePanelJsonValue.Str)?.value ?: return null
                } ?: return null
                VectorEditor.Picker(arg, required, opts)
            }
            else -> null
        }
    }

    private fun toVectorEditor(editor: DevicePanelEditor): VectorEditor = when (editor) {
        is DevicePanelEditor.Toggle -> VectorEditor.Toggle(editor.arg, editor.required)
        is DevicePanelEditor.Slider -> VectorEditor.Slider(editor.arg, editor.required, editor.integer, editor.min, editor.max)
        is DevicePanelEditor.Picker -> VectorEditor.Picker(editor.arg, editor.required, editor.options)
    }

    private fun mappingMismatch(row: DevicePanelJsonValue.Obj): String? {
        val name = (row["name"] as? DevicePanelJsonValue.Str)?.value ?: return "missing name"
        val inputSchema = row["input_schema"] ?: return "$name: missing input_schema"
        val expectedRender = (row["render"] as? DevicePanelJsonValue.Str)?.value ?: return "$name: missing render"
        val expectedEditors = (row["editors"] as? DevicePanelJsonValue.Arr)?.items ?: return "$name: missing editors"
        val actual = classifyDevicePanelTool(inputSchema)
        return when {
            expectedRender == "agent_only" && actual is DevicePanelRender.AgentOnly ->
                if (expectedEditors.isEmpty()) null else "$name: agent_only vector carries editors"
            expectedRender == "editors" && actual is DevicePanelRender.Editors -> {
                val expectedList = expectedEditors.map { toVectorEditor(it) ?: return "$name: malformed editor $it" }
                val actualList = actual.editors.map(::toVectorEditor)
                if (actualList != expectedList) return "$name: editors $actualList != expected $expectedList"
                val expectedTitles = LinkedHashMap<String, String>()
                for (item in expectedEditors) {
                    val m = (item as? DevicePanelJsonValue.Obj)?.members ?: continue
                    val arg = (m["arg"] as? DevicePanelJsonValue.Str)?.value ?: continue
                    val title = (m["title"] as? DevicePanelJsonValue.Str)?.value ?: continue
                    expectedTitles[arg] = title
                }
                val actualTitles = devicePanelEditorTitles(inputSchema)
                if (actualTitles != expectedTitles) return "$name: titles $actualTitles != expected $expectedTitles"
                null
            }
            else -> "$name: render $actual != expected $expectedRender"
        }
    }

    private fun descriptorMismatch(row: DevicePanelJsonValue.Obj): String? {
        val name = (row["name"] as? DevicePanelJsonValue.Str)?.value ?: return "missing name"
        val descriptorText = (row["descriptor"] as? DevicePanelJsonValue.Str)?.value ?: return "$name: missing descriptor"
        val expectedWire = (row["result"] as? DevicePanelJsonValue.Str)?.value ?: return "$name: missing result"
        val deviceId = (row["device_id"] as? DevicePanelJsonValue.Str)?.value ?: return "$name: missing device_id"
        val tools = (row["tools"] as? DevicePanelJsonValue.Arr)?.items ?: return "$name: missing tools"
        val expectedResult = DevicePanelDescriptorResult.entries.firstOrNull { it.wire == expectedWire }
            ?: return "$name: unknown expected result $expectedWire"

        val eval = evaluateDevicePanelDescriptor(
            bytes = descriptorText.toByteArray(StandardCharsets.UTF_8),
            linkDeviceId = deviceId,
            tools = tools,
        )
        if (eval.result != expectedResult) {
            return "$name: result ${eval.result.wire} != expected $expectedWire"
        }
        if ((eval.result == DevicePanelDescriptorResult.OK) != (eval.descriptor != null)) {
            return "$name: descriptor presence does not match result ${eval.result.wire}"
        }
        val descriptor = eval.descriptor ?: return null
        val doc = DevicePanelJson.parse(descriptorText) as? DevicePanelJsonValue.Obj
            ?: return "$name: ok descriptor did not parse"
        val expectedTitle = (doc["title"] as? DevicePanelJsonValue.Str)?.value
        if (descriptor.title != expectedTitle) return "$name: title ${descriptor.title} != $expectedTitle"
        val expectedControls = (doc["controls"] as? DevicePanelJsonValue.Arr)?.items
            ?: return "$name: ok descriptor missing controls"
        if (descriptor.controls.size != expectedControls.size) {
            return "$name: controls count ${descriptor.controls.size} != ${expectedControls.size}"
        }
        for (i in descriptor.controls.indices) {
            val actualControl = descriptor.controls[i]
            val expObj = expectedControls[i] as? DevicePanelJsonValue.Obj ?: return "$name: control $i malformed"
            val expTool = (expObj["tool"] as? DevicePanelJsonValue.Str)?.value
            val expLabel = (expObj["label"] as? DevicePanelJsonValue.Str)?.value
            val expGroup = (expObj["group"] as? DevicePanelJsonValue.Str)?.value
            val expPreset = expObj["preset"] as? DevicePanelJsonValue.Obj
            if (actualControl.tool != expTool || actualControl.label != expLabel) {
                return "$name: control $i tool/label mismatch"
            }
            if (actualControl.group != expGroup) return "$name: control $i group mismatch"
            if (actualControl.preset != expPreset) return "$name: control $i preset mismatch"
        }
        return null
    }

    @Test
    fun everyMappingVectorMatchesRealClassifier() {
        val vectors = readJsonl("device-panel-mapping.jsonl")
        assertEquals("device-panel-mapping.jsonl must hold 44 vectors", 44, vectors.size)
        for (row in vectors) {
            val name = (row["name"] as? DevicePanelJsonValue.Str)?.value ?: "<unnamed>"
            assertNull(name, mappingMismatch(row))
        }
        val renders = vectors.mapNotNull { (it["render"] as? DevicePanelJsonValue.Str)?.value }.toSet()
        assertEquals(setOf("editors", "agent_only"), renders)
        val kinds = vectors.flatMap { row ->
            ((row["editors"] as? DevicePanelJsonValue.Arr)?.items.orEmpty())
                .mapNotNull { ((it as? DevicePanelJsonValue.Obj)?.get("kind") as? DevicePanelJsonValue.Str)?.value }
        }.toSet()
        assertEquals(setOf("toggle", "slider", "picker"), kinds)
        assertTrue(
            "empty-properties tool must be covered",
            vectors.any { row ->
                (row["render"] as? DevicePanelJsonValue.Str)?.value == "editors" &&
                    ((row["editors"] as? DevicePanelJsonValue.Arr)?.items?.isEmpty() == true)
            },
        )
    }

    @Test
    fun everyDescriptorVectorMatchesRealEvaluator() {
        val vectors = readJsonl("device-panel-descriptor-cases.jsonl")
        assertEquals("device-panel-descriptor-cases.jsonl must hold 62 vectors", 62, vectors.size)
        for (row in vectors) {
            val name = (row["name"] as? DevicePanelJsonValue.Str)?.value ?: "<unnamed>"
            assertNull(name, descriptorMismatch(row))
        }
        val results = vectors.mapNotNull { (it["result"] as? DevicePanelJsonValue.Str)?.value }.toSet()
        assertEquals(DevicePanelDescriptorResult.entries.map { it.wire }.toSet(), results)
    }

    @Test
    fun flippedExpectationsAreCaught() {
        val mapping = readJsonl("device-panel-mapping.jsonl")
        val descriptors = readJsonl("device-panel-descriptor-cases.jsonl")

        val editorsRow = mapping.first { (it["name"] as? DevicePanelJsonValue.Str)?.value == "light_set" }
        val flippedEditors = DevicePanelJsonValue.Obj(editorsRow.members + ("render" to DevicePanelJsonValue.Str("agent_only")))
        assertNotNull(mappingMismatch(flippedEditors))

        val okRow = descriptors.first { (it["result"] as? DevicePanelJsonValue.Str)?.value == "ok" }
        val flippedOk = DevicePanelJsonValue.Obj(okRow.members + ("result" to DevicePanelJsonValue.Str("schema")))
        assertNotNull(descriptorMismatch(flippedOk))
        val flippedDevice = DevicePanelJsonValue.Obj(okRow.members + ("device_id" to DevicePanelJsonValue.Str("other-device")))
        assertNotNull(descriptorMismatch(flippedDevice))
    }

    private val noopTool: DevicePanelJsonValue.Obj = DevicePanelJson.parse(
        """{"name":"noop","inputSchema":{"type":"object","additionalProperties":false,"properties":{}}}""",
    ) as DevicePanelJsonValue.Obj

    private fun testDescriptor(versionToken: String = "1"): ByteArray =
        """{"v":$versionToken,"device_id":"test-device","controls":[{"tool":"noop","label":"x"}]}"""
            .toByteArray(StandardCharsets.UTF_8)

    @Test
    fun rejectsBomInvalidUtf8AndUtf16AsInvalidJson() {
        val valid = testDescriptor()
        assertEquals(
            DevicePanelDescriptorResult.OK,
            evaluateDevicePanelDescriptor(valid, "test-device", listOf(noopTool)).result,
        )
        val invalidUtf8 = valid + byteArrayOf(0xFF.toByte())
        assertEquals(
            DevicePanelDescriptorResult.INVALID_JSON,
            evaluateDevicePanelDescriptor(invalidUtf8, "test-device", listOf(noopTool)).result,
        )
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + valid
        assertEquals(
            DevicePanelDescriptorResult.INVALID_JSON,
            evaluateDevicePanelDescriptor(withBom, "test-device", listOf(noopTool)).result,
        )
        val utf16 = String(valid, StandardCharsets.UTF_8).toByteArray(StandardCharsets.UTF_16)
        assertEquals(
            DevicePanelDescriptorResult.INVALID_JSON,
            evaluateDevicePanelDescriptor(utf16, "test-device", listOf(noopTool)).result,
        )
    }

    @Test
    fun rejectsDepthAbove16AndDuplicateKeysAtNestedDepth() {
        // Depth 16 accepted by strict parser; depth 17 rejected as InvalidJson even with duplicate keys.
        val depth16 = "[".repeat(16) + "]".repeat(16)
        val depth17 = "[".repeat(17) + "]".repeat(17)
        assertTrue(DevicePanelJson.parseStrict(depth16.toByteArray()) is DevicePanelJsonParseResult.Ok)
        assertEquals(DevicePanelJsonParseResult.InvalidJson, DevicePanelJson.parseStrict(depth17.toByteArray()))

        val depth17WithDup = """{"a":1,"a":""" + "[".repeat(16) + "]".repeat(16) + "}"
        assertEquals(
            DevicePanelDescriptorResult.INVALID_JSON,
            evaluateDevicePanelDescriptor(depth17WithDup.toByteArray(), "test-device", listOf(noopTool)).result,
        )

        val httpTool = DevicePanelJson.parse(
            """{"name":"http","inputSchema":{"type":"object","additionalProperties":false,"properties":{"headers":{"type":"object"}}}}""",
        )!!
        val nestedDup = """{"v":1,"device_id":"test-device","controls":[{"tool":"http","label":"x","preset":{"headers":{"a":1,"a":2}}}]}"""
        assertEquals(
            DevicePanelDescriptorResult.DUPLICATE_KEY,
            evaluateDevicePanelDescriptor(nestedDup.toByteArray(), "test-device", listOf(httpTool)).result,
        )
    }

    @Test
    fun versionMustBeExactIntegerTokenOneAndCodePointSortingWorks() {
        for (bad in listOf("1.0", "1e0", "10e-1", "\"1\"", "2", "true")) {
            assertEquals(
                "version=$bad",
                DevicePanelDescriptorResult.UNSUPPORTED_VERSION,
                evaluateDevicePanelDescriptor(testDescriptor(bad), "test-device", listOf(noopTool)).result,
            )
        }
        val schema = DevicePanelJson.parse(
            """{"type":"object","additionalProperties":false,"properties":{"b":{"type":"boolean"},"a\u0301":{"type":"boolean"}}}""",
        )!!
        assertEquals(
            DevicePanelRender.Editors(
                listOf(
                    DevicePanelEditor.Toggle("a\u0301", required = false),
                    DevicePanelEditor.Toggle("b", required = false),
                ),
            ),
            classifyDevicePanelTool(schema),
        )
    }

    @Test
    fun gap16HelloNeverSetsPlaintextTaskCapabilityBit11() {
        val hello = BleLinkCodec.hello()
        assertEquals(6, hello.size)
        val appCaps = (hello[2].toInt() and 0xFF) or
            ((hello[3].toInt() and 0xFF) shl 8) or
            ((hello[4].toInt() and 0xFF) shl 16) or
            ((hello[5].toInt() and 0xFF) shl 24)
        assertTrue("APP_TOOLS bit 10 must be set", (appCaps and (1 shl 10)) != 0)
        assertEquals("GAP-16: PDSH_TASKS bit 11 MUST remain 0", 0, appCaps and (1 shl 11))
    }
}
