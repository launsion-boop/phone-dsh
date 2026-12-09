// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: Android local & TonoLink voice turn host.
package com.phonedsh.probe.control

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.phonedsh.domain.device.tonolink.TonoLinkVoiceEvent
import com.phonedsh.domain.device.tonolink.TonoLinkVoicePacket
import com.phonedsh.domain.device.tonolink.TonoLinkVoiceTally
import com.phonedsh.voice.CloudASRSession
import com.phonedsh.voice.CloudASRTranscript
import com.phonedsh.voice.CloudTTSClient
import com.phonedsh.voice.CloudVoiceCredentialProvider
import com.phonedsh.voice.CloudVoiceException
import com.phonedsh.voice.CloudVoiceSpeech
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public enum class VoiceTurnSource {
    LOCAL_MICROPHONE,
    TONOLINK_BOARD,
}

public sealed interface VoiceTurnState {
    public data object Idle : VoiceTurnState
    public data class Listening(public val turnId: UInt, public val source: VoiceTurnSource) : VoiceTurnState
    public data class Recognizing(public val turnId: UInt) : VoiceTurnState
    public data class Thinking(public val turnId: UInt, public val transcript: String) : VoiceTurnState
    public data class Speaking(
        public val turnId: UInt,
        public val transcript: String,
        public val reply: String,
    ) : VoiceTurnState
    public data class Failed(public val turnId: UInt?, public val message: String) : VoiceTurnState
}

/** Records 16 kHz mono s16le PCM in 20 ms (640-byte) frames. */
public interface VoiceAudioRecorder : AutoCloseable {
    public suspend fun recordPcmFrames(onFrame: suspend (ByteArray) -> Unit)
}

/** Encodes one 20 ms 16 kHz mono s16le PCM frame into one raw Opus packet. */
public interface VoicePcmToOpusEncoder : AutoCloseable {
    public fun encode(pcm16kMono20ms: ByteArray): ByteArray?
}

/** Plays 16 kHz mono s16le PCM chunks produced by [CloudTTSClient]. */
public interface VoiceAudioPlayer : AutoCloseable {
    public suspend fun playChunk(pcm16kMono: ByteArray)
    public suspend fun drain()
    public fun stopPlayback()
}

/** Submits recognized speech to the active Bot/session and awaits its text reply. */
public fun interface VoiceTurnBotGateway {
    public suspend fun submitAndAwaitReply(transcript: String, turnId: UInt): String
}

/** Supplies cloud voice credentials with single-retry 401 invalidation (`tono-account §5`). */
public interface VoiceCredentialStore {
    public suspend fun currentCredential(): String?
    public suspend fun invalidateAndRefresh(expired: String): String? = null
}

/** Injectable factory for [CloudASRSession] so unit tests can wire fake sockets. */
public fun interface CloudAsrSessionFactory {
    public fun create(turnId: UInt, credential: String): CloudASRSession
}

/** Injectable factory for [CloudTTSClient] so unit tests can wire fake transports. */
public fun interface CloudTtsClientFactory {
    public fun create(credential: String): CloudTTSClient
}

/**
 * Production [VoiceAudioRecorder] backed by Android [AudioRecord] (16 kHz mono PCM16, 640 B/20 ms)
 * with energy VAD silence convergence and hard duration cap.
 * Guarantees idempotent `stop()` + `release()` even on initialization failure or cancellation.
 */
