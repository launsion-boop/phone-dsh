// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: UI-Venus action parsing & coordinate mapping.
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString

/** A 2D coordinate point in normalized 0..1000 space (or raw pixel space before normalization). */
public data class PhonePoint(
    public val x: Double,
    public val y: Double,
)

/** One parsed UI-Venus / GUI agent action, aligned with iOS `IPhoneAction`. */
public data class PhoneAction(
    public val name: String,
    public val points: List<PhonePoint> = emptyList(),
    public val text: String = "",
    public val direction: String? = null,
    public val raw: String = "",
)

/** Strict literal proposal aligned with `Sources/PhoneDSHVenus/VenusAction.swift`. */
public data class VenusProposal(
    public val action: String,
    public val tool: String?,
    public val arguments: Map<String, JsonValue>,
    public val message: String,
)

/**
 * Parses UI-Venus replies into [PhoneAction] (lenient agent loop parser aligned with
 * `IPhoneAction.parse`) or [VenusProposal] (strict literal parser aligned with `VenusAction.swift`).
 * Never uses eval or shell execution.
 */
public object VenusAction {
    public const val MAX_REPLY_BYTES: Int = 65_536
    private const val ACTION_OPEN = "<action>"
    private const val ACTION_CLOSE = "</action>"

    private val ACTION_LINE_REGEX = Regex("""(?s)Action:\s*(.+)$""")
    private val JSON_ACTION_TYPE_REGEX = Regex(""""action_type"\s*:\s*"([A-Za-z_]+)"""")
    private val LEADING_NAME_REGEX = Regex("""^\s*([A-Za-z_]+)""")
    private val POINT_REGEX = Regex("""[({\[]\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*[)\]}]""")
    private val DIRECTION_REGEX = Regex("""(?i)(?:direction\s*=\s*['"]?|"direction"\s*:\s*")(up|down|left|right)\b""")
    private val ASSIGN_KEYS = setOf("content", "app", "text")
    private val JSON_TEXT_KEYS = setOf("app_name", "app", "text", "content")

    /**
     * Lenient parser aligned with `IPhoneAction.parse`:
     * - Last `<action>...</action>` pair wins.
     * - When truncated by `stop: ["</action>"]`, takes everything after the last `<action>`.
     * - Without `<action>` tags, extracts `Action: ...` if present, else the whole text.
     * - Supports JSON fallback (`{"action_type": ...}`, mapping `scroll` + `end_coordinate` to `swipe`).
     */
    public fun parse(reply: String): PhoneAction {
        val bounded = boundUtf8(reply, MAX_REPLY_BYTES)
        val tagged = extractLastActionTag(bounded)
        var raw = (tagged ?: bounded)
            .replace(ACTION_OPEN, "")
            .replace(ACTION_CLOSE, "")
            .trim()

        if (tagged == null) {
            ACTION_LINE_REGEX.find(raw)?.let { match ->
                raw = match.groupValues[1].trim()
            }
        }

        val jsonName = JSON_ACTION_TYPE_REGEX.find(raw)?.groupValues?.get(1)?.lowercase()
        var name = jsonName
            ?: LEADING_NAME_REGEX.find(raw)?.groupValues?.get(1)?.lowercase()
            ?: ""
        if (jsonName == "scroll" && raw.contains("end_coordinate")) {
            name = "swipe"
        }

        val points = ArrayList<PhonePoint>()
        for (match in POINT_REGEX.findAll(raw)) {
            val x = match.groupValues[1].toDoubleOrNull()
            val y = match.groupValues[2].toDoubleOrNull()
            if (x != null && y != null && x.isFinite() && y.isFinite()) {
                points.add(PhonePoint(x, y))
            }
        }

        val direction = DIRECTION_REGEX.find(raw)?.groupValues?.get(1)?.lowercase()
        val text = extractAssignmentText(raw)
            ?: extractJsonText(raw)
            ?: extractFirstQuotedArg(raw)
            ?: ""

        return PhoneAction(
            name = name,
            points = points,
            text = text,
            direction = direction,
            raw = raw,
        )
    }

    /**
     * Normalizes a point into `[0, 1000]`. Non-finite coordinates become `0.0`.
     * Coordinates above `1000` are treated as screenshot pixel coordinates and scaled.
     */
    public fun normalized(point: PhonePoint, width: Int, height: Int): PhonePoint {
        var x = if (point.x.isFinite()) point.x else 0.0
        var y = if (point.y.isFinite()) point.y else 0.0
        if (x > 1000.0 || y > 1000.0) {
            x = x * 1000.0 / maxOf(width, 1).toDouble()
            y = y * 1000.0 / maxOf(height, 1).toDouble()
        }
        return PhonePoint(
            x = x.coerceIn(0.0, 1000.0),
            y = y.coerceIn(0.0, 1000.0),
        )
    }

    /**
     * Converts a 0..1000 (or pixel) [PhonePoint] into device pixel coordinates clamped to
     * `0..(width - 1)` and `0..(height - 1)` so gesture dispatchers never receive out-of-bounds pixels.
     */
    public fun toPixel(point: PhonePoint, width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        val norm = normalized(point, width, height)
        val px = (norm.x * width.toDouble() / 1000.0).toInt().coerceIn(0, width - 1)
        val py = (norm.y * height.toDouble() / 1000.0).toInt().coerceIn(0, height - 1)
        return px to py
    }

    /**
     * Strict literal parser aligned with `Sources/PhoneDSHVenus/VenusAction.swift`:
     * supports default UI-Venus, `ui-tars-1.5-7b`, and `autoglm-phone-9b` syntax,
     * rejecting duplicate `<action>` tags, out-of-range coordinates (`0 <= x < bound`),
     * and code injection.
     */
    public fun parseStrict(
        response: String,
        width: Int,
        height: Int,
        model: String? = null,
        coordinateWidth: Int? = null,
        coordinateHeight: Int? = null,
    ): VenusProposal {
        if (model == "ui-tars-1.5-7b" && !response.contains(ACTION_OPEN)) {
            return parseUiTars(response, width, height, coordinateWidth, coordinateHeight)
        }
        if (model == "autoglm-phone-9b") {
            return parseAutoGlm(response, width, height)
        }
        if (response.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES ||
            width !in 1..32_768 ||
            height !in 1..32_768
        ) {
            throw invalidAction()
        }
        val start = response.indexOf(ACTION_OPEN)
        if (start < 0) throw invalidAction()
        val bodyStart = start + ACTION_OPEN.length
        val end = response.indexOf(ACTION_CLOSE, bodyStart)
        if (end < 0) throw invalidAction()
        if (response.indexOf(ACTION_OPEN, bodyStart) >= 0) throw invalidAction()

        val callText = response.substring(bodyStart, end).trim()
        val (name, args) = LiteralParser(callText).parseCall()

        fun checkKeys(allowed: Set<String>, required: Set<String> = emptySet()) {
            if (!allowed.containsAll(args.keys) || !args.keys.containsAll(required)) {
                throw invalidAction()
            }
        }

        fun extractPoint(key: String): Pair<Int, Int> {
            var value = args[key]
            if (value is JsonString) {
                val inner = LiteralParser(value.value)
                value = inner.parseLiteral()
                inner.skipWhitespace()
                if (!inner.isAtEnd()) throw invalidAction()
            }
            val boundX = if (model == "ui-tars-1.5-7b") coordinateWidth else 1000
            val boundY = if (model == "ui-tars-1.5-7b") coordinateHeight else 1000
            if (boundX == null || boundY == null || boundX <= 0 || boundY <= 0) throw invalidAction()
            val arr = value as? JsonArray ?: throw invalidAction()
            if (arr.values.size != 2) throw invalidAction()
            val x = (arr.values[0] as? JsonNumber)?.raw?.toDoubleOrNull() ?: throw invalidAction()
            val y = (arr.values[1] as? JsonNumber)?.raw?.toDoubleOrNull() ?: throw invalidAction()
            if (!x.isFinite() || !y.isFinite() || x < 0.0 || y < 0.0 || x >= boundX.toDouble() || y >= boundY.toDouble()) {
                throw invalidAction()
            }
            val px = (x * width.toDouble() / boundX.toDouble()).toInt()
            val py = (y * height.toDouble() / boundY.toDouble()).toInt()
            return px to py
        }

        fun extractText(key: String): String {
            val value = (args[key] as? JsonString)?.value ?: throw invalidAction()
            val bytes = value.toByteArray(Charsets.UTF_8)
            if (bytes.size > 4000 || bytes.any { it == 0.toByte() }) throw invalidAction()
            return value
        }

        fun proposal(
            tool: String?,
            arguments: Map<String, JsonValue> = emptyMap(),
            message: String = "",
        ): VenusProposal = VenusProposal(name, tool, arguments, message)

        return when (name) {
            "Click", "LongPress" -> {
                checkKeys(setOf("point", "box"))
                if (args.size != 1) throw invalidAction()
                val (x, y) = extractPoint(if (args["point"] != null) "point" else "box")
                if (name == "Click") {
                    proposal("android_tap", mapOf("x" to JsonNumber(x.toString()), "y" to JsonNumber(y.toString())))
                } else {
                    proposal(
                        "android_swipe",
                        mapOf(
                            "x" to JsonNumber(x.toString()),
                            "y" to JsonNumber(y.toString()),
                            "endX" to JsonNumber(x.toString()),
                            "endY" to JsonNumber(y.toString()),
                            "durationMs" to JsonNumber("1000"),
                        ),
                    )
                }
            }
            "Swipe" -> {
                checkKeys(setOf("start", "end"), required = setOf("start", "end"))
                val (x, y) = extractPoint("start")
                val (endX, endY) = extractPoint("end")
                proposal(
                    "android_swipe",
                    mapOf(
                        "x" to JsonNumber(x.toString()),
                        "y" to JsonNumber(y.toString()),
                        "endX" to JsonNumber(endX.toString()),
                        "endY" to JsonNumber(endY.toString()),
                        "durationMs" to JsonNumber("300"),
                    ),
                )
            }
            "Type" -> {
                checkKeys(setOf("content"), required = setOf("content"))
                val value = extractText("content")
                val bytes = value.toByteArray(Charsets.UTF_8)
                if (value.isEmpty() || bytes.size > 1000 || bytes.any { it < 32 || it > 126 } || value.contains("%s")) {
                    throw VenusFailure("venus_input", "该操作需要 Unicode 输入法；当前 ADB 文本输入仅支持可打印 ASCII")
                }
                proposal("android_input_text", mapOf("text" to JsonString(value)))
            }
            "PressBack", "PressHome", "PressEnter", "PressRecent" -> {
                checkKeys(emptySet())
                val key = when (name) {
                    "PressBack" -> "BACK"
                    "PressHome" -> "HOME"
                    "PressEnter" -> "ENTER"
                    else -> "APP_SWITCH"
                }
                proposal("android_key", mapOf("key" to JsonString(key)))
            }
            "Wait", "GetScreenshot" -> {
                checkKeys(emptySet())
                val msg = if (name == "Wait") {
                    "Wait briefly, then request a fresh UI-Venus step."
                } else {
                    "Request a fresh UI-Venus step; do not reuse screenshot coordinates."
                }
                proposal(null, emptyMap(), msg)
            }
            "CallUser", "Answer", "Finished" -> {
                checkKeys(setOf("content"), required = setOf("content"))
                proposal(null, emptyMap(), extractText("content"))
            }
            "DoubleClick", "Drag", "LaunchApp" -> {
                throw VenusFailure("venus_action_unsupported", "UI-Venus 建议了尚未支持的操作 $name；未执行任何动作")
            }
            else -> throw invalidAction()
        }
    }

    private fun parseUiTars(
        response: String,
        width: Int,
        height: Int,
        coordinateWidth: Int?,
        coordinateHeight: Int?,
    ): VenusProposal {
        if (response.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) throw invalidAction()
        val lines = response.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val actions = lines.filter { it.startsWith("Action:") }
        if (actions.size != 1 || lines.lastOrNull() != actions.first()) throw invalidAction()
        val (name, args) = LiteralParser(actions.first().removePrefix("Action:").trim()).parseCall()
        fun encoded(key: String): String = (args[key] ?: throw invalidAction()).toJsonString()
        val translated = when (name) {
            "click", "long_press" -> {
                if (args.keys != setOf("start_box")) throw invalidAction()
                val fn = if (name == "click") "Click" else "LongPress"
                "$fn(point=${encoded("start_box")})"
            }
            "drag" -> {
                if (args.keys != setOf("start_box", "end_box")) throw invalidAction()
                "Swipe(start=${encoded("start_box")},end=${encoded("end_box")})"
            }
            "type", "finished", "call_user" -> {
                if (args.keys != setOf("content")) throw invalidAction()
                val fn = when (name) {
                    "type" -> "Type"
                    "finished" -> "Finished"
                    else -> "CallUser"
                }
                "$fn(content=${encoded("content")})"
            }
            "press_home", "press_back", "wait" -> {
                if (args.isNotEmpty()) throw invalidAction()
                when (name) {
                    "press_home" -> "PressHome()"
                    "press_back" -> "PressBack()"
                    else -> "Wait()"
                }
            }
            else -> throw invalidAction()
        }
        return parseStrict(
            "$ACTION_OPEN$translated$ACTION_CLOSE",
            width = width,
            height = height,
            model = "ui-tars-1.5-7b",
            coordinateWidth = coordinateWidth,
            coordinateHeight = coordinateHeight,
        )
    }

    private fun parseAutoGlm(response: String, width: Int, height: Int): VenusProposal {
        if (response.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) throw invalidAction()
        val lines = response.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val candidates = lines.filter { it.startsWith("do(") || it.startsWith("finish(") }
        if (candidates.size != 1 || lines.lastOrNull() != candidates.first()) throw invalidAction()
        val (name, args) = LiteralParser(candidates.first()).parseCall()
        fun stringArg(key: String): String = (args[key] as? JsonString)?.value ?: throw invalidAction()
        fun encoded(key: String): String = (args[key] ?: throw invalidAction()).toJsonString()
        val translated = if (name == "finish" && args.keys == setOf("message")) {
            "Finished(content=${encoded("message")})"
        } else {
            if (name != "do") throw invalidAction()
            when (val action = stringArg("action")) {
                "Tap", "Long Press" -> {
                    if (args.keys != setOf("action", "element")) throw invalidAction()
                    val fn = if (action == "Tap") "Click" else "LongPress"
                    "$fn(point=${encoded("element")})"
                }
                "Swipe" -> {
                    if (args.keys != setOf("action", "start", "end")) throw invalidAction()
                    "Swipe(start=${encoded("start")},end=${encoded("end")})"
                }
                "Type" -> {
                    if (args.keys != setOf("action", "text")) throw invalidAction()
                    "Type(content=${encoded("text")})"
                }
                "Back", "Home", "Enter" -> {
                    if (args.keys != setOf("action")) throw invalidAction()
                    when (action) {
                        "Back" -> "PressBack()"
                        "Home" -> "PressHome()"
                        else -> "PressEnter()"
                    }
                }
                "Wait" -> {
                    if (args.keys != setOf("action")) throw invalidAction()
                    "Wait()"
                }
                else -> throw VenusFailure("venus_action_unsupported", "AutoGLM 建议了尚未支持的操作；未执行")
            }
        }
        return parseStrict("$ACTION_OPEN$translated$ACTION_CLOSE", width = width, height = height)
    }

    private fun invalidAction(): VenusFailure =
        VenusFailure("venus_action", "UI-Venus 操作格式或坐标无效；未执行任何动作")

    /** Bounds input length in UTF-8 bytes without splitting code points (ReDoS protection). */
    private fun boundUtf8(text: String, maxBytes: Int): String {
        if (text.length <= maxBytes / 3) return text
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var byteCount = 0
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            val charCount = Character.charCount(cp)
            val cpBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (byteCount + cpBytes > maxBytes) break
            byteCount += cpBytes
            index += charCount
        }
        return text.substring(0, index)
    }

