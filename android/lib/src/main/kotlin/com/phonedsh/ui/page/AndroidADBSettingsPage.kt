// Android ADB: the saved LAN TCP/IP ADB target this phone controls, and its test.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/AndroidADBSettingsPage.swift`.
// Contract: `spec/ui/v1/pages/android-adb-settings.json`; behaviour:
// `spec/v1/native-mcp.md` (the android_* tools on this host's `/mcp/native`).
package com.phonedsh.ui.page

import com.phonedsh.ui.AdbSettingsMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.disclosure.PdshChevron
import com.phonedsh.ui.surface.SETTINGS_CLOSE_GLYPH
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsGroupedRow
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsNavAction
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** The TV families the host's port evidence can distinguish (iOS `TVCandidate.Kind`). */
public enum class AndroidAdbCandidateKind(public val label: String) {
    ANDROID_TV("Android TV"),
    CAST("Google Cast"),
    AIRPLAY("AirPlay"),
    ROKU("Roku"),
    SMART_TV("智能电视"),
    UNKNOWN("未知类型"),
}

/**
 * One TV-shaped endpoint the host's scan found, reduced to what the page shows.
 *
 * `controllable` is evidence, not permission: it is true only when the ADB port
 * answered. An open media port on another port says "像电视", never "可控制".
 */
@Immutable
public data class AndroidAdbCandidate(
    /** Stable key; the host uses `host:port` like iOS `TVCandidate.id`. */
    public val id: String,
    public val host: String,
    public val port: Int,
    public val displayName: String,
    public val kind: AndroidAdbCandidateKind = AndroidAdbCandidateKind.UNKNOWN,
    public val controllable: Boolean = false,
)

/** Progress of one candidate connection, mirroring iOS `TVConnectPhase`. */
@Immutable
public sealed interface AndroidAdbConnectPhase {
    /** A dial/ADB attempt is running; no authorization prompt has been observed yet. */
    public data object Probing : AndroidAdbConnectPhase

    /** The TV has not accepted this phone's key yet; the host retries until 90 s. */
    public data class AwaitingAuthorization(public val elapsedSeconds: Int) : AndroidAdbConnectPhase

    /** The TV answered with its model and the target was saved. */
    public data class Connected(public val model: String) : AndroidAdbConnectPhase

    /** A non-authorization failure, or the authorization deadline, with its cause. */
    public data class Failed(public val message: String) : AndroidAdbConnectPhase
}

/** True while the row shows progress and 取消 instead of a fresh 连接. */
public val AndroidAdbConnectPhase.inProgress: Boolean
    get() = this is AndroidAdbConnectPhase.Probing || this is AndroidAdbConnectPhase.AwaitingAuthorization

/** The host's saved target and the last operation's status line. */
@Immutable
public data class AndroidAdbFacts(
    /** False when this host has no ADB server wired; every control is then disabled. */
    public val available: Boolean = false,
    public val enabled: Boolean = false,
    public val host: String = "",
    public val port: Int = 5555,
    /** 连接状态; empty hides the section (iOS `!status.isEmpty`). */
    public val status: String = "",
    public val failed: Boolean = false,
    public val busy: Boolean = false,
    /** Bumped when the saved target changes, so the drafts re-read it. */
    public val revision: Int = 0,
    /** 发现的电视: the last scan's candidates, in the host's display order. */
    public val candidates: List<AndroidAdbCandidate> = emptyList(),
    /** True while the host's foreground scan runs (iOS `scanning`). */
    public val scanning: Boolean = false,
    /** Per-candidate phase, keyed by [AndroidAdbCandidate.id]; an absent key is idle. */
    public val connectionPhases: Map<String, AndroidAdbConnectPhase> = emptyMap(),
) {
    override fun toString(): String = "AndroidAdbFacts(available=$available, enabled=$enabled, busy=$busy)"
}

