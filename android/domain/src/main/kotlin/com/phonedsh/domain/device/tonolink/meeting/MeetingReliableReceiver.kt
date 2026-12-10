// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// Reliable receiver state machine for Link <-> dshbot meeting recording (spec §6.1).
//
// Guarantees:
// 1. `(rec_id, seq)` deduplication and strictly ordered incremental Ogg Opus writing.
// 2. `flush()` + `fsync` (`FileDescriptor.sync()`) ALWAYS completes BEFORE `rec_ack` is emitted.
// 3. 300 ms out-of-order gap detection -> `rec_pull <rec_id> <expectedSeq> <min(64, gap)>`.
// 4. `ev rec_pull_done` / `ev rec_info` with `expectedSeq < oldest` -> 60 ms silence (`0x18`) fill
//    + `dropped_frames` increment + durable ACK advancement.
// 5. Reconnect heartbeat (`st ... rec_buf > 0`) -> `rec_info` + gap pull.
// 6. `ev rec_pause reason=call` -> `rec_resume` and `ev rec_end` / `LAST` gap closure.

package com.phonedsh.domain.device.tonolink.meeting

/** Outbound control actions emitted by [MeetingReliableReceiver]. */
public sealed interface MeetingReceiverAction {
    public data class SendCommand(
        public val seq: Int,
        public val wireBytes: ByteArray,
        public val description: String,
    ) : MeetingReceiverAction {
        public val wireText: String get() = String(wireBytes, Charsets.UTF_8)
    }
}

/** Snapshot of the live receiver state for UI telemetry and persistence. */
public data class MeetingReceiverSnapshot(
    public val recId: UInt,
    public val state: MeetingSessionState,
    public val expectedSeq: Long,
    public val durableSeq: Long,
    public val lastAckedSeq: Long,
    public val highestSeenSeq: Long,
    public val receivedFrames: Long,
    public val duplicateFrames: Long,
    public val droppedFrames: Long,
    public val durationMs: Long,
    public val vadSpeech: Boolean,
    public val pausedByCall: Boolean,
    public val linkBufferedFrames: Int,
    public val expectedTotalFrames: Long?,
    public val marks: List<MeetingMark>,
    public val finalized: Boolean,
)

/**
 * Reliable receiver state machine driving an [IncrementalOggOpusWriter] per spec §6.1.
 *
 * Pure deterministic logic (no threads or timers inside): the caller invokes [onAudioFrame],
 * [onStatusEvent], [onHeartbeat], [onReconnected], and periodic [onTick] with a monotonic clock,
 * and sends every returned/emitted [MeetingReceiverAction] over BLE `cmd`.
 */