    /**
     * Non-backtracking scan matching `IPhoneAction.parse`:
     * 1. Last matched `<action>...</action>` pair.
     * 2. Else from the last `<action>` to the end (truncated by `stop: ["</action>"]`).
     */
    private fun extractLastActionTag(text: String): String? {
        var lastPair: String? = null
        var searchFrom = 0
        while (searchFrom < text.length) {
            val open = text.indexOf(ACTION_OPEN, searchFrom)
            if (open < 0) break
            val close = text.indexOf(ACTION_CLOSE, open + ACTION_OPEN.length)
            if (close < 0) break
            lastPair = text.substring(open, close + ACTION_CLOSE.length)
            searchFrom = close + ACTION_CLOSE.length
        }
        if (lastPair != null) return lastPair
        val lastOpen = text.lastIndexOf(ACTION_OPEN)
        return if (lastOpen >= 0) text.substring(lastOpen) else null
    }

    /** Scans `content|app|text = '...'` or `"..."` without catastrophic regex backtracking. */
    private fun extractAssignmentText(raw: String): String? {
        var i = 0
        while (i < raw.length) {
            if (isIdentChar(raw[i])) {
                val start = i
                while (i < raw.length && isIdentChar(raw[i])) i += 1
                val key = raw.substring(start, i)
                if (key in ASSIGN_KEYS) {
                    var j = i
                    while (j < raw.length && raw[j].isWhitespace()) j += 1
                    if (j < raw.length && raw[j] == '=') {
                        j += 1
                        while (j < raw.length && raw[j].isWhitespace()) j += 1
                        if (j < raw.length && (raw[j] == '\'' || raw[j] == '"')) {
                            val parsed = scanQuotedString(raw, j)
                            if (parsed != null) return parsed
                        }
                    }
                }
            } else {
                i += 1
            }
        }
        return null
    }

