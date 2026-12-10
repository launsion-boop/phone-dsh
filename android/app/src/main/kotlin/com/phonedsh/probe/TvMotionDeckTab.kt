// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.adb.TvMotionProtocol

@Composable
internal fun TvMotionDeckTab(
    state: TvMotionUiState,
    languageId: String?,
    accentOrange: Color,
    accentBlue: Color,
    onSelectSlot: (Int) -> Unit,
    onReleaseButtons: () -> Unit,
    onButton: (TvMotionProtocol.Button, Boolean) -> Unit,
    onDsuButton: (TvMotionProtocol.DsuButton, Boolean) -> Unit,
) {
    var gamepadLayout by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Slot (1P..4P) + Motion/Gamepad layout switch (Cemuhook DSU v1001 UDP 26760)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF191E2B))
                    .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(999.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (slot in 0..3) {
                    val selected = state.slot == slot
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) Color(0xFF2A3348) else Color.Transparent)
                            .clickable { onSelectSlot(slot) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        BasicText(
                            text = "${slot + 1}P",
                            style = TextStyle(
                                color = if (selected) Color.White else Color.White.copy(alpha = 0.55f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF191E2B))
                    .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(999.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ModePill(TvMotionStrings.motionMode(languageId), selected = !gamepadLayout) {
                    if (gamepadLayout) onReleaseButtons()
                    gamepadLayout = false
                }
                ModePill(TvMotionStrings.gamepadMode(languageId), selected = gamepadLayout) {
                    if (!gamepadLayout) onReleaseButtons()
                    gamepadLayout = true
                }
            }
        }

        if (state.errorText.isNotEmpty()) {
            BasicText(
                text = state.errorText,
                style = TextStyle(color = Color(0xFFFF736B), fontSize = 12.5.sp, textAlign = TextAlign.Center),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!gamepadLayout) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                HoldActionPad(
                    title = TvMotionStrings.primaryButton(languageId),
                    active = state.primaryPressed,
                    accent = accentOrange,
                    primary = true,
                    modifier = Modifier.weight(1.42f),
                    onPressChange = { pressed -> onButton(TvMotionProtocol.Button.PRIMARY, pressed) },
                )
                HoldActionPad(
                    title = TvMotionStrings.secondaryButton(languageId),
                    active = state.secondaryPressed,
                    accent = accentBlue,
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onPressChange = { pressed -> onButton(TvMotionProtocol.Button.SECONDARY, pressed) },
                )
            }
        } else {
            val pad = state.dsuGamepad
            // Shoulder + System row (L1 / Select / Start / R1)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HoldGamepadChip("L1", pad.isPressed(TvMotionProtocol.DsuButton.L1), accentBlue, Modifier.weight(1f)) {
                    onDsuButton(TvMotionProtocol.DsuButton.L1, it)
                }
                HoldGamepadChip("Select", pad.isPressed(TvMotionProtocol.DsuButton.SHARE), Color(0xFF6B7794), Modifier.weight(1f)) {
                    onDsuButton(TvMotionProtocol.DsuButton.SHARE, it)
                }
                HoldGamepadChip("Start", pad.isPressed(TvMotionProtocol.DsuButton.OPTIONS), Color(0xFF6B7794), Modifier.weight(1f)) {
                    onDsuButton(TvMotionProtocol.DsuButton.OPTIONS, it)
                }
                HoldGamepadChip("R1", pad.isPressed(TvMotionProtocol.DsuButton.R1), accentOrange, Modifier.weight(1f)) {
                    onDsuButton(TvMotionProtocol.DsuButton.R1, it)
                }
            }

            Spacer(modifier = Modifier.weight(0.4f))

            // Holdable D-Pad (W3C Gamepad buttons 12..15)
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(220.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF191E2B))
                    .border(1.2.dp, Color(0x28FFFFFF), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                HoldCircleKey("▲", TvMotionStrings.dpadUp(languageId), pad.isPressed(TvMotionProtocol.DsuButton.DPAD_UP), accentBlue, 60.dp, Modifier.align(Alignment.TopCenter).padding(top = 8.dp)) {
                    onDsuButton(TvMotionProtocol.DsuButton.DPAD_UP, it)
                }
                HoldCircleKey("▼", TvMotionStrings.dpadDown(languageId), pad.isPressed(TvMotionProtocol.DsuButton.DPAD_DOWN), accentBlue, 60.dp, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) {
                    onDsuButton(TvMotionProtocol.DsuButton.DPAD_DOWN, it)
                }
                HoldCircleKey("◀", TvMotionStrings.dpadLeft(languageId), pad.isPressed(TvMotionProtocol.DsuButton.DPAD_LEFT), accentBlue, 60.dp, Modifier.align(Alignment.CenterStart).padding(start = 8.dp)) {
                    onDsuButton(TvMotionProtocol.DsuButton.DPAD_LEFT, it)
                }
                HoldCircleKey("▶", TvMotionStrings.dpadRight(languageId), pad.isPressed(TvMotionProtocol.DsuButton.DPAD_RIGHT), accentBlue, 60.dp, Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)) {
                    onDsuButton(TvMotionProtocol.DsuButton.DPAD_RIGHT, it)
                }
                BasicText(
                    text = TvMotionStrings.sixAxisBadge(languageId),
                    style = TextStyle(color = Color.White.copy(alpha = 0.42f), fontSize = 12.sp),
                )
            }

            Spacer(modifier = Modifier.weight(0.3f))

            // ABXY Face buttons (W3C Gamepad buttons 0..3)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HoldGamepadChip("Y", pad.isPressed(TvMotionProtocol.DsuButton.Y), Color(0xFFEAB308), Modifier.weight(1f), height = 64.dp) {
                    onDsuButton(TvMotionProtocol.DsuButton.Y, it)
                }
                HoldGamepadChip("X", pad.isPressed(TvMotionProtocol.DsuButton.X), Color(0xFF8B5CF6), Modifier.weight(1f), height = 64.dp) {
                    onDsuButton(TvMotionProtocol.DsuButton.X, it)
                }
                HoldGamepadChip("B", pad.isPressed(TvMotionProtocol.DsuButton.B), accentBlue, Modifier.weight(1f), height = 64.dp) {
                    onDsuButton(TvMotionProtocol.DsuButton.B, it)
                }
                HoldGamepadChip("A", pad.isPressed(TvMotionProtocol.DsuButton.A), accentOrange, Modifier.weight(1f), height = 64.dp) {
                    onDsuButton(TvMotionProtocol.DsuButton.A, it)
                }
            }
        }
    }
}

