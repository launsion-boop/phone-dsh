// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Built-in phone microphone recorder producing RFC 7845 Ogg Opus on Android 10+ (API 29+)
// with an MPEG-4/AAC fallback on API 26–28 (minSdk 26).

package com.phonedsh.probe.meeting

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

internal class AndroidPhoneMicRecorder(
    private val context: Context,
) {
    private var recorder: MediaRecorder? = null
    private var recording = false
    private var paused = false

    val isRecording: Boolean
        get() = recording

    val isPaused: Boolean
        get() = paused

    /**
     * Starts capturing from the built-in phone microphone into [outputFile].
     * Caller must hold `Manifest.permission.RECORD_AUDIO`.
     */
    fun start(outputFile: File) {
        releaseQuietly()
        outputFile.parentFile?.mkdirs()
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mr.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            } else {
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            }
            mr.setAudioSamplingRate(16_000)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(32_000)
            mr.setOutputFile(outputFile.absolutePath)
            mr.prepare()
            mr.start()
            recorder = mr
            recording = true
            paused = false
        } catch (err: Throwable) {
            runCatching { mr.reset() }
            runCatching { mr.release() }
            recorder = null
            recording = false
            paused = false
            throw err
        }
    }

    fun pause() {
        val mr = recorder ?: return
        if (!recording || paused) return
        mr.pause()
        paused = true
    }

    fun resume() {
        val mr = recorder ?: return
        if (!recording || !paused) return
        mr.resume()
        paused = false
    }

    /** Returns normalized microphone amplitude in `0f..1f` for waveform & VAD display. */
    fun pollAmplitudeNormalized(): Float {
        val mr = recorder ?: return 0f
        if (!recording || paused) return 0f
        val raw = runCatching { mr.maxAmplitude }.getOrDefault(0)
        return (raw / 14_000f).coerceIn(0f, 1f)
    }

    /** Stops and flushes the output file cleanly. */
    fun stop() {
        val mr = recorder
        recorder = null
        val wasRecording = recording
        recording = false
        paused = false
        if (mr != null) {
            if (wasRecording) {
                runCatching { mr.stop() }
            }
            runCatching { mr.reset() }
            runCatching { mr.release() }
        }
    }

    private fun releaseQuietly() {
        val mr = recorder
        recorder = null
        recording = false
        paused = false
        if (mr != null) {
            runCatching { mr.reset() }
            runCatching { mr.release() }
        }
    }
}
