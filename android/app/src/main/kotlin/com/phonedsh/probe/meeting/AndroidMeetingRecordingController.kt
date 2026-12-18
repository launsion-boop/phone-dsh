// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Process-scoped Android controller orchestrating BLE Link recording, incremental Ogg Opus
// persistence, Whisper-compatible ASR upload (with chunking & retry), and structured summary generation.

package com.phonedsh.probe.meeting

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.phonedsh.domain.device.tonolink.meeting.AudioNotifyDemux
import com.phonedsh.domain.device.tonolink.meeting.AudioNotifyPacket
import com.phonedsh.domain.device.tonolink.meeting.FileDurableByteSink
import com.phonedsh.domain.device.tonolink.meeting.IncrementalOggOpusWriter
import com.phonedsh.domain.device.tonolink.meeting.LinkRecordingState
import com.phonedsh.domain.device.tonolink.meeting.MeetingAudioChunker
import com.phonedsh.domain.device.tonolink.meeting.MeetingAudioFrame
import com.phonedsh.domain.device.tonolink.meeting.MeetingCommand
import com.phonedsh.domain.device.tonolink.meeting.MeetingMark
import com.phonedsh.domain.device.tonolink.meeting.MeetingReceiverAction
import com.phonedsh.domain.device.tonolink.meeting.MeetingReceiverSnapshot
import com.phonedsh.domain.device.tonolink.meeting.MeetingReliableReceiver
import com.phonedsh.domain.device.tonolink.meeting.MeetingRepository
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionRecord
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.domain.device.tonolink.meeting.MeetingStatusEvent
import com.phonedsh.domain.device.tonolink.meeting.MeetingStatusLine
import com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder
import com.phonedsh.domain.device.tonolink.meeting.MeetingTranscript
import com.phonedsh.domain.device.tonolink.meeting.MeetingTranscriptSegment
import com.phonedsh.meeting.AsrAudioChunk
import com.phonedsh.meeting.MeetingSummaryLlmClient
import com.phonedsh.meeting.MeetingUsbTcpTransport
import com.phonedsh.meeting.SummaryLlmConfig
import com.phonedsh.meeting.WhisperAsrConfig
import com.phonedsh.meeting.WhisperCompatibleAsrClient
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.ui.surface.LiveCaptionDirection
import com.phonedsh.ui.surface.LiveVoiceCaptionHub
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

public data class MeetingPipelineConfig(
    public val asrEndpointUrl: String = "",
    public val asrApiKey: String = "",
    public val asrModel: String = "whisper-1",
    public val asrLanguage: String = "zh",
    public val summaryEndpointUrl: String = "",
    public val summaryApiKey: String = "",
    public val summaryModel: String = "",
)

public data class MeetingDetailUiState(
    public val session: MeetingSessionRecord,
    public val transcript: MeetingTranscript? = null,
    public val summaryMarkdown: String? = null,
    public val audioFile: File,
    public val isProcessing: Boolean = false,
    public val statusNotice: String? = null,
)

public enum class MeetingAudioSourceKind {
    PHONE_MIC,
    LINK_HARDWARE,
}

public data class MeetingAudioSource(
    public val id: String,
    public val kind: MeetingAudioSourceKind,
    public val nameZh: String,
    public val nameEn: String,
    public val isAvailable: Boolean = true,
) {
    public fun label(languageId: String?): String =
        com.phonedsh.ui.UiStrings.settingsNativeText(languageId, nameZh, nameEn)

    public companion object {
        public const val PHONE_MIC_ID: String = "phone-builtin-mic"
        public const val LINK_HARDWARE_ID: String = "tonolink-ble"

        public fun phoneMic(): MeetingAudioSource = MeetingAudioSource(
            id = PHONE_MIC_ID,
            kind = MeetingAudioSourceKind.PHONE_MIC,
            nameZh = "手机内置麦克风",
            nameEn = "Built-in Microphone",
            isAvailable = true,
        )

        public fun linkHardware(deviceName: String, connected: Boolean): MeetingAudioSource {
            val clean = deviceName.trim().ifEmpty { "小智 Link" }
            return MeetingAudioSource(
                id = LINK_HARDWARE_ID,
                kind = MeetingAudioSourceKind.LINK_HARDWARE,
                nameZh = clean,
                nameEn = clean,
                isAvailable = connected,
            )
        }
    }
}

public data class MeetingUiState(
    public val ble: TonoLinkBleState = TonoLinkBleState(),
    public val selectedSource: MeetingAudioSource = MeetingAudioSource.phoneMic(),
    public val availableSources: List<MeetingAudioSource> = listOf(MeetingAudioSource.phoneMic()),
    public val activeSource: MeetingAudioSource? = null,
    public val activeRecording: MeetingReceiverSnapshot? = null,
    public val activeFolderName: String? = null,
    public val liveAmplitude: Float = 0f,
    public val linkRecState: LinkRecordingState = LinkRecordingState.IDLE,
    public val linkRecId: Long = 0L,
    public val linkRecBuf: Int = 0,
    public val sessions: List<MeetingSessionRecord> = emptyList(),
    public val summaryPreviews: Map<String, String> = emptyMap(),
    public val selectedDetail: MeetingDetailUiState? = null,
    public val pipelineConfig: MeetingPipelineConfig = MeetingPipelineConfig(),
    public val notice: String? = null,
    public val recentLogs: List<String> = emptyList(),
) {
    public val canStartRecording: Boolean
        get() = activeRecording?.takeIf { !it.finalized } == null &&
            (selectedSource.kind == MeetingAudioSourceKind.PHONE_MIC || ble.phase == TonoLinkBlePhase.READY)
}

/**
 * Coordinates the full Android meeting recording lifecycle:
 * BLE Link (`5DBD66EC-...`) <-> [MeetingReliableReceiver] <-> `audio.opus` + `session.json`
 * -> [MeetingAudioChunker] -> [WhisperCompatibleAsrClient] -> `transcript.json`
 * -> [MeetingSummaryLlmClient] / [MeetingSummaryBuilder] -> `summary.md`.
 */
