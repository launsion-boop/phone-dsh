// phone-dsh — :dsh unit test: BUG-AND-202 regression over real LoopbackService.pumpInbound.
// SPDX-License-Identifier: MIT
//
// `HostChannelExecControlTest` feeds `onBinary` concurrently from two test
// coroutines (`async { onBinary(EXEC_REQ) }`), which bypasses `:net`'s strict
// sequential `LoopbackService.pumpInbound()` reader loop. This test runs a real
// `LoopbackServer` (and therefore the real sequential `pumpInbound`) against
// the real `HostChannel` and proves:
//
//   1. While a long-running `EXEC_REQ` is active, `EXEC_CTL(cancel)` and later
//      frames on the same WebSocket connection are read immediately and cancel
//      the live execution instead of deadlocking `pumpInbound`.
//   2. An `EXEC_REQ` waiting on `requires_mseq` does not stall `pumpInbound`,
//      so subsequent inbound frames arrive and unblock the watermark wait.
//   3. Closing the WebSocket connection cancels the per-connection `EXEC_EVT`
//      streaming coroutine without cancelling `ExecBridge`'s independent
//      `executionScope`.
//
// JNI prerequisite, as for every `:dsh` wire test:
//   cd shell && cargo build -p pdsh-jni

package com.phonedsh.dsh.host

