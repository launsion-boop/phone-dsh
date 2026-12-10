// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.browser: URL security policy and configurable search engine.
package com.phonedsh.browser

import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

public class BrowserUrlValidationException(
    public val code: String,
    override val message: String,
) : Exception(message)

/**
 * Configurable search engine used by the built-in browser omnibar when the user
 * enters a search query instead of a URL. Shares the exact same locale default
 * and validation contract as Swift `BrowserSearchEngine`.
 */
public sealed class BrowserSearchEngine {
    public abstract val storedId: String
    public abstract val homeUrl: String

    public data object DuckDuckGo : BrowserSearchEngine() {
        override val storedId: String = "duckduckgo"
        override val homeUrl: String = "https://html.duckduckgo.com/html/"
    }

    public data object Wikipedia : BrowserSearchEngine() {
        override val storedId: String = "wikipedia"
        override val homeUrl: String = "https://en.wikipedia.org"
    }

    public data class Custom(val template: String) : BrowserSearchEngine() {
        override val storedId: String = "custom:$template"
        override val homeUrl: String
            get() {
                val sample = template.replace("{query}", "")
                return runCatching {
                    val uri = URI(sample)
                    val scheme = uri.scheme
                    val host = uri.host
                    if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) "$scheme://$host" else DuckDuckGo.homeUrl
                }.getOrDefault(DuckDuckGo.homeUrl)
            }
    }

    public fun searchUrl(query: String): String {
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        val raw = when (this) {
            DuckDuckGo -> "https://html.duckduckgo.com/html/?q=$encoded"
            Wikipedia -> "https://en.wikipedia.org/w/index.php?search=$encoded"
            is Custom -> {
                val trimmed = template.trim()
                if (trimmed.contains("{query}")) trimmed.replace("{query}", encoded) else "$trimmed$encoded"
            }
        }
        return BrowserUrlPolicy.validate(raw, allowAboutBlank = false)
    }

    public companion object {
        public const val STORAGE_KEY: String = "pdsh.browser.searchEngine"

        @Suppress("UNUSED_PARAMETER")
        public fun defaultForLocale(locale: Locale = Locale.getDefault()): BrowserSearchEngine = DuckDuckGo

        public fun fromStoredId(raw: String?): BrowserSearchEngine {
            val trimmed = raw?.trim().orEmpty()
            return when {
                trimmed.isEmpty() || trimmed == "duckduckgo" -> DuckDuckGo
                trimmed == "wikipedia" -> Wikipedia
                trimmed.startsWith("custom:") -> {
                    val template = trimmed.removePrefix("custom:").trim()
                    if (template.isNotEmpty()) Custom(template) else DuckDuckGo
                }
                else -> DuckDuckGo
            }
        }
    }
}

/**
 * Validates every URL entering the built-in browser (both MCP tool arguments and
 * WebView navigation delegates). Blocks non-HTTP(S) schemes and loopback/unspecified
 * hosts (including all IPv6 and IPv4-mapped/compatible spellings) so untrusted web
 * pages can never reach phoneDSH's loopback server.
 */
public object BrowserUrlPolicy {
    private val PASSWORD_TARGET_REGEX = Regex(
        """\[[^\]]*\btype\s*=\s*['"]?password['"]?[^\]]*\]""",
        RegexOption.IGNORE_CASE,
    )

