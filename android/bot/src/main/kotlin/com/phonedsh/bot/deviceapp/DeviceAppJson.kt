// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Strict JSON reader for `app.json` (`device-app.md` §3).
 * Rejects duplicate keys at any depth, NaN/Infinity, trailing content,
 * raw control characters in strings, lone surrogate escapes, and nesting > 64.
 * Preserves exact integer tokens (no fraction or exponent).
 */
public object DeviceAppJson {
    public sealed interface Value {
        public data class Obj(public val members: List<Pair<ByteArrayKey, Value>>) : Value

        public data class Arr(public val items: List<Value>) : Value

        public data class Str(public val value: String) : Value

        public data class Integer(public val raw: String) : Value

        public data object Other : Value
    }

    public class ByteArrayKey(public val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean = other is ByteArrayKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    public fun parse(text: String): Value? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val parser = Parser(bytes)
        val value = parser.value(depth = 0) ?: return null
        parser.skipWhitespace()
        return if (parser.index == bytes.size) value else null
    }

    private class Parser(private val bytes: ByteArray) {
        var index: Int = 0

        fun skipWhitespace() {
            while (index < bytes.size) {
                val b = bytes[index].toInt() and 0xFF
                if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D) index++ else break
            }
        }

        fun value(depth: Int): Value? {
            if (depth > 64) return null
            skipWhitespace()
            if (index >= bytes.size) return null
            return when (bytes[index].toInt() and 0xFF) {
                '{'.code -> obj(depth)
                '['.code -> arr(depth)
                '"'.code -> string()?.let(Value::Str)
                't'.code -> literal("true")
                'f'.code -> literal("false")
                'n'.code -> literal("null")
                else -> number()
            }
        }

        private fun literal(word: String): Value? {
            val w = word.toByteArray(Charsets.US_ASCII)
            if (index + w.size > bytes.size) return null
            for (i in w.indices) {
                if (bytes[index + i] != w[i]) return null
            }
            index += w.size
            return Value.Other
        }

        private fun isDigit(b: Int): Boolean = b in 0x30..0x39

        private fun number(): Value? {
            val start = index
            if (index < bytes.size && (bytes[index].toInt() and 0xFF) == '-'.code) index++
            if (index >= bytes.size || !isDigit(bytes[index].toInt() and 0xFF)) return null
            if ((bytes[index].toInt() and 0xFF) == '0'.code) {
                index++
            } else {
                while (index < bytes.size && isDigit(bytes[index].toInt() and 0xFF)) index++
            }
            var isInteger = true
            if (index < bytes.size && (bytes[index].toInt() and 0xFF) == '.'.code) {
                isInteger = false
                index++
                if (index >= bytes.size || !isDigit(bytes[index].toInt() and 0xFF)) return null
                while (index < bytes.size && isDigit(bytes[index].toInt() and 0xFF)) index++
            }
            if (index < bytes.size && ((bytes[index].toInt() and 0xFF) == 'e'.code || (bytes[index].toInt() and 0xFF) == 'E'.code)) {
                isInteger = false
                index++
                if (index < bytes.size && ((bytes[index].toInt() and 0xFF) == '+'.code || (bytes[index].toInt() and 0xFF) == '-'.code)) {
                    index++
                }
                if (index >= bytes.size || !isDigit(bytes[index].toInt() and 0xFF)) return null
                while (index < bytes.size && isDigit(bytes[index].toInt() and 0xFF)) index++
            }
            val token = String(bytes, start, index - start, Charsets.US_ASCII)
            return if (isInteger) Value.Integer(token) else Value.Other
        }

