// phone-dsh — :dsh / com.phonedsh.dsh.host: P19 phone.* envelope and pure-Kotlin SPI.
// SPDX-License-Identifier: MIT
//
// Keeps `:dsh` strictly free of Android SDK imports while defining the P19
// `{ok, tool, egress, scope, data, nextCursor, truncated}` response envelope,
// the 256 KiB UTF-8 byte ceiling, strict argument parsers, and the
// [PhoneCapabilityDispatcher] seam implemented by `:app`.

package com.phonedsh.dsh.host

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Pure-Kotlin dispatch seam for native `phone.*` host capabilities.
 *
 * `:app` provides the real implementation backed by Android frameworks and the
 * dual gate (`PhoneCapabilityToggleStore` + OS permissions) and injects it into
 * [HostExec.defaultTools]. `:dsh` stays testable on the plain host JVM.
 */
interface PhoneCapabilityDispatcher {
    /**
     * Normalized subcommand names supported by this dispatcher (without the
     * `"phone."` prefix, e.g. `"device.status"`, `"clipboard.read"`).
     * Must never include `"ubuntu"`.
     */
    val supportedTools: Set<String>

    /**
     * Executes [tool] with [argumentsJson] (a JSON object string) and returns
     * a P19 JSON envelope string whose UTF-8 size does not exceed
     * [PhoneToolEnvelope.MAXIMUM_BYTES].
     */
    suspend fun dispatch(tool: String, argumentsJson: String): String
}

/** Structured payload returned by a native `phone.*` handler before envelope wrapping. */
data class PhoneToolPayload(
    val data: JSONObject,
    val nextCursor: Any? = null,
    val truncated: Boolean = false,
    val scope: String = "granted",
    val egress: Boolean = true,
)

/** Result of UTF-8 byte-bounded truncation on a Unicode code point boundary. */
data class Utf8TruncatedText(
    val text: String,
    val originalBytes: Int,
    val returnedBytes: Int,
    val truncated: Boolean,
)

/** Structured P19 failure codes matching the iOS `PhoneToolError` vocabulary. */
sealed class PhoneToolError {
    data class InvalidArguments(val detail: String) : PhoneToolError()

    data class CapabilityDisabled(
        val capabilityId: String,
        val capabilityTitle: String,
    ) : PhoneToolError()

    data class PermissionRequired(
        val capabilityId: String,
        val capabilityTitle: String,
    ) : PhoneToolError()

    data class PermissionDenied(
        val capabilityId: String,
        val capabilityTitle: String,
    ) : PhoneToolError()

    data class Unavailable(
        val capabilityId: String?,
        val detail: String,
    ) : PhoneToolError()

    data class UnknownTool(val toolName: String) : PhoneToolError()

    data object ResultTooLarge : PhoneToolError()

    data class NoData(val detail: String) : PhoneToolError()

    data object Cancelled : PhoneToolError()
}

/** Exception carrying a structured [PhoneToolError] across provider boundaries. */
class PhoneToolException(
    val error: PhoneToolError,
) : Exception(error.toString())

/**
 * P19 `phone.*` envelope serializer, 256 KiB UTF-8 guard, and strict JSON
 * argument parser. Pure Kotlin/JVM (no `android.*` dependencies).
 */
object PhoneToolEnvelope {
    /** Hard UTF-8 byte cap for every returned P19 envelope (256 KiB). */
    const val MAXIMUM_BYTES: Int = 256 * 1024

    /** Maximum length of `tool` reflected in a failure envelope. */
    const val MAX_ERROR_TOOL_CHARS: Int = 64

    /** Maximum length of `error.message` in a failure envelope. */
    const val MAX_ERROR_MESSAGE_CHARS: Int = 512

    /** Android settings scheme token mirroring iOS `UIApplication.openSettingsURLString`. */
    const val SETTINGS_URL: String = "app-settings:"

    const val CODE_INVALID_ARGUMENTS: String = "invalid_arguments"
    const val CODE_CAPABILITY_DISABLED: String = "capability_disabled"
    const val CODE_PERMISSION_REQUIRED: String = "permission_required"
    const val CODE_PERMISSION_DENIED: String = "permission_denied"
    const val CODE_UNAVAILABLE: String = "unavailable"
    const val CODE_UNKNOWN_TOOL: String = "unknown_tool"
    const val CODE_RESULT_TOO_LARGE: String = "result_too_large"
    const val CODE_NO_DATA: String = "no_data"
    const val CODE_CANCELLED: String = "cancelled"

    /** Serializes a [PhoneToolPayload] into a P19 success envelope, enforcing [MAXIMUM_BYTES]. */
    fun success(tool: String, payload: PhoneToolPayload): String = success(
        tool = tool,
        data = payload.data,
        scope = payload.scope,
        egress = payload.egress,
        nextCursor = payload.nextCursor,
        truncated = payload.truncated,
    )

