// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Jetpack Compose main screen for Link <-> dshbot live meeting recording & saved meetings list.

package com.phonedsh.probe.meeting

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionRecord
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder

@Composable
public fun MeetingRecordingScreen(
    controller: AndroidMeetingRecordingController,
    onDismiss: () -> Unit,
) {
    val ui by controller.state.collectAsState()
    var showConfigEditor by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        controller.refreshSessions()
    }

    val selectedDetail = ui.selectedDetail
    if (selectedDetail != null) {
        MeetingDetailScreen(
            detail = selectedDetail,
            audioPlayer = controller.audioPlayer,
            onBack = { controller.closeMeetingDetail() },
            onRetryTranscription = { controller.retryTranscription(it) },
            onRegenerateSummary = { controller.regenerateSummary(it) },
            onRenameSpeaker = { folder, oldName, newName -> controller.renameSpeaker(folder, oldName, newName) },
            onDelete = { controller.deleteMeeting(it) },
        )
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF7F8FA))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MeetingPillButton(
                    label = "关闭",
                    background = Color(0xFFEEF1F5),
                    textColor = Color(0xFF1F2937),
                    onClick = onDismiss,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    BasicText(
                        text = "会议录音与纪要",
                        style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111827)),
                    )
                    BasicText(
                        text = ui.ble.statusMessage,
                        style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                MeetingPillButton(
                    label = "配置",
                    background = Color(0xFFEEF2FF),
                    textColor = Color(0xFF3730A3),
                    onClick = { showConfigEditor = !showConfigEditor },
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Notice banner
                if (!ui.notice.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFFEFF6FF))
                            .border(1.dp, Color(0xFFBFDBFE), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = ui.notice!!,
                            modifier = Modifier.weight(1f),
                            style = TextStyle(fontSize = 13.sp, color = Color(0xFF1E40AF)),
                        )
                        MeetingPillButton(
                            label = "知道了",
                            background = Color.White,
                            textColor = Color(0xFF1E40AF),
                            onClick = { controller.clearNotice() },
                        )
                    }
                }

                // BLE link connection bar
                BleLinkCard(
                    ble = ui.ble,
                    linkRecBuf = ui.linkRecBuf,
                    onConnect = { controller.scanAndConnectLink() },
                    onDisconnect = { controller.disconnectLink() },
                )

                // Optional ASR / LLM config editor
                if (showConfigEditor) {
                    PipelineConfigEditorCard(
                        initial = ui.pipelineConfig,
                        onAttachUsb = { token -> controller.attachUsbHighSpeedChannel(token) },
                        onSave = {
                            controller.savePipelineConfig(it)
                            showConfigEditor = false
                        },
                        onCancel = { showConfigEditor = false },
                    )
                }

                // Live recording controls & telemetry
                LiveRecordingCard(
                    ui = ui,
                    onStart = { controller.startRecording() },
                    onPause = { controller.pauseRecording() },
                    onResume = { controller.resumeRecording() },
                    onMark = { controller.addMark() },
                    onStop = { controller.stopRecording() },
                )

                // Saved meetings list
                BasicText(
                    text = "已归档会议（${ui.sessions.size}）",
                    style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
                )
                if (ui.sessions.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(12.dp))
                            .padding(20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "暂无会议录音记录。连接 PhoneAgent Link 后点击「开始录音」即可自动落盘并生成纪要。",
                            style = TextStyle(fontSize = 13.sp, color = Color(0xFF6B7280)),
                        )
                    }
                } else {
                    for (session in ui.sessions) {
                        SavedMeetingRow(
                            session = session,
                            onClick = { controller.openMeetingDetail(session.folderName) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BleLinkCard(
    ble: TonoLinkBleState,
    linkRecBuf: Int,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val isReady = ble.phase == TonoLinkBlePhase.READY
    val isBusy = ble.phase == TonoLinkBlePhase.SCANNING || ble.phase == TonoLinkBlePhase.CONNECTING
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    when (ble.phase) {
                        TonoLinkBlePhase.READY -> Color(0xFF10B981)
                        TonoLinkBlePhase.SCANNING, TonoLinkBlePhase.CONNECTING -> Color(0xFFF59E0B)
                        TonoLinkBlePhase.DISCONNECTED -> Color(0xFF9CA3AF)
                    },
                ),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            BasicText(
                text = if (ble.deviceName.isNotBlank()) ble.deviceName else "PhoneAgent Link (5DBD66EC)",
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
            )
            BasicText(
                text = "MTU ${ble.negotiatedMtu} · Link 缓冲 $linkRecBuf 帧",
                style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
            )
        }
        if (isReady || isBusy) {
            MeetingPillButton(
                label = "断开",
                background = Color(0xFFF3F4F6),
                textColor = Color(0xFF374151),
                onClick = onDisconnect,
            )
        } else {
            MeetingPillButton(
                label = "连接 Link",
                background = Color(0xFF2563EB),
                textColor = Color.White,
                onClick = onConnect,
            )
        }
    }
}

@Composable
private fun LiveRecordingCard(
    ui: MeetingUiState,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onMark: () -> Unit,
    onStop: () -> Unit,
) {
    val active = ui.activeRecording
    val isReady = ui.ble.phase == TonoLinkBlePhase.READY
    val isRecording = active != null && active.state == MeetingSessionState.RECORDING
    val isPaused = active != null && (active.state == MeetingSessionState.PAUSED || active.state == MeetingSessionState.PAUSED_BY_CALL)
    val pausedByCall = active?.pausedByCall == true

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Call-pause banner (spec §4.2 reason=call)
        if (pausedByCall) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFFFFFBEB))
                    .border(1.dp, Color(0xFFFCD34D), RoundedCornerShape(10.dp))
                    .padding(10.dp),
            ) {
                BasicText(
                    text = "来电已切入 USB 音频，Link 自动暂停会议录音（reason=call）。通话结束后点击「继续」恢复录制。",
                    style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Color(0xFF92400E)),
                )
            }
        }

        // Timer + VAD speech indicator
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                BasicText(
                    text = MeetingSummaryBuilder.formatClock(active?.durationMs ?: 0L),
                    style = TextStyle(
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF111827),
                    ),
                )
                BasicText(
                    text = if (active == null) "待机 · 就绪后可一键开始录音" else "会话 #${active.recId} · ${stateLabel(active.state)}",
                    style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (active?.vadSpeech == true) Color(0xFFDCFCE7) else Color(0xFFF3F4F6))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (active?.vadSpeech == true) Color(0xFF16A34A) else Color(0xFF9CA3AF)),
                )
                Spacer(modifier = Modifier.width(6.dp))
                BasicText(
                    text = if (active?.vadSpeech == true) "VAD 语音中" else "VAD 静音",
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (active?.vadSpeech == true) Color(0xFF166534) else Color(0xFF6B7280),
                    ),
                )
            }
        }

        // Telemetry grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricChip("已收帧", "${active?.receivedFrames ?: 0}", Modifier.weight(1f))
            MetricChip("落盘 ACK", "${(active?.durableSeq ?: -1L).coerceAtLeast(0L)}", Modifier.weight(1f))
            MetricChip("板端缓冲", "${ui.linkRecBuf}", Modifier.weight(1f))
            MetricChip("补静音帧", "${active?.droppedFrames ?: 0}", Modifier.weight(1f))
        }

        // Controls: Start / Pause / Resume / Mark / Stop
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (active == null) {
                MeetingPillButton(
                    label = "开始录音",
                    background = Color(0xFFDC2626),
                    textColor = Color.White,
                    enabled = isReady,
                    onClick = onStart,
                )
            } else {
                if (isPaused) {
                    MeetingPillButton(
                        label = "继续",
                        background = Color(0xFF16A34A),
                        textColor = Color.White,
                        enabled = isReady,
                        onClick = onResume,
                    )
                } else {
                    MeetingPillButton(
                        label = "暂停",
                        background = Color(0xFFF59E0B),
                        textColor = Color.White,
                        enabled = isReady && isRecording,
                        onClick = onPause,
                    )
                }
                MeetingPillButton(
                    label = "重点打点",
                    background = Color(0xFF2563EB),
                    textColor = Color.White,
                    enabled = isReady && isRecording,
                    onClick = onMark,
                )
                MeetingPillButton(
                    label = "结束录音",
                    background = Color(0xFF111827),
                    textColor = Color.White,
                    enabled = isReady,
                    onClick = onStop,
                )
            }
        }

        // Live marks strip
        val marks = active?.marks.orEmpty()
        if (marks.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (mark in marks) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFFEF3C7))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        BasicText(
                            text = "★ ${MeetingSummaryBuilder.formatTimestamp(mark.tsMs)}",
                            style = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF92400E)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricChip(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFFF9FAFB))
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = value,
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = Color(0xFF111827)),
        )
        BasicText(
            text = label,
            style = TextStyle(fontSize = 11.sp, color = Color(0xFF6B7280)),
        )
    }
}

