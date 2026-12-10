// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// Local meeting storage (`session.json`, `transcript.json`, `summary.md`),
// long-recording silence/size chunking, and structured summary prompt/markdown generation (spec §6.2-§6.3).

package com.phonedsh.domain.device.tonolink.meeting

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

public enum class MeetingSessionState(public val wire: String) {
    RECORDING("recording"),
    PAUSED("paused"),
    PAUSED_BY_CALL("paused_by_call"),
    FINALIZING("finalizing"),
    TRANSCRIBING("transcribing"),
    TRANSCRIBING_FAILED("transcribing_failed"),
    SUMMARIZING("summarizing"),
    SUMMARIZING_FAILED("summarizing_failed"),
    SUMMARIZED("summarized"),
    ;

    public companion object {
        public fun fromWire(wire: String?): MeetingSessionState =
            entries.firstOrNull { it.wire == wire } ?: RECORDING
    }
}

public data class MeetingCodecInfo(
    public val name: String = "opus",
    public val sampleRate: Int = 16_000,
    public val channels: Int = 1,
    public val frameMs: Int = 60,
)

public data class MeetingMark(
    public val seq: Long,
    public val tsMs: Long,
    public val wallTime: String,
    public val note: String = "",
)

public data class MeetingFiles(
    public val audio: String = "audio.opus",
    public val transcript: String = "transcript.json",
    public val summary: String = "summary.md",
)

public data class MeetingSessionRecord(
    public val recId: Long,
    public val deviceId: String,
    public val title: String,
    public val startedAt: String,
    public val endedAt: String? = null,
    public val durationMs: Long = 0L,
    public val totalFrames: Long = 0L,
    public val droppedFrames: Long = 0L,
    public val codec: MeetingCodecInfo = MeetingCodecInfo(),
    public val marks: List<MeetingMark> = emptyList(),
    public val state: MeetingSessionState = MeetingSessionState.RECORDING,
    public val files: MeetingFiles = MeetingFiles(),
    public val errorMessage: String? = null,
    /** Folder basename under `Meetings/` (e.g. `20261207-160000_rec3`); not serialized into JSON. */
    public val folderName: String = "",
)

public data class MeetingTranscriptSegment(
    public val startMs: Long,
    public val endMs: Long,
    public val speaker: String = "Speaker 1",
    public val text: String,
)

public data class MeetingTranscript(
    public val language: String = "zh",
    public val segments: List<MeetingTranscriptSegment> = emptyList(),
)

/**
 * Pure Kotlin RFC 8259 JSON encoder/decoder for `session.json` and `transcript.json`.
 * Keeps `:domain` 100% independent of `org.json` / Android SDK stubs so JVM unit tests run cleanly.
 */
public object MeetingJsonCodec {
    public fun encodeSession(record: MeetingSessionRecord): String {
        val sb = StringBuilder(512)
        sb.append("{\n")
        sb.append("  \"rec_id\": ").append(record.recId).append(",\n")
        sb.append("  \"device_id\": ").append(jsonString(record.deviceId)).append(",\n")
        sb.append("  \"title\": ").append(jsonString(record.title)).append(",\n")
        sb.append("  \"started_at\": ").append(jsonString(record.startedAt)).append(",\n")
        sb.append("  \"ended_at\": ").append(record.endedAt?.let(::jsonString) ?: "null").append(",\n")
        sb.append("  \"duration_ms\": ").append(record.durationMs).append(",\n")
        sb.append("  \"total_frames\": ").append(record.totalFrames).append(",\n")
        sb.append("  \"dropped_frames\": ").append(record.droppedFrames).append(",\n")
        sb.append("  \"codec\": { ")
            .append("\"name\": ").append(jsonString(record.codec.name)).append(", ")
            .append("\"sample_rate\": ").append(record.codec.sampleRate).append(", ")
            .append("\"channels\": ").append(record.codec.channels).append(", ")
            .append("\"frame_ms\": ").append(record.codec.frameMs)
            .append(" },\n")
        sb.append("  \"marks\": [")
        if (record.marks.isNotEmpty()) {
            sb.append('\n')
            record.marks.forEachIndexed { idx, mark ->
                sb.append("    { ")
                    .append("\"seq\": ").append(mark.seq).append(", ")
                    .append("\"ts_ms\": ").append(mark.tsMs).append(", ")
                    .append("\"wall_time\": ").append(jsonString(mark.wallTime)).append(", ")
                    .append("\"note\": ").append(jsonString(mark.note))
                    .append(" }")
                if (idx < record.marks.lastIndex) sb.append(',')
                sb.append('\n')
            }
            sb.append("  ")
        }
        sb.append("],\n")
        sb.append("  \"state\": ").append(jsonString(record.state.wire)).append(",\n")
        if (record.errorMessage != null) {
            sb.append("  \"error_message\": ").append(jsonString(record.errorMessage)).append(",\n")
        }
        sb.append("  \"files\": {\n")
        sb.append("    \"audio\": ").append(jsonString(record.files.audio)).append(",\n")
        sb.append("    \"transcript\": ").append(jsonString(record.files.transcript)).append(",\n")
        sb.append("    \"summary\": ").append(jsonString(record.files.summary)).append('\n')
        sb.append("  }\n")
        sb.append("}\n")
        return sb.toString()
    }

