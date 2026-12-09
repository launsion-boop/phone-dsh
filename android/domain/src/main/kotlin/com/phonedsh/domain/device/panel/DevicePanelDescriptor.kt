// SPDX-License-Identifier: MIT
package com.phonedsh.domain.device.panel

/** `device-panel.md` §4.2: the first failure wins, in the order of the table. */
public enum class DevicePanelDescriptorResult(public val wire: String) {
    OK("ok"),
    TOO_LARGE("too_large"),
    INVALID_JSON("invalid_json"),
    DUPLICATE_KEY("duplicate_key"),
    SCHEMA("schema"),
    UNSUPPORTED_VERSION("unsupported_version"),
    DEVICE_MISMATCH("device_mismatch"),
    TOOL_NOT_ADVERTISED("tool_not_advertised"),
    TOOL_NOT_SUPPORTED("tool_not_supported"),
    PRESET_INVALID("preset_invalid"),
}

/**
 * One evaluated control. [preset] is the raw JSON object from the descriptor;
 * it is only present for a button control (`device-panel.md` §4).
 */
public data class DevicePanelControl(
    public val tool: String,
    public val label: String,
    public val group: String? = null,
    public val preset: DevicePanelJsonValue.Obj? = null,
)

/** A descriptor that evaluated to [DevicePanelDescriptorResult.OK]. */
public data class DevicePanelDescriptor(
    public val title: String? = null,
    public val controls: List<DevicePanelControl>,
)

public data class DevicePanelEvaluation(
    public val result: DevicePanelDescriptorResult,
    public val descriptor: DevicePanelDescriptor? = null,
)

private const val DESCRIPTOR_MAX_BYTES: Int = 16_384
private const val DESCRIPTOR_MAX_DEPTH: Int = 16
private const val DESCRIPTOR_MAX_CONTROLS: Int = 32
private const val DESCRIPTOR_MAX_NAME_SCALARS: Int = 64
private const val DESCRIPTOR_MAX_TEXT_SCALARS: Int = 40

private data class ParsedControl(
    val tool: String,
    val label: String,
    val group: String?,
    val preset: Map<String, DevicePanelJsonValue>?,
)

private data class ParsedDescriptor(
    val deviceId: String,
    val title: String?,
    val controls: List<ParsedControl>,
)

/**
 * `device-panel.md` §4.2: evaluate raw descriptor bytes against [linkDeviceId]
 * and the device's current advertised [tools]. A descriptor value is returned
 * only for [DevicePanelDescriptorResult.OK]; authorization is deliberately not
 * part of evaluation (§4.2).
 */
public fun evaluateDevicePanelDescriptor(
    bytes: ByteArray,
    linkDeviceId: String,
    tools: List<DevicePanelJsonValue>,
): DevicePanelEvaluation {
    // 1. UTF-8 byte count limit on raw input.
    if (bytes.size > DESCRIPTOR_MAX_BYTES) {
        return DevicePanelEvaluation(DevicePanelDescriptorResult.TOO_LARGE)
    }

    // 2 & 3. Valid UTF-8 (no BOM), valid JSON, depth <= 16, then duplicate key check.
    val document = when (val parsed = DevicePanelJson.parseStrict(bytes, maxDepth = DESCRIPTOR_MAX_DEPTH)) {
        is DevicePanelJsonParseResult.InvalidJson ->
            return DevicePanelEvaluation(DevicePanelDescriptorResult.INVALID_JSON)
        is DevicePanelJsonParseResult.DuplicateKey ->
            return DevicePanelEvaluation(DevicePanelDescriptorResult.DUPLICATE_KEY)
        is DevicePanelJsonParseResult.Ok -> parsed.value
    }

    // 4. Root must be an object.
    val root = (document as? DevicePanelJsonValue.Obj)?.members
        ?: return DevicePanelEvaluation(DevicePanelDescriptorResult.SCHEMA)

    // 5. `v` (when present) must be the exact JSON integer token `1` (not `1.0`, `1e0`, `"1"`).
    val versionValue = root["v"]
    if (versionValue != null) {
        if (versionValue !is DevicePanelJsonValue.Number || versionValue.raw != "1") {
            return DevicePanelEvaluation(DevicePanelDescriptorResult.UNSUPPORTED_VERSION)
        }
    }

    // 6. Closed descriptor schema (missing `v` fails here as `schema`).
    val parsedDescriptor = parseDescriptor(root)
        ?: return DevicePanelEvaluation(DevicePanelDescriptorResult.SCHEMA)

    // 7. `device_id` compared verbatim, case-sensitively by code points.
    if (!devicePanelScalarEqual(parsedDescriptor.deviceId, linkDeviceId)) {
        return DevicePanelEvaluation(DevicePanelDescriptorResult.DEVICE_MISMATCH)
    }

    // 8. Controls in descriptor array order; first failure wins.
    val advertised = advertisedTools(tools)
    val controls = ArrayList<DevicePanelControl>(parsedDescriptor.controls.size)
    for (control in parsedDescriptor.controls) {
        val inputSchema = advertised[control.tool]
            ?: return DevicePanelEvaluation(DevicePanelDescriptorResult.TOOL_NOT_ADVERTISED)
        val preset = control.preset
        if (preset != null) {
            val form = devicePanelRootForm(inputSchema)
            if (form == null || !form.properties.values.all(::presetPropertySupported)) {
                return DevicePanelEvaluation(DevicePanelDescriptorResult.TOOL_NOT_SUPPORTED)
            }
            if (!presetIsValid(preset, form)) {
                return DevicePanelEvaluation(DevicePanelDescriptorResult.PRESET_INVALID)
            }
            controls.add(
                DevicePanelControl(
                    tool = control.tool,
                    label = control.label,
                    group = control.group,
                    preset = DevicePanelJsonValue.Obj(preset),
                ),
            )
        } else {
            if (classifyDevicePanelTool(inputSchema) !is DevicePanelRender.Editors) {
                return DevicePanelEvaluation(DevicePanelDescriptorResult.TOOL_NOT_SUPPORTED)
            }
            controls.add(
                DevicePanelControl(
                    tool = control.tool,
                    label = control.label,
                    group = control.group,
                    preset = null,
                ),
            )
        }
    }

    // 9. Everything passed.
    return DevicePanelEvaluation(
        result = DevicePanelDescriptorResult.OK,
        descriptor = DevicePanelDescriptor(title = parsedDescriptor.title, controls = controls),
    )
}

