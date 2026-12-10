// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Local seekable `.opus` audio player backed by Android MediaPlayer for `[MM:SS]` jump-to-listen.

package com.phonedsh.probe.meeting

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

public data class MeetingPlaybackState(
    public val activeFilePath: String? = null,
    public val isPlaying: Boolean = false,
    public val positionMs: Long = 0L,
    public val durationMs: Long = 0L,
    public val errorMessage: String? = null,
)

/**
 * Plays local Ogg Opus (`audio.opus`) files with millisecond seeking so tapping any
 * `[MM:SS]` timestamp in `summary.md` or `transcript.json` jumps straight to that moment.
 */
public class AndroidMeetingAudioPlayer(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val _state = MutableStateFlow(MeetingPlaybackState())
    public val state: StateFlow<MeetingPlaybackState> = _state.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var preparedPath: String? = null
    private var progressJob: Job? = null

    public fun togglePlayPause(audioFile: File, fallbackDurationMs: Long = 0L) {
        if (!audioFile.isFile || audioFile.length() == 0L) {
            _state.value = MeetingPlaybackState(errorMessage = "音频文件不存在或为空")
            return
        }
        if (preparedPath == audioFile.absolutePath && mediaPlayer != null) {
            val mp = mediaPlayer!!
            if (mp.isPlaying) {
                runCatching { mp.pause() }
                stopProgressTicker()
                _state.value = _state.value.copy(
                    isPlaying = false,
                    positionMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.positionMs),
                )
            } else {
                runCatching { mp.start() }
                _state.value = _state.value.copy(isPlaying = true, errorMessage = null)
                startProgressTicker()
            }
            return
        }
        prepareAndPlay(audioFile, seekMs = 0L, fallbackDurationMs = fallbackDurationMs)
    }

    public fun seekAndPlay(audioFile: File, positionMs: Long, fallbackDurationMs: Long = 0L) {
        val targetMs = positionMs.coerceAtLeast(0L)
        if (!audioFile.isFile || audioFile.length() == 0L) {
            _state.value = MeetingPlaybackState(errorMessage = "音频文件不存在或为空")
            return
        }
        if (preparedPath == audioFile.absolutePath && mediaPlayer != null) {
            val mp = mediaPlayer!!
            runCatching {
                val dur = mp.duration.toLong().takeIf { it > 0L } ?: fallbackDurationMs
                val clamped = if (dur > 0L) targetMs.coerceAtMost(dur) else targetMs
                mp.seekTo(clamped.toInt())
                if (!mp.isPlaying) mp.start()
                _state.value = _state.value.copy(
                    isPlaying = true,
                    positionMs = clamped,
                    durationMs = dur,
                    errorMessage = null,
                )
                startProgressTicker()
            }.onFailure { err ->
                _state.value = _state.value.copy(errorMessage = "跳转播放失败：${err.message ?: "未知错误"}")
            }
            return
        }
        prepareAndPlay(audioFile, seekMs = targetMs, fallbackDurationMs = fallbackDurationMs)
    }

    public fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        val dur = _state.value.durationMs
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        runCatching { mp.seekTo(clamped.toInt()) }
        _state.value = _state.value.copy(positionMs = clamped)
    }

    public fun stop() {
        stopProgressTicker()
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        preparedPath = null
        _state.value = MeetingPlaybackState()
    }

    private fun prepareAndPlay(audioFile: File, seekMs: Long, fallbackDurationMs: Long) {
        stop()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(audioFile.absolutePath)
            mp.setOnCompletionListener {
                stopProgressTicker()
                _state.value = _state.value.copy(
                    isPlaying = false,
                    positionMs = _state.value.durationMs,
                )
            }
            mp.setOnErrorListener { _, what, extra ->
                stopProgressTicker()
                _state.value = _state.value.copy(
                    isPlaying = false,
                    errorMessage = "播放器错误 (what=$what, extra=$extra)",
                )
                true
            }
            mp.prepare()
            val dur = mp.duration.toLong().takeIf { it > 0L } ?: fallbackDurationMs
            val clamped = if (dur > 0L) seekMs.coerceIn(0L, dur) else seekMs.coerceAtLeast(0L)
            if (clamped > 0L) {
                mp.seekTo(clamped.toInt())
            }
            mp.start()
            mediaPlayer = mp
            preparedPath = audioFile.absolutePath
            _state.value = MeetingPlaybackState(
                activeFilePath = audioFile.absolutePath,
                isPlaying = true,
                positionMs = clamped,
                durationMs = dur,
                errorMessage = null,
            )
            startProgressTicker()
        } catch (err: Throwable) {
            runCatching { mp.release() }
            _state.value = MeetingPlaybackState(
                errorMessage = "当前设备无法解码此 .opus 文件：${err.message ?: err.javaClass.simpleName}",
            )
        }
    }

    private fun startProgressTicker() {
        stopProgressTicker()
        progressJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.positionMs)
                _state.value = _state.value.copy(isPlaying = playing, positionMs = pos)
                if (!playing) break
                delay(200L)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }
}