public class AndroidMeetingRecordingController private constructor(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val secureStore: SecureStore by lazy { AndroidSecureStore(appContext) }
    private val configStore: MeetingPipelineConfigStore by lazy { MeetingPipelineConfigStore(prefs, secureStore) }
    private val receiverLock = Any()

    public val repository: MeetingRepository by lazy { MeetingRepository(File(appContext.filesDir, "Documents")) }
    public val bleClient: TonoLinkMeetingBleClient = TonoLinkMeetingBleClient(appContext)
    public val audioPlayer: AndroidMeetingAudioPlayer = AndroidMeetingAudioPlayer(scope)

    private val asrClient = WhisperCompatibleAsrClient()
    private val summaryClient = MeetingSummaryLlmClient()

    private val _state = MutableStateFlow(MeetingUiState())
    public val state: StateFlow<MeetingUiState> = _state.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            val config = configStore.load()
            val sessions = repository.listSessions()
            val previews = loadSummaryPreviews(sessions)
            _state.update { current ->
                current.copy(
                    pipelineConfig = config,
                    sessions = if (current.sessions.isEmpty()) sessions else current.sessions,
                    summaryPreviews = if (current.summaryPreviews.isEmpty()) previews else current.summaryPreviews,
                )
            }
        }
    }

    private data class PhoneMicSession(
        val recId: UInt,
        val record: MeetingSessionRecord,
        var state: MeetingSessionState,
        var resumeElapsedMs: Long,
        var accumulatedMs: Long,
        val marks: MutableList<MeetingMark> = mutableListOf(),
        var lastPersistMs: Long = 0L,
    )

    private val phoneMicRecorder = AndroidPhoneMicRecorder(appContext)
    private var activePhoneMicSession: PhoneMicSession? = null
    private var phoneMicTickerJob: Job? = null

    private var activeReceiver: MeetingReliableReceiver? = null
    private var activeRecord: MeetingSessionRecord? = null
    private var activeWriter: IncrementalOggOpusWriter? = null
    private var usbTransport: MeetingUsbTcpTransport? = null
    private var usbTransportJob: Job? = null
    private var hadActiveLiveCaption = false
    private var gapTickerJob: Job? = null
    private var disconnectAutoEndJob: Job? = null
    private val logs = ArrayDeque<String>(24)

    /** Optional hook to forward legacy `listen` audio packets to a voice turn host. */
    @Volatile
    public var onLegacyListenPacket: ((ByteArray) -> Unit)? = null

    /** Optional hook to forward `0xCA 0x11` call audio packets without disturbing meeting capture. */
    @Volatile
    public var onCallAudioPacket: ((ByteArray) -> Unit)? = null

    init {
        bleClient.setListener(
            object : TonoLinkMeetingBleListener {
                override fun onConnected(deviceName: String, isReconnect: Boolean) {
                    disconnectAutoEndJob?.cancel()
                    disconnectAutoEndJob = null
                    appendLog("BLE 已就绪：$deviceName${if (isReconnect) "（重连）" else ""}")
                    if (isReconnect) {
                        val actions = synchronized(receiverLock) { activeReceiver?.onReconnected().orEmpty() }
                        dispatchActions(actions)
                    } else {
                        // Query current board recording status immediately on fresh connect.
                        val seq = bleClient.nextCommandSeq()
                        bleClient.enqueueCommand(MeetingCommand.recInfo(seq))
                    }
                    syncActiveSnapshot()
                }

                override fun onDisconnected(reason: String) {
                    appendLog("BLE 已断开：$reason")
                    syncActiveSnapshot()
                    scheduleDisconnectAutoFinalize()
                }

                override fun onStatusLine(parsed: MeetingStatusLine, rawLine: String) {
                    handleStatusLine(parsed, rawLine)
                }

                override fun onMeetingAudioFrame(frame: MeetingAudioFrame) {
                    handleMeetingAudioFrame(frame)
                }

                override fun onInvalidMeetingFrame(raw: ByteArray) {
                    appendLog("丢弃 CRC 校验失败的会议帧 (${raw.size} B)")
                }

                override fun onCallAudioPacket(raw: ByteArray) {
                    onCallAudioPacket?.invoke(raw)
                }

                override fun onLegacyListenPacket(raw: ByteArray) {
                    onLegacyListenPacket?.invoke(raw)
                }
            },
        )

        scope.launch {
            bleClient.state.collect { bleState ->
                _state.update { current ->
                    val sources = buildAvailableSources(bleState)
                    val refreshedSelected = sources.firstOrNull { it.id == current.selectedSource.id }
                        ?: MeetingAudioSource.phoneMic()
                    current.copy(
                        ble = bleState,
                        availableSources = sources,
                        selectedSource = refreshedSelected,
                    )
                }
            }
        }
    }

    public fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    public fun selectAudioSource(sourceId: String) {
        if (_state.value.activeRecording?.takeIf { !it.finalized } != null) return
        _state.update { current ->
            val target = current.availableSources.firstOrNull { it.id == sourceId }
                ?: MeetingAudioSource.phoneMic()
            current.copy(selectedSource = target)
        }
    }

    public fun refreshAudioSources() {
        _state.update { current ->
            val sources = buildAvailableSources(current.ble)
            val refreshedSelected = sources.firstOrNull { it.id == current.selectedSource.id }
                ?: MeetingAudioSource.phoneMic()
            current.copy(
                availableSources = sources,
                selectedSource = refreshedSelected,
            )
        }
    }

    private fun buildAvailableSources(bleState: TonoLinkBleState): List<MeetingAudioSource> {
        val list = mutableListOf(MeetingAudioSource.phoneMic())
        if (bleState.phase == TonoLinkBlePhase.READY || bleState.deviceName.isNotBlank()) {
            list.add(
                MeetingAudioSource.linkHardware(
                    deviceName = bleState.deviceName,
                    connected = bleState.phase == TonoLinkBlePhase.READY,
                ),
            )
        }
        return list
    }

    public fun scanAndConnectLink() {
        bleClient.scanAndConnect()
    }

    public fun rememberBoardAddress(bleName: String, address: String) {
        val key = bleName.trim().lowercase()
        val addr = address.trim()
        if (key.isEmpty() || addr.isEmpty()) return
        prefs.edit().putString(BOARD_ADDR_PREFIX + key, addr).apply()
    }

    public fun rememberedBoardAddress(bleName: String): String? {
        val key = bleName.trim().lowercase()
        if (key.isEmpty()) return null
        return prefs.getString(BOARD_ADDR_PREFIX + key, null)?.takeIf { it.isNotBlank() }
    }

    public fun forgetBoard(bleName: String) {
        val key = bleName.trim().lowercase()
        if (key.isEmpty()) return
        prefs.edit().remove(BOARD_ADDR_PREFIX + key).apply()
        if (bleClient.state.value.deviceName.trim().equals(bleName.trim(), ignoreCase = true)) {
            bleClient.disconnect("已移除该小智 Link 设备")
        }
    }

    public fun reconnectBoundBoard(bleName: String): Boolean {
        val addr = rememberedBoardAddress(bleName)
        return bleClient.reconnectBoundBoard(targetName = bleName, targetAddress = addr)
    }

    public fun connectToBluetoothDevice(device: BluetoothDevice, deviceName: String?) {
        if (!deviceName.isNullOrBlank() && device.address.isNotBlank()) {
            rememberBoardAddress(deviceName, device.address)
        }
        bleClient.connectDevice(device, deviceName)
    }

    public fun disconnectLink() {
        detachUsbHighSpeedChannel()
        bleClient.disconnect()
    }

    /**
     * Attaches the optional USB NCM `:8768` high-speed audio stream (`kind=5` meeting frames)
     * authenticated with a 32-hex board token.
     */
    public fun attachUsbHighSpeedChannel(
        token32Hex: String,
        host: String = DEFAULT_USB_HOST,
    ) {
        detachUsbHighSpeedChannel()
        val transport = MeetingUsbTcpTransport(host = host)
        usbTransport = transport
        usbTransportJob = scope.launch {
            runCatching {
                transport.connectAndStream(
                    token32Hex = token32Hex.trim(),
                    scope = scope,
                    onMeetingAudioPayload = { payload ->
                        when (val packet = AudioNotifyDemux.demux(payload)) {
                            is AudioNotifyPacket.Meeting -> handleMeetingAudioFrame(packet.frame)
                            is AudioNotifyPacket.InvalidMeeting -> appendLog("丢弃 USB CRC 校验失败的会议帧 (${payload.size} B)")
                            is AudioNotifyPacket.Call -> onCallAudioPacket?.invoke(packet.raw)
                            is AudioNotifyPacket.Listen -> onLegacyListenPacket?.invoke(packet.raw)
                        }
                    },
                    onDisconnected = { err ->
                        if (err != null) {
                            appendLog("USB 高速音频通道已断开：${err.message ?: err.javaClass.simpleName}")
                        }
                    },
                )
            }.onFailure { err ->
                appendLog("USB 高速通道未连接（${err.message ?: err.javaClass.simpleName}），继续使用 BLE 音频")
            }
        }
    }

    public fun detachUsbHighSpeedChannel() {
        usbTransportJob?.cancel()
        usbTransportJob = null
        usbTransport?.close()
        usbTransport = null
    }

    public fun startRecording(recId: UInt? = null) {
        if (_state.value.activeRecording?.takeIf { !it.finalized } != null) return
        val source = _state.value.selectedSource
        if (source.kind == MeetingAudioSourceKind.PHONE_MIC) {
            startPhoneMicRecording()
            return
        }
        if (!bleClient.isReady()) {
            setNotice("请先连接小智 Link 硬件，或切换为「手机内置麦克风」")
            return
        }
        val seq = bleClient.nextCommandSeq()
        val ok = bleClient.enqueueCommand(MeetingCommand.recStart(seq, recId))
        appendLog("发送 rec_start${recId?.let { " $it" } ?: ""} (seq=$seq) -> ${if (ok) "已入队" else "失败"}")
    }

    private fun startPhoneMicRecording() {
        if (!hasMicPermission()) {
            setNotice("请先授予麦克风权限后再开始录音")
            return
        }
        val recId = Random.nextInt(100_000, Int.MAX_VALUE).toUInt()
        val record = repository.createMeetingFolder(recId = recId.toLong(), deviceId = "phone-mic")
        val audioFile = repository.audioFile(record.folderName)
        try {
            phoneMicRecorder.start(audioFile)
        } catch (err: Throwable) {
            repository.deleteMeeting(record.folderName)
            setNotice("启动手机麦克风失败：${err.message ?: err.javaClass.simpleName}")
            appendLog("启动手机麦克风失败：${err.message ?: err.javaClass.simpleName}")
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val session = PhoneMicSession(
            recId = recId,
            record = record,
            state = MeetingSessionState.RECORDING,
            resumeElapsedMs = nowElapsed,
            accumulatedMs = 0L,
            lastPersistMs = nowElapsed,
        )
        synchronized(receiverLock) {
            activePhoneMicSession = session
        }
        _state.update { it.copy(activeSource = MeetingAudioSource.phoneMic(), notice = null) }
        appendLog("已开始使用手机内置麦克风录音：${record.folderName}")
        syncActiveSnapshot()
        refreshSessions()
        startPhoneMicTicker()
    }

    private fun startPhoneMicTicker() {
        phoneMicTickerJob?.cancel()
        phoneMicTickerJob = scope.launch {
            while (isActive) {
                delay(120L)
                val nowElapsed = SystemClock.elapsedRealtime()
                val amp = phoneMicRecorder.pollAmplitudeNormalized()
                val shouldContinue = synchronized(receiverLock) {
                    val session = activePhoneMicSession ?: return@synchronized false
                    val elapsed = currentPhoneMicDurationMsLocked(session, nowElapsed)
                    if (nowElapsed - session.lastPersistMs >= 3_000L) {
                        session.lastPersistMs = nowElapsed
                        persistPhoneMicSessionLocked(session, elapsed, finalized = false)
                    }
                    true
                }
                if (!shouldContinue) break
                syncActiveSnapshot(amplitude = amp)
            }
        }
    }

    private fun currentPhoneMicDurationMsLocked(session: PhoneMicSession, nowElapsed: Long): Long =
        if (session.state == MeetingSessionState.RECORDING) {
            session.accumulatedMs + (nowElapsed - session.resumeElapsedMs).coerceAtLeast(0L)
        } else {
            session.accumulatedMs
        }

    private fun persistPhoneMicSessionLocked(
        session: PhoneMicSession,
        durationMs: Long,
        finalized: Boolean,
    ): MeetingSessionRecord {
        val approxFrames = (durationMs / 20L).coerceAtLeast(0L)
        val updated = session.record.copy(
            durationMs = durationMs,
            totalFrames = approxFrames,
            droppedFrames = 0L,
            marks = session.marks.toList(),
            state = if (finalized) MeetingSessionState.FINALIZING else session.state,
            endedAt = if (finalized) {
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.now().atZone(ZoneId.systemDefault()))
            } else {
                session.record.endedAt
            },
        )
        runCatching { repository.saveSession(updated) }
        return updated
    }

    public fun pauseRecording() {
        val phoneSession = synchronized(receiverLock) { activePhoneMicSession }
        if (phoneSession != null) {
            runCatching { phoneMicRecorder.pause() }
            synchronized(receiverLock) {
                val s = activePhoneMicSession ?: return@synchronized
                if (s.state == MeetingSessionState.RECORDING) {
                    val now = SystemClock.elapsedRealtime()
                    s.accumulatedMs = currentPhoneMicDurationMsLocked(s, now)
                    s.state = MeetingSessionState.PAUSED
                    persistPhoneMicSessionLocked(s, s.accumulatedMs, finalized = false)
                }
            }
            syncActiveSnapshot(amplitude = 0f)
            return
        }
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recPause(seq, targetId))
        appendLog("发送 rec_pause $targetId (seq=$seq)")
    }

    public fun resumeRecording() {
        val phoneSession = synchronized(receiverLock) { activePhoneMicSession }
        if (phoneSession != null) {
            runCatching { phoneMicRecorder.resume() }
            synchronized(receiverLock) {
                val s = activePhoneMicSession ?: return@synchronized
                if (s.state == MeetingSessionState.PAUSED || s.state == MeetingSessionState.PAUSED_BY_CALL) {
                    s.resumeElapsedMs = SystemClock.elapsedRealtime()
                    s.state = MeetingSessionState.RECORDING
                    persistPhoneMicSessionLocked(s, s.accumulatedMs, finalized = false)
                }
            }
            syncActiveSnapshot()
            return
        }
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recResume(seq, targetId))
        appendLog("发送 rec_resume $targetId (seq=$seq)")
    }

    public fun addMark() {
        val phoneSession = synchronized(receiverLock) { activePhoneMicSession }
        if (phoneSession != null) {
            synchronized(receiverLock) {
                val s = activePhoneMicSession ?: return@synchronized
                val now = SystemClock.elapsedRealtime()
                val durationMs = currentPhoneMicDurationMsLocked(s, now)
                val wall = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.now().atZone(ZoneId.systemDefault()))
                s.marks.add(
                    MeetingMark(
                        seq = (durationMs / 20L).coerceAtLeast(0L),
                        tsMs = durationMs,
                        wallTime = wall,
                    ),
                )
                persistPhoneMicSessionLocked(s, durationMs, finalized = false)
            }
            syncActiveSnapshot()
            return
        }
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recMark(seq, targetId))
        appendLog("发送 rec_mark $targetId (seq=$seq)")
    }

    public fun stopRecording() {
        val hasPhoneMic = synchronized(receiverLock) { activePhoneMicSession != null }
        if (hasPhoneMic) {
            stopPhoneMicRecording()
            return
        }
        disconnectAutoEndJob?.cancel()
        disconnectAutoEndJob = null
        if (!bleClient.isReady()) {
            finalizeActiveRecordingLocally("设备已断开，已本地保存并结束录音")
            return
        }
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        val ok = bleClient.enqueueCommand(MeetingCommand.recStop(seq, targetId))
        appendLog("发送 rec_stop $targetId (seq=$seq) -> ${if (ok) "已入队" else "失败"}")
        if (!ok) {
            finalizeActiveRecordingLocally("无法发送停止指令，已本地保存并结束录音")
        }
    }

    private fun stopPhoneMicRecording() {
        phoneMicTickerJob?.cancel()
        phoneMicTickerJob = null
        phoneMicRecorder.stop()
        val folderName = synchronized(receiverLock) {
            val s = activePhoneMicSession ?: return@synchronized null
            val durationMs = currentPhoneMicDurationMsLocked(s, SystemClock.elapsedRealtime())
            persistPhoneMicSessionLocked(s, durationMs, finalized = true)
            activePhoneMicSession = null
            s.record.folderName
        }
        _state.update { it.copy(activeSource = null, liveAmplitude = 0f) }
        syncActiveSnapshot(amplitude = 0f)
        if (folderName != null) {
            onRecordingFinalized(folderName, speechFlags = emptyList())
        }
    }

    private fun scheduleDisconnectAutoFinalize() {
        val hasActive = synchronized(receiverLock) { activeReceiver != null }
        if (!hasActive || disconnectAutoEndJob != null) return
        setNotice("设备已断开，若 10 秒内未重连将自动结束录音并转写…")
        disconnectAutoEndJob = scope.launch {
            delay(10_000L)
            disconnectAutoEndJob = null
            if (!bleClient.isReady()) {
                finalizeActiveRecordingLocally("设备已断开，已自动结束录音并保存")
            }
        }
    }

    private fun finalizeActiveRecordingLocally(reason: String) {
        var finalizedFolder: String? = null
        var speechFlags: List<Boolean> = emptyList()
        synchronized(receiverLock) {
            val rec = activeReceiver ?: return
            rec.finalizeLocally()
            persistActiveRecordLocked(rec.snapshot())
            finalizedFolder = activeRecord?.folderName
            speechFlags = rec.speechTimeline()
            clearActiveReceiverLocked()
        }
        syncActiveSnapshot()
        setNotice(reason)
        appendLog(reason)
        val folder = finalizedFolder
        if (folder != null) {
            onRecordingFinalized(folder, speechFlags)
        }
    }

    public fun refreshSessions() {
        scope.launch(Dispatchers.IO) {
            val list = repository.listSessions()
            val previews = loadSummaryPreviews(list)
            _state.update { it.copy(sessions = list, summaryPreviews = previews) }
        }
    }

    private fun loadSummaryPreviews(sessions: List<MeetingSessionRecord>): Map<String, String> {
        val result = LinkedHashMap<String, String>(sessions.size)
        for (session in sessions) {
            val md = repository.loadSummary(session.folderName)
            val quote = extractSummaryQuote(md)
            if (quote != null) {
                result[session.folderName] = quote
            }
        }
        return result
    }

    private fun extractSummaryQuote(markdown: String?): String? {
        if (markdown.isNullOrBlank()) return null
        for (rawLine in markdown.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("|") || line.startsWith("---")) continue
            val stripped = line
                .removePrefix("- ")
                .removePrefix("* ")
                .replace("**", "")
                .trim()
            if (stripped.startsWith("时间：") || stripped.startsWith("时长：") || stripped.startsWith("语言：")) continue
            val clean = stripped.removePrefix("一句话摘要：").trim()
            if (clean.length >= 6) return clean.take(120)
        }
        return null
    }

    public fun openMeetingDetail(folderName: String) {
        val session = repository.loadSession(folderName) ?: return
        val detail = MeetingDetailUiState(
            session = session,
            transcript = repository.loadTranscript(folderName),
            summaryMarkdown = repository.loadSummary(folderName),
            audioFile = repository.audioFile(folderName),
            isProcessing = session.state == MeetingSessionState.TRANSCRIBING ||
                session.state == MeetingSessionState.SUMMARIZING,
        )
        _state.value = _state.value.copy(selectedDetail = detail)
    }

    public fun closeMeetingDetail() {
        audioPlayer.stop()
        _state.value = _state.value.copy(selectedDetail = null)
    }

    public fun deleteMeeting(folderName: String) {
        if (_state.value.selectedDetail?.session?.folderName == folderName) {
            closeMeetingDetail()
        }
        repository.deleteMeeting(folderName)
        refreshSessions()
    }

    public fun savePipelineConfig(config: MeetingPipelineConfig) {
        val normalized = MeetingPipelineConfig(
            asrEndpointUrl = config.asrEndpointUrl.trim(),
            asrApiKey = config.asrApiKey.trim(),
            asrModel = config.asrModel.trim().ifEmpty { MeetingPipelineConfigStore.DEFAULT_ASR_MODEL },
            asrLanguage = config.asrLanguage.trim().ifEmpty { MeetingPipelineConfigStore.DEFAULT_ASR_LANG },
            summaryEndpointUrl = config.summaryEndpointUrl.trim(),
            summaryApiKey = config.summaryApiKey.trim(),
            summaryModel = config.summaryModel.trim(),
        )
        _state.update { it.copy(pipelineConfig = normalized, notice = "已保存转写与纪要配置") }
        scope.launch(Dispatchers.IO) {
            runCatching { configStore.save(normalized) }
                .onFailure {
                    _state.update { current -> current.copy(notice = "保存安全密钥失败，请重试") }
                }
        }
    }

    public fun clearNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    /** Retries ASR transcription + summary generation for an existing saved meeting (`transcribing_failed`, §6.3). */
    public fun retryTranscription(folderName: String) {
        scope.launch {
            runPostRecordingPipeline(folderName, speechFlags = emptyList())
        }
    }

    /** Regenerates `summary.md` from an already-saved `transcript.json`. */
    public fun regenerateSummary(folderName: String) {
        scope.launch {
            runSummaryStage(folderName)
        }
    }

    /** Renames a diarized speaker across all segments in `transcript.json`. */
    public fun renameSpeaker(folderName: String, fromSpeaker: String, toSpeaker: String) {
        val clean = toSpeaker.trim()
        if (clean.isEmpty() || clean == fromSpeaker) return
        val transcript = repository.loadTranscript(folderName) ?: return
        var changed = false
        val updated = transcript.copy(
            segments = transcript.segments.map { seg ->
                if (seg.speaker == fromSpeaker) {
                    changed = true
                    seg.copy(speaker = clean)
                } else {
                    seg
                }
            },
        )
        if (!changed) return
        repository.saveTranscript(folderName, updated)
        val currentDetail = _state.value.selectedDetail
        if (currentDetail != null && currentDetail.session.folderName == folderName) {
            _state.value = _state.value.copy(
                selectedDetail = currentDetail.copy(
                    transcript = updated,
                    statusNotice = "已将「$fromSpeaker」更名为「$clean」，可点击「重新生成纪要」同步人名",
                ),
            )
        }
    }

    private fun currentTargetRecId(): UInt =
        synchronized(receiverLock) { activeReceiver?.recId } ?: _state.value.linkRecId.toUInt()

    private fun findCompletedMeeting(recId: UInt): MeetingSessionRecord? {
        val currentDevice = _state.value.ble.deviceName.trim()
        val sessions = repository.listSessions()
        return sessions.firstOrNull { item ->
            if (item.recId != recId.toLong()) return@firstOrNull false
            val isFinished = when (item.state) {
                MeetingSessionState.RECORDING,
                MeetingSessionState.PAUSED,
                MeetingSessionState.PAUSED_BY_CALL,
                MeetingSessionState.FINALIZING -> false
                else -> true
            }
            if (!isFinished) return@firstOrNull false
            if (currentDevice.isNotEmpty() && item.deviceId.isNotEmpty()) {
                item.deviceId.equals(currentDevice, ignoreCase = true)
            } else {
                true
            }
        }
    }

    private fun handleStatusLine(parsed: MeetingStatusLine, rawLine: String) {
        when (parsed) {
            is MeetingStatusLine.Ack -> {
                if (!parsed.ack.ok) {
                    val err = parsed.ack.errorWire ?: "error"
                    appendLog("命令 #${parsed.ack.seq} 失败：$err")
                    setNotice("Link 命令失败：$err")
                }
            }

            is MeetingStatusLine.Heartbeat -> {
                val hb = parsed.heartbeat
                _state.value = _state.value.copy(
                    linkRecState = hb.recState,
                    linkRecId = hb.recId.toLong(),
                    linkRecBuf = hb.recBuf.toInt(),
                )
                val actions = synchronized(receiverLock) {
                    activeReceiver?.onHeartbeat(hb).orEmpty()
                }
                dispatchActions(actions)
                if (actions.isEmpty() && hb.recBuf > 0u && hb.recId != 0u && activeReceiver == null) {
                    val saved = if (hb.recState == LinkRecordingState.IDLE) {
                        findCompletedMeeting(hb.recId)
                    } else {
                        null
                    }
                    if (saved != null && saved.totalFrames > 0L) {
                        val lastSeq = (saved.totalFrames - 1L).coerceAtLeast(0L).toUInt()
                        val seq = bleClient.nextCommandSeq()
                        bleClient.enqueueCommand(MeetingCommand.recAck(seq, hb.recId, lastSeq))
                    } else {
                        val seq = bleClient.nextCommandSeq()
                        bleClient.enqueueCommand(MeetingCommand.recInfo(seq))
                    }
                }
                syncActiveSnapshot()
            }

            is MeetingStatusLine.Event -> {
                val ev = parsed.event
                appendLog("事件：$rawLine")
                if (ev is MeetingStatusEvent.RecStart) {
                    ensureReceiverSession(ev.recId)
                }
                if (activeReceiver == null && ev is MeetingStatusEvent.RecInfo && ev.recId != 0u && ev.state == LinkRecordingState.IDLE) {
                    val saved = findCompletedMeeting(ev.recId)
                    if (saved != null && saved.totalFrames > 0L) {
                        val ackSeq = ev.newest ?: (saved.totalFrames - 1L).coerceAtLeast(0L).toUInt()
                        val seq = bleClient.nextCommandSeq()
                        bleClient.enqueueCommand(MeetingCommand.recAck(seq, ev.recId, ackSeq))
                        appendLog("跳过已落盘的旧录音 rec_id=${ev.recId}，已发送 rec_ack 清理板端残留缓存")
                        return
                    }
                }
                val actions: List<MeetingReceiverAction>
                val finalizedFolder: String?
                val speechFlags: List<Boolean>
                synchronized(receiverLock) {
                    if (activeReceiver == null && ev.recId != 0u && ev !is MeetingStatusEvent.RecEnd) {
                        ensureReceiverSessionLocked(ev.recId)
                    }
                    val rec = activeReceiver
                    if (rec != null && rec.recId == ev.recId) {
                        val wasFinalized = rec.snapshot().finalized
                        actions = rec.onStatusEvent(ev)
                        persistActiveRecordLocked(rec.snapshot())
                        val snap = rec.snapshot()
                        if (!wasFinalized && snap.finalized) {
                            finalizedFolder = activeRecord?.folderName
                            speechFlags = rec.speechTimeline()
                            clearActiveReceiverLocked()
                        } else {
                            finalizedFolder = null
                            speechFlags = emptyList()
                        }
                    } else {
                        actions = emptyList()
                        finalizedFolder = null
                        speechFlags = emptyList()
                    }
                }
                dispatchActions(actions)
                syncActiveSnapshot()
                if (finalizedFolder != null) {
                    onRecordingFinalized(finalizedFolder, speechFlags)
                }
            }

            is MeetingStatusLine.Other -> Unit
        }
    }

    private fun handleMeetingAudioFrame(frame: MeetingAudioFrame) {
        val actions: List<MeetingReceiverAction>
        val finalizedFolder: String?
        val speechFlags: List<Boolean>
        synchronized(receiverLock) {
            if (activeReceiver == null && frame.recId != 0u) {
                ensureReceiverSessionLocked(frame.recId)
            }
            val rec = activeReceiver ?: return
            if (rec.recId != frame.recId) return
            val wasFinalized = rec.snapshot().finalized
            actions = rec.onAudioFrame(frame)
            val snap = rec.snapshot()
            if (snap.receivedFrames % 20L == 0L || snap.finalized || frame.isMark) {
                persistActiveRecordLocked(snap)
            }
            if (!wasFinalized && snap.finalized) {
                finalizedFolder = activeRecord?.folderName
                speechFlags = rec.speechTimeline()
                clearActiveReceiverLocked()
            } else {
                finalizedFolder = null
                speechFlags = emptyList()
            }
        }
        dispatchActions(actions)
        syncActiveSnapshot()
        if (finalizedFolder != null) {
            onRecordingFinalized(finalizedFolder, speechFlags)
        }
    }

    private fun ensureReceiverSession(recId: UInt) {
        synchronized(receiverLock) {
            ensureReceiverSessionLocked(recId)
        }
        startGapTicker()
        refreshSessions()
    }

    private fun ensureReceiverSessionLocked(recId: UInt) {
        val current = activeReceiver
        if (current != null && current.recId == recId && !current.snapshot().finalized) return
        clearActiveReceiverLocked()
        val deviceLabel = _state.value.ble.deviceName.ifBlank { "PhoneAgent" }
        val record = repository.createMeetingFolder(recId = recId.toLong(), deviceId = deviceLabel)
        val audioFile = repository.audioFile(record.folderName)
        val writer = IncrementalOggOpusWriter(FileDurableByteSink(audioFile))
        val receiver = MeetingReliableReceiver(
            recId = recId,
            writer = writer,
            nextCmdSeq = { bleClient.nextCommandSeq() },
            clockMs = { SystemClock.elapsedRealtime() },
            wallClockIso = { DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.now().atZone(ZoneId.systemDefault())) },
        )
        activeRecord = record
        activeWriter = writer
        activeReceiver = receiver
    }

    private fun persistActiveRecordLocked(snap: MeetingReceiverSnapshot) {
        val record = activeRecord ?: return
        val updated = record.copy(
            durationMs = snap.durationMs,
            totalFrames = snap.expectedSeq,
            droppedFrames = snap.droppedFrames,
            marks = snap.marks,
            state = snap.state,
            endedAt = if (snap.finalized) {
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.now().atZone(ZoneId.systemDefault()))
            } else {
                record.endedAt
            },
        )
        activeRecord = updated
        runCatching { repository.saveSession(updated) }
    }

    private fun clearActiveReceiverLocked() {
        activeReceiver = null
        activeWriter = null
        activeRecord = null
    }

    private fun startGapTicker() {
        gapTickerJob?.cancel()
        gapTickerJob = scope.launch {
            while (isActive) {
                delay(100L)
                val actions = synchronized(receiverLock) {
                    val rec = activeReceiver ?: return@synchronized null
                    rec.onTick(SystemClock.elapsedRealtime())
                } ?: break
                if (actions.isNotEmpty()) {
                    dispatchActions(actions)
                    syncActiveSnapshot()
                }
            }
        }
    }

    private fun dispatchActions(actions: List<MeetingReceiverAction>) {
        for (action in actions) {
            when (action) {
                is MeetingReceiverAction.SendCommand -> {
                    bleClient.enqueueCommand(action.wireBytes)
                }
            }
        }
    }

    private fun onRecordingFinalized(folderName: String, speechFlags: List<Boolean>) {
        gapTickerJob?.cancel()
        gapTickerJob = null
        detachUsbHighSpeedChannel()
        LiveVoiceCaptionHub.endLiveStream()
        hadActiveLiveCaption = false
        appendLog("录音已完成落盘：$folderName，进入转写与纪要流程")
        refreshSessions()
        openMeetingDetail(folderName)
        scope.launch {
            runPostRecordingPipeline(folderName, speechFlags)
        }
    }

    private suspend fun runPostRecordingPipeline(folderName: String, speechFlags: List<Boolean>) {
        val session = repository.loadSession(folderName) ?: return
        val audioFile = repository.audioFile(folderName)
        val config = _state.value.pipelineConfig

        if (!audioFile.isFile || audioFile.length() == 0L) {
            val failed = session.copy(
                state = MeetingSessionState.TRANSCRIBING_FAILED,
                errorMessage = "本地音频文件不存在或为空",
            )
            repository.saveSession(failed)
            refreshSessionsAndDetail(folderName, statusNotice = failed.errorMessage)
            return
        }

        if (config.asrEndpointUrl.isBlank()) {
            val failed = session.copy(
                state = MeetingSessionState.TRANSCRIBING_FAILED,
                errorMessage = "未配置 ASR 服务器地址，点击右上角「配置」填写 Whisper 兼容接口后可一键重试",
            )
            repository.saveSession(failed)
            refreshSessionsAndDetail(folderName, statusNotice = failed.errorMessage)
            return
        }

        val transcribing = session.copy(state = MeetingSessionState.TRANSCRIBING, errorMessage = null)
        repository.saveSession(transcribing)
        refreshSessionsAndDetail(folderName, statusNotice = "正在切片并上传音频转写…")

        val transcriptResult = withContext(Dispatchers.IO) {
            runCatching {
                val rawBytes = audioFile.readBytes()
                val isOgg = rawBytes.size >= 4 &&
                    rawBytes[0] == 'O'.code.toByte() &&
                    rawBytes[1] == 'g'.code.toByte() &&
                    rawBytes[2] == 'g'.code.toByte() &&
                    rawBytes[3] == 'S'.code.toByte()
                val chunks = if (isOgg) {
                    val slices = MeetingAudioChunker.chunkIfNeeded(rawBytes, speechFlags = speechFlags)
                    slices.map { slice ->
                        AsrAudioChunk(
                            bytes = slice.bytes,
                            startOffsetMs = slice.startOffsetMs,
                            fileName = if (slices.size == 1) "audio.opus" else "audio_part_${slice.index}.opus",
                        )
                    }
                } else {
                    listOf(
                        AsrAudioChunk(
                            bytes = rawBytes,
                            startOffsetMs = 0L,
                            fileName = "audio.m4a",
                        ),
                    )
                }
                val netResult = asrClient.transcribeChunks(
                    chunks = chunks,
                    config = WhisperAsrConfig(
                        endpointUrl = config.asrEndpointUrl,
                        apiKey = config.asrApiKey,
                        model = config.asrModel,
                        language = config.asrLanguage.takeIf { it.isNotBlank() },
                    ),
                )
                MeetingTranscript(
                    language = netResult.language,
                    segments = netResult.segments.map { seg ->
                        MeetingTranscriptSegment(
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            speaker = seg.speaker,
                            text = seg.text,
                        )
                    },
                )
            }
        }

        val transcript = transcriptResult.getOrElse { err ->
            val failed = transcribing.copy(
                state = MeetingSessionState.TRANSCRIBING_FAILED,
                errorMessage = "转写失败（audio.opus 已保留，可重试）：${err.message ?: err.javaClass.simpleName}",
            )
            repository.saveSession(failed)
            refreshSessionsAndDetail(folderName, statusNotice = failed.errorMessage)
            return
        }

        repository.saveTranscript(folderName, transcript)
        for (seg in transcript.segments) {
            if (seg.text.isNotBlank()) {
                LiveVoiceCaptionHub.commit(
                    text = seg.text,
                    direction = LiveCaptionDirection.INPUT,
                    sourceLabel = "会议转写",
                    speaker = seg.speaker,
                )
            }
        }
        runSummaryStage(folderName)
    }

    private suspend fun runSummaryStage(folderName: String) {
        val session = repository.loadSession(folderName) ?: return
        val transcript = repository.loadTranscript(folderName) ?: MeetingTranscript()
        val config = _state.value.pipelineConfig

        val summarizing = session.copy(state = MeetingSessionState.SUMMARIZING, errorMessage = null)
        repository.saveSession(summarizing)
        refreshSessionsAndDetail(folderName, statusNotice = "正在生成结构化会议纪要…")

        val prompt = MeetingSummaryBuilder.buildPrompt(summarizing, transcript)
        val rawMarkdown: String? = if (config.summaryEndpointUrl.isNotBlank() && config.summaryModel.isNotBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    summaryClient.generateSummary(
                        systemPrompt = prompt.systemPrompt,
                        userPrompt = prompt.userPrompt,
                        config = SummaryLlmConfig(
                            endpointUrl = config.summaryEndpointUrl,
                            apiKey = config.summaryApiKey,
                            model = config.summaryModel,
                        ),
                    )
                }.getOrNull()
            }
        } else {
            null
        }

        val finalMarkdown = MeetingSummaryBuilder.normalizeSummaryMarkdown(rawMarkdown, summarizing, transcript)
        repository.saveSummary(folderName, finalMarkdown)
        val done = summarizing.copy(state = MeetingSessionState.SUMMARIZED, errorMessage = null)
        repository.saveSession(done)
        refreshSessionsAndDetail(folderName, statusNotice = "会议纪要已生成并归档")
    }

    private fun refreshSessionsAndDetail(folderName: String, statusNotice: String? = null) {
        val list = repository.listSessions()
        val currentDetail = _state.value.selectedDetail
        val updatedDetail = if (currentDetail?.session?.folderName == folderName) {
            val loaded = repository.loadSession(folderName)
            if (loaded != null) {
                MeetingDetailUiState(
                    session = loaded,
                    transcript = repository.loadTranscript(folderName),
                    summaryMarkdown = repository.loadSummary(folderName),
                    audioFile = repository.audioFile(folderName),
                    isProcessing = loaded.state == MeetingSessionState.TRANSCRIBING ||
                        loaded.state == MeetingSessionState.SUMMARIZING,
                    statusNotice = statusNotice,
                )
            } else {
                currentDetail
            }
        } else {
            currentDetail
        }
        _state.value = _state.value.copy(
            sessions = list,
            selectedDetail = updatedDetail,
        )
    }

    private fun syncActiveSnapshot(amplitude: Float = _state.value.liveAmplitude) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val (snap, folder, activeSrc) = synchronized(receiverLock) {
            val phone = activePhoneMicSession
            if (phone != null) {
                val dur = currentPhoneMicDurationMsLocked(phone, nowElapsed)
                val frames = (dur / 20L).coerceAtLeast(0L)
                Triple(
                    MeetingReceiverSnapshot(
                        recId = phone.recId,
                        state = phone.state,
                        expectedSeq = frames,
                        durableSeq = frames,
                        lastAckedSeq = frames,
                        highestSeenSeq = frames,
                        receivedFrames = frames,
                        duplicateFrames = 0L,
                        droppedFrames = 0L,
                        durationMs = dur,
                        vadSpeech = amplitude > 0.08f,
                        pausedByCall = phone.state == MeetingSessionState.PAUSED_BY_CALL,
                        linkBufferedFrames = 0,
                        expectedTotalFrames = null,
                        marks = phone.marks.toList(),
                        finalized = false,
                    ),
                    phone.record.folderName,
                    MeetingAudioSource.phoneMic(),
                )
            } else {
                val bleSnap = activeReceiver?.snapshot()
                val bleSrc = if (bleSnap != null && !bleSnap.finalized) {
                    MeetingAudioSource.linkHardware(_state.value.ble.deviceName, connected = true)
                } else {
                    null
                }
                Triple(bleSnap, activeRecord?.folderName, bleSrc)
            }
        }
        if (snap != null && !snap.finalized) {
            val totalSec = (snap.durationMs / 1_000L).coerceAtLeast(0L)
            val clock = "%02d:%02d".format(totalSec / 60L, totalSec % 60L)
            val statusLabel = when (snap.state) {
                MeetingSessionState.PAUSED, MeetingSessionState.PAUSED_BY_CALL -> "会议已暂停 · $clock"
                else -> "会议录音中 · $clock"
            }
            hadActiveLiveCaption = true
            LiveVoiceCaptionHub.updatePartial(
                text = statusLabel,
                direction = LiveCaptionDirection.INPUT,
                sourceLabel = "会议录音",
            )
        } else if (hadActiveLiveCaption) {
            hadActiveLiveCaption = false
            LiveVoiceCaptionHub.endLiveStream()
        }
        _state.update {
            it.copy(
                activeRecording = snap,
                activeFolderName = folder,
                activeSource = activeSrc,
                liveAmplitude = if (snap != null && !snap.finalized) amplitude else 0f,
                recentLogs = logs.toList(),
            )
        }
    }

    private fun setNotice(text: String) {
        _state.value = _state.value.copy(notice = text)
    }

    private fun appendLog(entry: String) {
        synchronized(logs) {
            logs.addLast(entry)
            while (logs.size > 20) logs.removeFirst()
        }
    }

    public companion object {
        private const val DEFAULT_USB_HOST = "192.168.7.1"
        private const val PREFS_NAME = "pdsh_meeting_recording_prefs"
        private const val BOARD_ADDR_PREFIX = "board_ble_addr_"

        @Volatile
        private var instance: AndroidMeetingRecordingController? = null

        public fun get(context: Context): AndroidMeetingRecordingController =
            instance ?: synchronized(this) {
                instance ?: AndroidMeetingRecordingController(context.applicationContext).also { instance = it }
            }
    }
}