private fun parseDescriptor(root: Map<String, DevicePanelJsonValue>): ParsedDescriptor? {
    if (!DESCRIPTOR_ROOT_KEYS.containsAll(root.keys)) return null
    val version = root["v"] as? DevicePanelJsonValue.Number ?: return null
    if (version.raw != "1") return null
    val deviceId = (root["device_id"] as? DevicePanelJsonValue.Str)?.value ?: return null
    if (!devicePanelTextScalarsValid(deviceId, DESCRIPTOR_MAX_NAME_SCALARS)) return null
    val controlValues = (root["controls"] as? DevicePanelJsonValue.Arr)?.items ?: return null
    if (controlValues.size !in 1..DESCRIPTOR_MAX_CONTROLS) return null

    val titleValue = root["title"]
    val title = if (titleValue != null) {
        val text = (titleValue as? DevicePanelJsonValue.Str)?.value ?: return null
        if (!devicePanelTextScalarsValid(text, DESCRIPTOR_MAX_TEXT_SCALARS)) return null
        text
    } else {
        null
    }

    val controls = ArrayList<ParsedControl>(controlValues.size)
    for (controlValue in controlValues) {
        val control = (controlValue as? DevicePanelJsonValue.Obj)?.members ?: return null
        if (!CONTROL_KEYS.containsAll(control.keys)) return null
        val tool = (control["tool"] as? DevicePanelJsonValue.Str)?.value ?: return null
        if (!devicePanelTextScalarsValid(tool, DESCRIPTOR_MAX_NAME_SCALARS)) return null
        val label = (control["label"] as? DevicePanelJsonValue.Str)?.value ?: return null
        if (!devicePanelTextScalarsValid(label, DESCRIPTOR_MAX_TEXT_SCALARS)) return null

        val groupValue = control["group"]
        val group = if (groupValue != null) {
            val text = (groupValue as? DevicePanelJsonValue.Str)?.value ?: return null
            if (!devicePanelTextScalarsValid(text, DESCRIPTOR_MAX_TEXT_SCALARS)) return null
            text
        } else {
            null
        }

        val presetValue = control["preset"]
        val preset = if (presetValue != null) {
            (presetValue as? DevicePanelJsonValue.Obj)?.members ?: return null
        } else {
            null
        }
        controls.add(ParsedControl(tool = tool, label = label, group = group, preset = preset))
    }
    return ParsedDescriptor(deviceId = deviceId, title = title, controls = controls)
}

private fun advertisedTools(tools: List<DevicePanelJsonValue>): Map<String, DevicePanelJsonValue> {
    val map = LinkedHashMap<String, DevicePanelJsonValue>()
    for (tool in tools) {
        val members = (tool as? DevicePanelJsonValue.Obj)?.members ?: continue
        val name = (members["name"] as? DevicePanelJsonValue.Str)?.value ?: continue
        map[name] = members["inputSchema"] ?: DevicePanelJsonValue.Null
    }
    return map
}

