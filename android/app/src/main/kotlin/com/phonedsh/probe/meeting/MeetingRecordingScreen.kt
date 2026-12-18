// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Consumer-grade Meeting Recording & Summary Hub matching iOS `MeetingRecordingHubView.swift`:
// monochrome editorial white library sheet, built-in phone mic + Link source switcher,
// category filter & search, bottom floating record dock, and full-screen live recorder.

package com.phonedsh.probe.meeting

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionRecord
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.BasicText
import com.phonedsh.ui.i18n.Text
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import java.net.URI
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class MeetingListFilter(val zh: String, val en: String) {
    ALL("全部", "All"),
    SUMMARIZED("已出纪要", "Summarized"),
    MARKED("含重点", "Bookmarked"),
    ;

    fun label(languageId: String?): String = UiStrings.settingsNativeText(languageId, zh, en)
}

private data class MeetingDateGroup(
    val key: String,
    val title: String,
    val items: List<MeetingSessionRecord>,
)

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
        text(languageId, "会议录音", "Meeting Recording")

    fun audioPrivacyDisclosure(languageId: String?, endpointUrl: String): String {
        val host = extractHost(endpointUrl)
        return if (host != null) {
            text(
                languageId,
                "录音音频将发送至 $host 进行转写",
                "Audio is sent to $host for transcription",
            )
        } else {
            text(
                languageId,
                "配置接口地址后，录音音频将发送至所填服务器进行转写",
                "Once configured, audio is sent to your specified server for transcription",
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
    val tokens = LocalUiTokens.current

    val ui by controller.state.collectAsState()
    var selectedFilter by remember { mutableStateOf(MeetingListFilter.ALL) }
    var filterMenuExpanded by remember { mutableStateOf(false) }
    var showSearchField by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showSourcePicker by remember { mutableStateOf(false) }
    var showLiveRecorder by remember { mutableStateOf(false) }
    var showStopConfirm by remember { mutableStateOf(false) }
    var pendingDeleteFolder by remember { mutableStateOf<String?>(null) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            controller.startRecording()
            showLiveRecorder = true
        }
    }

    LaunchedEffect(Unit) {
        controller.refreshAudioSources()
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

    LaunchedEffect(active == null) {
        if (active == null) {
            showLiveRecorder = false
        }
    }

    if (showStopConfirm) {
        MeetingStopConfirmDialog(
            languageId = languageId,
            onConfirm = {
                showStopConfirm = false
                showLiveRecorder = false
                controller.stopRecording()
            },
            onDismiss = { showStopConfirm = false },
        )
    }

    pendingDeleteFolder?.let { folder ->
        AlertDialog(
            onDismissRequest = { pendingDeleteFolder = null },
            title = { Text(t("删除这条会议记录？", "Delete this recording?")) },
            text = { Text(t("将删除本机音频、转写文本和会议纪要，无法恢复。", "This permanently deletes the local audio, transcript, and summary.")) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteFolder = null
                        controller.deleteMeeting(folder)
                    },
                ) {
                    Text(t("删除", "Delete"), color = Color(0xFFDC2626))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteFolder = null }) {
                    Text(t("取消", "Cancel"))
                }
            },
        )
    }

    if (showSourcePicker) {
        AudioSourcePickerDialog(
            ui = ui,
            languageId = languageId,
            onSelect = { source ->
                controller.selectAudioSource(source.id)
                showSourcePicker = false
            },
            onScanLink = {
                controller.scanAndConnectLink()
                controller.refreshAudioSources()
            },
            onDismiss = { showSourcePicker = false },
        )
    }

    if (showLiveRecorder && active != null) {
        LiveMeetingRecordingOverlay(
            active = active,
            paused = activePaused,
            sourceLabel = (ui.activeSource ?: ui.selectedSource).label(languageId),
            amplitude = ui.liveAmplitude,
            languageId = languageId,
            onMinimize = { showLiveRecorder = false },
            onBookmark = { controller.addMark() },
            onTogglePause = {
                if (activePaused) controller.resumeRecording() else controller.pauseRecording()
            },
            onRequestStop = { showStopConfirm = true },
        )
        return
    }

    val filteredSessions = remember(ui.sessions, ui.summaryPreviews, selectedFilter, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        ui.sessions.filter { session ->
            val filterMatch = when (selectedFilter) {
                MeetingListFilter.ALL -> true
                MeetingListFilter.SUMMARIZED -> session.state == MeetingSessionState.SUMMARIZED
                MeetingListFilter.MARKED -> session.marks.isNotEmpty()
            }
            if (!filterMatch) return@filter false
            if (q.isEmpty()) return@filter true
            val preview = ui.summaryPreviews[session.folderName].orEmpty()
            session.title.lowercase(Locale.ROOT).contains(q) || preview.lowercase(Locale.ROOT).contains(q)
        }
    }

    val groupedSessions = remember(filteredSessions, languageId) {
        groupMeetingsByDate(filteredSessions, languageId)
    }

    val displaySource = ui.activeSource ?: ui.selectedSource

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar matching iOS MeetingRecordingHubView
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Circular white back button
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.08f))
                        .clip(CircleShape)
                        .background(tokens.colors.surface)
                        .border(0.5.dp, tokens.colors.borderList.copy(alpha = 0.7f), CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = t("返回", "Back") },
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(
                        icon = PdshIcon.CHEVRON_LEFT,
                        size = 18.dp,
                        tint = tokens.colors.textPrimary,
                        contentDescription = null,
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                BasicText(
                    text = MeetingUiStrings.screenTitle(languageId),
                    style = TextStyle(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.colors.textPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Right unified pill: [Microphone selector] | [Gear settings]
                Row(
                    modifier = Modifier
                        .shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.08f))
                        .clip(CircleShape)
                        .background(tokens.colors.surface)
                        .border(0.5.dp, tokens.colors.borderList.copy(alpha = 0.7f), CircleShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(
                                enabled = active == null,
                                role = Role.Button,
                                onClick = {
                                    controller.refreshAudioSources()
                                    showSourcePicker = true
                                },
                            )
                            .testTag("meeting.btn.audioSource"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PdshIconView(
                            icon = if (displaySource.kind == MeetingAudioSourceKind.PHONE_MIC) {
                                PdshIcon.DEVICE
                            } else {
                                PdshIcon.DEVICE_RADIO
                            },
                            size = 15.dp,
                            tint = tokens.colors.textPrimary,
                            contentDescription = null,
                        )
                        BasicText(
                            text = displaySource.label(languageId),
                            style = TextStyle(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = tokens.colors.textPrimary,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 112.dp),
                        )
                        if (active == null) {
                            PdshIconView(
                                icon = PdshIcon.CHEVRON_DOWN,
                                size = 11.dp,
                                tint = tokens.colors.textSecondary,
                                contentDescription = null,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .width(0.8.dp)
                            .height(16.dp)
                            .background(tokens.colors.borderList),
                    )

                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clickable(role = Role.Button, onClick = onOpenAsrSettings)
                            .semantics { contentDescription = t("转写设置", "Transcription settings") }
                            .testTag("meeting.openAsrSettings"),
                        contentAlignment = Alignment.Center,
                    ) {
                        PdshIconView(
                            icon = PdshIcon.GEAR,
                            size = 18.dp,
                            tint = tokens.colors.textPrimary,
                            contentDescription = null,
                        )
                    }
                }
            }

            // Rounded-top white editorial library sheet
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(tokens.colors.surface),
            ) {
                // Filter & search bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(role = Role.Button) { filterMenuExpanded = true }
                                .padding(vertical = 4.dp, horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(tokens.colors.textSecondary.copy(alpha = 0.65f)),
                            )
                            BasicText(
                                text = selectedFilter.label(languageId),
                                style = TextStyle(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.textPrimary,
                                ),
                            )
                            PdshIconView(
                                icon = PdshIcon.CHEVRON_DOWN,
                                size = 12.dp,
                                tint = tokens.colors.textSecondary,
                                contentDescription = null,
                            )
                        }
                        DropdownMenu(
                            expanded = filterMenuExpanded,
                            onDismissRequest = { filterMenuExpanded = false },
                        ) {
                            for (filter in MeetingListFilter.entries) {
                                DropdownMenuItem(
                                    text = { Text(filter.label(languageId)) },
                                    onClick = {
                                        selectedFilter = filter
                                        filterMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    if (!ui.notice.isNullOrBlank()) {
                        BasicText(
                            text = ui.notice!!,
                            style = TextStyle(fontSize = 11.sp, color = Color(0xFFDC2626)),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(end = 8.dp)
                                .clickable { controller.clearNotice() },
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) {
                                showSearchField = !showSearchField
                                if (!showSearchField) searchQuery = ""
                            }
                            .semantics {
                                contentDescription = if (showSearchField) {
                                    t("关闭搜索", "Close search")
                                } else {
                                    t("搜索会议", "Search meetings")
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        PdshIconView(
                            icon = if (showSearchField) PdshIcon.CLOSE else PdshIcon.SEARCH,
                            size = 17.dp,
                            tint = tokens.colors.textSecondary,
                            contentDescription = null,
                        )
                    }
                }

                if (showSearchField) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(tokens.colors.page)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PdshIconView(
                            icon = PdshIcon.SEARCH,
                            size = 15.dp,
                            tint = tokens.colors.textSecondary,
                            contentDescription = null,
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                BasicText(
                                    text = t("搜索标题或会议内容…", "Search title or notes…"),
                                    style = TextStyle(fontSize = 14.sp, color = tokens.colors.textTertiary),
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = TextStyle(fontSize = 14.sp, color = tokens.colors.textPrimary),
                                cursorBrush = SolidColor(tokens.colors.textPrimary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clickable { searchQuery = "" },
                                contentAlignment = Alignment.Center,
                            ) {
                                PdshIconView(
                                    icon = PdshIcon.CLOSE,
                                    size = 13.dp,
                                    tint = tokens.colors.textSecondary,
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                }

                if (groupedSessions.isEmpty()) {
                    // Centered consumer empty state matching iOS ContentUnavailableView
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp)
                            .padding(bottom = 112.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        EditorialWaveformGlyph(
                            color = tokens.colors.textSecondary.copy(alpha = 0.72f),
                            modifier = Modifier.size(width = 48.dp, height = 40.dp),
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        BasicText(
                            text = if (searchQuery.isEmpty()) {
                                t("暂无会议记录", "No recordings yet")
                            } else {
                                t("未找到匹配的会议", "No matching meetings")
                            },
                            style = TextStyle(
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = tokens.colors.textPrimary,
                                textAlign = TextAlign.Center,
                            ),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        BasicText(
                            text = if (searchQuery.isEmpty()) {
                                t(
                                    "点击下方「开始录音」\n结束后自动转写并生成会议纪要",
                                    "Tap \"Start Recording\" below to automatically transcribe and summarize.",
                                )
                            } else {
                                t("换个关键词试试", "Try another keyword")
                            },
                            style = TextStyle(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = tokens.colors.textSecondary,
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 126.dp, start = 14.dp, end = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (group in groupedSessions) {
                            item(key = "hdr_${group.key}") {
                                BasicText(
                                    text = group.title,
                                    style = TextStyle(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = tokens.colors.textPrimary,
                                    ),
                                    modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
                                )
                            }
                            items(group.items, key = { it.folderName }) { session ->
                                EditorialMeetingCard(
                                    session = session,
                                    summaryPreview = ui.summaryPreviews[session.folderName],
                                    languageId = languageId,
                                    onClick = { controller.openMeetingDetail(session.folderName) },
                                    onDelete = { pendingDeleteFolder = session.folderName },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Bottom floating record dock matching iOS bottomFloatingRecordDock
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (active != null) {
                val clock = MeetingSummaryBuilder.formatClock(active.durationMs)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .shadow(10.dp, CircleShape, ambientColor = Color(0xFFDC2626).copy(alpha = 0.25f))
                            .clip(CircleShape)
                            .background(Color(0xFFDC2626))
                            .clickable(role = Role.Button) { showLiveRecorder = true }
                            .padding(horizontal = 22.dp, vertical = 13.dp)
                            .testTag("meeting.btn.openLiveSheet"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(Color.White),
                        )
                        BasicText(
                            text = if (activePaused) {
                                t("已暂停 · $clock", "Paused · $clock")
                            } else {
                                t("正在录音 · $clock", "Recording · $clock")
                            },
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                color = Color.White,
                            ),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(tokens.colors.primaryButton)
                            .clickable(role = Role.Button) { showStopConfirm = true }
                            .semantics { contentDescription = t("结束录音", "Stop recording") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(tokens.colors.primaryButtonInk),
                        )
                    }
                }
            } else {
                BasicText(
                    text = MeetingUiStrings.audioPrivacyDisclosure(languageId, ui.pipelineConfig.asrEndpointUrl),
                    style = TextStyle(
                        fontSize = 11.sp,
                        color = tokens.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                val canStart = ui.canStartRecording
                Row(
                    modifier = Modifier
                        .shadow(if (canStart) 10.dp else 0.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.18f))
                        .clip(CircleShape)
                        .background(
                            if (canStart) tokens.colors.primaryButton else tokens.colors.borderList,
                        )
                        .clickable(
                            enabled = canStart,
                            role = Role.Button,
                            onClick = {
                                if (ui.selectedSource.kind == MeetingAudioSourceKind.PHONE_MIC && !controller.hasMicPermission()) {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    controller.startRecording()
                                    showLiveRecorder = true
                                }
                            },
                        )
                        .padding(horizontal = 28.dp, vertical = 14.dp)
                        .testTag("meeting.btn.start"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PdshIconView(
                        icon = PdshIcon.MICROPHONE_PERMISSION,
                        size = 17.dp,
                        tint = tokens.colors.primaryButtonInk,
                        contentDescription = null,
                    )
                    BasicText(
                        text = t("开始录音", "Start Recording"),
                        style = TextStyle(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.primaryButtonInk,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorialWaveformGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val barHeights = floatArrayOf(0.28f, 0.56f, 0.92f, 0.44f, 0.74f, 0.34f)
        val count = barHeights.size
        val barWidth = (size.width / (count * 2.1f)).coerceAtLeast(3.dp.toPx())
        val gap = (size.width - barWidth * count) / (count - 1).coerceAtLeast(1)
        val radius = barWidth / 2f
        for (i in 0 until count) {
            val h = size.height * barHeights[i]
            val x = i * (barWidth + gap)
            val y = (size.height - h) / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
    }
}

@Composable
private fun EditorialMeetingCard(
    session: MeetingSessionRecord,
    summaryPreview: String?,
    languageId: String?,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
    val tokens = LocalUiTokens.current
    val badgeBg = when (session.state) {
        MeetingSessionState.SUMMARIZED -> Color(0xFFDCFCE7)
        MeetingSessionState.TRANSCRIBING_FAILED, MeetingSessionState.SUMMARIZING_FAILED -> Color(0xFFFEE2E2)
        else -> tokens.colors.page
    }
    val badgeFg = when (session.state) {
        MeetingSessionState.SUMMARIZED -> Color(0xFF166534)
        MeetingSessionState.TRANSCRIBING_FAILED, MeetingSessionState.SUMMARIZING_FAILED -> Color(0xFF991B1B)
        else -> tokens.colors.textSecondary
    }
    val title = session.title.ifBlank { t("会议 #${session.recId}", "Meeting #${session.recId}") }
    val shortDate = formatShortMeetingDate(session.startedAt)
    val clock = MeetingSummaryBuilder.formatClock(session.durationMs)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(tokens.colors.page)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = title,
                style = TextStyle(
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(badgeBg)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                BasicText(
                    text = stateLabel(session.state, languageId),
                    style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = badgeFg),
                )
            }
        }

        if (!summaryPreview.isNullOrBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(
                    text = "“",
                    style = TextStyle(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = tokens.colors.textTertiary,
                    ),
                )
                BasicText(
                    text = summaryPreview,
                    style = TextStyle(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = tokens.colors.textSecondary,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (shortDate.isNotEmpty()) {
                BasicText(
                    text = shortDate,
                    style = TextStyle(fontSize = 12.sp, color = tokens.colors.textTertiary),
                )
            }
            BasicText(
                text = clock,
                style = TextStyle(
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = tokens.colors.textTertiary,
                ),
            )
            if (session.marks.isNotEmpty()) {
                BasicText(
                    text = "★ ${session.marks.size}",
                    style = TextStyle(fontSize = 12.sp, color = Color(0xFFB45309)),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onDelete)
                    .semantics { contentDescription = t("删除记录", "Delete recording") },
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.TRASH,
                    size = 14.dp,
                    tint = tokens.colors.textTertiary,
                    contentDescription = null,
                )
            }
        }
    }
}

@Composable
private fun AudioSourcePickerDialog(
    ui: MeetingUiState,
    languageId: String?,
    onSelect: (MeetingAudioSource) -> Unit,
    onScanLink: () -> Unit,
    onDismiss: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
    val tokens = LocalUiTokens.current
    val scanning = ui.ble.phase == TonoLinkBlePhase.SCANNING || ui.ble.phase == TonoLinkBlePhase.CONNECTING

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.35f))
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(tokens.colors.page)
                    .clickable(enabled = false, onClick = {})
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = t("麦克风", "Microphone"),
                        style = TextStyle(
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) {
                        Text(t("完成", "Done"))
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(tokens.colors.surface),
                ) {
                    ui.availableSources.forEachIndexed { idx, source ->
                        val selected = source.id == ui.selectedSource.id
                        if (idx > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 50.dp)
                                    .height(0.6.dp)
                                    .background(tokens.colors.borderList),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) { onSelect(source) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            PdshIconView(
                                icon = if (source.kind == MeetingAudioSourceKind.PHONE_MIC) {
                                    PdshIcon.DEVICE
                                } else {
                                    PdshIcon.DEVICE_RADIO
                                },
                                size = 19.dp,
                                tint = tokens.colors.textPrimary,
                                contentDescription = null,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                BasicText(
                                    text = source.label(languageId),
                                    style = TextStyle(fontSize = 15.sp, color = tokens.colors.textPrimary),
                                )
                                if (source.kind == MeetingAudioSourceKind.LINK_HARDWARE && !source.isAvailable) {
                                    BasicText(
                                        text = t("未连接", "Disconnected"),
                                        style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                                    )
                                }
                            }
                            if (selected) {
                                PdshIconView(
                                    icon = PdshIcon.CHECK,
                                    size = 16.dp,
                                    tint = tokens.colors.textPrimary,
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(tokens.colors.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !scanning, role = Role.Button, onClick = onScanLink)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PdshIconView(
                            icon = PdshIcon.REFRESH,
                            size = 17.dp,
                            tint = tokens.colors.textPrimary,
                            contentDescription = null,
                        )
                        BasicText(
                            text = if (scanning) {
                                t("正在查找…", "Searching…")
                            } else {
                                t("查找其它麦克风", "Find other microphones")
                            },
                            style = TextStyle(fontSize = 15.sp, color = tokens.colors.textPrimary),
                        )
                    }
                }

                BasicText(
                    text = t(
                        "连上小智 Link 或外接录音设备后，点这里刷新。",
                        "Connect XiaoZhi Link or an external recorder, then tap here to refresh.",
                    ),
                    style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun LiveMeetingRecordingOverlay(
    active: com.phonedsh.domain.device.tonolink.meeting.MeetingReceiverSnapshot,
    paused: Boolean,
    sourceLabel: String,
    amplitude: Float,
    languageId: String?,
    onMinimize: () -> Unit,
    onBookmark: () -> Unit,
    onTogglePause: () -> Unit,
    onRequestStop: () -> Unit,
) {
    fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
    val tokens = LocalUiTokens.current
    val bars = remember { mutableStateListOf<Float>().apply { repeat(28) { add(0.12f) } } }

    LaunchedEffect(amplitude, paused, active.durationMs / 150L) {
        val sample = if (paused) 0.08f else amplitude.coerceIn(0.10f, 1.0f)
        if (bars.size >= 28) bars.removeAt(0)
        bars.add(sample)
    }

    val elapsed = MeetingSummaryBuilder.formatClock(active.durationMs)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.page)
                    .clickable(role = Role.Button, onClick = onMinimize)
                    .semantics { contentDescription = t("收起录音页", "Minimize recorder") },
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.CHEVRON_DOWN,
                    size = 18.dp,
                    tint = tokens.colors.textPrimary,
                    contentDescription = null,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(tokens.colors.page)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (paused) Color(0xFFD97706) else Color(0xFFDC2626)),
                )
                BasicText(
                    text = sourceLabel,
                    style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.size(40.dp))
        }

        Spacer(modifier = Modifier.weight(1f))

        BasicText(
            text = if (paused) t("录音已暂停", "Recording paused") else t("正在录音", "Recording"),
            style = TextStyle(fontSize = 14.sp, color = tokens.colors.textSecondary),
        )
        Spacer(modifier = Modifier.height(10.dp))
        BasicText(
            text = elapsed,
            style = TextStyle(
                fontSize = 52.sp,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace,
                color = tokens.colors.textPrimary,
            ),
        )

        Spacer(modifier = Modifier.height(32.dp))

        // Live monochrome audio waveform
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(76.dp)
                .padding(horizontal = 12.dp),
        ) {
            val count = bars.size.coerceAtLeast(1)
            val barWidth = 4.dp.toPx()
            val gap = ((size.width - barWidth * count) / (count - 1).coerceAtLeast(1)).coerceAtLeast(2.dp.toPx())
            val activeColor = if (paused) tokens.colors.textTertiary else tokens.colors.textPrimary
            for (i in 0 until count) {
                val amp = bars[i]
                val h = (size.height * amp).coerceAtLeast(6.dp.toPx())
                val x = i * (barWidth + gap)
                val y = (size.height - h) / 2f
                drawRoundRect(
                    color = activeColor.copy(alpha = 0.25f + 0.75f * amp),
                    topLeft = Offset(x, y),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                )
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        if (active.marks.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                items(active.marks.reversed()) { mark ->
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFFFEF3C7))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        BasicText(
                            text = "★ ${MeetingSummaryBuilder.formatClock(mark.tsMs)}",
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF92400E),
                            ),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        // Bottom transport bar: Bookmark | Pause/Resume | Stop
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(tokens.colors.page)
                        .clickable(enabled = !paused, role = Role.Button, onClick = onBookmark),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "★",
                        style = TextStyle(
                            fontSize = 20.sp,
                            color = if (paused) tokens.colors.textTertiary else Color(0xFFB45309),
                        ),
                    )
                }
                BasicText(
                    text = t("打点", "Mark"),
                    style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(tokens.colors.primaryButton)
                        .clickable(role = Role.Button, onClick = onTogglePause),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = if (paused) "▶" else "❚❚",
                        style = TextStyle(
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            color = tokens.colors.primaryButtonInk,
                        ),
                    )
                }
                BasicText(
                    text = if (paused) t("继续", "Resume") else t("暂停", "Pause"),
                    style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFDC2626))
                        .clickable(role = Role.Button, onClick = onRequestStop),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color.White),
                    )
                }
                BasicText(
                    text = t("结束", "Stop"),
                    style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                )
            }
        }
    }
}

private fun groupMeetingsByDate(
    sessions: List<MeetingSessionRecord>,
    languageId: String?,
): List<MeetingDateGroup> {
    val today = LocalDate.now()
    val yesterday = today.minusDays(1)
    val zhFmt = DateTimeFormatter.ofPattern("M月d日 E", Locale.SIMPLIFIED_CHINESE)
    val enFmt = DateTimeFormatter.ofPattern("MMM d, EEE", Locale.US)
    val isEn = languageId?.startsWith("en", ignoreCase = true) == true

    val buckets = LinkedHashMap<String, Pair<String, MutableList<MeetingSessionRecord>>>()
    for (session in sessions) {
        val date = parseLocalDate(session.startedAt) ?: today
        val dayText = date.format(if (isEn) enFmt else zhFmt)
        val (key, title) = when (date) {
            today -> "today" to if (isEn) "Today · $dayText" else "今天 $dayText"
            yesterday -> "yesterday" to if (isEn) "Yesterday · $dayText" else "昨天 $dayText"
            else -> date.toString() to dayText
        }
        val entry = buckets.getOrPut(key) { title to mutableListOf() }
        entry.second.add(session)
    }
    return buckets.map { (k, pair) -> MeetingDateGroup(key = k, title = pair.first, items = pair.second) }
}

private fun parseLocalDate(startedAt: String): LocalDate? =
    runCatching {
        OffsetDateTime.parse(startedAt).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate()
    }.getOrNull()

private fun formatShortMeetingDate(startedAt: String): String =
    runCatching {
        val dt = OffsetDateTime.parse(startedAt).atZoneSameInstant(ZoneId.systemDefault())
        dt.format(DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US))
    }.getOrDefault("")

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
