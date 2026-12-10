// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.probe.AndroidLanPinStore
import com.phonedsh.probe.LanCertificatePin
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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

class OpenDeviceLanClientTest {
    private val fixedNow: Instant = Instant.parse("2027-03-10T10:00:00Z")
    private val fixedClock: Clock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val testHost: String = "pdsh-device01.local"
    private val testToken: String = "pdsh-open-device-secret-token-9876543210abcdef"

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

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val sniHost: String?,
    )

    private data class ResponseSpec(
        val status: Int,
        val headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
        val body: ByteArray = ByteArray(0),
    )

    private class LoopbackTlsServer(
        keyPair: KeyPair,
        cert: X509Certificate,
        private val handler: (RecordedRequest) -> ResponseSpec,
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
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

            serverSocket = sslCtx.serverSocketFactory.createServerSocket(
                0,
                16,
                InetAddress.getLoopbackAddress(),
            ) as SSLServerSocket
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
                    Thread({ handleClient(sock) }, "opendevice-tls-conn").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, "opendevice-tls-accept").apply {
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
                val recorded = RecordedRequest(method, path, headers, body.copyOf(off), sni)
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
                // Expected when client aborts TLS handshake on pin/SAN/expiry/EKU mismatch.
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

    private fun newStore(): Triple<AndroidLanPinStore, java.io.File, FakeSecureStore> {
        val dir = Files.createTempDirectory("pdsh-opendevice-test")
        val file = dir.resolve("lan-pins.json").toFile()
        val secure = FakeSecureStore()
        val store = AndroidLanPinStore(file, secure, log = {})
        return Triple(store, file, secure)
    }

    private fun newClient(
        store: AndroidLanPinStore,
        hostResolver: (String) -> InetAddress = { InetAddress.getLoopbackAddress() },
    ): OpenDeviceLanClient = OpenDeviceLanClient(
        pinStore = store,
        connectTimeoutMs = 3_000,
        readTimeoutMs = 5_000,
        clock = fixedClock,
        hostResolver = hostResolver,
    )

    private fun mcpTextResult(id: Any, payload: JSONObject): ResponseSpec {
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
        return ResponseSpec(200, body = rpc.toString().toByteArray(Charsets.UTF_8))
    }

    @Test
    fun fullMcpLifecycleAndPinRotationVerifySniHostAndNoOrigin() = runBlocking {
        val oldKp = TestCertFactory.generateEcKeyPair()
        val oldCert = TestCertFactory.create(
            keyPair = oldKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val activeKp = TestCertFactory.generateEcKeyPair()
        val activeCert = TestCertFactory.create(
            keyPair = activeKp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pinOld = LanCertificatePin.fromCertificate(oldCert).value
        val pinActive = LanCertificatePin.fromCertificate(activeCert).value

        LoopbackTlsServer(activeKp, activeCert) { req ->
            assertEquals("Bearer $testToken", req.headers["authorization"])
            assertNull("Native client must NEVER send Origin header", req.headers["origin"])
            val rpc = JSONObject(req.body.toString(Charsets.UTF_8))
            val id = rpc.opt("id")
            when (rpc.getString("method")) {
                "initialize" -> ResponseSpec(
                    200,
                    body = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put(
                            "result",
                            JSONObject()
                                .put("protocolVersion", "2025-03-26")
                                .put("serverInfo", JSONObject().put("name", "open-board").put("version", "1.0.0")),
                        )
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                "notifications/initialized" -> ResponseSpec(204)
                "tools/list" -> ResponseSpec(
                    200,
                    body = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put(
                            "result",
                            JSONObject().put(
                                "tools",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("name", "device.meta")
                                            .put("description", "Device metadata")
                                            .put("inputSchema", JSONObject().put("type", "object")),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("name", "led.set")
                                            .put("description", "Toggle LED")
                                            .put("inputSchema", JSONObject().put("type", "object")),
                                    ),
                            ),
                        )
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                "tools/call" -> {
                    val tool = rpc.getJSONObject("params").getString("name")
                    when (tool) {
                        "device.meta" -> mcpTextResult(
                            id,
                            JSONObject()
                                .put("v", 1)
                                .put("device_id", "ce6ec956-1111-4222-8333-123456789abc")
                                .put("title", "桌面机械臂 S3")
                                .put("chip", "esp32s3")
                                .put("fw_version", "1.2.0")
                                .put("caps", JSONArray().put("mcp").put("ota"))
                                .put(
                                    "logo",
                                    JSONObject()
                                        .put("type", "vector")
                                        .put("viewbox", 24)
                                        .put("bg", "#111827")
                                        .put(
                                            "paths",
                                            JSONArray().put(
                                                JSONObject().put("d", "M12 2L4 7v10l8 5 8-5V7z").put("fill", "#22D3EE"),
                                            ),
                                        ),
                                ),
                        )
                        "led.set" -> {
                            // Verify SSE-wrapped Streamable HTTP reply parsing too.
                            val ssePayload = JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "result",
                                    JSONObject().put(
                                        "content",
                                        JSONArray().put(
                                            JSONObject().put("type", "text").put("text", """{"ok":true,"on":true}"""),
                                        ),
                                    ),
                                )
                                .toString()
                            ResponseSpec(
                                200,
                                headers = mapOf("Content-Type" to "text/event-stream"),
                                body = "event: message\ndata: $ssePayload\n\n".toByteArray(Charsets.UTF_8),
                            )
                        }
                        else -> ResponseSpec(400)
                    }
                }
                else -> ResponseSpec(400)
            }
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, pinFile, secure) = newStore()
            val client = newClient(store)

            // Enroll two pins (rotation set): active cert matches second pin.
            client.enroll(
                url = url,
                pins = listOf(pinOld, pinActive),
                token = testToken,
                serverName = "Open Board",
                displayName = testHost,
            )
            assertFalse(pinFile.readText(Charsets.UTF_8).contains(testToken))
            assertTrue(client.hasCredential(url))
            assertEquals(testToken, client.readStoredToken(url))
            assertEquals(1, secure.values.size)

            val init = client.initialize(url, testToken)
            assertEquals("2025-03-26", init.protocolVersion)
            assertEquals("open-board", init.serverName)

            val tools = client.listTools(url, testToken)
            assertEquals(listOf("device.meta", "led.set"), tools.map { it.name })

            val meta = client.fetchDeviceMeta(url, testToken)
            assertEquals("esp32s3", meta.chip)
            assertEquals("桌面机械臂 S3", meta.title)
            assertTrue(meta.logo is OpenDeviceLogo.Vector)

            val ledResult = client.callTool(url, testToken, "led.set", JSONObject().put("on", true))
            assertTrue(ledResult.getBoolean("ok"))
            assertTrue(ledResult.getBoolean("on"))

            assertTrue(server.requests.isNotEmpty())
            assertTrue(server.requests.all { it.headers["host"] == "$testHost:${server.port}" })
            assertTrue(server.requests.all { it.sniHost == null || it.sniHost == testHost })
            assertTrue(server.requests.all { !it.headers.containsKey("origin") })

            assertTrue(client.forget(url))
            assertFalse(client.hasCredential(url))
            assertNull(client.readStoredToken(url))
            assertTrue(secure.values.isEmpty())
        }
    }

    @Test
    fun pinMismatchUnenrolledAndBadCertsFailClosedWithoutOsFallbackOrSendingToken() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val validCert = TestCertFactory.create(
            keyPair = kp,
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
        val wildcardSanCert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf("*.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val cnOnlyCert = TestCertFactory.create(
            keyPair = kp,
            subjectCn = testHost,
            dnsNames = null,
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val clientAuthOnlyEkuCert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_CLIENT_AUTH),
        )
        val expiredCert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(7200),
            notAfter = fixedNow.minusSeconds(30),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )

        // 1. Unenrolled endpoint: fails closed immediately without OS-trust fallback or touching network.
        LoopbackTlsServer(kp, validCert) { ResponseSpec(200) }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _, _) = newStore()
            val client = newClient(store)
            val err = assertThrowsLanException { client.initialize(url, testToken) }
            assertEquals("tls_pin_mismatch", err.tlsDiagnosticCode)
            assertFalse(err.message!!.contains(testToken))
            assertEquals(0, server.httpBytesReceived.get())
        }

        // 2. Pin mismatch, wildcard SAN, CN-only (no SAN), wrong EKU, expired cert: all fail closed with 0 bytes sent.
        val cases = listOf(
            Triple(validCert, LanCertificatePin.fromCertificate(otherCert).value, "tls_pin_mismatch"),
            Triple(wildcardSanCert, LanCertificatePin.fromCertificate(wildcardSanCert).value, "tls_name_mismatch"),
            Triple(cnOnlyCert, LanCertificatePin.fromCertificate(cnOnlyCert).value, "tls_name_mismatch"),
            Triple(clientAuthOnlyEkuCert, LanCertificatePin.fromCertificate(clientAuthOnlyEkuCert).value, "tls_eku_invalid"),
            Triple(expiredCert, LanCertificatePin.fromCertificate(expiredCert).value, "tls_certificate_expired"),
        )
        for ((cert, enrolledPin, expectedDiag) in cases) {
            LoopbackTlsServer(kp, cert) { ResponseSpec(200) }.use { server ->
                val url = "https://$testHost:${server.port}/mcp"
                val (store, _, _) = newStore()
                val client = newClient(store)
                client.enroll(url = url, pins = listOf(enrolledPin), token = testToken)

                val err = assertThrowsLanException { client.initialize(url, testToken) }
                assertEquals("Expected $expectedDiag for case, got ${err.message}", expectedDiag, err.tlsDiagnosticCode)
                assertFalse("Token must never leak in error", err.message!!.contains(testToken))
                assertEquals("Zero HTTP bytes may be sent on TLS verification failure", 0, server.httpBytesReceived.get())
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun rejectsForbiddenHeadersOriginInjectionAndHttpRedirects() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value

        LoopbackTlsServer(kp, cert) {
            ResponseSpec(307, headers = mapOf("Location" to "https://evil.example/redirect"))
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _, _) = newStore()
            val client = newClient(store)
            client.enroll(url = url, pins = listOf(pin), token = testToken)

            // Rejects caller attempts to inject Origin, Host, Authorization, Content-Length, or CRLF.
            for (badHeaders in listOf(
                mapOf("Origin" to "https://attacker.example"),
                mapOf("Host" to "spoofed.local"),
                mapOf("Authorization" to "Bearer override"),
                mapOf("Content-Length" to "999"),
                mapOf("X-Custom" to "ok\r\nOrigin: https://evil.example"),
            )) {
                val err = assertThrowsLanException {
                    client.postBinary(url, testToken, "/upload", byteArrayOf(1, 2, 3), headers = badHeaders)
                }
                assertTrue(
                    "Expected forbidden_header or invalid_header, got ${err.errorCode}",
                    err.errorCode == "forbidden_header" || err.errorCode == "invalid_header",
                )
            }
            assertEquals("Header validation must fail before connecting", 0, server.requests.size)

            // Redirects (3xx) are rejected fail-closed without following.
            val redirectErr = assertThrowsLanException { client.initialize(url, testToken) }
            assertEquals("redirect_rejected", redirectErr.errorCode)
            assertEquals(307, redirectErr.httpStatus)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun mcpErrorsInvalidMetaToolCapAndTokenRedactionInExceptions() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value

        LoopbackTlsServer(kp, cert) { req ->
            val rpc = JSONObject(req.body.toString(Charsets.UTF_8))
            val id = rpc.opt("id")
            when (rpc.getString("method")) {
                "tools/list" -> {
                    // Return 65 tools -> must fail closed against open-device-v1 §3 cap (<= 64).
                    val tools = JSONArray()
                    for (i in 0 until 65) {
                        tools.put(JSONObject().put("name", "tool_$i").put("inputSchema", JSONObject()))
                    }
                    ResponseSpec(
                        200,
                        body = JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", id)
                            .put("result", JSONObject().put("tools", tools))
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                "tools/call" -> {
                    val tool = rpc.getJSONObject("params").getString("name")
                    when (tool) {
                        "device.meta" -> mcpTextResult(
                            id,
                            JSONObject().put("v", 1).put("device_id", "INVALID-UUID").put("title", "Bad"),
                        )
                        "echo.rpc_error" -> ResponseSpec(
                            200,
                            body = JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put("error", JSONObject().put("code", -32000).put("message", "bad auth $testToken"))
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                        "echo.tool_error" -> ResponseSpec(
                            200,
                            body = JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "result",
                                    JSONObject()
                                        .put("isError", true)
                                        .put(
                                            "content",
                                            JSONArray().put(
                                                JSONObject().put("type", "text").put("text", "failed with $testToken"),
                                            ),
                                        ),
                                )
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                        "echo.http_500" -> ResponseSpec(
                            500,
                            body = JSONObject()
                                .put("code", "internal_error")
                                .put("message", "leaked $testToken")
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        )
                        "echo.http_401" -> ResponseSpec(401)
                        else -> ResponseSpec(400)
                    }
                }
                else -> ResponseSpec(400)
            }
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _, _) = newStore()
            val client = newClient(store)
            client.enroll(url = url, pins = listOf(pin), token = testToken)

            // >64 tools rejected
            val toolsErr = assertThrowsLanException { client.listTools(url, testToken) }
            assertEquals("too_many_tools", toolsErr.errorCode)

            // Strict fetchDeviceMeta rejects invalid pdsh-device-meta/1; fetchDeviceMetaOrNull returns null
            val metaErr = assertThrowsLanException { client.fetchDeviceMeta(url, testToken) }
            assertEquals("invalid_device_meta", metaErr.errorCode)
            assertNull(client.fetchDeviceMetaOrNull(url, testToken))

            // Token redaction across JSON-RPC error, tool isError, and HTTP 500 JSON error
            val rpcErr = assertThrowsLanException { client.callTool(url, testToken, "echo.rpc_error") }
            assertEquals("mcp_rpc_error", rpcErr.errorCode)
            assertFalse(rpcErr.message!!.contains(testToken))
            assertTrue(rpcErr.message!!.contains("<redacted>"))

            val toolErr = assertThrowsLanException { client.callTool(url, testToken, "echo.tool_error") }
            assertEquals("mcp_tool_error", toolErr.errorCode)
            assertFalse(toolErr.message!!.contains(testToken))
            assertTrue(toolErr.message!!.contains("<redacted>"))

            val http500Err = assertThrowsLanException { client.callTool(url, testToken, "echo.http_500") }
            assertEquals(500, http500Err.httpStatus)
            assertFalse(http500Err.message!!.contains(testToken))
            assertTrue(http500Err.message!!.contains("<redacted>"))

            val http401Err = assertThrowsLanException { client.callTool(url, testToken, "echo.http_401") }
            assertEquals(401, http401Err.httpStatus)
            assertEquals("unauthorized", http401Err.errorCode)
        }

        // Underlying transport exception mentioning token is also redacted and drops leaking cause.
        val (store, _, _) = newStore()
        val url = "https://$testHost:8443/mcp"
        val failingClient = newClient(store, hostResolver = {
            throw IOException("DNS failure carrying $testToken")
        })
        failingClient.enroll(url = url, pins = listOf(pin), token = testToken)
        val transportErr = assertThrowsLanException { failingClient.initialize(url, testToken) }
        assertFalse(transportErr.message!!.contains(testToken))
        assertTrue(transportErr.message!!.contains("<redacted>"))
        assertNull("Cause containing raw token must not be retained", transportErr.cause)
    }

    @Test
    fun streamingBinaryPostDeliversMultiChunkPayloadAndRejectsTruncatedOrOversizedStreams() = runBlocking {
        val kp = TestCertFactory.generateEcKeyPair()
        val cert = TestCertFactory.create(
            keyPair = kp,
            dnsNames = listOf(testHost),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val pin = LanCertificatePin.fromCertificate(cert).value
        // 25 KiB payload to exercise multiple 8 KiB streaming chunks.
        val payload = ByteArray(25 * 1024 + 137) { ((it * 31) and 0xFF).toByte() }

        LoopbackTlsServer(kp, cert) { req ->
            assertEquals("POST", req.method)
            assertEquals("/ota/upload", req.path)
            assertEquals("Bearer $testToken", req.headers["authorization"])
            assertEquals("application/octet-stream", req.headers["content-type"])
            assertEquals(payload.size.toString(), req.headers["content-length"])
            assertEquals("%E5%9B%BA%E4%BB%B6", req.headers["x-pdsh-label"])
            assertNull(req.headers["origin"])
            assertArrayEquals(payload, req.body)
            ResponseSpec(200, body = """{"ok":true,"bytes":${req.body.size}}""".toByteArray(Charsets.UTF_8))
        }.use { server ->
            val url = "https://$testHost:${server.port}/mcp"
            val (store, _, _) = newStore()
            val client = newClient(store)
            client.enroll(url = url, pins = listOf(pin), token = testToken)

            val resp = client.postBinaryStream(
                url = url,
                token = testToken,
                path = "/ota/upload",
                contentLength = payload.size.toLong(),
                bodyStream = ByteArrayInputStream(payload),
                headers = mapOf("X-PDSH-Label" to OpenDeviceLanClient.percentEncodeHeaderValue("固件")),
            )
            assertEquals(200, resp.status)
            val json = JSONObject(resp.body.toString(Charsets.UTF_8))
            assertTrue(json.getBoolean("ok"))
            assertEquals(payload.size, json.getInt("bytes"))

            // Oversized payload fails closed before touching the network.
            val oversizedErr = assertThrowsLanException {
                client.postBinary(
                    url = url,
                    token = testToken,
                    path = "/ota/upload",
                    body = ByteArray(1024),
                    maxUploadBytes = 512,
                )
            }
            assertEquals("payload_too_large", oversizedErr.errorCode)
            assertEquals(1, server.requests.size)

            // Truncated stream fails closed with truncated_upload_stream.
            val truncatedErr = assertThrowsLanException {
                client.postBinaryStream(
                    url = url,
                    token = testToken,
                    path = "/ota/upload",
                    contentLength = 1024L,
                    bodyStream = ByteArrayInputStream(ByteArray(100)),
                )
            }
            assertEquals("truncated_upload_stream", truncatedErr.errorCode)
        }
    }

    private suspend fun assertThrowsLanException(block: suspend () -> Unit): OpenDeviceLanException {
        try {
            block()
        } catch (err: OpenDeviceLanException) {
            return err
        }
        throw AssertionError("Expected OpenDeviceLanException to be thrown")
    }

    /** Pure-JDK DER X.509 v3 self-signed certificate builder for unit tests. */
    private object TestCertFactory {
        val OID_SERVER_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
        val OID_CLIENT_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)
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
            subjectCn: String = "opendevice-test",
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

        private fun oid(bytes: ByteArray): ByteArray = tlv(0x06, bytes)
        private fun seq(bytes: ByteArray): ByteArray = tlv(0x30, bytes)

        private fun tlv(tag: Int, value: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = value.size
            when {
                len < 0x80 -> out.write(len)
                len < 0x100 -> {
                    out.write(0x81)
                    out.write(len)
                }
                else -> {
                    out.write(0x82)
                    out.write((len shr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(value)
            return out.toByteArray()
        }
    }
}
