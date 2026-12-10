// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import java.security.SecureRandom

/**
 * Strict JSON tree for the `pdsh-enroll-v1` and `pdsh-lan-pair-v1` wire documents
 * (`spec/device/v1/open-device.md` §2.3, §2.3.1).
 *
 * `JsonValue.parse` keeps the last of two duplicate members, so these small documents are
 * parsed here: duplicate member names are rejected at every depth, numbers keep their
 * integer/non-integer distinction, and the document must be one complete value.
 */
internal sealed interface StrictJson {
    data class Obj(val members: Map<String, StrictJson>) : StrictJson
    data class Arr(val values: List<StrictJson>) : StrictJson
    data class Str(val value: String) : StrictJson
    data class IntVal(val value: Long) : StrictJson
    data class Num(val value: Double) : StrictJson
    data class BoolVal(val value: Boolean) : StrictJson
    data object Null : StrictJson

    class Invalid : Exception("invalid strict JSON")

    companion object {
        private const val MAX_DEPTH = 32

        fun parse(text: String): StrictJson = Parser(text).document()

        private class Parser(private val text: String) {
            private var index = 0

            fun document(): StrictJson {
                ws()
                val value = value(0)
                ws()
                if (index != text.length) throw Invalid()
                return value
            }

            private fun ws() {
                while (index < text.length && text[index].let {
                        it == ' ' || it == '\t' || it == '\n' || it == '\r'
                    }
                ) {
                    index++
                }
            }

            private fun value(depth: Int): StrictJson {
                if (depth > MAX_DEPTH || index >= text.length) throw Invalid()
                return when (text[index]) {
                    '{' -> obj(depth)
                    '[' -> arr(depth)
                    '"' -> Str(string())
                    't' -> { literal("true"); BoolVal(true) }
                    'f' -> { literal("false"); BoolVal(false) }
                    'n' -> { literal("null"); Null }
                    else -> number()
                }
            }

            private fun literal(word: String) {
                if (!text.startsWith(word, index)) throw Invalid()
                index += word.length
            }

            private fun obj(depth: Int): StrictJson {
                index++ // {
                ws()
                val members = LinkedHashMap<String, StrictJson>()
                if (index < text.length && text[index] == '}') {
                    index++
                    return Obj(members)
                }
                while (true) {
                    ws()
                    if (index >= text.length || text[index] != '"') throw Invalid()
                    val key = string()
                    if (members.containsKey(key)) throw Invalid()
                    ws()
                    if (index >= text.length || text[index] != ':') throw Invalid()
                    index++
                    ws()
                    members[key] = value(depth + 1)
                    ws()
                    if (index >= text.length) throw Invalid()
                    when (text[index]) {
                        ',' -> index++
                        '}' -> { index++; return Obj(members) }
                        else -> throw Invalid()
                    }
                }
            }

            private fun arr(depth: Int): StrictJson {
                index++ // [
                ws()
                val values = ArrayList<StrictJson>()
                if (index < text.length && text[index] == ']') {
                    index++
                    return Arr(values)
                }
                while (true) {
                    ws()
                    values.add(value(depth + 1))
                    ws()
                    if (index >= text.length) throw Invalid()
                    when (text[index]) {
                        ',' -> index++
                        ']' -> { index++; return Arr(values) }
                        else -> throw Invalid()
                    }
                }
            }

            private fun string(): String {
                index++ // opening quote
                val out = StringBuilder()
                while (index < text.length) {
                    val c = text[index++]
                    when {
                        c == '"' -> return out.toString()
                        c == '\\' -> {
                            if (index >= text.length) throw Invalid()
                            when (val escape = text[index++]) {
                                '"' -> out.append('"')
                                '\\' -> out.append('\\')
                                '/' -> out.append('/')
                                'b' -> out.append('\b')
                                'f' -> out.append('\u000C')
                                'n' -> out.append('\n')
                                'r' -> out.append('\r')
                                't' -> out.append('\t')
                                'u' -> {
                                    if (index + 4 > text.length) throw Invalid()
                                    val hex = text.substring(index, index + 4)
                                    val code = hex.toIntOrNull(16) ?: throw Invalid()
                                    index += 4
                                    out.append(code.toChar())
                                }
                                else -> throw Invalid()
                            }
                        }
                        c.code < 0x20 -> throw Invalid()
                        else -> out.append(c)
                    }
                }
                throw Invalid()
            }

            private fun number(): StrictJson {
                val start = index
                if (index < text.length && text[index] == '-') index++
                if (index >= text.length) throw Invalid()
                if (text[index] == '0') {
                    index++
                } else {
                    if (text[index] !in '1'..'9') throw Invalid()
                    while (index < text.length && text[index] in '0'..'9') index++
                }
                var integer = true
                if (index < text.length && text[index] == '.') {
                    integer = false
                    index++
                    val digits = index
                    while (index < text.length && text[index] in '0'..'9') index++
                    if (index == digits) throw Invalid()
                }
                if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                    integer = false
                    index++
                    if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                    val digits = index
                    while (index < text.length && text[index] in '0'..'9') index++
                    if (index == digits) throw Invalid()
                }
                val lexeme = text.substring(start, index)
                if (integer) {
                    lexeme.toLongOrNull()?.let { return IntVal(it) }
                }
                val value = lexeme.toDoubleOrNull() ?: throw Invalid()
                if (!value.isFinite()) throw Invalid()
                return Num(value)
            }
        }
    }
}

