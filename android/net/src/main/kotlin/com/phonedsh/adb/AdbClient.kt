// phone-dsh — :net / com.phonedsh.adb: one shell_v2 command over LAN TCP/IP ADB.
// SPDX-License-Identifier: MIT
//
// Kotlin end of `Sources/PhoneDSHADB/ADBClient.swift` and `ADBTransport.swift`.
// Each command owns its TCP connection. A deadline or a cancellation closes that
// connection; a command is never retried after OPEN because it may mutate the
// device. TLS (Android 11+ wireless-debugging pairing) is refused, exactly as on
// iOS: only the classic `adb tcpip` port is supported.
//
// The streaming FileHandle transfer of the Swift client (the Worker `adb push` /
// `adb pull` accelerator) is not ported: Android does not advertise
// `accelerator:adb` (see docs/protocol-changes/PC-20261108-android-adb-host.md).

package com.phonedsh.adb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A validated ADB target. */
public data class AdbEndpoint(public val host: String, public val port: Int) {
    public companion object {
        public fun of(host: String, port: Int = 5555): AdbEndpoint {
            val trimmed = host.trim()
            if (trimmed.isEmpty() || trimmed.length > 253 || port !in 1..65535 ||
                trimmed.any { it.isWhitespace() || it in "/\\@?#" }
            ) {
                throw AdbFailure("Enter an Android IP address or hostname and a port from 1 to 65535")
            }
            return AdbEndpoint(trimmed, port)
        }
    }
}

/** Blocking byte transport; [close] must unblock a pending [read]/[write]. */
public interface AdbTransport : AutoCloseable {
    public fun start()
    public fun read(count: Int): ByteArray
    public fun write(bytes: ByteArray)
    override fun close()
}

/** Plain TCP to `host:port`. */
public class AdbSocketTransport(private val host: String, private val port: Int) : AdbTransport {
    internal val endpointLabel: String get() = "$host:$port"
    private val socket = Socket()
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override fun start() {
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket.tcpNoDelay = true
        input = socket.getInputStream()
        output = socket.getOutputStream()
    }

    override fun read(count: Int): ByteArray {
        val stream = input ?: throw AdbFailure("ADB connection is not open")
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = stream.read(out, offset, count - offset)
            if (n < 0) throw AdbFailure("ADB connection closed; check authorization and TCP/IP debugging")
            offset += n
        }
        return out
    }

    override fun write(bytes: ByteArray) {
        val stream = output ?: throw AdbFailure("ADB connection is not open")
        stream.write(bytes)
        stream.flush()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
    }
}

/** What the MCP server needs from ADB; tests substitute a recorder. */
public interface AdbCommandExecuting {
    public suspend fun shell(
        endpoint: AdbEndpoint,
        command: String,
        stdin: ByteArray = ByteArray(0),
        timeoutMillis: Long = 30_000,
        outputLimit: Int = 8 * 1024 * 1024,
    ): AdbShellResult
}

/**
 * Handshake progress shared between the blocking reader and the wall-clock
 * guard: after adbd has been sent our key it may hold the socket open while the
 * TV shows its authorization prompt, and that wait must be distinguishable
 * from a plain network timeout.
 */
internal class AdbHandshakeState {
    @Volatile var authStarted: Boolean = false
    @Volatile var connected: Boolean = false
}

