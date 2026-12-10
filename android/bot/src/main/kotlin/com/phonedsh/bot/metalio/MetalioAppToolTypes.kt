// SPDX-License-Identifier: MIT
package com.phonedsh.bot.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.devicebot.DeviceBotKey
import java.net.URI
import java.util.Locale

/**
 * P26 host tools of `metalio-elf-app-v1` (`spec/device/v1/metalio-elf-app.md` §4).
 * `:bot` depends on neither the Android firmware builder nor the app's HTTP/WS uploader:
 * every device and build effect is injected into [MetalioAppToolHost] through lambdas.
 */
public object MetalioAppToolNames {
    public const val CONNECT: String = "MetalioConnect"
    public const val BUILD: String = "MetalioAppBuild"
    public const val LIST: String = "MetalioAppList"
    public const val INSTALL: String = "MetalioAppInstall"
    public const val REMOVE: String = "MetalioAppRemove"
    public val ALL: List<String> = listOf(CONNECT, BUILD, LIST, INSTALL, REMOVE)

    public fun handles(name: String): Boolean = ALL.contains(name)
}

/** §1–§2: binding key and strict LAN IPv4 / open-device-v1 enrollment / app metadata validators. */
public object MetalioAppBinding {
    public const val KEY: String = DeviceBotKey.METALIO
    public const val DEFAULT_HOTSPOT_HOST: String = "192.168.4.1"
    public const val MAX_SOURCE_BYTES: Int = 262_144
    public const val MAX_ICON_PBM_BYTES: Int = 32_768
    public const val MAX_APP_NAME_LENGTH: Int = 40
    public const val MAX_INSTALLED_NAME_LENGTH: Int = 72
    public const val MAX_APP_ID_LENGTH: Int = 48
    public const val MAX_ENROLLMENT_JSON_BYTES: Int = 512
    public const val MIN_ENROLLMENT_TOKEN_BYTES: Int = 32
    public const val MAX_ENROLLMENT_TOKEN_BYTES: Int = 128
    public const val MAX_ENROLLMENT_PINS: Int = 2

    private val FORBIDDEN_NAME_CHARS: Set<Char> = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    public fun matches(candidate: String): Boolean = DeviceBotKey.isMetalioKey(candidate)

    public fun isPrivateLANIPv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
            if (part.length > 1 && part[0] == '0') return false
            val v = part.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val a = octets[0]; val b = octets[1]
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    public fun normalizeTransferHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (isPrivateLANIPv4(trimmed)) return trimmed
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!"http".equals(uri.scheme, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != 80) return null
        val host = uri.host ?: return null
        return if (isPrivateLANIPv4(host)) host else null
    }

    /**
     * `spec/device/v1/lan-mcp.md` `lan-names-v2` hostname canonicalizer (`canon(t)`).
     * Rejects non-ASCII, empty/overlong labels, leading/trailing hyphens, `xn--` A-labels,
     * and numeric or `0x` hex final labels (including IPv4 literals).
     */
    public fun canonicalLANHostname(value: String): String? {
        val rawBytes = value.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > 254 || rawBytes.any { (it.toInt() and 0xFF) >= 0x80 }) return null
        val stripped = if (value.endsWith('.')) value.dropLast(1) else value
        if (stripped.isEmpty() || stripped.length > 253) return null
        val host = buildString(stripped.length) {
            for (c in stripped) {
                append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
            }
        }
        val labels = host.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (!isAsciiAlphaNum(label.first()) || !isAsciiAlphaNum(label.last())) return null
            for (c in label) {
                if (!isAsciiAlphaNum(c) && c != '-') return null
            }
            if (label.startsWith("xn--")) return null
        }
        val finalLabel = labels.last()
        val allDecimal = finalLabel.all { it in '0'..'9' }
        val isHex = finalLabel.startsWith("0x") &&
            finalLabel.drop(2).all { (it in '0'..'9') || (it in 'a'..'f') }
        if (allDecimal || isHex) return null
        return host
    }

    // The enrollment parser and the `pdsh-lan-pair-v1` codec live in `:app`
    // (`OpenDeviceEnrollment.parse` / `OpenDeviceLanPair`). This module only carries the value
    // types and the Bot-key/transport resolution the host closures use.

    private fun isAsciiAlphaNum(c: Char): Boolean = (c in '0'..'9') || (c in 'a'..'z')

    public fun isValidAppId(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_APP_ID_LENGTH) return false
        val first = bytes[0].toInt() and 0xFF
        if (first !in 97..122) return false
        return bytes.all { b ->
            val v = b.toInt() and 0xFF
            (v in 97..122) || (v in 48..57) || v == 95 || v == 45
        }
    }

    public fun isValidVersion(value: String): Boolean {
        if (value.toByteArray(Charsets.UTF_8).size > 20) return false
        val parts = value.split('.')
        if (parts.size != 3) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 6 || !part.all { it in '0'..'9' }) return false
            if (part.length > 1 && part[0] == '0') return false
        }
        return true
    }

    public fun isValidAppName(value: String, maxBytes: Int = MAX_APP_NAME_LENGTH): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > maxBytes) return false
        if (trimmed.startsWith('.') || trimmed.endsWith('.')) return false
        for (ch in trimmed) {
            if (ch.code < 0x20 || ch.code == 0x7F || ch in FORBIDDEN_NAME_CHARS) return false
        }
        return true
    }

    public fun isValidSha256(value: String): Boolean {
        if (value.length != 64) return false
        val lower = value.lowercase(Locale.ROOT)
        return lower == value && value.all { (it in '0'..'9') || (it in 'a'..'f') }
    }
}

