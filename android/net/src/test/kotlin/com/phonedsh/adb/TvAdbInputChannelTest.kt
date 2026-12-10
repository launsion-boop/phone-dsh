// SPDX-License-Identifier: MIT
package com.phonedsh.adb

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvAdbInputChannelTest {

    @Test
    fun embeddedDexIntegrityAndLineFormattersMatchSwift() {
        val dex = TvAdbInputDaemon.dexBytes
        assertEquals(TvAdbInputDaemon.DEX_BYTE_COUNT, dex.size)
        assertArrayEquals(
            byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00),
            dex.copyOfRange(0, 8),
        )
        val sha256 = MessageDigest.getInstance("SHA-256").digest(dex)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(TvAdbInputDaemon.DEX_SHA256, sha256)
        assertEquals("0f548a91d82bfcd0e20ed656628a7f93416ff5b4b386f8537307993b18740452", TvAdbInputDaemon.DEX_SHA256)

        val sha8 = TvAdbInputDaemon.DEX_SHA256.take(8)
        assertEquals("/data/local/tmp/pdsh-input-daemon-$sha8.dex", TvAdbInputDaemon.REMOTE_DEX_PATH)

        val launchCmd = TvAdbInputDaemon.checkOrLaunchShellCommand
        assertTrue(launchCmd.contains(TvAdbInputDaemon.REMOTE_DEX_PATH))
        assertTrue(launchCmd.contains("wc -c < \"\$p\""))
        assertTrue(launchCmd.contains("\"${TvAdbInputDaemon.DEX_BYTE_COUNT}\""))
        assertTrue(launchCmd.contains("sha256sum \"\$p\""))
        assertTrue(launchCmd.contains("\"${TvAdbInputDaemon.DEX_SHA256}\""))

        assertEquals("k 1 22", TvAdbInputDaemon.formatKeyCommand(1L, 22))
        assertEquals("t 2 960 540", TvAdbInputDaemon.formatTapCommand(2L, 960, 540))
        assertEquals("s 3 100 500 100 100 240", TvAdbInputDaemon.formatSwipeCommand(3L, 100, 500, 100, 100, 240))
        assertEquals("s 4 0 0 10 10 40", TvAdbInputDaemon.formatSwipeCommand(4L, 0, 0, 10, 10, 5))
        assertEquals("s 5 0 0 10 10 2000", TvAdbInputDaemon.formatSwipeCommand(5L, 0, 0, 10, 10, 9999))
        assertEquals("p 6", TvAdbInputDaemon.formatPingCommand(6L))
    }

    @Test
    fun warmSessionReusesSingleTransportForKeyTapAndSwipe() = runBlocking {
        val endpoint = AdbEndpoint.of("192.168.1.50", 5555)
        val id = newIdentity()
        val transport = ScriptedAdb(
            listOf(
                connected(),
                AdbPacket(AdbPacket.OKAY, 11, 1),
                AdbPacket(AdbPacket.WRITE, 11, 1, shellFrame(1, "@READY\n".toByteArray())),
                AdbPacket(AdbPacket.OKAY, 11, 1),
                AdbPacket(AdbPacket.WRITE, 11, 1, shellFrame(1, "@1 OK\n".toByteArray())),
                AdbPacket(AdbPacket.OKAY, 11, 1),
                AdbPacket(AdbPacket.WRITE, 11, 1, shellFrame(1, "@2 OK\n".toByteArray())),
                AdbPacket(AdbPacket.OKAY, 11, 1),
                AdbPacket(AdbPacket.WRITE, 11, 1, shellFrame(1, "@3 OK\n".toByteArray())),
            ),
        )
        val opens = AtomicInteger(0)
        val channel = TvAdbInputChannel(
            identity = { id },
            transportFactory = {
                opens.incrementAndGet()
                transport
            },
        )

        assertTrue(channel.sendKey(endpoint, 22))
        assertTrue(channel.sendTap(endpoint, 960, 540))
        assertTrue(channel.sendSwipe(endpoint, 100, 500, 100, 100, 240))
        assertTrue(channel.isReady)
        assertEquals(1, opens.get())

        channel.close()
        assertTrue(transport.closed)
        channel.destroy()
    }

    @Test
    fun coldDeployUploadsDexAndStartsDaemonOnSameConnection() = runBlocking {
        val endpoint = AdbEndpoint.of("192.168.1.50", 5555)
        val id = newIdentity()
        val transport = ScriptedAdb(
            listOf(
                connected(),
                AdbPacket(AdbPacket.OKAY, 21, 1),
                AdbPacket(AdbPacket.WRITE, 21, 1, shellFrame(1, "@NEED_DEX\n".toByteArray())),
                AdbPacket(AdbPacket.CLOSE, 21, 1),
                AdbPacket(AdbPacket.OKAY, 22, 2),
                AdbPacket(AdbPacket.OKAY, 22, 2),
                AdbPacket(AdbPacket.OKAY, 22, 2),
                AdbPacket(AdbPacket.OKAY, 22, 2),
                AdbPacket(AdbPacket.WRITE, 22, 2, shellFrame(3, byteArrayOf(0))),
                AdbPacket(AdbPacket.CLOSE, 22, 2),
                AdbPacket(AdbPacket.OKAY, 23, 3),
                AdbPacket(AdbPacket.WRITE, 23, 3, shellFrame(1, "@READY\n".toByteArray())),
                AdbPacket(AdbPacket.OKAY, 23, 3),
                AdbPacket(AdbPacket.WRITE, 23, 3, shellFrame(1, "@1 OK\n".toByteArray())),
            ),
        )
        val channel = TvAdbInputChannel(identity = { id }, transportFactory = { transport })
        assertTrue(channel.sendKey(endpoint, 23))
        channel.close()
        channel.destroy()
    }

    @Test
    fun daemonFailEntersBackoffAndReturnsFalse() = runBlocking {
        val endpoint = AdbEndpoint.of("192.168.1.50", 5555)
        val id = newIdentity()
        val opens = AtomicInteger(0)
        val channel = TvAdbInputChannel(
            identity = { id },
            transportFactory = {
                opens.incrementAndGet()
                ScriptedAdb(
                    listOf(
                        connected(),
                        AdbPacket(AdbPacket.OKAY, 31, 1),
                        AdbPacket(AdbPacket.WRITE, 31, 1, shellFrame(1, "@FAIL blocked\n".toByteArray())),
                    ),
                )
            },
        )
        assertFalse(channel.sendKey(endpoint, 23))
        assertFalse(channel.sendKey(endpoint, 23))
        assertEquals(1, opens.get())
        channel.destroy()
    }
}
