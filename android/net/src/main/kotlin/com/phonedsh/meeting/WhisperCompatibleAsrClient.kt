// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.meeting:
// Whisper / OpenAI-compatible multipart HTTP ASR uploader and chunk timeline merger (spec §6.3).

package com.phonedsh.meeting

import com.phonedsh.gateway.GatewayJson
import com.phonedsh.gateway.JsonValue
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import kotlin.math.roundToLong

public data class WhisperAsrConfig(
    public val endpointUrl: String,
    public val apiKey: String = "",
    public val model: String = "whisper-1",
    public val language: String? = null,
    public val expectedSpeakerCount: Int? = null,
)

public class AsrAudioChunk(
    public val bytes: ByteArray,
    public val startOffsetMs: Long,
    public val fileName: String = "audio.opus",
)

public data class AsrTranscriptSegment(
    public val startMs: Long,
    public val endMs: Long,
    public val speaker: String = "Speaker 1",
    public val text: String,
)

public data class AsrTranscriptResult(
    public val language: String,
    public val segments: List<AsrTranscriptSegment>,
)

/**
 * Uploads `.opus` audio chunks to a Whisper / OpenAI-compatible `/v1/audio/transcriptions`
 * endpoint using `multipart/form-data`, parses segment-level timestamps (`verbose_json`),
 * and merges multi-chunk timelines by each chunk's `startOffsetMs` (spec §6.3).
 */
