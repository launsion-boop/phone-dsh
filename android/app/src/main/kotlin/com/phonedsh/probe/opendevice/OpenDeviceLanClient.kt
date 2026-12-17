// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.probe.AndroidLanPinStore
import com.phonedsh.probe.AndroidLanPinTrustManager
import com.phonedsh.probe.AndroidLanTlsConfig
import com.phonedsh.probe.LanCanonicalEndpoint
import com.phonedsh.probe.LanCanonicalizer
import com.phonedsh.probe.LanCertificatePin
import com.phonedsh.probe.LanPinCertificateException
import com.phonedsh.probe.LanPinDiagnostic
import com.phonedsh.probe.LanPinnedEndpoint
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Typed exception raised by [OpenDeviceLanClient].
 *
 * Security invariant: messages are always redacted against the active Bearer token before
 * construction, and underlying causes are only retained when they cannot contain the token.
 */
class OpenDeviceLanException(
    message: String,
    val httpStatus: Int? = null,
    val errorCode: String? = null,
    val tlsDiagnosticCode: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Raw HTTP/1.1 response from an SPKI-pinned `open-device-v1` LAN endpoint. */
data class OpenDeviceHttpResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenDeviceHttpResponse) return false
        return status == other.status && headers == other.headers && body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/** Parsed MCP `initialize` response summary. */
data class OpenDeviceMcpInitializeResult(
    val protocolVersion: String,
    val serverName: String = "",
    val serverVersion: String = "",
    val rawResult: JSONObject = JSONObject(),
)

/** One tool entry returned by MCP `tools/list` (`spec/device/v1/open-device.md` §3, §5). */
data class OpenDeviceMcpTool(
    val name: String,
    val description: String = "",
    val inputSchema: JSONObject = JSONObject(),
)

/**
 * Validated `pdsh-enroll-v1` enrollment bundle (`spec/device/v1/open-device.md` §2.3,
 * `spec/device/v1/lan-mcp.md` `lan-names-v2`).
 *
 * [toString] always redacts [token].
 */
data class OpenDeviceEnrollment(
    val version: Int = 1,
    val url: String,
    val host: String,
    val port: Int,
    val pins: List<String>,
    val token: String,
) {
    val baseOrigin: String
        get() = if (port == 443) "https://$host" else "https://$host:$port"

    override fun toString(): String =
        "OpenDeviceEnrollment(v=$version, url=$url, pins=${pins.size}, token=<redacted>)"

    companion object {
        const val MAX_JSON_BYTES: Int = 512
        const val MIN_TOKEN_BYTES: Int = 32
        const val MAX_TOKEN_BYTES: Int = 128
        const val MAX_PINS: Int = 2

        /**
         * Strictly validates a closed `pdsh-enroll-v1` JSON object (≤ 512 UTF-8 bytes).
         * This is the single enrollment authority; `MetalioAppBinding` no longer parses bundles.
         * Duplicate member names at any depth are rejected by [StrictJson].
         */
        fun parse(raw: String): OpenDeviceEnrollment? {
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val obj = runCatching { StrictJson.parse(trimmed) }.getOrNull() as? StrictJson.Obj ?: return null
            return parse(obj)
        }

        internal fun parse(obj: StrictJson.Obj): OpenDeviceEnrollment? {
            if (obj.members.keys != setOf("v", "url", "pins", "token")) return null
            if ((obj.members["v"] as? StrictJson.IntVal)?.value != 1L) return null
            val url = (obj.members["url"] as? StrictJson.Str)?.value ?: return null
            val pinsArr = obj.members["pins"] as? StrictJson.Arr ?: return null
            val token = (obj.members["token"] as? StrictJson.Str)?.value ?: return null

            val endpoint = parseStrictEnrollmentEndpoint(url) ?: return null
            if (pinsArr.values.size !in 1..MAX_PINS) return null

            val pins = ArrayList<String>(pinsArr.values.size)
            for (item in pinsArr.values) {
                val pin = (item as? StrictJson.Str)?.value ?: return null
                if (LanCertificatePin.parse(pin) == null) return null
                pins.add(pin)
            }
            if (pins.toSet().size != pins.size) return null

            if (!isValidBearerToken(token)) return null

            return OpenDeviceEnrollment(
                version = 1,
                url = url,
                host = endpoint.host,
                port = endpoint.port,
                pins = pins,
                token = token,
            )
        }

        internal fun isValidBearerToken(value: String): Boolean {
            val bytes = value.toByteArray(Charsets.UTF_8)
            if (bytes.size !in MIN_TOKEN_BYTES..MAX_TOKEN_BYTES) return false
            return bytes.all { b ->
                val v = b.toInt() and 0xFF
                v in 0x21..0x7E
            }
        }

        internal fun parseStrictEnrollmentEndpoint(url: String): LanCanonicalEndpoint? {
            val prefix = "https://"
            if (!url.startsWith(prefix)) return null
            if (url.any { it.code < 0x21 || it.code > 0x7E }) return null
            val rest = url.substring(prefix.length)
            val slashIdx = rest.indexOf('/')
            if (slashIdx <= 0) return null
            val authority = rest.substring(0, slashIdx)
            val path = rest.substring(slashIdx)
            if (path != OpenDeviceLanClient.MCP_PATH) return null
            if (authority.contains('@') || authority.contains('?') || authority.contains('#') ||
                authority.contains('[') || authority.contains(']')
            ) {
                return null
            }
            val colonIdx = authority.indexOf(':')
            val host: String
            val port: Int
            if (colonIdx < 0) {
                host = authority
                port = 443
            } else {
                if (authority.indexOf(':', colonIdx + 1) >= 0) return null
                host = authority.substring(0, colonIdx)
                val portStr = authority.substring(colonIdx + 1)
                if (portStr.isEmpty() || portStr.length > 5 || portStr[0] == '0' || !portStr.all { it in '0'..'9' }) {
                    return null
                }
                port = portStr.toIntOrNull() ?: return null
                if (port !in 1..65535 || port == 443) return null
            }
            if (LanCanonicalizer.canonicalHostname(host) != host) return null
            return LanCanonicalEndpoint(host = host, port = port)
        }
    }
}