@Composable
private fun SavedMeetingRow(
    session: MeetingSessionRecord,
    onClick: () -> Unit,
) {
    val badgeBg = when (session.state) {
        MeetingSessionState.SUMMARIZED -> Color(0xFFDCFCE7)
        MeetingSessionState.TRANSCRIBING_FAILED, MeetingSessionState.SUMMARIZING_FAILED -> Color(0xFFFEE2E2)
        else -> Color(0xFFDBEAFE)
    }
    val badgeFg = when (session.state) {
        MeetingSessionState.SUMMARIZED -> Color(0xFF166534)
        MeetingSessionState.TRANSCRIBING_FAILED, MeetingSessionState.SUMMARIZING_FAILED -> Color(0xFF991B1B)
        else -> Color(0xFF1E40AF)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            BasicText(
                text = session.title.ifBlank { "会议 #${session.recId}" },
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            BasicText(
                text = "${MeetingSummaryBuilder.formatClock(session.durationMs)} · ${session.totalFrames} 帧 · 打点 ${session.marks.size}",
                style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(badgeBg)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            BasicText(
                text = stateLabel(session.state),
                style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = badgeFg),
            )
        }
    }
}

@Composable
private fun PipelineConfigEditorCard(
    initial: MeetingPipelineConfig,
    onAttachUsb: (String) -> Unit,
    onSave: (MeetingPipelineConfig) -> Unit,
    onCancel: () -> Unit,
) {
    var asrUrl by remember(initial) { mutableStateOf(initial.asrEndpointUrl) }
    var asrKey by remember(initial) { mutableStateOf(initial.asrApiKey) }
    var asrModel by remember(initial) { mutableStateOf(initial.asrModel) }
    var asrLang by remember(initial) { mutableStateOf(initial.asrLanguage) }
    var sumUrl by remember(initial) { mutableStateOf(initial.summaryEndpointUrl) }
    var sumKey by remember(initial) { mutableStateOf(initial.summaryApiKey) }
    var sumModel by remember(initial) { mutableStateOf(initial.summaryModel) }
    var usbToken by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFC7D2FE), RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = "ASR 转写与纪要模型配置（OpenAI / Whisper 兼容）",
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF1E1B4B)),
        )
        ConfigField("ASR Endpoint (POST /v1/audio/transcriptions)", asrUrl) { asrUrl = it }
        ConfigField("ASR API Key", asrKey) { asrKey = it }
        ConfigField("ASR Model", asrModel) { asrModel = it }
        ConfigField("ASR Language (zh / en)", asrLang) { asrLang = it }
        ConfigField("Summary LLM Endpoint（可选，空则本地结构化生成）", sumUrl) { sumUrl = it }
        ConfigField("Summary API Key", sumKey) { sumKey = it }
        ConfigField("Summary Model", sumModel) { sumModel = it }
        ConfigField("USB NCM 32位高速音频 Token（可选，连接 :8768）", usbToken) { usbToken = it }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            if (usbToken.trim().length == 32) {
                MeetingPillButton(
                    label = "连接 USB 通道",
                    background = Color(0xFFECFDF5),
                    textColor = Color(0xFF065F46),
                    onClick = { onAttachUsb(usbToken.trim()) },
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            MeetingPillButton("取消", Color(0xFFF3F4F6), Color(0xFF374151), onClick = onCancel)
            Spacer(modifier = Modifier.width(8.dp))
            MeetingPillButton(
                label = "保存配置",
                background = Color(0xFF2563EB),
                textColor = Color.White,
                onClick = {
                    onSave(
                        MeetingPipelineConfig(
                            asrEndpointUrl = asrUrl,
                            asrApiKey = asrKey,
                            asrModel = asrModel,
                            asrLanguage = asrLang,
                            summaryEndpointUrl = sumUrl,
                            summaryApiKey = sumKey,
                            summaryModel = sumModel,
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun ConfigField(label: String, value: String, onValueChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        BasicText(text = label, style = TextStyle(fontSize = 11.sp, color = Color(0xFF4B5563)))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFF9FAFB))
                .border(1.dp, Color(0xFFD1D5DB), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 13.sp, color = Color(0xFF111827)),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
