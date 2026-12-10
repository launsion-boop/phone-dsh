// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// Incremental RFC 7845 Ogg Opus stream writer and RFC 3533/7845 demuxer.

package com.phonedsh.domain.device.tonolink.meeting

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

public class OggOpusException(message: String) : IllegalArgumentException(message)

/** Opus packet TOC helpers (RFC 6716 §3.1). */
public object OpusPacketUtil {
    private val silkSamples = intArrayOf(480, 960, 1920, 2880)
    private val hybridSamples = intArrayOf(480, 960)
    private val celtSamples = intArrayOf(120, 240, 480, 960)

    private fun frameSamples48k(config: Int): Int = when (config) {
        in 0..11 -> silkSamples[config % 4]
        in 12..15 -> hybridSamples[config % 2]
        else -> celtSamples[config % 4]
    }

    /**
     * Duration of an Opus packet in 48 kHz samples, or `null` when malformed
     * (empty, missing code-3 frame count, or > 120 ms / 5760 samples).
     */
    public fun sampleCount48k(packet: ByteArray): Int? {
        if (packet.isEmpty()) return null
        val toc = packet[0].toInt() and 0xFF
        val perFrame = frameSamples48k(toc ushr 3)
        val frames = when (toc and 0x03) {
            0 -> 1
            1, 2 -> 2
            else -> {
                if (packet.size < 2) return null
                packet[1].toInt() and 0x3F
            }
        }
        val total = perFrame * frames
        if (frames <= 0 || total > 5760) return null
        return total
    }

    /**
     * One-byte TOC-only silence/concealment Opus packet of the requested duration.
     * For 60 ms (meeting frame default): SILK narrowband config 3, code 0, mono -> `0x18`.
     */
    public fun silence(milliseconds: Int = 60): ByteArray {
        val config = when {
            milliseconds < 15 -> 0
            milliseconds < 30 -> 1
            milliseconds < 50 -> 2
            else -> 3
        }
        return byteArrayOf((config shl 3).toByte())
    }
}

/**
 * Ogg CRC-32 (polynomial `0x04C11DB7`, init 0, no reflection, no final XOR),
 * computed over each Ogg page with its 4-byte checksum field zeroed.
 */
public object OggCrc32 {
    private val table: IntArray = IntArray(256) { index ->
        var value = index shl 24
        for (bit in 0 until 8) {
            value = if ((value and 0x8000_0000.toInt()) != 0) {
                (value shl 1) xor 0x04C1_1DB7
            } else {
                value shl 1
            }
        }
        value
    }

    public fun checksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        val end = offset + length
        for (i in offset until end) {
            val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor table[idx]
        }
        return crc
    }
}

/**
 * Durable byte sink abstraction separating Ogg Opus framing from `FileOutputStream` /
 * `FileDescriptor.sync()` so JVM tests can assert exact `flush -> sync -> rec_ack` ordering.
 */
public interface DurableByteSink : Closeable {
    public fun write(bytes: ByteArray)
    public fun flush()
    public fun sync()
}

/** Production file-backed sink that invokes `FileDescriptor.sync()` (`fsync`) on [sync]. */
public class FileDurableByteSink(
    file: File,
) : DurableByteSink {
    private val fos: FileOutputStream

    init {
        file.parentFile?.mkdirs()
        fos = FileOutputStream(file, false)
    }

    override fun write(bytes: ByteArray) {
        fos.write(bytes)
    }

    override fun flush() {
        fos.flush()
    }

    override fun sync() {
        fos.flush()
        fos.fd.sync()
    }

    override fun close() {
        fos.close()
    }
}

/** In-memory sink useful for chunk remuxing and unit tests. */
public class InMemoryDurableByteSink : DurableByteSink {
    private val out = ByteArrayOutputStream()
    public var flushCount: Int = 0
        private set
    public var syncCount: Int = 0
        private set
    public var closed: Boolean = false
        private set

    override fun write(bytes: ByteArray) {
        out.write(bytes)
    }

    override fun flush() {
        flushCount += 1
    }

    override fun sync() {
        flushCount += 1
        syncCount += 1
    }

    override fun close() {
        closed = true
    }