    /** Scans JSON `"app_name"|"app"|"text"|"content": "..."` with escape decoding. */
    private fun extractJsonText(raw: String): String? {
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '"') {
                val keyEnd = findClosingQuote(raw, i) ?: return null
                val key = raw.substring(i + 1, keyEnd)
                var j = keyEnd + 1
                while (j < raw.length && raw[j].isWhitespace()) j += 1
                if (key in JSON_TEXT_KEYS && j < raw.length && raw[j] == ':') {
                    j += 1
                    while (j < raw.length && raw[j].isWhitespace()) j += 1
                    if (j < raw.length && raw[j] == '"') {
                        val parsed = scanQuotedString(raw, j)
                        if (parsed != null) return parsed
                    }
                }
                i = keyEnd + 1
            } else {
                i += 1
            }
        }
        return null
    }

    /** Scans a leading positional quoted argument `('...')` or `("...")`. */
    private fun extractFirstQuotedArg(raw: String): String? {
        val openParen = raw.indexOf('(')
        if (openParen < 0) return null
        var i = openParen + 1
        while (i < raw.length && raw[i].isWhitespace()) i += 1
        if (i < raw.length && (raw[i] == '\'' || raw[i] == '"')) {
            return scanQuotedString(raw, i)
        }
        return null
    }

    private fun findClosingQuote(text: String, quoteIndex: Int): Int? {
        val quote = text[quoteIndex]
        var i = quoteIndex + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == quote) return i
            i += 1
        }
        return null
    }

    private fun scanQuotedString(text: String, quoteIndex: Int): String? {
        val quote = text[quoteIndex]
        val out = StringBuilder()
        var i = quoteIndex + 1
        while (i < text.length) {
            val c = text[i]
            if (c == quote) return out.toString()
            if (c == '\\' && i + 1 < text.length) {
                val next = text[i + 1]
                when (next) {
                    '\\', '\'', '"' -> out.append(next)
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    else -> {
                        out.append('\\')
                        out.append(next)
                    }
                }
                i += 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return null
    }

    private fun isIdentChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private class LiteralParser(private val text: String) {
        private var i = 0

        fun isAtEnd(): Boolean = i == text.length

        fun skipWhitespace() {
            while (i < text.length && text[i].isWhitespace()) i += 1
        }

        private fun consume(c: Char): Boolean {
            skipWhitespace()
            if (i < text.length && text[i] == c) {
                i += 1
                return true
            }
            return false
        }

        private fun identifier(): String {
            skipWhitespace()
            val start = i
            while (i < text.length && ((text[i] in 'a'..'z') || (text[i] in 'A'..'Z') || text[i] == '_')) {
                i += 1
            }
            if (i == start) throw invalidAction()
            return text.substring(start, i)
        }

        fun parseCall(): Pair<String, Map<String, JsonValue>> {
            val name = identifier()
            if (!consume('(')) throw invalidAction()
            val values = LinkedHashMap<String, JsonValue>()
            if (!consume(')')) {
                while (true) {
                    val key = identifier()
                    if (values.containsKey(key) || !consume('=')) throw invalidAction()
                    values[key] = parseLiteral()
                    if (consume(')')) break
                    if (!consume(',')) throw invalidAction()
                }
            }
            skipWhitespace()
            if (!isAtEnd()) throw invalidAction()
            return name to values
        }

        fun parseLiteral(): JsonValue {
            skipWhitespace()
            if (i >= text.length) throw invalidAction()
            val c = text[i]
            if (c == '\'' || c == '"') {
                val quote = c
                i += 1
                val sb = StringBuilder()
                while (i < text.length) {
                    val ch = text[i]
                    i += 1
                    if (ch == quote) return JsonString(sb.toString())
                    if (ch == '\\') {
                        if (i >= text.length) throw invalidAction()
                        val escaped = text[i]
                        i += 1
                        when (escaped) {
                            '\\', '\'', '"' -> sb.append(escaped)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            else -> throw invalidAction()
                        }
                    } else {
                        sb.append(ch)
                    }
                }
                throw invalidAction()
            }
            if (c == '(' || c == '[') {
                val close = if (c == '(') ')' else ']'
                i += 1
                val x = parseNumber()
                if (!consume(',')) throw invalidAction()
                val y = parseNumber()
                if (!consume(close)) throw invalidAction()
                return JsonArray(listOf(JsonNumber(x), JsonNumber(y)))
            }
            return JsonNumber(parseNumber())
        }

        private fun parseNumber(): String {
            skipWhitespace()
            val start = i
            while (i < text.length && text[i] in "0123456789.-+eE") i += 1
            if (i == start) throw invalidAction()
            val raw = text.substring(start, i)
            val parsed = raw.toDoubleOrNull()
            if (parsed == null || !parsed.isFinite()) throw invalidAction()
            return raw
        }
    }
}