    /**
     * Serializes a P19 success envelope and throws [PhoneToolException] with
     * [PhoneToolError.ResultTooLarge] if its UTF-8 encoding exceeds [MAXIMUM_BYTES].
     */
    fun success(
        tool: String,
        data: JSONObject,
        scope: String = "granted",
        egress: Boolean = true,
        nextCursor: Any? = null,
        truncated: Boolean = false,
    ): String {
        val envelope = JSONObject()
            .put("ok", true)
            .put("tool", tool)
            .put("egress", if (egress) "model" else "none")
            .put("scope", scope)
            .put("data", data)
            .put("nextCursor", nextCursor ?: JSONObject.NULL)
            .put("truncated", truncated)
            .toString()
        if (utf8ByteSize(envelope) > MAXIMUM_BYTES) {
            throw PhoneToolException(PhoneToolError.ResultTooLarge)
        }
        return envelope
    }

    /**
     * Serializes a P19 failure envelope, bounding [tool] and `message` so the
     * error envelope itself can never exceed [MAXIMUM_BYTES].
     */
    fun failure(tool: String, error: PhoneToolError): String {
        val safeTool = boundChars(tool, MAX_ERROR_TOOL_CHARS)
        val code: String
        val rawMessage: String
        var capability: String? = null
        var settingsUrl: String? = null
        var retryable = false

        when (error) {
            is PhoneToolError.InvalidArguments -> {
                code = CODE_INVALID_ARGUMENTS
                rawMessage = "参数无效：${error.detail}"
            }

            is PhoneToolError.CapabilityDisabled -> {
                code = CODE_CAPABILITY_DISABLED
                rawMessage = "${error.capabilityTitle}的应用内开关已关闭"
                capability = error.capabilityId
            }

            is PhoneToolError.PermissionRequired -> {
                code = CODE_PERMISSION_REQUIRED
                rawMessage = "请先在手机权限中心明确授权${error.capabilityTitle}"
                capability = error.capabilityId
            }

            is PhoneToolError.PermissionDenied -> {
                code = CODE_PERMISSION_DENIED
                rawMessage = "${error.capabilityTitle}权限已拒绝或受系统限制，请前往系统设置处理"
                capability = error.capabilityId
                settingsUrl = SETTINGS_URL
            }

            is PhoneToolError.Unavailable -> {
                code = CODE_UNAVAILABLE
                rawMessage = error.detail
                capability = error.capabilityId
            }

            is PhoneToolError.UnknownTool -> {
                code = CODE_UNKNOWN_TOOL
                rawMessage = "不支持的工具：${boundChars(error.toolName, MAX_ERROR_TOOL_CHARS)}"
            }

            PhoneToolError.ResultTooLarge -> {
                code = CODE_RESULT_TOO_LARGE
                rawMessage = "返回内容超过 256 KiB，请缩小范围或减少 limit"
                retryable = true
            }

            is PhoneToolError.NoData -> {
                code = CODE_NO_DATA
                rawMessage = error.detail
            }

            PhoneToolError.Cancelled -> {
                code = CODE_CANCELLED
                rawMessage = "操作已取消"
            }
        }

        val errorObj = JSONObject()
            .put("code", code)
            .put("message", boundChars(rawMessage, MAX_ERROR_MESSAGE_CHARS))
            .put("capability", capability ?: JSONObject.NULL)
            .put("settings_url", settingsUrl ?: JSONObject.NULL)
            .put("retryable", retryable)

        return JSONObject()
            .put("ok", false)
            .put("tool", safeTool)
            .put("error", errorObj)
            .toString()
    }

    /**
     * Secondary guard enforcing [MAXIMUM_BYTES] (UTF-8) on an already-serialized
     * envelope. Replaces any oversized payload with a [PhoneToolError.ResultTooLarge]
     * failure envelope.
     */
    fun enforceSizeLimit(tool: String, envelopeJson: String): String {
        if (utf8ByteSize(envelopeJson) > MAXIMUM_BYTES) {
            return failure(tool, PhoneToolError.ResultTooLarge)
        }
        return envelopeJson
    }

