// phone-dsh — :net / com.phonedsh.adb: persistent fast TV input daemon channel.
// SPDX-License-Identifier: MIT
//
// Kotlin counterpart of `Sources/PhoneDSHADB/TVADBInputChannel.swift`, inspired
// by StudyOnTV's `AdbInputDaemon` + `AdbInputChannel` (commit f62def2).
// Launches `PdshInputDaemon` once via `app_process` over an independent
// persistent `shell,v2,raw:` stream (with TCP_NODELAY), cutting D-Pad / tap /
// swipe injection latency from 350-900 ms down to ~5-15 ms while falling back
// seamlessly to `/system/bin/input` whenever unavailable.

package com.phonedsh.adb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public object TvAdbInputDaemon {
    public const val DEX_BYTE_COUNT: Int = 6452
    public const val DEX_SHA256: String = "0f548a91d82bfcd0e20ed656628a7f93416ff5b4b386f8537307993b18740452"
    public const val REMOTE_DEX_PATH: String = "/data/local/tmp/pdsh-input-daemon-0f548a91.dex"
    public const val DAEMON_CLASS_NAME: String = "PdshInputDaemon"

    /** Precompiled `classes.dex` from `scripts/tv-input-daemon/PdshInputDaemon.java` (`--min-api 21`). */
    public val dexBytes: ByteArray by lazy {
        val b64 = listOf(
            "ZGV4CjAzNQBMRwwPRF4Rk8Q/2DKMMwdf5jBz+IXWpCw0GQAAcAAAAHhWNBIAAAAAAAAAAHAYAACLAAAAcAAAACoAAACcAgAAJAAA",
            "AEQDAAAHAAAA9AQAAC8AAAAsBQAAAgAAAKQGAABQEgAA5AYAAM4PAADQDwAA1w8AAOYPAADrDwAA7g8AAPYPAAD5DwAAARAAAAkQ",
            "AAAMEAAADxAAABMQAAAWEAAAGxAAAB8QAAApEAAALBAAADAQAAAzEAAAOBAAADwQAABAEAAASRAAAE0QAABSEAAAbhAAAIEQAACW",
            "EAAAsBAAAMsQAADkEAAAABEAACQRAABEEQAAZxEAAIMRAACdEQAAtBEAANERAADoEQAA+hEAAA0SAAAkEgAANxIAAFoSAABvEgAA",
            "gRIAAJMSAAC2EgAAyhIAAN4SAAD5EgAADRMAACETAAA4EwAAVBMAAHATAACVEwAAoRMAALcTAAC9EwAAxBMAAO0TAADwEwAA9BMA",
            "APgTAAAFFAAACRQAAA8UAAAYFAAAHRQAACYUAAArFAAALhQAADIUAABGFAAAWxQAAHAUAAB1FAAAghQAAK0UAADSFAAA/RQAABEV",
            "AAAsFQAANBUAAEEVAABJFQAAUBUAAFkVAABjFQAAbRUAAHoVAACGFQAAkRUAAJ0VAACsFQAAsBUAALgVAADKFQAA1RUAAOMVAADw",
            "FQAA+xUAAAIWAAAKFgAAExYAABYWAAAcFgAAIRYAACkWAAAuFgAANBYAADwWAABBFgAARBYAAFAWAABaFgAAZRYAAG4WAAB3FgAA",
            "ehYAAIQWAACNFgAAlhYAAKcWAACqFgAAtRYAAMAWAADHFgAAzhYAANEWAADZFgAA4xYAAOkWAAD3FgAA/hYAAAcXAAAJAAAACgAA",
            "AAwAAAAQAAAAGQAAABoAAAAbAAAAHAAAAB0AAAAeAAAAHwAAACAAAAAhAAAAIgAAACMAAAAkAAAAJQAAACYAAAAnAAAAKAAAACkA",
            "AAAqAAAAKwAAACwAAAAtAAAALgAAAC8AAAAwAAAAMQAAADIAAAAzAAAANAAAADUAAAA2AAAANwAAADgAAAA5AAAAPwAAAEkAAABL",
            "AAAATAAAAE0AAAALAAAAAQAAAPwOAAANAAAAAgAAAAQPAAAOAAAAAgAAAPwOAAAQAAAAAwAAAAAAAAARAAAAAwAAAPwOAAASAAAA",
            "BAAAAAAAAAAWAAAACgAAAAwPAAASAAAAFAAAAAAAAAAXAAAAFAAAAPwOAAAUAAAAGAAAABwPAAAYAAAAHAAAACQPAAASAAAAHQAA",
            "AAAAAAATAAAAHQAAACwPAAAXAAAAHQAAADQPAAAVAAAAHgAAADwPAAAXAAAAHgAAAPwOAAASAAAAIQAAAAAAAAAYAAAAIgAAAEQP",
            "AAA/AAAAJQAAAAAAAABAAAAAJQAAABwPAABBAAAAJQAAADwPAABCAAAAJQAAAEwPAABEAAAAJQAAAGQPAABFAAAAJQAAAHAPAABG",
            "AAAAJQAAAIAPAABHAAAAJQAAAIgPAABDAAAAJQAAAJgPAABIAAAAJQAAAKAPAABDAAAAJQAAAKgPAABIAAAAJQAAALAPAABDAAAA",
            "JQAAAPwOAABIAAAAJQAAALgPAABDAAAAJQAAAMAPAABJAAAAJgAAAAAAAABKAAAAJgAAAMgPAAAXAAAAKQAAAPwOAAAEACIAbgAA",
            "AAQAHACEAAAABQACADoAAAAYABQAPAAAAB8AEABhAAAAHwASAHIAAAAkACMAPQAAAAQAHQAFAAAABAAaAGIAAAAFABIABQAAAAUA",
            "GABkAAAABQAZAGUAAAAFABcAZgAAAAUAFgBnAAAABQAgAGwAAAAFAAUAfQAAAAUADQB/AAAABgASAHcAAAAHAAMAhwAAAAkAFQAF",
            "AAAACgAGAHEAAAAKABIAewAAAAoAEwCAAAAADwAcAAUAAAAPAAsAegAAABEAGwAFAAAAEgASAFgAAAASAB4AeAAAABQACABZAAAA",
            "FAARAF4AAAAUAAsAYAAAABYAAAB0AAAAFwAfAAUAAAAYAAIAdQAAABgACQCJAAAAGQAEAHYAAAAaAAEAbQAAABoAAQBvAAAAHAAS",
            "AAUAAAAcAAcAWwAAAB0AIgBXAAAAHQAhAGoAAAAdAAwAfAAAAB0AIwCCAAAAHQALAIYAAAAeABIABQAAAB4AHgAFAAAAHgAOAFUA",
            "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",
            "TAAISW5qZWN0b3IAAUoAAkpMAAFMAANMQ0MAAkxJAAJMSgAHTEpKSUZGSQACTEwAA0xMTAAaTFBkc2hJbnB1dERhZW1vbiRJbmpl",
            "Y3RvcjsAEUxQZHNoSW5wdXREYWVtb247ABNMYW5kcm9pZC9vcy9Mb29wZXI7ABhMYW5kcm9pZC9vcy9TeXN0ZW1DbG9jazsAGUxh",
            "bmRyb2lkL3ZpZXcvSW5wdXRFdmVudDsAF0xhbmRyb2lkL3ZpZXcvS2V5RXZlbnQ7ABpMYW5kcm9pZC92aWV3L01vdGlvbkV2ZW50",
            "OwAiTGRhbHZpay9hbm5vdGF0aW9uL0VuY2xvc2luZ0NsYXNzOwAeTGRhbHZpay9hbm5vdGF0aW9uL0lubmVyQ2xhc3M7ACFMZGFs",
            "dmlrL2Fubm90YXRpb24vTWVtYmVyQ2xhc3NlczsAGkxkYWx2aWsvYW5ub3RhdGlvbi9UaHJvd3M7ABhMamF2YS9pby9CdWZmZXJl",
            "ZFJlYWRlcjsAFUxqYXZhL2lvL0lucHV0U3RyZWFtOwAbTGphdmEvaW8vSW5wdXRTdHJlYW1SZWFkZXI7ABVMamF2YS9pby9Qcmlu",
            "dFN0cmVhbTsAEExqYXZhL2lvL1JlYWRlcjsAEUxqYXZhL2xhbmcvQ2xhc3M7ABVMamF2YS9sYW5nL0V4Y2VwdGlvbjsAEUxqYXZh",
            "L2xhbmcvRmxvYXQ7ACFMamF2YS9sYW5nL0lsbGVnYWxTdGF0ZUV4Y2VwdGlvbjsAE0xqYXZhL2xhbmcvSW50ZWdlcjsAEExqYXZh",
            "L2xhbmcvTG9uZzsAEExqYXZhL2xhbmcvTWF0aDsAIUxqYXZhL2xhbmcvTnVtYmVyRm9ybWF0RXhjZXB0aW9uOwASTGphdmEvbGFu",
            "Zy9PYmplY3Q7ABJMamF2YS9sYW5nL1N0cmluZzsAGUxqYXZhL2xhbmcvU3RyaW5nQnVpbGRlcjsAEkxqYXZhL2xhbmcvU3lzdGVt",
            "OwASTGphdmEvbGFuZy9UaHJlYWQ7ABVMamF2YS9sYW5nL1Rocm93YWJsZTsAGkxqYXZhL2xhbmcvcmVmbGVjdC9NZXRob2Q7ABpM",
            "amF2YS9uaW8vY2hhcnNldC9DaGFyc2V0OwAjTGphdmEvbmlvL2NoYXJzZXQvU3RhbmRhcmRDaGFyc2V0czsACk1PREVfQVNZTkMA",
            "FFBkc2hJbnB1dERhZW1vbi5qYXZhAARUWVBFAAVVVEZfOAAnVW5hYmxlIHRvIHJlc29sdmUgSW5wdXRNYW5hZ2VyIGluamVjdG9y",
            "AAFWAAJWSQACVkoAC1ZKSklJSUlJSUlJAAJWTAAEVkxGRgAHVkxGRkZGSQADVkxJAAdWTEpKSUZGAANWTEwAAVoAAlpMABJbTGph",
            "dmEvbGFuZy9DbGFzczsAE1tMamF2YS9sYW5nL09iamVjdDsAE1tMamF2YS9sYW5nL1N0cmluZzsAA1xzKwALYWNjZXNzRmxhZ3MA",
            "KWFuZHJvaWQuaGFyZHdhcmUuaW5wdXQuSUlucHV0TWFuYWdlciRTdHViACNhbmRyb2lkLmhhcmR3YXJlLmlucHV0LklucHV0TWFu",
            "YWdlcgApYW5kcm9pZC5oYXJkd2FyZS5pbnB1dC5JbnB1dE1hbmFnZXJHbG9iYWwAEmFuZHJvaWQub3MuSUJpbmRlcgAZYW5kcm9p",
            "ZC5vcy5TZXJ2aWNlTWFuYWdlcgAGYXBwZW5kAAthc0ludGVyZmFjZQAGZXF1YWxzAAVmbHVzaAAHZm9yTmFtZQAIZ2V0Q2F1c2UA",
            "CGdldENsYXNzAAtnZXRJbnN0YW5jZQAKZ2V0TWVzc2FnZQAJZ2V0TWV0aG9kAApnZXRTZXJ2aWNlAA1nZXRTaW1wbGVOYW1lAAJp",
            "bgAGaW5qZWN0ABBpbmplY3RJbnB1dEV2ZW50AAlpbmplY3RLZXkADGluamVjdE1vdGlvbgALaW5qZWN0U3dpcGUACWluamVjdFRh",
            "cAAFaW5wdXQABmludm9rZQAHaXNFbXB0eQABawAEbWFpbgADbWF4AAZtZXRob2QAA21pbgAEbmFtZQAGb2J0YWluAANvdXQAAXAA",
            "CnBhcnNlRmxvYXQACHBhcnNlSW50AAlwYXJzZUxvbmcAB3ByZXBhcmUAB3ByaW50bG4AAXEACHJlYWRMaW5lAAdyZWN5Y2xlAAdy",
            "ZXBsYWNlAA9yZXNvbHZlSW5qZWN0b3IAAXMACXNhZmVFcnJvcgAJc2V0U291cmNlAAVzbGVlcAAFc3BsaXQAAXQABnRhcmdldAAI",
            "dG9TdHJpbmcABHRyaW0ADHVwdGltZU1pbGxpcwAFdmFsdWUAB3ZhbHVlT2YAngF+fkQ4eyJiYWNrZW5kIjoiZGV4IiwiY29tcGls",
            "YXRpb24tbW9kZSI6InJlbGVhc2UiLCJoYXMtY2hlY2tzdW1zIjpmYWxzZSwibWluLWFwaSI6MjEsInNoYS0xIjoiYWJhYWI0Njli",
            "NWViZDRkZDJiYjkxYmEwZWQ2ZjQ1Mjc3ZmFhZTRjYSIsInZlcnNpb24iOiI4LjYuMi1kZXYifQACDgGIARwBGBUCCwGIARgFAgwC",
            "TwQacBcPAg0BiAEcARgEAAIBAQAQARAAgIAE5A0BAIQOAQAIAAIaAoGABPgSAQqQEwEKgBQBCtQUAQrYFgEJlBcBCsAOAQrsEQEA",
            "AACoFwAAAgAAALEXAAC4FwAAAQAAAMEXAAAMGAAAAAAAAAEAAAAAAAAAAQAAAAQYAAAYGAAAAAAAAAUAAAAAAAAAAwAAAAQYAAAE",
            "AAAABBgAAAUAAAAEGAAABgAAAAQYAAAIAAAABBgAABAAAAAAAAAAAQAAAAAAAAABAAAAiwAAAHAAAAACAAAAKgAAAJwCAAADAAAA",
            "JAAAAEQDAAAEAAAABwAAAPQEAAAFAAAALwAAACwFAAAGAAAAAgAAAKQGAAABIAAACgAAAOQGAAADIAAACgAAAFsOAAABEAAAFQAA",
            "APwOAAACIAAAiwAAAM4PAAAEIAAABAAAAKgXAAAAIAAAAgAAAMoXAAADEAAAAwAAAAQYAAAGIAAAAgAAACAYAAAAEAAAAQAAAHAY",
            "AAA=",
        ).joinToString("")
        Base64.getDecoder().decode(b64)
    }

    public fun formatKeyCommand(seq: Long, keyCode: Int): String = "k $seq $keyCode"

    public fun formatTapCommand(seq: Long, x: Int, y: Int): String = "t $seq $x $y"

    public fun formatSwipeCommand(
        seq: Long,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): String {
        val clamped = durationMs.coerceIn(40, 2000)
        return "s $seq $x1 $y1 $x2 $y2 $clamped"
    }

    public fun formatPingCommand(seq: Long): String = "p $seq"

    internal val checkOrLaunchShellCommand: String
        get() = "p='$REMOTE_DEX_PATH'; if [ -f \"\$p\" ] && [ \"\$(wc -c < \"\$p\" 2>/dev/null | tr -d ' ')\" = \"$DEX_BYTE_COUNT\" ] && [ \"\$(sha256sum \"\$p\" 2>/dev/null | cut -d' ' -f1)\" = \"$DEX_SHA256\" ]; then CLASSPATH=\"\$p\" exec app_process / $DAEMON_CLASS_NAME; else echo @NEED_DEX; fi"

    internal val installDexShellCommand: String
        get() = "p='$REMOTE_DEX_PATH'; rm -f \"\$p\" && cat > \"\$p\" && chmod 444 \"\$p\""

    internal val directLaunchShellCommand: String
        get() = "CLASSPATH='$REMOTE_DEX_PATH' exec app_process / $DAEMON_CLASS_NAME"
}