    public fun decodeSession(json: String, folderName: String = ""): MeetingSessionRecord {
        val root = parseObject(json)
        val codecObj = root["codec"] as? Map<*, *>
        val filesObj = root["files"] as? Map<*, *>
        val rawMarks = root["marks"] as? List<*> ?: emptyList<Any?>()
        val marks = rawMarks.mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            MeetingMark(
                seq = m["seq"].asLongOrZero(),
                tsMs = m["ts_ms"].asLongOrZero(),
                wallTime = m["wall_time"] as? String ?: "",
                note = m["note"] as? String ?: "",
            )
        }
        return MeetingSessionRecord(
            recId = root["rec_id"].asLongOrZero(),
            deviceId = root["device_id"] as? String ?: "",
            title = root["title"] as? String ?: "",
            startedAt = root["started_at"] as? String ?: "",
            endedAt = root["ended_at"] as? String,
            durationMs = root["duration_ms"].asLongOrZero(),
            totalFrames = root["total_frames"].asLongOrZero(),
            droppedFrames = root["dropped_frames"].asLongOrZero(),
            codec = MeetingCodecInfo(
                name = codecObj?.get("name") as? String ?: "opus",
                sampleRate = codecObj?.get("sample_rate").asIntOr(16_000),
                channels = codecObj?.get("channels").asIntOr(1),
                frameMs = codecObj?.get("frame_ms").asIntOr(60),
            ),
            marks = marks,
            state = MeetingSessionState.fromWire(root["state"] as? String),
            files = MeetingFiles(
                audio = filesObj?.get("audio") as? String ?: "audio.opus",
                transcript = filesObj?.get("transcript") as? String ?: "transcript.json",
                summary = filesObj?.get("summary") as? String ?: "summary.md",
            ),
            errorMessage = root["error_message"] as? String,
            folderName = folderName,
        )
    }

    public fun encodeTranscript(transcript: MeetingTranscript): String {
        val sb = StringBuilder(512)
        sb.append("{\n")
        sb.append("  \"language\": ").append(jsonString(transcript.language)).append(",\n")
        sb.append("  \"segments\": [")
        if (transcript.segments.isNotEmpty()) {
            sb.append('\n')
            transcript.segments.forEachIndexed { idx, seg ->
                sb.append("    { ")
                    .append("\"start_ms\": ").append(seg.startMs).append(", ")
                    .append("\"end_ms\": ").append(seg.endMs).append(", ")
                    .append("\"speaker\": ").append(jsonString(seg.speaker)).append(", ")
                    .append("\"text\": ").append(jsonString(seg.text))
                    .append(" }")
                if (idx < transcript.segments.lastIndex) sb.append(',')
                sb.append('\n')
            }
            sb.append("  ")
        }
        sb.append("]\n")
        sb.append("}\n")
        return sb.toString()
    }

    public fun decodeTranscript(json: String): MeetingTranscript {
        val root = parseObject(json)
        val language = root["language"] as? String ?: "zh"
        val rawSegments = root["segments"] as? List<*> ?: emptyList<Any?>()
        val segments = rawSegments.mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            MeetingTranscriptSegment(
                startMs = m["start_ms"].asLongOrZero(),
                endMs = m["end_ms"].asLongOrZero(),
                speaker = m["speaker"] as? String ?: "Speaker 1",
                text = m["text"] as? String ?: "",
            )
        }
        return MeetingTranscript(language = language, segments = segments)
    }

    private fun jsonString(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseObject(text: String): Map<String, Any?> {
        val parser = SimpleJsonParser(text)
        val value = parser.parseValue()
        parser.skipWs()
        if (!parser.eof()) throw IllegalArgumentException("trailing JSON characters")
        return value as? Map<String, Any?> ?: throw IllegalArgumentException("expected JSON object")
    }

    private fun Any?.asLongOrZero(): Long = when (this) {
        is Long -> this
        is Double -> this.toLong()
        is Int -> this.toLong()
        else -> 0L
    }

    private fun Any?.asIntOr(default: Int): Int = when (this) {
        is Long -> this.toInt()
        is Double -> this.toInt()
        is Int -> this
        else -> default
    }

    private class SimpleJsonParser(private val s: String) {
        private var pos = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t')) {
                pos += 1
            }
        }

        fun parseValue(): Any? {
            skipWs()
            if (eof()) throw IllegalArgumentException("unexpected end of JSON")
            return when (s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNum()
                else -> throw IllegalArgumentException("unexpected JSON char '${s[pos]}' at $pos")
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos += 1 // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (!eof() && s[pos] == '}') {
                pos += 1
                return map
            }
            while (true) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (eof() || s[pos] != ':') throw IllegalArgumentException("expected ':' at $pos")
                pos += 1
                map[key] = parseValue()
                skipWs()
                if (eof()) throw IllegalArgumentException("unterminated object")
                when (s[pos]) {
                    ',' -> pos += 1
                    '}' -> {
                        pos += 1
                        return map
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArr(): List<Any?> {
            pos += 1 // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (!eof() && s[pos] == ']') {
                pos += 1
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (eof()) throw IllegalArgumentException("unterminated array")
                when (s[pos]) {
                    ',' -> pos += 1
                    ']' -> {
                        pos += 1
                        return list
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseStr(): String {
            if (eof() || s[pos] != '"') throw IllegalArgumentException("expected '\"' at $pos")
            pos += 1
            val sb = StringBuilder()
            while (!eof()) {
                val ch = s[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (eof()) throw IllegalArgumentException("unterminated escape")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("truncated \\u escape")
                                val code = s.substring(pos, pos + 4).toInt(16)
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("invalid escape \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun parseNum(): Number {
            val start = pos
            if (s[pos] == '-') pos += 1
            while (!eof() && s[pos] in '0'..'9') pos += 1
            var isFloat = false
            if (!eof() && s[pos] == '.') {
                isFloat = true
                pos += 1
                while (!eof() && s[pos] in '0'..'9') pos += 1
            }
            if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos += 1
                if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos += 1
                while (!eof() && s[pos] in '0'..'9') pos += 1
            }
            val token = s.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun expectLiteral(lit: String, value: Any?): Any? {
            if (!s.startsWith(lit, pos)) throw IllegalArgumentException("expected $lit at $pos")
            pos += lit.length
            return value
        }
    }
}

/**
 * Local meeting folder store adhering to spec §6.2:
 * `<baseDir>/Meetings/<YYYYMMDD-HHMMSS>_rec<rec_id>/{audio.opus, session.json, transcript.json, summary.md}`.
 */
public class MeetingRepository(
    baseDir: File,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    public val meetingsDir: File = File(baseDir, "Meetings")

    public fun createMeetingFolder(
        recId: Long,
        deviceId: String,
        startedAtInstant: Instant = Instant.now(),
    ): MeetingSessionRecord {
        meetingsDir.mkdirs()
        val zoned = startedAtInstant.atZone(zoneId)
        val folderStamp = FOLDER_TIME_FMT.format(zoned)
        val baseName = "${folderStamp}_rec$recId"
        var folderName = baseName
        var suffix = 1
        while (File(meetingsDir, folderName).exists()) {
            folderName = "${baseName}_$suffix"
            suffix += 1
        }
        val dir = File(meetingsDir, folderName)
        dir.mkdirs()
        val record = MeetingSessionRecord(
            recId = recId,
            deviceId = deviceId,
            title = "${TITLE_TIME_FMT.format(zoned)} 会议录音",
            startedAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned),
            state = MeetingSessionState.RECORDING,
            folderName = folderName,
        )
        saveSession(record)
        return record
    }

    public fun meetingDir(folderName: String): File = File(meetingsDir, folderName)

    public fun audioFile(folderName: String): File = File(meetingDir(folderName), "audio.opus")

    public fun sessionFile(folderName: String): File = File(meetingDir(folderName), "session.json")

    public fun transcriptFile(folderName: String): File = File(meetingDir(folderName), "transcript.json")

    public fun summaryFile(folderName: String): File = File(meetingDir(folderName), "summary.md")

    public fun saveSession(record: MeetingSessionRecord) {
        require(record.folderName.isNotEmpty()) { "folderName must not be empty" }
        writeTextAtomically(sessionFile(record.folderName), MeetingJsonCodec.encodeSession(record))
    }

    public fun loadSession(folderName: String): MeetingSessionRecord? {
        val file = sessionFile(folderName)
        if (!file.isFile) return null
        return runCatching { MeetingJsonCodec.decodeSession(file.readText(Charsets.UTF_8), folderName) }.getOrNull()
    }

    public fun listSessions(): List<MeetingSessionRecord> {
        val children = meetingsDir.listFiles() ?: return emptyList()
        return children
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .mapNotNull { loadSession(it.name) }
    }

    public fun saveTranscript(folderName: String, transcript: MeetingTranscript) {
        writeTextAtomically(transcriptFile(folderName), MeetingJsonCodec.encodeTranscript(transcript))
    }

    public fun loadTranscript(folderName: String): MeetingTranscript? {
        val file = transcriptFile(folderName)
        if (!file.isFile) return null
        return runCatching { MeetingJsonCodec.decodeTranscript(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    public fun saveSummary(folderName: String, markdown: String) {
        writeTextAtomically(summaryFile(folderName), markdown)
    }

    public fun loadSummary(folderName: String): String? {
        val file = summaryFile(folderName)
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    public fun deleteMeeting(folderName: String): Boolean =
        meetingDir(folderName).deleteRecursively()

    private fun writeTextAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private companion object {
        val FOLDER_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
        val TITLE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
    }
}

/** One uploadable Ogg Opus slice with its start offset in the full meeting timeline. */
public class MeetingAudioSlice(
    public val index: Int,
    public val bytes: ByteArray,
    public val startOffsetMs: Long,
    public val durationMs: Long,
)

/**
 * Splits long/large `.opus` recordings into valid self-contained Ogg Opus chunks when
 * file size exceeds [maxChunkBytes] (default 25 MB) or duration exceeds [maxChunkDurationMs]
 * (default 30 min), preferring silence boundaries (`speechFlags == false` or compact/silence frames, §6.3).
 */
public object MeetingAudioChunker {
    public const val DEFAULT_MAX_CHUNK_BYTES: Long = 25L * 1024L * 1024L
    public const val DEFAULT_MAX_CHUNK_DURATION_MS: Long = 30L * 60L * 1000L
    private const val SILENCE_LOOKBACK_FRAMES: Int = 500 // ~30s search window before hard boundary

    public fun chunkIfNeeded(
        opusFileBytes: ByteArray,
        speechFlags: List<Boolean> = emptyList(),
        maxChunkBytes: Long = DEFAULT_MAX_CHUNK_BYTES,
        maxChunkDurationMs: Long = DEFAULT_MAX_CHUNK_DURATION_MS,
    ): List<MeetingAudioSlice> {
        val stream = OggOpusDemuxer.parse(opusFileBytes)
        val totalDurationMs = stream.durationMs
        if (opusFileBytes.size.toLong() <= maxChunkBytes && totalDurationMs <= maxChunkDurationMs) {
            return listOf(
                MeetingAudioSlice(
                    index = 0,
                    bytes = opusFileBytes,
                    startOffsetMs = 0L,
                    durationMs = totalDurationMs,
                ),
            )
        }

        val packets = stream.packets
        if (packets.isEmpty()) {
            return listOf(MeetingAudioSlice(0, opusFileBytes, 0L, 0L))
        }

        // Compute per-packet duration in ms (48 kHz samples / 48) and estimated overhead.
        val packetDurationsMs = LongArray(packets.size) { i ->
            ((OpusPacketUtil.sampleCount48k(packets[i]) ?: 2880) / 48).toLong()
        }
        val slices = ArrayList<MeetingAudioSlice>()
        var startIdx = 0
        var offsetMs = 0L
        val softByteCap = (maxChunkBytes * 9L / 10L).coerceAtLeast(4096L)

        while (startIdx < packets.size) {
            var accDuration = 0L
            var accBytes = 256L // OpusHead + OpusTags + Ogg page header margin
            var hardEnd = startIdx
            while (hardEnd < packets.size) {
                val nextDur = accDuration + packetDurationsMs[hardEnd]
                val nextBytes = accBytes + packets[hardEnd].size + 8L
                if (hardEnd > startIdx && (nextDur > maxChunkDurationMs || nextBytes > softByteCap)) {
                    break
                }
                accDuration = nextDur
                accBytes = nextBytes
                hardEnd += 1
            }

            val splitIdx = if (hardEnd >= packets.size) {
                packets.size
            } else {
                findSilenceCut(
                    packets = packets,
                    speechFlags = speechFlags,
                    startIdx = startIdx,
                    hardEnd = hardEnd,
                )
            }

            val chunkPackets = packets.subList(startIdx, splitIdx)
            val chunkDur = (startIdx until splitIdx).sumOf { packetDurationsMs[it] }
            val muxed = OggOpusMuxer.mux(
                packets = chunkPackets,
                options = IncrementalOggOpusWriter.Options(
                    serialNumber = (0x50445300u + slices.size.toUInt()),
                    preSkip = stream.preSkip,
                    inputSampleRate = stream.inputSampleRate,
                    channels = stream.channels,
                    vendor = stream.vendor,
                ),
            )
            slices.add(
                MeetingAudioSlice(
                    index = slices.size,
                    bytes = muxed,
                    startOffsetMs = offsetMs,
                    durationMs = chunkDur,
                ),
            )
            offsetMs += chunkDur
            startIdx = splitIdx
        }
        return slices
    }

    private fun findSilenceCut(
        packets: List<ByteArray>,
        speechFlags: List<Boolean>,
        startIdx: Int,
        hardEnd: Int,
    ): Int {
        val searchFrom = maxOf(startIdx + 1, hardEnd - SILENCE_LOOKBACK_FRAMES)
        // Prefer a run of >= 5 consecutive non-speech / silence frames (~300 ms).
        var silentRun = 0
        for (i in hardEnd - 1 downTo searchFrom) {
            val silent = isSilentFrame(i, packets[i], speechFlags)
            if (silent) {
                silentRun += 1
                if (silentRun >= 5) {
                    return i + silentRun / 2
                }
            } else {
                silentRun = 0
            }
        }
        // Fallback: any single silent frame in window.
        for (i in hardEnd - 1 downTo searchFrom) {
            if (isSilentFrame(i, packets[i], speechFlags)) return i + 1
        }
        return hardEnd
    }

    private fun isSilentFrame(index: Int, packet: ByteArray, speechFlags: List<Boolean>): Boolean {
        if (index in speechFlags.indices && !speechFlags[index]) return true
        return packet.size <= 3
    }
}

public data class MeetingSummaryPrompt(
    public val systemPrompt: String,
    public val userPrompt: String,
)

/**
 * Timestamp formatter/parser, structured meeting summary prompt builder, and deterministic
 * offline fallback Markdown generator implementing spec §6.3's 5 required sections.
 */
public object MeetingSummaryBuilder {
    public val REQUIRED_SECTION_HEADINGS: List<String> = listOf(
        "## 1. 会议概览",
        "## 2. 关键结论与决策",
        "## 3. 待办事项（Action Items）",
        "## 4. 重点讨论拆解",
        "## 5. 未决问题与后续风险",
    )

    private val TIMESTAMP_REGEX = Regex("""\[(\d{1,2}):(\d{2})(?::(\d{2}))?]""")

    /** Formats milliseconds as `[MM:SS]` (or `[HH:MM:SS]` for recordings >= 1 hour). */
    public fun formatTimestamp(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "[%02d:%02d:%02d]", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "[%02d:%02d]", minutes, seconds)
        }
    }

    /** Formats duration compactly as `MM:SS` or `HH:MM:SS` without brackets. */
    public fun formatClock(ms: Long): String = formatTimestamp(ms).removePrefix("[").removeSuffix("]")

    /** Extracts every `[MM:SS]` / `[HH:MM:SS]` token in [text] along with its millisecond offset. */
    public fun extractTimestampsMs(text: String): List<Pair<String, Long>> =
        TIMESTAMP_REGEX.findAll(text).mapNotNull { match ->
            val a = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val b = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            val cStr = match.groupValues[3]
            val ms = if (cStr.isEmpty()) {
                (a * 60L + b) * 1000L
            } else {
                val c = cStr.toLongOrNull() ?: return@mapNotNull null
                (a * 3600L + b * 60L + c) * 1000L
            }
            match.value to ms
        }.toList()

    /**
     * Builds the system & user prompts combining `session.json`, `transcript.json` with
     * `[MM:SS]` timestamps, and `marks[]` annotated as `用户重点标记时刻` (spec §6.3).
     */
    public fun buildPrompt(
        session: MeetingSessionRecord,
        transcript: MeetingTranscript,
    ): MeetingSummaryPrompt {
        val systemPrompt = buildString {
            appendLine("你是一位资深项目经理兼高管会议秘书，擅长从口语化、含多说话人标签的语音转写记录中提炼核心价值、决策理由链与可执行待办。请严格依据提供的会议转写原文（含 [MM:SS] 时间戳与说话人标签）及「用户重点标记时刻」，输出逻辑严密、排版清晰的结构化 Markdown 会议纪要。")
            appendLine()
            appendLine("【写作原则与防幻觉约束】")
            appendLine("- 语义纠偏与去噪：自动过滤无意义口头禅、语气词与口吃重复，结合上下文修正同音识别错别字；保留所有关键术语、人名、数字与日期。")
            appendLine("- 严禁凭空捏造：所有结论、人名、时间节点与承诺必须严格源自转写原文；若未提及，统一写「待明确」或「未提及」。")
            appendLine("- 说话人归因：结合说话人标签（如 Speaker 1 / Speaker 2 或已命名的真实姓名）准确归类各方观点与分歧。")
            appendLine()
            appendLine("必须严格包含以下 5 个二级标题，名称与顺序不可更改：")
            REQUIRED_SECTION_HEADINGS.forEach { appendLine("- $it") }
            appendLine()
            appendLine("各章节细则：")
            appendLine("1. 「会议概览」包含会议时间、时长、参会说话人、核心主题与一句话结论摘要。")
            appendLine("2. 「关键结论与决策」每条写明「结论 + 背景/理由」，并附带 `[MM:SS]` 时间戳便于回听。")
            appendLine("3. 「待办事项（Action Items）」严格使用 Markdown 表格输出：`| 序号 | 待办任务 | 责任人 | 截止时间 | 交付物/备注 |`，缺失项填「待明确」，禁止编造。")
            appendLine("4. 「重点讨论拆解」按议题分段列出讨论要点、各方说话人观点（附 `[MM:SS]`）与分歧点，并对「用户重点标记时刻」（marks）附近内容加粗高亮展开。")
            appendLine("5. 「未决问题与后续风险」列出开放问题、风险与下一步跟进节点。")
        }.trim()

        val userPrompt = buildString {
            appendLine("# 会议元信息")
            appendLine("- 标题：${session.title}")
            appendLine("- 开始时间：${session.startedAt}")
            appendLine("- 有效时长：${formatClock(session.durationMs)}")
            appendLine("- 设备：${session.deviceId}")
            appendLine("- 丢帧数：${session.droppedFrames}")
            appendLine()
            appendLine("# 用户重点标记时刻（marks）")
            if (session.marks.isEmpty()) {
                appendLine("- 无手动打点")
            } else {
                session.marks.forEachIndexed { index, mark ->
                    val ts = formatTimestamp(mark.tsMs)
                    val noteSuffix = if (mark.note.isNotBlank()) " — ${mark.note}" else ""
                    appendLine("${index + 1}. $ts 用户重点标记时刻 (seq=${mark.seq}, wall=${mark.wallTime})$noteSuffix")
                }
            }
            appendLine()
            appendLine("# 带时间戳转写全文（transcript.json）")
            if (transcript.segments.isEmpty()) {
                appendLine("（暂无转写内容）")
            } else {
                for (seg in transcript.segments) {
                    appendLine("${formatTimestamp(seg.startMs)} ${seg.speaker}: ${seg.text}")
                }
            }
        }.trim()

        return MeetingSummaryPrompt(systemPrompt = systemPrompt, userPrompt = userPrompt)
    }

    /**
     * Generates a complete, valid 5-section structured Markdown summary deterministically
     * from `session` + `transcript` (used offline or when LLM output is unavailable).
     */
    public fun buildStructuredMarkdown(
        session: MeetingSessionRecord,
        transcript: MeetingTranscript,
    ): String = buildString {
        appendLine("# ${session.title}")
        appendLine()

        // 1. 会议概览
        appendLine(REQUIRED_SECTION_HEADINGS[0])
        appendLine("- **时间**：${session.startedAt}")
        appendLine("- **时长**：${formatClock(session.durationMs)}（共 ${session.totalFrames} 帧，丢帧 ${session.droppedFrames}）")
        appendLine("- **语言**：${transcript.language}")
        val oneLiner = transcript.segments.firstOrNull()?.text?.take(80)
            ?: "已完成本地录音归档，暂无可用语音转写文本。"
        appendLine("- **一句话摘要**：$oneLiner")
        appendLine()

        // 2. 关键结论与决策
        appendLine(REQUIRED_SECTION_HEADINGS[1])
        val keySegments = selectHighlightSegments(session, transcript)
        if (keySegments.isEmpty()) {
            appendLine("- 暂无可提取的关键结论，待补充。")
        } else {
            for ((seg, isMarked) in keySegments) {
                val badge = if (isMarked) " ★用户重点标记" else ""
                appendLine("- ${formatTimestamp(seg.startMs)} **${seg.speaker}**$badge：${seg.text}")
            }
        }
        appendLine()

        // 3. 待办事项（Action Items）
        appendLine(REQUIRED_SECTION_HEADINGS[2])
        val actionSegments = transcript.segments.filter { seg ->
            ACTION_KEYWORDS.any { kw -> seg.text.contains(kw, ignoreCase = true) }
        }
        if (actionSegments.isEmpty()) {
            appendLine("- 负责人：待明确 ｜ 事项：复核本次会议录音与转写内容 ｜ 截止时间：待明确")
        } else {
            for (seg in actionSegments.take(8)) {
                appendLine("- ${formatTimestamp(seg.startMs)} 负责人：待明确 ｜ 事项：${seg.text} ｜ 截止时间：待明确")
            }
        }
        appendLine()

        // 4. 重点讨论拆解
        appendLine(REQUIRED_SECTION_HEADINGS[3])
        if (session.marks.isNotEmpty()) {
            appendLine("### 用户重点标记时刻")
            for (mark in session.marks) {
                val ts = formatTimestamp(mark.tsMs)
                val nearby = transcript.segments.filter { seg ->
                    seg.endMs >= mark.tsMs - MARK_WINDOW_MS && seg.startMs <= mark.tsMs + MARK_WINDOW_MS
                }
                val noteText = if (mark.note.isNotBlank()) "（${mark.note}）" else ""
                appendLine("- **$ts 重点标记$noteText**")
                if (nearby.isEmpty()) {
                    appendLine("  - 该标记附近暂无匹配转写片段，可点击 $ts 直接回听原音频。")
                } else {
                    for (seg in nearby) {
                        appendLine("  - ${formatTimestamp(seg.startMs)} ${seg.speaker}：${seg.text}")
                    }
                }
            }
            appendLine()
        }
        if (transcript.segments.isEmpty()) {
            appendLine("- 暂无分段讨论内容。")
        } else {
            for (seg in transcript.segments) {
                val markTag = if (isNearAnyMark(seg, session.marks)) " **[重点标记附近]**" else ""
                appendLine("- ${formatTimestamp(seg.startMs)} ${seg.speaker}$markTag：${seg.text}")
            }
        }
        appendLine()

        // 5. 未决问题与后续风险
        appendLine(REQUIRED_SECTION_HEADINGS[4])
        val openQuestions = transcript.segments.filter { seg ->
            seg.text.contains('?') || seg.text.contains('？') ||
                RISK_KEYWORDS.any { kw -> seg.text.contains(kw, ignoreCase = true) }
        }
        if (session.droppedFrames > 0L) {
            appendLine("- 录音过程中存在 ${session.droppedFrames} 帧因断链缓冲覆盖以静音帧填充，建议回听关键片段确认。")
        }
        if (openQuestions.isEmpty()) {
            appendLine("- 暂无明确记录的未决问题或风险（待明确）。")
        } else {
            for (seg in openQuestions.take(8)) {
                appendLine("- ${formatTimestamp(seg.startMs)} ${seg.speaker}：${seg.text}")
            }
        }
    }.trimEnd() + "\n"

    /** Ensures LLM output is non-blank and contains all 5 required sections; otherwise enriches or falls back. */
    public fun normalizeSummaryMarkdown(
        llmMarkdown: String?,
        session: MeetingSessionRecord,
        transcript: MeetingTranscript,
    ): String {
        val cleaned = llmMarkdown?.trim().orEmpty()
        if (cleaned.isEmpty()) return buildStructuredMarkdown(session, transcript)
        val hasAllSections = REQUIRED_SECTION_HEADINGS.all { heading ->
            cleaned.contains(heading.removePrefix("## "))
        }
        if (hasAllSections) return cleaned + "\n"
        return buildString {
            appendLine(cleaned)
            appendLine()
            appendLine("---")
            appendLine()
            append(buildStructuredMarkdown(session, transcript))
        }
    }

    private fun selectHighlightSegments(
        session: MeetingSessionRecord,
        transcript: MeetingTranscript,
    ): List<Pair<MeetingTranscriptSegment, Boolean>> {
        if (transcript.segments.isEmpty()) return emptyList()
        val marked = transcript.segments.filter { isNearAnyMark(it, session.marks) }.map { it to true }
        if (marked.isNotEmpty()) return marked.take(6)
        return transcript.segments.take(5).map { it to false }
    }

    private fun isNearAnyMark(seg: MeetingTranscriptSegment, marks: List<MeetingMark>): Boolean =
        marks.any { mark -> seg.endMs >= mark.tsMs - MARK_WINDOW_MS && seg.startMs <= mark.tsMs + MARK_WINDOW_MS }

    private const val MARK_WINDOW_MS: Long = 15_000L
    private val ACTION_KEYWORDS = listOf("待办", "负责", "跟进", "确认", "安排", "下周", "明天", "完成", "action", "todo", "follow up")
    private val RISK_KEYWORDS = listOf("风险", "问题", "阻塞", "延期", "不确定", "待定", "risk", "blocker")
}
