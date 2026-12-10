// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
internal fun TvAdbRemotePadTab(
    state: TvAdbRemoteUiState,
    touchMode: Boolean,
    languageId: String?,
    onTouchModeChange: (Boolean) -> Unit,
    onKey: (Int) -> Unit,
    onSendText: (String, Boolean, () -> Unit) -> Unit,
    onAction: (TvAdbAction, String?) -> Unit,
) {
    val scroll = rememberScrollState()
    var textInput by remember { mutableStateOf("") }
    var padFeedback by remember { mutableStateOf("") }
    val enabled = state.host.isNotBlank()

    LaunchedEffect(padFeedback) {
        if (padFeedback.isNotEmpty()) {
            delay(450)
            padFeedback = ""
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val availW = maxWidth
        val availH = maxHeight
        // Mode pill (36) + Nav row (54) + Vol rocker (54) + Media rocker (50) + Text pill (54) + gaps (90) = 338dp
        val reservedHeight = 342.dp
        val padBudget = availH - reservedHeight
        val dpadSize = minOf((availW - 28.dp).coerceAtLeast(220.dp), padBudget.coerceIn(260.dp, 320.dp))
        val touchHeight = padBudget.coerceIn(272.dp, 380.dp)
        val activePadHeight = if (touchMode) touchHeight else dpadSize
        val padVerticalPadding = ((availH - reservedHeight - activePadHeight).coerceAtLeast(0.dp) / 2f).coerceAtMost(28.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Minimal D-pad / Touchpad mode switch
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(TvMotionPalette.Surface)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ModePill(TvMotionStrings.dpadMode(languageId), selected = !touchMode) { onTouchModeChange(false) }
                ModePill(TvMotionStrings.touchpadMode(languageId), selected = touchMode) { onTouchModeChange(true) }
            }

            // Hero Clickpad / Apple TV style Matte Trackpad
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = padVerticalPadding),
                contentAlignment = Alignment.Center,
            ) {
                if (touchMode) {
                    TvMotionTouchPad(
                        enabled = enabled,
                        height = touchHeight,
                        padFeedback = padFeedback,
                        languageId = languageId,
                        onGestureKey = { code, feedback ->
                            padFeedback = feedback
                            onKey(code)
                        },
                    )
                } else {
                    TvMotionDPad(
                        enabled = enabled,
                        dpadSize = dpadSize,
                        languageId = languageId,
                        onKey = onKey,
                    )
                }
            }

            // Primary Navigation Row (Apple TV / Google TV style generous rounded pills)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RemoteKeyButton(TvMotionStrings.back(languageId), enabled, filled = true, pill = true, modifier = Modifier.weight(1f)) { onKey(4) }
                RemoteKeyButton(TvMotionStrings.home(languageId), enabled, filled = true, pill = true, modifier = Modifier.weight(1f)) { onKey(3) }
                RemoteKeyButton(TvMotionStrings.menu(languageId), enabled, filled = true, pill = true, modifier = Modifier.weight(1f)) { onKey(82) }
            }

            // Unified Volume Rocker Pill (Apple TV style continuous capsule)
            RemoteRockerPill(
                enabled = enabled,
                height = 54.dp,
                items = listOf(
                    TvMotionStrings.volumeDown(languageId) to { onKey(25) },
                    TvMotionStrings.mute(languageId) to { onKey(164) },
                    TvMotionStrings.volumeUp(languageId) to { onKey(24) },
                ),
            )

            // Unified Playback Rocker Pill
            RemoteRockerPill(
                enabled = enabled,
                height = 50.dp,
                items = listOf(
                    TvMotionStrings.rewind(languageId) to { onKey(89) },
                    TvMotionStrings.playPause(languageId) to { onKey(85) },
                    TvMotionStrings.fastForward(languageId) to { onKey(90) },
                ),
            )

            // Clean single-row text input pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(TvMotionPalette.Surface)
                    .border(1.dp, TvMotionPalette.Border, RoundedCornerShape(16.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicTextField(
                    value = textInput,
                    onValueChange = { textInput = it },
                    singleLine = true,
                    enabled = enabled && !state.sendingText,
                    textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                    cursorBrush = SolidColor(Color.White.copy(alpha = 0.8f)),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (textInput.isNotBlank()) {
                                onSendText(textInput, true) { textInput = "" }
                            }
                        },
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    decorationBox = { inner ->
                        if (textInput.isEmpty()) {
                            BasicText(
                                text = TvMotionStrings.sendTextPlaceholder(languageId),
                                style = TextStyle(color = Color.White.copy(alpha = 0.36f), fontSize = 13.5.sp),
                            )
                        }
                        inner()
                    },
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (enabled && textInput.isNotBlank() && !state.sendingText) TvMotionPalette.AccentBlue else Color(0xFF23262E))
                        .clickable(enabled = enabled && textInput.isNotBlank() && !state.sendingText) {
                            onSendText(textInput, false) { textInput = "" }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    BasicText(
                        text = if (state.sendingText) "…" else TvMotionStrings.send(languageId),
                        style = TextStyle(
                            color = if (enabled && textInput.isNotBlank()) Color.White else Color.White.copy(alpha = 0.55f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF23262E))
                        .clickable(enabled = enabled) {
                            onAction(TvAdbAction.CLEAR_TEXT, TvMotionStrings.clearedTvInputToast(languageId))
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    BasicText(
                        text = TvMotionStrings.clear(languageId),
                        style = TextStyle(color = Color.White.copy(alpha = 0.72f), fontSize = 12.5.sp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun TvMotionDPad(
    enabled: Boolean,
    dpadSize: Dp,
    languageId: String?,
    onKey: (Int) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val okSize = dpadSize * 0.36f
    val arrowLong = dpadSize * 0.46f
    val arrowShort = dpadSize * 0.305f

    fun pressKey(code: Int) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onKey(code)
    }

    Box(
        modifier = Modifier
            .size(dpadSize)
            .clip(CircleShape)
            .background(TvMotionPalette.Surface)
            .border(1.dp, TvMotionPalette.Border, CircleShape)
            .alpha(if (enabled) 1f else 0.45f),
        contentAlignment = Alignment.Center,
    ) {
        DpadArrowButton("▲", TvMotionStrings.dpadUp(languageId), enabled, width = arrowLong, height = arrowShort, modifier = Modifier.align(Alignment.TopCenter)) { pressKey(19) }
        DpadArrowButton("▼", TvMotionStrings.dpadDown(languageId), enabled, width = arrowLong, height = arrowShort, modifier = Modifier.align(Alignment.BottomCenter)) { pressKey(20) }
        DpadArrowButton("◀", TvMotionStrings.dpadLeft(languageId), enabled, width = arrowShort, height = arrowLong, modifier = Modifier.align(Alignment.CenterStart)) { pressKey(21) }
        DpadArrowButton("▶", TvMotionStrings.dpadRight(languageId), enabled, width = arrowShort, height = arrowLong, modifier = Modifier.align(Alignment.CenterEnd)) { pressKey(22) }

        val okInteraction = remember { MutableInteractionSource() }
        val okPressed by okInteraction.collectIsPressedAsState()
        val okLabel = TvMotionStrings.dpadOk(languageId)
        Box(
            modifier = Modifier
                .size(okSize)
                .graphicsLayer {
                    val s = if (okPressed) 0.94f else 1f
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .background(if (okPressed) TvMotionPalette.AccentSlate else Color(0xFF23262E))
                .border(1.dp, Color(0x1AFFFFFF), CircleShape)
                .semantics {
                    contentDescription = okLabel
                    role = Role.Button
                }
                .clickable(interactionSource = okInteraction, indication = null, enabled = enabled) { pressKey(23) },
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "OK",
                style = TextStyle(color = Color.White.copy(alpha = 0.92f), fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

@Composable
private fun DpadArrowButton(
    glyph: String,
    label: String,
    enabled: Boolean,
    width: Dp = 64.dp,
    height: Dp = 64.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .width(width)
            .height(height)
            .graphicsLayer {
                val s = if (pressed) 0.90f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(RoundedCornerShape(24.dp))
            .background(if (pressed) Color(0x28FFFFFF) else Color.Transparent)
            .semantics {
                contentDescription = label
                role = Role.Button
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = glyph,
            style = TextStyle(color = Color.White.copy(alpha = 0.92f), fontSize = 26.sp, fontWeight = FontWeight.Bold),
        )
    }
}
