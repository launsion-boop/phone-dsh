// SPDX-License-Identifier: MIT
// phone-dsh — :domain tests: Link <-> dshbot meeting control protocol, CRC-16/CCITT-FALSE,
// REPLAY CRC invariance, audio characteristic demux, and USB NCM TCP framing.

package com.phonedsh.domain.device.tonolink.meeting

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingProtocolAndFrameTest {
    @Test
    fun crc16CcittFalseMatchesStandardVector() {
        val check = Crc16CcittFalse.compute("123456789".toByteArray(Charsets.US_ASCII))
        assertEquals(0x29B1, check)
    }

    @Test
    fun replayFlagBitIsMaskedBeforeCrcSoLiveAndReplayFramesShareIdenticalCrc() {
        val payload = byteArrayOf(0x18, 0x11, 0x22, 0x33, 0x44, 0x55)
        val live = MeetingAudioFrame.build(
            flags = MeetingAudioFrame.FLAG_FIRST or MeetingAudioFrame.FLAG_SPEECH,
            recId = 42u,
            seq = 0u,
            tsMs = 0u,
            opusPayload = payload,
        )
        val replay = MeetingAudioFrame.build(
            flags = MeetingAudioFrame.FLAG_FIRST or MeetingAudioFrame.FLAG_SPEECH or MeetingAudioFrame.FLAG_REPLAY,
            recId = 42u,
            seq = 0u,
            tsMs = 0u,
            opusPayload = payload,
        )

        assertEquals("live and REPLAY frames must carry identical CRC16", live.crc16, replay.crc16)

        val liveWire = live.encode()
        val replayWire = replay.encode()
        assertFalse((liveWire[2].toInt() and MeetingAudioFrame.FLAG_REPLAY) != 0)
        assertTrue((replayWire[2].toInt() and MeetingAudioFrame.FLAG_REPLAY) != 0)
        assertEquals(liveWire[15], replayWire[15])
        assertEquals(liveWire[16], replayWire[16])

        val parsedLive = requireNotNull(MeetingAudioFrame.parse(liveWire))
        val parsedReplay = requireNotNull(MeetingAudioFrame.parse(replayWire))
        assertFalse(parsedLive.isReplay)
        assertTrue(parsedReplay.isReplay)
        assertTrue(parsedReplay.isFirst)
        assertTrue(parsedReplay.isSpeech)
        assertEquals(42u, parsedReplay.recId)
        assertEquals(0u, parsedReplay.seq)
        assertArrayEquals(payload, parsedReplay.opusPayload)

        // Flipping a payload bit must fail CRC validation.
        val corrupted = liveWire.copyOf()
        corrupted[MeetingAudioFrame.HEADER_BYTES] = (corrupted[MeetingAudioFrame.HEADER_BYTES].toInt() xor 0x01).toByte()
        assertNull(MeetingAudioFrame.parse(corrupted))
    }

    @Test
    fun audioNotifyDemuxDistinguishesMeetingCallAndListenPackets() {
        val meetingWire = MeetingAudioFrame.build(
            flags = MeetingAudioFrame.FLAG_SPEECH,
            recId = 7u,
            seq = 12u,
            tsMs = 720u,
            opusPayload = byteArrayOf(0x18, 0x01, 0x02),
        ).encode()
        val demuxMeeting = AudioNotifyDemux.demux(meetingWire)
        assertTrue(demuxMeeting is AudioNotifyPacket.Meeting)
        assertEquals(12u, (demuxMeeting as AudioNotifyPacket.Meeting).frame.seq)

        // Corrupted meeting magic >= 17 bytes must be classified as InvalidMeeting, NOT Listen.
        val badMeeting = meetingWire.copyOf().also { it[15] = (it[15].toInt() xor 0xFF).toByte() }
        assertTrue(AudioNotifyDemux.demux(badMeeting) is AudioNotifyPacket.InvalidMeeting)

        // 0xCA 0x11 with length >= 9 -> Call packet preserved.
        val callPacket = byteArrayOf(0xCA.toByte(), 0x11, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val demuxCall = AudioNotifyDemux.demux(callPacket)
        assertTrue(demuxCall is AudioNotifyPacket.Call)
        assertArrayEquals(callPacket, (demuxCall as AudioNotifyPacket.Call).raw)

        // Short packet or legacy 4-byte listen frame -> Listen preserved.
        val listenPacket = byteArrayOf(0x01, 0x00, 0x01, 0x05, 0x18, 0xAA.toByte())
        val demuxListen = AudioNotifyDemux.demux(listenPacket)
        assertTrue(demuxListen is AudioNotifyPacket.Listen)
        assertArrayEquals(listenPacket, (demuxListen as AudioNotifyPacket.Listen).raw)

        // 0xA5 0x52 shorter than 17 bytes falls through to Listen per spec §5.2.
        val shortMagic = byteArrayOf(0xA5.toByte(), 0x52, 0x00, 0x01, 0x02)
        assertTrue(AudioNotifyDemux.demux(shortMagic) is AudioNotifyPacket.Listen)
    }

    @Test
    fun controlCommandsAndStatusParsersCoverSpecSection4() {
        assertEquals("1 rec_start", String(MeetingCommand.recStart(1), Charsets.UTF_8))
        assertEquals("2 rec_start 99", String(MeetingCommand.recStart(2, 99u), Charsets.UTF_8))
        assertEquals("3 rec_pause 99", String(MeetingCommand.recPause(3, 99u), Charsets.UTF_8))
        assertEquals("4 rec_resume 99", String(MeetingCommand.recResume(4, 99u), Charsets.UTF_8))
        assertEquals("5 rec_mark 99", String(MeetingCommand.recMark(5, 99u), Charsets.UTF_8))
        assertEquals("6 rec_stop 99", String(MeetingCommand.recStop(6, 99u), Charsets.UTF_8))
        assertEquals("7 rec_ack 99 120", String(MeetingCommand.recAck(7, 99u, 120u), Charsets.UTF_8))
        assertEquals("8 rec_pull 99 10 64", String(MeetingCommand.recPull(8, 99u, 10u, 64), Charsets.UTF_8))
        assertEquals("9 rec_info", String(MeetingCommand.recInfo(9), Charsets.UTF_8))

        // Out-of-range rec_pull count must fail fast.
        assertThrowsIllegalArg { MeetingCommand.recPull(10, 99u, 0u, 0) }
        assertThrowsIllegalArg { MeetingCommand.recPull(10, 99u, 0u, 65) }

        // Acks
        val ackOk = MeetingCommandAck.parse("ack 12 ok")
        assertEquals(MeetingCommandAck(seq = 12, ok = true), ackOk)
        val ackBusy = MeetingCommandAck.parse("ack 13 err busy")
        assertEquals(
            MeetingCommandAck(seq = 13, ok = false, errorCode = MeetingCommandAck.ErrorCode.BUSY, errorWire = "busy"),
            ackBusy,
        )

        // Events
        val evStart = MeetingStatusEvent.parse("ev rec_start id=3 rate=16000 ch=1 frame_ms=60 codec=opus")
        assertEquals(MeetingStatusEvent.RecStart(3u, 16000, 1, 60, "opus"), evStart)

        val evPauseCall = MeetingStatusEvent.parse("ev rec_pause id=3 frames=120 duration_ms=7200 reason=call")
        assertEquals(
            MeetingStatusEvent.RecPause(3u, 120u, 7200uL, MeetingStatusEvent.PauseReason.CALL),
            evPauseCall,
        )

        val evResume = MeetingStatusEvent.parse("ev rec_resume id=3 frames=120 duration_ms=7200")
        assertEquals(MeetingStatusEvent.RecResume(3u, 120u, 7200uL), evResume)

        val evMark = MeetingStatusEvent.parse("ev rec_mark id=3 seq=1500 ts_ms=90000")
        assertEquals(MeetingStatusEvent.RecMark(3u, 1500u, 90000uL), evMark)

        val evEnd = MeetingStatusEvent.parse("ev rec_end id=3 frames=45200 duration_ms=2712000 reason=stop")
        assertEquals(
            MeetingStatusEvent.RecEnd(3u, 45200u, 2712000uL, MeetingStatusEvent.EndReason.STOP),
            evEnd,
        )

        val evPullDone = MeetingStatusEvent.parse("ev rec_pull_done id=3 from=10 sent=5 oldest=12 newest=16")
        assertEquals(MeetingStatusEvent.RecPullDone(3u, 10u, 5u, 12u, 16u), evPullDone)

        val evInfoEmpty = MeetingStatusEvent.parse("ev rec_info id=3 state=0 oldest=- newest=- acked=- duration_ms=0")
        assertEquals(MeetingStatusEvent.RecInfo(3u, LinkRecordingState.IDLE, null, null, null, 0uL), evInfoEmpty)

        val evInfoActive = MeetingStatusEvent.parse("ev rec_info id=3 state=2 oldest=100 newest=150 acked=99 duration_ms=9000")
        assertEquals(MeetingStatusEvent.RecInfo(3u, LinkRecordingState.PAUSED, 100u, 150u, 99u, 9000uL), evInfoActive)

        // Heartbeat
        val hb = MeetingHeartbeat.parse("st bat=-1 hid=0 ver=0.4.35 up=1234 q=0 abs=0 wake=1 input=0 rec=1 rec_id=3 rec_buf=12")
        assertNotNull(hb)
        assertEquals(LinkRecordingState.RECORDING, hb!!.recState)
        assertEquals(3u, hb.recId)
        assertEquals(12u, hb.recBuf)
        assertEquals("0.4.35", hb.firmwareVersion)
    }

    @Test
    fun usbTcpFrameRoundTripsAuthAndMeetingAudioPayload() {
        val token = "0123456789abcdef0123456789abcdef"
        val authWire = MeetingUsbTcpFrame.authRequest(token).encode()
        val (decodedAuth, consumed) = requireNotNull(MeetingUsbTcpFrame.decodeNext(authWire))
        assertEquals(authWire.size, consumed)
        assertEquals(MeetingGattSpec.USB_KIND_AUTH, decodedAuth.kind)
        assertEquals(token, String(decodedAuth.payload, Charsets.US_ASCII))

        val okBytes = byteArrayOf(0x00, 0x03, 0x00, 'o'.code.toByte(), 'k'.code.toByte())
        val (okFrame, _) = requireNotNull(MeetingUsbTcpFrame.decodeNext(okBytes))
        assertTrue(okFrame.isAuthOk())

        val audioPayload = MeetingAudioFrame.build(
            flags = MeetingAudioFrame.FLAG_FIRST,
            recId = 5u,
            seq = 0u,
            tsMs = 0u,
            opusPayload = byteArrayOf(0x18, 0x09),
        ).encode()
        val tcpAudio = MeetingUsbTcpFrame(MeetingGattSpec.USB_KIND_MEETING_AUDIO, audioPayload).encode()
        val (decodedAudio, _) = requireNotNull(MeetingUsbTcpFrame.decodeNext(tcpAudio))
        assertEquals(MeetingGattSpec.USB_KIND_MEETING_AUDIO, decodedAudio.kind)
        assertTrue(AudioNotifyDemux.demux(decodedAudio.payload) is AudioNotifyPacket.Meeting)
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
