// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Validated `device.meta` payload (`pdsh-device-meta/1`) per `spec/device/v1/open-device.md` §4.2–§4.3.
 *
 * Unknown root keys, non-UUID `device_id`, unknown `chip`/`caps`, duplicate `caps`, invalid
 * `fw_version`, or control characters in `title` are rejected. Invalid `logo` objects degrade
 * cleanly to `null` without failing metadata parsing (spec §4.3).
 */
data class OpenDeviceMeta(
    val version: Int = 1,
    val deviceId: String,
    val title: String,
    val chip: String,
    val fwVersion: String,
    val caps: List<String>,
    val logo: OpenDeviceLogo? = null,
) {
    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val MAX_LAN_META_BYTES: Int = 32 * 1024
        const val MAX_BLE_META_BYTES: Int = 4096
        const val MAX_VECTOR_LOGO_BYTES: Int = 2048
        const val MIN_VIEWBOX: Int = 16
        const val MAX_VIEWBOX: Int = 1024
        const val MAX_VECTOR_PATHS: Int = 16
        const val MAX_PATH_COMMANDS: Int = 128

        val ALLOWED_CHIPS: Set<String> = setOf(
            "esp32",
            "esp32s2",
            "esp32s3",
            "esp32s31",
            "esp32c3",
            "esp32c6",
            "esp32h2",
            "esp32p4",
            "rp2040",
            "nrf52",
            "stm32",
            "generic",
        )

        val ALLOWED_CAPS: Set<String> = setOf(
            "mcp",
            "ble_link",
            "ota",
            "audio_in",
            "device_app",
            "metalio_elf_app",
        )

        val ALLOWED_PRESET_LOGOS: Set<String> = setOf(
            "espressif",
            "robot",
            "sensor",
            "light",
            "display",
            "audio",
            "switch",
            "board",
            "generic",
        )

        private val ROOT_KEYS: Set<String> = setOf(
            "v",
            "device_id",
            "title",
            "chip",
            "fw_version",
            "caps",
            "logo",
        )

        private val VECTOR_LOGO_KEYS: Set<String> = setOf("type", "viewbox", "bg", "paths")
        private val VECTOR_PATH_KEYS: Set<String> = setOf("d", "fill", "stroke", "stroke_width")
        private val PRESET_LOGO_KEYS: Set<String> = setOf("type", "name")

        private val LOWERCASE_UUID_REGEX = Regex(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
        )
        private val FW_VERSION_REGEX = Regex("^[0-9A-Za-z._+-]{1,32}$")
        private val HEX_RGB_REGEX = Regex("^#[0-9A-Fa-f]{6}$")
        private val HEX_RGB_OR_RGBA_REGEX = Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")

        private const val ALLOWED_PATH_COMMANDS: String = "MmLlHhVvCcSsQqTtZz"

        /** Parses and strictly validates a raw UTF-8 JSON string against `pdsh-device-meta/1`. */
        fun parseJson(raw: String, maxBytes: Int = MAX_LAN_META_BYTES): OpenDeviceMeta? {
            if (raw.toByteArray(Charsets.UTF_8).size > maxBytes) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            return parse(obj, maxBytes = maxBytes)
        }

        /** Strictly validates a [JSONObject] against `pdsh-device-meta/1`. */
        fun parse(obj: JSONObject, maxBytes: Int = MAX_LAN_META_BYTES): OpenDeviceMeta? {
            if (obj.toString().toByteArray(Charsets.UTF_8).size > maxBytes) return null

            // Closed object: reject any unknown root key.
            val keys = obj.keys()
            while (keys.hasNext()) {
                if (keys.next() !in ROOT_KEYS) return null
            }

            // v: exact integer 1 (reject strings, booleans, floats).
            if (extractExactInt(obj, "v") != SCHEMA_VERSION) return null

            // device_id: lowercase UUID (8-4-4-4-12).
            val deviceId = extractString(obj, "device_id") ?: return null
            if (!LOWERCASE_UUID_REGEX.matches(deviceId)) return null

            // title: UTF-8 string, 1..40 Unicode code points, no control chars, non-blank.
            val title = extractString(obj, "title") ?: return null
            if (!isValidTitle(title)) return null

            // chip: fixed enum.
            val chip = extractString(obj, "chip") ?: return null
            if (chip !in ALLOWED_CHIPS) return null

            // fw_version: ASCII ^[0-9A-Za-z._+-]{1,32}$.
            val fwVersion = extractString(obj, "fw_version") ?: return null
            if (!FW_VERSION_REGEX.matches(fwVersion)) return null

            // caps: required deduplicated array of allowed capability tokens.
            val capsArr = obj.opt("caps") as? JSONArray ?: return null
            val caps = ArrayList<String>(capsArr.length())
            val seen = HashSet<String>(capsArr.length())
            for (i in 0 until capsArr.length()) {
                val cap = capsArr.opt(i) as? String ?: return null
                if (cap !in ALLOWED_CAPS) return null
                if (!seen.add(cap)) return null
                caps.add(cap)
            }

            // logo: optional; invalid logo degrades gracefully to null (spec §4.2–§4.3).
            val logo = if (!obj.has("logo") || obj.isNull("logo")) {
                null
            } else {
                (obj.opt("logo") as? JSONObject)?.let(::parseLogo)
            }

            return OpenDeviceMeta(
                version = SCHEMA_VERSION,
                deviceId = deviceId,
                title = title,
                chip = chip,
                fwVersion = fwVersion,
                caps = caps,
                logo = logo,
            )
        }

        /** Validates a `logo` object (`vector` or `preset`) per `spec/device/v1/open-device.md` §4.3. */
        fun parseLogo(obj: JSONObject): OpenDeviceLogo? {
            val type = extractString(obj, "type") ?: return null
            return when (type) {
                "vector" -> parseVectorLogo(obj)
                "preset" -> parsePresetLogo(obj)
                else -> null
            }
        }

        private fun parseVectorLogo(obj: JSONObject): OpenDeviceLogo.Vector? {
            if (obj.toString().toByteArray(Charsets.UTF_8).size > MAX_VECTOR_LOGO_BYTES) return null

            val keys = obj.keys()
            while (keys.hasNext()) {
                if (keys.next() !in VECTOR_LOGO_KEYS) return null
            }

            val viewbox = extractExactInt(obj, "viewbox") ?: return null
            if (viewbox !in MIN_VIEWBOX..MAX_VIEWBOX) return null

            val bg = if (!obj.has("bg") || obj.isNull("bg")) {
                null
            } else {
                val rawBg = extractString(obj, "bg") ?: return null
                if (!HEX_RGB_REGEX.matches(rawBg)) return null
                rawBg
            }

            val pathsArr = obj.opt("paths") as? JSONArray ?: return null
            if (pathsArr.length() !in 1..MAX_VECTOR_PATHS) return null

            val paths = ArrayList<OpenDeviceLogoPath>(pathsArr.length())
            for (i in 0 until pathsArr.length()) {
                val pathObj = pathsArr.opt(i) as? JSONObject ?: return null
                val parsedPath = parseVectorPath(pathObj, viewbox) ?: return null
                paths.add(parsedPath)
            }

            return OpenDeviceLogo.Vector(
                viewbox = viewbox,
                bg = bg,
                paths = paths,
            )
        }

        private fun parseVectorPath(obj: JSONObject, viewbox: Int): OpenDeviceLogoPath? {
            val keys = obj.keys()
            while (keys.hasNext()) {
                if (keys.next() !in VECTOR_PATH_KEYS) return null
            }

            val d = extractString(obj, "d") ?: return null
            if (!isValidVectorPathData(d, viewbox)) return null

            val fill = if (!obj.has("fill") || obj.isNull("fill")) {
                null
            } else {
                val rawFill = extractString(obj, "fill") ?: return null
                if (!HEX_RGB_OR_RGBA_REGEX.matches(rawFill)) return null
                rawFill
            }

            val stroke = if (!obj.has("stroke") || obj.isNull("stroke")) {
                null
            } else {
                val rawStroke = extractString(obj, "stroke") ?: return null
                if (!HEX_RGB_OR_RGBA_REGEX.matches(rawStroke)) return null
                rawStroke
            }

            if (fill == null && stroke == null) return null

            val explicitStrokeWidth = if (!obj.has("stroke_width") || obj.isNull("stroke_width")) {
                null
            } else {
                val rawWidth = obj.opt("stroke_width")
                if (rawWidth !is Number) return null
                val width = rawWidth.toDouble()
                if (!width.isFinite() || width <= 0.0 || width > viewbox / 2.0) return null
                width
            }

            val effectiveStrokeWidth = explicitStrokeWidth ?: if (stroke != null) 1.0 else null
            return OpenDeviceLogoPath(
                d = d,
                fill = fill,
                stroke = stroke,
                strokeWidth = effectiveStrokeWidth,
            )
        }

        private fun parsePresetLogo(obj: JSONObject): OpenDeviceLogo.Preset? {
            val keys = obj.keys()
            while (keys.hasNext()) {
                if (keys.next() !in PRESET_LOGO_KEYS) return null
            }
            val name = extractString(obj, "name") ?: return null
            if (name !in ALLOWED_PRESET_LOGOS) return null
            return OpenDeviceLogo.Preset(name = name)
        }

        /**
         * Validates restricted SVG path `d` syntax (`open-device.md` §4.3):
         * - Allowed commands: `M m L l H h V v C c S s Q q T t Z z` (NO `A`/`a` arcs).
         * - Allowed characters: command letters, digits, `+`, `-`, `.`, `e`/`E`, `,`, `' '`.
         * - 1..128 commands per path; every numeric coordinate must be finite with `|v| <= viewbox * 4`.
         */
        internal fun isValidVectorPathData(d: String, viewbox: Int): Boolean {
            if (d.isEmpty()) return false
            val maxCoord = viewbox * 4.0
            var commandCount = 0
            var i = 0
            val n = d.length

            // Skip leading spaces; path must start with a valid command letter.
            while (i < n && d[i] == ' ') i++
            if (i >= n || d[i] !in ALLOWED_PATH_COMMANDS) return false

            while (i < n) {
                val ch = d[i]
                when {
                    ch == ' ' || ch == ',' -> i++
                    ch in ALLOWED_PATH_COMMANDS -> {
                        commandCount++
                        if (commandCount > MAX_PATH_COMMANDS) return false
                        i++
                    }
                    ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.' -> {
                        val start = i
                        if (d[i] == '+' || d[i] == '-') i++
                        var hasDigits = false
                        while (i < n && d[i] in '0'..'9') {
                            hasDigits = true
                            i++
                        }
                        if (i < n && d[i] == '.') {
                            i++
                            while (i < n && d[i] in '0'..'9') {
                                hasDigits = true
                                i++
                            }
                        }
                        if (!hasDigits) return false
                        if (i < n && (d[i] == 'e' || d[i] == 'E')) {
                            i++
                            if (i < n && (d[i] == '+' || d[i] == '-')) i++
                            var hasExpDigits = false
                            while (i < n && d[i] in '0'..'9') {
                                hasExpDigits = true
                                i++
                            }
                            if (!hasExpDigits) return false
                        }
                        val token = d.substring(start, i)
                        val parsed = token.toDoubleOrNull() ?: return false
                        if (!parsed.isFinite() || abs(parsed) > maxCoord) return false
                    }
                    else -> return false
                }
            }
            return commandCount in 1..MAX_PATH_COMMANDS
        }

        private fun isValidTitle(title: String): Boolean {
            if (title.isBlank()) return false
            val codePoints = title.codePointCount(0, title.length)
            if (codePoints !in 1..40) return false
            var idx = 0
            while (idx < title.length) {
                val cp = title.codePointAt(idx)
                if (Character.isISOControl(cp)) return false
                idx += Character.charCount(cp)
            }
            return true
        }

        private fun extractString(obj: JSONObject, key: String): String? =
            obj.opt(key) as? String

        private fun extractExactInt(obj: JSONObject, key: String): Int? {
            val raw = obj.opt(key)
            return when (raw) {
                is Int -> raw
                is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
                else -> null
            }
        }
    }
}

/** Restricted custom hardware logo (`spec/device/v1/open-device.md` §4.3). */
sealed interface OpenDeviceLogo {
    data class Vector(
        val viewbox: Int,
        val bg: String? = null,
        val paths: List<OpenDeviceLogoPath>,
    ) : OpenDeviceLogo

    data class Preset(
        val name: String,
    ) : OpenDeviceLogo
}

/** Single drawing path inside [OpenDeviceLogo.Vector]. */
data class OpenDeviceLogoPath(
    val d: String,
    val fill: String? = null,
    val stroke: String? = null,
    val strokeWidth: Double? = null,
)
