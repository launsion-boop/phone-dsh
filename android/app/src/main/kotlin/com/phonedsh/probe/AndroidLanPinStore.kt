// phone-dsh — :app: per-device LAN MCP SPKI SHA-256 pin store, TrustManager, and MCP persistence.
// SPDX-License-Identifier: MIT
//
// Android half of `Sources/PhoneDSHLAN/LANCertificatePinStore.swift` under
// `spec/device/v1/lan-mcp.md` (`lan-names-v2` + TLS trust model).
//
// Security invariants:
//   * TLS pinning NEVER degrades to TrustAll. Unpinned endpoints delegate to
//     the platform system X509TrustManager; pinned endpoints require a matching
//     leaf DER SPKI SHA-256 pin, valid time window, exact SAN dNSName match
//     (no wildcards, no Subject CN), serverAuth EKU if EKU is present, and
//     TLS 1.2+ only.
//   * Hostname canonicalization follows `lan-names-v2` byte-for-byte (rejects
//     `xn--` A-labels, non-ASCII, IP literals, numeric/hex final labels).
//   * Bearer credentials live solely in `SecureStore`, never in JSON, logs, or
//     exceptions. `forget(url)` deletes the SecureStore credential FIRST and
//     refuses to delete the pin record if credential removal fails.

package com.phonedsh.probe

import android.content.Context
import android.util.Log
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.LanCandidateFact
import com.phonedsh.ui.page.MCPHeaderDraft
import com.phonedsh.ui.page.MCPServerDraft
import com.phonedsh.ui.page.MCPTransport
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Base64
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking

/** Canonical LAN MCP endpoint (`https://<host>[:port]/mcp`). */
internal data class LanCanonicalEndpoint(
    val host: String,
    val port: Int,
) {
    val canonicalUrl: String
        get() = if (port == 443) "https://$host/mcp" else "https://$host:$port/mcp"

    val key: String
        get() = "$host:$port"
}

/** Non-secret diagnostic codes matching `spec/device/v1/lan-mcp.md`. */
internal enum class LanPinDiagnostic(val code: String) {
    TLS_HOSTNAME_INVALID("tls_hostname_invalid"),
    TLS_CHAIN_MISSING("tls_chain_missing"),
    TLS_CERTIFICATE_EXPIRED("tls_certificate_expired"),
    TLS_NAME_MISMATCH("tls_name_mismatch"),
    TLS_EKU_INVALID("tls_eku_invalid"),
    TLS_PIN_MISMATCH("tls_pin_mismatch"),
}

/** Typed certificate exception carrying a non-secret [diagnostic] code. */
internal class LanPinCertificateException(
    val diagnostic: LanPinDiagnostic,
    message: String = diagnostic.code,
    cause: Throwable? = null,
) : CertificateException(message, cause)

/** RFC 7469 `pin-sha256` (`sha256/<44-char RFC 4648 §4 padded Base64>`). */
internal data class LanCertificatePin(val value: String) {
    companion object {
        const val PREFIX: String = "sha256/"
        const val ENCODED_LENGTH: Int = 44
        const val DIGEST_BYTES: Int = 32

        fun parse(raw: String): LanCertificatePin? {
            if (!raw.startsWith(PREFIX)) return null
            val encoded = raw.substring(PREFIX.length)
            if (encoded.length != ENCODED_LENGTH) return null
            if (encoded[ENCODED_LENGTH - 1] != '=') return null
            for (i in 0 until ENCODED_LENGTH - 1) {
                val c = encoded[i]
                val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '+' || c == '/'
                if (!ok) return null
            }
            val decoded = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (decoded.size != DIGEST_BYTES) return null
            if (Base64.getEncoder().encodeToString(decoded) != encoded) return null
            return LanCertificatePin(raw)
        }

        fun fromSpkiDer(spkiDer: ByteArray): LanCertificatePin {
            require(spkiDer.isNotEmpty()) { "SPKI DER must not be empty" }
            val digest = MessageDigest.getInstance("SHA-256").digest(spkiDer)
            return LanCertificatePin(PREFIX + Base64.getEncoder().encodeToString(digest))
        }

        fun fromCertificate(certificate: X509Certificate): LanCertificatePin {
            val encoded = certificate.publicKey?.encoded
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            if (encoded.isEmpty()) throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            return fromSpkiDer(encoded)
        }
    }
}