import com.phonedsh.controller.ControllerStateMachine
import com.phonedsh.dsh.exec.AdmissionGate
import com.phonedsh.dsh.exec.ExecBridge
import com.phonedsh.dsh.exec.ExecCapability
import com.phonedsh.dsh.exec.ExecFixtures
import com.phonedsh.dsh.exec.ExecWorkspace
import com.phonedsh.dsh.exec.GatedTool
import com.phonedsh.dsh.tools.PhoneTool
import com.phonedsh.dsh.tools.RegisteredTool
import com.phonedsh.dsh.tools.ToolOutcome
import com.phonedsh.loopback.ChannelCloseCause
import com.phonedsh.loopback.LoopbackConfiguration
import com.phonedsh.loopback.LoopbackServer
import com.phonedsh.platform.testing.FakePlatform
import com.phonedsh.wire.WireCodec
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostChannelLoopbackExecTest {
    @Test
    fun execCtlCancelAndLaterFramesUnblockOverRealLoopbackPumpInbound() {
        FakePlatform().use { platform ->
            val tool = GatedTool()
            val bridge = ExecFixtures.bridge(tool = tool, name = PHONE)
            val consoleReceived = CompletableDeferred<String>()
            val host = DefaultPhoneDshHost(
                engine = platform.engine,
                controller = ControllerStateMachine.boot(persistedState = null),
                clock = platform,
                signals = platform,
                notifier = platform,
                exec = bridge,
                onWorkerConsole = { text ->
                    if (!consoleReceived.isCompleted) consoleReceived.complete(text)
                },
                scope = CoroutineScope(Dispatchers.Unconfined),
                logger = HostLog.None,
            )
            host.start()
            runBlocking { withTimeout(5_000) { host.ready.first { it } } }
            val assets = writeMinimalAssets(platform.tempDir.resolve("assets-cancel"))
            try {
                LoopbackServer(handler = host.channel).use { server ->
                    val endpoint = server.start(assets)
                    TestWebSocketClient.connect(
                        port = endpoint.port,
                        target = LoopbackConfiguration.CHANNEL_PATH,
                        token = endpoint.token,
                    ).use { ws ->
                        // 1. Handshake
                        ws.sendBinaryFrame(workerHelloFrame(seq = 1L))
                        val hostHello = ws.readBinaryFrame()
                        assertEquals(HostFrame.HELLO, HostFrame.typeOf(hostHello))

                        // 2. Start a long-running EXEC_REQ on the real sequential pumpInbound.
                        ws.sendBinaryFrame(
                            execRequestFrame(
                                execId = ExecFixtures.EXEC_ID,
                                idemKey = ExecFixtures.IDEM_A,
                                seq = 2L,
                                requiresMseq = 0L,
                            ),
                        )
                        runBlocking { withTimeout(5_000) { tool.started.await() } }
                        val startEvent = JSONObject(WireCodec.decode(ws.readBinaryFrame()))
                        assertEquals("start", startEvent.getString("type"))
                        assertEquals(ExecFixtures.EXEC_ID, startEvent.getString("exec_id"))

                        // 3. While EXEC_REQ is still running, send EXEC_CTL(cancel) and a CONSOLE frame.
                        // Before BUG-AND-202 was fixed, pumpInbound blocked on EXEC_REQ's collect()
                        // and neither frame could ever be read.
                        ws.sendBinaryFrame(cancelFrame(ExecFixtures.EXEC_ID, seq = 3L))
                        ws.sendBinaryFrame(consoleFrame("still-alive", seq = 4L))

                        val exitFrame = ws.readBinaryFrame()
                        assertEquals(HostFrame.EXEC_EVT, HostFrame.typeOf(exitFrame))
                        val exitEvent = JSONObject(WireCodec.decode(exitFrame))
                        assertEquals("exit", exitEvent.getString("type"))
                        assertEquals("cancelled", exitEvent.getString("status"))
                        assertEquals(ExecFixtures.EXEC_ID, exitEvent.getString("exec_id"))

                        val seenConsole = runBlocking { withTimeout(5_000) { consoleReceived.await() } }
                        assertEquals("still-alive", seenConsole)

                        // Release the underlying tool so no coroutine is left hanging.
                        tool.release()
                        runBlocking { withTimeout(5_000) { tool.finished.await() } }
                    }
                }
            } finally {
                host.stop()
            }
        }
    }

    @Test
    fun execReqWaitingOnRequiresMseqDoesNotDeadlockSubsequentInboundFrames() {
        FakePlatform().use { platform ->
            val appliedMseq = AtomicLong(0L)
            val capability = ExecCapability.of(
                RegisteredTool(
                    PHONE,
                    PhoneTool {
                        ToolOutcome.Success(ExecFixtures.resultJson("ready\n".toByteArray(Charsets.UTF_8)))
                    },
                ),
            )
            val bridge = ExecBridge(
                capability = capability,
                admission = AdmissionGate.Open,
                workspace = ExecWorkspace { appliedMseq.get() },
                clock = platform,
                logger = HostLog.None,
                readinessPollMs = 10L,
                readinessWaitLimitMs = 5_000L,
            )
            val host = DefaultPhoneDshHost(
                engine = platform.engine,
                controller = ControllerStateMachine.boot(persistedState = null),
                clock = platform,
                signals = platform,
                notifier = platform,
                exec = bridge,
                // Simulates a subsequent inbound frame (such as VFS_MUT) advancing
                // the applied watermark on the very same sequential pumpInbound loop.
                onWorkerConsole = { text ->
                    if (text == "advance-mseq-1") appliedMseq.set(1L)
                },
                scope = CoroutineScope(Dispatchers.Unconfined),
                logger = HostLog.None,
            )
            host.start()
            runBlocking { withTimeout(5_000) { host.ready.first { it } } }
            val assets = writeMinimalAssets(platform.tempDir.resolve("assets-mseq"))
            try {
                LoopbackServer(handler = host.channel).use { server ->
                    val endpoint = server.start(assets)
                    TestWebSocketClient.connect(
                        port = endpoint.port,
                        target = LoopbackConfiguration.CHANNEL_PATH,
                        token = endpoint.token,
                    ).use { ws ->
                        ws.sendBinaryFrame(workerHelloFrame(seq = 1L))
                        assertEquals(HostFrame.HELLO, HostFrame.typeOf(ws.readBinaryFrame()))

                        // Seq 2 requires mseq=1 (currently 0), so ExecBridge.awaitWorkspace suspends.
                        ws.sendBinaryFrame(
                            execRequestFrame(
                                execId = ExecFixtures.EXEC_ID,
                                idemKey = ExecFixtures.IDEM_A,
                                seq = 2L,
                                requiresMseq = 1L,
                            ),
                        )
                        // Seq 3 must be read by pumpInbound to advance appliedMseq to 1.
                        ws.sendBinaryFrame(consoleFrame("advance-mseq-1", seq = 3L))

                        val events = ArrayList<JSONObject>()
                        while (true) {
                            val frame = ws.readBinaryFrame()
                            assertEquals(HostFrame.EXEC_EVT, HostFrame.typeOf(frame))
                            val json = JSONObject(WireCodec.decode(frame))
                            events.add(json)
                            val type = json.getString("type")
                            if (type == "exit" || type == "error") break
                        }
                        assertEquals("start", events.first().getString("type"))
                        assertEquals("exit", events.last().getString("type"))
                        assertEquals(0, events.last().getInt("code"))
                    }
                }
            } finally {
                host.stop()
            }
        }
    }

    @Test
    fun onClosedCancelsPerConnectionExecCollectorWithoutCancellingExecutionScope() {
        FakePlatform().use { platform ->
            val tool = GatedTool()
            val bridge = ExecFixtures.bridge(tool = tool, name = PHONE)
            val host = DefaultPhoneDshHost(
                engine = platform.engine,
                controller = ControllerStateMachine.boot(persistedState = null),
                clock = platform,
                signals = platform,
                notifier = platform,
                exec = bridge,
                scope = CoroutineScope(Dispatchers.Unconfined),
                logger = HostLog.None,
            )
            host.start()
            runBlocking { withTimeout(5_000) { host.ready.first { it } } }
            try {
                val connection = RecordingLoopbackConnection("exec-close-cancel")
                val sentAfterClose = CopyOnWriteArrayList<ByteArray>()
                runBlocking {
                    host.channel.onOpen(connection)
                    host.channel.onBinary(connection, workerHelloFrame(seq = 1L))
                    // onBinary must return immediately while GatedTool is still suspended.
                    host.channel.onBinary(
                        connection,
                        execRequestFrame(
                            execId = ExecFixtures.EXEC_ID,
                            idemKey = ExecFixtures.IDEM_A,
                            seq = 2L,
                            requiresMseq = 0L,
                        ),
                    )
                    withTimeout(5_000) { tool.started.await() }
                    val sentBeforeClose = connection.sent.size
                    host.channel.onClosed(connection, ChannelCloseCause.TRANSPORT_LOST)

                    // Releasing the tool must still let the bridge's independent
                    // executionScope finish, while the closed connection's collector
                    // was cancelled and emits no further frames to the dead socket.
                    tool.release()
                    withTimeout(5_000) { tool.finished.await() }
                    if (connection.sent.size > sentBeforeClose) {
                        sentAfterClose.addAll(connection.sent.subList(sentBeforeClose, connection.sent.size))
                    }
                }
                assertTrue(
                    "closed connection must not receive EXEC_EVT frames after onClosed",
                    sentAfterClose.isEmpty(),
                )
            } finally {
                host.stop()
            }
        }
    }

    // ---- helpers ------------------------------------------------------------

    private fun writeMinimalAssets(root: Path): Path {
        Files.createDirectories(root)
        Files.write(root.resolve("index.html"), "<!doctype html><title>test</title>\n".toByteArray())
        return root
    }

    private fun execRequestFrame(
        execId: String,
        idemKey: String,
        seq: Long,
        requiresMseq: Long,
    ): ByteArray = WireCodec.encode(
        """
        {"type":"EXEC_REQ","fields":{
          "argv":["$PHONE","info"],
          "cwd":"/dsh/workspace",
          "exec_id":"$execId",
          "idem_key":"$idemKey",
          "requires_mseq":$requiresMseq
        }}
        """.trimIndent(),
        seq = seq,
    )

    private fun cancelFrame(execId: String, seq: Long): ByteArray = WireCodec.encode(
        """{"type":"EXEC_CTL","fields":{"exec_id":"$execId","op":"cancel"}}""",
        seq = seq,
    )

    private fun consoleFrame(text: String, seq: Long): ByteArray = WireCodec.encode(
        """{"type":"CONSOLE","fields":{"level":"info","text":"$text"}}""",
        seq = seq,
    )

    private companion object {
        const val PHONE: String = "phone"
    }
}