    public fun toByteArray(): ByteArray = out.toByteArray()
}

/**
 * Incremental RFC 7845 Ogg Opus stream writer (spec §6.2).
 *
 * Writes `OpusHead` + `OpusTags` headers immediately, then incrementally flushes
 * Ogg pages roughly every second (~16-17 60 ms frames at 48 kHz granule `+2880/frame`)
 * so multi-hour recordings use constant memory. Calling [flushAndSync] forces all
 * pending packets into an Ogg page and executes `flush()` + `fsync` (`sync()`) before
 * the receiver emits `rec_ack`.
 */
public class IncrementalOggOpusWriter(
    private val sink: DurableByteSink,
    public val options: Options = Options(),
) : Closeable {
    public data class Options(
        public val serialNumber: UInt = 0x50445348u,
        public val preSkip: Int = 312,
        public val inputSampleRate: Int = 16_000,
        public val channels: Int = 1,
        public val vendor: String = "dshbot-android",
        public val comments: List<String> = emptyList(),
        /** Close a page once it accumulates >= 48,000 samples (~1 s, 16-17 frames at 60 ms). */
        public val maxPageSamples: Int = 48_000,
        public val frameMilliseconds: Int = 60,
        /** RFC 7845 §5.1 `OpusHead` output gain in Q7.8 dB (`32 * 256 = 8192` => +32 dB). */
        public val outputGainQ78: Short = 8192,
    )

    private var headersWritten = false
    private var finished = false
    private var pageSequence: UInt = 0u
    private var isFirstPage = true
    private var continued = false

    private val segments = ArrayList<Byte>(255)
    private val body = ByteArrayOutputStream(4096)
    private var pageGranule: ULong = ULong.MAX_VALUE
    private var pageSamples: Int = 0

    public var totalGranule: ULong = 0u
        private set
    public var writtenPackets: Long = 0L
        private set
    private var lastToc: Byte? = null

    /** Writes `OpusHead` and `OpusTags` header pages if not already written. */
    public fun writeHeaders() {
        if (headersWritten) return
        headersWritten = true
        writeOggPacket(buildOpusHead(), granule = 0uL, flushAfter = true, endOfStream = false)
        writeOggPacket(buildOpusTags(), granule = 0uL, flushAfter = true, endOfStream = false)
    }

    /**
     * Appends one raw Opus packet. An empty packet becomes a TOC-only silence frame
     * of the previous packet's duration (or `0x18` for 60 ms) to preserve the timeline.
     */
    public fun writePacket(rawPacket: ByteArray) {
        check(!finished) { "OggOpus stream is already finished" }
        if (!headersWritten) writeHeaders()

        val packet = if (rawPacket.isEmpty()) {
            val prev = lastToc
            if (prev != null) byteArrayOf((prev.toInt() and 0xFC).toByte())
            else OpusPacketUtil.silence(options.frameMilliseconds)
        } else {
            rawPacket
        }

        val samples = OpusPacketUtil.sampleCount48k(packet)
            ?: throw OggOpusException("invalid Opus packet TOC / frame count")
        lastToc = packet[0]
        totalGranule += samples.toULong()
        pageSamples += samples
        writtenPackets += 1L

        val flushNow = pageSamples >= options.maxPageSamples
        writeOggPacket(packet, granule = totalGranule, flushAfter = flushNow, endOfStream = false)
        if (flushNow) pageSamples = 0
    }

    /**
     * Flushes any buffered audio packets into an Ogg page and calls `flush()` + `sync()`
     * (`FileDescriptor.sync()`). Must complete before emitting `rec_ack`.
     */
    public fun flushAndSync() {
        if (!headersWritten) writeHeaders()
        if (segments.isNotEmpty()) {
            flushPage(endOfStream = false)
            pageSamples = 0
        }
        sink.flush()
        sink.sync()
    }

    /**
     * Finalizes the logical Ogg Opus stream with an EOS (`0x04`) page, syncs to disk,
     * and closes the underlying sink.
     */
    public fun finish() {
        if (finished) return
        if (!headersWritten) writeHeaders()
        if (segments.isNotEmpty()) {
            flushPage(endOfStream = true)
            pageSamples = 0
        } else {
            // All audio packets were already flushed on an earlier durable boundary:
            // emit a valid RFC 3533 0-segment EOS page carrying the final granule.
            pageGranule = totalGranule
            emitPage(endOfStream = true, allowEmpty = true)
        }
        sink.flush()
        sink.sync()
        sink.close()
        finished = true
    }

    override fun close() {
        if (!finished) {
            finish()
        }
    }

    private fun writeOggPacket(
        packet: ByteArray,
        granule: ULong,
        flushAfter: Boolean,
        endOfStream: Boolean,
    ) {
        var offset = 0
        var started = false
        while (true) {
            if (segments.size == MAX_SEGMENTS) {
                flushPage(endOfStream = false)
                continued = started
            }
            started = true
            val remaining = packet.size - offset
            val chunk = minOf(255, remaining)
            segments.add(chunk.toByte())
            if (chunk > 0) {
                body.write(packet, offset, chunk)
                offset += chunk
            }
            if (chunk < 255) break
        }
        pageGranule = granule
        if (flushAfter || endOfStream) {
            flushPage(endOfStream = endOfStream)
        }
    }

    private fun flushPage(endOfStream: Boolean) {
        if (segments.isEmpty()) return
        emitPage(endOfStream = endOfStream, allowEmpty = false)
    }

    private fun emitPage(endOfStream: Boolean, allowEmpty: Boolean) {
        if (segments.isEmpty() && !allowEmpty) return
        var flags = 0
        if (continued) flags = flags or 0x01
        if (isFirstPage) flags = flags or 0x02
        if (endOfStream) flags = flags or 0x04

        val bodyBytes = body.toByteArray()
        val headerLen = 27 + segments.size
        val page = ByteArray(headerLen + bodyBytes.size)
        page[0] = 'O'.code.toByte()
        page[1] = 'g'.code.toByte()
        page[2] = 'g'.code.toByte()
        page[3] = 'S'.code.toByte()
        page[4] = 0
        page[5] = flags.toByte()
        writeU64Le(page, 6, pageGranule)
        writeU32Le(page, 14, options.serialNumber)
        writeU32Le(page, 18, pageSequence)
        // CRC placeholder at 22..25 stays 0 while computing checksum.
        page[26] = segments.size.toByte()
        for (i in segments.indices) {
            page[27 + i] = segments[i]
        }
        if (bodyBytes.isNotEmpty()) {
            bodyBytes.copyInto(page, destinationOffset = headerLen)
        }

        val crc = OggCrc32.checksum(page)
        writeU32Le(page, 22, crc.toUInt())
        sink.write(page)

        pageSequence += 1u
        segments.clear()
        body.reset()
        pageGranule = ULong.MAX_VALUE
        isFirstPage = false
        continued = false
    }

    private fun buildOpusHead(): ByteArray {
        val out = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[8] = 1 // version
        out[9] = (options.channels and 0xFF).toByte()
        writeU16Le(out, 10, options.preSkip)
        writeU32Le(out, 12, options.inputSampleRate.toUInt())
        writeU16Le(out, 16, options.outputGainQ78.toInt() and 0xFFFF) // RFC 7845 Q7.8 output gain
        out[18] = 0 // channel mapping family 0
        return out
    }

    private fun buildOpusTags(): ByteArray {
        val vendorBytes = options.vendor.toByteArray(Charsets.UTF_8)
        val commentBytes = options.comments.map { it.toByteArray(Charsets.UTF_8) }
        val totalSize = 8 + 4 + vendorBytes.size + 4 + commentBytes.sumOf { 4 + it.size }
        val out = ByteArray(totalSize)
        var pos = 0
        "OpusTags".toByteArray(Charsets.US_ASCII).copyInto(out, pos)
        pos += 8
        writeU32Le(out, pos, vendorBytes.size.toUInt())
        pos += 4
        vendorBytes.copyInto(out, pos)
        pos += vendorBytes.size
        writeU32Le(out, pos, commentBytes.size.toUInt())
        pos += 4
        for (c in commentBytes) {
            writeU32Le(out, pos, c.size.toUInt())
            pos += 4
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }

    private companion object {
        const val MAX_SEGMENTS = 255
    }
}

/** Convenience batch muxer built on [IncrementalOggOpusWriter]. */
public object OggOpusMuxer {
    public fun mux(
        packets: List<ByteArray>,
        options: IncrementalOggOpusWriter.Options = IncrementalOggOpusWriter.Options(),
    ): ByteArray {
        val sink = InMemoryDurableByteSink()
        IncrementalOggOpusWriter(sink, options).use { writer ->
            writer.writeHeaders()
            for (packet in packets) {
                writer.writePacket(packet)
            }
            writer.finish()
        }
        return sink.toByteArray()
    }
}

public class OggPage(
    public val headerType: Int,
    public val granulePosition: ULong,
    public val serialNumber: UInt,
    public val sequenceNumber: UInt,
    public val checksum: UInt,
    public val segmentTable: ByteArray,
    public val body: ByteArray,
) {
    public val isContinued: Boolean get() = (headerType and 0x01) != 0
    public val isBeginningOfStream: Boolean get() = (headerType and 0x02) != 0
    public val isEndOfStream: Boolean get() = (headerType and 0x04) != 0
}

public class OggOpusStream(
    public val channels: Int,
    public val preSkip: Int,
    public val inputSampleRate: Int,
    public val outputGain: Short,
    public val vendor: String,
    public val comments: List<String>,
    public val packets: List<ByteArray>,
    public val pages: List<OggPage>,
) {
    public val finalGranule: ULong
        get() = pages.lastOrNull { it.granulePosition != ULong.MAX_VALUE }?.granulePosition ?: 0uL

    public val durationMs: Long
        get() {
            val pre = preSkip.toULong()
            val samples = if (finalGranule > pre) finalGranule - pre else 0uL
            return ((samples * 1000uL) / 48_000uL).toLong()
        }
}

/** Single-stream RFC 7845 Ogg Opus demuxer verifying every page CRC-32 and sequence number. */
public object OggOpusDemuxer {
    public fun pages(data: ByteArray): List<OggPage> {
        val result = ArrayList<OggPage>()
        var offset = 0
        while (offset < data.size) {
            if (data.size - offset < 27 ||
                data[offset] != 'O'.code.toByte() ||
                data[offset + 1] != 'g'.code.toByte() ||
                data[offset + 2] != 'g'.code.toByte() ||
                data[offset + 3] != 'S'.code.toByte()
            ) {
                throw OggOpusException("no OggS capture pattern at offset $offset")
            }
            if (data[offset + 4].toInt() != 0) {
                throw OggOpusException("unsupported Ogg version ${data[offset + 4]}")
            }
            val segCount = data[offset + 26].toInt() and 0xFF
            val headerLen = 27 + segCount
            if (data.size - offset < headerLen) {
                throw OggOpusException("truncated Ogg page header at offset $offset")
            }
            val table = data.copyOfRange(offset + 27, offset + headerLen)
            var bodyLen = 0
            for (b in table) bodyLen += (b.toInt() and 0xFF)
            val pageLen = headerLen + bodyLen
            if (data.size - offset < pageLen) {
                throw OggOpusException("truncated Ogg page body at offset $offset")
            }

            val pageCopy = data.copyOfRange(offset, offset + pageLen)
            val storedCrc = readU32Le(pageCopy, 22)
            pageCopy[22] = 0
            pageCopy[23] = 0
            pageCopy[24] = 0
            pageCopy[25] = 0
            val computed = OggCrc32.checksum(pageCopy).toUInt()
            if (computed != storedCrc) {
                throw OggOpusException("CRC mismatch on page ${result.size}")
            }

            result.add(
                OggPage(
                    headerType = data[offset + 5].toInt() and 0xFF,
                    granulePosition = readU64Le(data, offset + 6),
                    serialNumber = readU32Le(data, offset + 14),
                    sequenceNumber = readU32Le(data, offset + 18),
                    checksum = storedCrc,
                    segmentTable = table,
                    body = data.copyOfRange(offset + headerLen, offset + pageLen),
                ),
            )
            offset += pageLen
        }
        return result
    }

    public fun parse(data: ByteArray): OggOpusStream {
        val allPages = pages(data)
        val first = allPages.firstOrNull() ?: throw OggOpusException("no Ogg pages")
        val serial = first.serialNumber
        val streamPages = allPages.filter { it.serialNumber == serial }
        val packets = ArrayList<ByteArray>()
        val partial = ByteArrayOutputStream()
        var expectedSeq = first.sequenceNumber

        for (page in streamPages) {
            if (page.sequenceNumber != expectedSeq) {
                throw OggOpusException("page sequence gap at ${page.sequenceNumber}")
            }
            expectedSeq += 1u
            if (!page.isContinued && partial.size() > 0) {
                throw OggOpusException("unterminated packet before page ${page.sequenceNumber}")
            }
            var cursor = 0
            for (lacingByte in page.segmentTable) {
                val lacing = lacingByte.toInt() and 0xFF
                if (lacing > 0) {
                    partial.write(page.body, cursor, lacing)
                    cursor += lacing
                }
                if (lacing < 255) {
                    packets.add(partial.toByteArray())
                    partial.reset()
                }
            }
        }
        if (packets.size < 2) throw OggOpusException("missing OpusHead / OpusTags headers")

        val head = packets[0]
        if (head.size < 19 || String(head, 0, 8, Charsets.US_ASCII) != "OpusHead") {
            throw OggOpusException("first packet is not OpusHead")
        }
        if ((head[8].toInt() and 0xF0) != 0) {
            throw OggOpusException("unsupported OpusHead version")
        }

        val tags = packets[1]
        if (tags.size < 16 || String(tags, 0, 8, Charsets.US_ASCII) != "OpusTags") {
            throw OggOpusException("second packet is not OpusTags")
        }
        var cursor = 8
        fun readTagsU32(): Int {
            if (tags.size - cursor < 4) throw OggOpusException("truncated OpusTags")
            val v = readU32Le(tags, cursor).toInt()
            cursor += 4
            return v
        }
        fun readTagsString(): String {
            val len = readTagsU32()
            if (len < 0 || tags.size - cursor < len) throw OggOpusException("truncated OpusTags string")
            val s = String(tags, cursor, len, Charsets.UTF_8)
            cursor += len
            return s
        }
        val vendor = readTagsString()
        val commentCount = readTagsU32()
        val comments = ArrayList<String>(commentCount.coerceAtLeast(0))
        for (i in 0 until commentCount) {
            comments.add(readTagsString())
        }

        return OggOpusStream(
            channels = head[9].toInt() and 0xFF,
            preSkip = readU16Le(head, 10),
            inputSampleRate = readU32Le(head, 12).toInt(),
            outputGain = readU16Le(head, 16).toShort(),
            vendor = vendor,
            comments = comments,
            packets = packets.drop(2),
            pages = streamPages,
        )
    }
}

private fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}

