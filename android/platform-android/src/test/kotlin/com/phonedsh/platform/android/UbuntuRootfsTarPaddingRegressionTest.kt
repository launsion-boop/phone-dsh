// phone-dsh — :platform-android regression test for BUG-AND-303 (TarReader.skipPadding).
// SPDX-License-Identifier: MIT

package com.phonedsh.platform.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UbuntuRootfsTarPaddingRegressionTest {

    /**
     * Wraps an [InputStream] so [skip] always returns a partial advance (at most
     * [maxSkip] bytes), mirroring `GZIPInputStream` / `InflaterInputStream` at
     * deflate block boundaries.
     */
    private class PartialSkipInputStream(
        input: InputStream,
        private val maxSkip: Long = 1L,
        private val maxRead: Int = Int.MAX_VALUE,
    ) : FilterInputStream(input) {
        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            return super.skip(minOf(n, maxSkip))
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, minOf(len, maxRead))
    }

    @Test
    fun safeTarExtractorHandlesPartialSkipAndPartialReadAcrossAlignedAndUnalignedEntries() {
        val root = Files.createTempDirectory("pdsh-tar-pad")
        try {
            val content1 = "a" // 1 byte -> 511 bytes padding
            val content2 = "hello world!\n" // 13 bytes -> 499 bytes padding
            val content3 = "x".repeat(511) // 511 bytes -> 1 byte padding
            val content4 = "y".repeat(512) // 512 bytes -> 0 bytes padding
            val content5 = "z".repeat(513) // 513 bytes -> 511 bytes padding

            val rawTar = tarBytes(
                Entry("bin", type = '5'),
                Entry("bin/one", data = content1.toByteArray(StandardCharsets.UTF_8)),
                Entry("bin/thirteen", data = content2.toByteArray(StandardCharsets.UTF_8)),
                Entry("bin/almost", data = content3.toByteArray(StandardCharsets.UTF_8)),
                Entry("bin/exact", data = content4.toByteArray(StandardCharsets.UTF_8)),
                Entry("bin/over", data = content5.toByteArray(StandardCharsets.UTF_8)),
            )

            val extractor = SafeTarExtractor(
                root = root,
                maxBytes = 1024L * 1024L,
                logger = { },
                link = { target, source ->
                    Files.createLink(target, source)
                    Unit
                },
            )
            PartialSkipInputStream(ByteArrayInputStream(rawTar), maxSkip = 1L, maxRead = 5).use {
                extractor.extract(it)
            }

            assertEquals(content1, readText(root.resolve("bin/one")))
            assertEquals(content2, readText(root.resolve("bin/thirteen")))
            assertEquals(content3, readText(root.resolve("bin/almost")))
            assertEquals(content4, readText(root.resolve("bin/exact")))
            assertEquals(content5, readText(root.resolve("bin/over")))
        } finally {
            removeRecursively(root)
        }
    }

    @Test
    fun safeTarExtractorRejectsTruncatedPadding() {
        val root = Files.createTempDirectory("pdsh-tar-trunc")
        try {
            val rawTar = tarBytes(
                Entry("bin", type = '5'),
                Entry("bin/one", data = "a".toByteArray(StandardCharsets.UTF_8)),
            )
            // Cut off halfway through the padding block after the first file.
            val truncated = rawTar.copyOf(512 + 512 + 100)
            val extractor = SafeTarExtractor(
                root = root,
                maxBytes = 1024L * 1024L,
                logger = { },
                link = { target, source ->
                    Files.createLink(target, source)
                    Unit
                },
            )
            try {
                ByteArrayInputStream(truncated).use { extractor.extract(it) }
                fail("expected IOException for truncated tar padding")
            } catch (failure: IOException) {
                assertTrue(failure.message.orEmpty().contains("truncated"))
            }
        } finally {
            removeRecursively(root)
        }
    }

    private data class Entry(
        val name: String,
        val type: Char = '0',
        val data: ByteArray = ByteArray(0),
        val mode: Int = 0b111_101_101,
    )

    private fun tarBytes(vararg entries: Entry): ByteArray {
        val out = ByteArrayOutputStream()
        for (entry in entries) {
            out.write(tarHeader(entry))
            if (entry.data.isNotEmpty()) {
                out.write(entry.data)
                val padding = (512 - (entry.data.size % 512)) % 512
                out.write(ByteArray(padding))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun tarHeader(entry: Entry): ByteArray {
        val header = ByteArray(512)
        writeAscii(header, 0, entry.name, 100)
        writeOctal(header, 100, entry.mode.toLong(), 8)
        writeOctal(header, 108, 0, 8)
        writeOctal(header, 116, 0, 8)
        writeOctal(header, 124, entry.data.size.toLong(), 12)
        writeOctal(header, 136, 0, 12)
        writeAscii(header, 148, "        ", 8)
        header[156] = entry.type.code.toByte()
        writeAscii(header, 257, "ustar", 5)
        header[262] = 0
        writeAscii(header, 263, "00", 2)
        var sum = 0L
        for (byte in header) sum += byte.toInt() and 0xFF
        writeAscii(header, 148, "%06o".format(sum) + "\u0000 ", 8)
        return header
    }

    private fun writeAscii(target: ByteArray, offset: Int, value: String, length: Int) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        bytes.copyInto(target, offset, 0, minOf(bytes.size, length))
    }

    private fun writeOctal(target: ByteArray, offset: Int, value: Long, length: Int) {
        writeAscii(target, offset, "%0${length - 1}o".format(value), length)
    }

    private fun readText(path: Path): String =
        String(Files.readAllBytes(path), StandardCharsets.UTF_8)

    private fun removeRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { stream ->
            val all = stream.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList())
            for (path in all) Files.deleteIfExists(path)
        }
    }
}
