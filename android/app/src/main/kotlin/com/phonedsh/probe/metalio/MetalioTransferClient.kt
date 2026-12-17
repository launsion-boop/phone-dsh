// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import android.content.Context
import android.os.Build
import android.util.Base64
import com.phonedsh.bot.metalio.MetalioAppBinding
import com.phonedsh.bot.metalio.MetalioDeviceSnapshot
import com.phonedsh.bot.metalio.MetalioEnrollmentBundle
import com.phonedsh.bot.metalio.MetalioInstallRequest
import com.phonedsh.bot.metalio.MetalioInstalledApp
import com.phonedsh.bot.metalio.MetalioTransportMode
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.probe.AndroidLanPinStore
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.phonedsh.probe.opendevice.OpenDeviceEnrollment

class MetalioTransferException(message: String) : Exception(message)

/**
 * Pure-Kotlin direct-Socket HTTP/1.1 + RFC 6455 WebSocket client for stock unmodified
 * Metalio E-Ink 4 Plus (v2.0.89+) `ap_transfer.cc` on port 80.
 *
 * Keeps Android's app-wide `cleartextTrafficPermitted="false"` intact and structurally
 * rejects non-private IPv4 hosts without DNS resolution.
 */
class MetalioTransferClient(
    rawHost: String,
    private val port: Int = 80,
    private val allowLoopbackForTests: Boolean = false,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
    private val socketFactory: () -> Socket = { Socket() },
) {
    val host: String = MetalioAppBinding.normalizeTransferHost(rawHost)
        ?: if (allowLoopbackForTests && rawHost.trim() == "127.0.0.1") "127.0.0.1" else rawHost.trim()

    private fun validatedAddress(): InetAddress {
        val allowed = MetalioAppBinding.isPrivateLANIPv4(host) || (allowLoopbackForTests && host == "127.0.0.1")
        if (!allowed) {
            throw MetalioTransferException("设备地址「$host」不是合法的局域网内网 IPv4 地址")
        }
        val parts = host.split('.')
        if (parts.size != 4) throw MetalioTransferException("设备地址无效：$host")
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: throw MetalioTransferException("设备地址无效：$host")
            if (v !in 0..255) throw MetalioTransferException("设备地址无效：$host")
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    suspend fun probeStorage(): Triple<Boolean, Long, Long> = withContext(Dispatchers.IO) {
        val (status, data) = httpExchange("GET", "/api/storage")
        if (status !in 200..299) {
            throw MetalioTransferException("设备未响应存储查询 (HTTP $status)，请确认墨水屏正处于「传输」页")
        }
        val obj = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
            ?: throw MetalioTransferException("设备返回了非预期的存储信息")
        Triple(obj.optBoolean("mounted", false), obj.optLong("total", 0L), obj.optLong("free", 0L))
    }

    suspend fun listFiles(path: String): List<MetalioInstalledApp> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(path, "UTF-8")
        val (status, data) = httpExchange("GET", "/api/files?path=$encoded")
        if (status == 404) return@withContext emptyList()
        if (status !in 200..299) {
            throw MetalioTransferException("读取目录失败 (HTTP $status): ${data.toString(Charsets.UTF_8)}")
        }
        val obj = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
            ?: throw MetalioTransferException("设备返回的目录 JSON 无效")
        val items = obj.optJSONArray("items") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until items.length()) {
                val entry = items.optJSONObject(i) ?: continue
                val name = entry.optString("name", "")
                if (name.isEmpty()) continue
                add(
                    MetalioInstalledApp(
                        name = name,
                        isDirectory = entry.optBoolean("dir", false),
                        sizeBytes = entry.optLong("size", 0L),
                    ),
                )
            }
        }
    }

    suspend fun fetchSnapshot(): MetalioDeviceSnapshot {
        val (mounted, total, free) = probeStorage()
        if (!mounted) {
            throw MetalioTransferException("Metalio 未挂载 microSD 卡，请先插卡并退出 U 盘模式")
        }
        val apps = listFiles("/metalio/e-ink/apps").filter { it.isDirectory }
        return MetalioDeviceSnapshot(
            host = host,
            sdMounted = true,
            totalBytes = total,
            freeBytes = free,
            apps = apps,
        )
    }

    suspend fun ensureDirectory(parent: String, name: String) = withContext(Dispatchers.IO) {
        val existing = runCatching { listFiles(parent) }.getOrDefault(emptyList())
        if (existing.any { it.isDirectory && it.name.equals(name, ignoreCase = true) }) return@withContext
        val body = formEncode(listOf("path" to parent, "name" to name))
        val (status, data) = httpExchange(
            method = "POST",
            path = "/mkdir",
            headers = linkedMapOf("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"),
            body = body,
        )
        if (status in 200..299) return@withContext
        val after = runCatching { listFiles(parent) }.getOrDefault(emptyList())
        if (after.any { it.isDirectory && it.name.equals(name, ignoreCase = true) }) return@withContext
        throw MetalioTransferException("创建目录 $name 失败 (HTTP $status): ${data.toString(Charsets.UTF_8)}")
    }

    suspend fun deletePath(path: String, recursive: Boolean = true): Int = withContext(Dispatchers.IO) {
        val body = formEncode(listOf("path" to path, "recursive" to if (recursive) "1" else "0"))
        val (status, data) = httpExchange(
            method = "POST",
            path = "/delete",
            headers = linkedMapOf("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"),
            body = body,
        )
        if (status !in 200..299) {
            throw MetalioTransferException("删除失败 (HTTP $status): ${data.toString(Charsets.UTF_8)}")
        }
        val obj = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
        val err = obj?.optString("error", "").orEmpty()
        if (err.isNotEmpty()) throw MetalioTransferException("删除未完全完成：$err")
        obj?.optInt("deleted", 1) ?: 1
    }

    /** Streams a file over stock `WS ws://<host>/ws/upload` (`encoding: "identity"`). */
    suspend fun uploadFile(
        directory: String,
        fileName: String,
        data: ByteArray,
        replace: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val addr = validatedAddress()
        val socket = socketFactory()
        try {
            socket.connect(InetSocketAddress(addr, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val out = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream())

            val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
            val hostHeader = if (port == 80) host else "$host:$port"
            val handshake = buildString {
                append("GET /ws/upload HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            out.write(handshake.toByteArray(Charsets.US_ASCII))
            out.flush()

            val statusLine = readAsciiLine(input)
                ?: throw MetalioTransferException("WebSocket 握手失败：设备未响应")
            if (!statusLine.contains(" 101 ")) {
                throw MetalioTransferException("WebSocket 握手被拒绝：$statusLine")
            }
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
            }

            val uploadId = "pdsh-${UUID.randomUUID().toString().replace("-", "").take(12).lowercase()}"
            val startJson = JSONObject()
                .put("op", "start")
                .put("id", uploadId)
                .put("path", directory)
                .put("name", fileName)
                .put("size", data.size)
                .put("replace", replace)
                .put("encoding", "identity")
                .toString()
            writeWsFrame(out, opcode = 0x1, payload = startJson.toByteArray(Charsets.UTF_8))

            val dis = DataInputStream(input)
            var chunkSize = 4096
            while (true) {
                val msg = readWsJsonFrame(dis)
                val event = msg.optString("event", "")
                if (event == "error") {
                    throw MetalioTransferException(msg.optString("error", "设备拒绝上传"))
                }
                if (event == "ready") {
                    val negotiated = msg.optInt("chunk", 4096)
                    if (negotiated in 512..32768) chunkSize = negotiated
                    break
                }
            }

            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + chunkSize, data.size)
                writeWsFrame(out, opcode = 0x2, payload = data.copyOfRange(offset, end))
                offset = end
            }

            val finishJson = JSONObject()
                .put("op", "finish")
                .put("id", uploadId)
                .toString()
            writeWsFrame(out, opcode = 0x1, payload = finishJson.toByteArray(Charsets.UTF_8))

            while (true) {
                val msg = readWsJsonFrame(dis)
                val event = msg.optString("event", "")
                val state = msg.optString("state", "")
                if (event == "error" || state == "failed" || state == "cancelled") {
                    throw MetalioTransferException(msg.optString("error", "文件写入失败"))
                }
                if (event == "done" || state == "done") {
                    runCatching { writeWsFrame(out, opcode = 0x8, payload = ByteArray(0)) }
                    return@withContext
                }
            }
        } catch (err: MetalioTransferException) {
            throw err
        } catch (err: Throwable) {
            throw MetalioTransferException("上传文件失败（$host）：${err.message ?: err}")
        } finally {
            runCatching { socket.close() }
        }
    }

    suspend fun installApp(
        elfData: ByteArray,
        elfSha256: String,
        iconXzic: ByteArray,
        request: MetalioInstallRequest,
    ) {
        ensureDirectory("/", "metalio")
        ensureDirectory("/metalio", "e-ink")
        ensureDirectory("/metalio/e-ink", "apps")
        ensureDirectory("/metalio/e-ink/apps", request.name)

        val appDir = "/metalio/e-ink/apps/${request.name}"
        uploadFile(appDir, "${request.name}.elf", elfData, replace = true)

        val manifest = JSONObject()
            .put("id", elfSha256.take(32))
            .put("appId", request.appId)
            .put("installedName", request.name)
            .put("name", request.name)
            .put("nameEn", request.nameEn)
            .put("description", request.description)
            .put("descriptionEn", request.description)
            .put("summary", request.description)
            .put("summaryEn", request.description)
            .put("category", "工具")
            .put("categoryEn", "Tools")
            .put("languages", "zh,en")
            .put("provider", "Phone DSH")
            .put("version", request.version)
            .put("sha256", elfSha256)
            .put("target", "esp32s31")
            .put("abiVersion", 1)
            .put("size", elfData.size)
        if (iconXzic.size == 2064) {
            val b64 = Base64.encodeToString(iconXzic, Base64.NO_WRAP)
            if (b64.length == 2752) manifest.put("icon", b64)
        }
        uploadFile(appDir, "manifest.json", manifest.toString().toByteArray(Charsets.UTF_8), replace = true)
    }

    private fun httpExchange(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ): Pair<Int, ByteArray> {
        val addr = validatedAddress()
        val socket = socketFactory()
        try {
            socket.connect(InetSocketAddress(addr, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val hostHeader = if (port == 80) host else "$host:$port"
            val reqHead = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Connection: close\r\n")
                if (body.isNotEmpty() || method == "POST") {
                    append("Content-Length: ").append(body.size).append("\r\n")
                }
                for ((k, v) in headers) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(reqHead.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readAsciiLine(input)
                ?: throw MetalioTransferException("设备未响应 HTTP 请求")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw MetalioTransferException("无效的 HTTP 响应：$statusLine")
            var contentLength = -1
            var chunked = false
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                if (key == "content-length") contentLength = value.toIntOrNull() ?: -1
                if (key == "transfer-encoding" && value.contains("chunked", ignoreCase = true)) chunked = true
            }
            val respBody = when {
                chunked -> readChunkedBody(input)
                contentLength >= 0 -> readExact(input, contentLength)
                else -> input.readBytes()
            }
            return statusCode to respBody
        } catch (err: MetalioTransferException) {
            throw err
        } catch (err: Throwable) {
            throw MetalioTransferException("无法连接 Metalio（$host）：${err.message ?: err}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private companion object {
        private val rng = SecureRandom()

        fun formEncode(pairs: List<Pair<String, String>>): ByteArray =
            pairs.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }.toByteArray(Charsets.UTF_8)

        fun readAsciiLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString("US-ASCII")
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val end = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                    return String(arr, 0, end, Charsets.US_ASCII)
                }
                buf.write(b)
            }
        }

        fun readExact(input: InputStream, length: Int): ByteArray {
            val out = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(out, off, length - off)
                if (n <= 0) break
                off += n
            }
            return if (off == length) out else out.copyOf(off)
        }

        fun readChunkedBody(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readAsciiLine(input) ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) break
                out.write(readExact(input, size))
                readAsciiLine(input) // trailing CRLF
            }
            return out.toByteArray()
        }

        fun writeWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
            val mask = ByteArray(4).also { rng.nextBytes(it) }
            val head = ByteArrayOutputStream()
            head.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> head.write(0x80 or len)
                len <= 65535 -> {
                    head.write(0x80 or 126)
                    head.write((len shr 8) and 0xFF)
                    head.write(len and 0xFF)
                }
                else -> {
                    head.write(0x80 or 127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        head.write(((l ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            head.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            out.write(head.toByteArray())
            if (len > 0) out.write(masked)
            out.flush()
        }

        fun readWsJsonFrame(dis: DataInputStream): JSONObject {
            while (true) {
                val b0 = dis.readUnsignedByte()
                val b1 = dis.readUnsignedByte()
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = dis.readUnsignedShort().toLong()
                else if (len == 127L) len = dis.readLong()
                val mask = if (masked) ByteArray(4).also { dis.readFully(it) } else null
                val payload = ByteArray(len.toInt())
                if (payload.isNotEmpty()) dis.readFully(payload)
                if (mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
                if (opcode == 0x8) throw MetalioTransferException("设备关闭了上传连接")
                if (opcode == 0x9 || opcode == 0xA) continue
                val text = payload.toString(Charsets.UTF_8)
                return runCatching { JSONObject(text) }.getOrNull()
                    ?: throw MetalioTransferException("设备返回了非 JSON 上传状态")
            }
        }
    }
}

data class BoundMetalioDevice(
    val url: String?,
    val host: String,
    val port: Int,
    val name: String,
    val isOnline: Boolean,
    val isStock: Boolean,
)

data class MetalioTransferUiState(
    val activeHost: String? = null,
    val lastHost: String = "",
    val activeTransport: MetalioTransportMode? = null,
    val lastTransport: MetalioTransportMode = MetalioTransportMode.STOCK,
    val activeEndpointUrl: String? = null,
    val lastEndpointUrl: String = "",
    val deviceTitle: String = "",
    val deviceChip: String = "",
    val deviceFwVersion: String = "",
    val snapshot: MetalioDeviceSnapshot? = null,
    val connecting: Boolean = false,
    val errorText: String = "",
    val discovering: Boolean = false,
    val discoveredDevices: List<DiscoveredMetalioDevice> = emptyList(),
    val boundDevices: List<BoundMetalioDevice> = emptyList(),
    val activePairing: MetalioLanPairingSession? = null,
)

/**
 * App-level controller coordinating BOTH Metalio transports:
 * 1. `open-device-v1` SPKI-pinned LAN HTTPS + MCP + binary `/metalio/apps/upload`
 * 2. Stock unmodified v2.0.89 LAN/AP HTTP + WebSocket transfer (`ap_transfer`)
 */
class MetalioTransferController internal constructor(
    context: Context,
    val firmwareBuilder: AndroidFirmwareBuilder,
    private val pinStoreOverride: AndroidLanPinStore? = null,
    private val openDeviceClientOverride: MetalioOpenDeviceClient? = null,
) {
    private val appContext: Context = context.applicationContext

    constructor(
        context: Context,
        firmwareBuilder: AndroidFirmwareBuilder,
    ) : this(
        context = context,
        firmwareBuilder = firmwareBuilder,
        pinStoreOverride = null,
        openDeviceClientOverride = null,
    )

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pinStore: AndroidLanPinStore by lazy {
        pinStoreOverride ?: AndroidLanPinStore.active() ?: AndroidLanPinStore.install(
            context = appContext,
            secureStore = AndroidSecureStore(appContext),
        )
    }
    private val mdnsResolver: com.phonedsh.probe.AndroidMdnsHostResolver by lazy {
        com.phonedsh.probe.AndroidMdnsHostResolver(appContext)
    }
    private val openDeviceClient: MetalioOpenDeviceClient by lazy {
        openDeviceClientOverride ?: MetalioOpenDeviceClient(
            pinStore = pinStore,
            hostResolver = mdnsResolver::resolve,
        )
    }
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lanDiscovery: MetalioLanDiscovery by lazy {
        MetalioLanDiscovery(
            context = appContext,
            isEnrolled = ::hasEnrolledCredentials,
        )
    }
    private var discoveryCollectJob: Job? = null
    private var discoveryFlagCollectJob: Job? = null
    private var pairingJob: Job? = null
    private val boundRefreshMutex = Mutex()

    private val _state = MutableStateFlow(
        run {
            val savedTransport = when (prefs.getString(KEY_LAST_TRANSPORT, "")) {
                MetalioTransportMode.OPEN_DEVICE.wire -> MetalioTransportMode.OPEN_DEVICE
                else -> MetalioTransportMode.STOCK
            }
            MetalioTransferUiState(
                lastHost = prefs.getString(KEY_LAST_HOST, "").orEmpty(),
                lastTransport = savedTransport,
                lastEndpointUrl = prefs.getString(KEY_LAST_ENDPOINT_URL, "").orEmpty(),
            )
        },
    )
    val state: StateFlow<MetalioTransferUiState> = _state.asStateFlow()

    val activeHost: String? get() = _state.value.activeHost
    val lastHost: String get() = _state.value.lastHost
    val activeTransport: MetalioTransportMode? get() = _state.value.activeTransport
    val activeEndpointUrl: String? get() = _state.value.activeEndpointUrl

    /** Starts lightweight mDNS `_pdsh-mcp._tcp.` discovery and mirrors results into [state]. */
    fun startLanDiscovery() {
        if (discoveryCollectJob == null) {
            discoveryCollectJob = controllerScope.launch {
                lanDiscovery.devices.collect { list ->
                    _state.value = _state.value.copy(discoveredDevices = list)
                }
            }
        }
        if (discoveryFlagCollectJob == null) {
            discoveryFlagCollectJob = controllerScope.launch {
                lanDiscovery.discovering.collect { active ->
                    _state.value = _state.value.copy(discovering = active)
                }
            }
        }
        lanDiscovery.start()
        lanDiscovery.refreshEnrolledFlags()
        refreshBoundDevices()
    }

    /** Rebuilds [MetalioTransferUiState.boundDevices] off the main thread from persisted SPKI pins + active stock connection. */
    fun refreshBoundDevices() {
        controllerScope.launch(Dispatchers.IO) {
            refreshBoundDevicesNow()
        }
    }

    /** Suspend helper executing pin-store and Keystore credential checks on [Dispatchers.IO]. */
    internal suspend fun refreshBoundDevicesNow() = withContext(Dispatchers.IO) {
        boundRefreshMutex.withLock {
            val cur = _state.value
            val activeUrl = cur.activeEndpointUrl
            val activeHostLower = cur.activeHost?.lowercase()
            val seen = LinkedHashSet<String>()
            val items = mutableListOf<BoundMetalioDevice>()
            val entries = runCatching { pinStore.allEntries() }.getOrDefault(emptyList())
            for (entry in entries) {
                if (!runCatching { pinStore.hasCredential(entry.url) }.getOrDefault(false)) continue
                val key = "${entry.host.lowercase()}:${entry.port}"
                if (!seen.add(key)) continue
                val online = (activeUrl != null && entry.url.equals(activeUrl, ignoreCase = true)) ||
                    (cur.activeTransport == MetalioTransportMode.OPEN_DEVICE &&
                        activeHostLower != null &&
                        entry.host.equals(activeHostLower, ignoreCase = true))
                val discoveredName = cur.discoveredDevices.firstOrNull {
                    it.host.equals(entry.host, ignoreCase = true)
                }?.serviceName
                val name = when {
                    online && cur.deviceTitle.isNotBlank() -> cur.deviceTitle
                    !discoveredName.isNullOrBlank() -> discoveredName
                    entry.displayName.isNotBlank() && !entry.displayName.equals(entry.host, ignoreCase = true) -> entry.displayName
                    else -> DEFAULT_DEVICE_NAME
                }
                items.add(
                    BoundMetalioDevice(
                        url = entry.url,
                        host = entry.host,
                        port = entry.port,
                        name = name,
                        isOnline = online,
                        isStock = false,
                    ),
                )
            }
            items.sortByDescending { it.isOnline }
            if (cur.activeTransport == MetalioTransportMode.STOCK && !cur.activeHost.isNullOrBlank()) {
                items.add(
                    0,
                    BoundMetalioDevice(
                        url = null,
                        host = cur.activeHost,
                        port = 80,
                        name = DEFAULT_DEVICE_NAME,
                        isOnline = true,
                        isStock = true,
                    ),
                )
            }
            _state.update { it.copy(boundDevices = items) }
        }
    }

    /** Forgets a single enrolled open-device endpoint off the main thread without clearing sibling bound devices. */
    fun forgetOpenDevice(url: String) {
        val cur = _state.value
        val matchesActive = cur.activeEndpointUrl?.equals(url, ignoreCase = true) == true
        if (matchesActive) {
            cancelLanPairing()
        }
        controllerScope.launch(Dispatchers.IO) {
            forgetOpenDeviceNow(url)
        }
    }

    /** Suspend helper forgetting one enrolled open-device endpoint and refreshing bound devices on [Dispatchers.IO]. */
    internal suspend fun forgetOpenDeviceNow(url: String) = withContext(Dispatchers.IO) {
        val cur = _state.value
        val matchesActive = cur.activeEndpointUrl?.equals(url, ignoreCase = true) == true
        val matchesLast = cur.lastEndpointUrl.equals(url, ignoreCase = true)
        runCatching { openDeviceClient.forget(url) }
        if (matchesLast) {
            prefs.edit()
                .remove(KEY_LAST_HOST)
                .remove(KEY_LAST_TRANSPORT)
                .remove(KEY_LAST_ENDPOINT_URL)
                .apply()
        }
        _state.update { state ->
            state.copy(
                activeHost = if (matchesActive) null else state.activeHost,
                activeTransport = if (matchesActive) null else state.activeTransport,
                activeEndpointUrl = if (matchesActive) null else state.activeEndpointUrl,
                deviceTitle = if (matchesActive) "" else state.deviceTitle,
                deviceChip = if (matchesActive) "" else state.deviceChip,
                deviceFwVersion = if (matchesActive) "" else state.deviceFwVersion,
                snapshot = if (matchesActive) null else state.snapshot,
                lastHost = if (matchesLast) "" else state.lastHost,
                lastTransport = if (matchesLast) MetalioTransportMode.STOCK else state.lastTransport,
                lastEndpointUrl = if (matchesLast) "" else state.lastEndpointUrl,
                errorText = "",
            )
        }
        lanDiscovery.refreshEnrolledFlags()
        refreshBoundDevicesNow()
    }

    /** Cleanly stops mDNS `_pdsh-mcp._tcp.` discovery. */
    fun stopLanDiscovery() {
        lanDiscovery.stop()
    }

    /** Whether `(host, port)` already has both enrolled SPKI pins and a host-private Bearer token. */
    fun hasEnrolledCredentials(host: String, port: Int): Boolean {
        val canonical = MetalioAppBinding.canonicalLANHostname(host) ?: return false
        if (port !in 1..65535) return false
        val entry = pinStore.entry(canonical, port) ?: return false
        return pinStore.hasCredential(entry.url)
    }

    /**
     * Runs the `pdsh-lan-pair-v1` 2-step on-device tap pairing:
     * 1. Probes leaf cert SAN/validity/EKU and POSTs `/pair/request`.
     * 2. Publishes the in-memory pairing session into [MetalioTransferUiState.activePairing].
     * 3. Polls `/pair/poll` every 1.2 s pinned strictly to `candidatePin`.
     * 4. On user approval on the E-Ink screen, enrolls pins + Bearer token and connects to `/mcp`.
     */
    fun startLanPairing(
        host: String,
        port: Int,
        clientName: String = defaultClientName(),
        onApproved: ((MetalioDeviceSnapshot) -> Unit)? = null,
    ) {
        pairingJob?.cancel()
        val canonicalHost = MetalioAppBinding.canonicalLANHostname(host)
        if (canonicalHost == null || port !in 1..65535) {
            _state.update {
                it.copy(
                    connecting = false,
                    activePairing = null,
                    errorText = "无效的 Metalio 局域网主机地址：$host:$port",
                )
            }
            return
        }

        _state.update {
            it.copy(
                connecting = true,
                activePairing = null,
                errorText = "",
            )
        }

        val resolveAddr: (String) -> InetAddress = { targetHost ->
            lanDiscovery.cachedAddress(targetHost) ?: mdnsResolver.resolve(targetHost)
        }

        pairingJob = controllerScope.launch {
            try {
                val session = openDeviceClient.requestLanPairing(
                    host = canonicalHost,
                    port = port,
                    clientName = clientName,
                    resolveAddress = resolveAddr,
                )
                _state.update {
                    it.copy(
                        connecting = false,
                        activePairing = session,
                        errorText = "",
                    )
                }

                val deadlineMs = System.currentTimeMillis() + (session.expiresIn + 5) * 1_000L
                while (isActive) {
                    delay(PAIR_POLL_INTERVAL_MS)
                    if (!isActive) return@launch
                    when (val outcome = openDeviceClient.pollLanPairing(session, resolveAddress = resolveAddr)) {
                        MetalioLanPairingPollOutcome.Pending -> {
                            if (System.currentTimeMillis() >= deadlineMs) {
                                _state.update {
                                    it.copy(
                                        connecting = false,
                                        activePairing = null,
                                        errorText = "配对等待超时，请重新点击配对",
                                    )
                                }
                                return@launch
                            }
                        }
                        MetalioLanPairingPollOutcome.Denied -> {
                            _state.update {
                                it.copy(
                                    connecting = false,
                                    activePairing = null,
                                    errorText = "墨水屏已拒绝配对请求",
                                )
                            }
                            return@launch
                        }
                        MetalioLanPairingPollOutcome.Expired -> {
                            _state.update {
                                it.copy(
                                    connecting = false,
                                    activePairing = null,
                                    errorText = "配对请求已过期，请重新点击配对",
                                )
                            }
                            return@launch
                        }
                        is MetalioLanPairingPollOutcome.Approved -> {
                            _state.update {
                                it.copy(
                                    connecting = true,
                                    errorText = "",
                                )
                            }
                            val connectResult = connectOpenDevice(outcome.bundle)
                            _state.update {
                                it.copy(
                                    activePairing = null,
                                )
                            }
                            lanDiscovery.refreshEnrolledFlags()
                            connectResult.onSuccess { snap ->
                                onApproved?.invoke(snap)
                            }
                            return@launch
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                com.phonedsh.probe.AndroidMdnsHostResolver.invalidate(canonicalHost)
                _state.update {
                    it.copy(
                        connecting = false,
                        activePairing = null,
                        errorText = err.message ?: "局域网配对失败",
                    )
                }
            }
        }
    }

    /** Cancels any active LAN pairing attempt and clears pairing UI state. */
    fun cancelLanPairing() {
        pairingJob?.cancel()
        pairingJob = null
        _state.update {
            it.copy(
                connecting = false,
                activePairing = null,
            )
        }
    }

    /**
     * Connects to Metalio, auto-detecting transport from [rawHost]:
     * - JSON starting with `{` → `open-device-v1` enrollment bundle (`pdsh-enroll-v1`)
     * - Canonical `https://...` URL → reconnect already-enrolled `open-device-v1` endpoint
     * - Private LAN IPv4 / `http://<private-ipv4>` → stock v2.0.89 HTTP/WS
     * - Previously enrolled `open-device-v1` hostname (e.g. a canonical `<device>.local` mDNS host) → reconnect via stored pin & token
     */
    suspend fun connect(rawHost: String?): Result<MetalioDeviceSnapshot> {
        val trimmed = rawHost?.trim().orEmpty()
        if (trimmed.startsWith("{")) {
            return connectOpenDevice(trimmed)
        }
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            return reconnectOpenDeviceUrl(trimmed)
        }
        if (trimmed.isEmpty()) {
            val cur = _state.value
            if (cur.lastTransport == MetalioTransportMode.OPEN_DEVICE && cur.lastEndpointUrl.isNotBlank()) {
                return reconnectOpenDeviceUrl(cur.lastEndpointUrl)
            }
        }
        val stockCandidate = trimmed.ifEmpty { MetalioAppBinding.DEFAULT_HOTSPOT_HOST }
        val normalizedStock = MetalioAppBinding.normalizeTransferHost(stockCandidate)
        if (normalizedStock != null) {
            return connectStock(normalizedStock)
        }

        // Check if caller passed a saved open-device-v1 hostname (e.g. during reconnect from Bot info / ConnectorsPage).
        val enrolledUrl = resolveEnrolledOpenDeviceUrl(trimmed)
        if (enrolledUrl != null) {
            return reconnectOpenDeviceUrl(enrolledUrl)
        }

        val err = MetalioTransferException(
            "请输入合法的局域网 IP（如 192.168.4.1），或粘贴 Open-Device HTTPS 注册包（pdsh-enroll-v1 JSON）",
        )
        _state.value = _state.value.copy(errorText = err.message.orEmpty())
        return Result.failure(err)
    }

    /** Enrolls and connects via `open-device-v1` `pdsh-enroll-v1` JSON string. */
    suspend fun connectOpenDevice(enrollmentJson: String): Result<MetalioDeviceSnapshot> {
        val parsed = OpenDeviceEnrollment.parse(enrollmentJson)
        val bundle = parsed?.let {
            MetalioEnrollmentBundle(
                version = it.version,
                url = it.url,
                host = it.host,
                port = it.port,
                pins = it.pins,
                token = it.token,
            )
        }
            ?: return Result.failure<MetalioDeviceSnapshot>(
                MetalioTransferException(
                    "无效的 Open-Device 注册包（需要 ≤512 字节 pdsh-enroll-v1 JSON，含规范 https://<host>[:port]/mcp、1–2 个 sha256/ SPKI 指纹与 32–128 字符令牌）",
                ),
            ).also { res ->
                _state.value = _state.value.copy(errorText = res.exceptionOrNull()?.message.orEmpty())
            }
        return connectOpenDevice(bundle)
    }

    /** Enrolls pins + Bearer token in [AndroidLanPinStore] (`SecureStore`) and connects over pinned TLS 1.2+. */
    suspend fun connectOpenDevice(bundle: MetalioEnrollmentBundle): Result<MetalioDeviceSnapshot> {
        _state.value = _state.value.copy(connecting = true, errorText = "")
        return runCatching {
            withContext(Dispatchers.IO) {
                openDeviceClient.enroll(bundle)
            }
            val result = openDeviceClient.fetchSnapshotWithMeta(bundle.url, bundle.token)
            withContext(Dispatchers.IO) {
                prefs.edit()
                    .putString(KEY_LAST_HOST, bundle.host)
                    .putString(KEY_LAST_TRANSPORT, MetalioTransportMode.OPEN_DEVICE.wire)
                    .putString(KEY_LAST_ENDPOINT_URL, bundle.url)
                    .apply()
            }
            _state.value = _state.value.copy(
                activeHost = bundle.host,
                lastHost = bundle.host,
                activeTransport = MetalioTransportMode.OPEN_DEVICE,
                lastTransport = MetalioTransportMode.OPEN_DEVICE,
                activeEndpointUrl = bundle.url,
                lastEndpointUrl = bundle.url,
                deviceTitle = result.meta?.title.orEmpty(),
                deviceChip = result.meta?.chip.orEmpty(),
                deviceFwVersion = result.meta?.fwVersion.orEmpty(),
                snapshot = result.snapshot,
                connecting = false,
                errorText = "",
            )
            cacheDeviceSkills(result, bundle.host)
            lanDiscovery.refreshEnrolledFlags()
            refreshBoundDevices()
            result.snapshot
        }.onFailure { err ->
            com.phonedsh.probe.AndroidMdnsHostResolver.invalidate(bundle.host)
            val sanitized = MetalioOpenDeviceClient.redactToken(err.message ?: err.toString(), bundle.token)
            _state.value = _state.value.copy(
                connecting = false,
                errorText = sanitized,
            )
        }
    }

    /** `device-skills.md` §5: caches under every binding key this device may be bound by. */
    private fun cacheDeviceSkills(result: MetalioOpenDeviceConnectResult, host: String) {
        listOfNotNull(result.meta?.deviceId, host)
            .mapNotNull { com.phonedsh.bot.devicebot.DeviceBotKey.metalio(it) }
            .forEach { com.phonedsh.bot.deviceskills.DeviceSkillCache.shared.store(result.skills, it) }
    }

    /** Reconnects an already-enrolled `open-device-v1` endpoint using its stored SPKI pin & SecureStore token. */
    suspend fun reconnectOpenDeviceUrl(url: String): Result<MetalioDeviceSnapshot> {
        val (enrolled, token) = withContext(Dispatchers.IO) {
            val e = pinStore.entry(url)
            val t = e?.let { openDeviceClient.readStoredToken(it.url) }
            e to t
        }
        if (enrolled == null) {
            return Result.failure<MetalioDeviceSnapshot>(
                MetalioTransferException("设备尚未注册 SPKI 公钥指纹，请粘贴 pdsh-enroll-v1 注册包完成配对"),
            ).also { res ->
                _state.value = _state.value.copy(errorText = res.exceptionOrNull()?.message.orEmpty())
            }
        }
        if (token == null) {
            return Result.failure<MetalioDeviceSnapshot>(
                MetalioTransferException("未找到已保存的设备鉴权令牌，请重新粘贴 pdsh-enroll-v1 注册包"),
            ).also { res ->
                _state.value = _state.value.copy(errorText = res.exceptionOrNull()?.message.orEmpty())
            }
        }
        _state.value = _state.value.copy(connecting = true, errorText = "")
        return runCatching {
            val result = openDeviceClient.fetchSnapshotWithMeta(enrolled.url, token)
            withContext(Dispatchers.IO) {
                prefs.edit()
                    .putString(KEY_LAST_HOST, enrolled.host)
                    .putString(KEY_LAST_TRANSPORT, MetalioTransportMode.OPEN_DEVICE.wire)
                    .putString(KEY_LAST_ENDPOINT_URL, enrolled.url)
                    .apply()
            }
            _state.value = _state.value.copy(
                activeHost = enrolled.host,
                lastHost = enrolled.host,
                activeTransport = MetalioTransportMode.OPEN_DEVICE,
                lastTransport = MetalioTransportMode.OPEN_DEVICE,
                activeEndpointUrl = enrolled.url,
                lastEndpointUrl = enrolled.url,
                deviceTitle = result.meta?.title.orEmpty(),
                deviceChip = result.meta?.chip.orEmpty(),
                deviceFwVersion = result.meta?.fwVersion.orEmpty(),
                snapshot = result.snapshot,
                connecting = false,
                errorText = "",
            )
            cacheDeviceSkills(result, enrolled.host)
            lanDiscovery.refreshEnrolledFlags()
            refreshBoundDevices()
            result.snapshot
        }.onFailure { err ->
            com.phonedsh.probe.AndroidMdnsHostResolver.invalidate(enrolled.host)
            val sanitized = MetalioOpenDeviceClient.redactToken(err.message ?: err.toString(), token)
            _state.value = _state.value.copy(
                connecting = false,
                errorText = sanitized,
            )
        }
    }

    private suspend fun connectStock(normalizedHost: String): Result<MetalioDeviceSnapshot> {
        _state.value = _state.value.copy(connecting = true, errorText = "")
        return runCatching {
            val snap = MetalioTransferClient(normalizedHost).fetchSnapshot()
            prefs.edit()
                .putString(KEY_LAST_HOST, normalizedHost)
                .putString(KEY_LAST_TRANSPORT, MetalioTransportMode.STOCK.wire)
                .remove(KEY_LAST_ENDPOINT_URL)
                .apply()
            _state.value = _state.value.copy(
                activeHost = normalizedHost,
                lastHost = normalizedHost,
                activeTransport = MetalioTransportMode.STOCK,
                lastTransport = MetalioTransportMode.STOCK,
                activeEndpointUrl = null,
                lastEndpointUrl = "",
                deviceTitle = "",
                deviceChip = "",
                deviceFwVersion = "",
                snapshot = snap,
                connecting = false,
                errorText = "",
            )
            refreshBoundDevices()
            snap
        }.onFailure { err ->
            _state.value = _state.value.copy(
                connecting = false,
                errorText = err.message ?: err.toString(),
            )
        }
    }

    suspend fun listApps(): Result<MetalioDeviceSnapshot> {
        val cur = _state.value
        val openUrl = activeOrLastOpenDeviceUrl(cur)
        if (openUrl != null) {
            return reconnectOpenDeviceUrl(openUrl)
        }
        val host = cur.activeHost ?: cur.lastHost.takeIf { it.isNotEmpty() }
            ?: return Result.failure(MetalioTransferException("not_connected"))
        return connect(host)
    }

    suspend fun installApp(
        elfData: ByteArray,
        elfSha256: String,
        iconXzic: ByteArray,
        request: MetalioInstallRequest,
    ): Result<Pair<String, Int>> {
        val cur = _state.value
        val start = System.currentTimeMillis()
        val openUrl = activeOrLastOpenDeviceUrl(cur)
        if (openUrl != null) {
            val enrolled = pinStore.entry(openUrl)
                ?: return Result.failure(MetalioTransferException("not_connected"))
            val token = openDeviceClient.readStoredToken(enrolled.url)
                ?: return Result.failure(MetalioTransferException("not_connected"))
            return runCatching {
                openDeviceClient.installApp(enrolled.url, token, elfData, elfSha256, iconXzic, request)
                val snap = runCatching { openDeviceClient.fetchSnapshot(enrolled.url, token) }.getOrNull()
                if (snap != null) _state.value = _state.value.copy(snapshot = snap)
                enrolled.host to (System.currentTimeMillis() - start).toInt()
            }
        }
        val host = cur.activeHost ?: cur.lastHost.takeIf { it.isNotEmpty() }
            ?: return Result.failure(MetalioTransferException("not_connected"))
        return runCatching {
            val client = MetalioTransferClient(host)
            client.installApp(elfData, elfSha256, iconXzic, request)
            val snap = runCatching { client.fetchSnapshot() }.getOrNull()
            if (snap != null) _state.value = _state.value.copy(snapshot = snap)
            host to (System.currentTimeMillis() - start).toInt()
        }
    }

    suspend fun removeApp(name: String): Result<Pair<String, Int>> {
        val cur = _state.value
        val openUrl = activeOrLastOpenDeviceUrl(cur)
        if (openUrl != null) {
            val enrolled = pinStore.entry(openUrl)
                ?: return Result.failure(MetalioTransferException("not_connected"))
            val token = openDeviceClient.readStoredToken(enrolled.url)
                ?: return Result.failure(MetalioTransferException("not_connected"))
            return runCatching {
                val deleted = openDeviceClient.removeApp(enrolled.url, token, name)
                val snap = runCatching { openDeviceClient.fetchSnapshot(enrolled.url, token) }.getOrNull()
                if (snap != null) _state.value = _state.value.copy(snapshot = snap)
                enrolled.host to deleted
            }
        }
        val host = cur.activeHost ?: cur.lastHost.takeIf { it.isNotEmpty() }
            ?: return Result.failure(MetalioTransferException("not_connected"))
        return runCatching {
            val client = MetalioTransferClient(host)
            val deleted = client.deletePath("/metalio/e-ink/apps/$name", recursive = true)
            val snap = runCatching { client.fetchSnapshot() }.getOrNull()
            if (snap != null) _state.value = _state.value.copy(snapshot = snap)
            host to deleted
        }
    }

    fun disconnect(clearSavedHost: Boolean = false) {
        cancelLanPairing()
        val cur = _state.value
        if (clearSavedHost) {
            val urlToForget = cur.activeEndpointUrl ?: cur.lastEndpointUrl.takeIf { it.isNotBlank() }
            if (urlToForget != null) {
                runCatching { openDeviceClient.forget(urlToForget) }
            }
            prefs.edit()
                .remove(KEY_LAST_HOST)
                .remove(KEY_LAST_TRANSPORT)
                .remove(KEY_LAST_ENDPOINT_URL)
                .apply()
            lanDiscovery.refreshEnrolledFlags()
        }
        _state.value = MetalioTransferUiState(
            lastHost = if (clearSavedHost) "" else cur.lastHost,
            lastTransport = if (clearSavedHost) MetalioTransportMode.STOCK else cur.lastTransport,
            lastEndpointUrl = if (clearSavedHost) "" else cur.lastEndpointUrl,
            discovering = cur.discovering,
            discoveredDevices = cur.discoveredDevices,
        )
        refreshBoundDevices()
    }

    private fun activeOrLastOpenDeviceUrl(cur: MetalioTransferUiState): String? {
        if (cur.activeTransport == MetalioTransportMode.OPEN_DEVICE && !cur.activeEndpointUrl.isNullOrBlank()) {
            return cur.activeEndpointUrl
        }
        if (cur.activeTransport == null &&
            cur.lastTransport == MetalioTransportMode.OPEN_DEVICE &&
            cur.lastEndpointUrl.isNotBlank()
        ) {
            return cur.lastEndpointUrl
        }
        return null
    }

    private fun resolveEnrolledOpenDeviceUrl(candidateHost: String): String? {
        val lower = candidateHost.trim().lowercase()
        if (lower.isEmpty()) return null
        val cur = _state.value
        if (cur.lastTransport == MetalioTransportMode.OPEN_DEVICE &&
            cur.lastEndpointUrl.isNotBlank() &&
            (cur.lastHost.equals(lower, ignoreCase = true) ||
                cur.lastHost.replace('.', '-').equals(lower, ignoreCase = true))
        ) {
            return cur.lastEndpointUrl
        }
        return pinStore.allEntries().firstOrNull { entry ->
            entry.host.equals(lower, ignoreCase = true) ||
                entry.host.replace('.', '-').equals(lower, ignoreCase = true)
        }?.url
    }

    companion object {
        const val DEFAULT_DEVICE_NAME: String = "Metalio E-Ink"
        private const val PREFS_NAME = "pdsh_metalio_transfer"
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_LAST_TRANSPORT = "last_transport"
        private const val KEY_LAST_ENDPOINT_URL = "last_endpoint_url"
        private const val PAIR_POLL_INTERVAL_MS = 1_200L

        /**
         * Parses a canonical `.local` LAN DNS hostname (with optional `:port` or
         * `https://<host>.local[:port]/mcp`). Raw IP literals fail closed because
         * `open-device-v1` requires a DNS SAN hostname.
         */
        fun parseManualAddress(raw: String): Pair<String, Int>? {
            var cleaned = raw.trim()
            if (cleaned.isEmpty()) return null
            if (cleaned.contains("://")) {
                val parsed = runCatching { java.net.URI(cleaned) }.getOrNull() ?: return null
                val host = parsed.host ?: return null
                val port = if (parsed.port in 1..65535) parsed.port else 443
                val canonical = MetalioAppBinding.canonicalLANHostname(host) ?: return null
                return canonical to port
            }
            val slash = cleaned.indexOf('/')
            if (slash >= 0) cleaned = cleaned.substring(0, slash)
            var hostPart = cleaned
            var port = 443
            val colon = cleaned.lastIndexOf(':')
            if (colon > 0 && cleaned.indexOf(':') == colon) {
                val parsedPort = cleaned.substring(colon + 1).toIntOrNull() ?: return null
                if (parsedPort !in 1..65535) return null
                hostPart = cleaned.substring(0, colon)
                port = parsedPort
            }
            val canonical = MetalioAppBinding.canonicalLANHostname(hostPart) ?: return null
            return canonical to port
        }

        private fun defaultClientName(): String {
            val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
            return model.ifEmpty { "Phone DSH" }.take(32)
        }
    }
}
