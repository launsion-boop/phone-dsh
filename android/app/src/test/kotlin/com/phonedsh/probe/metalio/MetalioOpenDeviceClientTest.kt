// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.bot.metalio.MetalioAppBinding
import com.phonedsh.bot.metalio.MetalioEnrollmentBundle
import com.phonedsh.bot.metalio.MetalioInstallRequest
import com.phonedsh.bot.metalio.MetalioTransportMode
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.probe.AndroidLanPinStore
import com.phonedsh.probe.LanCertificatePin
import com.phonedsh.probe.opendevice.OpenDeviceLanPair
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetalioOpenDeviceClientTest {
    private val fixedNow: Instant = Instant.parse("2027-01-15T12:00:00Z")
    private val fixedClock: Clock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val testHost: String = "metalio-a1b2c3.local"
    private val testToken: String = "pdsh-metalio-secret-bearer-token-0123456789"

    private class FakeSecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        val values = LinkedHashMap<String, ByteArray>()

        override suspend fun put(key: String, value: ByteArray) {
            values[key] = value.copyOf()
        }

        override suspend fun get(key: String): SecureLookup =
            values[key]?.let { SecureLookup.Found(it.copyOf()) } ?: SecureLookup.Absent

        override suspend fun delete(key: String) {
            values.remove(key)
        }
    }

    private data class RecordedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val sniHost: String?,
    )

    private data class HttpResponseSpec(
        val status: Int,
        val headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
        val body: ByteArray = ByteArray(0),
    )

    private class InProcessTlsServer(
        keyPair: KeyPair,
        cert: X509Certificate,
        private val handler: (RecordedHttpRequest) -> HttpResponseSpec,
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<RecordedHttpRequest>()
        val httpBytesReceived = AtomicInteger(0)
        private val running = AtomicBoolean(true)
        private val serverSocket: SSLServerSocket
        private val acceptThread: Thread

        val port: Int get() = serverSocket.localPort

        init {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            ks.setKeyEntry("server", keyPair.private, charArrayOf(), arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, charArrayOf())
            val sslCtx = SSLContext.getInstance("TLSv1.2")
            sslCtx.init(kmf.keyManagers, null, null)

            serverSocket = sslCtx.serverSocketFactory.createServerSocket(0, 16, InetAddress.getLoopbackAddress()) as SSLServerSocket
            serverSocket.enabledProtocols = serverSocket.supportedProtocols
                .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                .toTypedArray()

            acceptThread = Thread({
                while (running.get()) {
                    val sock = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: Throwable) {
                        break
                    }
                    Thread({ handleClient(sock) }, "metalio-tls-test-conn").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, "metalio-tls-test-accept").apply {
                isDaemon = true
                start()
            }
        }

        private fun handleClient(sock: SSLSocket) {
            try {
                sock.soTimeout = 5_000
                sock.startHandshake()
                val sni = sock.session?.let {
                    runCatching {
                        val method = it.javaClass.getMethod("getRequestedServerNames")
                        @Suppress("UNCHECKED_CAST")
                        (method.invoke(it) as? List<*>)
                            ?.filterIsInstance<SNIHostName>()
                            ?.firstOrNull()
                            ?.asciiName
                    }.getOrNull()
                }
                val input = BufferedInputStream(sock.inputStream)
                val firstByte = input.read()
                if (firstByte == -1) return
                httpBytesReceived.incrementAndGet()
                val requestLineBuf = ByteArrayOutputStream().apply { write(firstByte) }
                while (true) {
                    val b = input.read()
                    if (b == -1) break
                    httpBytesReceived.incrementAndGet()
                    if (b == '\n'.code) break
                    requestLineBuf.write(b)
                }
                val requestLine = requestLineBuf.toString("US-ASCII").trimEnd('\r')
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1]

                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLineCounting(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(contentLength)
                var off = 0
                while (off < contentLength) {
                    val n = input.read(body, off, contentLength - off)
                    if (n <= 0) break
                    httpBytesReceived.addAndGet(n)
                    off += n
                }
                val recorded = RecordedHttpRequest(method, path, headers, body.copyOf(off), sni)
                requests.add(recorded)
                val resp = handler(recorded)
                val head = buildString {
                    append("HTTP/1.1 ").append(resp.status).append(" OK\r\n")
                    append("Content-Length: ").append(resp.body.size).append("\r\n")
                    append("Connection: close\r\n")
                    for ((k, v) in resp.headers) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                    append("\r\n")
                }
                val out = sock.outputStream
                out.write(head.toByteArray(Charsets.US_ASCII))
                if (resp.body.isNotEmpty()) out.write(resp.body)
                out.flush()
            } catch (_: Throwable) {
                // Expected when client aborts TLS handshake on pin/SAN/expiry mismatch.
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun readLineCounting(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString("US-ASCII")
                httpBytesReceived.incrementAndGet()
                if (b == '\n'.code) {
                    val arr = buf.toByteArray()
                    val end = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                    return String(arr, 0, end, Charsets.US_ASCII)
                }
                buf.write(b)
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { acceptThread.join(1000) }
        }
    }

    private fun newStore(): Pair<AndroidLanPinStore, Pair<java.io.File, FakeSecureStore>> {
        val dir = Files.createTempDirectory("pdsh-metalio-open-test")
        val file = dir.resolve("lan-pins.json").toFile()
        val secure = FakeSecureStore()
        val store = AndroidLanPinStore(file, secure, log = {})
        return store to (file to secure)
    }

    private fun newClient(store: AndroidLanPinStore): MetalioOpenDeviceClient = MetalioOpenDeviceClient(
        pinStore = store,
        connectTimeoutMs = 3_000,
        readTimeoutMs = 5_000,
        clock = fixedClock,
        hostResolver = { InetAddress.getLoopbackAddress() },
    )

    private fun mcpTextResult(id: Any, payload: JSONObject): HttpResponseSpec {
        val rpc = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "result",
                JSONObject()
                    .put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "text")
                                .put("text", payload.toString()),
                        ),
                    )
                    .put("isError", false),
            )
        return HttpResponseSpec(200, body = rpc.toString().toByteArray(Charsets.UTF_8))
    }

    @Test
    fun matchingPinConnectsFetchesSnapshotAndKeepsTokenOutOfPinJson() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value

        InProcessTlsServer(kp, cert) { req ->
            assertEquals("Bearer $testToken", req.headers["authorization"])
            val json = JSONObject(req.body.toString(Charsets.UTF_8))
            val method = json.getString("method")
            val id = json.opt("id")
            when (method) {
                "initialize" -> HttpResponseSpec(
                    200,
                    body = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put("result", JSONObject().put("protocolVersion", "2025-03-26"))
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                "notifications/initialized" -> HttpResponseSpec(202)
                "tools/call" -> {
                    val tool = json.getJSONObject("params").getString("name")
                    when (tool) {
                        "device.meta" -> mcpTextResult(
                            id,
                            JSONObject()
                                .put("v", 1)
                                .put("device_id", "11111111-2222-4333-8444-555555555555")
                                .put("title", "Metalio E-Ink 4 Plus")
                                .put("chip", "esp32s31")
                                .put("fw_version", "2.1.0")
                                .put("caps", JSONArray().put("mcp").put("metalio_elf_app")),
                        )
                        "metalio.storage" -> mcpTextResult(
                            id,
                            JSONObject()
                                .put("mounted", true)
                                .put("totalBytes", 16_000_000_000L)
                                .put("freeBytes", 12_000_000_000L),
                        )
                        "metalio.list_apps" -> mcpTextResult(
                            id,
                            JSONObject().put(
                                "apps",
                                JSONArray().put(
                                    JSONObject()
                                        .put("name", "Clock")
                                        .put("dir", true)
                                        .put("size", 24576),
                                ),
                            ),
                        )
                        else -> HttpResponseSpec(400)
                    }
                }
                else -> HttpResponseSpec(400)
            }
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, files) = newStore()
            val (pinFile, secure) = files
            val client = newClient(store)

            val bundle = MetalioEnrollmentBundle(
                version = 1,
                url = url,
                host = testHost,
                port = server.port,
                pins = listOf(pin),
                token = testToken,
            )
            client.enroll(bundle)

            // Token MUST live only in SecureStore, NEVER in pin JSON on disk.
            assertFalse(pinFile.readText(Charsets.UTF_8).contains(testToken))
            assertEquals(testToken, client.readStoredToken(url))
            assertEquals(1, secure.values.size)

            val res = client.fetchSnapshotWithMeta(url, testToken)
            assertEquals(testHost, res.snapshot.host)
            assertEquals(MetalioTransportMode.OPEN_DEVICE, res.snapshot.transport)
            assertTrue(res.snapshot.sdMounted)
            assertEquals(16_000_000_000L, res.snapshot.totalBytes)
            assertEquals(12_000_000_000L, res.snapshot.freeBytes)
            assertEquals(1, res.snapshot.apps.size)
            assertEquals("Clock", res.snapshot.apps[0].name)

            val meta = res.meta
            assertNotNull(meta)
            assertEquals("esp32s31", meta!!.chip)
            assertEquals("2.1.0", meta.fwVersion)
            assertEquals(listOf("mcp", "metalio_elf_app"), meta.caps)

            assertTrue(server.requests.all { it.headers["host"] == "$testHost:${server.port}" })
            assertTrue(server.requests.all { it.sniHost == null || it.sniHost == testHost })
        }
    }

    @Test
    fun pinMismatchRejectsHandshakeAndNeverSendsBearerToken() = runBlocking {
        val serverKp = TestCertFactory.generateEcKeyPair()
        val serverCert = TestCertFactory.create(
            keyPair = serverKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val otherCert = TestCertFactory.create(
            keyPair = TestCertFactory.generateEcKeyPair(),
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val wrongPin = LanCertificatePin.fromCertificate(otherCert).value

        InProcessTlsServer(serverKp, serverCert) {
            HttpResponseSpec(200)
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(
                MetalioEnrollmentBundle(
                    version = 1,
                    url = url,
                    host = testHost,
                    port = server.port,
                    pins = listOf(wrongPin),
                    token = testToken,
                ),
            )

            val ex = try {
                client.fetchSnapshot(url, testToken)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected pin mismatch failure", ex)
            assertTrue("Expected tls_pin_mismatch in: ${ex!!.message}", ex.message!!.contains("tls_pin_mismatch"))
            assertFalse("Token must never leak in error", ex.message!!.contains(testToken))
            assertEquals("Bearer token / HTTP bytes MUST NOT be sent on pin mismatch", 0, server.httpBytesReceived.get())
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun wrongSanCertRejectedAndNeverSendsBearerToken() = runBlocking {
        val serverKp = TestCertFactory.generateEcKeyPair()
        val wrongSanCert = TestCertFactory.create(
            keyPair = serverKp,
            dnsNames = listOf("other-device.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val matchingPin = LanCertificatePin.fromCertificate(wrongSanCert).value

        InProcessTlsServer(serverKp, wrongSanCert) {
            HttpResponseSpec(200)
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(
                MetalioEnrollmentBundle(
                    version = 1,
                    url = url,
                    host = testHost,
                    port = server.port,
                    pins = listOf(matchingPin),
                    token = testToken,
                ),
            )

            val ex = try {
                client.fetchSnapshot(url, testToken)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected wrong SAN failure", ex)
            assertTrue("Expected tls_name_mismatch in: ${ex!!.message}", ex.message!!.contains("tls_name_mismatch"))
            assertEquals(0, server.httpBytesReceived.get())
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun expiredCertRejectedAndNeverSendsBearerToken() = runBlocking {
        val serverKp = TestCertFactory.generateEcKeyPair()
        val expiredCert = TestCertFactory.create(
            keyPair = serverKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(7200),
            notAfter = fixedNow.minusSeconds(60),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val matchingPin = LanCertificatePin.fromCertificate(expiredCert).value

        InProcessTlsServer(serverKp, expiredCert) {
            HttpResponseSpec(200)
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(
                MetalioEnrollmentBundle(
                    version = 1,
                    url = url,
                    host = testHost,
                    port = server.port,
                    pins = listOf(matchingPin),
                    token = testToken,
                ),
            )

            val ex = try {
                client.fetchSnapshot(url, testToken)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected expired cert failure", ex)
            assertTrue("Expected tls_certificate_expired in: ${ex!!.message}", ex.message!!.contains("tls_certificate_expired"))
            assertEquals(0, server.httpBytesReceived.get())
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun httpRedirectsAreRejectedFailClosed() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value

        InProcessTlsServer(kp, cert) {
            HttpResponseSpec(
                status = 302,
                headers = mapOf("Location" to "https://attacker.example/steal"),
            )
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(MetalioEnrollmentBundle(1, url, testHost, server.port, listOf(pin), testToken))

            val ex = try {
                client.fetchSnapshot(url, testToken)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected redirect rejection", ex)
            assertTrue("Expected redirect error: ${ex!!.message}", ex.message!!.contains("302"))
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun installAppPrefersBinaryUploadWithExactHeadersAndBody() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value
        val elfData = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 2, 3, 4)
        val elfSha = sha256Hex(elfData)
        val iconXzic = ByteArray(2064) { (it and 0xFF).toByte() }
        val expectedIconB64 = Base64.getEncoder().encodeToString(iconXzic)

        InProcessTlsServer(kp, cert) { req ->
            assertEquals("/metalio/apps/upload", req.path)
            assertEquals("POST", req.method)
            assertEquals("Bearer $testToken", req.headers["authorization"])
            assertEquals("application/octet-stream", req.headers["content-type"])
            assertEquals(elfSha, req.headers["x-pdsh-sha256"])
            assertEquals("pomodoro_timer", req.headers["x-pdsh-app-id"])
            assertEquals("%E7%95%AA%E8%8C%84%E9%92%9F", req.headers["x-pdsh-app-name"])
            assertEquals("1.2.3", req.headers["x-pdsh-app-version"])
            assertEquals("Pomodoro%20Timer", req.headers["x-pdsh-app-name-en"])
            assertEquals("Focus%20timer", req.headers["x-pdsh-app-desc"])
            assertEquals(expectedIconB64, req.headers["x-pdsh-icon-base64"])
            assertArrayEquals(elfData, req.body)

            HttpResponseSpec(
                200,
                body = JSONObject()
                    .put("ok", true)
                    .put("appId", "pomodoro_timer")
                    .put("name", "番茄钟")
                    .put("bytes", elfData.size)
                    .put("sha256", elfSha)
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(MetalioEnrollmentBundle(1, url, testHost, server.port, listOf(pin), testToken))

            client.installApp(
                url = url,
                token = testToken,
                elfData = elfData,
                elfSha256 = elfSha,
                iconXzic = iconXzic,
                request = MetalioInstallRequest(
                    elfSha256 = elfSha,
                    appId = "pomodoro_timer",
                    name = "番茄钟",
                    nameEn = "Pomodoro Timer",
                    version = "1.2.3",
                    description = "Focus timer",
                ),
            )
            assertEquals(1, server.requests.size)
            assertEquals("/metalio/apps/upload", server.requests[0].path)
        }
    }

    @Test
    fun installAppFallsBackToMcpOn404And405ButNeverOn422() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value
        val elfData = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 9, 8, 7, 6)
        val elfSha = sha256Hex(elfData)
        val iconXzic = ByteArray(2064) { 0x5A }
        val reqSpec = MetalioInstallRequest(
            elfSha256 = elfSha,
            appId = "hello_app",
            name = "Hello",
            nameEn = "Hello",
            version = "1.0.0",
            description = "Demo",
        )

        for (uploadStatus in listOf(404, 405)) {
            InProcessTlsServer(kp, cert) { req ->
                when (req.path) {
                    "/metalio/apps/upload" -> HttpResponseSpec(uploadStatus)
                    "/mcp" -> {
                        val rpc = JSONObject(req.body.toString(Charsets.UTF_8))
                        val params = rpc.getJSONObject("params")
                        assertEquals("metalio.install_app", params.getString("name"))
                        val args = params.getJSONObject("arguments")
                        assertEquals("hello_app", args.getString("appId"))
                        assertEquals("Hello", args.getString("name"))
                        assertEquals("1.0.0", args.getString("version"))
                        assertEquals(elfSha, args.getString("sha256"))
                        assertArrayEquals(elfData, Base64.getDecoder().decode(args.getString("elfBase64")))
                        assertArrayEquals(iconXzic, Base64.getDecoder().decode(args.getString("iconBase64")))
                        mcpTextResult(
                            rpc.get("id"),
                            JSONObject()
                                .put("ok", true)
                                .put("appId", "hello_app")
                                .put("name", "Hello")
                                .put("bytes", elfData.size)
                                .put("sha256", elfSha),
                        )
                    }
                    else -> HttpResponseSpec(400)
                }
            }.use { server ->
                val url = "https://$testHost:${server.port}/mcp"
                val (store, _) = newStore()
                val client = newClient(store)
                client.enroll(MetalioEnrollmentBundle(1, url, testHost, server.port, listOf(pin), testToken))

                client.installApp(url, testToken, elfData, elfSha, iconXzic, reqSpec)
                assertEquals(listOf("/metalio/apps/upload", "/mcp"), server.requests.map { it.path })
            }
        }

        // 422 checksum_mismatch MUST NOT fall back to MCP.
        InProcessTlsServer(kp, cert) { req ->
            assertEquals("/metalio/apps/upload", req.path)
            HttpResponseSpec(
                422,
                body = JSONObject()
                    .put("ok", false)
                    .put("code", "checksum_mismatch")
                    .put("message", "sha256 mismatch")
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(MetalioEnrollmentBundle(1, url, testHost, server.port, listOf(pin), testToken))

            val ex = try {
                client.installApp(url, testToken, elfData, elfSha, iconXzic, reqSpec)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull(ex)
            assertTrue(ex!!.message!!.contains("checksum_mismatch"))
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun removeAppCallsMcpRemoveToolAndReturnsDeletedCount() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value

        InProcessTlsServer(kp, cert) { req ->
            assertEquals("/mcp", req.path)
            val rpc = JSONObject(req.body.toString(Charsets.UTF_8))
            val params = rpc.getJSONObject("params")
            assertEquals("metalio.remove_app", params.getString("name"))
            assertEquals("番茄钟", params.getJSONObject("arguments").getString("name"))
            mcpTextResult(
                rpc.get("id"),
                JSONObject().put("ok", true).put("name", "番茄钟").put("deleted", 2),
            )
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _) = newStore()
            val client = newClient(store)
            client.enroll(MetalioEnrollmentBundle(1, url, testHost, server.port, listOf(pin), testToken))

            val deleted = client.removeApp(url, testToken, "番茄钟")
            assertEquals(2, deleted)
        }
    }

    @Test
    fun lanPairingPendingThenSingleUseApprovedAndUsableOnMcp() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value
        val pollCount = AtomicInteger(0)
        var serverPort = 0
        var issuedSecret: String? = null

        InProcessTlsServer(kp, cert) { req ->
            when (req.path) {
                "/pair/request" -> {
                    assertEquals("POST", req.method)
                    assertNull(req.headers["authorization"])
                    val body = JSONObject(req.body.toString(Charsets.UTF_8))
                    assertEquals(1, body.getInt("v"))
                    assertEquals("Pixel 9", body.getString("clientName"))
                    val secret = body.getString("pairSecret")
                    assertTrue(OpenDeviceLanPair.isValidPairSecret(secret))
                    issuedSecret = secret
                    HttpResponseSpec(
                        200,
                        body = JSONObject()
                            .put("ok", true)
                            .put("status", "pending")
                            .put("expiresIn", 60)
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                "/pair/poll" -> {
                    assertEquals("POST", req.method)
                    assertNull(req.headers["authorization"])
                    val body = JSONObject(req.body.toString(Charsets.UTF_8))
                    assertEquals(1, body.getInt("v"))
                    assertEquals(issuedSecret, body.getString("pairSecret"))
                    when (pollCount.incrementAndGet()) {
                        1 -> HttpResponseSpec(
                            200,
                            body = JSONObject()
                                .put("ok", true)
                                .put("status", "pending")
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                        2 -> {
                            val enrollment = JSONObject()
                                .put("v", 1)
                                .put("url", "https://$testHost:$serverPort/mcp")
                                .put("pins", JSONArray().put(pin))
                                .put("token", testToken)
                            HttpResponseSpec(
                                200,
                                body = JSONObject()
                                    .put("ok", true)
                                    .put("status", "approved")
                                    .put("enrollment", enrollment)
                                    .toString()
                                    .toByteArray(Charsets.UTF_8),
                            )
                        }
                        else -> HttpResponseSpec(
                            200,
                            body = JSONObject()
                                .put("ok", true)
                                .put("status", "expired")
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                    }
                }
                "/mcp" -> {
                    assertEquals("Bearer $testToken", req.headers["authorization"])
                    val json = JSONObject(req.body.toString(Charsets.UTF_8))
                    val id = json.opt("id")
                    when (json.getString("method")) {
                        "initialize" -> HttpResponseSpec(
                            200,
                            body = JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put("result", JSONObject().put("protocolVersion", "2025-03-26"))
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                        "notifications/initialized" -> HttpResponseSpec(202)
                        "tools/call" -> {
                            when (json.getJSONObject("params").getString("name")) {
                                "device.meta" -> mcpTextResult(
                                    id,
                                    JSONObject()
                                        .put("v", 1)
                                        .put("device_id", "11111111-2222-4333-8444-555555555555")
                                        .put("title", "Metalio E-Ink 4 Plus")
                                        .put("chip", "esp32s31")
                                        .put("fw_version", "2.2.0")
                                        .put("caps", JSONArray().put("mcp").put("metalio_elf_app")),
                                )
                                "metalio.storage" -> mcpTextResult(
                                    id,
                                    JSONObject()
                                        .put("mounted", true)
                                        .put("totalBytes", 16_000_000_000L)
                                        .put("freeBytes", 11_000_000_000L),
                                )
                                "metalio.list_apps" -> mcpTextResult(
                                    id,
                                    JSONObject().put("apps", JSONArray()),
                                )
                                else -> HttpResponseSpec(400)
                            }
                        }
                        else -> HttpResponseSpec(400)
                    }
                }
                else -> HttpResponseSpec(404)
            }
        }.use { server ->
            serverPort = server.port
            val (store, files) = newStore()
            val (pinFile, _) = files
            val client = newClient(store)

            val session = client.requestLanPairing(
                host = testHost,
                port = server.port,
                clientName = "Pixel 9",
            )
            assertEquals(testHost, session.host)
            assertEquals(server.port, session.port)
            assertEquals(pin, session.candidatePin)
            assertTrue(OpenDeviceLanPair.isValidPairSecret(session.pairSecret))
            assertEquals(60, session.expiresIn)

            // Candidate pin MUST NOT be persisted into AndroidLanPinStore before approval enrollment.
            assertNull(store.entry(testHost, server.port))
            assertFalse(pinFile.exists())

            assertEquals(MetalioLanPairingPollOutcome.Pending, client.pollLanPairing(session))

            val approved = client.pollLanPairing(session)
            assertTrue("Expected Approved, got $approved", approved is MetalioLanPairingPollOutcome.Approved)
            val bundle = (approved as MetalioLanPairingPollOutcome.Approved).bundle
            assertEquals("https://$testHost:${server.port}/mcp", bundle.url)
            assertEquals(listOf(pin), bundle.pins)
            assertEquals(testToken, bundle.token)

            // Third poll confirms the single-use session: firmware deleted pairSecret -> expired.
            assertEquals(MetalioLanPairingPollOutcome.Expired, client.pollLanPairing(session))

            client.enroll(bundle)
            assertFalse(pinFile.readText(Charsets.UTF_8).contains(testToken))
            val connected = client.fetchSnapshotWithMeta(bundle.url, bundle.token)
            assertEquals(testHost, connected.snapshot.host)
            assertEquals(MetalioTransportMode.OPEN_DEVICE, connected.snapshot.transport)
            assertTrue(connected.snapshot.sdMounted)
            assertEquals("2.2.0", connected.meta?.fwVersion)
        }
    }

    @Test
    fun lanPairingPollHandlesDeniedAndExpiredOutcomes() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pollMode = AtomicInteger(0)
        var issuedSecret: String? = null

        InProcessTlsServer(kp, cert) { req ->
            when (req.path) {
                "/pair/request" -> {
                    issuedSecret = JSONObject(req.body.toString(Charsets.UTF_8)).getString("pairSecret")
                    HttpResponseSpec(
                        200,
                        body = JSONObject()
                            .put("ok", true)
                            .put("status", "pending")
                            .put("expiresIn", 60)
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                "/pair/poll" -> {
                    val body = JSONObject(req.body.toString(Charsets.UTF_8))
                    assertEquals(issuedSecret, body.getString("pairSecret"))
                    val status = if (pollMode.get() == 0) "denied" else "expired"
                    HttpResponseSpec(
                        200,
                        body = JSONObject()
                            .put("ok", true)
                            .put("status", status)
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                else -> HttpResponseSpec(404)
            }
        }.use { server ->
            val (store, _) = newStore()
            val client = newClient(store)
            val session = client.requestLanPairing(testHost, server.port, "Phone DSH")

            pollMode.set(0)
            assertEquals(MetalioLanPairingPollOutcome.Denied, client.pollLanPairing(session))

            pollMode.set(1)
            assertEquals(MetalioLanPairingPollOutcome.Expired, client.pollLanPairing(session))

            // Still nothing persisted in pinStore.
            assertNull(store.entry(testHost, server.port))
        }
    }

    @Test
    fun lanPairingPollRejectsCertPinDivergenceWithZeroHttpBytesSent() = runBlocking {
        val realKp = TestCertFactory.generateEcKeyPair()
        val realCert = TestCertFactory.create(
            keyPair = realKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val otherKp = TestCertFactory.generateEcKeyPair()
        val otherCert = TestCertFactory.create(
            keyPair = otherKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )

        InProcessTlsServer(realKp, realCert) { req ->
            assertEquals("/pair/request", req.path)
            HttpResponseSpec(
                200,
                body = JSONObject()
                    .put("ok", true)
                    .put("status", "pending")
                    .put("expiresIn", 60)
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }.use { realServer ->
            InProcessTlsServer(otherKp, otherCert) {
                HttpResponseSpec(200)
            }.use { otherServer ->
                val (store, _) = newStore()
                val client = newClient(store)
                val session = client.requestLanPairing(testHost, realServer.port, "Phone DSH")

                // Poll a server that presents a different SPKI for the same SAN host.
                val divergentSession = session.copy(port = otherServer.port)
                val ex = try {
                    client.pollLanPairing(divergentSession)
                    null
                } catch (err: MetalioTransferException) {
                    err
                }
                assertNotNull("Expected pin divergence failure", ex)
                assertTrue("Expected tls_pin_mismatch in: ${ex!!.message}", ex.message!!.contains("tls_pin_mismatch"))
                assertEquals("Zero HTTP bytes must be sent on pin divergence", 0, otherServer.httpBytesReceived.get())
                assertTrue(otherServer.requests.isEmpty())
            }
        }
    }

    @Test
    fun lanPairingPollRejectsApprovedEnrollmentMissingCandidatePinAndNeverLeaksToken() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val unrelatedCert = TestCertFactory.create(
            keyPair = TestCertFactory.generateEcKeyPair(),
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val unrelatedPin = LanCertificatePin.fromCertificate(unrelatedCert).value
        var serverPort = 0

        InProcessTlsServer(kp, cert) { req ->
            when (req.path) {
                "/pair/request" -> HttpResponseSpec(
                    200,
                    body = JSONObject()
                        .put("ok", true)
                        .put("status", "pending")
                        .put("expiresIn", 60)
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                "/pair/poll" -> {
                    val badEnrollment = JSONObject()
                        .put("v", 1)
                        .put("url", "https://$testHost:$serverPort/mcp")
                        .put("pins", JSONArray().put(unrelatedPin))
                        .put("token", testToken)
                    HttpResponseSpec(
                        200,
                        body = JSONObject()
                            .put("ok", true)
                            .put("status", "approved")
                            .put("enrollment", badEnrollment)
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                else -> HttpResponseSpec(404)
            }
        }.use { server ->
            serverPort = server.port
            val (store, _) = newStore()
            val client = newClient(store)
            val session = client.requestLanPairing(testHost, server.port, "Phone DSH")

            val ex = try {
                client.pollLanPairing(session)
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected failure when enrollment.pins omits candidatePin", ex)
            assertTrue("Expected tls_pin_mismatch in: ${ex!!.message}", ex.message!!.contains("tls_pin_mismatch"))
            assertFalse("Token must never leak in error message", ex.message!!.contains(testToken))
            assertNull(store.entry(testHost, server.port))
        }
    }

    @Test
    fun lanPairingRequestRejectsWrongSanAndHttpRedirectFailClosed() = runBlocking {
        // 1. Wrong SAN cert fails TLS handshake before sending HTTP bytes.
        val wrongSanKp = TestCertFactory.generateEcKeyPair()
        val wrongSanCert = TestCertFactory.create(
            keyPair = wrongSanKp,
            dnsNames = listOf("other-metalio.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        InProcessTlsServer(wrongSanKp, wrongSanCert) {
            HttpResponseSpec(200)
        }.use { server ->
            val (store, _) = newStore()
            val client = newClient(store)
            val ex = try {
                client.requestLanPairing(testHost, server.port, "Phone DSH")
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected SAN mismatch failure", ex)
            assertTrue("Expected tls_name_mismatch in: ${ex!!.message}", ex.message!!.contains("tls_name_mismatch"))
            assertEquals(0, server.httpBytesReceived.get())
        }

        // 2. HTTP 302 redirect on /pair/request fails closed.
        val okKp = TestCertFactory.generateEcKeyPair()
        val okCert = TestCertFactory.create(
            keyPair = okKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        InProcessTlsServer(okKp, okCert) {
            HttpResponseSpec(302, headers = mapOf("Location" to "https://attacker.example/pair"))
        }.use { server ->
            val (store, _) = newStore()
            val client = newClient(store)
            val ex = try {
                client.requestLanPairing(testHost, server.port, "Phone DSH")
                null
            } catch (err: MetalioTransferException) {
                err
            }
            assertNotNull("Expected redirect rejection", ex)
            assertTrue("Expected 302 redirect error: ${ex!!.message}", ex.message!!.contains("302"))
        }
    }

    @Test
    fun parseManualAddressAcceptsLanHostPortAndHttpsUrl() {
        assertEquals("metalio-000001.local" to 443, MetalioTransferController.parseManualAddress("metalio-000001.local"))
        assertEquals("metalio-000001.local" to 8443, MetalioTransferController.parseManualAddress("METALIO-000001.LOCAL:8443"))
        assertEquals("metalio-000001.local" to 8443, MetalioTransferController.parseManualAddress("https://metalio-000001.local:8443/mcp"))
        // open-device-v1 requires a DNS SAN hostname; raw IP literals fail closed.
        assertNull(MetalioTransferController.parseManualAddress("192.168.1.50"))
        assertNull(MetalioTransferController.parseManualAddress(""))
        assertNull(MetalioTransferController.parseManualAddress("   "))
        assertNull(MetalioTransferController.parseManualAddress("metalio-000001.local:99999"))
        assertNull(MetalioTransferController.parseManualAddress("invalid host"))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Pure-JDK DER X.509 v3 self-signed certificate builder for unit tests. */
    private object TestCertFactory {
        val OID_SERVER_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
        private val OID_SAN = byteArrayOf(0x55, 0x1D, 0x11)
        private val OID_EKU = byteArrayOf(0x55, 0x1D, 0x25)
        private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
        private val OID_ECDSA_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
        private val UTC_FORMAT = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

        fun generateEcKeyPair(): KeyPair {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            return kpg.generateKeyPair()
        }

        fun create(
            keyPair: KeyPair = generateEcKeyPair(),
            subjectCn: String = "metalio-test",
            dnsNames: List<String>?,
            notBefore: Instant,
            notAfter: Instant,
            ekuOids: List<ByteArray>?,
        ): X509Certificate {
            val version = tlv(0xA0, tlv(0x02, byteArrayOf(0x02)))
            val serial = tlv(0x02, byteArrayOf(0x01, 0x42))
            val sigAlg = seq(oid(OID_ECDSA_SHA256))
            val name = seq(tlv(0x31, seq(oid(OID_CN) + tlv(0x0C, subjectCn.toByteArray(Charsets.UTF_8)))))
            val validity = seq(
                tlv(0x17, UTC_FORMAT.format(notBefore).toByteArray(Charsets.US_ASCII)) +
                    tlv(0x17, UTC_FORMAT.format(notAfter).toByteArray(Charsets.US_ASCII)),
            )
            val spki = keyPair.public.encoded

            val extOut = ByteArrayOutputStream()
            if (dnsNames != null) {
                val sanSeq = ByteArrayOutputStream()
                for (dns in dnsNames) sanSeq.write(tlv(0x82, dns.toByteArray(Charsets.US_ASCII)))
                extOut.write(makeExt(OID_SAN, false, seq(sanSeq.toByteArray())))
            }
            if (ekuOids != null) {
                val ekuSeq = ByteArrayOutputStream()
                for (item in ekuOids) ekuSeq.write(oid(item))
                extOut.write(makeExt(OID_EKU, false, seq(ekuSeq.toByteArray())))
            }

            val tbsBody = ByteArrayOutputStream().apply {
                write(version)
                write(serial)
                write(sigAlg)
                write(name)
                write(validity)
                write(name)
                write(spki)
                if (extOut.size() > 0) write(tlv(0xA3, seq(extOut.toByteArray())))
            }.toByteArray()
            val tbs = seq(tbsBody)

            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private)
            signer.update(tbs)
            val sigBytes = signer.sign()

            val certDer = seq(tbs + sigAlg + tlv(0x03, byteArrayOf(0x00) + sigBytes))
            return CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        }

        private fun makeExt(oidBytes: ByteArray, critical: Boolean, value: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(oid(oidBytes))
            if (critical) body.write(tlv(0x01, byteArrayOf(0xFF.toByte())))
            body.write(tlv(0x04, value))
            return seq(body.toByteArray())
        }

        private fun seq(body: ByteArray): ByteArray = tlv(0x30, body)
        private fun oid(bytes: ByteArray): ByteArray = tlv(0x06, bytes)

        private fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            if (len < 128) {
                out.write(len)
            } else {
                val tmp = ArrayList<Byte>()
                var v = len
                while (v > 0) {
                    tmp.add(0, (v and 0xFF).toByte())
                    v = v ushr 8
                }
                out.write(0x80 or tmp.size)
                for (b in tmp) out.write(b.toInt() and 0xFF)
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