        private fun arr(depth: Int): Value? {
            index++
            val items = ArrayList<Value>()
            skipWhitespace()
            if (index < bytes.size && (bytes[index].toInt() and 0xFF) == ']'.code) {
                index++
                return Value.Arr(items)
            }
            while (true) {
                val item = value(depth + 1) ?: return null
                items.add(item)
                skipWhitespace()
                if (index >= bytes.size) return null
                when (bytes[index].toInt() and 0xFF) {
                    ','.code -> index++
                    ']'.code -> {
                        index++
                        return Value.Arr(items)
                    }
                    else -> return null
                }
            }
        }

        private fun obj(depth: Int): Value? {
            index++
            val members = ArrayList<Pair<ByteArrayKey, Value>>()
            val seen = HashSet<ByteArrayKey>()
            skipWhitespace()
            if (index < bytes.size && (bytes[index].toInt() and 0xFF) == '}'.code) {
                index++
                return Value.Obj(members)
            }
            while (true) {
                skipWhitespace()
                if (index >= bytes.size || (bytes[index].toInt() and 0xFF) != '"'.code) return null
                val key = string() ?: return null
                val keyBytes = ByteArrayKey(key.toByteArray(Charsets.UTF_8))
                if (!seen.add(keyBytes)) return null
                skipWhitespace()
                if (index >= bytes.size || (bytes[index].toInt() and 0xFF) != ':'.code) return null
                index++
                val member = value(depth + 1) ?: return null
                members.add(keyBytes to member)
                skipWhitespace()
                if (index >= bytes.size) return null
                when (bytes[index].toInt() and 0xFF) {
                    ','.code -> index++
                    '}'.code -> {
                        index++
                        return Value.Obj(members)
                    }
                    else -> return null
                }
            }
        }

        private fun hex4(): Int? {
            if (index + 4 > bytes.size) return null
            var v = 0
            for (i in 0 until 4) {
                val b = bytes[index + i].toInt() and 0xFF
                val d = when (b) {
                    in 0x30..0x39 -> b - 0x30
                    in 0x61..0x66 -> b - 0x61 + 10
                    in 0x41..0x46 -> b - 0x41 + 10
                    else -> return null
                }
                v = (v shl 4) or d
            }
            index += 4
            return v
        }

        private fun string(): String? {
            index++
            var buf = ByteArray(32)
            var size = 0
            fun append(byte: Byte) {
                if (size == buf.size) buf = buf.copyOf(buf.size * 2)
                buf[size++] = byte
            }
            fun appendAll(src: ByteArray) {
                for (b in src) append(b)
            }
            while (index < bytes.size) {
                val b = bytes[index].toInt() and 0xFF
                if (b == '"'.code) {
                    index++
                    return try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(buf, 0, size))
                            .toString()
                    } catch (_: CharacterCodingException) {
                        null
                    }
                }
                if (b < 0x20) return null
                if (b != '\\'.code) {
                    append(b.toByte())
                    index++
                    continue
                }
                index++
                if (index >= bytes.size) return null
                val e = bytes[index++].toInt() and 0xFF
                when (e) {
                    '"'.code -> append(0x22)
                    '\\'.code -> append(0x5C)
                    '/'.code -> append(0x2F)
                    'b'.code -> append(0x08)
                    'f'.code -> append(0x0C)
                    'n'.code -> append(0x0A)
                    'r'.code -> append(0x0D)
                    't'.code -> append(0x09)
                    'u'.code -> {
                        var code = hex4() ?: return null
                        if (code in 0xD800..0xDBFF) {
                            if (index + 2 > bytes.size ||
                                (bytes[index].toInt() and 0xFF) != '\\'.code ||
                                (bytes[index + 1].toInt() and 0xFF) != 'u'.code
                            ) {
                                return null
                            }
                            index += 2
                            val low = hex4() ?: return null
                            if (low !in 0xDC00..0xDFFF) return null
                            code = 0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00)
                        } else if (code in 0xDC00..0xDFFF) {
                            return null
                        }
                        appendAll(String(Character.toChars(code)).toByteArray(Charsets.UTF_8))
                    }
                    else -> return null
                }
            }
            return null
        }
    }
}