/**
 * Minimal RFC 6455 binary WebSocket client over [Socket], avoiding any Ktor
 * client compile dependency in `:dsh` while exercising the real Netty-backed
 * `LoopbackServer` / `LoopbackService.pumpInbound`.
 */
private class TestWebSocketClient private constructor(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream,
) : AutoCloseable {
    fun sendBinaryFrame(payload: ByteArray) {
        val header = ByteArrayOutputStream()
        header.write(0x82) // FIN=1, opcode=Binary (0x2)
        val length = payload.size
        when {
            length <= 125 -> header.write(0x80 or length)
            length <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write((length ushr 8) and 0xFF)
                header.write(length and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                val len64 = length.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((len64 ushr shift) and 0xFF).toInt())
                }
            }
        }
        val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        header.write(mask)
        val masked = ByteArray(length) { index ->
            (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
        }
        output.write(header.toByteArray())
        output.write(masked)
        output.flush()
    }

    fun readBinaryFrame(): ByteArray {
        while (true) {
            val head = readFully(input, 2)
            check(head.size == 2) { "WebSocket closed before frame header" }
            val opcode = head[0].toInt() and 0x0F
            val masked = (head[1].toInt() and 0x80) != 0
            val len = when (val shortLen = head[1].toInt() and 0x7F) {
                126 -> {
                    val ext = readFully(input, 2)
                    ((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)
                }
                127 -> {
                    val ext = readFully(input, 8)
                    var value = 0L
                    for (b in ext) value = (value shl 8) or (b.toLong() and 0xFF)
                    value.toInt()
                }
                else -> shortLen
            }
            val maskKey = if (masked) readFully(input, 4) else null
            val data = readFully(input, len)
            if (maskKey != null) {
                for (i in data.indices) {
                    data[i] = (data[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x02 -> return data
                0x09 -> {
                    // Reply to Ping with masked Pong and keep reading.
                    sendControlFrame(0x8A, data)
                }
                0x0A -> Unit // Ignore Pong
                else -> throw AssertionError("unexpected WebSocket opcode $opcode")
            }
        }
    }

    private fun sendControlFrame(firstByte: Int, payload: ByteArray) {
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val out = ByteArrayOutputStream()
        out.write(firstByte)
        out.write(0x80 or payload.size)
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i % 4].toInt())
        }
        output.write(out.toByteArray())
        output.flush()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private const val TIMEOUT_MILLIS = 5_000

        fun connect(port: Int, target: String, token: String): TestWebSocketClient {
            val socket = Socket()
            socket.soTimeout = TIMEOUT_MILLIS
            socket.connect(InetSocketAddress(LoopbackConfiguration.LOOPBACK_HOST, port), TIMEOUT_MILLIS)
            val key = Base64.getEncoder().encodeToString(ByteArray(16) { 0x07.toByte() })
            val handshake = buildString {
                append("GET ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(LoopbackConfiguration.LOOPBACK_HOST).append(':').append(port).append("\r\n")
                append("Connection: Upgrade\r\n")
                append("Upgrade: websocket\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                append("Authorization: Bearer ").append(token).append("\r\n\r\n")
            }
            val output = socket.getOutputStream()
            output.write(handshake.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val input = socket.getInputStream()
            val responseHead = readHeaderBlock(input).toString(Charsets.ISO_8859_1)
            check(responseHead.startsWith("HTTP/1.1 101")) {
                "WebSocket upgrade failed: ${responseHead.substringBefore("\r\n")}"
            }
            return TestWebSocketClient(socket, input, output)
        }

        private fun readHeaderBlock(input: InputStream): ByteArray {
            val buffer = ByteArrayOutputStream()
            val single = ByteArray(1)
            while (true) {
                val read = input.read(single)
                if (read < 0) break
                buffer.write(single, 0, read)
                if (buffer.size() >= 4) {
                    val bytes = buffer.toByteArray()
                    val n = bytes.size
                    if (bytes[n - 4] == 13.toByte() && bytes[n - 3] == 10.toByte() &&
                        bytes[n - 2] == 13.toByte() && bytes[n - 1] == 10.toByte()
                    ) {
                        return bytes
                    }
                }
            }
            return buffer.toByteArray()
        }

        private fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) break
                offset += read
            }
            return if (offset == count) out else out.copyOf(offset)
        }
    }
}
