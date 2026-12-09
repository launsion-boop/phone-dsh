// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.meeting:
// Optional high-speed USB NCM TCP client for Link meeting audio (`kind=5`, spec §3.2).

package com.phonedsh.meeting

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Optional USB NCM TCP transport for Link's wired `:8768` audio stream (spec §3.2).
 *
 * Frame wire format: `[len:u16BE][kind:u8][payload]` where `len = 1 + payload.size`.
 * 1. Sends `kind=0` + 32-char ASCII hex token and expects `kind=0` + `"ok"`.
 * 2. Sends `kind=3` keep-alive pings every 1 s so Link's 5 s idle timeout never drops the socket.
 * 3. Forwards every `kind=5` payload verbatim to [onMeetingAudioPayload] (identical wire bytes to
 *    BLE `audio` characteristic notifications).
 */
public class MeetingUsbTcpTransport(
    private val host: String,
    private val port: Int = DEFAULT_PORT,
    private val connectTimeoutMs: Int = 3_000,
) {
    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var keepAliveJob: Job? = null

    public suspend fun connectAndStream(
        token32Hex: String,
        scope: CoroutineScope,
        onMeetingAudioPayload: (ByteArray) -> Unit,
        onDisconnected: (Throwable?) -> Unit = {},
    ) {
        require(token32Hex.length == 32 && token32Hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "USB token must be 32 hex characters"
        }
        withContext(Dispatchers.IO) {
            val socket = Socket()
            var failure: Throwable? = null
            try {
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.tcpNoDelay = true
                socket.soTimeout = 5_000
                activeSocket = socket

                val out = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                val writeLock = Any()

                // 1. Authenticate with kind=0 + 32-char token.
                synchronized(writeLock) {
                    writeFrame(out, KIND_AUTH, token32Hex.toByteArray(StandardCharsets.US_ASCII))
                }
                val (authKind, authPayload) = readFrame(input)
                val authOk = authKind == KIND_AUTH &&
                    authPayload.size == 2 &&
                    authPayload[0] == 'o'.code.toByte() &&
                    authPayload[1] == 'k'.code.toByte()
                if (!authOk) {
                    throw IOException("USB NCM authentication rejected (kind=$authKind)")
                }

                // 2. Keepalive ping loop (1 s interval).
                keepAliveJob = scope.launch(Dispatchers.IO) {
                    while (isActive && !socket.isClosed) {
                        delay(KEEP_ALIVE_INTERVAL_MS)
                        runCatching {
                            synchronized(writeLock) {
                                writeFrame(out, KIND_PING, ByteArray(0))
                            }
                        }
                    }
                }

                // 3. Receive loop forwarding kind=5 payloads.
                while (isActive && !socket.isClosed) {
                    val (kind, payload) = readFrame(input)
                    if (kind == KIND_MEETING_AUDIO) {
                        onMeetingAudioPayload(payload)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                failure = err
            } finally {
                keepAliveJob?.cancel()
                keepAliveJob = null
                runCatching { socket.close() }
                if (activeSocket === socket) activeSocket = null
                onDisconnected(failure)
            }
        }
    }

    public fun close() {
        keepAliveJob?.cancel()
        keepAliveJob = null
        runCatching { activeSocket?.close() }
        activeSocket = null
    }

    public companion object {
        public const val DEFAULT_PORT: Int = 8768
        public const val KIND_AUTH: Int = 0
        public const val KIND_PING: Int = 3
        public const val KIND_PONG: Int = 4
        public const val KIND_MEETING_AUDIO: Int = 5
        private const val KEEP_ALIVE_INTERVAL_MS: Long = 1_000L

        internal fun writeFrame(out: OutputStream, kind: Int, payload: ByteArray) {
            val len = 1 + payload.size
            val header = byteArrayOf(
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
                (kind and 0xFF).toByte(),
            )
            out.write(header)
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }

        internal fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
            val len = input.readUnsignedShort()
            if (len < 1) throw EOFException("empty USB TCP frame")
            val kind = input.readUnsignedByte()
            val payload = ByteArray(len - 1)
            if (payload.isNotEmpty()) {
                input.readFully(payload)
            }
            return kind to payload
        }
    }
}