private fun presetPropertySupported(property: DevicePanelJsonValue): Boolean {
    val shape = (property as? DevicePanelJsonValue.Obj)?.members ?: return false
    if (!PRESET_PROPERTY_KEYS.containsAll(shape.keys)) return false
    val kind = (shape["type"] as? DevicePanelJsonValue.Str)?.value ?: return false
    if (kind !in PRESET_PROPERTY_TYPES) return false
    val enumValue = shape["enum"]
    if (enumValue != null && enumValue !is DevicePanelJsonValue.Arr) return false
    for (boundName in BOUND_NAMES) {
        val bound = shape[boundName] ?: continue
        if (kind != "integer" && kind != "number") return false
        val num = (bound as? DevicePanelJsonValue.Number)?.value ?: return false
        if (!num.isFinite()) return false
    }
    return true
}

private fun presetIsValid(
    preset: Map<String, DevicePanelJsonValue>,
    form: DevicePanelRootForm,
): Boolean {
    if (!form.properties.keys.containsAll(preset.keys)) return false
    if (!preset.keys.containsAll(form.required)) return false
    for ((name, value) in preset) {
        val property = form.properties[name] ?: return false
        if (!presetValueMatches(value, property)) return false
    }
    return true
}

private fun presetValueMatches(
    value: DevicePanelJsonValue,
    property: DevicePanelJsonValue,
): Boolean {
    val shape = (property as? DevicePanelJsonValue.Obj)?.members ?: return false
    val kind = (shape["type"] as? DevicePanelJsonValue.Str)?.value ?: return false
    when (kind) {
        "boolean" -> if (value !is DevicePanelJsonValue.Bool) return false
        "integer" -> if (value !is DevicePanelJsonValue.Number || !devicePanelIsSafeInteger(value.value)) return false
        "number" -> if (value !is DevicePanelJsonValue.Number || !value.value.isFinite()) return false
        "string" -> if (value !is DevicePanelJsonValue.Str) return false
        "object" -> if (value !is DevicePanelJsonValue.Obj) return false
        else -> return false
    }
    val enumValue = shape["enum"]
    if (enumValue != null) {
        val choices = (enumValue as? DevicePanelJsonValue.Arr)?.items ?: return false
        if (choices.none { jsonTypeStrictEqual(it, value) }) return false
    }
    val minBound = shape["minimum"]
    if (minBound is DevicePanelJsonValue.Number && value is DevicePanelJsonValue.Number && value.value < minBound.value) {
        return false
    }
    val maxBound = shape["maximum"]
    if (maxBound is DevicePanelJsonValue.Number && value is DevicePanelJsonValue.Number && value.value > maxBound.value) {
        return false
    }
    return true
}

private fun jsonTypeStrictEqual(lhs: DevicePanelJsonValue, rhs: DevicePanelJsonValue): Boolean = when {
    lhs is DevicePanelJsonValue.Null && rhs is DevicePanelJsonValue.Null -> true
    lhs is DevicePanelJsonValue.Bool && rhs is DevicePanelJsonValue.Bool -> lhs.value == rhs.value
    lhs is DevicePanelJsonValue.Number && rhs is DevicePanelJsonValue.Number -> lhs.value == rhs.value
    lhs is DevicePanelJsonValue.Str && rhs is DevicePanelJsonValue.Str -> devicePanelScalarEqual(lhs.value, rhs.value)
    lhs is DevicePanelJsonValue.Arr && rhs is DevicePanelJsonValue.Arr ->
        lhs.items.size == rhs.items.size && lhs.items.indices.all { jsonTypeStrictEqual(lhs.items[it], rhs.items[it]) }
    lhs is DevicePanelJsonValue.Obj && rhs is DevicePanelJsonValue.Obj ->
        lhs.members.size == rhs.members.size && lhs.members.all { (k, v) ->
            val other = rhs.members[k]
            other != null && jsonTypeStrictEqual(v, other)
        }
    else -> false
}

private val DESCRIPTOR_ROOT_KEYS: Set<String> = setOf("v", "device_id", "title", "controls")
private val CONTROL_KEYS: Set<String> = setOf("tool", "label", "group", "preset")
private val PRESET_PROPERTY_KEYS: Set<String> = setOf("type", "enum", "minimum", "maximum", "title")
private val PRESET_PROPERTY_TYPES: Set<String> = setOf("boolean", "integer", "number", "string", "object")
private val BOUND_NAMES: List<String> = listOf("minimum", "maximum")
