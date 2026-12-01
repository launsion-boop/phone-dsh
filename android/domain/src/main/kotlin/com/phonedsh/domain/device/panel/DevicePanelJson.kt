// SPDX-License-Identifier: MIT
package com.phonedsh.domain.device.panel

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Pure-Kotlin JSON value model for the `:domain` DevicePanel layer.
 * `:domain` depends only on `:platform` (no `:core` edge), so this model keeps
 * exact number lexemes (distinguishing `1` from `1.0`) and strict UTF-8 /
 * duplicate-key / container-depth tracking for `device-panel.md` §4.2.
 */
public sealed interface DevicePanelJsonValue {
    public data object Null : DevicePanelJsonValue

    public data class Bool(public val value: Boolean) : DevicePanelJsonValue

    public data class Number(public val value: Double, public val raw: String) : DevicePanelJsonValue

    public data class Str(public val value: String) : DevicePanelJsonValue

    public data class Arr(public val items: List<DevicePanelJsonValue>) : DevicePanelJsonValue

    public data class Obj(public val members: Map<String, DevicePanelJsonValue>) : DevicePanelJsonValue {
        public operator fun get(key: String): DevicePanelJsonValue? = members[key]
    }
}

public sealed interface DevicePanelJsonParseResult {
    public data class Ok(public val value: DevicePanelJsonValue) : DevicePanelJsonParseResult

    public data object InvalidJson : DevicePanelJsonParseResult

    public data object DuplicateKey : DevicePanelJsonParseResult
}

/**
 * Strict UTF-8 RFC 8259 JSON parser for `device-panel.md` §4.2:
 * - Rejects UTF-8 BOM (`0xEF 0xBB 0xBF`) and invalid UTF-8 byte sequences.
 * - Rejects trailing non-whitespace, NaN/Infinity, unescaped control chars, and lone surrogates.
 * - Tracks container depth (root container = 1; objects and arrays count; scalars = 0).
 * - Reports `InvalidJson` before `DuplicateKey` whenever syntax or depth fails.
 */
public object DevicePanelJson {
    public const val DEFAULT_MAX_DEPTH: Int = 16

