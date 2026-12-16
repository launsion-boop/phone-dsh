// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.bot.metalio.MetalioAppBinding
import com.phonedsh.bot.metalio.MetalioDeviceSnapshot
import com.phonedsh.bot.metalio.MetalioEnrollmentBundle
import com.phonedsh.bot.metalio.MetalioInstallRequest
import com.phonedsh.bot.metalio.MetalioInstalledApp
import com.phonedsh.bot.metalio.MetalioTransportMode
import com.phonedsh.probe.AndroidLanPinStore
import com.phonedsh.probe.AndroidLanPinTrustManager
import com.phonedsh.probe.LanCertificatePin
import com.phonedsh.probe.LanPinCertificateException
import com.phonedsh.probe.LanPinDiagnostic
import com.phonedsh.probe.LanPinnedEndpoint
import com.phonedsh.probe.opendevice.OpenDeviceLanClient
import com.phonedsh.probe.opendevice.OpenDeviceLanPair
import com.phonedsh.probe.opendevice.OpenDeviceLanException
import com.phonedsh.probe.opendevice.OpenDeviceLogo
import com.phonedsh.probe.opendevice.OpenDeviceMeta
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Base64
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Parsed `device.meta` (`pdsh-device-meta/1`) returned by open-device-v1 Metalio firmware. */
data class MetalioOpenDeviceMeta(
    val deviceId: String,
    val title: String,
    val chip: String,
    val fwVersion: String,
    val caps: List<String>,
    val logo: OpenDeviceLogo? = null,
) {
    companion object {
        fun from(meta: OpenDeviceMeta): MetalioOpenDeviceMeta = MetalioOpenDeviceMeta(
            deviceId = meta.deviceId,
            title = meta.title,
            chip = meta.chip,
            fwVersion = meta.fwVersion,
            caps = meta.caps,
            logo = meta.logo,
        )
    }
}

/** Combined snapshot + optional `device.meta` from connecting to an open-device-v1 Metalio device. */
data class MetalioOpenDeviceConnectResult(
    val snapshot: MetalioDeviceSnapshot,
    val meta: MetalioOpenDeviceMeta? = null,
    /** Device-supplied Bot skills (`spec/device/v1/device-skills.md` §5); empty when absent or on failure. */
    val skills: List<com.phonedsh.bot.deviceskills.DeviceSkill> = emptyList(),
)

/** Active `pdsh-lan-pair-v1` pairing session (`spec/device/v1/open-device.md` §2.3.1). */
data class MetalioLanPairingSession(
    val host: String,
    val port: Int,
    val candidatePin: String,
    val pairSecret: String,
    val expiresIn: Int,
)

/** Outcome returned by `POST /pair/poll` (`pdsh-lan-pair-v1` §2.3.1). */
sealed interface MetalioLanPairingPollOutcome {
    data object Pending : MetalioLanPairingPollOutcome
    data class Approved(val bundle: MetalioEnrollmentBundle) : MetalioLanPairingPollOutcome
    data object Denied : MetalioLanPairingPollOutcome
    data object Expired : MetalioLanPairingPollOutcome
}

/**
 * Thin Metalio-specific adapter over [OpenDeviceLanClient] implementing
 * `spec/device/v1/metalio-elf-app.md` §3.2 (`metalio.storage`, `metalio.list_apps`,
 * `POST /metalio/apps/upload` with `404`/`405`-only fallback to `metalio.install_app`,
 * and `metalio.remove_app`) and §2.3.1 (`pdsh-lan-pair-v1` 2-step on-device tap pairing).
 *
 * All SPKI-pinned TLS 1.2+, `AndroidLanPinStore` / `SecureStore` credential handling,
 * Streamable HTTP `/mcp` JSON-RPC 2.0, `device.meta` validation, binary streaming POST,
 * and Bearer token redaction are delegated to [OpenDeviceLanClient].
 */
