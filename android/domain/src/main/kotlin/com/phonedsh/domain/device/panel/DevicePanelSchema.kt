// SPDX-License-Identifier: MIT
package com.phonedsh.domain.device.panel

import kotlin.math.abs
import kotlin.math.floor

/**
 * `device-panel.md` §2: deterministic mapping from one advertised tool's
 * `inputSchema` to panel editors. Pure function: no Link access, no UI state,
 * no file I/O.
 */
public sealed interface DevicePanelEditor {
    public val arg: String
    public val required: Boolean

    public data class Toggle(
        override val arg: String,
        override val required: Boolean,
    ) : DevicePanelEditor

    public data class Slider(
        override val arg: String,
        override val required: Boolean,
        public val integer: Boolean,
        public val min: Double,
        public val max: Double,
    ) : DevicePanelEditor

    public data class Picker(
        override val arg: String,
        override val required: Boolean,
        public val options: List<String>,
    ) : DevicePanelEditor
}

public sealed interface DevicePanelRender {
    public data class Editors(public val editors: List<DevicePanelEditor>) : DevicePanelRender

    public data object AgentOnly : DevicePanelRender
}

internal data class DevicePanelRootForm(
    val properties: Map<String, DevicePanelJsonValue>,
    val required: Set<String>,
)

internal const val DEVICE_PANEL_MAX_PROPERTIES: Int = 16
internal const val DEVICE_PANEL_MAX_OPTIONS: Int = 32
internal const val DEVICE_PANEL_MAX_OPTION_SCALARS: Int = 64
internal const val DEVICE_PANEL_MAX_TITLE_SCALARS: Int = 20

/** 2^53 - 1: largest integer an IEEE-754 Double represents exactly. */
internal const val DEVICE_PANEL_MAX_SAFE_INTEGER: Double = 9_007_199_254_740_991.0

/**
 * `device-panel.md` §2: classify one advertised tool's `inputSchema`.
 *
 * A tool whose required argument has no supported editor is `AgentOnly`; an
 * unsupported optional argument gets no editor and the tool still renders.
 * Required editors come first, then optional ones; each group is ordered by
 * the argument name's Unicode code points.
 */
public fun classifyDevicePanelTool(inputSchema: DevicePanelJsonValue): DevicePanelRender {
    val form = devicePanelRootForm(inputSchema) ?: return DevicePanelRender.AgentOnly
    val ordered = form.properties.keys.sortedWith { lhs, rhs ->
        val lhsReq = lhs in form.required
        val rhsReq = rhs in form.required
        if (lhsReq != rhsReq) {
            if (lhsReq) -1 else 1
        } else {
            devicePanelScalarCompare(lhs, rhs)
        }
    }
    val editors = ArrayList<DevicePanelEditor>()
    for (arg in ordered) {
        val property = form.properties[arg] ?: continue
        val required = arg in form.required
        val editor = devicePanelEditor(arg = arg, property = property, required = required)
        if (editor != null) {
            editors.add(editor)
        } else if (required) {
            return DevicePanelRender.AgentOnly
        }
    }
    return DevicePanelRender.Editors(editors)
}

/**
 * `device-panel.md` §2: the display name of every argument that has an editor
 * and a valid `title`. The request still uses the argument name.
 */
public fun devicePanelEditorTitles(inputSchema: DevicePanelJsonValue): Map<String, String> {
    val form = devicePanelRootForm(inputSchema) ?: return emptyMap()
    val titles = LinkedHashMap<String, String>()
    for ((arg, property) in form.properties) {
        if (devicePanelEditor(arg = arg, property = property, required = arg in form.required) == null) continue
        val shape = property as? DevicePanelJsonValue.Obj ?: continue
        val title = (shape["title"] as? DevicePanelJsonValue.Str)?.value ?: continue
        titles[arg] = title
    }
    return titles
}

internal fun devicePanelRootForm(inputSchema: DevicePanelJsonValue): DevicePanelRootForm? {
    val root = (inputSchema as? DevicePanelJsonValue.Obj)?.members ?: return null
    if (!ROOT_KEYS.containsAll(root.keys)) return null
    if ((root["type"] as? DevicePanelJsonValue.Str)?.value != "object") return null
    if ((root["additionalProperties"] as? DevicePanelJsonValue.Bool)?.value != false) return null
    val properties = (root["properties"] as? DevicePanelJsonValue.Obj)?.members ?: return null
    if (properties.size > DEVICE_PANEL_MAX_PROPERTIES) return null

    val required = LinkedHashSet<String>()
    val reqValue = root["required"]
    if (reqValue != null) {
        val names = (reqValue as? DevicePanelJsonValue.Arr)?.items ?: return null
        for (item in names) {
            val text = (item as? DevicePanelJsonValue.Str)?.value ?: return null
            if (!properties.containsKey(text)) return null
            if (!required.add(text)) return null
        }
    }
    return DevicePanelRootForm(properties = properties, required = required)
}

