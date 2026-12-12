// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Jetpack Compose main screen for Link <-> dshbot live meeting recording & saved meetings list.

package com.phonedsh.probe.meeting

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.testTag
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionRecord
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder
import com.phonedsh.ui.UiStrings
import java.net.URI

internal object MeetingUiStrings {
    fun text(languageId: String?, zh: String, en: String): String =
        UiStrings.settingsNativeText(languageId, zh, en)

    fun extractHost(endpointUrl: String): String? {
        val trimmed = endpointUrl.trim()
        if (trimmed.isEmpty()) return null
        val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
        return runCatching { URI(normalized).host?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    fun screenTitle(languageId: String?): String =
        text(languageId, "会议录音与纪要", "Meeting Recording & Summary")

    fun audioPrivacyDisclosure(languageId: String?, endpointUrl: String): String {
        val host = extractHost(endpointUrl)
        return if (host != null) {
            text(
                languageId,
                "隐私提示：录音音频将发送至 $host 进行转写",
                "Privacy notice: Audio is sent to $host for transcription",
            )
        } else {
            text(
                languageId,
                "隐私提示：配置转写地址后，录音音频将发送至所填服务器进行转写",
                "Privacy notice: Once configured, recorded audio is sent to your specified server for transcription",
            )
        }
    }

    fun stopConfirmTitle(languageId: String?): String =
        text(languageId, "结束本次录音？", "Stop recording?")

    fun stopConfirmMessage(languageId: String?): String =
        text(
            languageId,
            "音频已实时落盘，结束后将自动转写并生成结构化纪要。",
            "Audio is saved locally and will be transcribed and summarized after stopping.",
        )

    fun stopConfirmButton(languageId: String?): String =
        text(languageId, "结束录音", "Stop recording")

    fun keepRecordingButton(languageId: String?): String =
        text(languageId, "继续录音", "Keep recording")

    fun activeIndicatorLabel(languageId: String?, paused: Boolean, clock: String): String =
        if (paused) {
            text(languageId, "录音已暂停 · $clock", "Recording paused · $clock")
        } else {
            text(languageId, "正在录音 · $clock", "Recording · $clock")
        }

    fun savedMeetingSubtitle(
        languageId: String?,
        clock: String,
        totalFrames: Long,
        markCount: Int,
    ): String = text(
        languageId,
        "$clock · $totalFrames 帧 · 打点 $markCount",
        "$clock · $totalFrames frames · $markCount marks",
    )
}

@Composable
public fun MeetingRecordingScreen(
    controller: AndroidMeetingRecordingController,
    onDismiss: () -> Unit,
    languageId: String? = null,
    /** ASR keys live in 模型服务 › 语音识别; the host opens that tab. */
    onOpenAsrSettings: () -> Unit = {},
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)

    val ui by controller.state.collectAsState()
    var showConfigEditor by remember { mutableStateOf(false) }
    var showStopConfirm by remember { mutableStateOf(false) }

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
            languageId = languageId,
        )
        return
    }

    val active = ui.activeRecording?.takeIf { !it.finalized }
    val activePaused = active != null &&
        (active.state == MeetingSessionState.PAUSED || active.state == MeetingSessionState.PAUSED_BY_CALL)

    if (showStopConfirm) {
        MeetingStopConfirmDialog(
            languageId = languageId,
            onConfirm = {
                showStopConfirm = false
                controller.stopRecording()
            },
            onDismiss = { showStopConfirm = false },
        )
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
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MeetingPillButton(
                    label = t("关闭", "Close"),
                    background = Color(0xFFEEF1F5),
                    textColor = Color(0xFF1F2937),
                    onClick = onDismiss,
                    contentDescriptionText = t("关闭会议录音页面", "Close meeting recording"),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    BasicText(
                        text = MeetingUiStrings.screenTitle(languageId),
                        style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111827)),
                    )
                    BasicText(
                        text = ui.ble.statusMessage,
                        style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (active != null) {
                    MeetingPillButton(
                        label = "★ " + if (active.marks.isNotEmpty()) {
                            t("重点打点 (${active.marks.size})", "Bookmark (${active.marks.size})")
                        } else {
                            t("重点打点", "Bookmark")
                        },
                        background = Color(0xFFFEF3C7),
                        textColor = Color(0xFF92400E),
                        enabled = ui.ble.phase == TonoLinkBlePhase.READY &&
                            active.state == MeetingSessionState.RECORDING,
                        onClick = { controller.addMark() },
                        contentDescriptionText = t("记录重点打点", "Bookmark this moment"),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                MeetingPillButton(
                    label = t("配置", "Settings"),
                    background = Color(0xFFEEF2FF),
                    textColor = Color(0xFF3730A3),
                    onClick = { showConfigEditor = !showConfigEditor },
                    contentDescriptionText = t("打开转写与纪要配置", "Open transcription and summary settings"),
                )
            }

            // Persistent recording status chrome while actively recording
            if (active != null) {
                val elapsed = MeetingSummaryBuilder.formatClock(active.durationMs)
                MeetingActiveRecordingBanner(
                    elapsedClock = elapsed,
                    paused = activePaused,
                    languageId = languageId,
                    onStopClick = { showStopConfirm = true },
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
                            label = t("知道了", "Got it"),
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
                    languageId = languageId,
                    onConnect = { controller.scanAndConnectLink() },
                    onDisconnect = { controller.disconnectLink() },
                )

                // Optional ASR / LLM config editor
                if (showConfigEditor) {
                    PipelineConfigEditorCard(
                        initial = ui.pipelineConfig,
                        languageId = languageId,
                        onAttachUsb = { token -> controller.attachUsbHighSpeedChannel(token) },
                        onOpenAsrSettings = onOpenAsrSettings,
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
                    languageId = languageId,
                    onStart = { controller.startRecording() },
                    onPause = { controller.pauseRecording() },
                    onResume = { controller.resumeRecording() },
                    onRequestStop = { showStopConfirm = true },
                )

                // Saved meetings list
                BasicText(
                    text = t("已归档会议（${ui.sessions.size}）", "Archived Meetings (${ui.sessions.size})"),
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
                            text = t(
                                "暂无会议录音记录。连接 PhoneAgent Link 后点击「开始录音」即可自动落盘并生成纪要。",
                                "No meeting recordings yet. Connect PhoneAgent Link and tap \"Start Recording\" to record and summarize.",
                            ),
                            style = TextStyle(fontSize = 13.sp, color = Color(0xFF6B7280)),
                        )
                    }
                } else {
                    for (session in ui.sessions) {
                        SavedMeetingRow(
                            session = session,
                            languageId = languageId,
                            onClick = { controller.openMeetingDetail(session.folderName) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
public fun MeetingStopConfirmDialog(
    languageId: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(MeetingUiStrings.stopConfirmTitle(languageId)) },
        text = { Text(MeetingUiStrings.stopConfirmMessage(languageId)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(MeetingUiStrings.stopConfirmButton(languageId), color = Color(0xFFDC2626))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(MeetingUiStrings.keepRecordingButton(languageId))
            }
        },
    )
}

@Composable
public fun MeetingActiveRecordingBanner(
    elapsedClock: String,
    paused: Boolean,
    languageId: String?,
    onOpen: (() -> Unit)? = null,
    onStopClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
    val dotColor = if (paused) Color(0xFFD97706) else Color(0xFFDC2626)
    val bgColor = if (paused) Color(0xFFFFFBEB) else Color(0xFFFEF2F2)
    val borderColor = if (paused) Color(0xFFFCD34D) else Color(0xFFFCA5A5)
    val textColor = if (paused) Color(0xFF92400E) else Color(0xFF991B1B)
    val indicatorText = MeetingUiStrings.activeIndicatorLabel(languageId, paused, elapsedClock)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor)
            .border(1.dp, borderColor)
            .then(
                if (onOpen != null) {
                    Modifier.clickable(onClick = onOpen)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        BasicText(
            text = indicatorText,
            modifier = Modifier.weight(1f),
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = textColor,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        MeetingPillButton(
            label = t("停止", "Stop"),
            background = Color(0xFF111827),
            textColor = Color.White,
            onClick = onStopClick,
            contentDescriptionText = t("结束本次录音", "Stop recording"),
        )
    }
}

@Composable
private fun BleLinkCard(
    ble: TonoLinkBleState,
    linkRecBuf: Int,
    languageId: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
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
                text = t(
                    "MTU ${ble.negotiatedMtu} · Link 缓冲 $linkRecBuf 帧",
                    "MTU ${ble.negotiatedMtu} · Link buffer $linkRecBuf frames",
                ),
                style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
            )
        }
        if (isReady || isBusy) {
            MeetingPillButton(
                label = t("断开", "Disconnect"),
                background = Color(0xFFF3F4F6),
                textColor = Color(0xFF374151),
                onClick = onDisconnect,
            )
        } else {
            MeetingPillButton(
                label = t("连接 Link", "Connect Link"),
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
    languageId: String?,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRequestStop: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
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
                    text = t(
                        "来电已切入 USB 音频，Link 自动暂停会议录音（reason=call）。通话结束后点击「继续」恢复录制。",
                        "Phone call switched USB audio; Link paused recording (reason=call). Tap \"Resume\" after the call.",
                    ),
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
                    text = if (active == null) {
                        t("待机 · 就绪后可一键开始录音", "Idle · Ready to start recording")
                    } else {
                        t(
                            "会话 #${active.recId} · ${stateLabel(active.state, languageId)}",
                            "Session #${active.recId} · ${stateLabel(active.state, languageId)}",
                        )
                    },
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
                    text = if (active?.vadSpeech == true) {
                        t("VAD 语音中", "VAD Speech")
                    } else {
                        t("VAD 静音", "VAD Silence")
                    },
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
            MetricChip(t("已收帧", "Frames"), "${active?.receivedFrames ?: 0}", Modifier.weight(1f))
            MetricChip(t("落盘 ACK", "Durable ACK"), "${(active?.durableSeq ?: -1L).coerceAtLeast(0L)}", Modifier.weight(1f))
            MetricChip(t("板端缓冲", "Device Buf"), "${ui.linkRecBuf}", Modifier.weight(1f))
            MetricChip(t("补静音帧", "Concealed"), "${active?.droppedFrames ?: 0}", Modifier.weight(1f))
        }

        // Privacy disclosure stating audio destination before recording starts
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFF8FAFC))
                .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicText(
                text = MeetingUiStrings.audioPrivacyDisclosure(languageId, ui.pipelineConfig.asrEndpointUrl),
                style = TextStyle(fontSize = 11.5.sp, color = Color(0xFF475569)),
            )
        }

        // Controls: Start / Pause / Resume / Stop
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (active == null) {
                MeetingPillButton(
                    label = t("开始录音", "Start Recording"),
                    background = Color(0xFFDC2626),
                    textColor = Color.White,
                    enabled = isReady,
                    onClick = onStart,
                )
            } else {
                if (isPaused) {
                    MeetingPillButton(
                        label = t("继续", "Resume"),
                        background = Color(0xFF16A34A),
                        textColor = Color.White,
                        enabled = isReady,
                        onClick = onResume,
                    )
                } else {
                    MeetingPillButton(
                        label = t("暂停", "Pause"),
                        background = Color(0xFFF59E0B),
                        textColor = Color.White,
                        enabled = isReady && isRecording,
                        onClick = onPause,
                    )
                }
                MeetingPillButton(
                    label = t("结束录音", "Stop"),
                    background = Color(0xFF111827),
                    textColor = Color.White,
                    enabled = isReady,
                    onClick = onRequestStop,
                    contentDescriptionText = t("结束本次录音", "Stop recording"),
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
    languageId: String?,
    onClick: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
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
    val rowTitle = session.title.ifBlank { t("会议 #${session.recId}", "Meeting #${session.recId}") }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(12.dp))
            .semantics {
                role = Role.Button
                contentDescription = rowTitle
            }
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            BasicText(
                text = rowTitle,
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            BasicText(
                text = MeetingUiStrings.savedMeetingSubtitle(
                    languageId = languageId,
                    clock = MeetingSummaryBuilder.formatClock(session.durationMs),
                    totalFrames = session.totalFrames,
                    markCount = session.marks.size,
                ),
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
                text = stateLabel(session.state, languageId),
                style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = badgeFg),
            )
        }
    }
}