/**
 * Independent persistent interactive ADB fast-input channel for Android TV Remote.
 */
public class TvAdbInputChannel(
    private val identity: suspend () -> AdbIdentity,
    private val transportFactory: (AdbEndpoint) -> AdbTransport = { AdbSocketTransport(it.host, it.port) },
) {
    private class InteractiveSession(
        val endpoint: AdbEndpoint,
        val transport: AdbTransport,
        val localId: Long,
        val remoteId: Long,
    ) {
        @Volatile
        var closed: Boolean = false
        private var pending = ByteArray(0)
        private val stdoutBuffer = StringBuilder()

        fun awaitReadyBlocking(): Boolean {
            val line = readUntilLineBlocking(requireOkay = false) {
                it == "@READY" || it == "@NEED_DEX" || it.startsWith("@FAIL")
            }
            if (line == "@READY") return true
            if (line == "@NEED_DEX") return false
            throw AdbFailure("TV fast input daemon failed to start: $line")
        }

        fun exchangeBlocking(commandLine: String, seq: Long) {
            if (closed) throw AdbFailure("Interactive input channel closed")
            val bytes = "$commandLine\n".toByteArray(Charsets.UTF_8)
            val frame = ByteArrayOutputStream(5 + bytes.size).apply {
                write(0)
                appendLe(bytes.size.toLong())
                write(bytes)
            }.toByteArray()
            transport.write(AdbPacket(AdbPacket.WRITE, localId, remoteId, frame).encoded())

            val prefix = "@$seq "
            val line = readUntilLineBlocking(requireOkay = true) { it.startsWith(prefix) }
            val body = line.substring(prefix.length)
            if (body.startsWith("ERR")) {
                throw AdbFailure("TV fast input error: $body")
            }
        }

        fun closeBlocking(graceful: Boolean) {
            if (closed) return
            closed = true
            if (graceful) {
                runCatching {
                    val quitBytes = "q\n".toByteArray(Charsets.UTF_8)
                    val frame = ByteArrayOutputStream(5 + quitBytes.size).apply {
                        write(0)
                        appendLe(quitBytes.size.toLong())
                        write(quitBytes)
                    }.toByteArray()
                    transport.write(AdbPacket(AdbPacket.WRITE, localId, remoteId, frame).encoded())
                    transport.write(AdbPacket(AdbPacket.CLOSE, localId, remoteId).encoded())
                }
            }
            runCatching { transport.close() }
        }

        private fun readUntilLineBlocking(requireOkay: Boolean, match: (String) -> Boolean): String {
            var gotOkay = !requireOkay
            var matchedLine = extractMatchedLine(match)
            if (gotOkay && matchedLine != null) return matchedLine

            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw AdbFailure("TV fast input interrupted", AdbFailureKind.CANCELLED)
                }
                val packet = AdbPacket.read(transport)
                if (packet.arg1 != localId) {
                    if (packet.command == AdbPacket.WRITE) {
                        runCatching { transport.write(AdbPacket(AdbPacket.CLOSE, packet.arg1, packet.arg0).encoded()) }
                    }
                    continue
                }
                when (packet.command) {
                    AdbPacket.OKAY -> {
                        gotOkay = true
                        if (matchedLine != null) return matchedLine
                    }
                    AdbPacket.WRITE -> {
                        transport.write(AdbPacket(AdbPacket.OKAY, localId, remoteId).encoded())
                        appendShellV2(packet.payload)
                        if (matchedLine == null) {
                            matchedLine = extractMatchedLine(match)
                        }
                        if (gotOkay && matchedLine != null) return matchedLine
                    }
                    AdbPacket.CLOSE -> {
                        closed = true
                        runCatching { transport.write(AdbPacket(AdbPacket.CLOSE, localId, remoteId).encoded()) }
                        val found = matchedLine ?: extractMatchedLine(match)
                        if (found != null) return found
                        throw AdbFailure("TV fast input daemon closed unexpectedly")
                    }
                    else -> throw AdbFailure("Unexpected ADB packet on fast input stream", AdbFailureKind.PROTOCOL_VIOLATION)
                }
            }
        }

        private fun appendShellV2(bytes: ByteArray) {
            pending += bytes
            while (pending.size >= 5) {
                val size = pending.le32(1)
                if (size > 65536L) {
                    throw AdbFailure("Fast input daemon frame exceeds limit", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                if (pending.size < size + 5) return
                val kind = pending[0].toInt() and 0xFF
                val payload = pending.copyOfRange(5, 5 + size.toInt())
                pending = pending.copyOfRange(5 + size.toInt(), pending.size)
                when (kind) {
                    1 -> {
                        stdoutBuffer.append(String(payload, Charsets.UTF_8))
                        if (stdoutBuffer.length > 16384) {
                            stdoutBuffer.delete(0, stdoutBuffer.length - 4096)
                        }
                    }
                    2 -> Unit // ignore stderr on line protocol
                    3 -> closed = true
                    else -> throw AdbFailure("Unexpected shell_v2 frame kind on fast input stream", AdbFailureKind.PROTOCOL_VIOLATION)
                }
            }
        }

        private fun extractMatchedLine(match: (String) -> Boolean): String? {
            while (true) {
                val nl = stdoutBuffer.indexOf("\n")
                if (nl < 0) return null
                val raw = stdoutBuffer.substring(0, nl)
                stdoutBuffer.delete(0, nl + 1)
                val trimmed = raw.trim()
                if (match(trimmed)) return trimmed
            }
        }
    }

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seqGen = AtomicLong(1L)
    @Volatile
    private var session: InteractiveSession? = null
    @Volatile
    private var disabledUntilMs: Long = 0L
    private var idleCloseJob: Job? = null
    private var warmUpJob: Job? = null

    public val isReady: Boolean
        get() = session?.let { !it.closed } == true

    public fun warmUp(endpoint: AdbEndpoint) {
        if (System.nanoTime() / 1_000_000L < disabledUntilMs) return
        val cur = session
        if (cur != null && !cur.closed && cur.endpoint == endpoint) return
        warmUpJob?.cancel()
        warmUpJob = scope.launch {
            runCatching {
                mutex.withLock {
                    ensureSessionLocked(endpoint)
                }
            }
        }
    }

    public suspend fun reset(endpoint: AdbEndpoint? = null) {
        warmUpJob?.cancel()
        warmUpJob = null
        disabledUntilMs = 0L
        mutex.withLock {
            val active = session
            if (active != null && (endpoint == null || active.endpoint != endpoint)) {
                closeSessionLocked(graceful = true)
            }
        }
    }

    public suspend fun close() {
        warmUpJob?.cancel()
        warmUpJob = null
        idleCloseJob?.cancel()
        idleCloseJob = null
        mutex.withLock {
            closeSessionLocked(graceful = true)
        }
    }

    public fun destroy() {
        warmUpJob?.cancel()
        warmUpJob = null
        idleCloseJob?.cancel()
        idleCloseJob = null
        val active = session
        session = null
        if (active != null) {
            scope.launch { active.closeBlocking(graceful = true) }
        }
        scope.cancel()
    }

    public suspend fun sendKey(endpoint: AdbEndpoint, keyCode: Int, timeoutMillis: Long = 2_500L): Boolean =
        sendCommand(endpoint, timeoutMillis) { seq -> TvAdbInputDaemon.formatKeyCommand(seq, keyCode) }

    public suspend fun sendTap(endpoint: AdbEndpoint, x: Int, y: Int, timeoutMillis: Long = 2_500L): Boolean =
        sendCommand(endpoint, timeoutMillis) { seq -> TvAdbInputDaemon.formatTapCommand(seq, x, y) }

    public suspend fun sendSwipe(
        endpoint: AdbEndpoint,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
        timeoutMillis: Long? = null,
    ): Boolean {
        val dur = durationMs.coerceIn(40, 2000)
        val effectiveTimeout = timeoutMillis ?: (dur.toLong() + 2_500L)
        return sendCommand(endpoint, effectiveTimeout) { seq ->
            TvAdbInputDaemon.formatSwipeCommand(seq, x1, y1, x2, y2, dur)
        }
    }

    private suspend fun sendCommand(
        endpoint: AdbEndpoint,
        timeoutMillis: Long,
        build: (Long) -> String,
    ): Boolean {
        if (System.nanoTime() / 1_000_000L < disabledUntilMs) return false
        return mutex.withLock {
            repeat(2) { attempt ->
                val active = try {
                    ensureSessionLocked(endpoint)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    return@withLock false
                }
                val seq = seqGen.getAndIncrement()
                val cmdLine = build(seq)
                try {
                    runGuardedIo(active.transport, timeoutMillis) {
                        active.exchangeBlocking(cmdLine, seq)
                    }
                    scheduleIdleClose()
                    return@withLock true
                } catch (c: CancellationException) {
                    closeSessionLocked(graceful = false)
                    throw c
                } catch (t: Throwable) {
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "tv_remote.fast_input_retry",
                            mapOf(
                                "endpoint" to "${endpoint.host}:${endpoint.port}",
                                "attempt" to (attempt + 1),
                                "error" to AdbTelemetry.preview(t.message ?: t.javaClass.simpleName, 160),
                            ),
                        )
                    }
                    closeSessionLocked(graceful = false)
                }
            }
            false
        }
    }

    private suspend fun ensureSessionLocked(endpoint: AdbEndpoint): InteractiveSession {
        val current = session
        if (current != null && !current.closed && current.endpoint == endpoint) {
            return current
        }
        closeSessionLocked(graceful = true)

        val id = identity()
        val transport = transportFactory(endpoint)
        return try {
            val created = runGuardedIo(transport, STARTUP_TIMEOUT_MS) {
                transport.start()
                performHandshakeBlocking(transport, id)

                var localId = 1L
                val remote1 = openShellStreamBlocking(transport, localId, TvAdbInputDaemon.checkOrLaunchShellCommand)
                val candidate = InteractiveSession(endpoint, transport, localId, remote1)
                if (candidate.awaitReadyBlocking()) {
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "tv_remote.fast_input_ready",
                            mapOf("endpoint" to "${endpoint.host}:${endpoint.port}", "deployed_dex" to false),
                        )
                    }
                    candidate
                } else {
                    runCatching { transport.write(AdbPacket(AdbPacket.CLOSE, localId, remote1).encoded()) }
                    drainUntilCloseBlocking(transport, localId, remote1)

                    localId += 1
                    uploadDexStreamBlocking(transport, localId, TvAdbInputDaemon.dexBytes)

                    localId += 1
                    val remote3 = openShellStreamBlocking(transport, localId, TvAdbInputDaemon.directLaunchShellCommand)
                    val deployed = InteractiveSession(endpoint, transport, localId, remote3)
                    if (!deployed.awaitReadyBlocking()) {
                        throw AdbFailure("TV fast input daemon did not report @READY after DEX deploy")
                    }
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "tv_remote.fast_input_ready",
                            mapOf("endpoint" to "${endpoint.host}:${endpoint.port}", "deployed_dex" to true),
                        )
                    }
                    deployed
                }
            }
            session = created
            scheduleIdleClose()
            created
        } catch (c: CancellationException) {
            runCatching { transport.close() }
            throw c
        } catch (t: Throwable) {
            runCatching { transport.close() }
            disabledUntilMs = System.nanoTime() / 1_000_000L + FAILURE_BACKOFF_MS
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "tv_remote.fast_input_unavailable",
                    mapOf(
                        "endpoint" to "${endpoint.host}:${endpoint.port}",
                        "error" to AdbTelemetry.preview(t.message ?: t.javaClass.simpleName, 160),
                    ),
                )
            }
            throw t
        }
    }

    private suspend fun <T> runGuardedIo(
        transport: AdbTransport,
        timeoutMillis: Long,
        block: () -> T,
    ): T {
        val timedOut = AtomicBoolean(false)
        return coroutineScope {
            val guard = launch(Dispatchers.IO) {
                delay(timeoutMillis.coerceAtLeast(100L))
                timedOut.set(true)
                runCatching { transport.close() }
            }
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (c: CancellationException) {
                runCatching { transport.close() }
                throw c
            } catch (io: IOException) {
                if (timedOut.get()) throw AdbFailure("TV fast input timed out")
                throw AdbFailure(io.message ?: "TV fast input IO error", AdbFailureKind.UNREACHABLE)
            } catch (f: AdbFailure) {
                if (timedOut.get()) throw AdbFailure("TV fast input timed out")
                throw f
            } finally {
                guard.cancel()
            }
        }
    }

    private fun performHandshakeBlocking(transport: AdbTransport, identity: AdbIdentity) {
        transport.write(
            AdbPacket(AdbPacket.CONNECT, 0x01000000, 4096, "host::features=shell_v2;\u0000".toByteArray()).encoded(),
        )
        var authStep = 0
        while (true) {
            val packet = try {
                AdbPacket.read(transport)
            } catch (t: Throwable) {
                if (authStep > 0) throw AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
                throw t
            }
            if (packet.command == AdbPacket.CONNECT) {
                val banner = String(packet.payload, Charsets.UTF_8)
                val features = banner.split("features=").drop(1).firstOrNull()
                    ?.split(';', '\u0000')?.firstOrNull()?.split(',').orEmpty()
                if ("shell_v2" !in features) {
                    throw AdbFailure("Android does not advertise shell_v2", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                if (packet.arg1 < 4096) {
                    throw AdbFailure("Unsupported ADB packet limit", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                return
            }
            if (packet.command == AdbPacket.TLS) {
                throw AdbFailure("TLS wireless-debugging ports are not supported")
            }
            if (packet.command != AdbPacket.AUTH || packet.arg0 != 1L || authStep >= 2) {
                throw AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
            }
            val isSignature = authStep == 0
            val data = if (isSignature) identity.sign(packet.payload) else identity.publicKey()
            transport.write(AdbPacket(AdbPacket.AUTH, if (isSignature) 2L else 3L, 0L, data).encoded())
            authStep += 1
        }
    }

    private fun openShellStreamBlocking(transport: AdbTransport, localId: Long, command: String): Long {
        transport.write(
            AdbPacket(AdbPacket.OPEN, localId, 0, ("shell,v2,raw:$command\u0000").toByteArray(Charsets.UTF_8)).encoded(),
        )
        while (true) {
            val pkt = AdbPacket.read(transport)
            if (pkt.arg1 != localId) {
                if (pkt.command == AdbPacket.WRITE) {
                    runCatching { transport.write(AdbPacket(AdbPacket.CLOSE, pkt.arg1, pkt.arg0).encoded()) }
                }
                continue
            }
            if (pkt.command != AdbPacket.OKAY || pkt.arg0 == 0L) {
                throw AdbFailure("Android refused fast input shell service")
            }
            return pkt.arg0
        }
    }

    private fun drainUntilCloseBlocking(transport: AdbTransport, localId: Long, remoteId: Long) {
        while (true) {
            val pkt = AdbPacket.read(transport)
            if (pkt.arg1 != localId) continue
            if (pkt.command == AdbPacket.WRITE) {
                transport.write(AdbPacket(AdbPacket.OKAY, localId, remoteId).encoded())
            } else if (pkt.command == AdbPacket.CLOSE) {
                runCatching { transport.write(AdbPacket(AdbPacket.CLOSE, localId, remoteId).encoded()) }
                return
            }
        }
    }

    private fun uploadDexStreamBlocking(transport: AdbTransport, localId: Long, dexBytes: ByteArray) {
        val remoteId = openShellStreamBlocking(transport, localId, TvAdbInputDaemon.installDexShellCommand)
        var offset = 0
        var inputClosed = false
        fun sendNextChunk() {
            val frame = ByteArrayOutputStream()
            if (offset < dexBytes.size) {
                val count = minOf(4091, dexBytes.size - offset)
                frame.write(0)
                frame.appendLe(count.toLong())
                frame.write(dexBytes, offset, count)
                offset += count
            } else {
                frame.write(4)
                frame.appendLe(0)
                inputClosed = true
            }
            transport.write(AdbPacket(AdbPacket.WRITE, localId, remoteId, frame.toByteArray()).encoded())
        }
        sendNextChunk()
        val decoder = AdbShellDecoder(65536)
        while (true) {
            val pkt = AdbPacket.read(transport)
            if (pkt.arg1 != localId) continue
            when (pkt.command) {
                AdbPacket.WRITE -> {
                    decoder.append(pkt.payload)
                    transport.write(AdbPacket(AdbPacket.OKAY, localId, remoteId).encoded())
                }
                AdbPacket.OKAY -> if (!inputClosed && !decoder.exited) sendNextChunk()
                AdbPacket.CLOSE -> {
                    transport.write(AdbPacket(AdbPacket.CLOSE, localId, remoteId).encoded())
                    val res = decoder.finish()
                    if (res.exitCode != 0 || offset != dexBytes.size) {
                        throw AdbFailure("Failed to deploy fast input daemon DEX (exit=${res.exitCode})")
                    }
                    return
                }
                else -> throw AdbFailure("Unexpected ADB packet during DEX deploy", AdbFailureKind.PROTOCOL_VIOLATION)
            }
        }
    }

    private fun scheduleIdleClose() {
        idleCloseJob?.cancel()
        idleCloseJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            mutex.withLock {
                closeSessionLocked(graceful = true)
            }
        }
    }

    private suspend fun closeSessionLocked(graceful: Boolean) {
        val active = session ?: return
        session = null
        withContext(Dispatchers.IO) {
            active.closeBlocking(graceful = graceful)
        }
    }

    private companion object {
        const val STARTUP_TIMEOUT_MS = 8_000L
        const val IDLE_TIMEOUT_MS = 5 * 60 * 1_000L
        const val FAILURE_BACKOFF_MS = 60_000L
    }
}
