// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// Control command builders (`cmd`) and status/event/heartbeat parsers (`status`)
// for Link <-> dshbot meeting recording (spec §4).

package com.phonedsh.domain.device.tonolink.meeting

/** Recording state reported by Link in `st rec=` and `ev rec_info state=`. */
public enum class LinkRecordingState(public val wire: Int) {
    IDLE(0),
    RECORDING(1),
    PAUSED(2),
    ;

    public companion object {
        public fun fromWire(value: Int): LinkRecordingState? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * UTF-8 text commands written to `cmd` (`2D0EA61C-...`, spec §4.1).
 *
 * Format: `<seq> <verb> [<args>]`, with `seq` in `0..65535`.
 */
public object MeetingCommand {
    public const val MAX_SEQ: Int = 0xFFFF
    public const val MIN_PULL_COUNT: Int = 1
    public const val MAX_PULL_COUNT: Int = 64

    public fun recStart(seq: Int, recId: UInt? = null): ByteArray {
        requireSeq(seq)
        val line = if (recId == null) "$seq rec_start" else "$seq rec_start $recId"
        return line.toByteArray(Charsets.UTF_8)
    }

    public fun recPause(seq: Int, recId: UInt = 0u): ByteArray {
        requireSeq(seq)
        return "$seq rec_pause $recId".toByteArray(Charsets.UTF_8)
    }

    public fun recResume(seq: Int, recId: UInt = 0u): ByteArray {
        requireSeq(seq)
        return "$seq rec_resume $recId".toByteArray(Charsets.UTF_8)
    }

    public fun recMark(seq: Int, recId: UInt = 0u): ByteArray {
        requireSeq(seq)
        return "$seq rec_mark $recId".toByteArray(Charsets.UTF_8)
    }

    public fun recStop(seq: Int, recId: UInt = 0u): ByteArray {
        requireSeq(seq)
        return "$seq rec_stop $recId".toByteArray(Charsets.UTF_8)
    }

    public fun recAck(seq: Int, recId: UInt, ackSeq: UInt): ByteArray {
        requireSeq(seq)
        return "$seq rec_ack $recId $ackSeq".toByteArray(Charsets.UTF_8)
    }

    public fun recPull(seq: Int, recId: UInt, fromSeq: UInt, count: Int): ByteArray {
        requireSeq(seq)
        require(count in MIN_PULL_COUNT..MAX_PULL_COUNT) {
            "rec_pull count must be $MIN_PULL_COUNT..$MAX_PULL_COUNT, got $count"
        }
        return "$seq rec_pull $recId $fromSeq $count".toByteArray(Charsets.UTF_8)
    }

    public fun recInfo(seq: Int): ByteArray {
        requireSeq(seq)
        return "$seq rec_info".toByteArray(Charsets.UTF_8)
    }

    public fun usbNet(seq: Int, token32HexOrOff: String): ByteArray {
        requireSeq(seq)
        require(token32HexOrOff == "off" || MeetingUsbTcpFrame.isValidUsbToken(token32HexOrOff)) {
            "usb_net expects 32 hex chars or 'off'"
        }
        return "$seq usb_net $token32HexOrOff".toByteArray(Charsets.UTF_8)
    }

    private fun requireSeq(seq: Int) {
        require(seq in 0..MAX_SEQ) { "command seq must be 0..$MAX_SEQ, got $seq" }
    }
}

/** Command acknowledgement parsed from `status` (`ack <seq> ok` / `ack <seq> err <code>`). */
public data class MeetingCommandAck(
    public val seq: Int,
    public val ok: Boolean,
    public val errorCode: ErrorCode? = null,
    public val errorWire: String? = null,
) {
    public enum class ErrorCode(public val wire: String) {
        PARSE("parse"),
        RANGE("range"),
        BUSY("busy"),
        INTERNAL("internal"),
        UNKNOWN("unknown"),
        ;

        public companion object {
            public fun fromWire(wire: String): ErrorCode =
                entries.firstOrNull { it.wire == wire } ?: UNKNOWN
        }
    }

    public companion object {
        public fun parse(line: String): MeetingCommandAck? {
            val tokens = splitTokens(line)
            if (tokens.size < 3 || tokens[0] != "ack") return null
            val seq = parseDecimalInt(tokens[1]) ?: return null
            if (seq !in 0..MeetingCommand.MAX_SEQ) return null
            return when {
                tokens.size == 3 && tokens[2] == "ok" -> MeetingCommandAck(seq = seq, ok = true)
                tokens.size == 4 && tokens[2] == "err" -> MeetingCommandAck(
                    seq = seq,
                    ok = false,
                    errorCode = ErrorCode.fromWire(tokens[3]),
                    errorWire = tokens[3],
                )
                else -> null
            }
        }
    }
}

/** Async meeting events parsed from `status` (`ev rec_*`, spec §4.2). */
public sealed interface MeetingStatusEvent {
    public val recId: UInt

    public enum class PauseReason(public val wire: String) {
        USER("user"),
        CALL("call"),
        ;

        public companion object {
            public fun fromWire(wire: String?): PauseReason? = entries.firstOrNull { it.wire == wire }
        }
    }

    public enum class EndReason(public val wire: String) {
        STOP("stop"),
        ERROR("error"),
        ;

        public companion object {
            public fun fromWire(wire: String?): EndReason? = entries.firstOrNull { it.wire == wire }
        }
    }

    public data class RecStart(
        override val recId: UInt,
        public val rate: Int,
        public val channels: Int,
        public val frameMs: Int,
        public val codec: String,
    ) : MeetingStatusEvent

    public data class RecPause(
        override val recId: UInt,
        public val frames: UInt,
        public val durationMs: ULong,
        public val reason: PauseReason,
    ) : MeetingStatusEvent

    public data class RecResume(
        override val recId: UInt,
        public val frames: UInt,
        public val durationMs: ULong,
    ) : MeetingStatusEvent

    public data class RecMark(
        override val recId: UInt,
        public val seq: UInt,
        public val tsMs: ULong,
    ) : MeetingStatusEvent

    public data class RecEnd(
        override val recId: UInt,
        public val frames: UInt,
        public val durationMs: ULong,
        public val reason: EndReason,
    ) : MeetingStatusEvent

    public data class RecPullDone(
        override val recId: UInt,
        public val from: UInt,
        public val sent: UInt,
        public val oldest: UInt?,
        public val newest: UInt?,
    ) : MeetingStatusEvent

    public data class RecInfo(
        override val recId: UInt,
        public val state: LinkRecordingState,
        public val oldest: UInt?,
        public val newest: UInt?,
        public val acked: UInt?,
        public val durationMs: ULong,
    ) : MeetingStatusEvent

    public companion object {
        public fun parse(line: String): MeetingStatusEvent? {
            val tokens = splitTokens(line)
            if (tokens.size < 2 || tokens[0] != "ev") return null
            val members = parseKeyValues(tokens.drop(2)) ?: return null
            val id = parseDecimalUInt(members["id"]) ?: return null
            return when (tokens[1]) {
                "rec_start" -> {
                    val rate = parseDecimalInt(members["rate"]) ?: return null
                    val ch = parseDecimalInt(members["ch"]) ?: return null
                    val frameMs = parseDecimalInt(members["frame_ms"]) ?: return null
                    val codec = members["codec"]?.takeIf { it.isNotEmpty() } ?: return null
                    RecStart(recId = id, rate = rate, channels = ch, frameMs = frameMs, codec = codec)
                }

                "rec_pause" -> {
                    val frames = parseDecimalUInt(members["frames"]) ?: return null
                    val durationMs = parseDecimalULong(members["duration_ms"]) ?: return null
                    val reason = PauseReason.fromWire(members["reason"]) ?: return null
                    RecPause(recId = id, frames = frames, durationMs = durationMs, reason = reason)
                }

                "rec_resume" -> {
                    val frames = parseDecimalUInt(members["frames"]) ?: return null
                    val durationMs = parseDecimalULong(members["duration_ms"]) ?: return null
                    RecResume(recId = id, frames = frames, durationMs = durationMs)
                }

                "rec_mark" -> {
                    val seq = parseDecimalUInt(members["seq"]) ?: return null
                    val tsMs = parseDecimalULong(members["ts_ms"]) ?: return null
                    RecMark(recId = id, seq = seq, tsMs = tsMs)
                }

                "rec_end" -> {
                    val frames = parseDecimalUInt(members["frames"]) ?: return null
                    val durationMs = parseDecimalULong(members["duration_ms"]) ?: return null
                    val reason = EndReason.fromWire(members["reason"]) ?: return null
                    RecEnd(recId = id, frames = frames, durationMs = durationMs, reason = reason)
                }

                "rec_pull_done" -> {
                    val from = parseDecimalUInt(members["from"]) ?: return null
                    val sent = parseDecimalUInt(members["sent"]) ?: return null
                    val oldestRaw = members["oldest"] ?: return null
                    val newestRaw = members["newest"] ?: return null
                    val oldest = parseOptionalDashUInt(oldestRaw) ?: return null
                    val newest = parseOptionalDashUInt(newestRaw) ?: return null
                    RecPullDone(
                        recId = id,
                        from = from,
                        sent = sent,
                        oldest = oldest.value,
                        newest = newest.value,
                    )
                }

                "rec_info" -> {
                    val stateInt = parseDecimalInt(members["state"]) ?: return null
                    val state = LinkRecordingState.fromWire(stateInt) ?: return null
                    val oldestRaw = members["oldest"] ?: return null
                    val newestRaw = members["newest"] ?: return null
                    val ackedRaw = members["acked"] ?: return null
                    val oldest = parseOptionalDashUInt(oldestRaw) ?: return null
                    val newest = parseOptionalDashUInt(newestRaw) ?: return null
                    val acked = parseOptionalDashUInt(ackedRaw) ?: return null
                    val durationMs = parseDecimalULong(members["duration_ms"]) ?: return null
                    RecInfo(
                        recId = id,
                        state = state,
                        oldest = oldest.value,
                        newest = newest.value,
                        acked = acked.value,
                        durationMs = durationMs,
                    )
                }

                else -> null
            }
        }
    }
}

/** 1 Hz heartbeat meeting fields parsed from `st ... rec= rec_id= rec_buf=` (spec §4.3). */
public data class MeetingHeartbeat(
    public val recState: LinkRecordingState,
    public val recId: UInt,
    public val recBuf: UInt,
    public val firmwareVersion: String? = null,
    public val batteryPercent: Int? = null,
) {
    public companion object {
        public fun parse(line: String): MeetingHeartbeat? {
            val tokens = splitTokens(line)
            if (tokens.size < 2 || tokens[0] != "st") return null
            val members = parseKeyValues(tokens.drop(1)) ?: return null
            val recInt = parseDecimalInt(members["rec"]) ?: return null
            val recState = LinkRecordingState.fromWire(recInt) ?: return null
            val recId = parseDecimalUInt(members["rec_id"]) ?: return null
            val recBuf = parseDecimalUInt(members["rec_buf"]) ?: return null
            val bat = members["bat"]?.toIntOrNull()
            return MeetingHeartbeat(
                recState = recState,
                recId = recId,
                recBuf = recBuf,
                firmwareVersion = members["ver"],
                batteryPercent = bat,
            )
        }
    }
}

/** Unified parser over one `status` notification line. */
public sealed interface MeetingStatusLine {
    public data class Ack(public val ack: MeetingCommandAck) : MeetingStatusLine
    public data class Event(public val event: MeetingStatusEvent) : MeetingStatusLine
    public data class Heartbeat(public val heartbeat: MeetingHeartbeat) : MeetingStatusLine
    public data class Other(public val raw: String) : MeetingStatusLine

    public companion object {
        public fun parse(line: String): MeetingStatusLine {
            val trimmed = line.trim()
            MeetingCommandAck.parse(trimmed)?.let { return Ack(it) }
            MeetingStatusEvent.parse(trimmed)?.let { return Event(it) }
            MeetingHeartbeat.parse(trimmed)?.let { return Heartbeat(it) }
            return Other(trimmed)
        }
    }
}

private data class OptionalUIntBox(val value: UInt?)

private fun splitTokens(line: String): List<String> =
    line.trim().split(' ').filter { it.isNotEmpty() }

private fun parseKeyValues(tokens: List<String>): Map<String, String>? {
    val map = LinkedHashMap<String, String>()
    for (token in tokens) {
        val eq = token.indexOf('=')
        if (eq <= 0) return null
        map.putIfAbsent(token.substring(0, eq), token.substring(eq + 1))
    }
    return map
}

private fun parseDecimalInt(raw: String?): Int? {
    if (raw.isNullOrEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toIntOrNull()
}

private fun parseDecimalUInt(raw: String?): UInt? {
    if (raw.isNullOrEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toUIntOrNull()
}

private fun parseDecimalULong(raw: String?): ULong? {
    if (raw.isNullOrEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toULongOrNull()
}

private fun parseOptionalDashUInt(raw: String): OptionalUIntBox? {
    if (raw == "-") return OptionalUIntBox(null)
    val parsed = parseDecimalUInt(raw) ?: return null
    return OptionalUIntBox(parsed)
}
