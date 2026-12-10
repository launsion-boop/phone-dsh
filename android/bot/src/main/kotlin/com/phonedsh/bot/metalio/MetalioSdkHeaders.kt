// SPDX-License-Identifier: MIT
package com.phonedsh.bot.metalio

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue

/**
 * Extracts the official Metalio E-Ink 4 Plus C SDK headers (`app_api.h`, `app_util.h`, `decimal.h`)
 * from the single-source-of-truth `examples/probe-app/FirmwareBuilder/metalio-sdk.js` bundle so they
 * can be materialized into each `metalio:`-bound Bot's workspace (`./imports/sdk/`).
 */
public object MetalioSdkHeaders {
    /** Relative subdirectory inside `<botRoot>` produced by `phone/importCommit` (`entryName = "sdk"`). */
    public const val WORKSPACE_SUBDIR: String = "imports/sdk"

    /** Entry name passed to `phone/importBegin`. */
    public const val IMPORT_ENTRY_NAME: String = "sdk"

    /** Ordered mapping from keys inside `METALIO_SDK_FILES` to materialized filenames. */
    public val SOURCE_TO_FILENAME: Map<String, String> = linkedMapOf(
        "/sdk/app_api.h" to "app_api.h",
        "/common/app_util.h" to "app_util.h",
        "/common/decimal.h" to "decimal.h",
    )

    private const val EXPORT_MARKER: String = "export const METALIO_SDK_FILES"

    /**
     * Parses `METALIO_SDK_FILES` from `metalio-sdk.js` and returns an ordered map of
     * `filename -> UTF-8 source text` for `app_api.h`, `app_util.h`, and `decimal.h`.
     */
    public fun parseFromJs(jsSource: String): Map<String, String> {
        val markerIdx = jsSource.indexOf(EXPORT_MARKER)
        require(markerIdx >= 0) { "metalio-sdk.js is missing '$EXPORT_MARKER'" }
        val openBrace = jsSource.indexOf('{', markerIdx + EXPORT_MARKER.length)
        require(openBrace >= 0) { "metalio-sdk.js is missing opening '{' for METALIO_SDK_FILES" }
        val closeBrace = findMatchingObjectEnd(jsSource, openBrace)
        require(closeBrace > openBrace) { "metalio-sdk.js has unterminated METALIO_SDK_FILES object" }
        val jsonLiteral = jsSource.substring(openBrace, closeBrace + 1)
        val parsed = JsonValue.parse(jsonLiteral) as? JsonObject
            ?: throw IllegalArgumentException("METALIO_SDK_FILES did not parse as a JSON object")
        val out = LinkedHashMap<String, String>(SOURCE_TO_FILENAME.size)
        for ((jsKey, fileName) in SOURCE_TO_FILENAME) {
            val content = (parsed.members[jsKey] as? JsonString)?.value
                ?: throw IllegalArgumentException("METALIO_SDK_FILES missing required key '$jsKey'")
            require(content.isNotBlank()) { "METALIO_SDK_FILES entry '$jsKey' is blank" }
            out[fileName] = content
        }
        return out
    }

    private fun findMatchingObjectEnd(text: String, openIndex: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        var i = openIndex
        while (i < text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth += 1
                    '}' -> {
                        depth -= 1
                        if (depth == 0) return i
                    }
                }
            }
            i += 1
        }
        return -1
    }
}
