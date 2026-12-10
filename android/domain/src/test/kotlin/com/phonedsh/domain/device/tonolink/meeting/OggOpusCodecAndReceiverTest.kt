// SPDX-License-Identifier: MIT
// phone-dsh — :domain tests: RFC 7845 incremental Ogg Opus writer/demuxer,
// fsync-before-rec_ack ordering, 300ms gap rec_pull, oldest silence fill (0x18),
// call-pause -> resume, reconnect recovery, and rec_end gap closure.

package com.phonedsh.domain.device.tonolink.meeting

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OggOpusCodecAndReceiverTest {
    private class TracingDurableSink(
        private val failOnSync: Boolean = false,
    ) : DurableByteSink {
        val out = ByteArrayOutputStream()
        val trace = ArrayList<String>()

        override fun write(bytes: ByteArray) {
            out.write(bytes)
            trace.add("write:${bytes.size}")
        }

        override fun flush() {
            trace.add("flush")
        }

        override fun sync() {
            if (failOnSync) {
                trace.add("sync_failed")
                throw IOException("simulated disk fsync error")
            }
            trace.add("sync")
        }

        override fun close() {
            trace.add("close")
        }
    }

    private fun sampleOpus60ms(seed: Int): ByteArray =
        byteArrayOf(0x18, (seed and 0xFF).toByte(), ((seed * 7) and 0xFF).toByte(), 0x5A)

    private fun makeFrame(
        recId: UInt = 3u,
        seq: Int,
        flags: Int = MeetingAudioFrame.FLAG_SPEECH,
        payload: ByteArray = sampleOpus60ms(seq),
    ): MeetingAudioFrame = MeetingAudioFrame.build(
        flags = flags,
        recId = recId,
        seq = seq.toUInt(),
        tsMs = (seq * 60).toUInt(),
        opusPayload = payload,
    )

    @Test
    fun incrementalOggOpusWriterProducesValidRfc7845StreamWithHeadersCrcGranuleAndEos() {
        val silence = OpusPacketUtil.silence(60)
        assertArrayEquals(byteArrayOf(0x18), silence)
        assertEquals(2880, OpusPacketUtil.sampleCount48k(silence))

        val sink = InMemoryDurableByteSink()
        val writer = IncrementalOggOpusWriter(sink)
        writer.writeHeaders()

        // Write 35 frames (2.1 s -> forces incremental ~16-17 frame page flushes).
        val expectedPackets = (0 until 35).map { idx ->
            if (idx == 10) silence else sampleOpus60ms(idx)
        }
        for (pkt in expectedPackets) {
            writer.writePacket(pkt)
        }
        writer.finish()

        val bytes = sink.toByteArray()
        val stream = OggOpusDemuxer.parse(bytes)

        assertEquals(1, stream.channels)
        assertEquals(312, stream.preSkip)
        assertEquals(16_000, stream.inputSampleRate)
        assertTrue(stream.pages.first().isBeginningOfStream)
        assertTrue(stream.pages.last().isEndOfStream)
        // Page 0 = OpusHead, Page 1 = OpusTags, plus >= 2 audio pages (17+17+1 frames).
        assertTrue("expected incremental Ogg pages, got ${stream.pages.size}", stream.pages.size >= 4)
        assertEquals(35UL * 2880UL, stream.finalGranule)
        assertEquals(expectedPackets.size, stream.packets.size)
        for (i in expectedPackets.indices) {
            assertArrayEquals("packet $i mismatch", expectedPackets[i], stream.packets[i])
        }
    }

    @Test
    fun fsyncAlwaysHappensStrictlyBeforeRecAckEmissionAndFailureBlocksAck() {
        val trace = ArrayList<String>()
        val sink = object : DurableByteSink {
            val bytes = ByteArrayOutputStream()
            override fun write(bytes: ByteArray) { this.bytes.write(bytes) }
            override fun flush() { trace.add("flush") }
            override fun sync() { trace.add("fsync") }
            override fun close() { trace.add("close") }
        }
        var cmdSeq = 1
        val receiver = MeetingReliableReceiver(
            recId = 9u,
            writer = IncrementalOggOpusWriter(sink),
            nextCmdSeq = { cmdSeq++ },
            clockMs = { 1_000L },
            wallClockIso = { "2026-12-07T16:00:00+08:00" },
        )

        var emittedAck: String? = null
        for (seq in 0 until 20) {
            val actions = receiver.onAudioFrame(makeFrame(recId = 9u, seq = seq))
            for (action in actions) {
                val cmd = action as MeetingReceiverAction.SendCommand
                trace.add("cmd:${cmd.wireText}")
                emittedAck = cmd.wireText
            }
        }

        assertEquals("1 rec_ack 9 19", emittedAck)
        val syncIdx = trace.indexOf("fsync")
        val ackIdx = trace.indexOf("cmd:1 rec_ack 9 19")
        assertTrue("fsync must occur before rec_ack: $trace", syncIdx in 0 until ackIdx)
        assertEquals(19L, receiver.snapshot().durableSeq)

        // Duplicate frames (seq 0..19 re-delivered as REPLAY) must be ignored without re-writing.
        val dupActions = receiver.onAudioFrame(
            makeFrame(recId = 9u, seq = 5, flags = MeetingAudioFrame.FLAG_REPLAY),
        )
        assertTrue(dupActions.isEmpty())
        assertEquals(1L, receiver.snapshot().duplicateFrames)

        // If fsync fails, rec_ack MUST NOT be emitted.
        val failingSink = TracingDurableSink(failOnSync = true)
        val failingReceiver = MeetingReliableReceiver(
            recId = 10u,
            writer = IncrementalOggOpusWriter(failingSink),
            nextCmdSeq = { 1 },
            clockMs = { 1_000L },
            wallClockIso = { "2026-12-07T16:00:00+08:00" },
        )
        for (seq in 0 until 19) {
            assertTrue(failingReceiver.onAudioFrame(makeFrame(recId = 10u, seq = seq)).isEmpty())
        }
        var threw = false
        try {
            failingReceiver.onAudioFrame(makeFrame(recId = 10u, seq = 19))
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("fsync failure must propagate", threw)
        assertEquals(-1L, failingReceiver.snapshot().durableSeq)
        assertEquals(-1L, failingReceiver.snapshot().lastAckedSeq)
    }

    @Test
    fun gapTriggersRecPullAfter300msAndOldestOverrunFills60msSilencePackets() {
        var nowMs = 1_000L
        var cmdSeq = 1
        val sink = InMemoryDurableByteSink()
        val receiver = MeetingReliableReceiver(
            recId = 5u,
            writer = IncrementalOggOpusWriter(sink),
            nextCmdSeq = { cmdSeq++ },
            clockMs = { nowMs },
            wallClockIso = { "2026-12-07T16:00:00+08:00" },
        )

        // Frames 0, 1 arrive normally.
        assertTrue(receiver.onAudioFrame(makeFrame(recId = 5u, seq = 0)).isEmpty())
        assertTrue(receiver.onAudioFrame(makeFrame(recId = 5u, seq = 1)).isEmpty())

        // Frames 2, 3, 4 are missing; frame 5 arrives -> gap detected at t=1000ms.
        assertTrue(receiver.onAudioFrame(makeFrame(recId = 5u, seq = 5)).isEmpty())

        // At 299ms: still waiting for natural reorder, no rec_pull yet.
        nowMs = 1_299L
        assertTrue(receiver.onTick(nowMs).isEmpty())

        // At 300ms: emits rec_pull 5 2 3.
        nowMs = 1_300L
        val pullActions = receiver.onTick(nowMs)
        assertEquals(1, pullActions.size)
        assertEquals("1 rec_pull 5 2 3", (pullActions[0] as MeetingReceiverAction.SendCommand).wireText)

        // Link answers ev rec_pull_done with oldest=4 (frames 2 & 3 were overwritten in PSRAM),
        // and delivers REPLAY frame 4.
        assertTrue(
            receiver.onAudioFrame(
                makeFrame(recId = 5u, seq = 4, flags = MeetingAudioFrame.FLAG_REPLAY),
            ).isEmpty(),
        )
        val doneActions = receiver.onStatusEvent(
            MeetingStatusEvent.RecPullDone(recId = 5u, from = 2u, sent = 1u, oldest = 4u, newest = 5u),
        )
        // Must have filled seq 2 and 3 with 0x18 silence, drained buffered 4 and 5, fsynced, and acked seq 5!
        assertEquals(2L, receiver.snapshot().droppedFrames)
        assertEquals(6L, receiver.snapshot().expectedSeq)
        assertEquals(5L, receiver.snapshot().durableSeq)
        assertTrue(doneActions.any { (it as MeetingReceiverAction.SendCommand).wireText == "2 rec_ack 5 5" })

        // Finish recording and inspect the resulting Ogg Opus stream.
        val endActions = receiver.onStatusEvent(
            MeetingStatusEvent.RecEnd(recId = 5u, frames = 6u, durationMs = 360uL, reason = MeetingStatusEvent.EndReason.STOP),
        )
        assertTrue(receiver.snapshot().finalized)
        assertTrue(endActions.any { (it as MeetingReceiverAction.SendCommand).wireText.contains("rec_ack 5 5") })

        val stream = OggOpusDemuxer.parse(sink.toByteArray())
        assertEquals(6, stream.packets.size)
        assertArrayEquals(byteArrayOf(0x18), stream.packets[2])
        assertArrayEquals(byteArrayOf(0x18), stream.packets[3])
        assertArrayEquals(sampleOpus60ms(4), stream.packets[4])
        assertArrayEquals(sampleOpus60ms(5), stream.packets[5])
    }

    @Test
    fun callPauseAndResumeAndReconnectAndEndGapClosure() {
        var nowMs = 5_000L
        var cmdSeq = 1
        val sink = InMemoryDurableByteSink()
        val receiver = MeetingReliableReceiver(
            recId = 8u,
            writer = IncrementalOggOpusWriter(sink),
            nextCmdSeq = { cmdSeq++ },
            clockMs = { nowMs },
            wallClockIso = { "2026-12-07T16:10:00+08:00" },
        )

        // Receive frames 0, 1, 2 (frame 1 has MARK flag).
        receiver.onAudioFrame(makeFrame(recId = 8u, seq = 0, flags = MeetingAudioFrame.FLAG_FIRST))
        receiver.onAudioFrame(makeFrame(recId = 8u, seq = 1, flags = MeetingAudioFrame.FLAG_MARK or MeetingAudioFrame.FLAG_SPEECH))
        receiver.onAudioFrame(makeFrame(recId = 8u, seq = 2))
        assertEquals(1, receiver.snapshot().marks.size)
        assertEquals(60L, receiver.snapshot().marks[0].tsMs)

        // Incoming cellular call pauses recording with reason=call -> immediate fsync + rec_ack 8 2.
        val pauseActions = receiver.onStatusEvent(
            MeetingStatusEvent.RecPause(recId = 8u, frames = 3u, durationMs = 180uL, reason = MeetingStatusEvent.PauseReason.CALL),
        )
        assertTrue(receiver.snapshot().pausedByCall)
        assertEquals(MeetingSessionState.PAUSED_BY_CALL, receiver.snapshot().state)
        assertEquals(1, pauseActions.size)
        assertEquals("1 rec_ack 8 2", (pauseActions[0] as MeetingReceiverAction.SendCommand).wireText)

        // Call ends -> rec_resume restores RECORDING.
        receiver.onStatusEvent(MeetingStatusEvent.RecResume(recId = 8u, frames = 3u, durationMs = 180uL))
        assertFalse(receiver.snapshot().pausedByCall)
        assertEquals(MeetingSessionState.RECORDING, receiver.snapshot().state)

        // Simulate BLE disconnect & reconnect while frames 3, 4 buffered on Link.
        nowMs += 2_000L
        val reconnectActions = receiver.onReconnected()
        assertEquals("2 rec_info", (reconnectActions[0] as MeetingReceiverAction.SendCommand).wireText)

        val infoActions = receiver.onStatusEvent(
            MeetingStatusEvent.RecInfo(
                recId = 8u,
                state = LinkRecordingState.RECORDING,
                oldest = 3u,
                newest = 4u,
                acked = 2u,
                durationMs = 300uL,
            ),
        )
        assertEquals("3 rec_pull 8 3 2", (infoActions[0] as MeetingReceiverAction.SendCommand).wireText)

        // Receive ev rec_end frames=5 BEFORE frame 4 arrives -> must NOT finalize until frame 4 is received.
        receiver.onAudioFrame(makeFrame(recId = 8u, seq = 3, flags = MeetingAudioFrame.FLAG_REPLAY))
        receiver.onStatusEvent(MeetingStatusEvent.RecPullDone(8u, 3u, 1u, 3u, 4u))
        val endPending = receiver.onStatusEvent(
            MeetingStatusEvent.RecEnd(recId = 8u, frames = 5u, durationMs = 300uL, reason = MeetingStatusEvent.EndReason.STOP),
        )
        assertFalse("must not finalize while seq 4 is still missing", receiver.snapshot().finalized)
        assertTrue(endPending.any { (it as MeetingReceiverAction.SendCommand).wireText.contains("rec_pull 8 4 1") })

        // Deliver final frame 4 -> receiver closes gap, emits final rec_ack 8 4, writes EOS.
        val finalActions = receiver.onAudioFrame(makeFrame(recId = 8u, seq = 4, flags = MeetingAudioFrame.FLAG_REPLAY))
        assertTrue(receiver.snapshot().finalized)
        assertEquals(4L, receiver.snapshot().durableSeq)
        assertTrue(finalActions.any { (it as MeetingReceiverAction.SendCommand).wireText.contains("rec_ack 8 4") })

        val parsed = OggOpusDemuxer.parse(sink.toByteArray())
        assertEquals(5, parsed.packets.size)
        assertTrue(parsed.pages.last().isEndOfStream)
    }
}