/**
 * `spec/device/v1/lan-mcp.md` `lan-names-v2` hostname and endpoint validator.
 */
internal object LanCanonicalizer {
    /**
     * `canon(t)`: ASCII <= 254, strip at most one trailing `.`, ASCII lowercase,
     * 1..253 bytes of LDH labels, NO `xn--` A-label, NO numeric or `0x` hex final label.
     */
    fun canonicalHostname(value: String): String? {
        if (value.length > 254) return null
        for (c in value) {
            if (c.code >= 128) return null
        }
        val stripped = if (value.endsWith(".")) value.dropLast(1) else value
        if (stripped.isEmpty() || stripped.length > 253) return null
        val host = buildString(stripped.length) {
            for (c in stripped) {
                append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
            }
        }
        val labels = host.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (!isAlphaNumeric(label.first()) || !isAlphaNumeric(label.last())) return null
            for (c in label) {
                if (!isAlphaNumeric(c) && c != '-') return null
            }
            if (label.startsWith("xn--")) return null
        }
        val finalLabel = labels.last()
        val allDecimal = finalLabel.all { it in '0'..'9' }
        val isHex = finalLabel.startsWith("0x") &&
            finalLabel.drop(2).all { it in '0'..'9' || it in 'a'..'f' }
        if (allDecimal || isHex) return null
        return host
    }

    /**
     * Parses a strict LAN MCP endpoint URL (`https://<host>[:port]/mcp`) where `<host>`
     * already equals `canon(H)` (no case folding, no trailing dot, no IP literal,
     * no userinfo, no query, no fragment).
     */
    fun parseEndpoint(url: String): LanCanonicalEndpoint? {
        if (!url.startsWith("https://")) return null
        if (url.any { it.isWhitespace() || it.code < 32 || it.code >= 127 }) return null
        val rest = url.substring("https://".length)
        val slashIndex = rest.indexOf('/')
        if (slashIndex <= 0) return null
        val authority = rest.substring(0, slashIndex)
        val path = rest.substring(slashIndex)
        if (path != "/mcp") return null
        if (authority.contains('@') || authority.contains('?') || authority.contains('#') || authority.contains('[')) {
            return null
        }
        val colonIndex = authority.indexOf(':')
        val host: String
        val port: Int
        if (colonIndex < 0) {
            host = authority
            port = 443
        } else {
            if (authority.indexOf(':', colonIndex + 1) >= 0) return null
            host = authority.substring(0, colonIndex)
            val portStr = authority.substring(colonIndex + 1)
            if (portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
            port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        if (canonicalHostname(host) != host) return null
        return LanCanonicalEndpoint(host = host, port = port)
    }

    private fun isAlphaNumeric(c: Char): Boolean = (c in '0'..'9') || (c in 'a'..'z')
}

/** One enrolled LAN MCP endpoint persisted on disk (never holds plaintext tokens). */
internal data class LanPinnedEndpoint(
    val url: String,
    val host: String,
    val port: Int,
    val pins: List<String>,
    val serverName: String = "",
    val displayName: String = "",
    val credentialAccount: String? = null,
) {
    val endpoint: LanCanonicalEndpoint
        get() = LanCanonicalEndpoint(host, port)
}

/**
 * Atomic, file-backed store for per-device LAN MCP SPKI pins and MCP metadata,
 * with bearer credentials isolated inside [SecureStore].
 */
internal class AndroidLanPinStore(
    private val file: File,
    private val secureStore: SecureStore? = null,
    private val log: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    /**
     * Enrolls or updates 1–2 distinct `sha256/` SPKI pins for a canonical LAN MCP
     * [url]. If [bearerToken] is provided, it is persisted only in [SecureStore].
     */
    @Synchronized
    fun enroll(
        url: String,
        pins: List<String>,
        serverName: String = "",
        displayName: String = "",
        bearerToken: String? = null,
    ): LanPinnedEndpoint {
        val endpoint = LanCanonicalizer.parseEndpoint(url)
            ?: throw IllegalArgumentException("Invalid canonical LAN MCP URL")
        if (pins.size !in 1..MAX_PINS) {
            throw IllegalArgumentException("LAN certificate pinning requires 1 or 2 SPKI pins")
        }
        val parsedPins = pins.map {
            LanCertificatePin.parse(it)
                ?: throw IllegalArgumentException("Invalid SPKI SHA-256 pin format")
        }
        if (parsedPins.toSet().size != parsedPins.size) {
            throw IllegalArgumentException("LAN certificate pins must be distinct")
        }

        val currentMap = loadLocked()
        val existing = currentMap[endpoint.key]
        var credentialAccount = existing?.credentialAccount
        var wroteNewCredential = false

        if (bearerToken != null) {
            val trimmed = bearerToken.trim()
            require(trimmed.isNotEmpty() && trimmed.all { it in '!'..'~' }) {
                "Bearer token must be non-empty printable ASCII without whitespace"
            }
            val store = secureStore
                ?: throw IllegalStateException("SecureStore is required to persist LAN MCP credentials")
            val account = credentialAccountFor(endpoint)
            val bytes = trimmed.toByteArray(Charsets.UTF_8)
            try {
                runBlocking { store.put(account, bytes) }
                wroteNewCredential = true
                credentialAccount = account
            } finally {
                bytes.fill(0)
            }
        }

        val entry = LanPinnedEndpoint(
            url = endpoint.canonicalUrl,
            host = endpoint.host,
            port = endpoint.port,
            pins = parsedPins.map { it.value },
            serverName = serverName.trim().ifEmpty { existing?.serverName.orEmpty() },
            displayName = displayName.trim().ifEmpty { existing?.displayName.orEmpty() },
            credentialAccount = credentialAccount,
        )
        val updated = LinkedHashMap(currentMap)
        updated[endpoint.key] = entry
        if (!writeLocked(updated)) {
            val rollbackStore = secureStore
            val rollbackAccount = credentialAccount
            if (wroteNewCredential && rollbackAccount != null && rollbackStore != null) {
                runCatching { runBlocking { rollbackStore.delete(rollbackAccount) } }
            }
            throw IOException("Failed to write LAN MCP pin store")
        }
        return entry
    }

    @Synchronized
    fun entry(url: String): LanPinnedEndpoint? {
        val endpoint = LanCanonicalizer.parseEndpoint(url) ?: return null
        return entry(endpoint.host, endpoint.port)
    }

    @Synchronized
    fun entry(host: String, port: Int = 443): LanPinnedEndpoint? {
        val normalizedPort = if (port <= 0) 443 else port
        if (normalizedPort !in 1..65535 || LanCanonicalizer.canonicalHostname(host) != host) return null
        return loadLocked()[LanCanonicalEndpoint(host, normalizedPort).key]
    }

    @Synchronized
    fun pins(host: String, port: Int = 443): List<LanCertificatePin>? =
        entry(host, port)?.pins?.mapNotNull(LanCertificatePin::parse)?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun pins(url: String): List<LanCertificatePin>? {
        val endpoint = LanCanonicalizer.parseEndpoint(url) ?: return null
        return pins(endpoint.host, endpoint.port)
    }

    @Synchronized
    fun allEntries(): List<LanPinnedEndpoint> =
        loadLocked().values.sortedWith(compareBy<LanPinnedEndpoint> { it.host }.thenBy { it.port })

    /** Whether a bearer credential is stored for [url] without exposing its value. */
    @Synchronized
    fun hasCredential(url: String): Boolean {
        val account = entry(url)?.credentialAccount ?: return false
        val store = secureStore ?: return false
        return try {
            runBlocking { store.get(account) } is SecureLookup.Found
        } catch (_: Exception) {
            false
        }
    }

    /** Host-only injection seam for reading the enrolled bearer token. */
    @Synchronized
    fun readBearerToken(url: String): String? {
        val account = entry(url)?.credentialAccount ?: return null
        val store = secureStore ?: return null
        val lookup = try {
            runBlocking { store.get(account) }
        } catch (_: Exception) {
            return null
        }
        return (lookup as? SecureLookup.Found)?.let { found ->
            val text = String(found.value, Charsets.UTF_8).trim()
            found.value.fill(0)
            text.takeIf { it.isNotEmpty() }
        }
    }

    /**
     * Atomically forgets an enrolled LAN MCP endpoint.
     *
     * Deletes the `SecureStore` credential FIRST and confirms it is absent
     * before updating the pin document so no orphan credential can survive.
     */
    @Synchronized
    fun forget(url: String): Boolean {
        val endpoint = LanCanonicalizer.parseEndpoint(url) ?: return false
        val currentMap = loadLocked()
        val existing = currentMap[endpoint.key] ?: return false
        val account = existing.credentialAccount
        if (account != null) {
            val store = secureStore
                ?: throw IOException("Cannot delete LAN MCP credential without SecureStore")
            try {
                runBlocking { store.delete(account) }
                if (runBlocking { store.get(account) } != SecureLookup.Absent) {
                    throw IOException("LAN MCP credential could not be confirmed deleted")
                }
            } catch (failure: IOException) {
                throw failure
            } catch (failure: Exception) {
                log("lan-mcp credential delete failed")
                throw IOException("Failed to delete LAN MCP credential", failure)
            }
        }
        val remaining = LinkedHashMap(currentMap)
        remaining.remove(endpoint.key)
        if (remaining.isEmpty()) {
            if (file.exists() && !file.delete()) {
                log("lan-mcp pin store delete failed")
                throw IOException("Failed to delete LAN MCP pin store")
            }
        } else if (!writeLocked(remaining)) {
            throw IOException("Failed to update LAN MCP pin store")
        }
        return true
    }

    /**
     * Builds an [MCPServerDraft] for `MCPEditor` from an enrolled LAN endpoint,
     * never leaking a stored bearer token into the draft value field.
     */
    @Synchronized
    fun toMcpServerDraft(
        url: String,
        existingServerId: String = "",
        typedBearerToken: String = "",
    ): MCPServerDraft? {
        val enrolled = entry(url) ?: return null
        val hasStored = hasCredential(enrolled.url)
        val headerValue = typedBearerToken.trim().let { token ->
            if (token.isEmpty()) "" else if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token"
        }
        return MCPServerDraft(
            id = existingServerId,
            name = enrolled.serverName.ifBlank { enrolled.displayName.ifBlank { enrolled.host } },
            transport = MCPTransport.HTTP,
            url = enrolled.url,
            enabled = true,
            headers = listOf(
                MCPHeaderDraft(
                    name = "Authorization",
                    envName = "",
                    value = headerValue,
                    hasStoredValue = if (hasStored) FactState.YES else FactState.NO,
                ),
            ),
        )
    }

    /** Builds an [MCPServerDraft] for a discovered LAN candidate without connecting or enrolling. */
    @Synchronized
    fun toMcpServerDraft(candidate: LanCandidateFact, existingServerId: String = ""): MCPServerDraft? {
        val endpoint = LanCanonicalizer.parseEndpoint(candidate.url) ?: return null
        val enrolled = loadLocked()[endpoint.key]
        if (enrolled != null) {
            return toMcpServerDraft(enrolled.url, existingServerId = existingServerId)
        }
        return MCPServerDraft(
            id = existingServerId,
            name = candidate.name.trim().ifEmpty { endpoint.host },
            transport = MCPTransport.HTTP,
            url = endpoint.canonicalUrl,
            enabled = true,
            headers = listOf(
                MCPHeaderDraft(
                    name = "Authorization",
                    envName = "",
                    value = "",
                    hasStoredValue = FactState.NO,
                ),
            ),
        )
    }

    private fun loadLocked(): LinkedHashMap<String, LanPinnedEndpoint> {
        val result = LinkedHashMap<String, LanPinnedEndpoint>()
        if (!file.isFile) return result
        val root = try {
            JsonValue.parse(file.readText(Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            log("lan-mcp pin store unreadable")
            null
        } ?: return result
        if ((root["version"] as? JsonNumber)?.asLongOrNull() != VERSION) return result
        val entries = root["entries"] as? JsonArray ?: return result
        for (item in entries.values) {
            val obj = item as? JsonObject ?: continue
            val url = (obj["url"] as? JsonString)?.value ?: continue
            val endpoint = LanCanonicalizer.parseEndpoint(url) ?: continue
            val host = (obj["host"] as? JsonString)?.value ?: continue
            val port = (obj["port"] as? JsonNumber)?.asLongOrNull()?.toInt() ?: continue
            if (host != endpoint.host || port != endpoint.port || url != endpoint.canonicalUrl) continue
            val pinsJson = obj["pins"] as? JsonArray ?: continue
            val pins = pinsJson.values.mapNotNull { (it as? JsonString)?.value }
            if (pins.size !in 1..MAX_PINS) continue
            val validPins = pins.mapNotNull(LanCertificatePin::parse)
            if (validPins.size != pins.size || validPins.toSet().size != validPins.size) continue
            val serverName = (obj["serverName"] as? JsonString)?.value.orEmpty()
            val displayName = (obj["displayName"] as? JsonString)?.value.orEmpty()
            val credentialAccount = (obj["credentialAccount"] as? JsonString)?.value?.takeIf { it.isNotEmpty() }
            result[endpoint.key] = LanPinnedEndpoint(
                url = endpoint.canonicalUrl,
                host = endpoint.host,
                port = endpoint.port,
                pins = validPins.map { it.value },
                serverName = serverName,
                displayName = displayName,
                credentialAccount = credentialAccount,
            )
        }
        return result
    }

    private fun writeLocked(entries: Map<String, LanPinnedEndpoint>): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            log("lan-mcp pin directory not writable")
            return false
        }
        val ordered = entries.values.sortedWith(compareBy<LanPinnedEndpoint> { it.host }.thenBy { it.port })
        val json = JsonObject(
            linkedMapOf(
                "version" to JsonNumber(VERSION.toString()),
                "entries" to JsonArray(
                    ordered.map { entry ->
                        val fields = linkedMapOf<String, JsonValue>(
                            "url" to JsonString(entry.url),
                            "host" to JsonString(entry.host),
                            "port" to JsonNumber(entry.port.toString()),
                            "pins" to JsonArray(entry.pins.map(::JsonString)),
                            "serverName" to JsonString(entry.serverName),
                            "displayName" to JsonString(entry.displayName),
                        )
                        if (entry.credentialAccount != null) {
                            fields["credentialAccount"] = JsonString(entry.credentialAccount)
                        }
                        JsonObject(fields)
                    },
                ),
            ),
        ).toJsonString()
        return try {
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (tmp.renameTo(file)) {
                true
            } else {
                tmp.delete()
                log("lan-mcp pin store rename failed")
                false
            }
        } catch (_: IOException) {
            log("lan-mcp pin store write failed")
            false
        }
    }

    private fun credentialAccountFor(endpoint: LanCanonicalEndpoint): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(endpoint.canonicalUrl.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                append(Integer.toHexString((b.toInt() and 0xFF) or 0x100).substring(1))
            }
        }
        return CREDENTIAL_PREFIX + hex
    }

    companion object {
        const val TAG: String = "PDSHLanPin"
        const val FILE_NAME: String = "settings/lan-mcp-pins.v1.json"
        const val CREDENTIAL_PREFIX: String = "lan.mcp.bearer."
        const val MAX_PINS: Int = 2
        private const val VERSION: Long = 1L

        private val installed = AtomicReference<AndroidLanPinStore?>(null)

        @Synchronized
        fun install(context: Context, secureStore: SecureStore? = null): AndroidLanPinStore {
            installed.get()?.let { return it }
            val created = AndroidLanPinStore(
                file = File(context.applicationContext.filesDir, FILE_NAME),
                secureStore = secureStore,
            )
            installed.set(created)
            return created
        }

        fun active(): AndroidLanPinStore? = installed.get()
    }
}