    public fun parseStrict(bytes: ByteArray, maxDepth: Int = DEFAULT_MAX_DEPTH): DevicePanelJsonParseResult {
        if (bytes.isEmpty()) return DevicePanelJsonParseResult.InvalidJson
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return DevicePanelJsonParseResult.InvalidJson
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return DevicePanelJsonParseResult.InvalidJson
        }
        val parser = Parser(text)
        val parsed = parser.parseDocument() ?: return DevicePanelJsonParseResult.InvalidJson
        if (containerDepth(parsed) > maxDepth) {
            return DevicePanelJsonParseResult.InvalidJson
        }
        if (parser.sawDuplicateKey) {
            return DevicePanelJsonParseResult.DuplicateKey
        }
        return DevicePanelJsonParseResult.Ok(parsed)
    }

    public fun parse(text: String): DevicePanelJsonValue? {
        val parser = Parser(text)
        return parser.parseDocument()
    }

    /** Root container is level 1; objects and arrays both count; scalars are 0. */
    public fun containerDepth(value: DevicePanelJsonValue): Int = when (value) {
        is DevicePanelJsonValue.Arr -> 1 + (value.items.maxOfOrNull(::containerDepth) ?: 0)
        is DevicePanelJsonValue.Obj -> 1 + (value.members.values.maxOfOrNull(::containerDepth) ?: 0)
        else -> 0
    }

    private class Parser(private val text: String) {
        private var pos: Int = 0
        var sawDuplicateKey: Boolean = false
            private set

        fun parseDocument(): DevicePanelJsonValue? {
            skipWhitespace()
            val value = parseValue(0) ?: return null
            skipWhitespace()
            return if (pos == text.length) value else null
        }

        private fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        private fun parseValue(recursionDepth: Int): DevicePanelJsonValue? {
            // Hard recursion guard to prevent stack overflow on pathological inputs;
            // the normative §4.2 depth bound (16) is checked right after parsing.
            if (recursionDepth > 256) return null
            skipWhitespace()
            if (pos >= text.length) return null
            return when (text[pos]) {
                '{' -> parseObject(recursionDepth + 1)
                '[' -> parseArray(recursionDepth + 1)
                '"' -> parseString()?.let(DevicePanelJsonValue::Str)
                't' -> if (consumeLiteral("true")) DevicePanelJsonValue.Bool(true) else null
                'f' -> if (consumeLiteral("false")) DevicePanelJsonValue.Bool(false) else null
                'n' -> if (consumeLiteral("null")) DevicePanelJsonValue.Null else null
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun consumeLiteral(word: String): Boolean {
            if (!text.startsWith(word, pos)) return false
            pos += word.length
            return true
        }

        private fun parseObject(nextDepth: Int): DevicePanelJsonValue.Obj? {
            pos++ // '{'
            skipWhitespace()
            val members = LinkedHashMap<String, DevicePanelJsonValue>()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return DevicePanelJsonValue.Obj(members)
            }
            while (true) {
                skipWhitespace()
                if (pos >= text.length || text[pos] != '"') return null
                val key = parseString() ?: return null
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') return null
                pos++
                val value = parseValue(nextDepth) ?: return null
                if (members.containsKey(key)) {
                    sawDuplicateKey = true
                }
                members[key] = value
                skipWhitespace()
                if (pos >= text.length) return null
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return DevicePanelJsonValue.Obj(members)
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(nextDepth: Int): DevicePanelJsonValue.Arr? {
            pos++ // '['
            skipWhitespace()
            val items = ArrayList<DevicePanelJsonValue>()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return DevicePanelJsonValue.Arr(items)
            }
            while (true) {
                val item = parseValue(nextDepth) ?: return null
                items.add(item)
                skipWhitespace()
                if (pos >= text.length) return null
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return DevicePanelJsonValue.Arr(items)
                    }
                    else -> return null
                }
            }
        }

        private fun parseString(): String? {
            pos++ // '"'
            val out = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> return out.toString()
                    c.code < 0x20 -> return null
                    c == '\\' -> {
                        if (pos >= text.length) return null
                        when (text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val code = readHex4() ?: return null
                                if (code in 0xD800..0xDBFF) {
                                    if (pos + 2 > text.length || text[pos] != '\\' || text[pos + 1] != 'u') {
                                        return null
                                    }
                                    pos += 2
                                    val low = readHex4() ?: return null
                                    if (low !in 0xDC00..0xDFFF) return null
                                    val cp = 0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00)
                                    out.appendCodePoint(cp)
                                } else if (code in 0xDC00..0xDFFF) {
                                    return null
                                } else {
                                    out.append(code.toChar())
                                }
                            }
                            else -> return null
                        }
                    }
                    else -> out.append(c)
                }
            }
            return null
        }

        private fun readHex4(): Int? {
            if (pos + 4 > text.length) return null
            var result = 0
            for (i in 0 until 4) {
                val digit = hexValue(text[pos + i]) ?: return null
                result = (result shl 4) or digit
            }
            pos += 4
            return result
        }

        private fun hexValue(c: Char): Int? = when (c) {
            in '0'..'9' -> c.code - '0'.code
            in 'a'..'f' -> c.code - 'a'.code + 10
            in 'A'..'F' -> c.code - 'A'.code + 10
            else -> null
        }

        private fun parseNumber(): DevicePanelJsonValue.Number? {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            if (pos >= text.length) return null
            if (text[pos] == '0') {
                pos++
            } else if (text[pos] in '1'..'9') {
                while (pos < text.length && text[pos] in '0'..'9') pos++
            } else {
                return null
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') return null
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') return null
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            val parsed = raw.toDoubleOrNull() ?: return null
            if (!parsed.isFinite()) return null
            return DevicePanelJsonValue.Number(parsed, raw)
        }
    }
}
