// phone-dsh — :net tests: streaming 64 KiB ADB SYNC file transfer, 1 GiB cap, path confinement.
// SPDX-License-Identifier: MIT

package com.phonedsh.adb

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbNativeFileTransferTest {
    private val endpoint = AdbEndpoint("192.0.2.55", 5555)
    private val identity = newIdentity()

    @Test
    fun rejectsLocalPathTraversalSymlinksAndRemoteModeInjection() {
        val temp = Files.createTempDirectory("pdsh-adb-transfer-sec")
        val root = temp.resolve("transfers")
        Files.createDirectories(root)
        val outside = temp.resolve("secret.txt")
        Files.writeString(outside, "top-secret")
        val symlinkLeaf = root.resolve("link.bin")
        Files.createSymbolicLink(symlinkLeaf, outside)
        val symlinkDir = root.resolve("escape")
        Files.createSymbolicLink(symlinkDir, temp)
        val symlinkRoot = temp.resolve("root-link")
        Files.createSymbolicLink(symlinkRoot, root)

        val transfer = AdbNativeFileTransfer(
            transferRoot = root,
            identity = { identity },
            transportFactory = { _ -> throw AssertionError("Transport must never open on invalid local/remote path") },
        )

        val badLocalPaths = listOf(
            "/etc/passwd",
            "/dsh/workspace/file.bin",
            "/dsh/transfers/",
            "/dsh/transfers/..",
            "/dsh/transfers/../secret.txt",
            "/dsh/transfers/./file.bin",
            "/dsh/transfers/a//b.bin",
            "/dsh/transfers/a\\b.bin",
            "/dsh/transfers/bad\u0000name.bin",
            "/dsh/transfers/link.bin",
            "/dsh/transfers/escape/secret.txt",
        )
        for (path in badLocalPaths) {
            assertFailsAdb("push local=$path") {
                transfer.push(endpoint, path, "/sdcard/Download/out.bin")
            }
            assertFailsAdb("pull local=$path") {
                transfer.pull(endpoint, "/sdcard/Download/in.bin", path)
            }
        }

        // Symlinked transferRoot itself must be refused.
        val symlinkRootTransfer = AdbNativeFileTransfer(
            transferRoot = symlinkRoot,
            identity = { identity },
            transportFactory = { _ -> throw AssertionError("Transport must not open for symlinked transferRoot") },
        )
        assertFailsAdb("symlink transferRoot") {
            symlinkRootTransfer.pull(endpoint, "/sdcard/Download/in.bin", "/dsh/transfers/a.bin")
        }

        // Directory as push source must be refused.
        Files.createDirectories(root.resolve("subdir"))
        assertFailsAdb("directory as push source") {
            transfer.push(endpoint, "/dsh/transfers/subdir", "/sdcard/Download/out.bin")
        }

        // Remote path injection (including comma `,0777` mode injection!).
        val badRemotePaths = listOf(
            "",
            "/",
            "relative/path.bin",
            "/sdcard/Download/",
            "/sdcard/Download/a.bin,0777",
            "/sdcard/Download/a\u0000b",
            "/sdcard/Download/a\nb",
            "/sdcard/Download/a\rb",
            "/" + "a".repeat(1024),
        )
        for (remote in badRemotePaths) {
            assertFailsAdb("remote=$remote") {
                AdbNativeFileTransfer.validateRemotePath(remote)
            }
        }
    }

    @Test
    fun pushStreamsMultiple64KiBChunksOver4KiBAdbFrames() = runBlocking {
        val root = Files.createTempDirectory("pdsh-adb-push")
        val payload = ByteArray(150_000) { ((it * 31) and 0xFF).toByte() } // 2x 64 KiB + 18928 B
        Files.write(root.resolve("movie.bin"), payload)

        val server = FakeSyncAdbd(maxPayload = 4096)
        val transfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { server })
        val result = transfer.push(endpoint, "/dsh/transfers/movie.bin", "/sdcard/Download/movie.bin")

        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertEquals("/sdcard/Download/movie.bin", result.remotePath)
        assertEquals("/sdcard/Download/movie.bin,33188", server.receivedSendSpec)
        assertArrayEquals(payload, server.receivedPushBytes.toByteArray())
        assertTrue("Expected >= 3 SYNC DATA chunks for 150 KB file", server.pushDataChunks.size == 3)
        assertEquals(65_536, server.pushDataChunks[0])
        assertEquals(65_536, server.pushDataChunks[1])
        assertEquals(payload.size - 131_072, server.pushDataChunks[2])
        assertTrue(server.closed)
    }

    @Test
    fun pullStreamsMultiple64KiBChunksAtomicallyWithoutPartialLeftovers() = runBlocking {
        val root = Files.createTempDirectory("pdsh-adb-pull")
        val payload = ByteArray(140_000) { ((it * 17 + 5) and 0xFF).toByte() }

        val server = FakeSyncAdbd(maxPayload = 4096, pullPayload = payload)
        val transfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { server })
        val result = transfer.pull(endpoint, "/sdcard/Download/photo.bin", "/dsh/transfers/sub/photo.bin")

        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertEquals("/sdcard/Download/photo.bin", server.receivedRecvPath)
        assertArrayEquals(payload, Files.readAllBytes(root.resolve("sub/photo.bin")))
        val leftovers = Files.list(root.resolve("sub")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".partial") }.count()
        }
        assertEquals(0L, leftovers)
        assertTrue(server.closed)
    }

    @Test
    fun enforcesHardTransferLimitAndOomDataHeaderGuardAndDeletesPartial() = runBlocking {
        val root = Files.createTempDirectory("pdsh-adb-limits")
        val limit = 100_000L
        val overFile = ByteArray(100_001) { 0x42 }
        Files.write(root.resolve("too-big.bin"), overFile)

        // Push refuses file exceeding limit before touching transport.
        val pushLimited = AdbNativeFileTransfer(
            transferRoot = root,
            identity = { identity },
            transportFactory = { throw AssertionError("Transport must not open when local file exceeds limit") },
            maxTransferBytes = limit,
        )
        assertFailsAdb("push over limit") {
            pushLimited.push(endpoint, "/dsh/transfers/too-big.bin", "/sdcard/Download/too-big.bin")
        }

        // Pull aborts when remote stream exceeds limit and removes .partial file.
        val overPullServer = FakeSyncAdbd(maxPayload = 4096, pullPayload = overFile)
        val pullLimited = AdbNativeFileTransfer(
            transferRoot = root,
            identity = { identity },
            transportFactory = { overPullServer },
            maxTransferBytes = limit,
        )
        assertFailsAdb("pull over limit") {
            pullLimited.pull(endpoint, "/sdcard/Download/too-big.bin", "/dsh/transfers/out.bin")
        }
        assertFalse(Files.exists(root.resolve("out.bin")))
        assertNoPartials(root)

        // Forged DATA chunk header > 64 KiB (e.g., 0x7FFFFFFF) MUST fail immediately without OOM.
        val forgedHeader = ByteArrayOutputStream().apply {
            write("DATA".toByteArray(Charsets.US_ASCII))
            appendLe(0x7FFF_FFFFL)
        }.toByteArray()
        val forgedServer = ScriptedAdb(
            listOf(
                connected(),
                AdbPacket(AdbPacket.OKAY, 9, 1), // OPEN sync: OKAY
                AdbPacket(AdbPacket.OKAY, 9, 1), // RECV WRTE ACK
                AdbPacket(AdbPacket.WRITE, 9, 1, forgedHeader),
            ),
        )
        val oomGuardTransfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { forgedServer })
        val failure = assertFailsAdb("forged DATA length") {
            oomGuardTransfer.pull(endpoint, "/sdcard/Download/evil.bin", "/dsh/transfers/evil.bin")
        }
        assertEquals(AdbFailureKind.PROTOCOL_VIOLATION, failure.kind)
        assertFalse(Files.exists(root.resolve("evil.bin")))
        assertNoPartials(root)

        // Oversized FAIL payload length (> 4096) rejected as protocol violation.
        val hugeFail = ByteArrayOutputStream().apply {
            write("FAIL".toByteArray(Charsets.US_ASCII))
            appendLe(8192L)
        }.toByteArray()
        val hugeFailServer = ScriptedAdb(
            listOf(
                connected(),
                AdbPacket(AdbPacket.OKAY, 9, 1), // OPEN sync: OKAY
                AdbPacket(AdbPacket.OKAY, 9, 1), // RECV WRTE ACK
                AdbPacket(AdbPacket.WRITE, 9, 1, hugeFail),
            ),
        )
        val failGuardTransfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { hugeFailServer })
        val failErr = assertFailsAdb("huge FAIL length") {
            failGuardTransfer.pull(endpoint, "/sdcard/Download/err.bin", "/dsh/transfers/err.bin")
        }
        assertEquals(AdbFailureKind.PROTOCOL_VIOLATION, failErr.kind)
        assertNoPartials(root)
    }

    @Test
    fun refusesTlsAndEnforcesBusyExclusionAndCleansPartialOnFailure(): Unit = runBlocking {
        val root = Files.createTempDirectory("pdsh-adb-busy")
        Files.write(root.resolve("a.bin"), ByteArray(1024) { 1 })

        // TLS wireless debugging port must be refused.
        val tlsTransport = ScriptedAdb(listOf(AdbPacket(AdbPacket.TLS, 0x01000000, 0)))
        val tlsTransfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { tlsTransport })
        assertFailsAdb("TLS refused") {
            tlsTransfer.push(endpoint, "/dsh/transfers/a.bin", "/sdcard/Download/a.bin")
        }

        // Concurrent transfer on same local path must fail with BUSY.
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingTransport = object : AdbTransport {
            override fun start() {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw AdbFailure("released")
            }
            override fun read(count: Int): ByteArray = throw AdbFailure("unused")
            override fun write(bytes: ByteArray) {}
            override fun close() { release.countDown() }
        }
        val transfer = AdbNativeFileTransfer(root, { identity }, transportFactory = { blockingTransport })
        val first = async(Dispatchers.IO) {
            runCatching { transfer.push(endpoint, "/dsh/transfers/a.bin", "/sdcard/Download/a.bin") }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val busyErr = assertFailsAdb("concurrent busy") {
            transfer.push(endpoint, "/dsh/transfers/a.bin", "/sdcard/Download/b.bin")
        }
        assertEquals(AdbFailureKind.BUSY, busyErr.kind)
        release.countDown()
        first.await()
        Unit
    }

    private fun assertNoPartials(dir: Path) {
        val count = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".partial") }.count()
        }
        assertEquals("Expected no .partial leftovers", 0L, count)
    }

    private fun assertFailsAdb(label: String, block: suspend () -> Unit): AdbFailure {
        return runBlocking {
            try {
                block()
                throw AssertionError("Expected AdbFailure for $label")
            } catch (failure: AdbFailure) {
                failure
            }
        }
    }

    /** In-memory interactive ADB SYNC responder validating real wire framing. */
    private class FakeSyncAdbd(
        private val maxPayload: Int = 4096,
        private val pullPayload: ByteArray = ByteArray(0),
    ) : AdbTransport {
        private val outbound = ArrayDeque<Byte>()
        private val inbound = ByteArrayOutputStream()
        private var open = false
        private val syncStream = ByteArrayOutputStream()
        private var syncParseOffset = 0
        private var mode: String? = null
        val pushDataChunks = ArrayList<Int>()
        val receivedPushBytes = ByteArrayOutputStream()
        var receivedSendSpec: String? = null
        var receivedRecvPath: String? = null
        @Volatile var closed: Boolean = false

        override fun start() {}

        override fun read(count: Int): ByteArray = synchronized(this) {
            if (outbound.size < count) throw AdbFailure("fake adbd EOF")
            ByteArray(count) { outbound.removeFirst() }
        }

        override fun write(bytes: ByteArray) = synchronized(this) {
            inbound.write(bytes)
            processInboundPackets()
        }

        override fun close() {
            closed = true
        }

        private fun enqueue(packet: AdbPacket) {
            for (b in packet.encoded()) outbound.addLast(b)
        }

        private fun processInboundPackets() {
            while (true) {
                val all = inbound.toByteArray()
                if (all.size < 24) return
                val payloadLen = all.le32(12).toInt()
                if (all.size < 24 + payloadLen) return
                val cmd = all.le32(0)
                val arg0 = all.le32(4)
                val payload = all.copyOfRange(24, 24 + payloadLen)
                inbound.reset()
                if (all.size > 24 + payloadLen) {
                    inbound.write(all, 24 + payloadLen, all.size - 24 - payloadLen)
                }
                when (cmd) {
                    AdbPacket.CONNECT -> {
                        enqueue(AdbPacket(AdbPacket.CONNECT, 0x01000000, maxPayload.toLong(), "device::features=shell_v2;\u0000".toByteArray()))
                    }
                    AdbPacket.OPEN -> {
                        open = true
                        enqueue(AdbPacket(AdbPacket.OKAY, 77, arg0))
                    }
                    AdbPacket.WRITE -> {
                        if (open) {
                            syncStream.write(payload)
                            enqueue(AdbPacket(AdbPacket.OKAY, 77, arg0))
                            processSyncFrames(arg0)
                        }
                    }
                    AdbPacket.CLOSE -> {
                        open = false
                    }
                }
            }
        }

        private fun processSyncFrames(localId: Long) {
            val buf = syncStream.toByteArray()
            while (syncParseOffset + 8 <= buf.size) {
                val tag = String(buf, syncParseOffset, 4, Charsets.US_ASCII)
                val arg = buf.le32(syncParseOffset + 4).toInt()
                when (tag) {
                    "SEND" -> {
                        if (syncParseOffset + 8 + arg > buf.size) return
                        receivedSendSpec = String(buf, syncParseOffset + 8, arg, Charsets.UTF_8)
                        syncParseOffset += 8 + arg
                        mode = "SEND"
                    }
                    "DATA" -> {
                        if (syncParseOffset + 8 + arg > buf.size) return
                        pushDataChunks.add(arg)
                        receivedPushBytes.write(buf, syncParseOffset + 8, arg)
                        syncParseOffset += 8 + arg
                    }
                    "DONE" -> {
                        syncParseOffset += 8
                        if (mode == "SEND") {
                            val ok = ByteArrayOutputStream(8).apply {
                                write("OKAY".toByteArray(Charsets.US_ASCII))
                                appendLe(0)
                            }.toByteArray()
                            enqueue(AdbPacket(AdbPacket.WRITE, 77, localId, ok))
                        }
                    }
                    "RECV" -> {
                        if (syncParseOffset + 8 + arg > buf.size) return
                        receivedRecvPath = String(buf, syncParseOffset + 8, arg, Charsets.UTF_8)
                        syncParseOffset += 8 + arg
                        val resp = ByteArrayOutputStream()
                        var off = 0
                        while (off < pullPayload.size) {
                            val n = minOf(AdbNativeFileTransfer.CHUNK_SIZE, pullPayload.size - off)
                            resp.write("DATA".toByteArray(Charsets.US_ASCII))
                            resp.appendLe(n.toLong())
                            resp.write(pullPayload, off, n)
                            off += n
                        }
                        resp.write("DONE".toByteArray(Charsets.US_ASCII))
                        resp.appendLe(0)
                        val full = resp.toByteArray()
                        var pos = 0
                        while (pos < full.size) {
                            val slice = minOf(maxPayload, full.size - pos)
                            enqueue(AdbPacket(AdbPacket.WRITE, 77, localId, full.copyOfRange(pos, pos + slice)))
                            pos += slice
                        }
                    }
                    "QUIT" -> {
                        syncParseOffset += 8
                    }
                    else -> return
                }
            }
        }
    }
}