public class AndroidAudioRecordRecorder(
    private val context: Context,
    private val maxDurationMs: Long = 12_000L,
    private val silenceTimeoutMs: Long = 1_500L,
    private val vadRmsThreshold: Double = 450.0,
    private val sampleRate: Int = 16_000,
) : VoiceAudioRecorder {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var activeRecord: AudioRecord? = null

    override suspend fun recordPcmFrames(onFrame: suspend (ByteArray) -> Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            throw SecurityException("缺少麦克风录音权限（RECORD_AUDIO）")
        }
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            throw IllegalStateException("AudioRecord 缓冲区初始化失败（code=$minBuf）")
        }
        val bufferBytes = maxOf(minBuf, FRAME_BYTES * 8)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IllegalStateException("AudioRecord 初始化失败（state=${record.state}）")
        }
        activeRecord = record
        closed.set(false)
        try {
            record.startRecording()
            val frame = ByteArray(FRAME_BYTES)
            val maxFrames = (maxDurationMs / FRAME_MS).coerceAtLeast(1L)
            val silenceFramesLimit = (silenceTimeoutMs / FRAME_MS).coerceAtLeast(1L)
            var heardSpeech = false
            var trailingSilenceFrames = 0L
            var capturedFrames = 0L

            withContext(Dispatchers.IO) {
                while (capturedFrames < maxFrames) {
                    currentCoroutineContext().ensureActive()
                    var filled = 0
                    var readError = false
                    while (filled < FRAME_BYTES) {
                        currentCoroutineContext().ensureActive()
                        val n = record.read(frame, filled, FRAME_BYTES - filled)
                        if (n < 0) {
                            readError = true
                            break
                        }
                        if (n == 0) break
                        filled += n
                    }
                    if (readError || filled < FRAME_BYTES) break
                    capturedFrames += 1
                    val copy = frame.copyOf()
                    onFrame(copy)
                    val rms = computePcm16Rms(copy)
                    if (rms >= vadRmsThreshold) {
                        heardSpeech = true
                        trailingSilenceFrames = 0L
                    } else if (heardSpeech) {
                        trailingSilenceFrames += 1
                        if (trailingSilenceFrames >= silenceFramesLimit) {
                            break
                        }
                    }
                }
            }
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val record = activeRecord
        activeRecord = null
        if (record != null) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            runCatching { record.release() }
        }
    }

    public companion object {
        public const val FRAME_MS: Long = 20L
        public const val FRAME_BYTES: Int = 640

        internal fun computePcm16Rms(pcm: ByteArray): Double {
            val samples = pcm.size / 2
            if (samples <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until samples) {
                val lo = pcm[i * 2].toInt() and 0xFF
                val hi = pcm[i * 2 + 1].toInt()
                val sample = (hi shl 8) or lo
                sumSq += sample.toDouble() * sample.toDouble()
            }
            return sqrt(sumSq / samples.toDouble())
        }
    }
}

/**
 * Production API 29+ [MediaCodec] Opus encoder (`16 kHz`, mono, 20 ms frames).
 * On API < 29 throws a clear Chinese guidance message directing users to TonoLink hardware Opus.
 */
public class AndroidMediaCodecOpusEncoder(
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 24_000,
) : VoicePcmToOpusEncoder {

    private val closed = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var ptsUs: Long = 0L

    private fun ensureCodec(): MediaCodec {
        codec?.let { return it }
        if (sdkIntProvider() < Build.VERSION_CODES.Q) {
            throw UnsupportedOperationException(API_BELOW_29_OPUS_ERROR)
        }
        val created = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            }
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            created.start()
            codec = created
            return created
        } catch (failure: Throwable) {
            runCatching { created.release() }
            throw failure
        }
    }

    override fun encode(pcm16kMono20ms: ByteArray): ByteArray? {
        if (closed.get() || pcm16kMono20ms.isEmpty()) return null
        val encoder = ensureCodec()
        val inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = encoder.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                inputBuffer.put(pcm16kMono20ms)
                encoder.queueInputBuffer(inputIndex, 0, pcm16kMono20ms.size, ptsUs, 0)
                ptsUs += 20_000L
            }
        }
        val info = MediaCodec.BufferInfo()
        val outputIndex = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
        if (outputIndex >= 0) {
            return try {
                val outBuf = encoder.getOutputBuffer(outputIndex)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val packet = ByteArray(info.size)
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    outBuf.get(packet)
                    packet
                } else {
                    null
                }
            } finally {
                encoder.releaseOutputBuffer(outputIndex, false)
            }
        }
        return null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val active = codec
        codec = null
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
    }

    public companion object {
        private const val TIMEOUT_US: Long = 10_000L
        public const val API_BELOW_29_OPUS_ERROR: String =
            "本机麦克风 Opus 编码需要 Android 10（API 29）及以上；旧版本系统请使用 TonoLink 板载 Opus 语音"
    }
}

/**
 * Production [VoiceAudioPlayer] backed by Android [AudioTrack] (`16 kHz`, mono, s16le PCM).
 * Guarantees idempotent `pause/flush/stop/release` on completion, error, or cancellation.
 */