public enum class MetalioTransportMode(public val wire: String) {
    STOCK("stock"),
    OPEN_DEVICE("open-device-v1"),
}

/**
 * Validated `pdsh-enroll-v1` enrollment bundle for `open-device-v1` pinned LAN HTTPS.
 * [toString] always redacts [token].
 */
public data class MetalioEnrollmentBundle(
    public val version: Int = 1,
    public val url: String,
    public val host: String,
    public val port: Int,
    public val pins: List<String>,
    public val token: String,
) {
    /** Canonical `https://<host>[:port]` origin (omits `:443`). */
    public val baseOrigin: String
        get() = if (port == 443) "https://$host" else "https://$host:$port"

    override fun toString(): String =
        "MetalioEnrollmentBundle(v=$version, url=$url, pins=${pins.size}, token=<redacted>)"
}

public data class MetalioInstalledApp(
    public val name: String,
    public val isDirectory: Boolean = true,
    public val sizeBytes: Long = 0L,
)

public data class MetalioDeviceSnapshot(
    public val host: String,
    public val sdMounted: Boolean,
    public val totalBytes: Long,
    public val freeBytes: Long,
    public val apps: List<MetalioInstalledApp>,
    public val transport: MetalioTransportMode = MetalioTransportMode.STOCK,
)

public data class MetalioConnectRequest(
    public val host: String? = null,
)

public sealed interface MetalioConnectOutcome {
    public data class Connected(public val snapshot: MetalioDeviceSnapshot) : MetalioConnectOutcome
    public data class Failed(public val code: String, public val message: String) : MetalioConnectOutcome
}

public data class MetalioBuildRequest(
    public val source: String?,
    public val iconPbm: String? = null,
)

public data class MetalioBuildInfo(
    public val elfSha256: String,
    public val bytes: Int,
    public val compileMs: Int,
    public val linkMs: Int,
    public val totalMs: Int,
)

public sealed interface MetalioBuildOutcome {
    public data class Built(public val info: MetalioBuildInfo) : MetalioBuildOutcome
    public data object Busy : MetalioBuildOutcome
    public data class Failed(public val code: String, public val message: String) : MetalioBuildOutcome
}

public sealed interface MetalioListOutcome {
    public data class Loaded(public val snapshot: MetalioDeviceSnapshot) : MetalioListOutcome
    public data object NotConnected : MetalioListOutcome
    public data class Failed(public val code: String, public val message: String) : MetalioListOutcome
}

public data class MetalioCachedBuild(
    public val elfSha256: String,
    public val bytes: Int,
)

public data class MetalioInstallRequest(
    public val elfSha256: String,
    public val appId: String,
    public val name: String,
    public val nameEn: String,
    public val version: String,
    public val description: String,
)

public sealed interface MetalioInstallOutcome {
    public data class Installed(
        public val host: String,
        public val name: String,
        public val appId: String,
        public val bytes: Int,
        public val elapsedMs: Int,
    ) : MetalioInstallOutcome
    public data object NotConnected : MetalioInstallOutcome
    public data object NoBuild : MetalioInstallOutcome
    public data class Failed(public val code: String, public val message: String) : MetalioInstallOutcome
}

public data class MetalioRemoveRequest(
    public val name: String,
)

public sealed interface MetalioRemoveOutcome {
    public data class Removed(
        public val host: String,
        public val name: String,
        public val deletedCount: Int,
    ) : MetalioRemoveOutcome
    public data object NotConnected : MetalioRemoveOutcome
    public data class Failed(public val code: String, public val message: String) : MetalioRemoveOutcome
}
