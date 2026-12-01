// phone-dsh — :net / com.phonedsh.adb: streaming 1 GiB ADB SYNC push/pull transfer.
// SPDX-License-Identifier: MIT
//
// Kotlin end of `Sources/PhoneDSHADB/ADBNativeFiles.swift` plus direct ADB SYNC
// (`SEND`/`RECV`) streaming in 64 KiB chunks. Keeps memory O(64 KiB) so large
// transfers up to 1 GiB never OOM the JVM, enforces symlink-free confinement
// under the transfer root, and rejects remote path/mode injection.

package com.phonedsh.adb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Outcome of one streaming ADB file push or pull. */
public data class AdbFileTransferResult(
    public val localPath: String,
    public val remotePath: String,
    public val bytesTransferred: Long,
)

/**
 * Streams large files (up to [MAX_TRANSFER_BYTES] = 1 GiB) between the local
 * `/dsh/transfers/` directory and an Android device over ADB SYNC (`SEND`/`RECV`).
 */
public class AdbNativeFileTransfer(
    private val transferRoot: Path,
    private val identity: suspend () -> AdbIdentity,
    private val transportFactory: (AdbEndpoint) -> AdbTransport = { AdbSocketTransport(it.host, it.port) },
    private val maxTransferBytes: Long = MAX_TRANSFER_BYTES,
) {
    init {
        require(maxTransferBytes in 1L..MAX_TRANSFER_BYTES) {
            "maxTransferBytes must be in 1..$MAX_TRANSFER_BYTES"
        }
    }

    private val activeLocalPaths = ConcurrentHashMap.newKeySet<Path>()

    /**
     * Streams a local file at [localPath] (`/dsh/transfers/...`) to [remotePath]
     * on [endpoint] using ADB SYNC `SEND` in 64 KiB chunks.
     */
    public suspend fun push(
        endpoint: AdbEndpoint,
        localPath: String,
        remotePath: String,
        remoteMode: Int = DEFAULT_REMOTE_MODE,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): AdbFileTransferResult {
        validateTimeout(timeoutMillis)
        val cleanRemote = validateRemotePath(remotePath)
        val resolved = resolveLocalPath(localPath, createMissingParents = false)
        val lockKey = resolved.lockKey
        if (!activeLocalPaths.add(lockKey)) {
            throw AdbFailure("Another transfer is already using this local path", AdbFailureKind.BUSY)
        }
        try {
            if (!Files.exists(resolved.target, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(resolved.target) ||
                !Files.isRegularFile(resolved.target, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw AdbFailure("Transfer source must be a regular non-symlink file")
            }
            val declaredSize = try {
                Files.size(resolved.target)
            } catch (_: IOException) {
                throw AdbFailure("Cannot inspect transfer source")
            }
            if (declaredSize < 0 || declaredSize > maxTransferBytes) {
                throw AdbFailure("Transfer source exceeds the 1 GiB limit")
            }
            val mtimeSeconds = try {
                (Files.getLastModifiedTime(resolved.target, LinkOption.NOFOLLOW_LINKS).toMillis() / 1000L)
                    .coerceIn(0L, 0xFFFF_FFFFL)
            } catch (_: IOException) {
                System.currentTimeMillis() / 1000L
            }

            val adbIdentity = identity()
            val transport = transportFactory(endpoint)
            val bytes = runWithGuard(transport, timeoutMillis) { handshake ->
                val sync = openSync(transport, adbIdentity, handshake)
                val posixMode = POSIX_REGULAR_FILE_BITS or (remoteMode and 0x1FF)
                val sendSpec = "$cleanRemote,$posixMode".toByteArray(Charsets.UTF_8)
                sync.writeTagAndLen(TAG_SEND, sendSpec.size)
                sync.writeRaw(sendSpec)

                var transferred = 0L
                val chunk = ByteArray(CHUNK_SIZE)
                Files.newInputStream(resolved.target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw AdbFailure("Android transfer cancelled", AdbFailureKind.CANCELLED)
                        }
                        val read = input.read(chunk)
                        if (read < 0) break
                        if (read == 0) continue
                        if (transferred + read > maxTransferBytes) {
                            throw AdbFailure("Transfer source exceeded the 1 GiB limit while streaming")
                        }
                        sync.writeTagAndLen(TAG_DATA, read)
                        sync.writeRaw(chunk, 0, read)
                        transferred += read
                    }
                }
                sync.writeTagAndLen(TAG_DONE, mtimeSeconds.toInt())
                sync.flushWrites()

                val responseTag = sync.readExact(4)
                val responseArg = sync.readExact(4).le32(0)
                when {
                    responseTag.contentEquals(TAG_OKAY) -> {
                        sync.closeGracefully()
                        transferred
                    }
                    responseTag.contentEquals(TAG_FAIL) -> {
                        val reason = sync.readFailMessage(responseArg)
                        throw AdbFailure("Android push failed: $reason")
                    }
                    else -> throw AdbFailure(
                        "Unexpected ADB sync response during push",
                        AdbFailureKind.PROTOCOL_VIOLATION,
                    )
                }
            }
            return AdbFileTransferResult(localPath = localPath, remotePath = cleanRemote, bytesTransferred = bytes)
        } finally {
            activeLocalPaths.remove(lockKey)
        }
    }

    /**
     * Streams a remote file at [remotePath] on [endpoint] to [localPath]
     * (`/dsh/transfers/...`) using ADB SYNC `RECV` in 64 KiB chunks.
     *
     * Writes into a sibling `.adb-<uuid>.partial` file, fsyncs, verifies the
     * target is not a symlink, and atomically moves into place. Any error,
     * cancellation, or timeout deletes the `.partial` file in `finally`.
     */
    public suspend fun pull(
        endpoint: AdbEndpoint,
        remotePath: String,
        localPath: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): AdbFileTransferResult {
        validateTimeout(timeoutMillis)
        val cleanRemote = validateRemotePath(remotePath)
        val resolved = resolveLocalPath(localPath, createMissingParents = true)
        val lockKey = resolved.lockKey
        if (!activeLocalPaths.add(lockKey)) {
            throw AdbFailure("Another transfer is already using this local path", AdbFailureKind.BUSY)
        }
        val tempFile = resolved.parent.resolve(".adb-${UUID.randomUUID()}.partial")
        var committed = false
        try {
            if (Files.exists(resolved.target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(resolved.target) || Files.isDirectory(resolved.target, LinkOption.NOFOLLOW_LINKS)) {
                    throw AdbFailure("Transfer destination must not be a symbolic link or directory")
                }
            }
            val adbIdentity = identity()
            val transport = transportFactory(endpoint)
            val bytes = runWithGuard(transport, timeoutMillis) { handshake ->
                val sync = openSync(transport, adbIdentity, handshake)
                val remoteBytes = cleanRemote.toByteArray(Charsets.UTF_8)
                sync.writeTagAndLen(TAG_RECV, remoteBytes.size)
                sync.writeRaw(remoteBytes)
                sync.flushWrites()

                var transferred = 0L
                val buffer = ByteArray(CHUNK_SIZE)
                FileChannel.open(tempFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw AdbFailure("Android transfer cancelled", AdbFailureKind.CANCELLED)
                        }
                        val tag = sync.readExact(4)
                        val length = sync.readExact(4).le32(0)
                        when {
                            tag.contentEquals(TAG_DATA) -> {
                                if (length !in 0L..CHUNK_SIZE.toLong()) {
                                    throw AdbFailure(
                                        "ADB sync DATA chunk size out of bounds",
                                        AdbFailureKind.PROTOCOL_VIOLATION,
                                    )
                                }
                                val chunkLen = length.toInt()
                                if (transferred + chunkLen > maxTransferBytes) {
                                    throw AdbFailure("Transfer exceeds the 1 GiB limit")
                                }
                                if (chunkLen > 0) {
                                    sync.readInto(buffer, chunkLen)
                                    val wrap = ByteBuffer.wrap(buffer, 0, chunkLen)
                                    while (wrap.hasRemaining()) {
                                        channel.write(wrap)
                                    }
                                    transferred += chunkLen
                                }
                            }
                            tag.contentEquals(TAG_DONE) -> {
                                break
                            }
                            tag.contentEquals(TAG_FAIL) -> {
                                val reason = sync.readFailMessage(length)
                                throw AdbFailure("Android pull failed: $reason")
                            }
                            else -> throw AdbFailure(
                                "Unexpected ADB sync response during pull",
                                AdbFailureKind.PROTOCOL_VIOLATION,
                            )
                        }
                    }
                    channel.force(true)
                }

                // Re-check target immediately before commit to guard against symlink swap.
                if (Files.exists(resolved.target, LinkOption.NOFOLLOW_LINKS) &&
                    (Files.isSymbolicLink(resolved.target) || Files.isDirectory(resolved.target, LinkOption.NOFOLLOW_LINKS))
                ) {
                    throw AdbFailure("Transfer destination became a symbolic link or directory")
                }
                if (Files.isSymbolicLink(tempFile)) {
                    throw AdbFailure("Temporary transfer file is a symbolic link")
                }
                try {
                    Files.move(
                        tempFile,
                        resolved.target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tempFile, resolved.target, StandardCopyOption.REPLACE_EXISTING)
                }
                committed = true
                sync.closeGracefully()
                transferred
            }
            return AdbFileTransferResult(localPath = localPath, remotePath = cleanRemote, bytesTransferred = bytes)
        } finally {
            if (!committed) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
            activeLocalPaths.remove(lockKey)
        }
    }

    internal data class ResolvedLocalPath(
        val parent: Path,
        val target: Path,
        val lockKey: Path,
    )

    internal fun resolveLocalPath(localPath: String, createMissingParents: Boolean): ResolvedLocalPath {
        if (!localPath.startsWith(TRANSFER_PREFIX)) {
            throw AdbFailure("Large files must use /dsh/transfers/NAME")
        }
        if (localPath.contains('\u0000') || localPath.contains('\\')) {
            throw AdbFailure("Invalid transfer path")
        }
        val remainder = localPath.substring(TRANSFER_PREFIX.length)
        val segments = remainder.split('/')
        if (segments.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw AdbFailure("Invalid transfer path")
        }

        // Reject symlinked transferRoot itself.
        if (Files.exists(transferRoot, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(transferRoot) || !Files.isDirectory(transferRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw AdbFailure("Transfer root directory is invalid or is a symbolic link")
            }
        } else {
            try {
                Files.createDirectories(transferRoot)
            } catch (_: IOException) {
                throw AdbFailure("Cannot create transfer directory")
            }
            if (Files.isSymbolicLink(transferRoot) || !Files.isDirectory(transferRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw AdbFailure("Transfer root directory is invalid or is a symbolic link")
            }
        }

        val canonicalRoot = try {
            transferRoot.toRealPath()
        } catch (_: IOException) {
            throw AdbFailure("Cannot resolve transfer root directory")
        }

        var current = canonicalRoot
        for (index in 0 until segments.size - 1) {
            val next = current.resolve(segments[index])
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(next) || !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                    throw AdbFailure("Transfer parent is missing or is a symbolic link")
                }
            } else if (createMissingParents) {
                try {
                    Files.createDirectory(next)
                } catch (_: IOException) {
                    throw AdbFailure("Cannot create transfer subdirectory")
                }
                if (Files.isSymbolicLink(next) || !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                    throw AdbFailure("Transfer parent is a symbolic link")
                }
            } else {
                throw AdbFailure("Transfer parent is missing or is a symbolic link")
            }
            val realNext = try {
                next.toRealPath()
            } catch (_: IOException) {
                throw AdbFailure("Cannot resolve transfer parent directory")
            }
            if (!realNext.startsWith(canonicalRoot)) {
                throw AdbFailure("Transfer path escapes transfer directory")
            }
            current = realNext
        }

        val leafName = segments.last()
        val target = current.resolve(leafName).normalize()
        if (!target.startsWith(canonicalRoot) || target.parent != current) {
            throw AdbFailure("Transfer path escapes transfer directory")
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(target)) {
            throw AdbFailure("Transfer path must not be a symbolic link")
        }
        return ResolvedLocalPath(parent = current, target = target, lockKey = target)
    }

    private suspend fun <T> runWithGuard(
        transport: AdbTransport,
        timeoutMillis: Long,
        block: (AdbHandshakeState) -> T,
    ): T {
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
                    block(handshake)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                if (timedOut.get()) throw timeoutFailure(handshake)
                throw AdbFailure(failure.message ?: "ADB connection failed", AdbFailureKind.UNREACHABLE)
            } catch (failure: AdbFailure) {
                currentCoroutineContext().ensureActive()
                if (timedOut.get()) throw timeoutFailure(handshake)
                throw failure
            } finally {
                guard.cancel()
                transport.close()
            }
        }
    }

    private fun openSync(
        transport: AdbTransport,
        identity: AdbIdentity,
        handshake: AdbHandshakeState,
    ): SyncStream {
        transport.start()
        transport.write(
            AdbPacket(AdbPacket.CONNECT, 0x01000000, 4096, "host::features=shell_v2;\u0000".toByteArray()).encoded(),
        )
        var authStep = 0
        var peerMaxPayload = 4096
        while (true) {
            val packet = try {
                AdbPacket.read(transport)
            } catch (failure: AdbFailure) {
                throw handshakeFailure(failure.message, authStep)
            } catch (failure: IOException) {
                throw handshakeFailure(failure.message, authStep)
            }
            if (packet.command == AdbPacket.CONNECT) {
                if (packet.arg1 < 4096L) {
                    throw AdbFailure("Unsupported ADB packet limit", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                peerMaxPayload = minOf(packet.arg1, AdbPacket.MAX_PAYLOAD.toLong()).toInt()
                handshake.connected = true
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
            val data = if (authStep == 0) identity.sign(packet.payload) else identity.publicKey()
            transport.write(AdbPacket(AdbPacket.AUTH, if (authStep == 0) 2L else 3L, 0L, data).encoded())
            authStep += 1
            handshake.authStarted = true
        }

        transport.write(
            AdbPacket(AdbPacket.OPEN, LOCAL_STREAM_ID, 0L, "sync:\u0000".toByteArray(Charsets.UTF_8)).encoded(),
        )
        val opened = AdbPacket.read(transport)
        if (opened.command != AdbPacket.OKAY || opened.arg1 != LOCAL_STREAM_ID || opened.arg0 == 0L) {
            throw AdbFailure("Android refused the ADB sync service")
        }
        return SyncStream(transport, remoteId = opened.arg0, maxWritePayload = peerMaxPayload)
    }

    private fun timeoutFailure(handshake: AdbHandshakeState): AdbFailure =
        if (handshake.authStarted && !handshake.connected) {
            AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
        } else {
            AdbFailure("Android file transfer timed out; its outcome is unknown")
        }

    private fun handshakeFailure(message: String?, authStep: Int): AdbFailure =
        if (authStep > 0) {
            AdbFailure(ADB_AUTHORIZATION_PENDING_MESSAGE, AdbFailureKind.UNAUTHORIZED)
        } else {
            AdbFailure(message ?: "ADB connection failed", AdbFailureKind.UNREACHABLE)
        }

    private fun validateTimeout(timeoutMillis: Long) {
        if (timeoutMillis !in 100L..3_600_000L) {
            throw AdbFailure("Invalid ADB transfer timeout")
        }
    }

    /**
     * Framing adapter over one open ADB `sync:` stream, handling arbitrary
     * packet boundaries in both directions with O(64 KiB) working memory.
     */
    private class SyncStream(
        private val transport: AdbTransport,
        private val remoteId: Long,
        private val maxWritePayload: Int,
    ) {
        private val writeBuf = ByteArray(maxWritePayload)
        private var writeLen = 0
        private var readBuf = ByteArray(0)
        private var readPos = 0
        private var closedByPeer = false

        fun writeTagAndLen(tag: ByteArray, length: Int) {
            val header = ByteArray(8)
            System.arraycopy(tag, 0, header, 0, 4)
            header[4] = (length and 0xFF).toByte()
            header[5] = ((length ushr 8) and 0xFF).toByte()
            header[6] = ((length ushr 16) and 0xFF).toByte()
            header[7] = ((length ushr 24) and 0xFF).toByte()
            writeRaw(header, 0, 8)
        }

        fun writeRaw(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            var pos = offset
            var remaining = length
            while (remaining > 0) {
                val space = writeBuf.size - writeLen
                val toCopy = minOf(space, remaining)
                System.arraycopy(data, pos, writeBuf, writeLen, toCopy)
                writeLen += toCopy
                pos += toCopy
                remaining -= toCopy
                if (writeLen == writeBuf.size) {
                    flushWrites()
                }
            }
        }

        fun flushWrites() {
            if (writeLen == 0) return
            val payload = writeBuf.copyOf(writeLen)
            writeLen = 0
            transport.write(AdbPacket(AdbPacket.WRITE, LOCAL_STREAM_ID, remoteId, payload).encoded())
            while (true) {
                val packet = AdbPacket.read(transport)
                if (packet.arg0 != remoteId || packet.arg1 != LOCAL_STREAM_ID) {
                    throw AdbFailure("ADB stream identity mismatch", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                when (packet.command) {
                    AdbPacket.OKAY -> return
                    AdbPacket.WRITE -> {
                        appendInbound(packet.payload)
                        transport.write(AdbPacket(AdbPacket.OKAY, LOCAL_STREAM_ID, remoteId).encoded())
                    }
                    AdbPacket.CLOSE -> {
                        closedByPeer = true
                        transport.write(AdbPacket(AdbPacket.CLOSE, LOCAL_STREAM_ID, remoteId).encoded())
                        return
                    }
                    else -> throw AdbFailure("Unexpected ADB sync packet", AdbFailureKind.PROTOCOL_VIOLATION)
                }
            }
        }

        fun readExact(count: Int): ByteArray {
            val out = ByteArray(count)
            readInto(out, count)
            return out
        }

        fun readInto(dest: ByteArray, count: Int) {
            var written = 0
            while (written < count) {
                val available = readBuf.size - readPos
                if (available > 0) {
                    val take = minOf(available, count - written)
                    System.arraycopy(readBuf, readPos, dest, written, take)
                    readPos += take
                    written += take
                    if (readPos == readBuf.size) {
                        readBuf = ByteArray(0)
                        readPos = 0
                    }
                    continue
                }
                if (closedByPeer) {
                    throw AdbFailure("ADB sync stream closed unexpectedly")
                }
                val packet = AdbPacket.read(transport)
                if (packet.arg0 != remoteId || packet.arg1 != LOCAL_STREAM_ID) {
                    throw AdbFailure("ADB stream identity mismatch", AdbFailureKind.PROTOCOL_VIOLATION)
                }
                when (packet.command) {
                    AdbPacket.WRITE -> {
                        appendInbound(packet.payload)
                        transport.write(AdbPacket(AdbPacket.OKAY, LOCAL_STREAM_ID, remoteId).encoded())
                    }
                    AdbPacket.OKAY -> Unit
                    AdbPacket.CLOSE -> {
                        closedByPeer = true
                        transport.write(AdbPacket(AdbPacket.CLOSE, LOCAL_STREAM_ID, remoteId).encoded())
                    }
                    else -> throw AdbFailure("Unexpected ADB sync packet", AdbFailureKind.PROTOCOL_VIOLATION)
                }
            }
        }

        fun readFailMessage(length: Long): String {
            if (length <= 0L) return "unknown error"
            if (length > MAX_FAIL_MESSAGE_BYTES.toLong()) {
                throw AdbFailure("ADB sync FAIL payload exceeds bound", AdbFailureKind.PROTOCOL_VIOLATION)
            }
            val bytes = readExact(length.toInt())
            return String(bytes, Charsets.UTF_8).trim().ifEmpty { "unknown error" }
        }

        fun closeGracefully() {
            if (closedByPeer) return
            runCatching {
                val quit = ByteArrayOutputStream(8).apply {
                    write(TAG_QUIT)
                    appendLe(0)
                }.toByteArray()
                transport.write(AdbPacket(AdbPacket.WRITE, LOCAL_STREAM_ID, remoteId, quit).encoded())
                transport.write(AdbPacket(AdbPacket.CLOSE, LOCAL_STREAM_ID, remoteId).encoded())
            }
        }

        private fun appendInbound(payload: ByteArray) {
            if (payload.isEmpty()) return
            val remaining = readBuf.size - readPos
            val combined = ByteArray(remaining + payload.size)
            if (remaining > 0) {
                System.arraycopy(readBuf, readPos, combined, 0, remaining)
            }
            System.arraycopy(payload, 0, combined, remaining, payload.size)
            readBuf = combined
            readPos = 0
        }
    }

    public companion object {
        public const val CHUNK_SIZE: Int = 65_536
        public const val MAX_TRANSFER_BYTES: Long = 1_073_741_824L
        public const val TRANSFER_PREFIX: String = "/dsh/transfers/"
        public const val DEFAULT_REMOTE_MODE: Int = 420 // 0644 octal
        public const val MAX_REMOTE_PATH_BYTES: Int = 1024
        public const val MAX_FAIL_MESSAGE_BYTES: Int = 4096
        public const val DEFAULT_TIMEOUT_MILLIS: Long = 120_000L

        private const val LOCAL_STREAM_ID: Long = 1L
        private const val POSIX_REGULAR_FILE_BITS: Int = 0x8000 // S_IFREG (0100000 octal)

        internal val TAG_SEND: ByteArray = "SEND".toByteArray(Charsets.US_ASCII)
        internal val TAG_RECV: ByteArray = "RECV".toByteArray(Charsets.US_ASCII)
        internal val TAG_DATA: ByteArray = "DATA".toByteArray(Charsets.US_ASCII)
        internal val TAG_DONE: ByteArray = "DONE".toByteArray(Charsets.US_ASCII)
        internal val TAG_OKAY: ByteArray = "OKAY".toByteArray(Charsets.US_ASCII)
        internal val TAG_FAIL: ByteArray = "FAIL".toByteArray(Charsets.US_ASCII)
        internal val TAG_QUIT: ByteArray = "QUIT".toByteArray(Charsets.US_ASCII)

        /**
         * Validates an Android destination/source path for ADB SYNC.
         * Rejects relative paths, trailing `/`, NUL, CR/LF, `,` (prevents `SEND`
         * mode injection), and paths >= [MAX_REMOTE_PATH_BYTES] UTF-8 bytes.
         */
        public fun validateRemotePath(remotePath: String): String {
            if (!remotePath.startsWith("/") ||
                remotePath.length <= 1 ||
                remotePath.endsWith("/") ||
                remotePath.contains('\u0000') ||
                remotePath.contains('\r') ||
                remotePath.contains('\n') ||
                remotePath.contains(',')
            ) {
                throw AdbFailure("Invalid remote Android path")
            }
            if (remotePath.toByteArray(Charsets.UTF_8).size >= MAX_REMOTE_PATH_BYTES) {
                throw AdbFailure("Remote Android path exceeds length limit")
            }
            return remotePath
        }
    }
}
