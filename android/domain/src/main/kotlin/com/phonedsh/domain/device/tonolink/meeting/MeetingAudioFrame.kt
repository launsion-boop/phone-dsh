// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// Binary audio frame parser, CRC-16/CCITT-FALSE verification, and `audio` F0A3 demux (spec §5).

package com.phonedsh.domain.device.tonolink.meeting

/**
 * CRC-16/CCITT-FALSE (polynomial `0x1021`, init `0xFFFF`, no reflection, no final XOR).
 * Standard check vector: `compute("123456789".toByteArray(US_ASCII)) == 0x29B1`.
 */
public object Crc16CcittFalse {
    private const val POLY: Int = 0x1021
    private const val INIT: Int = 0xFFFF

    public fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = INIT
        val end = offset + length
        for (i in offset until end) {
            crc = update(crc, data[i].toInt() and 0xFF)
        }
        return crc and 0xFFFF
    }

    /**
     * Computes CRC-16 over a meeting frame (`header[0..14]` with `REPLAY` bit `0x04`
     * masked to 0 in byte 2, followed by `opus_payload[17..end]`, spec §5.1).
     */
    public fun computeMeetingFrame(frameBytes: ByteArray): Int {
        require(frameBytes.size >= MeetingAudioFrame.HEADER_BYTES) {
            "meeting frame too short: ${frameBytes.size}"
        }
        var crc = INIT
        for (i in 0 until MeetingAudioFrame.CRC_OFFSET) {
            val b = if (i == MeetingAudioFrame.FLAGS_OFFSET) {
                (frameBytes[i].toInt() and 0xFF) and MeetingAudioFrame.FLAG_REPLAY.inv()
            } else {
                frameBytes[i].toInt() and 0xFF
            }
            crc = update(crc, b)
        }
        for (i in MeetingAudioFrame.HEADER_BYTES until frameBytes.size) {
            crc = update(crc, frameBytes[i].toInt() and 0xFF)
        }
        return crc and 0xFFFF
    }

    private fun update(current: Int, byteVal: Int): Int {
        var crc = current xor (byteVal shl 8)
        for (bit in 0 until 8) {
            crc = if ((crc and 0x8000) != 0) {
                ((crc shl 1) xor POLY) and 0xFFFF
            } else {
                (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }
}

/**
 * One binary meeting recording frame (`magic = 0xA5 0x52`, 17-byte LE header + 0..220 B Opus, spec §5).
 */
public class MeetingAudioFrame(
    public val flags: Int,
    public val recId: UInt,
    public val seq: UInt,
    public val tsMs: UInt,
    public val crc16: Int,
    public val opusPayload: ByteArray,
) {
    public val isFirst: Boolean get() = (flags and FLAG_FIRST) != 0
    public val isLast: Boolean get() = (flags and FLAG_LAST) != 0
    public val isReplay: Boolean get() = (flags and FLAG_REPLAY) != 0
    public val isMark: Boolean get() = (flags and FLAG_MARK) != 0
    public val isSpeech: Boolean get() = (flags and FLAG_SPEECH) != 0

    /** Encodes this frame into wire bytes, computing the masked CRC-16 automatically. */
    public fun encode(): ByteArray {
        require(opusPayload.size <= MAX_OPUS_BYTES) {
            "opus payload exceeds $MAX_OPUS_BYTES bytes: ${opusPayload.size}"
        }
        val out = ByteArray(HEADER_BYTES + opusPayload.size)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[FLAGS_OFFSET] = (flags and 0xFF).toByte()
        writeU32Le(out, 3, recId)
        writeU32Le(out, 7, seq)
        writeU32Le(out, 11, tsMs)
        opusPayload.copyInto(out, destinationOffset = HEADER_BYTES)
        val crc = Crc16CcittFalse.computeMeetingFrame(out)
        out[CRC_OFFSET] = (crc and 0xFF).toByte()
        out[CRC_OFFSET + 1] = ((crc ushr 8) and 0xFF).toByte()
        return out
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is MeetingAudioFrame &&
                flags == other.flags &&
                recId == other.recId &&
                seq == other.seq &&
                tsMs == other.tsMs &&
                crc16 == other.crc16 &&
                opusPayload.contentEquals(other.opusPayload))

    override fun hashCode(): Int {
        var result = flags
        result = 31 * result + recId.hashCode()
        result = 31 * result + seq.hashCode()
        result = 31 * result + tsMs.hashCode()
        result = 31 * result + crc16
        result = 31 * result + opusPayload.contentHashCode()
        return result
    }

    override fun toString(): String =
        "MeetingAudioFrame(recId=$recId, seq=$seq, tsMs=$tsMs, flags=0x${flags.toString(16)}, opus=${opusPayload.size}B)"

    public companion object {
        public const val MAGIC_0: Byte = 0xA5.toByte()
        public const val MAGIC_1: Byte = 0x52.toByte()
        public const val CALL_MAGIC_0: Byte = 0xCA.toByte()
        public const val CALL_MAGIC_1: Byte = 0x11.toByte()

        public const val FLAGS_OFFSET: Int = 2
        public const val CRC_OFFSET: Int = 15
        public const val HEADER_BYTES: Int = 17
        public const val CALL_MIN_BYTES: Int = 9
        public const val MAX_OPUS_BYTES: Int = 220
        public const val FRAME_MS: Int = 60

        public const val FLAG_FIRST: Int = 0x01
        public const val FLAG_LAST: Int = 0x02
        public const val FLAG_REPLAY: Int = 0x04
        public const val FLAG_MARK: Int = 0x08
        public const val FLAG_SPEECH: Int = 0x10

        /**
         * Parses and CRC-validates one meeting frame. Returns `null` when magic,
         * length, payload bound, or CRC-16 fails (spec §5.1).
         */
        public fun parse(data: ByteArray): MeetingAudioFrame? {
            if (data.size < HEADER_BYTES) return null
            if (data[0] != MAGIC_0 || data[1] != MAGIC_1) return null
            val payloadLen = data.size - HEADER_BYTES
            if (payloadLen > MAX_OPUS_BYTES) return null

            val flags = data[FLAGS_OFFSET].toInt() and 0xFF
            val recId = readU32Le(data, 3)
            val seq = readU32Le(data, 7)
            val tsMs = readU32Le(data, 11)
            val storedCrc = (data[CRC_OFFSET].toInt() and 0xFF) or
                ((data[CRC_OFFSET + 1].toInt() and 0xFF) shl 8)
            val computedCrc = Crc16CcittFalse.computeMeetingFrame(data)
            if (storedCrc != computedCrc) return null

            return MeetingAudioFrame(
                flags = flags,
                recId = recId,
                seq = seq,
                tsMs = tsMs,
                crc16 = storedCrc,
                opusPayload = data.copyOfRange(HEADER_BYTES, data.size),
            )
        }

        /** Helper that builds a frame with its computed CRC already populated. */
        public fun build(
            flags: Int,
            recId: UInt,
            seq: UInt,
            tsMs: UInt,
            opusPayload: ByteArray,
        ): MeetingAudioFrame {
            val draft = MeetingAudioFrame(flags, recId, seq, tsMs, 0, opusPayload.copyOf())
            val wire = draft.encode()
            val crc = (wire[CRC_OFFSET].toInt() and 0xFF) or ((wire[CRC_OFFSET + 1].toInt() and 0xFF) shl 8)
            return MeetingAudioFrame(flags, recId, seq, tsMs, crc, opusPayload.copyOf())
        }

        private fun readU32Le(buf: ByteArray, offset: Int): UInt =
            ((buf[offset].toInt() and 0xFF).toUInt()) or
                ((buf[offset + 1].toInt() and 0xFF).toUInt() shl 8) or
                ((buf[offset + 2].toInt() and 0xFF).toUInt() shl 16) or
                ((buf[offset + 3].toInt() and 0xFF).toUInt() shl 24)

        private fun writeU32Le(buf: ByteArray, offset: Int, value: UInt) {
            buf[offset] = (value and 0xFFu).toByte()
            buf[offset + 1] = ((value shr 8) and 0xFFu).toByte()
            buf[offset + 2] = ((value shr 16) and 0xFFu).toByte()
            buf[offset + 3] = ((value shr 24) and 0xFFu).toByte()
        }
    }
}

/** Demultiplexed result from the shared `audio` (`7A1C9E52-...`) characteristic (spec §5.2). */
public sealed interface AudioNotifyPacket {
    /** Valid CRC-checked `0xA5 0x52` meeting recording frame. */
    public data class Meeting(public val frame: MeetingAudioFrame) : AudioNotifyPacket

    /** Had `0xA5 0x52` meeting magic and length >= 17, but failed CRC or payload bounds. */
    public data class InvalidMeeting(public val raw: ByteArray) : AudioNotifyPacket

    /** Call audio / signalling packet (`len >= 9 && 0xCA 0x11`). */
    public data class Call(public val raw: ByteArray) : AudioNotifyPacket

    /** Legacy short-voice `listen` frame (4-byte header). */
    public data class Listen(public val raw: ByteArray) : AudioNotifyPacket
}

/**
 * Demultiplexer for BLE `audio` (`7A1C9E52-...`) notifications per spec §5.2:
 * 1. `len >= 17 && data[0] == 0xA5 && data[1] == 0x52` -> Meeting frame
 * 2. `len >= 9 && data[0] == 0xCA && data[1] == 0x11` -> Call frame
 * 3. Anything else -> Legacy `listen` frame
 */
public object AudioNotifyDemux {
    public fun demux(data: ByteArray): AudioNotifyPacket {
        if (data.size >= MeetingAudioFrame.HEADER_BYTES &&
            data[0] == MeetingAudioFrame.MAGIC_0 &&
            data[1] == MeetingAudioFrame.MAGIC_1
        ) {
            val frame = MeetingAudioFrame.parse(data)
            return if (frame != null) AudioNotifyPacket.Meeting(frame) else AudioNotifyPacket.InvalidMeeting(data)
        }
        if (data.size >= MeetingAudioFrame.CALL_MIN_BYTES &&
            data[0] == MeetingAudioFrame.CALL_MAGIC_0 &&
            data[1] == MeetingAudioFrame.CALL_MAGIC_1
        ) {
            return AudioNotifyPacket.Call(data)
        }
        return AudioNotifyPacket.Listen(data)
    }
}
