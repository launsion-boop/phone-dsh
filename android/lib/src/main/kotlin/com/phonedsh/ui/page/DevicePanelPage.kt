// Native device control panel page aligned with spec/device/v1/device-panel.md.
// SPDX-License-Identifier: MIT
//
// Core safety invariants (device-panel.md §2, §3, §4):
//  1. Opening this page, recomposing, or switching devices NEVER invokes any Link tool
//     automatically (zero LaunchedEffect tool calls).
//  2. Form drafts start unset and are never presented as the device's current hardware state.
//  3. Required editors must all be explicitly set before the submit button enables;
//     unset optional editors are omitted from the submitted JSON arguments.
package com.phonedsh.ui.page

import com.phonedsh.ui.DevicePanelMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.domain.device.panel.DevicePanelEditor
import com.phonedsh.domain.device.panel.DevicePanelJsonValue
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.LocalUiTokens
import java.util.Locale
import kotlin.math.roundToLong

public object DevicePanelPageTags {
    public const val ROOT: String = "pdsh.device_panel.root"
    public const val EMPTY: String = "pdsh.device_panel.empty"
    public const val BANNER: String = "pdsh.device_panel.banner"
    public const val DRAFT_DISCLAIMER: String = "pdsh.device_panel.draft_disclaimer"
    public fun presetButton(controlId: String): String = "pdsh.device_panel.preset.$controlId"
    public fun submitButton(controlId: String): String = "pdsh.device_panel.submit.$controlId"
    public fun toggleOption(controlId: String, arg: String, value: Boolean): String =
        "pdsh.device_panel.toggle.$controlId.$arg.$value"
    public fun pickerOption(controlId: String, arg: String, option: String): String =
        "pdsh.device_panel.picker.$controlId.$arg.$option"
    public fun sliderActivate(controlId: String, arg: String): String =
        "pdsh.device_panel.slider.$controlId.$arg"
}

/** One rendered control card on [DevicePanelPage]. */
@Immutable
public data class DevicePanelControlState(
    public val id: String,
    public val tool: String,
    public val label: String,
    public val group: String? = null,
    public val preset: DevicePanelJsonValue.Obj? = null,
    public val editors: List<DevicePanelEditor> = emptyList(),
    public val titles: Map<String, String> = emptyMap(),
)

/** Snapshot input for [DevicePanelPage]; owned by the host. */
@Immutable
public data class DevicePanelPageFacts(
    public val deviceId: String,
    public val deviceName: String,
    public val connected: Boolean,
    public val title: String? = null,
    public val controls: List<DevicePanelControlState> = emptyList(),
    public val busyTool: String? = null,
    public val statusMessage: String? = null,
    public val isError: Boolean = false,
)

/**
 * Builds the JSON arguments object from user-entered [drafts] for [editors].
 * Returns `null` if any required editor has not been explicitly set by the user.
 * Unset optional editors are omitted from the returned object.
 */
public fun buildDevicePanelSubmission(
    editors: List<DevicePanelEditor>,
    drafts: Map<String, DevicePanelJsonValue>,
): DevicePanelJsonValue.Obj? {
    val members = LinkedHashMap<String, DevicePanelJsonValue>()
    for (editor in editors) {
        val value = drafts[editor.arg]
        if (value == null) {
            if (editor.required) return null
            continue
        }
        members[editor.arg] = value
    }
    return DevicePanelJsonValue.Obj(members)
}