/**
 * Custom [X509ExtendedTrustManager] enforcing per-device SPKI SHA-256 pinning
 * for enrolled LAN MCP endpoints, delegating strictly to OS trust for unpinned
 * endpoints, and refusing all client certificates.
 */
internal class AndroidLanPinTrustManager(
    private val expectedHost: String,
    private val expectedPort: Int = 443,
    private val pinStore: AndroidLanPinStore,
    private val systemTrustManager: X509TrustManager = defaultSystemTrustManager(),
    private val clock: Clock = Clock.systemUTC(),
) : X509ExtendedTrustManager() {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificate authentication is not supported")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        throw CertificateException("Client certificate authentication is not supported")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        throw CertificateException("Client certificate authentication is not supported")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyServer(chain, authType, peerHost = expectedHost)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        val sslSocket = socket as? SSLSocket
        val peerHost = sslSocket?.handshakeSession?.peerHost ?: sslSocket?.session?.peerHost
        if (peerHost == null) {
            throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
        }
        verifyServer(chain, authType, peerHost = peerHost)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        val peerHost = engine?.handshakeSession?.peerHost ?: engine?.peerHost
        if (peerHost == null) {
            throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
        }
        verifyServer(chain, authType, peerHost = peerHost)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers

    private fun verifyServer(chain: Array<out X509Certificate>?, authType: String?, peerHost: String) {
        if (expectedPort !in 1..65535 ||
            LanCanonicalizer.canonicalHostname(expectedHost) != expectedHost ||
            peerHost != expectedHost
        ) {
            throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
        }
        val enrolledPins = pinStore.pins(expectedHost, expectedPort)
        if (enrolledPins == null) {
            systemTrustManager.checkServerTrusted(chain, authType)
            return
        }
        if (chain.isNullOrEmpty()) {
            throw LanPinCertificateException(LanPinDiagnostic.TLS_CHAIN_MISSING)
        }
        verifyPinnedLeaf(chain[0], expectedHost, enrolledPins, clock)
    }

    companion object {
        private const val EKU_SERVER_AUTH_OID: String = "1.3.6.1.5.5.7.3.1"
        private const val SAN_DNS_NAME_TYPE: Int = 2

        internal fun verifyPinnedLeaf(
            leaf: X509Certificate,
            canonicalHost: String,
            enrolledPins: List<LanCertificatePin>,
            clock: Clock,
        ) {
            val now = Date.from(clock.instant())
            try {
                leaf.checkValidity(now)
            } catch (expired: CertificateExpiredException) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED, cause = expired)
            } catch (notYetValid: CertificateNotYetValidException) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED, cause = notYetValid)
            }

            if (!matchesExactSanDnsName(leaf, canonicalHost)) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_NAME_MISMATCH)
            }

            val eku = try {
                leaf.extendedKeyUsage
            } catch (failure: Exception) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_EKU_INVALID, cause = failure)
            }
            if (eku != null && EKU_SERVER_AUTH_OID !in eku) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_EKU_INVALID)
            }

            val leafPin = LanCertificatePin.fromCertificate(leaf)
            if (leafPin !in enrolledPins) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            }
        }

        internal fun matchesExactSanDnsName(leaf: X509Certificate, canonicalHost: String): Boolean {
            val sans = try {
                leaf.subjectAlternativeNames
            } catch (_: Exception) {
                return false
            } ?: return false
            for (entry in sans) {
                if (entry.size < 2) continue
                val type = entry[0] as? Int ?: continue
                if (type != SAN_DNS_NAME_TYPE) continue
                val raw = entry[1] as? String ?: continue
                if (raw.isEmpty() || raw.contains('*') || raw.endsWith('.')) continue
                if (raw.any { it.code >= 128 }) continue
                val folded = buildString(raw.length) {
                    for (c in raw) append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
                }
                if (folded == canonicalHost) return true
            }
            return false
        }

        internal fun defaultSystemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IllegalStateException("No platform X509TrustManager available")
        }
    }
}