public class MeetingReliableReceiver(
    public val recId: UInt,
    private val writer: IncrementalOggOpusWriter,
    private val nextCmdSeq: () -> Int,
    private val clockMs: () -> Long,
    private val wallClockIso: () -> String,
    private val ackIntervalFrames: Int = DEFAULT_ACK_INTERVAL_FRAMES,
    private val gapTimeoutMs: Long = DEFAULT_GAP_TIMEOUT_MS,
    private val pullRetryMs: Long = DEFAULT_PULL_RETRY_MS,
    private val maxReorderBufferFrames: Int = DEFAULT_MAX_REORDER_BUFFER,
) {
    private val outOfOrder = HashMap<Long, MeetingAudioFrame>()
    private val marksList = ArrayList<MeetingMark>()
    private val speechFlags = ArrayList<Boolean>()

    private var state: MeetingSessionState = MeetingSessionState.RECORDING
    private var pausedByCall: Boolean = false
    private var expectedSeq: Long = 0L
    private var durableSeq: Long = -1L
    private var lastAckedSeq: Long = -1L
    private var highestSeenSeq: Long = -1L
    private var receivedFrames: Long = 0L
    private var duplicateFrames: Long = 0L
    private var droppedFrames: Long = 0L
    private var durationMs: Long = 0L
    private var vadSpeech: Boolean = false
    private var linkBufferedFrames: Int = 0

    private var gapDetectedAtMs: Long? = null
    private var pullInFlight: Boolean = false
    private var lastPullSentAtMs: Long = Long.MIN_VALUE
    private var awaitingReconnectInfo: Boolean = false
    private var lastInfoSentAtMs: Long = Long.MIN_VALUE

    private var isEnding: Boolean = false
    private var expectedTotalFrames: Long? = null
    private var finalized: Boolean = false

    init {
        require(ackIntervalFrames >= 1) { "ackIntervalFrames must be >= 1" }
        writer.writeHeaders()
    }

    public fun snapshot(): MeetingReceiverSnapshot = MeetingReceiverSnapshot(
        recId = recId,
        state = state,
        expectedSeq = expectedSeq,
        durableSeq = durableSeq,
        lastAckedSeq = lastAckedSeq,
        highestSeenSeq = highestSeenSeq,
        receivedFrames = receivedFrames,
        duplicateFrames = duplicateFrames,
        droppedFrames = droppedFrames,
        durationMs = durationMs,
        vadSpeech = vadSpeech,
        pausedByCall = pausedByCall,
        linkBufferedFrames = linkBufferedFrames,
        expectedTotalFrames = expectedTotalFrames,
        marks = marksList.toList(),
        finalized = finalized,
    )

    /** Per-frame VAD speech timeline (`FLAG_SPEECH`) for silence-aware ASR chunking. */
    public fun speechTimeline(): List<Boolean> = speechFlags.toList()

    /** Handles one verified `0xA5 0x52` meeting frame from BLE `audio` or USB TCP `kind=5`. */
    public fun onAudioFrame(frame: MeetingAudioFrame): List<MeetingReceiverAction> {
        if (finalized || frame.recId != recId) return emptyList()
        val actions = ArrayList<MeetingReceiverAction>()
        val seq = frame.seq.toLong()

        if (frame.isMark) {
            recordMark(seq = seq, tsMs = frame.tsMs.toLong())
        }

        // Handle LAST end-marker semantics:
        // - Empty payload with LAST marks end-of-stream at `totalFrames = seq`.
        // - Non-empty payload with LAST is audio frame `seq` and `totalFrames = seq + 1`.
        if (frame.isLast) {
            isEnding = true
            val inferredTotal = if (frame.opusPayload.isEmpty()) seq else seq + 1L
            if (expectedTotalFrames == null) {
                expectedTotalFrames = inferredTotal
            }
            if (frame.opusPayload.isEmpty()) {
                return checkEndOrPull(actions)
            }
        }

        // Mid-recording reattach guard: when attaching fresh to an already-running hardware
        // recording far past seq 0 (e.g. after app restart), snap expectedSeq to the live edge
        // instead of backfilling thousands of evicted frames with silence.
        if (receivedFrames == 0L && expectedSeq == 0L && seq > maxReorderBufferFrames.toLong()) {
            expectedSeq = seq
        }

        // Dedup: ignore already-written or already-buffered seq.
        if (seq < expectedSeq || outOfOrder.containsKey(seq)) {
            duplicateFrames += 1L
            return actions
        }

        if (seq > highestSeenSeq) highestSeenSeq = seq

        if (seq == expectedSeq) {
            writeOrderedFrame(frame)
            drainContiguousBuffer()
            if (outOfOrder.isEmpty()) {
                gapDetectedAtMs = null
            } else if (gapDetectedAtMs == null) {
                gapDetectedAtMs = clockMs()
            }

            if (expectedSeq - 1L - lastAckedSeq >= ackIntervalFrames.toLong()) {
                flushSyncAndEmitAck(actions)
            }
        } else {
            if (outOfOrder.size < maxReorderBufferFrames) {
                outOfOrder[seq] = frame
            }
            if (gapDetectedAtMs == null) {
                gapDetectedAtMs = clockMs()
            }
        }

        if (isEnding) {
            checkEndOrPull(actions)
        }
        return actions
    }

    /** Handles one parsed `ev rec_*` status event from BLE `status`. */
    public fun onStatusEvent(event: MeetingStatusEvent): List<MeetingReceiverAction> {
        if (finalized || event.recId != recId) return emptyList()
        val actions = ArrayList<MeetingReceiverAction>()

        when (event) {
            is MeetingStatusEvent.RecStart -> {
                state = MeetingSessionState.RECORDING
                pausedByCall = false
            }

            is MeetingStatusEvent.RecPause -> {
                pausedByCall = event.reason == MeetingStatusEvent.PauseReason.CALL
                state = if (pausedByCall) {
                    MeetingSessionState.PAUSED_BY_CALL
                } else {
                    MeetingSessionState.PAUSED
                }
                durationMs = maxOf(durationMs, event.durationMs.toLong())
                flushSyncAndEmitAck(actions)
            }

            is MeetingStatusEvent.RecResume -> {
                pausedByCall = false
                state = MeetingSessionState.RECORDING
                durationMs = maxOf(durationMs, event.durationMs.toLong())
            }

            is MeetingStatusEvent.RecMark -> {
                recordMark(seq = event.seq.toLong(), tsMs = event.tsMs.toLong())
            }

            is MeetingStatusEvent.RecEnd -> {
                isEnding = true
                pausedByCall = false
                state = MeetingSessionState.FINALIZING
                expectedTotalFrames = event.frames.toLong()
                durationMs = maxOf(durationMs, event.durationMs.toLong())
                checkEndOrPull(actions)
            }

            is MeetingStatusEvent.RecPullDone -> {
                pullInFlight = false
                val oldest = event.oldest?.toLong()
                val newest = event.newest?.toLong()
                if (oldest != null && expectedSeq < oldest) {
                    fillSilenceUpTo(oldest, actions)
                } else if (oldest == null && isEnding) {
                    val target = expectedTotalFrames
                    if (target != null && expectedSeq < target) {
                        fillSilenceUpTo(target, actions)
                    }
                }
                if (newest != null && newest > highestSeenSeq) {
                    highestSeenSeq = newest
                }
                if (isEnding) {
                    checkEndOrPull(actions)
                } else if (outOfOrder.isNotEmpty() && expectedSeq <= highestSeenSeq) {
                    emitPull(expectedSeq, computeGapCount(highestSeenSeq + 1L), actions)
                }
            }

            is MeetingStatusEvent.RecInfo -> {
                awaitingReconnectInfo = false
                durationMs = maxOf(durationMs, event.durationMs.toLong())
                val oldest = event.oldest?.toLong()
                val newest = event.newest?.toLong()
                if (oldest != null && expectedSeq < oldest) {
                    fillSilenceUpTo(oldest, actions)
                }
                if (newest != null) {
                    if (newest > highestSeenSeq) highestSeenSeq = newest
                    if (expectedSeq <= newest && !pullInFlight) {
                        emitPull(expectedSeq, computeGapCount(newest + 1L), actions)
                    }
                }
                if (event.state == LinkRecordingState.IDLE && isEnding) {
                    checkEndOrPull(actions)
                }
            }
        }
        return actions
    }

    /** Handles a 1 Hz `st` heartbeat containing `rec=`, `rec_id=`, `rec_buf=`. */
    public fun onHeartbeat(heartbeat: MeetingHeartbeat): List<MeetingReceiverAction> {
        if (finalized) return emptyList()
        if (heartbeat.recId != recId) return emptyList()
        linkBufferedFrames = heartbeat.recBuf.toInt()
        val actions = ArrayList<MeetingReceiverAction>()

        if (heartbeat.recBuf > 0u) {
            val now = clockMs()
            val shouldQueryInfo = awaitingReconnectInfo ||
                (!pullInFlight && (outOfOrder.isNotEmpty() || heartbeat.recState == LinkRecordingState.IDLE))
            if (shouldQueryInfo && now - lastInfoSentAtMs >= INFO_THROTTLE_MS) {
                emitRecInfo(actions)
            }
        }
        return actions
    }

    /** Marks that BLE/USB transport just reconnected so the next heartbeat triggers `rec_info`. */
    public fun onReconnected(): List<MeetingReceiverAction> {
        if (finalized) return emptyList()
        awaitingReconnectInfo = true
        pullInFlight = false
        val actions = ArrayList<MeetingReceiverAction>()
        emitRecInfo(actions)
        return actions
    }

    /**
     * Periodic tick (call every ~50-100 ms) checking the 300 ms out-of-order gap timer
     * and stalled `rec_pull` retries.
     */
    public fun onTick(nowMs: Long = clockMs()): List<MeetingReceiverAction> {
        if (finalized) return emptyList()
        val actions = ArrayList<MeetingReceiverAction>()

        if (pullInFlight && nowMs - lastPullSentAtMs >= pullRetryMs) {
            pullInFlight = false
        }

        if (isEnding) {
            val total = expectedTotalFrames
            if (total != null && expectedSeq < total && !pullInFlight) {
                emitPull(expectedSeq, computeGapCount(total), actions)
            }
            return actions
        }

        val gapAt = gapDetectedAtMs
        if (gapAt != null && outOfOrder.isNotEmpty() && !pullInFlight && nowMs - gapAt >= gapTimeoutMs) {
            val targetExclusive = maxOf(expectedSeq + 1L, highestSeenSeq)
            val gapCount = minOf(
                MeetingCommand.MAX_PULL_COUNT.toLong(),
                (targetExclusive - expectedSeq).coerceAtLeast(1L),
            ).toInt()
            emitPull(expectedSeq, gapCount, actions)
        }
        return actions
    }

    private fun writeOrderedFrame(frame: MeetingAudioFrame) {
        writer.writePacket(frame.opusPayload)
        receivedFrames += 1L
        expectedSeq += 1L
        vadSpeech = frame.isSpeech
        speechFlags.add(frame.isSpeech)
        durationMs = maxOf(durationMs, frame.tsMs.toLong() + MeetingAudioFrame.FRAME_MS.toLong())
    }

    private fun drainContiguousBuffer() {
        while (true) {
            val next = outOfOrder.remove(expectedSeq) ?: break
            writeOrderedFrame(next)
        }
    }

    private fun fillSilenceUpTo(targetSeq: Long, actions: MutableList<MeetingReceiverAction>) {
        if (targetSeq <= expectedSeq) return
        val silencePacket = OpusPacketUtil.silence(MeetingAudioFrame.FRAME_MS)
        while (expectedSeq < targetSeq) {
            val buffered = outOfOrder.remove(expectedSeq)
            if (buffered != null) {
                writeOrderedFrame(buffered)
            } else {
                writer.writePacket(silencePacket)
                droppedFrames += 1L
                expectedSeq += 1L
                speechFlags.add(false)
                durationMs = maxOf(durationMs, expectedSeq * MeetingAudioFrame.FRAME_MS.toLong())
            }
        }
        drainContiguousBuffer()
        if (outOfOrder.isEmpty()) gapDetectedAtMs = null
        flushSyncAndEmitAck(actions)
    }

    private fun checkEndOrPull(actions: MutableList<MeetingReceiverAction>): List<MeetingReceiverAction> {
        val total = expectedTotalFrames ?: return actions
        if (expectedSeq >= total) {
            finalizeRecording(total, actions)
        } else if (!pullInFlight) {
            emitPull(expectedSeq, computeGapCount(total), actions)
        }
        return actions
    }

    private fun finalizeRecording(totalFrames: Long, actions: MutableList<MeetingReceiverAction>) {
        if (finalized) return
        // Flush + fsync BEFORE final rec_ack, then close Ogg Opus with EOS.
        if (totalFrames > 0L && expectedSeq > 0L) {
            flushSyncAndEmitAck(actions, forceAck = true)
        } else {
            writer.flushAndSync()
        }
        writer.finish()
        finalized = true
        pullInFlight = false
        gapDetectedAtMs = null
        state = MeetingSessionState.TRANSCRIBING
    }

    /**
     * Enforces spec §6.1 invariant: `flush()` + `FileDescriptor.sync()` (`fsync`) MUST
     * complete before `rec_ack` is constructed and emitted.
     */
    private fun flushSyncAndEmitAck(
        actions: MutableList<MeetingReceiverAction>,
        forceAck: Boolean = false,
    ) {
        val candidateSeq = expectedSeq - 1L
        if (candidateSeq < 0L) return
        if (!forceAck && candidateSeq <= lastAckedSeq) return

        writer.flushAndSync()
        durableSeq = candidateSeq
        lastAckedSeq = candidateSeq

        val cmdSeq = nextCmdSeq()
        val bytes = MeetingCommand.recAck(cmdSeq, recId, durableSeq.toUInt())
        actions.add(
            MeetingReceiverAction.SendCommand(
                seq = cmdSeq,
                wireBytes = bytes,
                description = "rec_ack $recId $durableSeq",
            ),
        )
    }

    /**
     * Forces local finalization when BLE disconnects permanently or `rec_stop` cannot reach
     * the board. Flushes and writes Ogg EOS so all already-received audio is saved and ready
     * for ASR transcription.
     */
    public fun finalizeLocally() {
        if (finalized) return
        finalized = true
        state = MeetingSessionState.TRANSCRIBING
        runCatching { writer.finish() }
    }

    private fun emitPull(fromSeq: Long, count: Int, actions: MutableList<MeetingReceiverAction>) {
        val clamped = count.coerceIn(MeetingCommand.MIN_PULL_COUNT, MeetingCommand.MAX_PULL_COUNT)
        val cmdSeq = nextCmdSeq()
        val bytes = MeetingCommand.recPull(cmdSeq, recId, fromSeq.toUInt(), clamped)
        pullInFlight = true
        lastPullSentAtMs = clockMs()
        actions.add(
            MeetingReceiverAction.SendCommand(
                seq = cmdSeq,
                wireBytes = bytes,
                description = "rec_pull $recId $fromSeq $clamped",
            ),
        )
    }

    private fun emitRecInfo(actions: MutableList<MeetingReceiverAction>) {
        val cmdSeq = nextCmdSeq()
        val bytes = MeetingCommand.recInfo(cmdSeq)
        lastInfoSentAtMs = clockMs()
        actions.add(
            MeetingReceiverAction.SendCommand(
                seq = cmdSeq,
                wireBytes = bytes,
                description = "rec_info",
            ),
        )
    }

    private fun computeGapCount(targetExclusive: Long): Int =
        minOf(
            MeetingCommand.MAX_PULL_COUNT.toLong(),
            (targetExclusive - expectedSeq).coerceAtLeast(1L),
        ).toInt()

    private fun recordMark(seq: Long, tsMs: Long) {
        if (marksList.any { it.seq == seq }) return
        marksList.add(
            MeetingMark(
                seq = seq,
                tsMs = tsMs,
                wallTime = wallClockIso(),
                note = "",
            ),
        )
    }

    public companion object {
        public const val DEFAULT_ACK_INTERVAL_FRAMES: Int = 20
        public const val DEFAULT_GAP_TIMEOUT_MS: Long = 300L
        public const val DEFAULT_PULL_RETRY_MS: Long = 1_500L
        public const val DEFAULT_MAX_REORDER_BUFFER: Int = 2_048
        private const val INFO_THROTTLE_MS: Long = 1_000L
    }
}