    public fun validate(raw: String, allowAboutBlank: Boolean = false): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw BrowserUrlValidationException("blocked_url", "URL 不能为空。")
        }
        if (allowAboutBlank && trimmed.equals("about:blank", ignoreCase = true)) {
            return "about:blank"
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw BrowserUrlValidationException("blocked_url", "无效的 URL 格式。")
        }
        val scheme = uri.scheme?.lowercase()
            ?: throw BrowserUrlValidationException("blocked_url", "无效的 URL 格式。")
        if (scheme != "http" && scheme != "https") {
            throw BrowserUrlValidationException(
                "blocked_url",
                "内置浏览器不支持该协议：$scheme（仅允许 http / https）。",
            )
        }
        val host = extractHost(uri)
            ?: throw BrowserUrlValidationException("blocked_url", "无效的 URL 格式。")
        if (isBlockedHost(host)) {
            throw BrowserUrlValidationException(
                "blocked_url",
                "安全限制：内置浏览器禁止访问本机或回环地址（$host）。",
            )
        }
        return uri.toASCIIString()
    }

    /**
     * Validates a `browser_fetch` URL: allows relative paths (`/api/items`) against
     * the current page origin, or an explicit validated `http(s)` URL.
     */
    public fun validateFetchUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw BrowserUrlValidationException("blocked_url", "URL 不能为空。")
        }
        if (trimmed.startsWith("//")) {
            return validate("https:$trimmed", allowAboutBlank = false)
        }
        val lower = trimmed.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return validate(trimmed, allowAboutBlank = false)
        }
        val colon = lower.indexOf(':')
        if (colon > 0 && !lower.substring(0, colon).contains('/')) {
            throw BrowserUrlValidationException(
                "blocked_url",
                "内置浏览器不支持该协议：${lower.substring(0, colon)}（仅允许 http / https）。",
            )
        }
        return trimmed
    }

    /** Normalizes interactive user omnibar input (URLs, bare domains, or search queries). */
    public fun normalizeUserInput(
        raw: String,
        searchEngine: BrowserSearchEngine = BrowserSearchEngine.defaultForLocale(),
    ): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw BrowserUrlValidationException("blocked_url", "URL 不能为空。")
        }
        if (trimmed.equals("about:blank", ignoreCase = true)) {
            return "about:blank"
        }
        if (trimmed.contains("://")) {
            return validate(trimmed, allowAboutBlank = false)
        }
        val lower = trimmed.lowercase()
        for (bad in listOf("javascript:", "file:", "data:", "content:", "intent:")) {
            if (lower.startsWith(bad)) {
                throw BrowserUrlValidationException(
                    "blocked_url",
                    "内置浏览器不支持该协议：${bad.removeSuffix(":")}（仅允许 http / https）。",
                )
            }
        }
        val hasSpace = trimmed.any { it.isWhitespace() }
        if (!hasSpace && trimmed.contains('.')) {
            return validate("https://$trimmed", allowAboutBlank = false)
        }
        return searchEngine.searchUrl(trimmed)
    }

    /**
     * Returns true if [target] explicitly selects an `input[type=password]` field.
     * Complements the in-page DOM guard inside `BrowserAutomationScripts.fill`.
     */
    public fun isPasswordTargetSelector(target: String?): Boolean {
        val trimmed = target?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return PASSWORD_TARGET_REGEX.containsMatchIn(trimmed)
    }

    public fun isBlockedHost(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase()
        val startsBracket = host.startsWith("[")
        val endsBracket = host.endsWith("]")
        if (startsBracket || endsBracket) {
            if (!startsBracket || !endsBracket || host.length < 2) return true
            host = host.substring(1, host.length - 1)
        }
        val pct = host.indexOf('%')
        if (pct >= 0) host = host.substring(0, pct)
        while (host.endsWith(".")) host = host.dropLast(1)
        if (host.isEmpty()) return true
        if (host == "localhost" || host.endsWith(".localhost") || host == "localhost.localdomain") {
            return true
        }
        if (host.contains(':')) {
            return isBlockedIpv6Literal(host)
        }
        return isBlockedIpv4Literal(host)
    }

    /**
     * Checks a resolved [InetAddress] for loopback or unspecified targets (used to
     * defend against DNS rebinding in Android `WebViewClient.shouldInterceptRequest`).
     */
    public fun isBlockedAddress(address: InetAddress): Boolean =
        isBlockedAddressBytes(address.address)

    /**
     * Parses any host containing `:` strictly as an IPv6 literal via `InetAddress.getByName("[$host]")`
     * (bracketed literals never perform DNS resolution on JVM/Android).
     * Blocks unspecified, loopback, IPv4-mapped/compatible loopback/unspecified, and ANY unparsable literal.
     */
    private fun isBlockedIpv6Literal(host: String): Boolean {
        if (host.isEmpty() || !host.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) {
            return true
        }
        val bytes = try {
            InetAddress.getByName("[$host]").address
        } catch (_: Exception) {
            return true
        }
        return isBlockedAddressBytes(bytes)
    }

    private fun isBlockedAddressBytes(bytes: ByteArray): Boolean {
        return when (bytes.size) {
            4 -> {
                // Note: JVM returns Inet4Address (4 bytes) when parsing IPv4-mapped IPv6 literals like `::ffff:127.0.0.1` or `::ffff:0:0`.
                val b0 = bytes[0].toInt() and 0xFF
                val allZero = bytes.all { it.toInt() == 0 }
                b0 == 127 || allZero
            }
            16 -> {
                val allZero = bytes.all { it.toInt() == 0 }
                val isLoopback = (0 until 15).all { bytes[it].toInt() == 0 } && (bytes[15].toInt() and 0xFF) == 1
                val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
                val isIpv4Compatible = (0 until 12).all { bytes[it].toInt() == 0 }
                when {
                    allZero || isLoopback -> true
                    isIpv4Mapped || isIpv4Compatible -> {
                        val b0 = bytes[12].toInt() and 0xFF
                        val allZeroV4 = bytes[12].toInt() == 0 && bytes[13].toInt() == 0 &&
                            bytes[14].toInt() == 0 && bytes[15].toInt() == 0
                        b0 == 127 || allZeroV4
                    }
                    else -> false
                }
            }
            else -> true
        }
    }

    private fun extractHost(uri: URI): String? {
        uri.host?.takeIf { it.isNotBlank() }?.let { return it }
        val auth = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
        val noUser = auth.substringAfterLast('@')
        return if (noUser.startsWith("[")) {
            val end = noUser.indexOf(']')
            if (end > 0) noUser.substring(0, end + 1) else null
        } else {
            noUser.substringBefore(':').takeIf { it.isNotBlank() }
        }
    }

    private fun isBlockedIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size !in 1..4) return false
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val s = parts[i]
            if (s.isEmpty()) return false
            val parsed = when {
                s.startsWith("0x") -> s.drop(2).toLongOrNull(16)
                s.startsWith("0") && s.length > 1 -> s.drop(1).toLongOrNull(8)
                else -> s.toLongOrNull(10)
            } ?: return false
            if (parsed < 0) return false
            nums[i] = parsed
        }
        val ipv4: Long = when (nums.size) {
            1 -> {
                if (nums[0] > 0xFFFFFFFFL) return false
                nums[0]
            }
            2 -> {
                if (nums[0] > 0xFFL || nums[1] > 0xFFFFFFL) return false
                (nums[0] shl 24) or nums[1]
            }
            3 -> {
                if (nums[0] > 0xFFL || nums[1] > 0xFFL || nums[2] > 0xFFFFL) return false
                (nums[0] shl 24) or (nums[1] shl 16) or nums[2]
            }
            4 -> {
                if (nums.any { it > 0xFFL }) return false
                (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
            }
            else -> return false
        }
        val firstOctet = (ipv4 ushr 24) and 0xFFL
        return firstOctet == 127L || ipv4 == 0L
    }
}
