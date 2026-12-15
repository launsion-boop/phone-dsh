// SPDX-License-Identifier: MIT
// phone-dsh — :lib / com.phonedsh.ui.surface:
// Composer-docked real-time input/output caption strip.

package com.phonedsh.ui.surface

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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

import com.phonedsh.ui.UiStrings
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
 * the trailing `转写` pill opens the full transcript.
 */
@Composable
public fun LiveVoiceCaptionDock(
    streamingOutputText: String = "",
    modifier: Modifier = Modifier,
    onOpenTranscript: (() -> Unit)? = null,
    languageId: String? = null,
) {
    val hub by LiveVoiceCaptionHub.state.collectAsState()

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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .testTag("pdsh.chat.liveVoiceCaptionDock")
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.94f))
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(16.dp))
            .heightIn(min = 36.dp)
            .clickable(enabled = onOpenTranscript != null) { onOpenTranscript?.invoke() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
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
        BasicText(
            text = effectiveText,
            style = TextStyle(
                fontSize = 13.sp,
                color = if (effectiveLive) Color(0xFF111827) else Color(0xFF6B7280),
            ),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            modifier = Modifier.weight(1f),
        )
        if (onOpenTranscript != null) {
            BasicText(
                text = UiStrings.settingsNativeText(languageId, "转写", "Transcript"),
                style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111827)),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color(0xFF111827).copy(alpha = 0.08f))
                    .clickable { onOpenTranscript() }
                    .padding(horizontal = 9.dp, vertical = 4.dp)
                    .testTag("pdsh.chat.liveVoiceCaptionDock.transcript"),
            )
        }
    }
}