/** The production executor: a fresh TCP connection and the stored identity per command. */
public class AdbClient(
    private val identity: suspend () -> AdbIdentity,
    private val transport: (AdbEndpoint) -> AdbTransport = { AdbSocketTransport(it.host, it.port) },
) : AdbCommandExecuting {
    override suspend fun shell(
        endpoint: AdbEndpoint,
        command: String,
        stdin: ByteArray,
        timeoutMillis: Long,
        outputLimit: Int,
    ): AdbShellResult = runInternal(
        transport = transport(endpoint),
        identity = identity(),
        command = command,
        stdin = stdin,
        timeoutMillis = timeoutMillis,
        outputLimit = outputLimit,
        endpointLabel = "${endpoint.host}:${endpoint.port}",
    )

    /** Creates an independent persistent fast-input channel sharing this client's ADB identity. */
    public fun createInputChannel(): TvAdbInputChannel =
        TvAdbInputChannel(identity = identity, transportFactory = transport)

    public companion object {
        /**
         * Runs [command] on [transport] with a wall-clock [timeoutMillis]. The
         * deadline and coroutine cancellation both close the transport, which
         * unblocks the IO thread; the outcome is then reported as an error, never
         * retried.
         */
        public suspend fun run(
            transport: AdbTransport,
            identity: AdbIdentity,
            command: String,
            stdin: ByteArray = ByteArray(0),
            timeoutMillis: Long,
            outputLimit: Int,
        ): AdbShellResult = runInternal(
            transport = transport,
            identity = identity,
            command = command,
            stdin = stdin,
            timeoutMillis = timeoutMillis,
            outputLimit = outputLimit,
            endpointLabel = (transport as? AdbSocketTransport)?.endpointLabel ?: "custom",
        )

        private suspend fun runInternal(
            transport: AdbTransport,
            identity: AdbIdentity,
            command: String,
            stdin: ByteArray,
            timeoutMillis: Long,
            outputLimit: Int,
            endpointLabel: String,
        ): AdbShellResult {
            if (command.contains('\u0000') || command.toByteArray(Charsets.UTF_8).size >= 3800 ||
                stdin.size > 128 * 1024 * 1024 || timeoutMillis !in 100..3_600_000 ||
                outputLimit !in 1..1_073_741_824
            ) {
                throw AdbFailure("Invalid ADB command or execution limits")
            }
            val startedNs = System.nanoTime()
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.client.start",
                    mapOf(
                        "endpoint" to endpointLabel,
                        "command" to AdbTelemetry.preview(command, 200),
                        "timeout_ms" to timeoutMillis,
                        "input_bytes" to stdin.size,
                        "output_limit" to outputLimit,
                    ),
                )
            }
            val timedOut = AtomicBoolean(false)
            val handshake = AdbHandshakeState()
            return coroutineScope {
                val guard = launch(Dispatchers.IO) {
                    try {
                        delay(timeoutMillis)
                        timedOut.set(true)
                    } finally {
                        transport.close()
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        blocking(transport, identity, command, stdin, outputLimit, handshake, endpointLabel, startedNs)
                    }
                } catch (failure: CancellationException) {
                    recordClientError(
                        endpointLabel = endpointLabel,
                        startedNs = startedNs,
                        handshake = handshake,
                        timedOut = timedOut.get(),
                        cancelled = true,
                        errorKind = AdbFailureKind.CANCELLED.name,
                        message = failure.message ?: "cancelled",
                    )
                    throw failure
                } catch (failure: IOException) {
                    // A cancellation closed the socket: report the cancellation, not the IO error.
                    try {
                        currentCoroutineContext().ensureActive()
                    } catch (cancelled: CancellationException) {
                        recordClientError(
                            endpointLabel = endpointLabel,
                            startedNs = startedNs,
                            handshake = handshake,
                            timedOut = timedOut.get(),
                            cancelled = true,
                            errorKind = AdbFailureKind.CANCELLED.name,
                            message = cancelled.message ?: "cancelled",
                        )
                        throw cancelled
                    }
                    val resolved = if (timedOut.get()) {
                        timeoutFailure(handshake)
                    } else {
                        AdbFailure(failure.message ?: "ADB connection failed", AdbFailureKind.UNREACHABLE)
                    }
                    recordClientError(
                        endpointLabel = endpointLabel,
                        startedNs = startedNs,
                        handshake = handshake,
                        timedOut = timedOut.get(),
                        cancelled = false,
                        errorKind = resolved.kind.name,
                        message = resolved.message ?: "ADB connection failed",
                    )
                    throw resolved
                } catch (failure: AdbFailure) {
                    try {
                        currentCoroutineContext().ensureActive()
                    } catch (cancelled: CancellationException) {
                        recordClientError(
                            endpointLabel = endpointLabel,
                            startedNs = startedNs,
                            handshake = handshake,
                            timedOut = timedOut.get(),
                            cancelled = true,
                            errorKind = AdbFailureKind.CANCELLED.name,
                            message = cancelled.message ?: "cancelled",
                        )
                        throw cancelled
                    }
                    val resolved = if (timedOut.get()) timeoutFailure(handshake) else failure
                    recordClientError(
                        endpointLabel = endpointLabel,
                        startedNs = startedNs,
                        handshake = handshake,
                        timedOut = timedOut.get(),
                        cancelled = false,
                        errorKind = resolved.kind.name,
                        message = resolved.message ?: "ADB connection failed",
                    )
                    throw resolved
                } finally {
                    guard.cancel()
                    transport.close()
                }
            }
        }

        private fun elapsedMs(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000L

        private fun recordClientError(
            endpointLabel: String,
            startedNs: Long,
            handshake: AdbHandshakeState,
            timedOut: Boolean,
            cancelled: Boolean,
            errorKind: String,
            message: String,
        ) {
            if (!AdbTelemetry.isEnabled()) return
            AdbTelemetry.record(
                "adb.client.error",
                mapOf(
                    "endpoint" to endpointLabel,
                    "ok" to false,
                    "error_kind" to errorKind,
                    "error" to AdbTelemetry.preview(message, 300),
                    "cancelled" to cancelled,
                    "timed_out" to timedOut,
                    "auth_started" to handshake.authStarted,
                    "connected" to handshake.connected,
                    "duration_ms" to elapsedMs(startedNs),
                ),
            )
        }

        private fun previewOutputBytes(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            if (bytes.size >= 8 &&
                bytes[0] == 137.toByte() && bytes[1] == 80.toByte() &&
                bytes[2] == 78.toByte() && bytes[3] == 71.toByte()
            ) {
                return "<binary png ${bytes.size} bytes>"
            }
            val sliceLen = minOf(bytes.size, 1024)
            return AdbTelemetry.preview(String(bytes, 0, sliceLen, Charsets.UTF_8))
        }

        /**
         * A timeout after our key was sent but before CNXN is the TV prompt:
         * report it as unauthorized so the caller can keep waiting. Anything
         * else is a real timeout.
         */
        private fun timeoutFailure(handshake: AdbHandshakeState): AdbFailure =
            if (handshake.authStarted && !handshake.connected) {
                AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
            } else {
                AdbFailure("Android command timed out; its outcome is unknown")
            }

        /** EOF before CNXN: unauthorized once the AUTH exchange started, else unreachable. */
        private fun handshakeFailure(message: String?, authStep: Int): AdbFailure =
            if (authStep > 0) {
                AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
            } else {
                AdbFailure(message ?: "ADB connection failed", AdbFailureKind.UNREACHABLE)
            }

        internal fun blocking(
            transport: AdbTransport,
            identity: AdbIdentity,
            command: String,
            stdin: ByteArray,
            outputLimit: Int,
            handshake: AdbHandshakeState = AdbHandshakeState(),
            endpointLabel: String = (transport as? AdbSocketTransport)?.endpointLabel ?: "custom",
            startedNs: Long = System.nanoTime(),
        ): AdbShellResult {
            transport.start()
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.client.tcp_connected",
                    mapOf(
                        "endpoint" to endpointLabel,
                        "duration_ms" to elapsedMs(startedNs),
                    ),
                )
            }
            transport.write(
                AdbPacket(AdbPacket.CONNECT, 0x01000000, 4096, "host::features=shell_v2;\u0000".toByteArray()).encoded(),
            )
            var authStep = 0
            while (true) {
                val packet = try {
                    AdbPacket.read(transport)
                } catch (failure: AdbFailure) {
                    throw handshakeFailure(failure.message, authStep)
                } catch (failure: IOException) {
                    throw handshakeFailure(failure.message, authStep)
                }
                if (packet.command == AdbPacket.CONNECT) {
                    val banner = String(packet.payload, Charsets.UTF_8)
                    val features = banner.split("features=").drop(1).firstOrNull()
                        ?.split(';', '\u0000')?.firstOrNull()?.split(',').orEmpty()
                    if ("shell_v2" !in features) {
                        throw AdbFailure("Android does not advertise shell_v2 (Android 7+ required)",
                            AdbFailureKind.PROTOCOL_VIOLATION)
                    }
                    if (packet.arg1 < 4096) {
                        throw AdbFailure("Unsupported ADB packet limit", AdbFailureKind.PROTOCOL_VIOLATION)
                    }
                    handshake.connected = true
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "adb.client.cnxn",
                            mapOf(
                                "endpoint" to endpointLabel,
                                "banner" to AdbTelemetry.preview(banner, 200),
                                "features" to features,
                                "maxdata" to packet.arg1,
                                "auth_steps" to authStep,
                                "duration_ms" to elapsedMs(startedNs),
                            ),
                        )
                    }
                    break
                }
                if (packet.command == AdbPacket.TLS) {
                    throw AdbFailure(
                        "TLS wireless-debugging ports are not supported; use the Android TCP/IP ADB port, usually 5555",
                    )
                }
                if (packet.command != AdbPacket.AUTH || packet.arg0 != 1L || authStep >= 2) {
                    throw AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
                }
                val isSignature = authStep == 0
                val data = if (isSignature) identity.sign(packet.payload) else identity.publicKey()
                transport.write(AdbPacket(AdbPacket.AUTH, if (isSignature) 2L else 3L, 0L, data).encoded())
                authStep += 1
                handshake.authStarted = true
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "adb.client.auth",
                        mapOf(
                            "endpoint" to endpointLabel,
                            "auth_step" to authStep,
                            "auth_type" to if (isSignature) "signature" else "publickey",
                            "token_bytes" to packet.payload.size,
                            "duration_ms" to elapsedMs(startedNs),
                        ),
                    )
                }
            }
            transport.write(
                AdbPacket(AdbPacket.OPEN, 1, 0, ("shell,v2,raw:$command\u0000").toByteArray(Charsets.UTF_8)).encoded(),
            )
            val opened = AdbPacket.read(transport)
            if (opened.command != AdbPacket.OKAY || opened.arg1 != 1L || opened.arg0 == 0L) {
                throw AdbFailure("Android refused the shell service")
            }
            val remote = opened.arg0
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.client.open_ok",
                    mapOf(
                        "endpoint" to endpointLabel,
                        "remote_id" to remote,
                        "duration_ms" to elapsedMs(startedNs),
                    ),
                )
            }
            // One unacknowledged WRTE at a time. Keep consuming output while
            // uploading: pm can reject an APK before consuming all its bytes.
            var inputOffset = 0
            var inputClosed = false
            fun sendInput() {
                val frame = ByteArrayOutputStream()
                if (inputOffset < stdin.size) {
                    val count = minOf(4091, stdin.size - inputOffset)
                    frame.write(0)
                    frame.appendLe(count.toLong())
                    frame.write(stdin, inputOffset, count)
                    inputOffset += count
                } else {
                    frame.write(4)
                    frame.appendLe(0)
                    inputClosed = true
                }
                transport.write(AdbPacket(AdbPacket.WRITE, 1, remote, frame.toByteArray()).encoded())
            }
            sendInput()
            val decoder = AdbShellDecoder(outputLimit)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw AdbFailure("Android operation cancelled")
                val packet = AdbPacket.read(transport)
                if (packet.arg0 != remote || packet.arg1 != 1L) throw AdbFailure("ADB stream identity mismatch")
                when (packet.command) {
                    AdbPacket.WRITE -> {
                        decoder.append(packet.payload)
                        transport.write(AdbPacket(AdbPacket.OKAY, 1, remote).encoded())
                    }
                    AdbPacket.CLOSE -> {
                        transport.write(AdbPacket(AdbPacket.CLOSE, 1, remote).encoded())
                        val result = decoder.finish()
                        if (result.exitCode == 0 && inputOffset != stdin.size) {
                            throw AdbFailure("Android exited before receiving the entire input")
                        }
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.client.done",
                                mapOf(
                                    "endpoint" to endpointLabel,
                                    "ok" to true,
                                    "exit_code" to result.exitCode,
                                    "stdout_bytes" to result.stdout.size,
                                    "stderr_bytes" to result.stderr.size,
                                    "stdout_preview" to previewOutputBytes(result.stdout),
                                    "stderr_preview" to previewOutputBytes(result.stderr),
                                    "duration_ms" to elapsedMs(startedNs),
                                ),
                            )
                        }
                        return result
                    }
                    AdbPacket.OKAY -> if (!inputClosed && !decoder.exited) sendInput()
                    else -> throw AdbFailure("Unexpected ADB stream packet")
                }
            }
        }
    }
}