@Composable
private fun PipelineConfigEditorCard(
    initial: MeetingPipelineConfig,
    languageId: String?,
    onAttachUsb: (String) -> Unit,
    onOpenAsrSettings: () -> Unit,
    onSave: (MeetingPipelineConfig) -> Unit,
    onCancel: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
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
            text = t(
                "ASR 转写与纪要模型配置（OpenAI / Whisper 兼容）",
                "ASR Transcription & Summary Config (OpenAI / Whisper Compatible)",
            ),
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF1E1B4B)),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFF0F9FF))
                .border(1.dp, Color(0xFFBAE6FD), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicText(
                text = MeetingUiStrings.audioPrivacyDisclosure(languageId, asrUrl),
                style = TextStyle(fontSize = 12.sp, color = Color(0xFF0C4A6E)),
            )
        }
        // ASR service and key: one place for every key, 模型服务 › 语音识别.
        BasicText(
            text = t("语音识别（ASR）服务与密钥：在 模型服务 › 语音识别 设置 ›", "Speech recognition service and key: Model providers › Speech recognition ›"),
            style = TextStyle(fontSize = 13.sp, color = Color(0xFF2563EB)),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenAsrSettings)
                .testTag("meeting.openAsrSettings"),
        )
        ConfigField(
            t("纪要模型接口地址（可选，空则本地结构化生成）", "Summary LLM Endpoint (optional; blank uses local summary)"),
            sumUrl,
        ) { sumUrl = it }
        ConfigField(t("纪要 API 密钥（加密存于安全存储）", "Summary API Key (encrypted in SecureStore)"), sumKey) { sumKey = it }
        ConfigField(t("纪要模型名称", "Summary Model"), sumModel) { sumModel = it }
        ConfigField(
            t("USB NCM 32位高速音频 Token（可选，连接 :8768）", "USB NCM 32-char Audio Token (optional, port :8768)"),
            usbToken,
        ) { usbToken = it }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            if (usbToken.trim().length == 32) {
                MeetingPillButton(
                    label = t("连接 USB 通道", "Connect USB"),
                    background = Color(0xFFECFDF5),
                    textColor = Color(0xFF065F46),
                    onClick = { onAttachUsb(usbToken.trim()) },
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            MeetingPillButton(t("取消", "Cancel"), Color(0xFFF3F4F6), Color(0xFF374151), onClick = onCancel)
            Spacer(modifier = Modifier.width(8.dp))
            MeetingPillButton(
                label = t("保存配置", "Save"),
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
