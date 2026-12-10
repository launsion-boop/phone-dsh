// phone-dsh — :net regression test for BUG-AND-301 (API 26 bounded stream reads).
// SPDX-License-Identifier: MIT

package com.phonedsh.account

import com.phonedsh.cloudtasks.CloudTaskHttpRequest
import com.phonedsh.cloudtasks.HttpUrlConnectionCloudTaskTransport
import com.phonedsh.connectors.github.ConnectorHttpRequest
import com.phonedsh.connectors.github.HttpUrlConnectionGitHubTransport
import com.phonedsh.connectors.gmail.HttpUrlConnectionGmailTransport
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NetReadBoundedRegressionTest {

    /** Stream that yields at most [maxChunk] bytes per read to verify looping. */
    private class TrickleInputStream(
        private val data: ByteArray,
        private val maxChunk: Int = 1,
    ) : InputStream() {
        var position: Int = 0
            private set

        override fun read(): Int {
            if (position >= data.size) return -1
            return data[position++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= data.size) return -1
            val count = minOf(len, maxChunk, data.size - position)
            System.arraycopy(data, position, b, off, count)
            position += count
            return count
        }
    }

    @Test
    fun readBoundedBytesHandlesEmptyExactOversizedAndTrickleStreams() {
        assertArrayEquals(ByteArray(0), ByteArrayInputStream(ByteArray(0)).readBoundedBytes(16))

        val zeroStream = TrickleInputStream("abc".toByteArray(StandardCharsets.UTF_8))
        assertArrayEquals(ByteArray(0), zeroStream.readBoundedBytes(0))
        assertEquals("zero limit must not consume input", 0, zeroStream.position)

        val payload = ByteArray(20_000) { index -> (index % 251).toByte() }
        val exact = TrickleInputStream(payload, maxChunk = 13).readBoundedBytes(payload.size)
        assertArrayEquals(payload, exact)

        val cappedStream = TrickleInputStream(payload, maxChunk = 7)
        val capped = cappedStream.readBoundedBytes(100)
        assertArrayEquals(payload.copyOf(100), capped)
        assertEquals("must stop at exact bound without over-reading", 100, cappedStream.position)

        try {
            ByteArrayInputStream(ByteArray(0)).readBoundedBytes(-1)
            fail("expected IllegalArgumentException for negative maxBytes")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun httpTransportsReadOkErrorAndRejectOversizedBodiesWithoutReadNBytes() = runBlocking {
        withLocalHttpServer(status = 200, reason = "OK", body = """{"ok":true}""") { url ->
            val account = HttpUrlConnectionTonoAccountTransport(5_000, 5_000).send(
                TonoAccountRequest("GET", url, emptyMap(), ByteArray(0)),
            )
            assertEquals(200, account.status)
            assertEquals("""{"ok":true}""", String(account.body, StandardCharsets.UTF_8))
        }

        withLocalHttpServer(status = 401, reason = "Unauthorized", body = """{"error":"expired"}""") { url ->
            val accountError = HttpUrlConnectionTonoAccountTransport(5_000, 5_000).send(
                TonoAccountRequest("GET", url, emptyMap(), ByteArray(0)),
            )
            assertEquals(401, accountError.status)
            assertEquals("""{"error":"expired"}""", String(accountError.body, StandardCharsets.UTF_8))
        }

        withLocalHttpServer(status = 200, reason = "OK", body = """{"tasks":[]}""") { url ->
            val cloud = HttpUrlConnectionCloudTaskTransport(5_000, 5_000).send(
                CloudTaskHttpRequest("GET", url, emptyMap(), null),
            )
            assertEquals(200, cloud.status)
            assertEquals("""{"tasks":[]}""", String(cloud.body, StandardCharsets.UTF_8))
        }

        withLocalHttpServer(status = 200, reason = "OK", body = "0123456789abcdef") { url ->
            val githubOk = HttpUrlConnectionGitHubTransport(timeoutMillis = 5_000, maxBodyBytes = 16).send(
                ConnectorHttpRequest("GET", url, emptyMap(), null),
            )
            assertEquals(200, githubOk.status)
            assertEquals("0123456789abcdef", String(githubOk.body, StandardCharsets.UTF_8))
        }

        withLocalHttpServer(status = 200, reason = "OK", body = "0123456789abcdefX") { url ->
            try {
                HttpUrlConnectionGitHubTransport(timeoutMillis = 5_000, maxBodyBytes = 16).send(
                    ConnectorHttpRequest("GET", url, emptyMap(), null),
                )
                fail("expected IOException when GitHub body exceeds maxBodyBytes")
            } catch (failure: IOException) {
                assertTrue(failure.message.orEmpty().contains("too large"))
            }
        }

        withLocalHttpServer(status = 200, reason = "OK", body = """{"emailAddress":"a@b.c"}""") { url ->
            val gmail = HttpUrlConnectionGmailTransport(timeoutMillis = 5_000).get(url, emptyMap())
            assertEquals(200, gmail.status)
            assertEquals("""{"emailAddress":"a@b.c"}""", String(gmail.body, StandardCharsets.UTF_8))
        }
    }

    private suspend fun withLocalHttpServer(
        status: Int,
        reason: String,
        body: String,
        block: suspend (String) -> Unit,
    ) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val headerBuf = ByteArray(4096)
                var total = 0
                while (total < headerBuf.size) {
                    val read = input.read(headerBuf, total, headerBuf.size - total)
                    if (read < 0) break
                    total += read
                    if (String(headerBuf, 0, total, StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) break
                }
                val responseHead = (
                    "HTTP/1.1 $status $reason\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${bodyBytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.ISO_8859_1)
                val out = socket.getOutputStream()
                out.write(responseHead)
                out.write(bodyBytes)
                out.flush()
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}/test")
            future.get()
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }
}
