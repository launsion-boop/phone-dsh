// SPDX-License-Identifier: MIT
// phone-dsh — :lib / com.phonedsh.ui.surface:
// Composer-docked real-time input/output caption strip.

package com.phonedsh.ui.surface

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public enum class LiveCaptionDirection {
    INPUT,
    OUTPUT,
}

public data class LiveCaptionEntry(
    public val id: Long,
    public val direction: LiveCaptionDirection,
    public val sourceLabel: String,
    public val speaker: String? = null,
    public val text: String,
)

public data class LiveCaptionState(
    public val isLiveActive: Boolean = false,
    public val activeDirection: LiveCaptionDirection = LiveCaptionDirection.INPUT,
    public val activeSourceLabel: String = "",
    public val partialText: String = "",
    public val committed: List<LiveCaptionEntry> = emptyList(),
)

/**
 * Shared real-time voice/meeting caption bus feeding [LiveVoiceCaptionDock] above the
 * chat composer (Android counterpart of iOS `LiveVoiceCaptionStore`).
 */
public object LiveVoiceCaptionHub {
    private val _state = MutableStateFlow(LiveCaptionState())
    public val state: StateFlow<LiveCaptionState> = _state.asStateFlow()
    private var nextId = 1L

    public fun updatePartial(
        text: String,
        direction: LiveCaptionDirection,
        sourceLabel: String,
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        _state.value = _state.value.copy(
            isLiveActive = true,
            activeDirection = direction,
            activeSourceLabel = sourceLabel,
            partialText = cleaned,
        )
    }

    public fun commit(
        text: String,
        direction: LiveCaptionDirection,
        sourceLabel: String,
        speaker: String? = null,
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val cur = _state.value
        val existing = cur.committed
        if (existing.firstOrNull()?.let { it.direction == direction && it.text == cleaned } == true) {
            return
        }
        val entry = LiveCaptionEntry(
            id = nextId++,
            direction = direction,
            sourceLabel = sourceLabel,
            speaker = speaker,
            text = cleaned,
        )
        _state.value = cur.copy(
            isLiveActive = false,
            activeDirection = direction,
            activeSourceLabel = sourceLabel,
            partialText = cleaned,
            committed = (listOf(entry) + existing).take(24),
        )
    }

    public fun endLiveStream() {
        _state.value = _state.value.copy(isLiveActive = false)
    }

    public fun clear() {
        _state.value = LiveCaptionState()
    }
}

/**
 * Single-line streaming input/output caption bar docked above the composer.
 * Shows live voice/meeting ASR input (`输入`) and real-time voice/model output (`输出`);
 * tapping expands a translucent 3-line history drawer without pushing the message list.
 */
@Composable
public fun LiveVoiceCaptionDock(
    streamingOutputText: String = "",
    modifier: Modifier = Modifier,
) {
    val hub by LiveVoiceCaptionHub.state.collectAsState()
    var expanded by remember { mutableStateOf(false) }

    val cleanedStream = remember(streamingOutputText) {
        streamingOutputText
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeLast(120)
    }

    val hasVisible = hub.isLiveActive || hub.committed.isNotEmpty() || cleanedStream.isNotEmpty()
    if (!hasVisible) return

    val effectiveLive = hub.isLiveActive || cleanedStream.isNotEmpty()
    val effectiveDirection = when {
        hub.isLiveActive -> hub.activeDirection
        cleanedStream.isNotEmpty() -> LiveCaptionDirection.OUTPUT
        else -> hub.committed.firstOrNull()?.direction ?: LiveCaptionDirection.INPUT
    }
    val effectiveSource = when {
        hub.isLiveActive && hub.activeSourceLabel.isNotBlank() -> hub.activeSourceLabel
        cleanedStream.isNotEmpty() -> "实时输出"
        else -> hub.committed.firstOrNull()?.sourceLabel?.ifBlank { "实时转写" } ?: "实时转写"
    }
    val effectiveText = when {
        hub.isLiveActive -> hub.partialText
        cleanedStream.isNotEmpty() -> cleanedStream
        else -> hub.committed.firstOrNull()?.text ?: hub.partialText
    }
    if (effectiveText.isBlank() && hub.committed.isEmpty()) return

    val accent = if (effectiveDirection == LiveCaptionDirection.INPUT) {
        Color(0xFF3D73EB)
    } else {
        Color(0xFF149E75)
    }

    val scrollState = rememberScrollState()
    LaunchedEffect(effectiveText) {
        delay(24)
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .testTag("pdsh.chat.liveVoiceCaptionDock")
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.94f))
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(16.dp)),
    ) {
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = "实时输入 / 输出记录（${hub.committed.size} 条）",
                        style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Color(0xFF6B7280)),
                    )
                    if (hub.committed.isNotEmpty()) {
                        BasicText(
                            text = "清空",
                            style = TextStyle(fontSize = 11.sp, color = Color(0xFF6B7280)),
                            modifier = Modifier.clickable {
                                LiveVoiceCaptionHub.clear()
                                expanded = false
                            },
                        )
                    }
                }
                val drawerScroll = rememberScrollState()
                LaunchedEffect(expanded, hub.committed.size) {
                    if (expanded) {
                        delay(16)
                        drawerScroll.animateScrollTo(drawerScroll.maxValue)
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 84.dp)
                        .verticalScroll(drawerScroll),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    for (entry in hub.committed.asReversed()) {
                        BasicText(
                            text = entry.text,
                            style = TextStyle(fontSize = 12.sp, color = Color(0xFF1F2937)),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color(0xFFE5E7EB)),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = if (effectiveLive) 0.18f else 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (effectiveLive) accent else Color(0xFF9CA3AF)),
                )
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(scrollState, enabled = false),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = effectiveText,
                    style = TextStyle(
                        fontSize = 13.sp,
                        color = if (effectiveLive) Color(0xFF111827) else Color(0xFF6B7280),
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (hub.committed.isNotEmpty()) {
                BasicText(
                    text = if (expanded) "▾" else "▴",
                    style = TextStyle(fontSize = 11.sp, color = Color(0xFF6B7280)),
                )
            }
        }
    }
}