/** The drafts the page sends; the host validates and parses [port]. */
@Immutable
public data class AndroidAdbDraft(public val enabled: Boolean, public val host: String, public val port: String)

@Composable
public fun AndroidADBSettingsPage(
    facts: AndroidAdbFacts,
    onBack: () -> Unit,
    onSave: (AndroidAdbDraft) -> Unit,
    onCheck: (AndroidAdbDraft) -> Unit,
    onCancel: () -> Unit,
    onScan: () -> Unit,
    onConnect: (AndroidAdbCandidate) -> Unit,
    onCancelConnection: () -> Unit,
    onOpenTvBot: (() -> Unit)? = null,
    onOpenTvMotionController: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val freshTarget = facts.available && facts.host.isBlank() && facts.revision == 0
    var enabled by remember { mutableStateOf(facts.enabled || freshTarget) }
    var host by remember { mutableStateOf(facts.host) }
    var port by remember { mutableStateOf(facts.port.toString()) }
    LaunchedEffect(facts.revision) {
        enabled = facts.enabled || (facts.available && facts.host.isBlank() && facts.revision == 0)
        host = facts.host
        port = facts.port.toString()
    }
    val draft = AndroidAdbDraft(enabled, host, port)
    val busy = facts.busy || !facts.available
    val connecting = facts.connectionPhases.values.any { it.inProgress }
    val scanEnabled = facts.available && !facts.busy && !facts.scanning && !connecting
    val connectEnabled = facts.available && !facts.busy && !connecting
    var showOtherCandidates by remember { mutableStateOf(false) }
    val primaryCandidates = facts.candidates.filter(::isLikelyAndroidTvCandidate)
    val otherCandidates = facts.candidates.filterNot(::isLikelyAndroidTvCandidate)
    LaunchedEffect(facts.available) {
        if (facts.available && !facts.busy && !facts.scanning && !connecting) onScan()
    }
    val tokens = LocalUiTokens.current
    val cardInset = tokens.spacing.cardInset
    SettingsSubPageFrame(
        title = "Android ADB",
        backGlyph = SETTINGS_CLOSE_GLYPH,
        onBack = onBack,
        rootTag = UiPageTags.ANDROID_ADB_ROOT,
        modifier = modifier,
        trailing = {
            com.phonedsh.ui.surface.SettingsNavIconAction(
                icon = com.phonedsh.ui.icon.PdshIcon.CHECK,
                onClick = { onSave(draft) },
                a11yLabel = "保存",
                tag = UiPageTags.ANDROID_ADB_SAVE,
                enabled = !busy && !connecting,
            )
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(UiPageTags.ANDROID_ADB_LIST),
            verticalArrangement = Arrangement.Top,
            contentPadding = PaddingValues(bottom = AdbSettingsMetrics.androidADBSettingsPaddingBottom),
        ) {
            item(key = "discover.header") {
                SettingsSectionLabel(
                    "发现的电视",
                    tag = UiPageTags.ANDROID_ADB_DISCOVERED_SECTION,
                )
            }
            item(key = "discover.card") {
                val showEmptyNote = !facts.scanning && primaryCandidates.isEmpty()
                val hasBelowScan = facts.scanning || showEmptyNote || primaryCandidates.isNotEmpty() || otherCandidates.isNotEmpty()
                SettingsGroupCard {
                    AdbActionRow(
                        title = "扫描局域网",
                        enabled = scanEnabled,
                        accent = true,
                        dividerBelow = hasBelowScan,
                        trailing = if (facts.scanning) {
                            {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(AdbSettingsMetrics.androidADBSettingsSize),
                                    strokeWidth = AdbSettingsMetrics.androidADBSettingsStroke,
                                    color = tokens.colors.accent,
                                )
                            }
                        } else null,
                        modifier = Modifier.testTag(UiPageTags.ANDROID_ADB_SCAN),
                        onClick = onScan,
                    )
                    if (facts.scanning) {
                        AdbCardNoteRow(
                            text = "正在查找局域网里的电视…",
                            dividerBelow = primaryCandidates.isNotEmpty() || otherCandidates.isNotEmpty(),
                            modifier = Modifier.testTag(UiPageTags.ANDROID_ADB_SCANNING),
                        )
                    }
                    if (showEmptyNote) {
                        AdbCardNoteRow(
                            text = if (otherCandidates.isEmpty()) "尚未发现电视" else "尚未发现可连接的 Android 电视",
                            dividerBelow = otherCandidates.isNotEmpty(),
                            modifier = Modifier.testTag(UiPageTags.ANDROID_ADB_SCAN_EMPTY),
                        )
                    }
                    primaryCandidates.forEachIndexed { index, candidate ->
                        val phase = facts.connectionPhases[candidate.id]
                        AdbCandidateRow(
                            candidate = candidate,
                            phase = phase,
                            connectEnabled = connectEnabled,
                            onConnect = onConnect,
                            onCancelConnection = onCancelConnection,
                        )
                        if (index < primaryCandidates.lastIndex || otherCandidates.isNotEmpty()) {
                            SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
                        }
                    }
                    if (otherCandidates.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                                .clickable(role = Role.Button) { showOtherCandidates = !showOtherCandidates }
                                .testTag(UiPageTags.ANDROID_ADB_OTHER_TOGGLE)
                                .padding(horizontal = cardInset, vertical = tokens.spacing.iconText),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
                        ) {
                            BasicText(
                                text = "其他设备（${otherCandidates.size}）",
                                style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            PdshChevron(
                                expanded = showOtherCandidates,
                                tint = tokens.colors.textPlaceholder,
                            )
                        }
                        if (showOtherCandidates) {
                            otherCandidates.forEach { candidate ->
                                SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
                                val phase = facts.connectionPhases[candidate.id]
                                AdbCandidateRow(
                                    candidate = candidate,
                                    phase = phase,
                                    connectEnabled = connectEnabled,
                                    onConnect = onConnect,
                                    onCancelConnection = onCancelConnection,
                                )
                            }
                        }
                    }
                }
            }
            item(key = "manual.header") {
                SettingsSectionLabel(
                    "手动添加（高级）",
                    tag = UiPageTags.ANDROID_ADB_MANUAL_SECTION,
                )
            }
            item(key = "manual.card") {
                SettingsGroupCard {
                    Row(
                        modifier = adbToggleModifier(enabled, facts.available) { enabled = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = "允许控制 Android",
                            modifier = Modifier.weight(1f),
                            style = adbLabelStyle(),
                        )
                        Switch(checked = enabled, enabled = facts.available, onCheckedChange = null)
                    }
                    SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
                    AdbTextField(
                        host,
                        "Android IP 地址或主机名",
                        KeyboardType.Uri,
                        UiPageTags.ANDROID_ADB_HOST,
                    ) { host = it }
                    SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
                    AdbTextField(
                        port,
                        "ADB 端口",
                        KeyboardType.Number,
                        UiPageTags.ANDROID_ADB_PORT,
                    ) { port = it }
                    SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
                    AdbActionRow(
                        title = "测试连接",
                        value = if (facts.busy) "正在连接…" else null,
                        enabled = !busy && enabled && host.isNotBlank(),
                        accent = true,
                        dividerBelow = true,
                        modifier = Modifier.testTag(UiPageTags.ANDROID_ADB_CHECK),
                        onClick = { onCheck(draft) },
                    )
                    AdbActionRow(
                        title = "停止当前 Android 操作",
                        enabled = facts.available,
                        accent = false,
                        destructive = true,
                        dividerBelow = false,
                        modifier = Modifier.testTag(UiPageTags.ANDROID_ADB_CANCEL),
                        onClick = onCancel,
                    )
                }
            }
            if (facts.status.isNotEmpty()) {
                item(key = "status.header") {
                    SettingsSectionLabel("连接状态")
                }
                item(key = "status.card") {
                    SettingsGroupCard {
                        BasicText(
                            text = facts.status,
                            style = adbLabelStyle().copy(
                                color = if (facts.failed) tokens.colors.danger else tokens.colors.primary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(UiPageTags.ANDROID_ADB_STATUS)
                                .padding(horizontal = cardInset, vertical = AdbSettingsMetrics.androidADBSettingsPaddingV),
                        )
                    }
                }
            }
            if (onOpenTvBot != null || onOpenTvMotionController != null) {
                item(key = "tv_motion.header") {
                    SettingsSectionLabel("电视遥控")
                }
                item(key = "tv_motion.open") {
                    SettingsGroupCard {
                        if (onOpenTvBot != null) {
                            SettingsGroupedRow(
                                title = "打开当前电视对话",
                                value = null,
                                chevron = true,
                                dividerBelow = onOpenTvMotionController != null,
                                onClick = onOpenTvBot,
                            )
                        }
                        if (onOpenTvMotionController != null) {
                            SettingsGroupedRow(
                                title = "电视遥控",
                                value = null,
                                chevron = true,
                                dividerBelow = false,
                                onClick = onOpenTvMotionController,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdbActionRow(
    title: String,
    enabled: Boolean,
    accent: Boolean,
    dividerBelow: Boolean,
    modifier: Modifier = Modifier,
    value: String? = null,
    destructive: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val cardInset = tokens.spacing.cardInset
    val ink = when {
        !enabled -> tokens.colors.textTertiary
        destructive -> tokens.colors.danger
        accent -> tokens.colors.accent
        else -> tokens.colors.primary
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = cardInset, vertical = tokens.spacing.iconText),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
        ) {
            BasicText(
                text = title,
                style = LocalUiType.current.body.copy(
                    color = ink,
                    fontWeight = if (accent) FontWeight.Medium else FontWeight.Normal,
                ),
                modifier = Modifier.weight(1f),
            )
            if (value != null) {
                BasicText(
                    text = value,
                    style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                )
            }
            trailing?.invoke()
        }
        if (dividerBelow) {
            SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
        }
    }
}

@Composable
private fun AdbCardNoteRow(
    text: String,
    dividerBelow: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val cardInset = tokens.spacing.cardInset
    Column(modifier = Modifier.fillMaxWidth()) {
        BasicText(
            text = text,
            style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = cardInset, vertical = AdbSettingsMetrics.adbCardNoteRowPaddingV),
        )
        if (dividerBelow) {
            SettingsHairline(modifier = Modifier.padding(horizontal = cardInset))
        }
    }
}

@Composable
private fun AdbCandidateRow(
    candidate: AndroidAdbCandidate,
    phase: AndroidAdbConnectPhase?,
    connectEnabled: Boolean,
    onConnect: (AndroidAdbCandidate) -> Unit,
    onCancelConnection: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val cardInset = tokens.spacing.cardInset
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiPageTags.ANDROID_ADB_CANDIDATE_PREFIX + candidate.id)
            .padding(horizontal = cardInset, vertical = AdbSettingsMetrics.adbCandidateRowPaddingV),
        verticalArrangement = Arrangement.spacedBy(AdbSettingsMetrics.adbCandidateRowSpacing),
    ) {
        BasicText(
            text = candidate.displayName,
            style = adbLabelStyle().copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.fillMaxWidth(),
        )
        val endpoint = "${candidate.host}:${candidate.port}"
        if (!candidate.displayName.contains(candidate.host, ignoreCase = true)) {
            BasicText(
                text = endpoint,
                style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        when (phase) {
            AndroidAdbConnectPhase.Probing ->
                AdbPhaseText("正在连接…", candidate.id, tokens.colors.textSecondary)
            is AndroidAdbConnectPhase.AwaitingAuthorization ->
                AdbPhaseText(
                    "请在电视上点“允许”…（已等待 ${phase.elapsedSeconds} 秒）",
                    candidate.id,
                    tokens.colors.textSecondary,
                )
            is AndroidAdbConnectPhase.Connected ->
                AdbPhaseText("已连接：${phase.model}", candidate.id, tokens.colors.accent)
            is AndroidAdbConnectPhase.Failed -> AdbPhaseText(phase.message, candidate.id, tokens.colors.danger)
            null -> Unit
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = AdbSettingsMetrics.adbCandidateRowPaddingTop),
            horizontalArrangement = Arrangement.spacedBy(AdbSettingsMetrics.adbCandidateRowSpacing8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (connectEnabled) tokens.colors.accent.copy(alpha = 0.12f)
                        else tokens.colors.input,
                    )
                    .clickable(enabled = connectEnabled, role = Role.Button) { onConnect(candidate) }
                    .testTag(UiPageTags.ANDROID_ADB_CONNECT_PREFIX + candidate.id)
                    .padding(horizontal = AdbSettingsMetrics.adbCandidateRowPaddingH, vertical = AdbSettingsMetrics.adbCandidateRowPaddingV6),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "连接",
                    style = LocalUiType.current.secondary.copy(
                        fontWeight = FontWeight.Medium,
                        color = if (connectEnabled) tokens.colors.accent else tokens.colors.textTertiary,
                    ),
                )
            }
            if (phase != null && phase.inProgress) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.colors.input)
                        .border(tokens.stroke.hairline, tokens.colors.border, CircleShape)
                        .clickable(role = Role.Button, onClick = onCancelConnection)
                        .testTag(UiPageTags.ANDROID_ADB_CANCEL_CONNECT_PREFIX + candidate.id)
                        .padding(horizontal = AdbSettingsMetrics.adbCandidateRowPaddingH, vertical = AdbSettingsMetrics.adbCandidateRowPaddingV6),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "取消",
                        style = LocalUiType.current.secondary.copy(
                            fontWeight = FontWeight.Medium,
                            color = tokens.colors.danger,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun AdbPhaseText(text: String, candidateId: String, ink: androidx.compose.ui.graphics.Color) {
    BasicText(
        text = text,
        style = settingsFootnoteStyle().copy(color = ink),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiPageTags.ANDROID_ADB_PHASE_PREFIX + candidateId),
    )
}

private fun isLikelyAndroidTvCandidate(candidate: AndroidAdbCandidate): Boolean =
    candidate.controllable || candidate.kind == AndroidAdbCandidateKind.ANDROID_TV

@Composable
private fun adbLabelStyle() = LocalUiType.current.body.copy(color = LocalUiTokens.current.colors.primary)

@Composable
private fun adbToggleModifier(checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit): Modifier {
    val tokens = LocalUiTokens.current
    return Modifier
        .fillMaxWidth()
        .testTag(UiPageTags.ANDROID_ADB_TOGGLE)
        .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onToggle)
        .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
        .padding(horizontal = tokens.spacing.cardInset, vertical = tokens.spacing.iconText)
}

/** One plain input row inside the grouped card; vertically centered with clean inset. */
@Composable
private fun AdbTextField(
    value: String,
    placeholder: String,
    keyboard: KeyboardType,
    tag: String,
    onValueChange: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        textStyle = settingsValueStyle().copy(color = tokens.colors.primary),
        cursorBrush = SolidColor(tokens.colors.accent),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .heightIn(min = tokens.geometry.pageRowMinHeight)
            .padding(horizontal = tokens.spacing.cardInset, vertical = tokens.spacing.iconText),
        decorationBox = { inner ->
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    BasicText(text = placeholder, style = settingsValueStyle().copy(color = tokens.colors.tertiary))
                }
                inner()
            }
        },
    )
}
