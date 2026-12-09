// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: ScreenDiff & LoopGuard unit tests.
package com.phonedsh.venus

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAgentGuardsTest {

    @Test
    fun meanGrayHandlesUnsignedBytesWithoutSignWraparound() {
        val white = ByteArray(ScreenDiff.THUMB_WIDTH * ScreenDiff.THUMB_HEIGHT) { 0xFF.toByte() }
        val black = ByteArray(ScreenDiff.THUMB_WIDTH * ScreenDiff.THUMB_HEIGHT) { 0x00.toByte() }
        assertEquals(0.0, ScreenDiff.meanGray(white, white)!!, 0.0001)
        // Crucial Kotlin pitfall: 0xFF (-1 signed) vs 0x00 must yield 255.0, never 1.0.
        assertEquals(255.0, ScreenDiff.meanGray(white, black)!!, 0.0001)
        assertNull(ScreenDiff.meanGray(ByteArray(0), ByteArray(0)))
        assertNull(ScreenDiff.meanGray(ByteArray(4), ByteArray(5)))
    }

    @Test
    fun screenDiffSeparatesSameFromDifferentUsingPureKotlinPngDecoder() {
        val whitePng = solidGrayPng(width = 60, height = 100, gray = 255)
        val blackPng = solidGrayPng(width = 60, height = 100, gray = 0)
        val almostWhitePng = solidGrayPng(width = 60, height = 100, gray = 254)

        val same = ScreenDiff.mean(whitePng, whitePng)
        assertNotNull(same)
        assertTrue("Identical PNG diff should be < threshold: $same", same!! < ScreenDiff.UNCHANGED_THRESHOLD)

        val slight = ScreenDiff.mean(whitePng, almostWhitePng)
        assertNotNull(slight)
        assertTrue("1-level diff should be < threshold: $slight", slight!! < ScreenDiff.UNCHANGED_THRESHOLD)

        val different = ScreenDiff.mean(whitePng, blackPng)
        assertNotNull(different)
        assertTrue("White vs black diff should be > 200: $different", different!! > 200.0)

        val undecodable = ScreenDiff.mean(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), whitePng)
        assertNull("Undecodable frame must return null", undecodable)
    }

    @Test
    fun loopGuardNudgesOnceThenStopsOnTripleRepeat() {
        val guard = LoopGuard()
        val home = VenusAction.parse("<action>PressHome()</action>")
        assertFalse(guard.nudged)
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(home))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(home))
        val firstVerdict = guard.record(home)
        assertTrue("Third repeat must nudge", firstVerdict is LoopGuard.Verdict.Nudge)
        assertTrue(guard.nudged)

        // Fresh window after nudge.
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(home))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(home))
        val secondVerdict = guard.record(home)
        assertTrue("Repeating after nudge must stop", secondVerdict is LoopGuard.Verdict.Stop)
        assertTrue((secondVerdict as LoopGuard.Verdict.Stop).reason.startsWith("卡住了"))
    }

    @Test
    fun loopGuardDetectsPingPongAndBucketsNearbyCoordinatesHalfAwayFromZero() {
        val guard = LoopGuard()
        val back = VenusAction.parse("<action>Click(point=(206, 185))</action>")
        val row = VenusAction.parse("<action>Click(point=(895, 427))</action>")
        val rowNearby = VenusAction.parse("<action>Click(point=(890, 420))</action>")

        assertEquals(LoopGuard.key(row), LoopGuard.key(rowNearby))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(back))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(row))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(back))
        val nudge = guard.record(rowNearby)
        assertTrue("A, B, A, B must nudge", nudge is LoopGuard.Verdict.Nudge)

        // Second ping-pong cycle stops with ⇄ detail.
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(back))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(row))
        assertEquals(LoopGuard.Verdict.Proceed, guard.record(back))
        val stop = guard.record(rowNearby)
        assertTrue(stop is LoopGuard.Verdict.Stop)
        assertTrue((stop as LoopGuard.Verdict.Stop).reason.contains("⇄"))

        // Distinct spaced taps never trigger loop guard.
        val distinct = LoopGuard()
        for (x in listOf(100, 300, 500, 700, 900)) {
            assertEquals(
                LoopGuard.Verdict.Proceed,
                distinct.record(VenusAction.parse("<action>Click(point=($x, 500))</action>")),
            )
        }

        // Exact half-away-from-zero semantics (unlike JVM banker's rounding).
        assertEquals(1L, LoopGuard.roundHalfAwayFromZero(0.5))
        assertEquals(3L, LoopGuard.roundHalfAwayFromZero(2.5))
        assertEquals(-1L, LoopGuard.roundHalfAwayFromZero(-0.5))
        assertEquals(-3L, LoopGuard.roundHalfAwayFromZero(-2.5))
        assertEquals(0L, LoopGuard.roundHalfAwayFromZero(Double.NaN))
    }

    companion object {
        /** Builds a minimal valid 8-bit grayscale PNG (filter type 0) for pure-JVM tests. */
        fun solidGrayPng(width: Int, height: Int, gray: Int): ByteArray {
            val raw = ByteArray((width + 1) * height)
            val pixel = gray.coerceIn(0, 255).toByte()
            for (y in 0 until height) {
                val row = y * (width + 1)
                raw[row] = 0 // filter None
                for (x in 0 until width) {
                    raw[row + 1 + x] = pixel
                }
            }
            val deflater = Deflater()
            deflater.setInput(raw)
            deflater.finish()
            val compressed = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) compressed.write(buf, 0, n)
            }
            deflater.end()

            val out = ByteArrayOutputStream()
            val dos = DataOutputStream(out)
            dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val ihdr = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(width)
                    writeInt(height)
                    writeByte(8) // bit depth
                    writeByte(0) // grayscale
                    writeByte(0) // compression
                    writeByte(0) // filter
                    writeByte(0) // interlace
                }
            }.toByteArray()
            writeChunk(dos, "IHDR", ihdr)
            writeChunk(dos, "IDAT", compressed.toByteArray())
            writeChunk(dos, "IEND", ByteArray(0))
            dos.flush()
            return out.toByteArray()
        }

        private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            dos.writeInt(crc.value.toInt())
        }
    }
}