/**
 * HostnameVerifier paired with [AndroidLanPinTrustManager]: re-checks canonical
 * hostname, SAN dNSName (no wildcards/CN), validity, EKU, and SPKI pin on the
 * negotiated session leaf certificate.
 */
internal class AndroidLanPinHostnameVerifier(
    private val expectedHost: String,
    private val expectedPort: Int = 443,
    private val pinStore: AndroidLanPinStore,
    private val fallbackVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    private val clock: Clock = Clock.systemUTC(),
) : HostnameVerifier {
    override fun verify(hostname: String?, session: SSLSession?): Boolean {
        if (hostname == null || session == null) return false
        if (expectedPort !in 1..65535 ||
            LanCanonicalizer.canonicalHostname(expectedHost) != expectedHost ||
            hostname != expectedHost
        ) {
            return false
        }
        val enrolledPins = pinStore.pins(expectedHost, expectedPort)
            ?: return fallbackVerifier.verify(hostname, session)
        val leaf = try {
            session.peerCertificates?.firstOrNull() as? X509Certificate
        } catch (_: Exception) {
            null
        } ?: return false
        return try {
            AndroidLanPinTrustManager.verifyPinnedLeaf(leaf, expectedHost, enrolledPins, clock)
            true
        } catch (_: CertificateException) {
            false
        }
    }
}