public class AndroidAudioTrackPlayer(
    private val sampleRate: Int = 16_000,
) : VoiceAudioPlayer {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var track: AudioTrack? = null

    private fun ensureTrack(): AudioTrack {
        track?.let { return it }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            throw IllegalStateException("AudioTrack 缓冲区初始化失败（code=$minBuf）")
        }
        val bufferSize = maxOf(minBuf, CloudTTSClient.PCM_CHUNK_BYTES * 2)
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { created.release() }
            throw IllegalStateException("AudioTrack 初始化失败（state=${created.state}）")
        }
        track = created
        closed.set(false)
        return created
    }

    override suspend fun playChunk(pcm16kMono: ByteArray) {
        if (pcm16kMono.isEmpty()) return
        withContext(Dispatchers.IO) {
            val active = ensureTrack()
            if (active.playState != AudioTrack.PLAYSTATE_PLAYING) {
                active.play()
            }
            var offset = 0
            while (offset < pcm16kMono.size) {
                currentCoroutineContext().ensureActive()
                val written = active.write(pcm16kMono, offset, pcm16kMono.size - offset)
                if (written < 0) break
                if (written == 0) break
                offset += written
            }
        }
    }

    override suspend fun drain() {
        val active = track ?: return
        runCatching {
            if (active.playState == AudioTrack.PLAYSTATE_PLAYING) {
                active.stop()
            }
        }
    }

    override fun stopPlayback() {
        close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val active = track
        track = null
        if (active != null) {
            runCatching {
                if (active.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    active.pause()
                    active.flush()
                    active.stop()
                }
            }
            runCatching { active.release() }
        }
    }
}

/**
 * Full-loop Android voice turn host bridging:
 *   (Local AudioRecord -> Opus Encoder | TonoLink BLE Opus frames)
 *     -> CloudASRSession -> VoiceTurnBotGateway -> CloudTTSClient -> VoiceAudioPlayer
 *
 * Concurrency & lifecycle guarantees:
 * - Serialized turn transitions via [turnMutex] + monotonic [turnEpoch].
 * - New wake / new turn / [cancelCurrentTurn] immediately interrupts active recording,
 *   sends ASR `cancel`, stops playback inside `withContext(NonCancellable)`, and returns to [VoiceTurnState.Idle].
 * - Supports single-retry 401 credential refresh on both ASR and TTS.
 */