@Composable
private fun HoldGamepadChip(
    label: String,
    active: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
    onPressChange: (Boolean) -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                val s = if (active) 0.96f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(if (active) Color(0xFF303440) else Color(0xFF1C1F26))
            .border(1.dp, if (active) Color.White.copy(alpha = 0.24f) else TvMotionPalette.Border, shape)
            .semantics {
                contentDescription = label
                role = Role.Button
            }
            .pointerInput(onPressChange) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPressChange(true)
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        onPressChange(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(color = Color.White.copy(alpha = if (active) 1f else 0.88f), fontSize = if (height > 48.dp) 17.sp else 13.sp, fontWeight = FontWeight.SemiBold),
        )
    }
}

@Composable
private fun HoldCircleKey(
    glyph: String,
    label: String,
    active: Boolean,
    accent: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    onPressChange: (Boolean) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val s = if (active) 0.94f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(CircleShape)
            .background(if (active) TvMotionPalette.AccentSlate else Color(0xFF23262E))
            .border(1.dp, if (active) Color.White.copy(alpha = 0.24f) else TvMotionPalette.Border, CircleShape)
            .semantics {
                contentDescription = label
                role = Role.Button
            }
            .pointerInput(onPressChange) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPressChange(true)
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        onPressChange(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = glyph,
            style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
        )
    }
}

@Composable
private fun HoldActionPad(
    title: String,
    active: Boolean,
    accent: Color,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onPressChange: (Boolean) -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    // Calm, living-room-friendly matte hardware palette (Apple TV / DualSense dark aesthetic).
    // Pressed state lifts luminance gently without blinding neon glare.
    val surfaceColor = when {
        active && primary -> Color(0xFF303440)
        active -> Color(0xFF262A34)
        primary -> Color(0xFF1D2027)
        else -> Color(0xFF15171D)
    }
    val borderColor = when {
        active -> Color.White.copy(alpha = 0.22f)
        primary -> Color.White.copy(alpha = 0.10f)
        else -> Color.White.copy(alpha = 0.07f)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                val s = if (active) 0.975f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(surfaceColor)
            .border(width = 1.dp, color = borderColor, shape = shape)
            .semantics {
                contentDescription = title
                role = Role.Button
            }
            .pointerInput(onPressChange) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPressChange(true)
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        onPressChange(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = title,
            style = TextStyle(
                color = Color.White.copy(alpha = if (active) 1f else if (primary) 0.90f else 0.78f),
                fontSize = if (primary) 22.sp else 19.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
            ),
        )
    }
}