public class WhisperCompatibleAsrClient(
    private val transport: MeetingHttpTransport = HttpUrlConnectionMeetingTransport(),
) {
    public suspend fun transcribeChunks(
        chunks: List<AsrAudioChunk>,
        config: WhisperAsrConfig,
    ): AsrTranscriptResult {
        require(chunks.isNotEmpty()) { "at least one audio chunk is required" }
        require(config.endpointUrl.isNotBlank()) { "ASR endpointUrl must not be blank" }

        var detectedLanguage = config.language?.takeIf { it.isNotBlank() } ?: "zh"
        val mergedSegments = ArrayList<AsrTranscriptSegment>()

        for (chunk in chunks) {
            val partResult = transcribeSingleChunk(chunk, config)
            if (partResult.language.isNotBlank()) {
                detectedLanguage = partResult.language
            }
            for (seg in partResult.segments) {
                val shiftedStart = (seg.startMs + chunk.startOffsetMs).coerceAtLeast(0L)
                val shiftedEnd = (seg.endMs + chunk.startOffsetMs).coerceAtLeast(shiftedStart)
                mergedSegments.add(
                    seg.copy(
                        startMs = shiftedStart,
                        endMs = shiftedEnd,
                    ),
                )
            }
        }

        mergedSegments.sortWith(compareBy<AsrTranscriptSegment> { it.startMs }.thenBy { it.endMs })
        return AsrTranscriptResult(
            language = detectedLanguage,
            segments = mergedSegments,
        )
    }

    private suspend fun transcribeSingleChunk(
        chunk: AsrAudioChunk,
        config: WhisperAsrConfig,
    ): AsrTranscriptResult {
        if (isVolcengineBigModel(config.endpointUrl, config.model)) {
            return transcribeVolcengineChunk(chunk, config)
        }
        val headers = LinkedHashMap<String, String>()
        if (config.apiKey.isNotBlank()) {
            headers["Authorization"] = "Bearer ${config.apiKey.trim()}"
        }
        val parts = ArrayList<MeetingMultipartPart>(5)
        parts.add(
            MeetingMultipartPart.FilePart(
                name = "file",
                fileName = chunk.fileName,
                contentType = "audio/ogg",
                bytes = chunk.bytes,
            ),
        )
        parts.add(MeetingMultipartPart.TextField("model", config.model))
        parts.add(MeetingMultipartPart.TextField("response_format", "verbose_json"))
        parts.add(MeetingMultipartPart.TextField("timestamp_granularities[]", "segment"))
        config.language?.takeIf { it.isNotBlank() }?.let { lang ->
            parts.add(MeetingMultipartPart.TextField("language", lang))
        }

        val response = transport.postMultipart(
            url = config.endpointUrl,
            headers = headers,
            parts = parts,
        )
        if (response.statusCode !in 200..299) {
            val preview = String(response.body, StandardCharsets.UTF_8).take(240)
            throw MeetingHttpException(
                statusCode = response.statusCode,
                message = "ASR upload failed (HTTP ${response.statusCode})",
                bodyPreview = preview,
            )
        }
        return parseResponse(response.body, defaultLanguage = config.language ?: "zh")
    }

    private suspend fun transcribeVolcengineChunk(
        chunk: AsrAudioChunk,
        config: WhisperAsrConfig,
    ): AsrTranscriptResult {
        val rawUrl = config.endpointUrl.trim().trimEnd('/')
        val targetUrl = if (rawUrl.lowercase().contains("/recognize/flash")) {
            rawUrl
        } else {
            "$rawUrl/api/v3/auc/bigmodel/recognize/flash"
        }
        val trimmedModel = config.model.trim()
        val resourceId = if (trimmedModel.lowercase().startsWith("volc.")) trimmedModel else "volc.seedasr.auc"

        val normLang = normalizeLanguage(config.language ?: "zh")
        val boostedBytes = ensureMinimumOpusGain(chunk.bytes)
        val audioObj = JsonValue.obj(
            "data" to JsonValue.Str(Base64.getEncoder().encodeToString(boostedBytes)),
            "format" to JsonValue.Str("ogg"),
            "language" to JsonValue.Str(if (normLang == "zh") "zh-CN" else normLang),
        )

        val reqMembers = ArrayList<JsonValue.Member>(7).apply {
            add(JsonValue.Member("model_name", JsonValue.Str("bigmodel")))
            add(JsonValue.Member("enable_itn", JsonValue.Bool(true)))
            add(JsonValue.Member("enable_punc", JsonValue.Bool(true)))
            add(JsonValue.Member("enable_ddc", JsonValue.Bool(true)))
            add(JsonValue.Member("show_utterances", JsonValue.Bool(true)))
            add(JsonValue.Member("enable_speaker_info", JsonValue.Bool(true)))
            val speakerCount = config.expectedSpeakerCount
            if (speakerCount != null && speakerCount > 0) {
                add(JsonValue.Member("speaker_num", JsonValue.num(speakerCount)))
            }
        }

        val payload = JsonValue.obj(
            "user" to JsonValue.obj("uid" to JsonValue.Str("phone-dsh")),
            "audio" to audioObj,
            "request" to JsonValue.Obj(reqMembers),
        )
        val headers = LinkedHashMap<String, String>()
        if (config.apiKey.isNotBlank()) {
            headers["X-Api-Key"] = config.apiKey.trim()
        }
        headers["X-Api-Resource-Id"] = resourceId
        headers["X-Api-Request-Id"] = UUID.randomUUID().toString().lowercase()
        headers["X-Api-Sequence"] = "-1"

        val response = transport.postJson(
            url = targetUrl,
            headers = headers,
            jsonBody = GatewayJson.canonicalBytes(payload),
        )
        val apiStatus = response.headerIgnoreCase("X-Api-Status-Code")?.trim()
        val apiMessage = response.headerIgnoreCase("X-Api-Message")?.trim()
        if (apiStatus == "20000003") {
            return AsrTranscriptResult(language = normLang, segments = emptyList())
        }
        if (response.statusCode !in 200..299) {
            val preview = String(response.body, StandardCharsets.UTF_8).take(240)
            throw MeetingHttpException(
                statusCode = response.statusCode,
                message = "Volcengine ASR failed (HTTP ${response.statusCode}): ${apiStatus ?: ""} ${apiMessage ?: ""}".trim(),
                bodyPreview = preview,
            )
        }
        if (apiStatus != null && apiStatus != "20000000") {
            throw MeetingHttpException(
                statusCode = response.statusCode,
                message = "Volcengine ASR status $apiStatus: ${apiMessage ?: ""}".trim(),
            )
        }
        return parseVolcengineFlashJson(response.body, defaultLanguage = normLang)
    }

    public companion object {
        public fun isVolcengineBigModel(endpointUrl: String, model: String): Boolean {
            val lowerUrl = endpointUrl.trim().lowercase()
            val lowerModel = model.trim().lowercase()
            return lowerUrl.contains("/auc/bigmodel") || lowerModel.startsWith("volc.")
        }

        /**
         * Ensures page-0 `OpusHead` carries at least [minGainQ78] (default `+32 dB` = `8192` Q7.8)
         * and recomputes the Ogg CRC-32 so quiet far-field recordings transcribe cleanly without re-encoding.
         */
        public fun ensureMinimumOpusGain(oggBytes: ByteArray, minGainQ78: Short = 8192): ByteArray {
            if (oggBytes.size < 47) return oggBytes
            if (oggBytes[0] != 'O'.code.toByte() || oggBytes[1] != 'g'.code.toByte() ||
                oggBytes[2] != 'g'.code.toByte() || oggBytes[3] != 'S'.code.toByte()
            ) {
                return oggBytes
            }
            val segCount = oggBytes[26].toInt() and 0xFF
            val headerEnd = 27 + segCount
            if (oggBytes.size < headerEnd + 19) return oggBytes
            var bodyLen = 0
            for (i in 0 until segCount) {
                bodyLen += oggBytes[27 + i].toInt() and 0xFF
            }
            val pageEnd = headerEnd + bodyLen
            if (pageEnd > oggBytes.size) return oggBytes
            val magic = String(oggBytes, headerEnd, 8, StandardCharsets.US_ASCII)
            if (magic != "OpusHead") return oggBytes

            val gainOffset = headerEnd + 16
            val curGain = ((oggBytes[gainOffset].toInt() and 0xFF) or
                ((oggBytes[gainOffset + 1].toInt() and 0xFF) shl 8)).toShort()
            if (curGain >= minGainQ78) return oggBytes

            val patched = oggBytes.copyOf()
            val g = minGainQ78.toInt() and 0xFFFF
            patched[gainOffset] = (g and 0xFF).toByte()
            patched[gainOffset + 1] = ((g ushr 8) and 0xFF).toByte()
            patched[22] = 0; patched[23] = 0; patched[24] = 0; patched[25] = 0
            var crc = 0
            for (i in 0 until pageEnd) {
                crc = crc xor ((patched[i].toInt() and 0xFF) shl 24)
                repeat(8) {
                    crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
                }
            }
            patched[22] = (crc and 0xFF).toByte()
            patched[23] = ((crc ushr 8) and 0xFF).toByte()
            patched[24] = ((crc ushr 16) and 0xFF).toByte()
            patched[25] = ((crc ushr 24) and 0xFF).toByte()
            return patched
        }

        public fun parseVolcengineFlashJson(body: ByteArray, defaultLanguage: String = "zh"): AsrTranscriptResult {
            val root = GatewayJson.parseOrNull(body) as? JsonValue.Obj
                ?: throw MeetingHttpException(200, "Volcengine ASR response is not a JSON object")
            val result = (root.get("result") as? JsonValue.Obj) ?: root
            val utterances = result.array("utterances")
            val parsed = ArrayList<AsrTranscriptSegment>()

            if (!utterances.isNullOrEmpty()) {
                for (item in utterances) {
                    val obj = item as? JsonValue.Obj ?: continue
                    val text = obj.string("text")?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    val startMs = ((obj.get("start_time") as? JsonValue.Num)?.literal?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    val endMs = ((obj.get("end_time") as? JsonValue.Num)?.literal?.toLongOrNull() ?: startMs).coerceAtLeast(startMs)
                    val additions = obj.get("additions") as? JsonValue.Obj
                    val rawSpeaker = additions?.string("speaker")
                        ?: (additions?.get("speaker") as? JsonValue.Num)?.literal
                        ?: obj.string("speaker")
                    val speaker = rawSpeaker?.trim()?.takeIf { it.isNotEmpty() }?.let { s ->
                        if (s.lowercase().startsWith("speaker")) s else "Speaker $s"
                    } ?: "Speaker 1"
                    parsed.add(
                        AsrTranscriptSegment(
                            startMs = startMs,
                            endMs = endMs,
                            speaker = speaker,
                            text = text,
                        ),
                    )
                }
            }
            if (parsed.isEmpty()) {
                val fullText = result.string("text")?.trim().orEmpty()
                if (fullText.isNotEmpty()) {
                    parsed.add(
                        AsrTranscriptSegment(
                            startMs = 0L,
                            endMs = 0L,
                            speaker = "Speaker 1",
                            text = fullText,
                        ),
                    )
                }
            }
            return AsrTranscriptResult(language = normalizeLanguage(defaultLanguage), segments = parsed)
        }
        public fun parseResponse(body: ByteArray, defaultLanguage: String = "zh"): AsrTranscriptResult {
            val root = GatewayJson.parseOrNull(body) as? JsonValue.Obj
                ?: throw MeetingHttpException(200, "ASR response is not a JSON object")

            val language = normalizeLanguage(root.string("language") ?: defaultLanguage)
            val rawSegments = root.array("segments")
            val parsedSegments = ArrayList<AsrTranscriptSegment>()

            if (!rawSegments.isNullOrEmpty()) {
                for (item in rawSegments) {
                    val obj = item as? JsonValue.Obj ?: continue
                    val text = obj.string("text")?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    val startMs = parseTimeMs(obj.get("start"), obj.get("start_ms"))
                    val endMs = parseTimeMs(obj.get("end"), obj.get("end_ms")).coerceAtLeast(startMs)
                    val speaker = obj.string("speaker")?.takeIf { it.isNotBlank() } ?: "Speaker 1"
                    parsedSegments.add(
                        AsrTranscriptSegment(
                            startMs = startMs,
                            endMs = endMs,
                            speaker = speaker,
                            text = text,
                        ),
                    )
                }
            }

            if (parsedSegments.isEmpty()) {
                val fullText = root.string("text")?.trim().orEmpty()
                if (fullText.isNotEmpty()) {
                    val durationSec = (root.get("duration") as? JsonValue.Num)?.literal?.toDoubleOrNull() ?: 0.0
                    parsedSegments.add(
                        AsrTranscriptSegment(
                            startMs = 0L,
                            endMs = (durationSec * 1000.0).roundToLong().coerceAtLeast(0L),
                            speaker = "Speaker 1",
                            text = fullText,
                        ),
                    )
                }
            }

            return AsrTranscriptResult(language = language, segments = parsedSegments)
        }

        private fun parseTimeMs(secondsVal: JsonValue?, msVal: JsonValue?): Long {
            val ms = (msVal as? JsonValue.Num)?.literal?.toDoubleOrNull()
            if (ms != null) return ms.roundToLong().coerceAtLeast(0L)
            val sec = (secondsVal as? JsonValue.Num)?.literal?.toDoubleOrNull() ?: 0.0
            return (sec * 1000.0).roundToLong().coerceAtLeast(0L)
        }

        private fun normalizeLanguage(raw: String): String = when (raw.trim().lowercase()) {
            "chinese", "zh-cn", "zh-hans", "zh-tw" -> "zh"
            "english", "en-us", "en-gb" -> "en"
            "" -> "zh"
            else -> raw.trim()
        }
    }
}