private fun writeU32Le(buf: ByteArray, offset: Int, value: UInt) {
    buf[offset] = (value and 0xFFu).toByte()
    buf[offset + 1] = ((value shr 8) and 0xFFu).toByte()
    buf[offset + 2] = ((value shr 16) and 0xFFu).toByte()
    buf[offset + 3] = ((value shr 24) and 0xFFu).toByte()
}

private fun writeU64Le(buf: ByteArray, offset: Int, value: ULong) {
    for (i in 0 until 8) {
        buf[offset + i] = ((value shr (i * 8)) and 0xFFuL).toByte()
    }
}

private fun readU16Le(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

private fun readU32Le(buf: ByteArray, offset: Int): UInt =
    ((buf[offset].toInt() and 0xFF).toUInt()) or
        ((buf[offset + 1].toInt() and 0xFF).toUInt() shl 8) or
        ((buf[offset + 2].toInt() and 0xFF).toUInt() shl 16) or
        ((buf[offset + 3].toInt() and 0xFF).toUInt() shl 24)

private fun readU64Le(buf: ByteArray, offset: Int): ULong {
    var result = 0uL
    for (i in 0 until 8) {
        result = result or ((buf[offset + i].toInt() and 0xFF).toULong() shl (i * 8))
    }
    return result
}