/** TLS 1.2+ socket factory + TrustManager + HostnameVerifier bundle for one LAN MCP endpoint. */
internal data class AndroidLanTlsConfig(
    val host: String,
    val port: Int,
    val sslSocketFactory: SSLSocketFactory,
    val trustManager: AndroidLanPinTrustManager,
    val hostnameVerifier: AndroidLanPinHostnameVerifier,
) {
    companion object {
        private val ALLOWED_PROTOCOLS: Set<String> = setOf("TLSv1.2", "TLSv1.3")

        fun create(
            host: String,
            port: Int = 443,
            pinStore: AndroidLanPinStore,
            systemTrustManager: X509TrustManager = AndroidLanPinTrustManager.defaultSystemTrustManager(),
            clock: Clock = Clock.systemUTC(),
        ): AndroidLanTlsConfig {
            require(port in 1..65535 && LanCanonicalizer.canonicalHostname(host) == host) {
                "Invalid canonical LAN hostname or port"
            }
            val trustManager = AndroidLanPinTrustManager(
                expectedHost = host,
                expectedPort = port,
                pinStore = pinStore,
                systemTrustManager = systemTrustManager,
                clock = clock,
            )
            val hostnameVerifier = AndroidLanPinHostnameVerifier(
                expectedHost = host,
                expectedPort = port,
                pinStore = pinStore,
                clock = clock,
            )
            val context = SSLContext.getInstance("TLSv1.2")
            context.init(null, arrayOf(trustManager), null)
            val factory = Tls12PlusSocketFactory(context.socketFactory)
            return AndroidLanTlsConfig(
                host = host,
                port = port,
                sslSocketFactory = factory,
                trustManager = trustManager,
                hostnameVerifier = hostnameVerifier,
            )
        }
    }
}

/** Enforces TLS 1.2+ only by explicitly disabling SSLv3, TLSv1, and TLSv1.1 on every socket. */
private class Tls12PlusSocketFactory(
    private val delegate: SSLSocketFactory,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        harden(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String?, port: Int): Socket =
        harden(delegate.createSocket(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        harden(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        harden(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        harden(delegate.createSocket(address, port, localAddress, localPort))

    private fun harden(socket: Socket): Socket {
        if (socket is SSLSocket) {
            val enabled = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
            if (enabled.isNotEmpty()) {
                socket.enabledProtocols = enabled.toTypedArray()
            }
        }
        return socket
    }
}
