// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Process-scoped Android controller orchestrating BLE Link recording, incremental Ogg Opus
// persistence, Whisper-compatible ASR upload (with chunking & retry), and structured summary generation.

package com.phonedsh.probe.meeting

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.SystemClock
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
import com.phonedsh.ui.surface.LiveCaptionDirection
import com.phonedsh.ui.surface.LiveVoiceCaptionHub
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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

public data class MeetingUiState(
    public val ble: TonoLinkBleState = TonoLinkBleState(),
    public val activeRecording: MeetingReceiverSnapshot? = null,
    public val activeFolderName: String? = null,
    public val linkRecState: LinkRecordingState = LinkRecordingState.IDLE,
    public val linkRecId: Long = 0L,
    public val linkRecBuf: Int = 0,
    public val sessions: List<MeetingSessionRecord> = emptyList(),
    public val selectedDetail: MeetingDetailUiState? = null,
    public val pipelineConfig: MeetingPipelineConfig = MeetingPipelineConfig(),
    public val notice: String? = null,
    public val recentLogs: List<String> = emptyList(),
)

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
            val config = loadPipelineConfig()
            val sessions = repository.listSessions()
            _state.update { current ->
                current.copy(
                    pipelineConfig = config,
                    sessions = if (current.sessions.isEmpty()) sessions else current.sessions,
                )
            }
        }
    }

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
                _state.value = _state.value.copy(ble = bleState)
            }
        }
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
        if (!bleClient.isReady()) {
            setNotice("请先连接 PhoneAgent Link 硬件")
            return
        }
        val seq = bleClient.nextCommandSeq()
        val ok = bleClient.enqueueCommand(MeetingCommand.recStart(seq, recId))
        appendLog("发送 rec_start${recId?.let { " $it" } ?: ""} (seq=$seq) -> ${if (ok) "已入队" else "失败"}")
    }

    public fun pauseRecording() {
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recPause(seq, targetId))
        appendLog("发送 rec_pause $targetId (seq=$seq)")
    }

    public fun resumeRecording() {
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recResume(seq, targetId))
        appendLog("发送 rec_resume $targetId (seq=$seq)")
    }

    public fun addMark() {
        val targetId = currentTargetRecId()
        val seq = bleClient.nextCommandSeq()
        bleClient.enqueueCommand(MeetingCommand.recMark(seq, targetId))
        appendLog("发送 rec_mark $targetId (seq=$seq)")
    }

    public fun stopRecording() {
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
        val list = repository.listSessions()
        _state.value = _state.value.copy(sessions = list)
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
        prefs.edit()
            .putString(KEY_ASR_URL, config.asrEndpointUrl.trim())
            .putString(KEY_ASR_KEY, config.asrApiKey.trim())
            .putString(KEY_ASR_MODEL, config.asrModel.trim().ifEmpty { "whisper-1" })
            .putString(KEY_ASR_LANG, config.asrLanguage.trim().ifEmpty { "zh" })
            .putString(KEY_SUM_URL, config.summaryEndpointUrl.trim())
            .putString(KEY_SUM_KEY, config.summaryApiKey.trim())
            .putString(KEY_SUM_MODEL, config.summaryModel.trim())
            .apply()
        _state.value = _state.value.copy(pipelineConfig = config, notice = "已保存转写与纪要配置")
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
                val slices = MeetingAudioChunker.chunkIfNeeded(rawBytes, speechFlags = speechFlags)
                val chunks = slices.map { slice ->
                    AsrAudioChunk(
                        bytes = slice.bytes,
                        startOffsetMs = slice.startOffsetMs,
                        fileName = if (slices.size == 1) "audio.opus" else "audio_part_${slice.index}.opus",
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

    private fun syncActiveSnapshot() {
        val (snap, folder) = synchronized(receiverLock) {
            activeReceiver?.snapshot() to activeRecord?.folderName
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
        _state.value = _state.value.copy(
            activeRecording = snap,
            activeFolderName = folder,
            recentLogs = logs.toList(),
        )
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

    private fun loadPipelineConfig(): MeetingPipelineConfig = MeetingPipelineConfig(
        asrEndpointUrl = prefs.getString(KEY_ASR_URL, "").orEmpty(),
        asrApiKey = prefs.getString(KEY_ASR_KEY, "").orEmpty(),
        asrModel = prefs.getString(KEY_ASR_MODEL, "whisper-1").orEmpty().ifBlank { "whisper-1" },
        asrLanguage = prefs.getString(KEY_ASR_LANG, "zh").orEmpty().ifBlank { "zh" },
        summaryEndpointUrl = prefs.getString(KEY_SUM_URL, "").orEmpty(),
        summaryApiKey = prefs.getString(KEY_SUM_KEY, "").orEmpty(),
        summaryModel = prefs.getString(KEY_SUM_MODEL, "").orEmpty(),
    )

    public companion object {
        private const val DEFAULT_USB_HOST = "192.168.7.1"
        private const val PREFS_NAME = "pdsh_meeting_recording_prefs"
        private const val BOARD_ADDR_PREFIX = "board_ble_addr_"
        private const val KEY_ASR_URL = "asr_endpoint_url"
        private const val KEY_ASR_KEY = "asr_api_key"
        private const val KEY_ASR_MODEL = "asr_model"
        private const val KEY_ASR_LANG = "asr_language"
        private const val KEY_SUM_URL = "summary_endpoint_url"
        private const val KEY_SUM_KEY = "summary_api_key"
        private const val KEY_SUM_MODEL = "summary_model"

        @Volatile
        private var instance: AndroidMeetingRecordingController? = null

        public fun get(context: Context): AndroidMeetingRecordingController =
            instance ?: synchronized(this) {
                instance ?: AndroidMeetingRecordingController(context.applicationContext).also { instance = it }
            }
    }
}
