// SPDX-License-Identifier: MIT
// phone-dsh — :net tests: Whisper-compatible multipart ASR upload & chunk timeline merging,
// OpenAI/Anthropic summary LLM client, and optional USB NCM TCP kind=5 frame streaming.

package com.phonedsh.meeting

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingNetClientsTest {
    private class FakeMeetingHttpTransport(
        private val onMultipart: (url: String, headers: Map<String, String>, parts: List<MeetingMultipartPart>) -> MeetingHttpResponse = { _, _, _ ->
            MeetingHttpResponse(200, "{}".toByteArray())
        },
        private val onJson: (url: String, headers: Map<String, String>, body: String) -> MeetingHttpResponse = { _, _, _ ->
            MeetingHttpResponse(200, "{}".toByteArray())
        },
    ) : MeetingHttpTransport {
        override suspend fun postMultipart(
            url: String,
            headers: Map<String, String>,
            parts: List<MeetingMultipartPart>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
        ): MeetingHttpResponse = onMultipart(url, headers, parts)

        override suspend fun postJson(
            url: String,
            headers: Map<String, String>,
            jsonBody: ByteArray,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
        ): MeetingHttpResponse = onJson(url, headers, String(jsonBody, StandardCharsets.UTF_8))
    }

    @Test
    fun whisperClientUploadsMultipartChunksAndMergesTimelineOffsets() = runBlocking {
        var callIndex = 0
        val seenHeaders = ArrayList<Map<String, String>>()
        val transport = FakeMeetingHttpTransport(
            onMultipart = { url, headers, parts ->
                assertEquals("https://asr.example.com/v1/audio/transcriptions", url)
                seenHeaders.add(headers)
                val filePart = parts.filterIsInstance<MeetingMultipartPart.FilePart>().single()
                assertEquals("file", filePart.name)
                assertEquals("audio/ogg", filePart.contentType)
                val textMap = parts.filterIsInstance<MeetingMultipartPart.TextField>().associate { it.name to it.value }
                assertEquals("whisper-1", textMap["model"])
                assertEquals("verbose_json", textMap["response_format"])

                val respJson = if (callIndex++ == 0) {
                    """{"language":"chinese","segments":[{"start":1.2,"end":6.8,"speaker":"Speaker 1","text":"开场讨论"}]}"""
                } else {
                    """{"language":"zh","segments":[{"start":2.5,"end":9.0,"speaker":"Speaker 2","text":"下阶段行动项"}]}"""
                }
                MeetingHttpResponse(200, respJson.toByteArray(StandardCharsets.UTF_8))
            },
        )

        val client = WhisperCompatibleAsrClient(transport)
        val result = client.transcribeChunks(
            chunks = listOf(
                AsrAudioChunk(byteArrayOf(1, 2, 3), startOffsetMs = 0L, fileName = "audio_part_0.opus"),
                AsrAudioChunk(byteArrayOf(4, 5, 6), startOffsetMs = 1_800_000L, fileName = "audio_part_1.opus"),
            ),
            config = WhisperAsrConfig(
                endpointUrl = "https://asr.example.com/v1/audio/transcriptions",
                apiKey = "test-token",
                model = "whisper-1",
                language = "zh",
            ),
        )

        assertEquals("zh", result.language)
        assertEquals(2, result.segments.size)
        assertEquals(1_200L, result.segments[0].startMs)
        assertEquals(6_800L, result.segments[0].endMs)
        assertEquals(1_802_500L, result.segments[1].startMs)
        assertEquals(1_809_000L, result.segments[1].endMs)
        assertEquals("Bearer test-token", seenHeaders[0]["Authorization"])
    }

    @Test
    fun whisperClientSurfacesHttpErrorForRetryableFailureHandling() = runBlocking {
        val transport = FakeMeetingHttpTransport(
            onMultipart = { _, _, _ ->
                MeetingHttpResponse(503, """{"error":"service unavailable"}""".toByteArray())
            },
        )
        val client = WhisperCompatibleAsrClient(transport)
        var status: Int? = null
        try {
            client.transcribeChunks(
                chunks = listOf(AsrAudioChunk(byteArrayOf(1), 0L)),
                config = WhisperAsrConfig(endpointUrl = "https://asr.example.com/v1/audio/transcriptions"),
            )
        } catch (err: MeetingHttpException) {
            status = err.statusCode
        }
        assertEquals(503, status)
    }

    @Test
    fun summaryLlmClientSupportsOpenAiAndAnthropicEndpoints() = runBlocking {
        val transport = FakeMeetingHttpTransport(
            onJson = { url, headers, body ->
                if (url.endsWith("/messages")) {
                    assertEquals("anth-key", headers["x-api-key"])
                    assertEquals("2023-06-01", headers["anthropic-version"])
                    assertTrue(body.contains("\"system\""))
                    MeetingHttpResponse(
                        200,
                        """{"content":[{"type":"text","text":"## 1. 会议概览\nAnthropic 纪要"}]}""".toByteArray(),
                    )
                } else {
                    assertEquals("Bearer oai-key", headers["Authorization"])
                    assertTrue(body.contains("\"messages\""))
                    MeetingHttpResponse(
                        200,
                        """{"choices":[{"message":{"content":"## 1. 会议概览\nOpenAI 纪要"}}]}""".toByteArray(),
                    )
                }
            },
        )
        val client = MeetingSummaryLlmClient(transport)

        val oai = client.generateSummary(
            systemPrompt = "sys",
            userPrompt = "usr",
            config = SummaryLlmConfig("https://llm.example.com/v1/chat/completions", "oai-key", "test-model"),
        )
        assertTrue(oai.contains("OpenAI 纪要"))

        val anth = client.generateSummary(
            systemPrompt = "sys",
            userPrompt = "usr",
            config = SummaryLlmConfig("https://llm.example.com/v1/messages", "anth-key", "test-model"),
        )
        assertTrue(anth.contains("Anthropic 纪要"))
    }

    @Test
    fun usbTcpTransportAuthenticatesAndStreamsKind5MeetingPayload() = runBlocking {
        val token = "abcdef0123456789abcdef0123456789"
        val expectedPayload = byteArrayOf(0xA5.toByte(), 0x52, 0x01, 0x03, 0x00, 0x00, 0x00)
        val received = CompletableDeferred<ByteArray>()

        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val serverJob = launch(Dispatchers.IO) {
            server.accept().use { sock ->
                val inp = DataInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val (authKind, authPayload) = MeetingUsbTcpTransport.readFrame(inp)
                assertEquals(MeetingUsbTcpTransport.KIND_AUTH, authKind)
                assertEquals(token, String(authPayload, StandardCharsets.US_ASCII))
                MeetingUsbTcpTransport.writeFrame(out, MeetingUsbTcpTransport.KIND_AUTH, "ok".toByteArray(StandardCharsets.US_ASCII))
                MeetingUsbTcpTransport.writeFrame(out, MeetingUsbTcpTransport.KIND_MEETING_AUDIO, expectedPayload)
            }
        }

        val client = MeetingUsbTcpTransport(host = InetAddress.getLoopbackAddress().hostAddress!!, port = server.localPort)
        val clientJob = launch {
            client.connectAndStream(
                token32Hex = token,
                scope = this,
                onMeetingAudioPayload = { payload ->
                    received.complete(payload)
                    client.close()
                },
            )
        }

        val got = received.await()
        assertArrayEquals(expectedPayload, got)
        clientJob.join()
        serverJob.join()
        server.close()
    }

    @Test
    fun volcengineFlashSendsDdcAndSpeakerInfoAndParsesMultiSpeakerUtterances() = runBlocking {
        var capturedJson = ""
        var capturedResourceId: String? = null
        val transport = FakeMeetingHttpTransport(
            onJson = { _, headers, body ->
                capturedJson = body
                capturedResourceId = headers["X-Api-Resource-Id"]
                val resp = """
                    {"result":{"utterances":[
                        {"text":"你好","start_time":1000,"end_time":2500,"additions":{"speaker":"1"}},
                        {"text":"收到","start_time":3000,"end_time":4200,"additions":{"speaker":"2"}}
                    ]}}
                """.trimIndent()
                MeetingHttpResponse(
                    statusCode = 200,
                    body = resp.toByteArray(StandardCharsets.UTF_8),
                    responseHeaders = mapOf("X-Api-Status-Code" to "20000000"),
                )
            },
        )
        val client = WhisperCompatibleAsrClient(transport)
        val result = client.transcribeChunks(
            chunks = listOf(AsrAudioChunk(byteArrayOf(0x4F, 0x67, 0x67, 0x53), startOffsetMs = 0L)),
            config = WhisperAsrConfig(
                endpointUrl = "https://openspeech.example.com/api/v3/auc/bigmodel/recognize/flash",
                apiKey = "dummy-key",
                model = "volc.seedasr.auc",
                language = "zh",
                expectedSpeakerCount = 2,
            ),
        )
        assertEquals("volc.seedasr.auc", capturedResourceId)
        assertTrue(capturedJson.contains("\"enable_ddc\":true"))
        assertTrue(capturedJson.contains("\"enable_speaker_info\":true"))
        assertTrue(capturedJson.contains("\"speaker_num\":2"))
        assertEquals(listOf("Speaker 1", "Speaker 2"), result.segments.map { it.speaker })
        assertEquals(listOf("你好", "收到"), result.segments.map { it.text })
    }
}