public class AndroidVoiceTurnHost(
    private val credentials: VoiceCredentialStore,
    private val botGateway: VoiceTurnBotGateway,
    private val recorderFactory: () -> VoiceAudioRecorder,
    private val encoderFactory: () -> VoicePcmToOpusEncoder,
    private val playerFactory: () -> VoiceAudioPlayer,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val asrFactory: CloudAsrSessionFactory = CloudAsrSessionFactory { turnId, credential ->
        CloudASRSession(
            turnId = turnId,
            credentials = CloudVoiceCredentialProvider { credential },
            scope = scope,
        )
    },
    private val ttsFactory: CloudTtsClientFactory = CloudTtsClientFactory { credential ->
        CloudTTSClient(credentials = CloudVoiceCredentialProvider { credential })
    },
) {
    private val _state = MutableStateFlow<VoiceTurnState>(VoiceTurnState.Idle)
    public val state: StateFlow<VoiceTurnState> = _state.asStateFlow()

    private val turnMutex = Mutex()
    private val turnEpoch = AtomicLong(0L)
    private val turnIdSeq = AtomicInteger(1)

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeAsr: CloudASRSession? = null

    @Volatile
    private var activeRecorder: VoiceAudioRecorder? = null

    @Volatile
    private var activeEncoder: VoicePcmToOpusEncoder? = null

    @Volatile
    private var activePlayer: VoiceAudioPlayer? = null

    @Volatile
    private var activeBoardTurnId: UInt? = null

    @Volatile
    private var boardAudioChannel: Channel<ByteArray>? = null

    @Volatile
    public var lastTonoLinkTally: TonoLinkVoiceTally? = null
        private set

    /** Starts a local microphone voice turn; interrupts any currently running turn. */
    public suspend fun startLocalMicrophoneTurn(): Job {
        return launchTurn(VoiceTurnSource.LOCAL_MICROPHONE)
    }

    /** Handles a TonoLink BLE `status` text line (`ev wake` / `ev listen_end`). */
    public suspend fun onTonoLinkStatusLine(line: String) {
        when (val event = TonoLinkVoiceEvent.parse(line) ?: return) {
            is TonoLinkVoiceEvent.Wake -> {
                launchTurn(VoiceTurnSource.TONOLINK_BOARD)
            }
            is TonoLinkVoiceEvent.ListenEnd -> {
                val activeId = activeBoardTurnId
                if (activeId != null && event.n == activeId) {
                    boardAudioChannel?.close()
                }
            }
        }
    }

    /** Handles one TonoLink BLE `audio` notification packet for the current board turn. */
    public fun onTonoLinkAudioPacket(data: ByteArray) {
        val turnId = activeBoardTurnId ?: return
        val packet = TonoLinkVoicePacket.parse(data, turnId)
        lastTonoLinkTally?.record(packet)
        if (packet == null) return
        if (packet.opus.isNotEmpty()) {
            boardAudioChannel?.trySend(packet.opus)
        }
        if (packet.last) {
            boardAudioChannel?.close()
        }
    }

    /** Immediately cancels the active turn, releases all audio/network resources, and returns to Idle. */
    public suspend fun cancelCurrentTurn() {
        turnMutex.withLock {
            val epoch = turnEpoch.incrementAndGet()
            cancelLocked()
            if (turnEpoch.get() == epoch) {
                _state.value = VoiceTurnState.Idle
            }
        }
    }

    private suspend fun launchTurn(source: VoiceTurnSource): Job {
        return turnMutex.withLock {
            val epoch = turnEpoch.incrementAndGet()
            cancelLocked()
            val nextId = nextTurnId()
            val boardChannel = if (source == VoiceTurnSource.TONOLINK_BOARD) {
                val ch = Channel<ByteArray>(capacity = BOARD_AUDIO_BUFFER_FRAMES)
                activeBoardTurnId = nextId
                boardAudioChannel = ch
                lastTonoLinkTally = TonoLinkVoiceTally()
                ch
            } else {
                activeBoardTurnId = null
                boardAudioChannel = null
                null
            }
            val job = scope.launch {
                runTurn(epoch = epoch, turnId = nextId, source = source, boardChannel = boardChannel)
            }
            activeJob = job
            job
        }
    }

    private suspend fun cancelLocked() {
        val job = activeJob
        activeJob = null
        activeBoardTurnId = null
        boardAudioChannel?.close()
        boardAudioChannel = null
        job?.cancel(CancellationException("语音轮次已取消"))
        withContext(NonCancellable) {
            runCatching { activeRecorder?.close() }
            activeRecorder = null
            runCatching { activeEncoder?.close() }
            activeEncoder = null
            val asr = activeAsr
            activeAsr = null
            if (asr != null) {
                runCatching { asr.cancel() }
            }
            runCatching { activePlayer?.stopPlayback() }
            runCatching { activePlayer?.close() }
            activePlayer = null
        }
        if (job != null) {
            runCatching { job.join() }
        }
    }

    private suspend fun runTurn(
        epoch: Long,
        turnId: UInt,
        source: VoiceTurnSource,
        boardChannel: Channel<ByteArray>?,
    ) {
        var recorder: VoiceAudioRecorder? = null
        var encoder: VoicePcmToOpusEncoder? = null
        var player: VoiceAudioPlayer? = null
        var asr: CloudASRSession? = null
        var cancelled = false

        try {
            updateState(epoch, VoiceTurnState.Listening(turnId, source))
            var credential = credentials.currentCredential()
            if (credential.isNullOrEmpty()) {
                updateState(epoch, VoiceTurnState.Failed(turnId, "语音需要登录 Tono 账号或配置云端语音凭据"))
                return
            }

            // Open ASR session with single-retry 401 credential refresh.
            asr = asrFactory.create(turnId, credential)
            activeAsr = asr
            asr.open()
            if (!asr.ready() && asr.handshakeStatus == 401) {
                val refreshed = credentials.invalidateAndRefresh(credential)
                if (!refreshed.isNullOrEmpty() && refreshed != credential) {
                    credential = refreshed
                    asr = asrFactory.create(turnId, credential)
                    activeAsr = asr
                    asr.open()
                }
            }
            if (!asr.ready()) {
                val reason = when (val o = asr.outcome()) {
                    is CloudASRTranscript.Outcome.Failed -> o.reason
                    else -> "asr unavailable"
                }
                updateState(epoch, VoiceTurnState.Failed(turnId, "语音识别连接失败：$reason"))
                return
            }

            val currentAsr = asr
            when (source) {
                VoiceTurnSource.LOCAL_MICROPHONE -> {
                    recorder = recorderFactory()
                    activeRecorder = recorder
                    encoder = encoderFactory()
                    activeEncoder = encoder
                    recorder.recordPcmFrames { pcm ->
                        currentCoroutineContext().ensureActive()
                        val opus = encoder.encode(pcm)
                        if (opus != null && opus.isNotEmpty()) {
                            currentAsr.send(opus)
                        }
                    }
                    runCatching { recorder.close() }
                    activeRecorder = null
                    runCatching { encoder.close() }
                    activeEncoder = null
                }
                VoiceTurnSource.TONOLINK_BOARD -> {
                    if (boardChannel != null) {
                        for (opus in boardChannel) {
                            currentCoroutineContext().ensureActive()
                            currentAsr.send(opus)
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            updateState(epoch, VoiceTurnState.Recognizing(turnId))
            currentAsr.finish()
            val outcome = currentAsr.outcome()
            activeAsr = null

            val heard = when (outcome) {
                is CloudASRTranscript.Outcome.Text -> outcome.text
                CloudASRTranscript.Outcome.Silent -> {
                    updateState(epoch, VoiceTurnState.Idle)
                    return
                }
                is CloudASRTranscript.Outcome.Failed -> {
                    updateState(epoch, VoiceTurnState.Failed(turnId, "语音识别失败：${outcome.reason}"))
                    return
                }
                CloudASRTranscript.Outcome.Pending -> {
                    updateState(epoch, VoiceTurnState.Idle)
                    return
                }
            }

            currentCoroutineContext().ensureActive()
            updateState(epoch, VoiceTurnState.Thinking(turnId, heard))
            val reply = botGateway.submitAndAwaitReply(heard, turnId)
            currentCoroutineContext().ensureActive()

            val speakable = CloudVoiceSpeech.speakable(reply)
            if (speakable.isNotBlank()) {
                updateState(epoch, VoiceTurnState.Speaking(turnId, heard, reply))
                player = playerFactory()
                activePlayer = player
                credential = speakChunks(
                    chunks = CloudVoiceSpeech.chunks(speakable),
                    initialCredential = credential,
                    player = player,
                )
                player.drain()
            }
            updateState(epoch, VoiceTurnState.Idle)
        } catch (ce: CancellationException) {
            cancelled = true
            throw ce
        } catch (failure: Throwable) {
            updateState(epoch, VoiceTurnState.Failed(turnId, failure.message ?: "语音轮次异常终止"))
        } finally {
            withContext(NonCancellable) {
                runCatching { recorder?.close() }
                if (activeRecorder === recorder) activeRecorder = null
                runCatching { encoder?.close() }
                if (activeEncoder === encoder) activeEncoder = null
                if (asr != null && asr.outcomeIfComplete == null) {
                    runCatching { asr.cancel() }
                }
                if (activeAsr === asr) activeAsr = null
                if (cancelled) {
                    runCatching { player?.stopPlayback() }
                }
                runCatching { player?.close() }
                if (activePlayer === player) activePlayer = null
                if (boardChannel != null && boardAudioChannel === boardChannel) {
                    boardChannel.close()
                    boardAudioChannel = null
                    activeBoardTurnId = null
                }
                if (cancelled && turnEpoch.get() == epoch) {
                    _state.value = VoiceTurnState.Idle
                }
            }
        }
    }

    private suspend fun speakChunks(
        chunks: List<String>,
        initialCredential: String,
        player: VoiceAudioPlayer,
    ): String {
        var current = initialCredential
        for (chunk in chunks) {
            currentCoroutineContext().ensureActive()
            try {
                val client = ttsFactory.create(current)
                client.stream(chunk).collect { pcm ->
                    currentCoroutineContext().ensureActive()
                    player.playChunk(pcm)
                }
            } catch (failure: CloudVoiceException) {
                if (!failure.isCredentialExpired) throw failure
                val refreshed = credentials.invalidateAndRefresh(current)
                    ?: throw failure
                if (refreshed == current) throw failure
                current = refreshed
                val retryClient = ttsFactory.create(current)
                retryClient.stream(chunk).collect { pcm ->
                    currentCoroutineContext().ensureActive()
                    player.playChunk(pcm)
                }
            }
        }
        return current
    }

    private fun updateState(epoch: Long, next: VoiceTurnState) {
        if (turnEpoch.get() == epoch) {
            _state.value = next
        }
    }

    private fun nextTurnId(): UInt {
        while (true) {
            val raw = turnIdSeq.getAndIncrement()
            val candidate = raw.toUInt()
            if (candidate != 0u) return candidate
        }
    }

    public companion object {
        private const val BOARD_AUDIO_BUFFER_FRAMES: Int = 700
    }
}