@Composable
public fun DevicePanelPage(
    facts: DevicePanelPageFacts,
    onBack: () -> Unit,
    onInvokeTool: (tool: String, arguments: DevicePanelJsonValue.Obj) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val navTitle = facts.title?.takeIf { it.isNotBlank() } ?: facts.deviceName.ifBlank { "设备面板" }
    // Draft inputs are keyed per (deviceId, controlId) and always start empty:
    // never pre-filled as if representing current hardware state.
    var draftsByControl by remember(facts.deviceId) {
        mutableStateOf<Map<String, Map<String, DevicePanelJsonValue>>>(emptyMap())
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(DevicePanelPageTags.ROOT),
    ) {
        SettingsNavBar(
            title = navTitle,
            onBack = onBack,
        )
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(top = DevicePanelMetrics.devicePanelPaddingTop, bottom = DevicePanelMetrics.devicePanelPaddingBottom),
            verticalArrangement = Arrangement.spacedBy(DevicePanelMetrics.devicePanelSpacing),
        ) {
            if (!facts.connected) {
                item(key = "panel.disconnected") {
                    SettingsGroupCard {
                        BasicText(
                            text = "设备未连接，请连接后再执行面板操作。",
                            style = settingsFootnoteStyle().copy(
                                fontSize = DevicePanelMetrics.devicePanelTextSize,
                                color = tokens.colors.pageWarning,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DevicePanelMetrics.devicePanelPaddingH, vertical = DevicePanelMetrics.devicePanelPaddingV),
                        )
                    }
                }
            }

            if (!facts.statusMessage.isNullOrBlank()) {
                item(key = "panel.banner") {
                    SettingsGroupCard {
                        BasicText(
                            text = facts.statusMessage,
                            style = settingsFootnoteStyle().copy(
                                fontSize = DevicePanelMetrics.devicePanelTextSize,
                                color = if (facts.isError) tokens.colors.pageWarning else tokens.colors.textPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(DevicePanelPageTags.BANNER)
                                .padding(horizontal = DevicePanelMetrics.devicePanelPaddingH, vertical = DevicePanelMetrics.devicePanelPaddingV13),
                        )
                    }
                }
            }

            if (facts.controls.isEmpty()) {
                item(key = "panel.empty") {
                    SettingsGroupCard {
                        BasicText(
                            text = "当前设备暂无可展示的面板控件。",
                            style = settingsFootnoteStyle().copy(
                                fontSize = DevicePanelMetrics.devicePanelTextSize,
                                color = tokens.colors.textSecondary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(DevicePanelPageTags.EMPTY)
                                .padding(horizontal = DevicePanelMetrics.devicePanelPaddingH, vertical = DevicePanelMetrics.devicePanelPaddingV18),
                        )
                    }
                }
            } else {
                val hasFormControls = facts.controls.any { it.preset == null && it.editors.isNotEmpty() }
                if (hasFormControls) {
                    item(key = "panel.disclaimer") {
                        BasicText(
                            text = "以下表单输入仅作为待发送参数，不代表设备当前状态；仅在点按执行后才会发送。",
                            style = settingsFootnoteStyle().copy(
                                fontSize = DevicePanelMetrics.devicePanelTextSize12,
                                color = tokens.colors.textSecondary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(DevicePanelPageTags.DRAFT_DISCLAIMER)
                                .padding(horizontal = DevicePanelMetrics.devicePanelPaddingH20),
                        )
                    }
                }

                items(items = facts.controls, key = { it.id }) { control ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (!control.group.isNullOrBlank()) {
                            SettingsSectionLabel(title = control.group, indent = DevicePanelMetrics.devicePanelIndent)
                        }
                        val controlDrafts = draftsByControl[control.id].orEmpty()
                        DevicePanelControlCard(
                            control = control,
                            connected = facts.connected,
                            busy = facts.busyTool != null,
                            isThisBusy = facts.busyTool == control.tool,
                            drafts = controlDrafts,
                            onDraftChange = { arg, value ->
                                val nextControlDrafts = LinkedHashMap(controlDrafts)
                                if (value == null) nextControlDrafts.remove(arg) else nextControlDrafts[arg] = value
                                val nextAll = LinkedHashMap(draftsByControl)
                                nextAll[control.id] = nextControlDrafts
                                draftsByControl = nextAll
                            },
                            onInvokeTool = onInvokeTool,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DevicePanelControlCard(
    control: DevicePanelControlState,
    connected: Boolean,
    busy: Boolean,
    isThisBusy: Boolean,
    drafts: Map<String, DevicePanelJsonValue>,
    onDraftChange: (arg: String, value: DevicePanelJsonValue?) -> Unit,
    onInvokeTool: (tool: String, arguments: DevicePanelJsonValue.Obj) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val preset = control.preset
    SettingsGroupCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DevicePanelMetrics.devicePanelControlCardPaddingH, vertical = DevicePanelMetrics.devicePanelControlCardPaddingV),
            verticalArrangement = Arrangement.spacedBy(DevicePanelMetrics.devicePanelControlCardSpacing),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(DevicePanelMetrics.devicePanelControlCardSpacing2)) {
                    BasicText(
                        text = control.label,
                        style = settingsLabelStyle().copy(
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = control.tool,
                        style = settingsFootnoteStyle().copy(
                            fontSize = DevicePanelMetrics.devicePanelControlCardTextSize,
                            color = tokens.colors.textSecondary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (preset != null) {
                    val enabled = connected && !busy
                    ActionPillButton(
                        text = if (isThisBusy) "执行中…" else "执行",
                        enabled = enabled,
                        tag = DevicePanelPageTags.presetButton(control.id),
                        onClick = { onInvokeTool(control.tool, preset) },
                    )
                }
            }

            if (preset == null) {
                for (editor in control.editors) {
                    val fieldTitle = control.titles[editor.arg] ?: editor.arg
                    val current = drafts[editor.arg]
                    when (editor) {
                        is DevicePanelEditor.Toggle -> ToggleDraftEditor(
                            controlId = control.id,
                            title = fieldTitle,
                            editor = editor,
                            current = (current as? DevicePanelJsonValue.Bool)?.value,
                            onSelect = { onDraftChange(editor.arg, DevicePanelJsonValue.Bool(it)) },
                        )
                        is DevicePanelEditor.Slider -> SliderDraftEditor(
                            controlId = control.id,
                            title = fieldTitle,
                            editor = editor,
                            current = (current as? DevicePanelJsonValue.Number)?.value,
                            onSelect = { num ->
                                val encoded = if (editor.integer) {
                                    val rounded = num.roundToLong()
                                    DevicePanelJsonValue.Number(rounded.toDouble(), rounded.toString())
                                } else {
                                    DevicePanelJsonValue.Number(num, num.toString())
                                }
                                onDraftChange(editor.arg, encoded)
                            },
                        )
                        is DevicePanelEditor.Picker -> PickerDraftEditor(
                            controlId = control.id,
                            title = fieldTitle,
                            editor = editor,
                            current = (current as? DevicePanelJsonValue.Str)?.value,
                            onSelect = { onDraftChange(editor.arg, DevicePanelJsonValue.Str(it)) },
                        )
                    }
                }
                val submission = buildDevicePanelSubmission(control.editors, drafts)
                val canSubmit = connected && !busy && submission != null
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    ActionPillButton(
                        text = if (isThisBusy) "发送中…" else "发送",
                        enabled = canSubmit,
                        tag = DevicePanelPageTags.submitButton(control.id),
                        onClick = {
                            if (submission != null) onInvokeTool(control.tool, submission)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleDraftEditor(
    controlId: String,
    title: String,
    editor: DevicePanelEditor.Toggle,
    current: Boolean?,
    onSelect: (Boolean) -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(
            text = if (editor.required) "$title *" else title,
            style = settingsLabelStyle().copy(fontSize = DevicePanelMetrics.toggleDraftEditorTextSize, color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(DevicePanelMetrics.toggleDraftEditorSpacing)) {
            ChoiceChip(
                text = "开",
                selected = current == true,
                tag = DevicePanelPageTags.toggleOption(controlId, editor.arg, true),
                onClick = { onSelect(true) },
            )
            ChoiceChip(
                text = "关",
                selected = current == false,
                tag = DevicePanelPageTags.toggleOption(controlId, editor.arg, false),
                onClick = { onSelect(false) },
            )
        }
    }
}

@Composable
private fun SliderDraftEditor(
    controlId: String,
    title: String,
    editor: DevicePanelEditor.Slider,
    current: Double?,
    onSelect: (Double) -> Unit,
) {
    val tokens = LocalUiTokens.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(DevicePanelMetrics.sliderDraftEditorSpacing)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = if (editor.required) "$title *" else title,
                style = settingsLabelStyle().copy(fontSize = DevicePanelMetrics.sliderDraftEditorTextSize, color = tokens.colors.textPrimary),
            )
            val valueText = when {
                current == null -> "未设置"
                editor.integer -> current.roundToLong().toString()
                else -> String.format(Locale.US, "%.2f", current)
            }
            BasicText(
                text = valueText,
                style = settingsValueStyle().copy(fontSize = DevicePanelMetrics.sliderDraftEditorTextSize13, color = tokens.colors.textSecondary),
            )
        }
        val minF = editor.min.toFloat()
        val maxF = editor.max.toFloat()
        if (current == null) {
            ChoiceChip(
                text = "点击设置数值",
                selected = false,
                tag = DevicePanelPageTags.sliderActivate(controlId, editor.arg),
                onClick = { onSelect(editor.min) },
            )
        } else {
            Slider(
                value = current.toFloat().coerceIn(minF, maxF),
                onValueChange = { onSelect(it.toDouble()) },
                valueRange = minF..maxF,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(DevicePanelPageTags.sliderActivate(controlId, editor.arg)),
            )
        }
    }
}

@Composable
private fun PickerDraftEditor(
    controlId: String,
    title: String,
    editor: DevicePanelEditor.Picker,
    current: String?,
    onSelect: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(DevicePanelMetrics.pickerDraftEditorSpacing)) {
        BasicText(
            text = if (editor.required) "$title *" else title,
            style = settingsLabelStyle().copy(fontSize = DevicePanelMetrics.pickerDraftEditorTextSize, color = tokens.colors.textPrimary),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(DevicePanelMetrics.pickerDraftEditorSpacing8),
        ) {
            for (option in editor.options) {
                ChoiceChip(
                    text = option,
                    selected = current == option,
                    tag = DevicePanelPageTags.pickerOption(controlId, editor.arg, option),
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

@Composable
private fun ChoiceChip(
    text: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val bg = if (selected) tokens.colors.textPrimary else tokens.colors.userBubble
    val fg = if (selected) tokens.colors.page else tokens.colors.textPrimary
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = DevicePanelMetrics.choiceChipMinHeight)
            .clip(RoundedCornerShape(DevicePanelMetrics.choiceChipRadius))
            .background(bg)
            .border(width = DevicePanelMetrics.choiceChipWidth, color = tokens.colors.userBubble, shape = RoundedCornerShape(DevicePanelMetrics.choiceChipRadius))
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = DevicePanelMetrics.choiceChipPaddingH, vertical = DevicePanelMetrics.choiceChipPaddingV),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = settingsLabelStyle().copy(
                fontSize = DevicePanelMetrics.choiceChipTextSize,
                fontWeight = FontWeight.Medium,
                color = fg,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun ActionPillButton(
    text: String,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val bg = if (enabled) tokens.colors.textPrimary else tokens.colors.userBubble.copy(alpha = 0.5f)
    val fg = if (enabled) tokens.colors.page else tokens.colors.tertiary
    Box(
        modifier = Modifier
            .height(DevicePanelMetrics.actionPillButtonHeight)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = DevicePanelMetrics.actionPillButtonPaddingH),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = settingsLabelStyle().copy(
                fontSize = DevicePanelMetrics.actionPillButtonTextSize,
                fontWeight = FontWeight.SemiBold,
                color = fg,
            ),
            maxLines = 1,
        )
    }
}