    /** Exact UTF-8 byte count of [text]. */
    fun utf8ByteSize(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Parses a JSON object argument string; blank input defaults to `{}`. */
    fun parseArguments(argumentsJson: String): JSONObject {
        val trimmed = argumentsJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        if (!trimmed.startsWith("{")) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("需要 JSON object"))
        }
        return try {
            JSONObject(trimmed)
        } catch (_: JSONException) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("需要有效的 JSON object"))
        }
    }

    /** Reads a non-empty string field within `1..limit` characters. */
    fun text(
        obj: JSONObject,
        key: String,
        required: Boolean = true,
        limit: Int = 4000,
    ): String? {
        if (!obj.has(key) || obj.isNull(key)) {
            if (required) {
                throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 $key"))
            }
            return null
        }
        val raw = obj.opt(key)
        if (raw !is String || raw.isEmpty() || raw.length > limit) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("$key 必须是 1...$limit 字符的字符串"))
        }
        return raw
    }

    /**
     * Reads a strict integer field within `minimum..maximum`.
     * Rejects booleans, strings, and non-integral floating-point numbers.
     */
    fun integer(
        obj: JSONObject,
        key: String,
        default: Int? = null,
        minimum: Int = 0,
        maximum: Int = 100,
    ): Int {
        if (!obj.has(key) || obj.isNull(key)) {
            if (default != null) return default
            throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 $key"))
        }
        val raw = obj.opt(key)
        val parsed: Long = when (raw) {
            is Byte -> raw.toLong()
            is Short -> raw.toLong()
            is Int -> raw.toLong()
            is Long -> raw
            is Number -> {
                val asDouble = raw.toDouble()
                if (!asDouble.isFinite() || asDouble != kotlin.math.truncate(asDouble) ||
                    asDouble < Int.MIN_VALUE.toDouble() || asDouble > Int.MAX_VALUE.toDouble()
                ) {
                    throw PhoneToolException(PhoneToolError.InvalidArguments("$key 必须是整数"))
                }
                asDouble.toLong()
            }

            else -> throw PhoneToolException(PhoneToolError.InvalidArguments("$key 必须是整数"))
        }
        if (parsed < minimum.toLong() || parsed > maximum.toLong()) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("$key 超出 $minimum...$maximum"))
        }
        return parsed.toInt()
    }

    /** Reads a strict boolean field; rejects strings and numbers. */
    fun flag(
        obj: JSONObject,
        key: String,
        default: Boolean = false,
    ): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return default
        val raw = obj.opt(key)
        if (raw !is Boolean) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("$key 必须是布尔值"))
        }
        return raw
    }

    /** Enforces explicit `confirmed=true` for write operations. */
    fun requireConfirmation(obj: JSONObject) {
        if (!flag(obj, "confirmed", default = false)) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("写操作必须显式 confirmed=true"))
        }
    }

    /** Formats UTC epoch milliseconds as an ISO-8601 instant string. */
    fun iso8601(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()

    /**
     * Parses a timezone-aware ISO-8601 timestamp into epoch milliseconds.
     * Supports an optional [alias] key and [defaultEpochMillis] when absent.
     */
    fun parseDateEpochMillis(
        obj: JSONObject,
        key: String,
        alias: String? = null,
        defaultEpochMillis: Long? = null,
    ): Long {
        val selectedKey = if ((!obj.has(key) || obj.isNull(key)) && alias != null && obj.has(alias) && !obj.isNull(alias)) {
            alias
        } else {
            key
        }
        if (!obj.has(selectedKey) || obj.isNull(selectedKey)) {
            if (defaultEpochMillis != null) return defaultEpochMillis
            throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 $selectedKey"))
        }
        val raw = text(obj, selectedKey, required = true, limit = 64)
            ?: throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 $selectedKey"))
        return try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                Instant.parse(raw).toEpochMilli()
            } catch (_: DateTimeParseException) {
                throw PhoneToolException(PhoneToolError.InvalidArguments("$key 需要带时区的 ISO8601"))
            }
        }
    }

    /** Reads an optional string array field bounded to [maxItems] items. */
    fun stringList(
        obj: JSONObject,
        key: String,
        maxItems: Int = 20,
        itemLimit: Int = 200,
    ): List<String>? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        if (raw !is JSONArray) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("$key 必须是字符串数组"))
        }
        if (raw.length() > maxItems) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("$key 最多 $maxItems 项"))
        }
        val items = ArrayList<String>(raw.length())
        for (i in 0 until raw.length()) {
            val item = raw.opt(i)
            if (item !is String || item.isEmpty() || item.length > itemLimit) {
                throw PhoneToolException(PhoneToolError.InvalidArguments("$key 的每一项必须是 1...$itemLimit 字符的字符串"))
            }
            items.add(item)
        }
        return items
    }

    /**
     * Truncates [input] so its UTF-8 encoding is at most [maxBytes], splitting
     * strictly on Unicode code point boundaries so multi-byte characters and
     * surrogate pairs never produce U+FFFD replacement characters.
     */
    fun truncateUtf8ByCodePoint(input: String, maxBytes: Int): Utf8TruncatedText {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        val originalBytes = utf8ByteSize(input)
        if (originalBytes <= maxBytes) {
            return Utf8TruncatedText(
                text = input,
                originalBytes = originalBytes,
                returnedBytes = originalBytes,
                truncated = false,
            )
        }
        val sb = StringBuilder()
        var usedBytes = 0
        var index = 0
        while (index < input.length) {
            val cp = input.codePointAt(index)
            val charCount = Character.charCount(cp)
            val cpBytes = utf8CodePointBytes(cp)
            if (usedBytes + cpBytes > maxBytes) break
            sb.appendCodePoint(cp)
            usedBytes += cpBytes
            index += charCount
        }
        return Utf8TruncatedText(
            text = sb.toString(),
            originalBytes = originalBytes,
            returnedBytes = usedBytes,
            truncated = true,
        )
    }

    private fun utf8CodePointBytes(cp: Int): Int = when {
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }

    private fun boundChars(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        // Avoid splitting a surrogate pair at the cutoff boundary.
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(value[end - 1])) {
            end -= 1
        }
        return value.substring(0, end)
    }
}
