// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TvMotionConnectionEditor(
    host: String,
    portText: String,
    deviceName: String,
    isMotionTab: Boolean,
    languageId: String?,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onDeviceNameChange: (String) -> Unit,
    onApply: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(TvMotionPalette.Surface)
            .border(1.dp, TvMotionPalette.Border, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EditorRow(
            label = TvMotionStrings.tvIpLabel(languageId),
            value = host,
            placeholder = "192.168.x.x",
            onValueChange = onHostChange,
        )
        if (!isMotionTab) {
            EditorRow(
                label = TvMotionStrings.adbPortLabel(languageId),
                value = portText,
                placeholder = "5555",
                keyboardType = KeyboardType.Number,
                onValueChange = onPortChange,
            )
        } else {
            EditorRow(
                label = TvMotionStrings.gamepadNameLabel(languageId),
                value = deviceName,
                placeholder = "Android-1P",
                onValueChange = onDeviceNameChange,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvMotionPalette.AccentBlue)
                    .clickable(onClick = onApply)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                BasicText(
                    text = if (isMotionTab) {
                        TvMotionStrings.applyReconnect(languageId)
                    } else {
                        TvMotionStrings.connectAdb(languageId)
                    },
                    style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

@Composable
internal fun TvMotionReconnectBanner(
    state: TvAdbRemoteUiState,
    languageId: String?,
    onConnect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(TvMotionPalette.Amber.copy(alpha = 0.13f))
            .border(1.dp, TvMotionPalette.Amber.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = state.statusMessage.ifEmpty {
                TvMotionStrings.disconnectedBanner(languageId, state.host, state.portText)
            },
            style = TextStyle(color = Color(0xFFFFD68A), fontSize = 12.5.sp),
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(9.dp))
                .background(TvMotionPalette.Amber)
                .clickable(enabled = state.connectionState != TvAdbConnectionState.CONNECTING, onClick = onConnect)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            if (state.connectionState == TvAdbConnectionState.CONNECTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Color.Black,
                )
            } else {
                BasicText(
                    text = TvMotionStrings.connect(languageId),
                    style = TextStyle(color = Color.Black, fontSize = 12.5.sp, fontWeight = FontWeight.Bold),
                )
            }
        }
    }
}

@Composable
internal fun ModePill(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) Color(0xFF2A3348) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = if (selected) Color.White else Color.White.copy(alpha = 0.55f),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
internal fun RemoteRockerPill(
    enabled: Boolean,
    height: Dp,
    items: List<Pair<String, () -> Unit>>,
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(TvMotionPalette.Surface)
            .border(1.dp, TvMotionPalette.Border, shape)
            .alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { idx, (label, onClick) ->
            if (idx > 0) {
                Box(
                    modifier = Modifier
                        .width(0.8.dp)
                        .height(height * 0.42f)
                        .background(Color(0x18FFFFFF)),
                )
            }
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(height)
                    .background(if (pressed) Color(0xFF2A2E39) else Color.Transparent)
                    .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    maxLines = 1,
                    style = TextStyle(
                        color = Color.White.copy(alpha = if (pressed) 1f else 0.86f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun RemoteKeyButton(
    label: String,
    enabled: Boolean,
    filled: Boolean,
    compact: Boolean = false,
    pill: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = if (pill) RoundedCornerShape(999.dp) else RoundedCornerShape(14.dp)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .heightIn(min = if (compact) 46.dp else 54.dp)
            .graphicsLayer {
                val s = if (pressed) 0.96f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(
                when {
                    pressed -> Color(0xFF2D313C)
                    filled -> Color(0xFF1D2027)
                    else -> TvMotionPalette.Surface
                },
            )
            .border(1.dp, TvMotionPalette.Border, shape)
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = Color.White.copy(alpha = 0.90f),
                fontSize = if (compact) 13.5.sp else 14.5.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
internal fun EditorRow(
    label: String,
    value: String,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, fontWeight = FontWeight.Medium),
            modifier = Modifier.width(62.dp),
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            textStyle = TextStyle(color = Color.White, fontSize = 14.sp, fontFamily = FontFamily.Monospace),
            cursorBrush = SolidColor(Color(0xFF408FF5)),
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x14FFFFFF))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    BasicText(
                        text = placeholder,
                        style = TextStyle(color = Color.White.copy(alpha = 0.35f), fontSize = 14.sp),
                    )
                }
                inner()
            },
        )
    }
}