internal fun devicePanelTitleIsValid(value: DevicePanelJsonValue): Boolean {
    val title = (value as? DevicePanelJsonValue.Str)?.value ?: return false
    return devicePanelTextScalarsValid(title, DEVICE_PANEL_MAX_TITLE_SCALARS)
}

private fun devicePanelEditor(
    arg: String,
    property: DevicePanelJsonValue,
    required: Boolean,
): DevicePanelEditor? {
    val shape = (property as? DevicePanelJsonValue.Obj)?.members ?: return null
    val kind = (shape["type"] as? DevicePanelJsonValue.Str)?.value ?: return null
    val title = shape["title"]
    if (title != null && !devicePanelTitleIsValid(title)) return null
    val members = shape.keys - "title"
    return when (kind) {
        "boolean" -> {
            if (members != BOOLEAN_KEYS) return null
            DevicePanelEditor.Toggle(arg = arg, required = required)
        }
        "integer" -> {
            if (members != NUMERIC_KEYS) return null
            val min = (shape["minimum"] as? DevicePanelJsonValue.Number)?.value ?: return null
            val max = (shape["maximum"] as? DevicePanelJsonValue.Number)?.value ?: return null
            if (!devicePanelIsSafeInteger(min) || !devicePanelIsSafeInteger(max) || min >= max) return null
            DevicePanelEditor.Slider(arg = arg, required = required, integer = true, min = min, max = max)
        }
        "number" -> {
            if (members != NUMERIC_KEYS) return null
            val min = (shape["minimum"] as? DevicePanelJsonValue.Number)?.value ?: return null
            val max = (shape["maximum"] as? DevicePanelJsonValue.Number)?.value ?: return null
            if (!min.isFinite() || !max.isFinite() || min >= max) return null
            DevicePanelEditor.Slider(arg = arg, required = required, integer = false, min = min, max = max)
        }
        "string" -> {
            if (members != STRING_KEYS) return null
            val enumValues = (shape["enum"] as? DevicePanelJsonValue.Arr)?.items ?: return null
            if (enumValues.size !in 1..DEVICE_PANEL_MAX_OPTIONS) return null
            val options = ArrayList<String>(enumValues.size)
            val seen = HashSet<String>(enumValues.size)
            for (enumItem in enumValues) {
                val option = (enumItem as? DevicePanelJsonValue.Str)?.value ?: return null
                val count = option.codePointCount(0, option.length)
                if (count !in 1..DEVICE_PANEL_MAX_OPTION_SCALARS) return null
                if (!seen.add(option)) return null
                options.add(option)
            }
            DevicePanelEditor.Picker(arg = arg, required = required, options = options)
        }
        else -> null
    }
}

internal fun devicePanelIsSafeInteger(value: Double): Boolean =
    value.isFinite() && floor(value) == value && abs(value) <= DEVICE_PANEL_MAX_SAFE_INTEGER

internal fun devicePanelTextScalarsValid(text: String, maxScalars: Int): Boolean {
    if (text.isEmpty()) return false
    var count = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (cp < 0x20 || cp == 0x7F) return false
        count++
        if (count > maxScalars) return false
        i += Character.charCount(cp)
    }
    return count >= 1
}

/** Lexicographic comparison by Unicode code point (not UTF-16 code unit). */
internal fun devicePanelScalarCompare(lhs: String, rhs: String): Int {
    var i = 0
    var j = 0
    while (i < lhs.length && j < rhs.length) {
        val cpL = lhs.codePointAt(i)
        val cpR = rhs.codePointAt(j)
        if (cpL != cpR) return cpL.compareTo(cpR)
        i += Character.charCount(cpL)
        j += Character.charCount(cpR)
    }
    return (lhs.length - i).compareTo(rhs.length - j)
}

internal fun devicePanelScalarEqual(lhs: String, rhs: String): Boolean = lhs == rhs

private val ROOT_KEYS: Set<String> = setOf("type", "properties", "required", "additionalProperties")
private val BOOLEAN_KEYS: Set<String> = setOf("type")
private val NUMERIC_KEYS: Set<String> = setOf("type", "minimum", "maximum")
private val STRING_KEYS: Set<String> = setOf("type", "enum")