/**
 * `pdsh-lan-pair-v1` codec (open-device.md §2.3.1): the phone emits
 * `{"v":1,"clientName":…,"pairSecret":…}` / `{"v":1,"pairSecret":…}` and decodes the closed
 * pending/denied/expired/approved/error response. No verification code exists.
 */
internal object OpenDeviceLanPair {
    const val MAX_REQUEST_BYTES: Int = 512
    const val MAX_POLL_BYTES: Int = 256
    const val PAIR_SECRET_HEX_LENGTH: Int = 32
    const val MAX_CLIENT_NAME_SCALARS: Int = 32

    data class Request(val clientName: String, val pairSecret: String)

    sealed interface Response {
        data class Pending(val expiresIn: Int?) : Response
        data object Denied : Response
        data object Expired : Response
        data class Approved(val enrollment: OpenDeviceEnrollment) : Response
        data class Error(val code: String, val message: String?) : Response
    }

    fun isValidPairSecret(value: String): Boolean =
        value.length == PAIR_SECRET_HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }

    fun isValidClientName(value: String): Boolean {
        if (value.isEmpty()) return false
        if (value.codePointCount(0, value.length) > MAX_CLIENT_NAME_SCALARS) return false
        return value.all { it.code >= 0x20 && it.code != 0x7F }
    }

    /** 128-bit CSPRNG secret, lowercase hex. */
    fun generatePairSecret(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun encodeRequest(clientName: String, pairSecret: String): ByteArray {
        require(isValidClientName(clientName)) { "invalid clientName" }
        require(isValidPairSecret(pairSecret)) { "invalid pairSecret" }
        return "{\"v\":1,\"clientName\":\"${escape(clientName)}\",\"pairSecret\":\"$pairSecret\"}"
            .toByteArray(Charsets.UTF_8)
    }

    fun encodePoll(pairSecret: String): ByteArray {
        require(isValidPairSecret(pairSecret)) { "invalid pairSecret" }
        return "{\"v\":1,\"pairSecret\":\"$pairSecret\"}".toByteArray(Charsets.UTF_8)
    }

    fun parseRequest(raw: String): Request {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) throw StrictJson.Invalid()
        val obj = strictObject(raw)
        if (obj.members.keys != setOf("v", "clientName", "pairSecret")) throw StrictJson.Invalid()
        if ((obj.members["v"] as? StrictJson.IntVal)?.value != 1L) throw StrictJson.Invalid()
        val clientName = (obj.members["clientName"] as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
        val pairSecret = (obj.members["pairSecret"] as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
        if (!isValidClientName(clientName) || !isValidPairSecret(pairSecret)) throw StrictJson.Invalid()
        return Request(clientName, pairSecret)
    }

    fun parsePoll(raw: String): String {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_POLL_BYTES) throw StrictJson.Invalid()
        val obj = strictObject(raw)
        if (obj.members.keys != setOf("v", "pairSecret")) throw StrictJson.Invalid()
        if ((obj.members["v"] as? StrictJson.IntVal)?.value != 1L) throw StrictJson.Invalid()
        val pairSecret = (obj.members["pairSecret"] as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
        if (!isValidPairSecret(pairSecret)) throw StrictJson.Invalid()
        return pairSecret
    }

    fun parseResponse(raw: String): Response {
        val obj = strictObject(raw)
        val ok = (obj.members["ok"] as? StrictJson.BoolVal)?.value ?: throw StrictJson.Invalid()
        if (ok) {
            val status = (obj.members["status"] as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
            when (status) {
                "pending", "denied", "expired" -> {
                    if (!obj.members.keys.all { it == "ok" || it == "status" || it == "expiresIn" }) {
                        throw StrictJson.Invalid()
                    }
                    val expiresIn = obj.members["expiresIn"]?.let { rawExpires ->
                        val seconds = (rawExpires as? StrictJson.IntVal)?.value ?: throw StrictJson.Invalid()
                        if (seconds !in 10L..300L) throw StrictJson.Invalid()
                        seconds.toInt()
                    }
                    return when (status) {
                        "denied" -> Response.Denied
                        "expired" -> Response.Expired
                        else -> Response.Pending(expiresIn)
                    }
                }
                "approved" -> {
                    if (obj.members.keys != setOf("ok", "status", "enrollment")) throw StrictJson.Invalid()
                    val enrollment = obj.members["enrollment"] as? StrictJson.Obj ?: throw StrictJson.Invalid()
                    val parsed = OpenDeviceEnrollment.parse(enrollment)
                        ?: throw StrictJson.Invalid()
                    return Response.Approved(parsed)
                }
                else -> throw StrictJson.Invalid()
            }
        }
        if (!obj.members.keys.all { it == "ok" || it == "code" || it == "message" }) throw StrictJson.Invalid()
        val code = (obj.members["code"] as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
        if (code !in setOf("bad_request", "unsupported_media_type", "pair_busy", "pair_not_found")) {
            throw StrictJson.Invalid()
        }
        val message = obj.members["message"]?.let { rawMessage ->
            val text = (rawMessage as? StrictJson.Str)?.value ?: throw StrictJson.Invalid()
            if (text.isEmpty() || text.length > 160) throw StrictJson.Invalid()
            text
        }
        return Response.Error(code, message)
    }

    private fun strictObject(raw: String): StrictJson.Obj =
        StrictJson.parse(raw) as? StrictJson.Obj ?: throw StrictJson.Invalid()

    /** RFC 8259 string escaping; the canonical encoder never reorders members. */
    private fun escape(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\b' -> out.append("\\b")
                ch == '\u000C' -> out.append("\\f")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch.code < 0x20 -> out.append("\\u%04x".format(ch.code))
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}