/**
 * Reusable fail-closed `open-device-v1` LAN HTTPS + Streamable HTTP MCP + `device.meta` +
 * binary streaming POST client built directly on [AndroidLanPinStore] and [AndroidLanTlsConfig].
 *
 * Security invariants (`spec/device/v1/open-device.md`, `spec/device/v1/lan-mcp.md`):
 * - Strictly fail-closed TLS 1.2+ with SPKI SHA-256 pinning: NEVER falls back to OS trust,
 *   NEVER accepts trust-all certificates, and NEVER follows HTTP redirects.
 * - Enforces exact TLS `SNI == H`, exact SAN `dNSName == H` (no wildcards, no Subject CN),
 *   certificate validity window, `id-kp-serverAuth` EKU (when present), and exact HTTP `Host`.
 * - Never sends an `Origin` header and rejects caller attempts to inject reserved transport headers.
 * - Bearer tokens live exclusively in [AndroidLanPinStore] / `SecureStore`, are NEVER written
 *   before TLS + SPKI pin verification succeeds, and are NEVER logged or echoed in exceptions.
 */
internal class OpenDeviceLanClient(
    private val pinStore: AndroidLanPinStore,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val clock: Clock = Clock.systemUTC(),
    private val hostResolver: (String) -> InetAddress = { host -> InetAddress.getByName(host) },
    private val rawSocketFactory: () -> Socket = { Socket() },
    private val clientName: String = DEFAULT_CLIENT_NAME,
    private val clientVersion: String = DEFAULT_CLIENT_VERSION,
) {
    private val rpcId = AtomicInteger(1)

    /**
     * Enrolls 1–2 distinct SPKI SHA-256 pins in [AndroidLanPinStore] and stores [token]
     * exclusively in `SecureStore`. Never logs or echoes [token].
     */
    fun enroll(
        url: String,
        pins: List<String>,
        token: String,
        serverName: String = "",
        displayName: String = "",
    ): LanPinnedEndpoint {
        val cleanToken = requireValidToken(token)
        return try {
            pinStore.enroll(
                url = url,
                pins = pins,
                serverName = serverName,
                displayName = displayName,
                bearerToken = cleanToken,
            )
        } catch (err: Throwable) {
            throw OpenDeviceLanException(
                message = redactToken(
                    "注册 Open-Device 失败：${err.message ?: err.javaClass.simpleName}",
                    cleanToken,
                ),
                errorCode = "enroll_failed",
                cause = safeCause(err, cleanToken),
            )
        }
    }

    /** Convenience overload enrolling a parsed [OpenDeviceEnrollment] bundle. */
    fun enroll(
        enrollment: OpenDeviceEnrollment,
        serverName: String = "",
        displayName: String = enrollment.host,
    ): LanPinnedEndpoint = enroll(
        url = enrollment.url,
        pins = enrollment.pins,
        token = enrollment.token,
        serverName = serverName,
        displayName = displayName,
    )

    /** Reads the enrolled pin record for [url], if present (never contains the Bearer token). */
    fun enrolledEntry(url: String): LanPinnedEndpoint? = pinStore.entry(url)

    /** Whether a host-private Bearer credential is stored for [url] without exposing its value. */
    fun hasCredential(url: String): Boolean = pinStore.hasCredential(url)

    /** Host-only seam reading the enrolled Bearer token from `SecureStore` for [url]. */
    fun readStoredToken(url: String): String? = pinStore.readBearerToken(url)

    /** Atomically deletes the stored Bearer token (`SecureStore`) first, then the SPKI pin record. */
    fun forget(url: String): Boolean = pinStore.forget(url)

    /**
     * Performs Streamable HTTP MCP `initialize` followed by best-effort `notifications/initialized`.
     */
    suspend fun initialize(url: String, token: String): OpenDeviceMcpInitializeResult =
        withContext(Dispatchers.IO) {
            val endpoint = requireCanonicalEndpoint(url)
            val cleanToken = requireValidToken(token)
            mcpInitialize(endpoint, cleanToken)
        }

    /**
     * Calls MCP `tools/list` on `POST /mcp`, enforcing the `open-device-v1` §3 cap of ≤ 64 tools.
     */
    suspend fun listTools(url: String, token: String): List<OpenDeviceMcpTool> =
        withContext(Dispatchers.IO) {
            val endpoint = requireCanonicalEndpoint(url)
            val cleanToken = requireValidToken(token)
            mcpListTools(endpoint, cleanToken)
        }

    /**
     * Calls MCP `tools/call` on `POST /mcp` and returns the tool's parsed JSON payload object.
     */
    suspend fun callTool(
        url: String,
        token: String,
        toolName: String,
        arguments: JSONObject = JSONObject(),
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): JSONObject = withContext(Dispatchers.IO) {
        val endpoint = requireCanonicalEndpoint(url)
        val cleanToken = requireValidToken(token)
        mcpToolCall(endpoint, cleanToken, toolName, arguments, maxResponseBytes)
    }

    /**
     * Calls MCP `tools/call` and returns the first `result.content[].text` unparsed, so the
     * caller sees the device's exact JSON lexemes (`device-skills.md` §5 rejects `"v":1.0`).
     * Returns `null` when the result carries no text.
     */
    suspend fun callToolText(
        url: String,
        token: String,
        toolName: String,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): String? = withContext(Dispatchers.IO) {
        val endpoint = requireCanonicalEndpoint(url)
        val cleanToken = requireValidToken(token)
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", rpcId.getAndIncrement())
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", JSONObject()))
        val resp = mcpRpc(endpoint, cleanToken, payload, maxResponseBytes)
        val result = resp.optJSONObject("result")
        if (resp.has("error") || result == null || result.optBoolean("isError", false)) {
            null
        } else {
            extractFirstContentText(result)
        }
    }

    /**
     * Fetches and strictly validates `device.meta` (`pdsh-device-meta/1`) via `tools/call`.
     * Rejects payloads exceeding 32 KiB or violating `spec/device/v1/open-device.md` §4.2.
     */
    suspend fun fetchDeviceMeta(url: String, token: String): OpenDeviceMeta =
        withContext(Dispatchers.IO) {
            val endpoint = requireCanonicalEndpoint(url)
            val cleanToken = requireValidToken(token)
            val obj = mcpToolCall(
                endpoint = endpoint,
                token = cleanToken,
                toolName = DEVICE_META_TOOL,
                arguments = JSONObject(),
                maxResponseBytes = OpenDeviceMeta.MAX_LAN_META_BYTES + 4096,
            )
            OpenDeviceMeta.parse(obj, maxBytes = OpenDeviceMeta.MAX_LAN_META_BYTES)
                ?: throw OpenDeviceLanException(
                    message = "设备返回的 device.meta 不符合 pdsh-device-meta/1 规范",
                    errorCode = "invalid_device_meta",
                )
        }

    /**
     * Best-effort `device.meta` fetch returning `null` when legacy firmware does not expose
     * `device.meta` or returns non-conforming metadata (spec §4.1).
     */
    suspend fun fetchDeviceMetaOrNull(url: String, token: String): OpenDeviceMeta? =
        runCatching { fetchDeviceMeta(url, token) }.getOrNull()

    /**
     * Streams a binary `POST` request over the same fail-closed SPKI-pinned TLS 1.2+ transport
     * with exact `Content-Length`, `Content-Type`, and sanitized custom headers.
     */
    suspend fun postBinary(
        url: String,
        token: String,
        path: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        contentType: String = CONTENT_TYPE_OCTET_STREAM,
        maxUploadBytes: Int = MAX_UPLOAD_BYTES,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): OpenDeviceHttpResponse = postBinaryStream(
        url = url,
        token = token,
        path = path,
        contentLength = body.size.toLong(),
        bodyStream = ByteArrayInputStream(body),
        headers = headers,
        contentType = contentType,
        maxUploadBytes = maxUploadBytes,
        maxResponseBytes = maxResponseBytes,
    )

    /**
     * Streams an [InputStream] of exact [contentLength] bytes via `POST` in bounded 8 KiB chunks
     * after TLS + SPKI pin + SNI + SAN verification has succeeded.
     */
    suspend fun postBinaryStream(
        url: String,
        token: String,
        path: String,
        contentLength: Long,
        bodyStream: InputStream,
        headers: Map<String, String> = emptyMap(),
        contentType: String = CONTENT_TYPE_OCTET_STREAM,
        maxUploadBytes: Int = MAX_UPLOAD_BYTES,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): OpenDeviceHttpResponse = withContext(Dispatchers.IO) {
        val endpoint = requireCanonicalEndpoint(url)
        val cleanToken = requireValidToken(token)
        if (contentLength <= 0L || contentLength > maxUploadBytes.toLong()) {
            throw OpenDeviceLanException(
                message = "二进制上传大小超出限制（$contentLength 字节，最大 $maxUploadBytes）",
                errorCode = "payload_too_large",
            )
        }
        val mergedHeaders = LinkedHashMap<String, String>(headers.size + 2)
        val hasContentType = headers.keys.any { it.equals("Content-Type", ignoreCase = true) }
        val hasAccept = headers.keys.any { it.equals("Accept", ignoreCase = true) }
        if (!hasContentType) mergedHeaders["Content-Type"] = contentType
        if (!hasAccept) mergedHeaders["Accept"] = CONTENT_TYPE_JSON
        mergedHeaders.putAll(headers)

        httpsStreamExchange(
            endpoint = endpoint,
            token = cleanToken,
            method = "POST",
            path = path,
            headers = mergedHeaders,
            contentLength = contentLength,
            bodyStream = bodyStream,
            maxResponseBytes = maxResponseBytes,
        )
    }

    /**
     * Executes a single HTTP/1.1 request over SPKI-pinned TLS 1.2+ with an in-memory body.
     */
    internal fun httpsExchange(
        endpoint: LanCanonicalEndpoint,
        token: String,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): OpenDeviceHttpResponse = httpsStreamExchange(
        endpoint = endpoint,
        token = token,
        method = method,
        path = path,
        headers = headers,
        contentLength = body.size.toLong(),
        bodyStream = if (body.isEmpty()) null else ByteArrayInputStream(body),
        maxResponseBytes = maxResponseBytes,
    )

    /**
     * Executes a single HTTP/1.1 request over SPKI-pinned TLS 1.2+, streaming [bodyStream]
     * in 8 KiB chunks only after handshake & pin verification complete.
     *
     * Strictly fail-closed:
     * 1. Validates method, path, Bearer token, and custom headers (rejecting CR/LF and reserved
     *    headers such as `Host`, `Authorization`, `Origin`, `Content-Length`, `Transfer-Encoding`).
     * 2. Requires enrolled SPKI pins in [pinStore] before touching the network.
     * 3. Uses [NO_SYSTEM_FALLBACK_TM] so OS trust is NEVER consulted even under concurrent `forget()`.
     * 4. Sends exact SNI `endpoint.host`, completes TLS handshake, verifies protocol is TLSv1.2/TLSv1.3,
     *    re-verifies leaf SPKI pin + exact SAN dNSName + validity + EKU against live [pinStore] pins,
     *    and checks [AndroidLanTlsConfig.hostnameVerifier] BEFORE writing a single HTTP byte or
     *    the `Authorization: Bearer` header.
     * 5. Rejects all HTTP 3xx redirects without following them.
     */
    internal fun httpsStreamExchange(
        endpoint: LanCanonicalEndpoint,
        token: String,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        contentLength: Long = 0L,
        bodyStream: InputStream? = null,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): OpenDeviceHttpResponse {
        val cleanToken = requireValidToken(token)
        val cleanMethod = validateHttpMethod(method)
        val cleanPath = validateHttpPath(path)
        val validatedHeaders = validateCustomHeaders(headers)
        if (contentLength < 0L) {
            throw OpenDeviceLanException("无效的请求体长度", errorCode = "invalid_request")
        }

        val preCheckPins = pinStore.pins(endpoint.host, endpoint.port)
        if (preCheckPins.isNullOrEmpty()) {
            throw OpenDeviceLanException(
                message = "设备 ${endpoint.host} 未注册 SPKI 公钥指纹 (${LanPinDiagnostic.TLS_PIN_MISMATCH.code})",
                errorCode = LanPinDiagnostic.TLS_PIN_MISMATCH.code,
                tlsDiagnosticCode = LanPinDiagnostic.TLS_PIN_MISMATCH.code,
            )
        }

        val tlsConfig = AndroidLanTlsConfig.create(
            host = endpoint.host,
            port = endpoint.port,
            pinStore = pinStore,
            systemTrustManager = NO_SYSTEM_FALLBACK_TM,
            clock = clock,
        )

        val rawSocket = rawSocketFactory()
        var sslSocket: SSLSocket? = null
        try {
            val address = hostResolver(endpoint.host)
            rawSocket.connect(InetSocketAddress(address, endpoint.port), connectTimeoutMs)
            rawSocket.soTimeout = readTimeoutMs

            val wrapped = tlsConfig.sslSocketFactory.createSocket(
                rawSocket,
                endpoint.host,
                endpoint.port,
                true,
            ) as SSLSocket
            sslSocket = wrapped
            wrapped.soTimeout = readTimeoutMs
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(endpoint.host))
            wrapped.sslParameters = params

            // Handshake runs AndroidLanPinTrustManager BEFORE any HTTP bytes or Bearer token leave the device.
            wrapped.startHandshake()

            val session = wrapped.session
            val protocol = session?.protocol.orEmpty()
            if (protocol != "TLSv1.2" && protocol != "TLSv1.3") {
                throw OpenDeviceLanException(
                    message = "TLS 协议版本不受支持：$protocol",
                    errorCode = "tls_protocol_unsupported",
                )
            }

            // Re-check enrolled pins directly so a concurrent forget() can NEVER trigger OS hostname fallback.
            val activePins = pinStore.pins(endpoint.host, endpoint.port)
            if (activePins.isNullOrEmpty()) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            }
            val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_CHAIN_MISSING)
            AndroidLanPinTrustManager.verifyPinnedLeaf(leaf, endpoint.host, activePins, clock)
            if (!tlsConfig.hostnameVerifier.verify(endpoint.host, session)) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_NAME_MISMATCH)
            }

            val hostHeader = if (endpoint.port == 443) endpoint.host else "${endpoint.host}:${endpoint.port}"
            val reqHead = buildString {
                append(cleanMethod).append(' ').append(cleanPath).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Authorization: Bearer ").append(cleanToken).append("\r\n")
                append("Connection: close\r\n")
                append("Content-Length: ").append(contentLength).append("\r\n")
                for ((k, v) in validatedHeaders) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("\r\n")
            }

            val out = wrapped.outputStream
            out.write(reqHead.toByteArray(Charsets.US_ASCII))
            if (contentLength > 0L) {
                val stream = bodyStream
                    ?: throw OpenDeviceLanException("缺少请求体数据流", errorCode = "invalid_request")
                val buf = ByteArray(STREAM_CHUNK_BYTES)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = stream.read(buf, 0, toRead)
                    if (read <= 0) {
                        throw OpenDeviceLanException(
                            message = "二进制上传数据流提前结束（仍缺 $remaining 字节）",
                            errorCode = "truncated_upload_stream",
                        )
                    }
                    out.write(buf, 0, read)
                    remaining -= read.toLong()
                }
            }
            out.flush()

            val input = BufferedInputStream(wrapped.inputStream)
            val statusLine = readAsciiLine(input)
                ?: throw OpenDeviceLanException("设备未响应 HTTPS 请求", errorCode = "empty_response")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw OpenDeviceLanException("无效的 HTTPS 响应：$statusLine", errorCode = "invalid_http_response")

            val responseHeaders = LinkedHashMap<String, String>()
            var contentLengthHeader: Int? = null
            var chunked = false
            var headerCount = 0
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > MAX_RESPONSE_HEADERS) {
                    throw OpenDeviceLanException("HTTP 响应头数量超过安全上限", errorCode = "response_headers_too_many")
                }
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                responseHeaders[key] = value
                if (key == "content-length") {
                    val parsed = value.toIntOrNull()
                    if (parsed == null || parsed < 0) {
                        throw OpenDeviceLanException("设备返回了无效的 Content-Length", errorCode = "invalid_http_response")
                    }
                    contentLengthHeader = parsed
                }
                if (key == "transfer-encoding" && value.contains("chunked", ignoreCase = true)) {
                    chunked = true
                }
            }

            if (statusCode in 300..399) {
                throw OpenDeviceLanException(
                    message = "设备返回了禁止的 HTTP 重定向 (HTTP $statusCode)",
                    httpStatus = statusCode,
                    errorCode = "redirect_rejected",
                )
            }

            val respBody = when {
                statusCode == 204 || statusCode == 304 -> ByteArray(0)
                chunked -> readChunkedBody(input, maxResponseBytes)
                contentLengthHeader != null -> {
                    if (contentLengthHeader > maxResponseBytes) {
                        throw OpenDeviceLanException("设备响应体超过安全上限", errorCode = "response_too_large")
                    }
                    readExact(input, contentLengthHeader)
                }
                else -> readBoundedToEof(input, maxResponseBytes)
            }
            return OpenDeviceHttpResponse(
                status = statusCode,
                headers = responseHeaders,
                body = respBody,
            )
        } catch (err: OpenDeviceLanException) {
            throw OpenDeviceLanException(
                message = redactToken(err.message ?: "Open-Device 请求失败", cleanToken),
                httpStatus = err.httpStatus,
                errorCode = err.errorCode,
                tlsDiagnosticCode = err.tlsDiagnosticCode,
                cause = safeCause(err.cause, cleanToken),
            )
        } catch (err: Throwable) {
            val diagnostic = findLanPinDiagnostic(err)
            if (diagnostic != null) {
                throw OpenDeviceLanException(
                    message = "TLS 公钥固定校验失败 (${diagnostic.code})",
                    errorCode = diagnostic.code,
                    tlsDiagnosticCode = diagnostic.code,
                )
            }
            throw OpenDeviceLanException(
                message = redactToken(
                    "无法通过 HTTPS 连接设备（${endpoint.host}）：${err.message ?: err.javaClass.simpleName}",
                    cleanToken,
                ),
                errorCode = "transport_error",
                cause = safeCause(err, cleanToken),
            )
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }

    private fun mcpInitialize(endpoint: LanCanonicalEndpoint, token: String): OpenDeviceMcpInitializeResult {
        val initPayload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", rpcId.getAndIncrement())
            .put("method", "initialize")
            .put(
                "params",
                JSONObject()
                    .put("protocolVersion", MCP_PROTOCOL_VERSION)
                    .put("capabilities", JSONObject())
                    .put(
                        "clientInfo",
                        JSONObject()
                            .put("name", clientName)
                            .put("version", clientVersion),
                    ),
            )
        val resp = mcpRpc(endpoint, token, initPayload, MAX_RESPONSE_BYTES)
        if (resp.has("error")) {
            val err = resp.optJSONObject("error")
            val msg = err?.optString("message", "initialize failed").orEmpty().ifEmpty { "initialize failed" }
            throw OpenDeviceLanException(
                message = redactToken("MCP 初始化失败：$msg", token),
                errorCode = "mcp_initialize_failed",
            )
        }
        val result = resp.optJSONObject("result")
            ?: throw OpenDeviceLanException("设备返回了无效的 MCP initialize 响应", errorCode = "invalid_mcp_response")

        // Best-effort notifications/initialized (some embedded servers return 200/202/204).
        runCatching {
            val notify = JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "notifications/initialized")
            httpsExchange(
                endpoint = endpoint,
                token = token,
                method = "POST",
                path = MCP_PATH,
                headers = linkedMapOf(
                    "Content-Type" to CONTENT_TYPE_JSON,
                    "Accept" to CONTENT_TYPE_JSON,
                ),
                body = notify.toString().toByteArray(Charsets.UTF_8),
            )
        }

        val serverInfo = result.optJSONObject("serverInfo")
        return OpenDeviceMcpInitializeResult(
            protocolVersion = result.optString("protocolVersion", ""),
            serverName = serverInfo?.optString("name", "").orEmpty(),
            serverVersion = serverInfo?.optString("version", "").orEmpty(),
            rawResult = result,
        )
    }

    private fun mcpListTools(endpoint: LanCanonicalEndpoint, token: String): List<OpenDeviceMcpTool> {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", rpcId.getAndIncrement())
            .put("method", "tools/list")
            .put("params", JSONObject())
        val resp = mcpRpc(endpoint, token, payload, MAX_RESPONSE_BYTES)
        if (resp.has("error")) {
            val err = resp.optJSONObject("error")
            val msg = err?.optString("message", "").orEmpty().ifEmpty { "RPC error" }
            throw OpenDeviceLanException(
                message = redactToken("读取 MCP 工具列表失败：$msg", token),
                errorCode = "mcp_rpc_error",
            )
        }
        val result = resp.optJSONObject("result")
            ?: throw OpenDeviceLanException("设备返回了无效的 tools/list 响应", errorCode = "invalid_mcp_response")
        val toolsArr = result.optJSONArray("tools")
            ?: throw OpenDeviceLanException("设备 tools/list 缺少 tools 数组", errorCode = "invalid_mcp_response")
        if (toolsArr.length() > MAX_MCP_TOOLS) {
            throw OpenDeviceLanException(
                message = "设备声明的 MCP 工具数量超过上限（${toolsArr.length()} > $MAX_MCP_TOOLS）",
                errorCode = "too_many_tools",
            )
        }
        return buildList(toolsArr.length()) {
            for (i in 0 until toolsArr.length()) {
                val entry = toolsArr.optJSONObject(i) ?: continue
                val name = entry.optString("name", "").trim()
                if (name.isEmpty()) continue
                add(
                    OpenDeviceMcpTool(
                        name = name,
                        description = entry.optString("description", ""),
                        inputSchema = entry.optJSONObject("inputSchema") ?: JSONObject(),
                    ),
                )
            }
        }
    }

    private fun mcpToolCall(
        endpoint: LanCanonicalEndpoint,
        token: String,
        toolName: String,
        arguments: JSONObject,
        maxResponseBytes: Int,
    ): JSONObject {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", rpcId.getAndIncrement())
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", toolName)
                    .put("arguments", arguments),
            )
        val resp = mcpRpc(endpoint, token, payload, maxResponseBytes)
        if (resp.has("error")) {
            val err = resp.optJSONObject("error")
            val msg = err?.optString("message", "").orEmpty().ifEmpty { "RPC error" }
            throw OpenDeviceLanException(
                message = redactToken("工具 $toolName 调用失败：$msg", token),
                errorCode = "mcp_rpc_error",
            )
        }
        val result = resp.optJSONObject("result")
            ?: throw OpenDeviceLanException(
                message = "设备返回了非预期的 MCP 响应 ($toolName)",
                errorCode = "invalid_mcp_response",
            )

        val isError = result.optBoolean("isError", false)
        val structured = result.optJSONObject("structuredContent")
        val textPayload = extractFirstContentText(result)

        if (isError) {
            val errText = textPayload?.takeIf { it.isNotBlank() }
                ?: structured?.optString("message", "").orEmpty().ifBlank { "设备拒绝执行 $toolName" }
            throw OpenDeviceLanException(
                message = redactToken(errText, token),
                errorCode = "mcp_tool_error",
            )
        }

        if (structured != null) return structured
        if (textPayload != null) {
            val parsed = runCatching { JSONObject(textPayload) }.getOrNull()
            if (parsed != null) return parsed
        }
        throw OpenDeviceLanException(
            message = "设备工具 $toolName 返回的 JSON 无法解析",
            errorCode = "invalid_mcp_response",
        )
    }

    private fun mcpRpc(
        endpoint: LanCanonicalEndpoint,
        token: String,
        requestObj: JSONObject,
        maxResponseBytes: Int,
    ): JSONObject {
        val bodyBytes = requestObj.toString().toByteArray(Charsets.UTF_8)
        val resp = httpsExchange(
            endpoint = endpoint,
            token = token,
            method = "POST",
            path = MCP_PATH,
            headers = linkedMapOf(
                "Content-Type" to CONTENT_TYPE_JSON,
                "Accept" to CONTENT_TYPE_JSON,
            ),
            body = bodyBytes,
            maxResponseBytes = maxResponseBytes,
        )
        if (resp.status == 401 || resp.status == 403) {
            throw OpenDeviceLanException(
                message = "设备鉴权失败 (HTTP ${resp.status})，请重新核对注册包令牌",
                httpStatus = resp.status,
                errorCode = if (resp.status == 401) "unauthorized" else "forbidden",
            )
        }
        if (resp.status !in 200..299) {
            val errObj = parseJsonObjectOrNull(resp.body)
            throw OpenDeviceLanException(
                message = if (errObj != null) {
                    formatDeviceError(errObj, resp.status, token)
                } else {
                    "设备 MCP 接口返回 HTTP ${resp.status}"
                },
                httpStatus = resp.status,
                errorCode = errObj?.optString("code", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "http_error",
            )
        }
        return parseMcpJsonResponse(resp.body)
            ?: throw OpenDeviceLanException(
                message = "设备返回了无效的 MCP JSON 响应",
                httpStatus = resp.status,
                errorCode = "invalid_mcp_response",
            )
    }

    internal companion object {
        const val MCP_PATH: String = "/mcp"
        const val DEVICE_META_TOOL: String = "device.meta"
        const val MCP_PROTOCOL_VERSION: String = "2025-03-26"
        const val DEFAULT_CLIENT_NAME: String = "phone-dsh-android"
        const val DEFAULT_CLIENT_VERSION: String = "1.0.0"
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 10_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 30_000
        const val MAX_UPLOAD_BYTES: Int = 4 * 1024 * 1024
        const val MAX_RESPONSE_BYTES: Int = 1024 * 1024
        const val MAX_MCP_TOOLS: Int = 64
        const val CONTENT_TYPE_JSON: String = "application/json"
        const val CONTENT_TYPE_OCTET_STREAM: String = "application/octet-stream"

        private const val STREAM_CHUNK_BYTES: Int = 8 * 1024
        private const val MAX_HEADER_LINE_BYTES: Int = 16 * 1024
        private const val MAX_RESPONSE_HEADERS: Int = 128
        private val HEX_UPPER: CharArray = "0123456789ABCDEF".toCharArray()

        /** Reserved headers owned by the transport layer; callers may never override or inject `Origin`. */
        private val RESERVED_HEADER_NAMES: Set<String> = setOf(
            "host",
            "authorization",
            "connection",
            "content-length",
            "transfer-encoding",
            "origin",
        )

        /** Fail-closed fallback TrustManager: NEVER accepts OS roots or unpinned certificates. */
        private val NO_SYSTEM_FALLBACK_TM: X509TrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        internal fun requireCanonicalEndpoint(url: String): LanCanonicalEndpoint =
            LanCanonicalizer.parseEndpoint(url)
                ?: throw OpenDeviceLanException(
                    message = "无效的 Open-Device HTTPS 地址（需要规范 https://<host>[:port]/mcp）",
                    errorCode = "invalid_endpoint",
                )

        internal fun requireValidToken(token: String): String {
            val trimmed = token.trim()
            if (!OpenDeviceEnrollment.isValidBearerToken(trimmed)) {
                throw OpenDeviceLanException(
                    message = "无效的设备鉴权令牌格式",
                    errorCode = "invalid_token",
                )
            }
            return trimmed
        }

        /** Sanitizes an ASCII HTTP header value, rejecting empty strings and control/non-ASCII chars. */
        internal fun sanitizeAsciiHeaderValue(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.any { it.code < 0x20 || it.code >= 0x7F }) {
                throw OpenDeviceLanException("HTTP 头字段包含非法字符", errorCode = "invalid_header")
            }
            return clean
        }

        /** RFC 3986 UTF-8 percent-encoding for HTTP header transport of arbitrary UTF-8 metadata. */
        internal fun percentEncodeHeaderValue(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append(HEX_UPPER[(c ushr 4) and 0x0F])
                    sb.append(HEX_UPPER[c and 0x0F])
                }
            }
            return sb.toString()
        }

        /** Redacts [token] (and its trimmed form) from any diagnostic or error message. */
        internal fun redactToken(text: String, token: String): String {
            var result = text
            if (token.isNotEmpty() && result.contains(token)) {
                result = result.replace(token, "<redacted>")
            }
            val trimmed = token.trim()
            if (trimmed.isNotEmpty() && trimmed != token && result.contains(trimmed)) {
                result = result.replace(trimmed, "<redacted>")
            }
            return result
        }

        internal fun parseJsonObjectOrNull(data: ByteArray): JSONObject? {
            if (data.isEmpty()) return null
            return runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
        }

        internal fun formatDeviceError(obj: JSONObject, status: Int, token: String): String {
            val code = obj.optString("code", "").trim()
            val message = obj.optString("message", obj.optString("error", "")).trim()
            val joined = when {
                code.isNotEmpty() && message.isNotEmpty() -> "$message ($code)"
                message.isNotEmpty() -> message
                code.isNotEmpty() -> "设备拒绝请求 ($code)"
                else -> "设备返回错误 (HTTP $status)"
            }
            return redactToken(joined, token)
        }

        private fun validateHttpMethod(method: String): String {
            val trimmed = method.trim()
            if (trimmed.isEmpty() || !trimmed.all { it in 'A'..'Z' }) {
                throw OpenDeviceLanException("无效的 HTTP 方法", errorCode = "invalid_request")
            }
            return trimmed
        }

        private fun validateHttpPath(path: String): String {
            if (!path.startsWith("/") || path.any { it.code < 0x21 || it.code > 0x7E }) {
                throw OpenDeviceLanException("无效的 HTTP 请求路径", errorCode = "invalid_request")
            }
            return path
        }

        private fun validateCustomHeaders(headers: Map<String, String>): LinkedHashMap<String, String> {
            val validated = LinkedHashMap<String, String>(headers.size)
            val seenLower = HashSet<String>(headers.size)
            for ((rawName, rawValue) in headers) {
                val name = rawName.trim()
                if (name.isEmpty() || !isValidHeaderName(name)) {
                    throw OpenDeviceLanException("HTTP 头字段名称非法", errorCode = "invalid_header")
                }
                val lower = name.lowercase()
                if (lower in RESERVED_HEADER_NAMES) {
                    throw OpenDeviceLanException(
                        message = "禁止在自定义请求头中设置保留头字段 ($lower)",
                        errorCode = "forbidden_header",
                    )
                }
                if (!seenLower.add(lower)) {
                    throw OpenDeviceLanException("重复的 HTTP 请求头 ($lower)", errorCode = "invalid_header")
                }
                validated[name] = sanitizeAsciiHeaderValue(rawValue)
            }
            return validated
        }

        private fun isValidHeaderName(name: String): Boolean =
            name.all { c ->
                (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                    c == '-' || c == '_' || c == '.'
            }

        private fun safeCause(err: Throwable?, token: String): Throwable? {
            if (err == null) return null
            if (token.isEmpty()) return err
            var cur: Throwable? = err
            var depth = 0
            while (cur != null && depth < 12) {
                val msg = cur.message
                if (msg != null && (msg.contains(token) || msg.contains(token.trim()))) {
                    return null
                }
                cur = cur.cause
                depth++
            }
            return err
        }

        private fun findLanPinDiagnostic(err: Throwable?): LanPinDiagnostic? {
            var cur = err
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is LanPinCertificateException) return cur.diagnostic
                cur = cur.cause
                depth++
            }
            return null
        }

        private fun extractFirstContentText(result: JSONObject): String? {
            val content = result.optJSONArray("content") ?: return null
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                if (item.optString("type", "") == "text") {
                    val text = item.optString("text", "")
                    if (text.isNotEmpty()) return text
                }
            }
            return null
        }

        internal fun parseMcpJsonResponse(data: ByteArray): JSONObject? {
            val raw = data.toString(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            if (raw.startsWith("{")) {
                return runCatching { JSONObject(raw) }.getOrNull()
            }
            // Streamable HTTP servers may wrap single JSON-RPC replies in SSE `data: {...}`.
            val dataLines = raw.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("data:") }
                .map { it.removePrefix("data:").trim() }
                .filter { it.startsWith("{") }
                .toList()
            for (candidate in dataLines.asReversed()) {
                val parsed = runCatching { JSONObject(candidate) }.getOrNull()
                if (parsed != null) return parsed
            }
            return null
        }

        private fun readAsciiLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString("US-ASCII")
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val end = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                    return String(arr, 0, end, Charsets.US_ASCII)
                }
                if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                    throw OpenDeviceLanException("HTTP 响应头过长", errorCode = "response_headers_too_large")
                }
                buf.write(b)
            }
        }

        private fun readExact(input: InputStream, length: Int): ByteArray {
            val out = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(out, off, length - off)
                if (n <= 0) break
                off += n
            }
            return if (off == length) out else out.copyOf(off)
        }

        private fun readChunkedBody(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readAsciiLine(input) ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size < 0) {
                    throw OpenDeviceLanException("无效的 HTTP 分块长度", errorCode = "invalid_http_response")
                }
                if (size == 0) break
                if (out.size() + size > maxBytes) {
                    throw OpenDeviceLanException("设备分块响应体超过安全上限", errorCode = "response_too_large")
                }
                out.write(readExact(input, size))
                readAsciiLine(input) // trailing CRLF
            }
            return out.toByteArray()
        }

        private fun readBoundedToEof(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                if (out.size() + n > maxBytes) {
                    throw OpenDeviceLanException("设备响应体超过安全上限", errorCode = "response_too_large")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