internal class MetalioOpenDeviceClient(
    private val lanClient: OpenDeviceLanClient,
    private val connectTimeoutMs: Int = OpenDeviceLanClient.DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = OpenDeviceLanClient.DEFAULT_READ_TIMEOUT_MS,
    private val clock: Clock = Clock.systemUTC(),
    private val hostResolver: (String) -> InetAddress = { host -> InetAddress.getByName(host) },
    private val rawSocketFactory: () -> Socket = { Socket() },
) {
    constructor(
        pinStore: AndroidLanPinStore,
        connectTimeoutMs: Int = OpenDeviceLanClient.DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = OpenDeviceLanClient.DEFAULT_READ_TIMEOUT_MS,
        clock: Clock = Clock.systemUTC(),
        hostResolver: (String) -> InetAddress = { host -> InetAddress.getByName(host) },
        rawSocketFactory: () -> Socket = { Socket() },
    ) : this(
        lanClient = OpenDeviceLanClient(
            pinStore = pinStore,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            clock = clock,
            hostResolver = hostResolver,
            rawSocketFactory = rawSocketFactory,
        ),
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        clock = clock,
        hostResolver = hostResolver,
        rawSocketFactory = rawSocketFactory,
    )

    /**
     * Enrolls 1–2 SPKI pins in [AndroidLanPinStore] and stores the Bearer token in `SecureStore`.
     * Never logs or echoes [bundle.token].
     */
    fun enroll(bundle: MetalioEnrollmentBundle): LanPinnedEndpoint =
        wrapErrors(bundle.token, "注册 Metalio Open-Device 失败") {
            lanClient.enroll(
                url = bundle.url,
                pins = bundle.pins,
                token = bundle.token,
                serverName = "Metalio E-Ink",
                displayName = bundle.host,
            )
        }

    /** Reads the host-private Bearer token stored for [url], if any. */
    fun readStoredToken(url: String): String? = lanClient.readStoredToken(url)

    /** Atomically removes stored Bearer token and SPKI pins for [url]. */
    fun forget(url: String): Boolean = lanClient.forget(url)

    /** Connects over pinned TLS 1.2+ to `/mcp`, runs initialize + device.meta + storage + list_apps. */
    suspend fun fetchSnapshotWithMeta(url: String, token: String): MetalioOpenDeviceConnectResult =
        wrapErrors(token, "连接 Metalio Open-Device 失败") {
            val endpoint = OpenDeviceLanClient.requireCanonicalEndpoint(url)
            lanClient.initialize(url, token)
            val meta = lanClient.fetchDeviceMetaOrNull(url, token)?.let(MetalioOpenDeviceMeta::from)

            val storageObj = lanClient.callTool(url, token, TOOL_STORAGE, JSONObject())
            val mounted = storageObj.optBoolean("mounted", false)
            if (!mounted) {
                throw MetalioTransferException("Metalio 未挂载 microSD 卡，请先插卡并退出 U 盘模式")
            }
            val totalBytes = if (storageObj.has("totalBytes")) {
                storageObj.optLong("totalBytes", 0L)
            } else {
                storageObj.optLong("total", 0L)
            }
            val freeBytes = if (storageObj.has("freeBytes")) {
                storageObj.optLong("freeBytes", 0L)
            } else {
                storageObj.optLong("free", 0L)
            }

            val listObj = lanClient.callTool(url, token, TOOL_LIST_APPS, JSONObject())
            val appsArr = listObj.optJSONArray("apps") ?: JSONArray()
            val apps = buildList {
                for (i in 0 until appsArr.length()) {
                    val entry = appsArr.optJSONObject(i) ?: continue
                    val name = entry.optString("name", "")
                    if (name.isEmpty()) continue
                    val isDir = if (entry.has("dir")) {
                        entry.optBoolean("dir", true)
                    } else {
                        entry.optBoolean("isDirectory", true)
                    }
                    val size = if (entry.has("size")) {
                        entry.optLong("size", 0L)
                    } else {
                        entry.optLong("sizeBytes", 0L)
                    }
                    add(
                        MetalioInstalledApp(
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = size,
                        ),
                    )
                }
            }

            MetalioOpenDeviceConnectResult(
                snapshot = MetalioDeviceSnapshot(
                    host = endpoint.host,
                    sdMounted = true,
                    totalBytes = totalBytes,
                    freeBytes = freeBytes,
                    apps = apps,
                    transport = MetalioTransportMode.OPEN_DEVICE,
                ),
                meta = meta,
                skills = fetchDeviceSkills(url, token),
            )
        }

    /**
     * `device-skills.md` §5: only when `tools/list` lists `device.skills`; any failure yields no
     * device skills and never fails the connection.
     */
    private suspend fun fetchDeviceSkills(url: String, token: String): List<com.phonedsh.bot.deviceskills.DeviceSkill> {
        val skills = com.phonedsh.bot.deviceskills.DeviceSkills
        return try {
            if (lanClient.listTools(url, token).none { it.name == skills.DEVICE_TOOL_NAME }) return emptyList()
            val text = lanClient.callToolText(url, token, skills.DEVICE_TOOL_NAME, skills.MAX_RESPONSE_BYTES + 4096)
                ?: return emptyList()
            skills.parseDeviceResponse(text, "metalio-eink4")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Convenience overload returning only [MetalioDeviceSnapshot]. */
    suspend fun fetchSnapshot(url: String, token: String): MetalioDeviceSnapshot =
        fetchSnapshotWithMeta(url, token).snapshot

    /**
     * Installs an ELF app over pinned LAN HTTPS:
     * 1. Prefers binary streaming `POST /metalio/apps/upload` (`application/octet-stream` + `X-PDSH-*` headers).
     * 2. Falls back to `POST /mcp` `tools/call` `metalio.install_app` ONLY if `/metalio/apps/upload` returns 404 or 405.
     */
    suspend fun installApp(
        url: String,
        token: String,
        elfData: ByteArray,
        elfSha256: String,
        iconXzic: ByteArray,
        request: MetalioInstallRequest,
    ) = wrapErrors(token, "安装应用失败") {
        if (elfData.isEmpty() || elfData.size > MAX_UPLOAD_BYTES) {
            throw MetalioTransferException("ELF 二进制大小超出限制（${elfData.size} 字节，最大 $MAX_UPLOAD_BYTES）")
        }

        val iconBase64: String? = if (iconXzic.size == XZIC_ICON_BYTES) {
            Base64.getEncoder().encodeToString(iconXzic).takeIf { it.length == XZIC_ICON_BASE64_LEN }
        } else {
            null
        }

        val uploadHeaders = linkedMapOf(
            "X-PDSH-SHA256" to OpenDeviceLanClient.sanitizeAsciiHeaderValue(elfSha256),
            "X-PDSH-App-Id" to OpenDeviceLanClient.sanitizeAsciiHeaderValue(request.appId),
            "X-PDSH-App-Name" to OpenDeviceLanClient.percentEncodeHeaderValue(request.name),
            "X-PDSH-App-Version" to OpenDeviceLanClient.sanitizeAsciiHeaderValue(request.version),
        )
        if (request.nameEn.isNotBlank()) {
            uploadHeaders["X-PDSH-App-Name-En"] = OpenDeviceLanClient.percentEncodeHeaderValue(request.nameEn)
        }
        if (request.description.isNotBlank()) {
            uploadHeaders["X-PDSH-App-Desc"] = OpenDeviceLanClient.percentEncodeHeaderValue(request.description)
        }
        if (iconBase64 != null) {
            uploadHeaders["X-PDSH-Icon-Base64"] = iconBase64
        }

        val response = lanClient.postBinary(
            url = url,
            token = token,
            path = UPLOAD_PATH,
            body = elfData,
            headers = uploadHeaders,
            contentType = OpenDeviceLanClient.CONTENT_TYPE_OCTET_STREAM,
            maxUploadBytes = MAX_UPLOAD_BYTES,
            maxResponseBytes = MAX_RESPONSE_BYTES,
        )

        if (response.status in 200..299) {
            val obj = OpenDeviceLanClient.parseJsonObjectOrNull(response.body)
            if (obj != null && obj.has("ok") && !obj.optBoolean("ok", true)) {
                throw MetalioTransferException(OpenDeviceLanClient.formatDeviceError(obj, response.status, token))
            }
            val returnedSha = obj?.optString("sha256", "").orEmpty()
            if (returnedSha.isNotEmpty() && !returnedSha.equals(elfSha256, ignoreCase = true)) {
                throw MetalioTransferException("设备返回的安装校验和与本地编译结果不一致 (checksum_mismatch)")
            }
            return@wrapErrors
        }

        if (response.status == 404 || response.status == 405) {
            // Firmware only implements MCP JSON-RPC tool installation; fall back to metalio.install_app.
            val args = JSONObject()
                .put("appId", request.appId)
                .put("name", request.name)
                .put("version", request.version)
                .put("sha256", elfSha256)
                .put("elfBase64", Base64.getEncoder().encodeToString(elfData))
            if (request.nameEn.isNotBlank()) args.put("nameEn", request.nameEn)
            if (request.description.isNotBlank()) args.put("description", request.description)
            if (iconBase64 != null) args.put("iconBase64", iconBase64)

            val res = lanClient.callTool(url, token, TOOL_INSTALL_APP, args)
            if (res.has("ok") && !res.optBoolean("ok", true)) {
                throw MetalioTransferException(OpenDeviceLanClient.formatDeviceError(res, 200, token))
            }
            val returnedSha = res.optString("sha256", "")
            if (returnedSha.isNotEmpty() && !returnedSha.equals(elfSha256, ignoreCase = true)) {
                throw MetalioTransferException("设备返回的安装校验和与本地编译结果不一致 (checksum_mismatch)")
            }
            return@wrapErrors
        }

        val errObj = OpenDeviceLanClient.parseJsonObjectOrNull(response.body)
        throw MetalioTransferException(
            if (errObj != null) {
                OpenDeviceLanClient.formatDeviceError(errObj, response.status, token)
            } else {
                redactToken("安装应用失败 (HTTP ${response.status})", token)
            },
        )
    }

    /** Removes an installed app via `POST /mcp` `tools/call` `metalio.remove_app`. */
    suspend fun removeApp(url: String, token: String, name: String): Int =
        wrapErrors(token, "删除应用失败") {
            val res = lanClient.callTool(
                url = url,
                token = token,
                toolName = TOOL_REMOVE_APP,
                arguments = JSONObject().put("name", name),
            )
            if (res.has("ok") && !res.optBoolean("ok", true)) {
                throw MetalioTransferException(OpenDeviceLanClient.formatDeviceError(res, 200, token))
            }
            if (res.has("deleted")) {
                res.optInt("deleted", 1)
            } else {
                res.optInt("deletedCount", 1)
            }
        }

    /**
     * Starts the 2-step on-device tap pairing (`POST /pair/request`) on a pairing-only
     * TLS 1.2+ connection that verifies exact SAN, validity and serverAuth EKU and keeps
     * `candidatePin` in memory only.
     */
    suspend fun requestLanPairing(
        host: String,
        port: Int,
        clientName: String,
        resolveAddress: ((String) -> InetAddress)? = null,
    ): MetalioLanPairingSession = withContext(Dispatchers.IO) {
        val canonicalHost = MetalioAppBinding.canonicalLANHostname(host)
        if (canonicalHost == null || canonicalHost != host || port !in 1..65535) {
            throw MetalioTransferException("无效的局域网配对主机或端口：$host:$port")
        }

        val cleanClientName = sanitizePairingClientName(clientName)
        val pairSecret = OpenDeviceLanPair.generatePairSecret()
        val observedPin = AtomicReference<String?>(null)
        val pairingTrustManager = PairingProbeTrustManager(
            expectedHost = canonicalHost,
            clock = clock,
            capturedPin = observedPin,
        )

        val requestBody = OpenDeviceLanPair.encodeRequest(cleanClientName, pairSecret)

        val (status, respBody) = pairingHttpsPost(
            host = canonicalHost,
            port = port,
            path = PAIR_REQUEST_PATH,
            body = requestBody,
            trustManager = pairingTrustManager,
            expectedPinForPostCheck = null,
            capturedPinRef = observedPin,
            resolveAddress = resolveAddress ?: hostResolver,
        )

        val candidatePin = observedPin.get()
            ?.takeIf { LanCertificatePin.parse(it) != null }
            ?: throw MetalioTransferException("未能读取设备 TLS 公钥指纹 (${LanPinDiagnostic.TLS_PIN_MISMATCH.code})")

        if (status == 409) {
            throw MetalioTransferException("设备正在与其他手机配对，请稍后重试 (pair_busy)")
        }
        if (status == 404 || status == 405) {
            throw MetalioTransferException("该设备固件暂不支持局域网免扫码配对 (HTTP $status)，请使用扫码绑定")
        }
        if (status !in 200..299) {
            throw MetalioTransferException("发起局域网配对失败 (HTTP $status)")
        }

        val expiresIn = when (val parsed = parsePairingResponse(respBody)) {
            is OpenDeviceLanPair.Response.Pending -> parsed.expiresIn ?: 60
            is OpenDeviceLanPair.Response.Error -> throw MetalioTransferException(
                parsed.message?.takeIf { it.isNotBlank() } ?: parsed.code,
            )
            else -> throw MetalioTransferException("设备返回了意外的配对状态（应为 pending）")
        }

        MetalioLanPairingSession(
            host = canonicalHost,
            port = port,
            candidatePin = candidatePin,
            pairSecret = pairSecret,
            expiresIn = expiresIn.coerceIn(10, 300),
        )
    }

    /**
     * Polls `POST /pair/poll` with the same `pairSecret` over a single-pin TLS 1.2+ connection.
     * On `approved`, requires `enrollment.pins` to contain `session.candidatePin` and the URL
     * endpoint to equal the polled `(host, port)` before returning the bundle.
     */
    suspend fun pollLanPairing(
        session: MetalioLanPairingSession,
        resolveAddress: ((String) -> InetAddress)? = null,
    ): MetalioLanPairingPollOutcome = withContext(Dispatchers.IO) {
        val canonicalHost = MetalioAppBinding.canonicalLANHostname(session.host)
        if (canonicalHost == null || canonicalHost != session.host || session.port !in 1..65535) {
            throw MetalioTransferException("无效的配对会话主机或端口")
        }
        val expectedPin = LanCertificatePin.parse(session.candidatePin)
            ?: throw MetalioTransferException("无效的配对证书指纹 (${LanPinDiagnostic.TLS_PIN_MISMATCH.code})")
        if (!OpenDeviceLanPair.isValidPairSecret(session.pairSecret)) {
            throw MetalioTransferException("无效的配对会话参数")
        }

        val strictSinglePinTm = SinglePinTrustManager(
            expectedHost = canonicalHost,
            expectedPin = expectedPin,
            clock = clock,
        )
        val requestBody = OpenDeviceLanPair.encodePoll(session.pairSecret)

        val (status, respBody) = pairingHttpsPost(
            host = canonicalHost,
            port = session.port,
            path = PAIR_POLL_PATH,
            body = requestBody,
            trustManager = strictSinglePinTm,
            expectedPinForPostCheck = expectedPin,
            capturedPinRef = null,
            resolveAddress = resolveAddress ?: hostResolver,
        )

        if (status == 404 || status == 410) {
            return@withContext MetalioLanPairingPollOutcome.Expired
        }
        if (status !in 200..299) {
            throw MetalioTransferException("查询配对状态失败 (HTTP $status)")
        }

        when (val parsed = parsePairingResponse(respBody)) {
            is OpenDeviceLanPair.Response.Pending -> MetalioLanPairingPollOutcome.Pending
            OpenDeviceLanPair.Response.Denied -> MetalioLanPairingPollOutcome.Denied
            OpenDeviceLanPair.Response.Expired -> MetalioLanPairingPollOutcome.Expired
            is OpenDeviceLanPair.Response.Error ->
                if (parsed.code == "pair_not_found") MetalioLanPairingPollOutcome.Expired
                else MetalioLanPairingPollOutcome.Pending
            is OpenDeviceLanPair.Response.Approved -> {
                val enrollment = parsed.enrollment
                if (enrollment.host != session.host || enrollment.port != session.port) {
                    throw MetalioTransferException("设备返回的注册地址与当前配对设备不一致，已中止连接")
                }
                if (session.candidatePin !in enrollment.pins) {
                    throw MetalioTransferException(
                        "配对安全校验失败：设备返回的证书指纹与本次配对端点不一致 (${LanPinDiagnostic.TLS_PIN_MISMATCH.code})",
                    )
                }
                val bundle = MetalioEnrollmentBundle(
                    version = enrollment.version,
                    url = enrollment.url,
                    host = enrollment.host,
                    port = enrollment.port,
                    pins = enrollment.pins,
                    token = enrollment.token,
                )
                MetalioLanPairingPollOutcome.Approved(bundle)
            }
        }
    }

    private fun parsePairingResponse(body: ByteArray): OpenDeviceLanPair.Response =
        runCatching { OpenDeviceLanPair.parseResponse(body.toString(Charsets.UTF_8)) }
            .getOrElse { throw MetalioTransferException("设备返回了无法解析的配对响应") }

    private fun pairingHttpsPost(
        host: String,
        port: Int,
        path: String,
        body: ByteArray,
        trustManager: X509ExtendedTrustManager,
        expectedPinForPostCheck: LanCertificatePin?,
        capturedPinRef: AtomicReference<String?>?,
        resolveAddress: (String) -> InetAddress,
    ): Pair<Int, ByteArray> {
        val sslContext = SSLContext.getInstance("TLSv1.2")
        sslContext.init(null, arrayOf(trustManager), null)

        val rawSocket = rawSocketFactory()
        var sslSocket: SSLSocket? = null
        try {
            val address = resolveAddress(host)
            rawSocket.connect(InetSocketAddress(address, port), connectTimeoutMs)
            rawSocket.soTimeout = readTimeoutMs

            val wrapped = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            sslSocket = wrapped
            wrapped.soTimeout = readTimeoutMs
            val allowedProtocols = wrapped.supportedProtocols
                .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                .toTypedArray()
            if (allowedProtocols.isEmpty()) {
                throw MetalioTransferException("当前系统不支持 TLS 1.2+")
            }
            wrapped.enabledProtocols = allowedProtocols
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            wrapped.sslParameters = params

            wrapped.startHandshake()

            val session = wrapped.session
            val protocol = session?.protocol.orEmpty()
            if (protocol != "TLSv1.2" && protocol != "TLSv1.3") {
                throw MetalioTransferException("TLS 协议版本不受支持：$protocol")
            }
            val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_CHAIN_MISSING)

            if (expectedPinForPostCheck != null) {
                AndroidLanPinTrustManager.verifyPinnedLeaf(leaf, host, listOf(expectedPinForPostCheck), clock)
            } else {
                val postPin = verifyPairingLeaf(leaf, host, clock)
                val captured = capturedPinRef?.get()
                if (captured == null || captured != postPin.value) {
                    throw LanPinCertificateException(LanPinDiagnostic.TLS_PIN_MISMATCH)
                }
            }

            val hostHeader = if (port == 443) host else "$host:$port"
            val reqHead = buildString {
                append("POST ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Connection: close\r\n")
                append("Content-Type: ").append(OpenDeviceLanClient.CONTENT_TYPE_JSON).append("\r\n")
                append("Accept: ").append(OpenDeviceLanClient.CONTENT_TYPE_JSON).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("\r\n")
            }

            val out = wrapped.outputStream
            out.write(reqHead.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()

            val input = BufferedInputStream(wrapped.inputStream)
            val statusLine = readPairingAsciiLine(input)
                ?: throw MetalioTransferException("设备未响应 HTTPS 配对请求")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw MetalioTransferException("无效的 HTTPS 配对响应：$statusLine")

            var contentLengthHeader: Int? = null
            var chunked = false
            var headerCount = 0
            while (true) {
                val line = readPairingAsciiLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > MAX_PAIRING_RESPONSE_HEADERS) {
                    throw MetalioTransferException("HTTP 响应头数量超过安全上限")
                }
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                if (key == "content-length") {
                    val parsed = value.toIntOrNull()
                    if (parsed == null || parsed < 0) {
                        throw MetalioTransferException("设备返回了无效的 Content-Length")
                    }
                    contentLengthHeader = parsed
                }
                if (key == "transfer-encoding" && value.contains("chunked", ignoreCase = true)) {
                    chunked = true
                }
            }

            if (statusCode in 300..399) {
                throw MetalioTransferException("设备返回了禁止的 HTTP 重定向 (HTTP $statusCode)")
            }

            val respBody = when {
                statusCode == 204 || statusCode == 304 -> ByteArray(0)
                chunked -> readPairingChunkedBody(input, MAX_PAIRING_RESPONSE_BYTES)
                contentLengthHeader != null -> {
                    if (contentLengthHeader > MAX_PAIRING_RESPONSE_BYTES) {
                        throw MetalioTransferException("设备配对响应体超过安全上限")
                    }
                    readPairingExact(input, contentLengthHeader)
                }
                else -> readPairingBoundedToEof(input, MAX_PAIRING_RESPONSE_BYTES)
            }
            return statusCode to respBody
        } catch (err: MetalioTransferException) {
            throw err
        } catch (err: Throwable) {
            val diagnostic = findLanPinDiagnostic(err)
            if (diagnostic != null) {
                throw MetalioTransferException("配对 TLS 校验失败 (${diagnostic.code})")
            }
            throw MetalioTransferException("无法通过 HTTPS 连接设备（$host）：${err.message ?: err.javaClass.simpleName}")
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }

    /**
     * Pairing-only `X509ExtendedTrustManager` for `POST /pair/request`:
     * verifies exact SAN `dNSName == expectedHost` (no wildcards, no CN), validity period,
     * and `id-kp-serverAuth` EKU (if present), then captures the leaf SPKI pin into [capturedPin]
     * without writing anything to [AndroidLanPinStore].
     */
    private class PairingProbeTrustManager(
        private val expectedHost: String,
        private val clock: Clock,
        private val capturedPin: AtomicReference<String?>,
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
            verify(chain, expectedHost)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            val sslSocket = socket as? SSLSocket
            val peerHost = sslSocket?.handshakeSession?.peerHost ?: sslSocket?.session?.peerHost
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            verify(chain, peerHost)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            val peerHost = engine?.handshakeSession?.peerHost ?: engine?.peerHost
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            verify(chain, peerHost)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun verify(chain: Array<out X509Certificate>?, peerHost: String) {
            if (peerHost != expectedHost) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            }
            if (chain.isNullOrEmpty()) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CHAIN_MISSING)
            }
            val pin = verifyPairingLeaf(chain[0], expectedHost, clock)
            capturedPin.set(pin.value)
        }
    }

    /**
     * Strict single-pin `X509ExtendedTrustManager` for `POST /pair/poll`:
     * accepts ONLY [expectedPin] with exact SAN/validity/EKU checks and zero OS-trust fallback.
     */
    private class SinglePinTrustManager(
        private val expectedHost: String,
        private val expectedPin: LanCertificatePin,
        private val clock: Clock,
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
            verify(chain, expectedHost)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            val sslSocket = socket as? SSLSocket
            val peerHost = sslSocket?.handshakeSession?.peerHost ?: sslSocket?.session?.peerHost
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            verify(chain, peerHost)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            val peerHost = engine?.handshakeSession?.peerHost ?: engine?.peerHost
                ?: throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            verify(chain, peerHost)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun verify(chain: Array<out X509Certificate>?, peerHost: String) {
            if (peerHost != expectedHost) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_HOSTNAME_INVALID)
            }
            if (chain.isNullOrEmpty()) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CHAIN_MISSING)
            }
            AndroidLanPinTrustManager.verifyPinnedLeaf(chain[0], expectedHost, listOf(expectedPin), clock)
        }
    }

    private inline fun <T> wrapErrors(token: String, fallbackMessage: String, block: () -> T): T {
        return try {
            block()
        } catch (err: MetalioTransferException) {
            throw MetalioTransferException(redactToken(err.message ?: fallbackMessage, token))
        } catch (err: OpenDeviceLanException) {
            throw MetalioTransferException(redactToken(err.message ?: fallbackMessage, token))
        }
    }

    internal companion object {
        const val MCP_PATH: String = OpenDeviceLanClient.MCP_PATH
        const val UPLOAD_PATH: String = "/metalio/apps/upload"
        const val PAIR_REQUEST_PATH: String = "/pair/request"
        const val PAIR_POLL_PATH: String = "/pair/poll"
        const val MCP_PROTOCOL_VERSION: String = OpenDeviceLanClient.MCP_PROTOCOL_VERSION
        const val MAX_UPLOAD_BYTES: Int = OpenDeviceLanClient.MAX_UPLOAD_BYTES
        const val MAX_RESPONSE_BYTES: Int = OpenDeviceLanClient.MAX_RESPONSE_BYTES

        private const val TOOL_STORAGE: String = "metalio.storage"
        private const val TOOL_LIST_APPS: String = "metalio.list_apps"
        private const val TOOL_INSTALL_APP: String = "metalio.install_app"
        private const val TOOL_REMOVE_APP: String = "metalio.remove_app"
        private const val XZIC_ICON_BYTES: Int = 2064
        private const val XZIC_ICON_BASE64_LEN: Int = 2752
        private const val EKU_SERVER_AUTH_OID: String = "1.3.6.1.5.5.7.3.1"
        private const val MAX_PAIRING_RESPONSE_BYTES: Int = 16 * 1024
        private const val MAX_PAIRING_HEADER_LINE_BYTES: Int = 8 * 1024
        private const val MAX_PAIRING_RESPONSE_HEADERS: Int = 64
        private val HEX_LOWER: CharArray = "0123456789abcdef".toCharArray()
        private val PAIRING_RNG: SecureRandom = SecureRandom()

        internal fun percentEncodeHeaderValue(value: String): String =
            OpenDeviceLanClient.percentEncodeHeaderValue(value)

        internal fun redactToken(text: String, token: String): String =
            OpenDeviceLanClient.redactToken(text, token)

        private fun sanitizePairingClientName(raw: String): String {
            val filtered = buildString(raw.length) {
                for (ch in raw) {
                    if (ch.code >= 0x20 && ch.code != 0x7F) append(ch)
                }
            }.trim()
            if (filtered.isEmpty()) return "Phone DSH"
            // Enforce <= 32 characters AND <= 32 UTF-8 bytes to satisfy strict embedded parsers.
            val sb = StringBuilder()
            var utf8Bytes = 0
            for (ch in filtered) {
                if (sb.length >= 32) break
                val chBytes = ch.toString().toByteArray(Charsets.UTF_8).size
                if (utf8Bytes + chBytes > 32) break
                sb.append(ch)
                utf8Bytes += chBytes
            }
            return sb.toString().trim().ifEmpty { "Phone DSH" }
        }

        private fun verifyPairingLeaf(
            leaf: X509Certificate,
            canonicalHost: String,
            clock: Clock,
        ): LanCertificatePin {
            val now = Date.from(clock.instant())
            try {
                leaf.checkValidity(now)
            } catch (expired: CertificateExpiredException) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED, cause = expired)
            } catch (notYetValid: CertificateNotYetValidException) {
                throw LanPinCertificateException(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED, cause = notYetValid)
            }

            if (!AndroidLanPinTrustManager.matchesExactSanDnsName(leaf, canonicalHost)) {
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

            return LanCertificatePin.fromCertificate(leaf)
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

        private fun readPairingAsciiLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString("US-ASCII")
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val end = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                    return String(arr, 0, end, Charsets.US_ASCII)
                }
                if (buf.size() >= MAX_PAIRING_HEADER_LINE_BYTES) {
                    throw MetalioTransferException("HTTP 响应头过长")
                }
                buf.write(b)
            }
        }

        private fun readPairingExact(input: InputStream, length: Int): ByteArray {
            val out = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(out, off, length - off)
                if (n <= 0) break
                off += n
            }
            return if (off == length) out else out.copyOf(off)
        }

        private fun readPairingChunkedBody(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readPairingAsciiLine(input) ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size < 0) throw MetalioTransferException("无效的 HTTP 分块长度")
                if (size == 0) break
                if (out.size() + size > maxBytes) {
                    throw MetalioTransferException("设备配对响应体超过安全上限")
                }
                out.write(readPairingExact(input, size))
                readPairingAsciiLine(input)
            }
            return out.toByteArray()
        }

        private fun readPairingBoundedToEof(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(2048)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                if (out.size() + n > maxBytes) {
                    throw MetalioTransferException("设备配对响应体超过安全上限")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
