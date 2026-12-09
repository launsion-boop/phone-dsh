// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Jetpack Compose meeting detail view showing structured `summary.md`, `transcript.json`,
// clickable `[MM:SS]` seekable audio playback, marks jumping, and retry-transcription action.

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import com.phonedsh.domain.device.tonolink.meeting.MeetingMark
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder
import com.phonedsh.domain.device.tonolink.meeting.MeetingTranscript
import com.phonedsh.ui.surface.MarkdownBody

private enum class DetailTab(val label: String) {
    SUMMARY("会议纪要"),
    TRANSCRIPT("完整转写"),
}

@Composable
public fun MeetingDetailScreen(
    detail: MeetingDetailUiState,
    audioPlayer: AndroidMeetingAudioPlayer,
    onBack: () -> Unit,
    onRetryTranscription: (String) -> Unit,
    onRegenerateSummary: (String) -> Unit,
    onRenameSpeaker: (String, String, String) -> Unit = { _, _, _ -> },
    onDelete: (String) -> Unit,
) {
    val playback by audioPlayer.state.collectAsState()
    var activeTab by remember { mutableStateOf(DetailTab.SUMMARY) }

    val session = detail.session
    val effectiveDurationMs = maxOf(playback.durationMs, session.durationMs, 1L)
    val currentPosMs = if (playback.activeFilePath == detail.audioFile.absolutePath) playback.positionMs else 0L
    val isPlayingThis = playback.activeFilePath == detail.audioFile.absolutePath && playback.isPlaying

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF7F8FA))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MeetingPillButton(
                label = "返回",
                background = Color(0xFFEEF1F5),
                textColor = Color(0xFF1F2937),
                onClick = onBack,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    text = session.title.ifBlank { "会议 #${session.recId}" },
                    style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = "${session.deviceId} · ${MeetingSummaryBuilder.formatClock(session.durationMs)} · ${stateLabel(session.state)}",
                    style = TextStyle(fontSize = 12.sp, color = Color(0xFF6B7280)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MeetingPillButton(
                label = "删除",
                background = Color(0xFFFEE2E2),
                textColor = Color(0xFFB91C1C),
                onClick = { onDelete(session.folderName) },
            )
        }

        // Failure / processing notice + retry action
        val bannerText = detail.statusNotice ?: session.errorMessage
        if (bannerText != null || session.state == MeetingSessionState.TRANSCRIBING_FAILED || session.state == MeetingSessionState.SUMMARIZING_FAILED) {
            val isFailure = session.state == MeetingSessionState.TRANSCRIBING_FAILED ||
                session.state == MeetingSessionState.SUMMARIZING_FAILED
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isFailure) Color(0xFFFEF2F2) else Color(0xFFEFF6FF))
                    .border(1.dp, if (isFailure) Color(0xFFFCA5A5) else Color(0xFFBFDBFE), RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                if (!bannerText.isNullOrBlank()) {
                    BasicText(
                        text = bannerText,
                        style = TextStyle(
                            fontSize = 13.sp,
                            color = if (isFailure) Color(0xFF991B1B) else Color(0xFF1E40AF),
                        ),
                    )
                }
                if (!detail.isProcessing) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MeetingPillButton(
                            label = "重试转写",
                            background = Color(0xFF2563EB),
                            textColor = Color.White,
                            onClick = { onRetryTranscription(session.folderName) },
                        )
                        if (detail.transcript != null) {
                            MeetingPillButton(
                                label = "重新生成纪要",
                                background = Color(0xFF0F766E),
                                textColor = Color.White,
                                onClick = { onRegenerateSummary(session.folderName) },
                            )
                        }
                    }
                }
            }
        }

        // Audio player card with seekable progress bar and mark jump chips
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White)
                .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(14.dp))
                .padding(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MeetingPillButton(
                    label = if (isPlayingThis) "暂停播放" else "播放录音",
                    background = Color(0xFF111827),
                    textColor = Color.White,
                    onClick = { audioPlayer.togglePlayPause(detail.audioFile, session.durationMs) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MeetingPillButton(
                        label = "-15s",
                        background = Color(0xFFF3F4F6),
                        textColor = Color(0xFF374151),
                        onClick = { audioPlayer.seekAndPlay(detail.audioFile, (currentPosMs - 15_000L).coerceAtLeast(0L), session.durationMs) },
                    )
                    MeetingPillButton(
                        label = "+15s",
                        background = Color(0xFFF3F4F6),
                        textColor = Color(0xFF374151),
                        onClick = { audioPlayer.seekAndPlay(detail.audioFile, currentPosMs + 15_000L, session.durationMs) },
                    )
                }
                BasicText(
                    text = "${MeetingSummaryBuilder.formatClock(currentPosMs)} / ${MeetingSummaryBuilder.formatClock(effectiveDurationMs)}",
                    style = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF374151)),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            val fraction = (currentPosMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color(0xFFE5E7EB)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .height(6.dp)
                        .background(Color(0xFF2563EB)),
                )
            }

            if (playback.errorMessage != null) {
                Spacer(modifier = Modifier.height(6.dp))
                BasicText(
                    text = playback.errorMessage!!,
                    style = TextStyle(fontSize = 12.sp, color = Color(0xFFB91C1C)),
                )
            }

            if (session.marks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (mark in session.marks) {
                        val label = "★ ${MeetingSummaryBuilder.formatTimestamp(mark.tsMs)}"
                        MeetingPillButton(
                            label = label,
                            background = Color(0xFFFEF3C7),
                            textColor = Color(0xFF92400E),
                            onClick = { audioPlayer.seekAndPlay(detail.audioFile, mark.tsMs, session.durationMs) },
                        )
                    }
                }
            }
        }

        // Tab switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (tab in DetailTab.entries) {
                val selected = activeTab == tab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) Color(0xFF111827) else Color.White)
                        .border(1.dp, if (selected) Color(0xFF111827) else Color(0xFFE5E7EB), RoundedCornerShape(10.dp))
                        .clickable { activeTab = tab }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = tab.label,
                        style = TextStyle(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (selected) Color.White else Color(0xFF374151),
                        ),
                    )
                }
            }
        }

        // Content pane
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (activeTab) {
                DetailTab.SUMMARY -> {
                    SummaryMarkdownView(
                        markdown = detail.summaryMarkdown,
                        onSeekMs = { ms -> audioPlayer.seekAndPlay(detail.audioFile, ms, session.durationMs) },
                    )
                }

                DetailTab.TRANSCRIPT -> {
                    TranscriptSegmentsView(
                        transcript = detail.transcript,
                        marks = session.marks,
                        currentPositionMs = currentPosMs,
                        onSeekMs = { ms -> audioPlayer.seekAndPlay(detail.audioFile, ms, session.durationMs) },
                        onRenameSpeaker = { oldName, newName -> onRenameSpeaker(session.folderName, oldName, newName) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryMarkdownView(
    markdown: String?,
    onSeekMs: (Long) -> Unit,
) {
    if (markdown.isNullOrBlank()) {
        BasicText(
            text = "尚未生成会议纪要。完成 ASR 转写后将自动生成包含 5 个结构化章节的 summary.md。",
            style = TextStyle(fontSize = 14.sp, color = Color(0xFF6B7280)),
        )
        return
    }
    val allTimestamps = remember(markdown) {
        MeetingSummaryBuilder.extractTimestampsMs(markdown).distinctBy { it.second }
    }
    if (allTimestamps.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((token, ms) in allTimestamps) {
                MeetingPillButton(
                    label = "▶ $token",
                    background = Color(0xFFDBEAFE),
                    textColor = Color(0xFF1D4ED8),
                    onClick = { onSeekMs(ms) },
                )
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        MarkdownBody(
            markdown = markdown,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private val SPEAKER_PALETTE = listOf(
    Color(0xFF3D73EB),
    Color(0xFF149E75),
    Color(0xFFD97706),
    Color(0xFFD13D70),
    Color(0xFF0E8FB8),
    Color(0xFF854DDB),
    Color(0xFFDB5C29),
    Color(0xFF21948A),
)

private fun speakerTint(speaker: String, ordered: List<String>): Color {
    val idx = ordered.indexOf(speaker).takeIf { it >= 0 } ?: kotlin.math.abs(speaker.hashCode())
    return SPEAKER_PALETTE[idx % SPEAKER_PALETTE.size]
}

@Composable
private fun TranscriptSegmentsView(
    transcript: MeetingTranscript?,
    marks: List<MeetingMark>,
    currentPositionMs: Long,
    onSeekMs: (Long) -> Unit,
    onRenameSpeaker: (String, String) -> Unit = { _, _ -> },
) {
    if (transcript == null || transcript.segments.isEmpty()) {
        BasicText(
            text = "暂无转写片段（transcript.json）。可配置火山引擎或 Whisper 兼容 ASR 接口后点击「重试转写」。",
            style = TextStyle(fontSize = 14.sp, color = Color(0xFF6B7280)),
        )
        return
    }
    val orderedSpeakers = remember(transcript) {
        transcript.segments.mapNotNull { it.speaker.takeIf { s -> s.isNotBlank() } }.distinct()
    }
    var renamingSpeaker by remember { mutableStateOf<String?>(null) }
    var draftName by remember { mutableStateOf("") }

    if (orderedSpeakers.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = "声纹说话人",
                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Color(0xFF6B7280)),
            )
            for (speaker in orderedSpeakers) {
                val tint = speakerTint(speaker, orderedSpeakers)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(tint.copy(alpha = 0.12f))
                        .clickable {
                            renamingSpeaker = speaker
                            draftName = speaker
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    BasicText(
                        text = "$speaker ✎",
                        style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tint),
                    )
                }
            }
        }
    }

    val activeRename = renamingSpeaker
    if (activeRename != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White)
                .border(1.dp, Color(0xFF93C5FD), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = "重命名「$activeRename」（同步整场转写）",
                style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
            )
            BasicTextField(
                value = draftName,
                onValueChange = { draftName = it },
                singleLine = true,
                textStyle = TextStyle(fontSize = 14.sp, color = Color(0xFF111827)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFF3F4F6))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MeetingPillButton(
                    label = "保存",
                    background = Color(0xFF111827),
                    textColor = Color.White,
                    onClick = {
                        onRenameSpeaker(activeRename, draftName)
                        renamingSpeaker = null
                    },
                )
                MeetingPillButton(
                    label = "取消",
                    background = Color(0xFFEEF1F5),
                    textColor = Color(0xFF374151),
                    onClick = { renamingSpeaker = null },
                )
            }
        }
    }

    for (seg in transcript.segments) {
        val isActive = currentPositionMs in seg.startMs..maxOf(seg.endMs, seg.startMs + 1000L)
        val isNearMark = marks.any { mark -> seg.endMs >= mark.tsMs - 10_000L && seg.startMs <= mark.tsMs + 10_000L }
        val tint = speakerTint(seg.speaker, orderedSpeakers)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (isActive) Color(0xFFEFF6FF) else Color.White)
                .border(
                    width = 1.dp,
                    color = when {
                        isActive -> Color(0xFF3B82F6)
                        isNearMark -> Color(0xFFF59E0B)
                        else -> Color(0xFFE5E7EB)
                    },
                    shape = RoundedCornerShape(10.dp),
                )
                .clickable { onSeekMs(seg.startMs) }
                .padding(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = MeetingSummaryBuilder.formatTimestamp(seg.startMs),
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF2563EB),
                        ),
                    )
                    if (seg.speaker.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(tint.copy(alpha = 0.12f))
                                .clickable {
                                    renamingSpeaker = seg.speaker
                                    draftName = seg.speaker
                                }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            BasicText(
                                text = seg.speaker,
                                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tint),
                            )
                        }
                    }
                }
                if (isNearMark) {
                    BasicText(
                        text = "★ 重点标记附近",
                        style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Color(0xFFB45309)),
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            BasicText(
                text = seg.text,
                style = TextStyle(fontSize = 14.sp, color = Color(0xFF111827), lineHeight = 20.sp),
            )
        }
    }
}

internal fun stateLabel(state: MeetingSessionState): String = when (state) {
    MeetingSessionState.RECORDING -> "录音中"
    MeetingSessionState.PAUSED -> "已暂停"
    MeetingSessionState.PAUSED_BY_CALL -> "通话自动暂停"
    MeetingSessionState.FINALIZING -> "收尾补帧中"
    MeetingSessionState.TRANSCRIBING -> "转写中"
    MeetingSessionState.TRANSCRIBING_FAILED -> "转写失败"
    MeetingSessionState.SUMMARIZING -> "生成纪要中"
    MeetingSessionState.SUMMARIZING_FAILED -> "纪要失败"
    MeetingSessionState.SUMMARIZED -> "已总结"
}

@Composable
internal fun MeetingPillButton(
    label: String,
    background: Color,
    textColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) background else Color(0xFFE5E7EB))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (enabled) textColor else Color(0xFF9CA3AF),
            ),
        )
    }
}
