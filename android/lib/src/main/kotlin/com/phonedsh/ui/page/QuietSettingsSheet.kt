// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshDivider
import com.phonedsh.ui.components.PdshSection
import com.phonedsh.ui.i18n.BasicText
import com.phonedsh.ui.i18n.Text
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/**
 * The App 设置 page's 勿扰 group (P09 `bot-info.md` 打扰设置): the global
 * `ProactiveSettings` values every Bot shares. Times are `HH:mm`.
 */
public data class QuietSettingsState(
    val dnd: Boolean,
    val quietStart: String,
    val quietEnd: String,
)

/** Test tags of the 夜间安静 sheet (`settings.quiet.start` / `settings.quiet.end`). */
public object QuietSettingsTags {
    public const val DND: String = "settings.dnd"
    public const val QUIET: String = "settings.quiet"
    public const val START: String = "settings.quiet.start"
    public const val END: String = "settings.quiet.end"
    public const val DONE: String = "settings.quiet.done"
}

private enum class QuietTimeField { START, END }

/** Bottom sheet: the start and end of 夜间安静, saved together on 完成 (compact pill rows matching iOS). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuietHoursSheet(
    start: String,
    end: String,
    native: (String, String) -> String,
    onDismiss: () -> Unit,
    onDone: (start: String, end: String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    var startHour by remember(start) { mutableStateOf(hour(start, 23)) }
    var startMinute by remember(start) { mutableStateOf(minute(start)) }
    var endHour by remember(end) { mutableStateOf(hour(end, 8)) }
    var endMinute by remember(end) { mutableStateOf(minute(end)) }
    var editingField by remember { mutableStateOf<QuietTimeField?>(null) }

    com.phonedsh.ui.sheet.PdshSheet(pageId = QuietSettingsTags.QUIET, onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = HomeMetrics.chromeInset),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = tokens.geometry.pageOuterMarginH),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.colors.userBubble)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .padding(horizontal = tokens.spacing.cardInset, vertical = tokens.spacing.iconText),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = native("取消", "Cancel"),
                        style = type.secondary.copy(
                            fontWeight = FontWeight.Medium,
                            color = tokens.colors.textPrimary,
                        ),
                    )
                }
                BasicText(
                    text = native("夜间安静", "Quiet hours"),
                    style = type.headline.copy(
                        color = tokens.colors.textPrimary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    ),
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.colors.primaryButton)
                        .clickable(role = Role.Button) {
                            onDone(text(startHour, startMinute), text(endHour, endMinute))
                        }
                        .padding(horizontal = tokens.spacing.cardInset, vertical = tokens.spacing.iconText)
                        .testTag(QuietSettingsTags.DONE),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = native("完成", "Done"),
                        style = type.secondary.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.primaryButtonInk,
                        ),
                    )
                }
            }

            PdshSection {
                QuietTimePillRow(
                    label = native("开始", "From"),
                    value = text(startHour, startMinute),
                    tag = QuietSettingsTags.START,
                    onClick = { editingField = QuietTimeField.START },
                )
                PdshDivider(inset = DsSpace.s16)
                QuietTimePillRow(
                    label = native("结束", "To"),
                    value = text(endHour, endMinute),
                    tag = QuietSettingsTags.END,
                    onClick = { editingField = QuietTimeField.END },
                )
            }
        }
    }

    editingField?.let { field ->
        val initHour = if (field == QuietTimeField.START) startHour else endHour
        val initMinute = if (field == QuietTimeField.START) startMinute else endMinute
        val pickerState = rememberTimePickerState(initHour, initMinute, is24Hour = true)
        AlertDialog(
            onDismissRequest = { editingField = null },
            title = {
                Text(
                    if (field == QuietTimeField.START) {
                        native("开始时间", "Start time")
                    } else {
                        native("结束时间", "End time")
                    },
                )
            },
            text = { TimeInput(state = pickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (field == QuietTimeField.START) {
                            startHour = pickerState.hour
                            startMinute = pickerState.minute
                        } else {
                            endHour = pickerState.hour
                            endMinute = pickerState.minute
                        }
                        editingField = null
                    },
                ) { Text(native("确定", "OK")) }
            },
            dismissButton = {
                TextButton(onClick = { editingField = null }) {
                    Text(native("取消", "Cancel"))
                }
            },
        )
    }
}

@Composable
private fun QuietTimePillRow(
    label: String,
    value: String,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HomeMetrics.listRowHeight)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = DsSpace.s16, vertical = tokens.spacing.iconText)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = type.homeBody.copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(tokens.radius.card))
                .background(tokens.colors.userBubble)
                .padding(horizontal = HomeMetrics.paragraphGap, vertical = tokens.spacing.badgeInsetV),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = value,
                style = type.homeBody.copy(
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
            )
        }
    }
}

private fun hour(text: String, fallback: Int): Int =
    text.substringBefore(':').toIntOrNull()?.takeIf { it in 0..23 } ?: fallback

private fun minute(text: String): Int =
    text.substringAfter(':', "").toIntOrNull()?.takeIf { it in 0..59 } ?: 0

private fun text(hour: Int, minute: Int): String = "%02d:%02d".format(hour, minute)
