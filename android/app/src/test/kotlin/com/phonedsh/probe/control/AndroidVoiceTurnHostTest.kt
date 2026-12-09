// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: AndroidVoiceTurnHost & audio resource release tests.
package com.phonedsh.probe.control

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.domain.device.tonolink.TonoLinkVoicePacket
import com.phonedsh.voice.CloudASRSession
import com.phonedsh.voice.CloudTTSClient
import com.phonedsh.voice.CloudTtsRequest
import com.phonedsh.voice.CloudTtsTransport
import com.phonedsh.voice.CloudVoiceCredentialProvider
import com.phonedsh.voice.CloudVoiceException
import com.phonedsh.voice.CloudVoiceHandshakeException
import com.phonedsh.voice.CloudVoiceSocket
import com.phonedsh.voice.CloudVoiceSocketFrame
import com.phonedsh.voice.CloudVoiceTiming
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidVoiceTurnHostTest {

    private class FakeAsrSocket(
        private val transcriptOnFinish: String? = "查看今天电量",
        private val endReason: String = "single_utterance",
    ) : CloudVoiceSocket {
        private val incoming = Channel<CloudVoiceSocketFrame>(Channel.UNLIMITED)
        val textSent = CopyOnWriteArrayList<String>()
        val binarySent = CopyOnWriteArrayList<ByteArray>()
        val closed = AtomicBoolean(false)
        val cancelSent = AtomicBoolean(false)

        override suspend fun sendText(text: String) {
            textSent.add(text)
            when {
                text.contains("\"type\":\"start\"") -> {
                    incoming.trySend(
                        CloudVoiceSocketFrame.Text(
                            """{"type":"started","session_id":"s1","limits":{"finish_timeout_ms":5000}}""",
                        ),
                    )
                }
                text.contains("\"type\":\"finish\"") -> {
                    if (!transcriptOnFinish.isNullOrEmpty()) {
                        incoming.trySend(
                            CloudVoiceSocketFrame.Text(
                                """{"type":"final","segment_id":1,"text":"$transcriptOnFinish"}""",
                            ),
                        )
                    }
                    incoming.trySend(
                        CloudVoiceSocketFrame.Text(
                            """{"type":"completed","session_id":"s1","final":true,"end_reason":"$endReason"}""",
                        ),
                    )
                }
                text.contains("\"type\":\"cancel\"") -> {
                    cancelSent.set(true)
                    incoming.trySend(CloudVoiceSocketFrame.Text("""{"type":"cancelled"}"""))
                }
            }
        }

        override suspend fun sendBinary(bytes: ByteArray) {
            binarySent.add(bytes.copyOf())
        }

        override suspend fun receive(): CloudVoiceSocketFrame? = incoming.receiveCatching().getOrNull()

        override suspend fun close(code: Int, reason: String?) {
            closed.set(true)
            incoming.close()
        }
    }

    private class FakeRecorder(
        private val framesToEmit: Int = 3,
        private val hangForever: Boolean = false,
        private val failAfterFirstFrame: Boolean = false,
    ) : VoiceAudioRecorder {
        val started = CompletableDeferred<Unit>()
        val closed = AtomicBoolean(false)
        val closeCount = AtomicInteger(0)

        override suspend fun recordPcmFrames(onFrame: suspend (ByteArray) -> Unit) {
            started.complete(Unit)
            if (hangForever) {
                delay(60_000L)
                return
            }
            for (i in 0 until framesToEmit) {
                onFrame(ByteArray(AndroidAudioRecordRecorder.FRAME_BYTES) { (i + 1).toByte() })
                if (failAfterFirstFrame) {
                    throw IllegalStateException("mic hardware error")
                }
            }
        }

        override fun close() {
            closed.set(true)
            closeCount.incrementAndGet()
        }
    }

    private class FakeEncoder : VoicePcmToOpusEncoder {
        val closed = AtomicBoolean(false)
        val encodedCount = AtomicInteger(0)

        override fun encode(pcm16kMono20ms: ByteArray): ByteArray {
            encodedCount.incrementAndGet()
            return byteArrayOf(0x01, 0x02, 0x03, 0x04)
        }

        override fun close() {
            closed.set(true)
        }
    }

    private class FakePlayer(
        private val hangOnPlay: Boolean = false,
    ) : VoiceAudioPlayer {
        val playStarted = CompletableDeferred<Unit>()
        val chunks = CopyOnWriteArrayList<ByteArray>()
        val drained = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val closed = AtomicBoolean(false)

        override suspend fun playChunk(pcm16kMono: ByteArray) {
            chunks.add(pcm16kMono.copyOf())
            playStarted.complete(Unit)
            if (hangOnPlay) delay(60_000L)
        }

        override suspend fun drain() {
            drained.set(true)
        }

        override fun stopPlayback() {
            stopped.set(true)
        }

        override fun close() {
            closed.set(true)
        }
    }

    private fun testTiming() = CloudVoiceTiming(
        connectTimeoutMs = 2_000L,
        startedTimeoutMs = 2_000L,
        finishTimeoutDefaultMs = 2_000L,
        finishGraceMs = 200L,
    )

    @Test
    fun localMicrophoneFullTurnCompletesAndReleasesAllAudioResources() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val socket = FakeAsrSocket(transcriptOnFinish = "现在电量多少")
            val recorder = FakeRecorder(framesToEmit = 3)
            val encoder = FakeEncoder()
            val player = FakePlayer()
            val receivedTranscripts = CopyOnWriteArrayList<String>()

            val host = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok-valid"
                },
                botGateway = { text, _ ->
                    receivedTranscripts.add(text)
                    "**当前电量** 88%"
                },
                recorderFactory = { recorder },
                encoderFactory = { encoder },
                playerFactory = { player },
                scope = scope,
                asrFactory = { turnId, cred ->
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, _ -> socket },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport { _: CloudTtsRequest ->
                            flow { emit(ByteArray(CloudTTSClient.PCM_CHUNK_BYTES) { 0x11 }) }
                        },
                    )
                },
            )

            val job = host.startLocalMicrophoneTurn()
            withTimeout(5_000L) { job.join() }

            assertEquals(VoiceTurnState.Idle, host.state.value)
            assertEquals(listOf("现在电量多少"), receivedTranscripts)
            assertEquals(3, encoder.encodedCount.get())
            assertEquals(3, socket.binarySent.size)
            assertTrue(player.chunks.isNotEmpty())
            assertTrue(player.drained.get())
            assertTrue("Recorder must be closed", recorder.closed.get())
            assertTrue("Encoder must be closed", encoder.closed.get())
            assertTrue("Player must be closed", player.closed.get())
            assertTrue("ASR socket must be closed", socket.closed.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tonoLinkBoardWakeAudioPacketsTallyAndListenEndCompleteTurn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val socket = FakeAsrSocket(transcriptOnFinish = "打开客厅灯")
            val player = FakePlayer()
            val replied = CompletableDeferred<String>()

            val host = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok-board"
                },
                botGateway = { text, _ ->
                    replied.complete(text)
                    "已打开客厅灯"
                },
                recorderFactory = { FakeRecorder() },
                encoderFactory = { FakeEncoder() },
                playerFactory = { player },
                scope = scope,
                asrFactory = { turnId, cred ->
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, _ -> socket },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport {
                            flow { emit(ByteArray(3200) { 0x22 }) }
                        },
                    )
                },
            )

            host.onTonoLinkStatusLine("ev wake n=1 up=1200")
            val listening = awaitState<VoiceTurnState.Listening>(host)
            assertEquals(VoiceTurnSource.TONOLINK_BOARD, listening.source)
            val turnByte = (listening.turnId.toInt() and 0xFF).toByte()

            // Packet seq=0 (first), foreign-turn packet (dropped), packet seq=2 (gap=1, last).
            host.onTonoLinkAudioPacket(byteArrayOf(0, 0, TonoLinkVoicePacket.FLAG_FIRST.toByte(), turnByte, 10, 20))
            host.onTonoLinkAudioPacket(byteArrayOf(1, 0, 0, (turnByte + 1).toByte(), 30, 40))
            host.onTonoLinkAudioPacket(byteArrayOf(2, 0, TonoLinkVoicePacket.FLAG_LAST.toByte(), turnByte, 50, 60))
            host.onTonoLinkStatusLine("ev listen_end n=${listening.turnId} frames=2 reason=vad")

            assertEquals("打开客厅灯", withTimeout(5_000L) { replied.await() })
            awaitIdle(host)

            val tally = host.lastTonoLinkTally!!
            assertEquals(2, tally.packets)
            assertEquals(1, tally.gaps)
            assertEquals(1, tally.dropped)
            assertEquals(2, socket.binarySent.size)
            assertTrue(player.closed.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelCurrentTurnMidRecordingAndMidSpeakingPreventsAudioLeaks() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 1. Cancel mid-recording.
            val asrSocket = FakeAsrSocket()
            val recorder = FakeRecorder(hangForever = true)
            val encoder = FakeEncoder()
            val host = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok"
                },
                botGateway = { _, _ -> "ok" },
                recorderFactory = { recorder },
                encoderFactory = { encoder },
                playerFactory = { FakePlayer() },
                scope = scope,
                asrFactory = { turnId, cred ->
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, _ -> asrSocket },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport { flow { emit(ByteArray(3200)) } },
                    )
                },
            )

            host.startLocalMicrophoneTurn()
            withTimeout(5_000L) { recorder.started.await() }
            host.cancelCurrentTurn()

            assertEquals(VoiceTurnState.Idle, host.state.value)
            assertTrue("Recorder must be released on cancel", recorder.closed.get())
            assertTrue("Encoder must be released on cancel", encoder.closed.get())
            assertTrue("ASR cancel must be sent", asrSocket.cancelSent.get() || asrSocket.closed.get())

            // 2. Cancel mid-speaking.
            val speakSocket = FakeAsrSocket(transcriptOnFinish = "讲个故事")
            val hangingPlayer = FakePlayer(hangOnPlay = true)
            val speakHost = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok"
                },
                botGateway = { _, _ -> "从前有座山" },
                recorderFactory = { FakeRecorder(framesToEmit = 1) },
                encoderFactory = { FakeEncoder() },
                playerFactory = { hangingPlayer },
                scope = scope,
                asrFactory = { turnId, cred ->
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, _ -> speakSocket },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport { flow { emit(ByteArray(3200) { 0x33 }) } },
                    )
                },
            )

            speakHost.startLocalMicrophoneTurn()
            withTimeout(5_000L) { hangingPlayer.playStarted.await() }
            speakHost.cancelCurrentTurn()

            assertEquals(VoiceTurnState.Idle, speakHost.state.value)
            assertTrue("Player playback must stop immediately on cancel", hangingPlayer.stopped.get())
            assertTrue("Player must be released on cancel", hangingPlayer.closed.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun recorderExceptionReleasesAllResourcesAndTransitionsToFailed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val socket = FakeAsrSocket()
            val recorder = FakeRecorder(failAfterFirstFrame = true)
            val encoder = FakeEncoder()
            val host = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok"
                },
                botGateway = { _, _ -> "unused" },
                recorderFactory = { recorder },
                encoderFactory = { encoder },
                playerFactory = { FakePlayer() },
                scope = scope,
                asrFactory = { turnId, cred ->
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, _ -> socket },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport { flow {} },
                    )
                },
            )

            val job = host.startLocalMicrophoneTurn()
            withTimeout(5_000L) { job.join() }

            assertTrue(host.state.value is VoiceTurnState.Failed)
            assertTrue("Recorder must be closed on exception", recorder.closed.get())
            assertTrue("Encoder must be closed on exception", encoder.closed.get())
            assertTrue("ASR must be cancelled/closed on exception", socket.cancelSent.get() || socket.closed.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshesExpiredCredentialOnceOn401ForAsrAndTts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val socket = FakeAsrSocket(transcriptOnFinish = "测试刷新")
            val player = FakePlayer()
            val asrCreds = CopyOnWriteArrayList<String>()
            val ttsCreds = CopyOnWriteArrayList<String>()
            val refreshes = AtomicInteger(0)

            val host = AndroidVoiceTurnHost(
                credentials = object : VoiceCredentialStore {
                    override suspend fun currentCredential(): String = "tok-old"
                    override suspend fun invalidateAndRefresh(expired: String): String {
                        val n = refreshes.incrementAndGet()
                        return "tok-fresh-$n"
                    }
                },
                botGateway = { _, _ -> "刷新成功" },
                recorderFactory = { FakeRecorder(framesToEmit = 1) },
                encoderFactory = { FakeEncoder() },
                playerFactory = { player },
                scope = scope,
                asrFactory = { turnId, cred ->
                    asrCreds.add(cred)
                    CloudASRSession(
                        turnId = turnId,
                        credentials = CloudVoiceCredentialProvider { cred },
                        socketFactory = { _, _, token ->
                            if (token == "tok-old") throw CloudVoiceHandshakeException(401)
                            socket
                        },
                        timing = testTiming(),
                        scope = scope,
                    )
                },
                ttsFactory = { cred ->
                    ttsCreds.add(cred)
                    CloudTTSClient(
                        credentials = CloudVoiceCredentialProvider { cred },
                        transport = CloudTtsTransport { req ->
                            flow {
                                if (req.credential == "tok-fresh-1") {
                                    throw CloudVoiceException(401, "expired", "expired")
                                }
                                emit(ByteArray(3200) { 0x44 })
                            }
                        },
                    )
                },
            )

            val job = host.startLocalMicrophoneTurn()
            withTimeout(5_000L) { job.join() }

            assertEquals(VoiceTurnState.Idle, host.state.value)
            assertEquals(listOf("tok-old", "tok-fresh-1"), asrCreds)
            assertEquals(listOf("tok-fresh-1", "tok-fresh-2"), ttsCreds)
            assertEquals(2, refreshes.get())
            assertTrue(player.chunks.isNotEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun audioRecordPermissionCheckVadRmsAndOpusApi29Guard() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val recorder = AndroidAudioRecordRecorder(context)
        assertThrows(SecurityException::class.java) {
            runBlocking { recorder.recordPcmFrames {} }
        }
        recorder.close()
        recorder.close() // idempotent

        val silence = ByteArray(AndroidAudioRecordRecorder.FRAME_BYTES)
        assertEquals(0.0, AndroidAudioRecordRecorder.computePcm16Rms(silence), 0.001)
        val loud = ByteArray(AndroidAudioRecordRecorder.FRAME_BYTES).apply {
            for (i in 0 until size step 2) {
                this[i] = 0x00
                this[i + 1] = 0x20 // +8192 little-endian
            }
        }
        assertTrue(AndroidAudioRecordRecorder.computePcm16Rms(loud) > 8000.0)

        val encoder = AndroidMediaCodecOpusEncoder(sdkIntProvider = { 28 })
        val err = assertThrows(UnsupportedOperationException::class.java) {
            encoder.encode(ByteArray(AndroidAudioRecordRecorder.FRAME_BYTES))
        }
        assertEquals(AndroidMediaCodecOpusEncoder.API_BELOW_29_OPUS_ERROR, err.message)
        encoder.close()
        encoder.close() // idempotent
    }

    private suspend inline fun <reified T : VoiceTurnState> awaitState(host: AndroidVoiceTurnHost): T =
        withTimeout(5_000L) {
            while (true) {
                val current = host.state.value
                if (current is T) return@withTimeout current
                delay(10L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun awaitIdle(host: AndroidVoiceTurnHost) = withTimeout(5_000L) {
        while (host.state.value != VoiceTurnState.Idle) {
            delay(10L)
        }
    }
}
