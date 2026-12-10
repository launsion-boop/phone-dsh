// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLETests: Link <-> dshbot meeting recording & summary tests (v1).

import Foundation
import XCTest
@testable import PhoneDSHBLE

final class MeetingRecordingTests: XCTestCase {
    private var tempRoot: URL!

    override func setUpWithError() throws {
        tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("pdsh-meeting-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let tempRoot {
            try? FileManager.default.removeItem(at: tempRoot)
        }
    }

    /// Generates a synthetic valid 60 ms mono SILK Opus packet (TOC 0x18 + payload bytes).
    private func makeOpusPacket(byte: UInt8 = 0xAA, payloadLength: Int = 40) -> Data {
        var data = Data([0x18])
        if payloadLength > 1 {
            data.append(Data(repeating: byte, count: payloadLength - 1))
        }
        return data
    }

    private func makeFrame(recID: UInt32 = 7,
                           seq: UInt32,
                           flags: TonoLinkMeetingFrameFlags = [.speech],
                           tsMs: UInt32? = nil,
                           payload: Data? = nil) -> TonoLinkMeetingFrame {
        let body = payload ?? makeOpusPacket(byte: UInt8(truncatingIfNeeded: seq &+ 1))
        return TonoLinkMeetingFrame(
            flags: flags,
            recID: recID,
            seq: seq,
            tsMs: tsMs ?? (seq * 60),
            opusPayload: body
        )
    }

    // MARK: - 1. CRC-16/CCITT-FALSE & REPLAY Invariance

    func testCRC16StandardVector() {
        let crc = TonoLinkCRC16.checksum(Data("123456789".utf8))
        XCTAssertEqual(crc, 0x29B1)
    }

    func testFrameCRCReplayInvarianceAndCorruptionDrop() {
        let payload = makeOpusPacket(byte: 0x55, payloadLength: 32)
        let live = TonoLinkMeetingFrame(
            flags: [.first, .speech, .mark],
            recID: 42,
            seq: 0,
            tsMs: 0,
            opusPayload: payload
        )
        let replay = TonoLinkMeetingFrame(
            flags: [.first, .speech, .mark, .replay],
            recID: 42,
            seq: 0,
            tsMs: 0,
            opusPayload: payload
        )

        // REPLAY bit (0x04) must be cleared before CRC calculation.
        XCTAssertEqual(live.crc16, replay.crc16)

        let parsedLive = TonoLinkMeetingFrame.parse(live.encode())
        let parsedReplay = TonoLinkMeetingFrame.parse(replay.encode())
        XCTAssertEqual(parsedLive, live)
        XCTAssertEqual(parsedReplay, replay)

        // Corrupt a payload byte -> must fail CRC and return nil.
        var corrupted = live.encode()
        corrupted[corrupted.count - 1] ^= 0x01
        XCTAssertNil(TonoLinkMeetingFrame.parse(corrupted))
        if case .meetingInvalid = TonoLinkAudioDemux.classify(corrupted) {
            // expected
        } else {
            XCTFail("Expected .meetingInvalid for corrupted 0xA5 0x52 packet")
        }
    }

    // MARK: - 2. Audio Demux (0xA5 0x52 vs 0xCA 0x11 vs listen) & USB kind=5

    func testAudioDemuxPreservesCallAndListenFrames() throws {
        let meeting = makeFrame(recID: 3, seq: 1)
        switch TonoLinkAudioDemux.classify(meeting.encode()) {
        case .meeting(let parsed):
            XCTAssertEqual(parsed, meeting)
        default:
            XCTFail("Expected .meeting")
        }

        // Call frame: 0xCA 0x11 + 7+ bytes.
        let callBytes = Data([0xCA, 0x11, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08])
        XCTAssertEqual(TonoLinkAudioDemux.classify(callBytes), .call(callBytes))

        // Short voice listen frame: 4-byte header [seq u16 LE][flags][turnID] + Opus.
        let listenBytes = Data([0x00, 0x00, 0x01, 0x05, 0x18, 0x22, 0x33])
        XCTAssertEqual(TonoLinkAudioDemux.classify(listenBytes), .listen(listenBytes))
        let voicePacket = TonoLinkVoicePacket.parse(listenBytes, turnID: 5)
        XCTAssertNotNil(voicePacket)
        XCTAssertEqual(voicePacket?.seq, 0)

        // USB NCM TCP kind=5 carries the exact same meeting binary payload.
        let usbEncoded = try TonoLinkUSBFrame.encode(kind: TonoLinkUSBFrame.meetingAudio, payload: meeting.encode())
        var usbDecoder = TonoLinkUSBFrame.Decoder()
        let usbFrames = try usbDecoder.append(usbEncoded)
        XCTAssertEqual(usbFrames.count, 1)
        XCTAssertEqual(usbFrames[0].kind, 5)
        XCTAssertEqual(TonoLinkMeetingFrame.parse(usbFrames[0].payload), meeting)
    }

    // MARK: - 3. Commands, Status Events & Heartbeat

    func testMeetingCommands() throws {
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recStart(seq: 1), as: UTF8.self), "1 rec_start")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recStart(seq: 2, recID: 99), as: UTF8.self), "2 rec_start 99")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recPause(seq: 3, recID: 99), as: UTF8.self), "3 rec_pause 99")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recResume(seq: 4, recID: 99), as: UTF8.self), "4 rec_resume 99")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recMark(seq: 5, recID: 99), as: UTF8.self), "5 rec_mark 99")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recStop(seq: 6, recID: 99), as: UTF8.self), "6 rec_stop 99")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recAck(seq: 7, recID: 99, ackSeq: 19), as: UTF8.self), "7 rec_ack 99 19")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recPull(seq: 8, recID: 99, fromSeq: 20, count: 64), as: UTF8.self), "8 rec_pull 99 20 64")
        XCTAssertEqual(String(decoding: try TonoLinkMeetingCommand.recInfo(seq: 9), as: UTF8.self), "9 rec_info")

        XCTAssertThrowsError(try TonoLinkMeetingCommand.recPull(seq: 10, recID: 99, fromSeq: 0, count: 0))
        XCTAssertThrowsError(try TonoLinkMeetingCommand.recPull(seq: 11, recID: 99, fromSeq: 0, count: 65))
    }

    func testMeetingEventsAndHeartbeatParsing() {
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_start id=3 rate=16000 ch=1 frame_ms=60 codec=opus"),
            .recStart(id: 3, rate: 16_000, channels: 1, frameMs: 60, codec: "opus")
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_pause id=3 frames=120 duration_ms=7200 reason=call"),
            .recPause(id: 3, frames: 120, durationMs: 7200, reason: .call)
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_resume id=3 frames=120 duration_ms=7200"),
            .recResume(id: 3, frames: 120, durationMs: 7200)
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_mark id=3 seq=42 ts_ms=2520"),
            .recMark(id: 3, seq: 42, tsMs: 2520)
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_end id=3 frames=500 duration_ms=30000 reason=stop"),
            .recEnd(id: 3, frames: 500, durationMs: 30_000, reason: .stop)
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_pull_done id=3 from=10 sent=5 oldest=10 newest=50"),
            .recPullDone(id: 3, from: 10, sent: 5, oldest: 10, newest: 50)
        )
        XCTAssertEqual(
            TonoLinkMeetingEvent.parse("ev rec_info id=3 state=2 oldest=- newest=- acked=- duration_ms=7200"),
            .recInfo(id: 3, state: .paused, oldest: nil, newest: nil, acked: nil, durationMs: 7200)
        )

        let hb = TonoLinkMeetingHeartbeat.parse("st bat=-1 hid=0 ver=0.4.35 up=1234 q=0 abs=0 wake=1 input=0 rec=1 rec_id=3 rec_buf=12")
        XCTAssertEqual(hb, TonoLinkMeetingHeartbeat(state: .recording, recID: 3, bufferedFrames: 12))
        // Legacy heartbeat without rec fields returns nil cleanly.
        XCTAssertNil(TonoLinkMeetingHeartbeat.parse("st bat=-1 hid=0 ver=0.4.30 up=1234 q=0"))
    }

    // MARK: - 4. Strict fsync-before-rec_ack Ordering & Ogg Opus Validation

    func testFsyncStrictlyPrecedesRecAckAndProducesValidOggOpus() throws {
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        var events: [String] = []
        let receiver = try MeetingRecordingReceiver(
            recID: 11,
            deviceID: "PhoneAgent-TEST",
            storage: storage,
            oggOptions: MeetingOggOpusOptions(serialNumber: 0x12345678, preSkip: 312, inputSampleRate: 16_000, channels: 1),
            syncHandler: { fd in
                XCTAssertEqual(fsync(fd), 0)
                events.append("fsync")
            }
        )

        // Feed 25 frames in order: ack should trigger at frame 19 (20th frame) AFTER fsync.
        for seq: UInt32 in 0..<25 {
            let flags: TonoLinkMeetingFrameFlags = seq == 0 ? [.first, .speech] : [.speech]
            let actions = try receiver.handleFrame(makeFrame(recID: 11, seq: seq, flags: flags))
            for action in actions {
                if case .sendRecAck(let id, let ackSeq) = action {
                    events.append("ack:\(id):\(ackSeq)")
                }
            }
        }
        XCTAssertEqual(events, ["fsync", "ack:11:19"])
        XCTAssertEqual(receiver.durableSeq, 19)

        // End event for 25 frames -> final fsync + EOS + final rec_ack 24.
        let endActions = try receiver.handleEvent(.recEnd(id: 11, frames: 25, durationMs: 1500, reason: .stop))
        for action in endActions {
            if case .sendRecAck(let id, let ackSeq) = action {
                events.append("ack:\(id):\(ackSeq)")
            }
        }
        XCTAssertEqual(events, ["fsync", "ack:11:19", "fsync", "ack:11:24"])
        XCTAssertEqual(receiver.phase, .completed)

        // Demux the written `audio.opus` and validate RFC 7845 headers, granule, CRC32 & EOS.
        let oggData = try Data(contentsOf: receiver.directory.audioURL)
        let stream = try MeetingOggOpusDemuxer.parse(oggData)
        XCTAssertEqual(stream.channels, 1)
        XCTAssertEqual(stream.preSkip, 312)
        XCTAssertEqual(stream.inputSampleRate, 16_000)
        XCTAssertEqual(stream.packets.count, 25)
        XCTAssertEqual(stream.finalGranule, UInt64(25 * 2880))
        XCTAssertTrue(stream.pages.first?.isBeginningOfStream == true)
        XCTAssertTrue(stream.pages.last?.isEndOfStream == true)
        // Page 0 = OpusHead, Page 1 = OpusTags, plus multiple incremental audio pages (~17 frames/page).
        XCTAssertGreaterThanOrEqual(stream.pages.count, 4)
    }

    func testFailedFsyncNeverEmitsRecAck() throws {
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        let receiver = try MeetingRecordingReceiver(
            recID: 12,
            deviceID: "PhoneAgent-TEST",
            storage: storage,
            syncHandler: { _ in throw MeetingOggOpusError.ioFailure("simulated disk full") }
        )

        for seq: UInt32 in 0..<19 {
            let actions = try receiver.handleFrame(makeFrame(recID: 12, seq: seq))
            XCTAssertTrue(actions.isEmpty)
        }
        // 20th frame triggers flushAndSync -> throws -> durableSeq remains nil and no rec_ack emitted.
        XCTAssertThrowsError(try receiver.handleFrame(makeFrame(recID: 12, seq: 19)))
        XCTAssertNil(receiver.durableSeq)
        XCTAssertNil(receiver.lastAckedSeq)
    }

    // MARK: - 5. Out-of-order, Dedup, 300ms Gap rec_pull & Unrecoverable Silence Fill (0x18)

    func testGapPullDedupAndUnrecoverableSilenceFill() throws {
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        var currentTime = Date(timeIntervalSince1970: 1_700_000_000)
        let receiver = try MeetingRecordingReceiver(
            recID: 21,
            deviceID: "PhoneAgent-TEST",
            storage: storage,
            nowProvider: { currentTime }
        )

        // Frame 0 arrives, duplicate frame 0 is ignored.
        _ = try receiver.handleFrame(makeFrame(recID: 21, seq: 0, flags: [.first, .speech]))
        _ = try receiver.handleFrame(makeFrame(recID: 21, seq: 0, flags: [.first, .speech, .replay]))
        XCTAssertEqual(receiver.expectedSeq, 1)

        // Frames 1..3 missing; frame 4 arrives out of order.
        _ = try receiver.handleFrame(makeFrame(recID: 21, seq: 4))
        XCTAssertEqual(receiver.expectedSeq, 1)
        XCTAssertEqual(receiver.bufferedOutOfOrderCount, 1)

        // Before 300 ms -> no rec_pull yet.
        currentTime = currentTime.addingTimeInterval(0.200)
        XCTAssertTrue(try receiver.pollTimers().isEmpty)

        // At >= 300 ms -> emits rec_pull for [1, 4) -> count 3.
        currentTime = currentTime.addingTimeInterval(0.150)
        XCTAssertEqual(try receiver.pollTimers(), [.sendRecPull(recID: 21, fromSeq: 1, count: 3)])

        // Suppose seq 1 and 2 were evicted from PSRAM (oldest == 3), and seq 3 was replayed.
        _ = try receiver.handleFrame(makeFrame(recID: 21, seq: 3, flags: [.replay, .speech]))
        let pullDoneActions = try receiver.handleEvent(
            .recPullDone(id: 21, from: 1, sent: 1, oldest: 3, newest: 4)
        )
        // [1, 3) filled with 2 silence frames (0x18), then buffered 3 & 4 drained -> durableSeq = 4!
        XCTAssertTrue(pullDoneActions.contains(.sendRecAck(recID: 21, ackSeq: 4)))
        XCTAssertEqual(receiver.expectedSeq, 5)
        XCTAssertEqual(receiver.metadata.droppedFrames, 2)
        XCTAssertEqual(receiver.metadata.totalFrames, 5)

        // Finalize via empty LAST frame at seq=5.
        let finalActions = try receiver.handleFrame(
            TonoLinkMeetingFrame(flags: [.last], recID: 21, seq: 5, tsMs: 300, opusPayload: Data())
        )
        XCTAssertTrue(finalActions.contains(where: {
            if case .sessionFinalized = $0 { return true }
            return false
        }))

        let stream = try MeetingOggOpusDemuxer.parse(Data(contentsOf: receiver.directory.audioURL))
        XCTAssertEqual(stream.packets.count, 5)
        XCTAssertEqual(stream.packets[1], Data([0x18]))
        XCTAssertEqual(stream.packets[2], Data([0x18]))
    }

    // MARK: - 6. Call Pause -> Resume & Reconnect Recovery

    func testCallPauseResumeAndReconnectRecovery() throws {
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        let receiver = try MeetingRecordingReceiver(
            recID: 33,
            deviceID: "PhoneAgent-TEST",
            storage: storage
        )

        for seq: UInt32 in 0..<5 {
            _ = try receiver.handleFrame(makeFrame(recID: 33, seq: seq))
        }

        // Incoming cellular call pauses recording with reason=call; must flush & ack seq 4.
        let pauseActions = try receiver.handleEvent(.recPause(id: 33, frames: 5, durationMs: 300, reason: .call))
        XCTAssertEqual(receiver.phase, .paused(reason: .call))
        XCTAssertEqual(pauseActions, [.sendRecAck(recID: 33, ackSeq: 4)])
        XCTAssertEqual(receiver.durableSeq, 4)

        // Call ends -> resume.
        _ = try receiver.handleEvent(.recResume(id: 33, frames: 5, durationMs: 300))
        XCTAssertEqual(receiver.phase, .recording)

        // Simulated BLE reconnect: heartbeat reports rec_buf=8 -> triggers rec_info.
        let hbActions = receiver.handleHeartbeat(
            TonoLinkMeetingHeartbeat(state: .recording, recID: 33, bufferedFrames: 8),
            afterReconnect: true
        )
        XCTAssertEqual(hbActions, [.sendRecInfo])

        // Device replies ev rec_info oldest=5 newest=12 -> triggers rec_pull from 5 count 8.
        let infoActions = try receiver.handleEvent(
            .recInfo(id: 33, state: .recording, oldest: 5, newest: 12, acked: 4, durationMs: 780)
        )
        XCTAssertEqual(infoActions, [.sendRecPull(recID: 33, fromSeq: 5, count: 8)])

        // Recording ends at 13 frames while frames 5..12 are still missing -> enters finalizing & pulls.
        let endActions = try receiver.handleEvent(.recEnd(id: 33, frames: 13, durationMs: 780, reason: .stop))
        XCTAssertEqual(receiver.phase, .finalizing)
        XCTAssertEqual(endActions, [.sendRecPull(recID: 33, fromSeq: 5, count: 8)])

        // Deliver missing frames 5..12 -> completes and sends final ack 12.
        var completed = false
        var finalAck: UInt32?
        for seq: UInt32 in 5..<13 {
            let acts = try receiver.handleFrame(makeFrame(recID: 33, seq: seq, flags: [.replay, .speech]))
            for act in acts {
                if case .sendRecAck(33, let ackSeq) = act { finalAck = ackSeq }
                if case .sessionFinalized = act { completed = true }
            }
        }
        XCTAssertTrue(completed)
        XCTAssertEqual(finalAck, 12)
        XCTAssertEqual(receiver.phase, .completed)
    }

    // MARK: - 7. Storage, Chunked ASR Upload, Retryable Failure & Summary Composer

    func testASRChunkingRetryAndSummaryPersistence() async throws {
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        let dir = try storage.createMeetingDirectory(recID: 50)
        let writer = try IncrementalOggOpusWriter(url: dir.audioURL)
        // 60 frames = 3.6 seconds; place a 1-byte silence frame at index 29 to test silence boundary preference.
        for i in 0..<60 {
            if i == 29 {
                try writer.append(packet: MeetingOpusPacket.silence60ms)
            } else {
                try writer.append(packet: makeOpusPacket(byte: UInt8(i + 1), payloadLength: 80))
            }
        }
        try writer.finish()

        let initialSession = MeetingSessionMetadata(
            recID: 50,
            deviceID: "PhoneAgent-TEST",
            title: "2026-12-07 16:00 会议录音",
            startedAt: "2026-12-07T16:00:00+08:00",
            endedAt: "2026-12-07T16:00:04+08:00",
            durationMs: 3600,
            totalFrames: 60,
            droppedFrames: 0,
            marks: [MeetingMark(seq: 30, tsMs: 1800, wallTime: "2026-12-07T16:00:02+08:00", note: "关键决议")],
            state: .recorded
        )
        try storage.saveSession(initialSession, in: dir)

        // 1) Failure path: ASR fails -> state becomes transcribing_failed and audio.opus stays intact.
        let failingASR = WhisperMeetingASRClient(
            configuration: WhisperMeetingASRConfiguration(
                baseURL: URL(string: "https://api.example.com/v1")!,
                apiKey: "test-token",
                maxChunkDurationMs: 2000
            ),
            transport: { request in
                let response = HTTPURLResponse(url: request.url!, statusCode: 503, httpVersion: nil, headerFields: nil)!
                return (Data("service unavailable".utf8), response)
            }
        )
        let failingPipeline = MeetingTranscriptionPipeline(
            storage: storage,
            chunker: MeetingAudioChunker(maxChunkBytes: 25 * 1024 * 1024, maxChunkDurationMs: 2000, searchWindowMs: 500),
            transcriber: failingASR
        )

        do {
            _ = try await failingPipeline.transcribe(directory: dir)
            XCTFail("Expected ASR failure")
        } catch {
            // expected
        }
        let failedSession = try storage.loadSession(in: dir)
        XCTAssertEqual(failedSession.state, .transcribingFailed)
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.audioURL.path))

        // 2) Retry succeeds with 2 chunks -> merged transcript timestamps offset correctly!
        final class Counter: @unchecked Sendable { var calls = 0 }
        let counter = Counter()
        let okASR = WhisperMeetingASRClient(
            configuration: WhisperMeetingASRConfiguration(
                baseURL: URL(string: "https://api.example.com/v1")!,
                apiKey: "test-token",
                maxChunkDurationMs: 2000
            ),
            transport: { request in
                counter.calls += 1
                let idx = counter.calls
                let json = """
                {
                  "language": "chinese",
                  "segments": [
                    { "start": 0.2, "end": 1.4, "text": "第 \(idx) 段讨论内容" }
                  ]
                }
                """
                let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!
                return (Data(json.utf8), response)
            }
        )
        let okPipeline = MeetingTranscriptionPipeline(
            storage: storage,
            chunker: MeetingAudioChunker(maxChunkBytes: 25 * 1024 * 1024, maxChunkDurationMs: 2000, searchWindowMs: 500),
            transcriber: okASR
        )
        let transcript = try await okPipeline.transcribe(directory: dir)
        XCTAssertEqual(counter.calls, 2)
        XCTAssertEqual(transcript.language, "zh")
        XCTAssertEqual(transcript.segments.count, 2)
        XCTAssertEqual(transcript.segments[0].startMs, 200)
        // Split at silence packet index 29 -> second chunk starts at 30 * 60 ms = 1800 ms -> 1800 + 200 = 2000 ms.
        XCTAssertEqual(transcript.segments[1].startMs, 2000)
        XCTAssertEqual(try storage.loadTranscript(in: dir), transcript)

        // 3) Summary composer sends marks[] & [MM:SS] transcript, persists summary.md & sets state=summarized.
        final class PromptCapture: @unchecked Sendable { var userPrompt = "" }
        let capture = PromptCapture()
        let mockSummaryModel = HTTPMetadataMeetingSummaryModel(
            configuration: MeetingSummaryModelConfiguration(
                baseURL: URL(string: "https://api.example.com/v1")!,
                apiKey: "test-key",
                model: "example-model"
            ),
            transport: { request in
                if let body = request.httpBody,
                   let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
                   let msgs = obj["messages"] as? [[String: Any]] {
                    capture.userPrompt = (msgs.last?["content"] as? String) ?? ""
                }
                let md = """
                ## 1. 会议概览
                - 主题：测试会议总结

                ## 2. 关键结论与决策
                - [00:02] 确认按期推进联调验收

                ## 3. 待办事项（Action Items）
                - 负责人：待明确 / 事项：完成真机测试 / 截止时间：待明确

                ## 4. 重点讨论拆解
                - ★ [00:01] 用户重点标记：关键决议

                ## 5. 未决问题与后续风险
                - 弱网重连时的长时断链回归
                """
                let respObj: [String: Any] = ["choices": [["message": ["content": md]]]]
                let respData = try JSONSerialization.data(withJSONObject: respObj)
                let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!
                return (respData, response)
            }
        )

        let composer = MeetingSummaryComposer(storage: storage, model: mockSummaryModel)
        let summary = try await composer.compose(directory: dir)

        XCTAssertTrue(capture.userPrompt.contains("用户重点标记时刻"))
        XCTAssertTrue(capture.userPrompt.contains("[00:01]"))
        for heading in MeetingSummaryComposer.requiredSectionHeadings {
            XCTAssertTrue(summary.contains(heading), "Missing required section: \(heading)")
        }
        XCTAssertEqual(MeetingSummaryComposer.extractTimestampsMs(from: summary), [2000, 1000])
        XCTAssertEqual(try storage.loadSession(in: dir).state, .summarized)
        XCTAssertEqual(try storage.loadSummary(in: dir), summary)
    }

    // MARK: - 8. Volcengine SeedASR 2.0 SAUC v3 Streaming Wire & Flash DDC/Speaker Diarization

    func testVolcengineSAUCWireRoundtripAndResourceDerivation() throws {
        let base = URL(string: "https://openspeech.example.com/api/v3/auc/bigmodel/recognize/flash")!
        let cfg = try XCTUnwrap(
            VolcengineStreamingConfiguration.from(
                baseURL: base,
                apiKey: "dummy-key",
                model: "volc.seedasr.auc",
                language: "zh"
            )
        )
        XCTAssertEqual(cfg.endpointURL.absoluteString, "wss://openspeech.example.com/api/v3/sauc/bigmodel_async")
        XCTAssertEqual(cfg.resourceID, "volc.seedasr.sauc.duration")

        let initFrame = try VolcengineSAUCWire.packFullClientRequest(config: cfg)
        XCTAssertEqual(initFrame[0], 0x11)
        XCTAssertEqual(initFrame[1], 0x10) // msgFullClientRequest, no seq
        XCTAssertEqual(initFrame[2], 0x10) // JSON, uncompressed

        // Simulate a server FullServerResponse frame (msgType=9, flags=1 pos seq) with committed + partial utterances.
        let payloadJSON = """
        {"result":{"text":"你好世界正在说","utterances":[
            {"text":"你好世界","start_time":100,"end_time":1200,"definite":true,"additions":{"speaker":"1"}},
            {"text":"正在说","start_time":1300,"end_time":1800,"definite":false}
        ],"additions":{"log_id":"log-123"}}}
        """
        let payloadData = Data(payloadJSON.utf8)
        var serverFrame = Data([0x11, 0x91, 0x10, 0x00])
        var seqBE = UInt32(2).bigEndian
        Swift.withUnsafeBytes(of: &seqBE) { serverFrame.append(contentsOf: $0) }
        var lenBE = UInt32(payloadData.count).bigEndian
        Swift.withUnsafeBytes(of: &lenBE) { serverFrame.append(contentsOf: $0) }
        serverFrame.append(payloadData)

        let parsed = VolcengineSAUCWire.parseServerFrame(serverFrame)
        guard case .response(let update, let logID) = parsed else {
            return XCTFail("Expected .response, got \(parsed)")
        }
        XCTAssertEqual(logID, "log-123")
        XCTAssertEqual(update.partialText, "正在说")
        XCTAssertEqual(update.committedUtterances.count, 1)
        XCTAssertEqual(update.committedUtterances.first?.speaker, "Speaker 1")
        XCTAssertFalse(update.isFinal)
    }

    func testVolcengineFlashEnablesDDCAndParsesSpeakers() async throws {
        final class RequestCapture: @unchecked Sendable { var body: Data? }
        let capture = RequestCapture()
        let client = WhisperMeetingASRClient(
            configuration: WhisperMeetingASRConfiguration(
                baseURL: URL(string: "https://openspeech.example.com/api/v3/auc/bigmodel/recognize/flash")!,
                apiKey: "dummy-key",
                model: "volc.seedasr.auc",
                language: "zh",
                expectedSpeakerCount: 2
            ),
            transport: { req in
                capture.body = req.httpBody
                let respJSON = """
                {"result":{"utterances":[
                    {"text":"第一句","start_time":3000,"end_time":5000,"additions":{"speaker":"1"}},
                    {"text":"第二句","start_time":8000,"end_time":10000,"additions":{"speaker":"2"}}
                ]}}
                """
                let http = HTTPURLResponse(
                    url: req.url!,
                    statusCode: 200,
                    httpVersion: nil,
                    headerFields: ["X-Api-Status-Code": "20000000"]
                )!
                return (Data(respJSON.utf8), http)
            }
        )
        let chunk = MeetingAudioChunk(index: 0, startOffsetMs: 0, durationMs: 10_000, data: Data([0x4F, 0x67, 0x67, 0x53]))
        let transcript = try await client.transcribeChunk(chunk, language: "zh", prompt: nil)
        let reqObj = try XCTUnwrap(try JSONSerialization.jsonObject(with: try XCTUnwrap(capture.body)) as? [String: Any])
        let requestField = try XCTUnwrap(reqObj["request"] as? [String: Any])
        XCTAssertEqual(requestField["enable_ddc"] as? Bool, true)
        XCTAssertEqual(requestField["enable_speaker_info"] as? Bool, true)
        XCTAssertEqual(requestField["speaker_num"] as? Int, 2)
        XCTAssertEqual(transcript.segments.map(\.speaker), ["Speaker 1", "Speaker 2"])
    }

    func testLinkifyTimestampsAndParseSeekURL() throws {
        let raw = "结论：浏览器已完成。[00:10][01:27] 详细见 [1:02:05]，已有链接 [00:30](meeting-seek://30000)，非法 [00:99]。"
        let linked = MeetingSummaryComposer.linkifyTimestamps(in: raw)
        XCTAssertEqual(
            linked,
            "结论：浏览器已完成。[00:10](meeting-seek://10000) [01:27](meeting-seek://87000) 详细见 [1:02:05](meeting-seek://3725000)，已有链接 [00:30](meeting-seek://30000)，非法 [00:99]。"
        )
        XCTAssertEqual(MeetingSummaryComposer.parseSeekURL(try XCTUnwrap(URL(string: "meeting-seek://87000"))), 87_000)
        XCTAssertEqual(MeetingSummaryComposer.parseSeekURL(try XCTUnwrap(URL(string: "meeting-seek://3725000"))), 3_725_000)
        XCTAssertNil(MeetingSummaryComposer.parseSeekURL(try XCTUnwrap(URL(string: "https://example.com/87000"))))
    }

    func testDockPresenterStateTableAndInvariants() {
        let t0 = Date(timeIntervalSince1970: 1_700_000_000)
        let meetingID = "20261208-rec1"

        // 1. Recording with live partial shows partial (no timer eating width) + schedules 10s silence wake
        let recLive = MeetingDockSnapshot(
            meetingID: meetingID,
            title: "产品评审",
            phase: .live(blockers: [], activeDurationMs: 479_000)
        )
        let capPartial = CaptionBufferSnapshot(
            session: .meeting(meetingID),
            partialText: "正在讨论浏览器交互",
            partialUpdatedAt: t0,
            latestFinalText: "上一句",
            finalUpdatedAt: t0.addingTimeInterval(-3),
            lastTextAt: t0
        )
        let r1 = LiveCaptionDockPresenter.resolve(meeting: recLive, voice: .idle, captions: capPartial, now: t0)
        guard case .meeting(let p1) = r1.model else { return XCTFail("Expected .meeting") }
        XCTAssertEqual(p1.icon, .recordingWaveform)
        XCTAssertEqual(p1.text, "正在讨论浏览器交互")
        XCTAssertEqual(p1.slotKind, .liveCaption)
        XCTAssertEqual(p1.actionKind, .openLiveTranscript)
        XCTAssertEqual(r1.nextWakeAt, t0.addingTimeInterval(10))

        // 2. Recent final (<10s) still shows caption; >=10s silence switches to "录音中 · 07:59" with nil wake
        let capSilent = CaptionBufferSnapshot(
            session: .meeting(meetingID),
            partialText: "",
            latestFinalText: "刚才说完的一句",
            finalUpdatedAt: t0,
            lastTextAt: t0
        )
        let rRecent = LiveCaptionDockPresenter.resolve(
            meeting: recLive, voice: .idle, captions: capSilent, now: t0.addingTimeInterval(4)
        )
        if case .meeting(let pRecent) = rRecent.model {
            XCTAssertEqual(pRecent.text, "刚才说完的一句")
            XCTAssertEqual(pRecent.slotKind, .liveCaption)
        } else {
            XCTFail("Expected recent caption")
        }
        let rQuiet = LiveCaptionDockPresenter.resolve(
            meeting: recLive, voice: .idle, captions: capSilent, now: t0.addingTimeInterval(10.5)
        )
        if case .meeting(let pQuiet) = rQuiet.model {
            XCTAssertEqual(pQuiet.text, "录音中 · 07:59")
            XCTAssertEqual(pQuiet.slotKind, .statusTimer)
            XCTAssertNil(rQuiet.nextWakeAt)
        } else {
            XCTFail("Expected silent timer fallback")
        }

        // 3. Reconnecting streaming ASR & audio-stalled watchdog states
        let recReconnecting = MeetingDockSnapshot(
            meetingID: meetingID,
            title: "产品评审",
            phase: .live(blockers: [], activeDurationMs: 479_000, audioFramesStalled: false, captionHealth: .reconnecting)
        )
        if case .meeting(let pReconn) = LiveCaptionDockPresenter.resolve(
            meeting: recReconnecting, voice: .idle, captions: CaptionBufferSnapshot(), now: t0
        ).model {
            XCTAssertEqual(pReconn.text, "录音中 · 实时字幕重连中 · 07:59")
        } else {
            XCTFail("Expected reconnecting ASR notice")
        }

        let recStalled = MeetingDockSnapshot(
            meetingID: meetingID,
            title: "产品评审",
            phase: .live(blockers: [], activeDurationMs: 479_000, audioFramesStalled: true)
        )
        if case .meeting(let pStall) = LiveCaptionDockPresenter.resolve(
            meeting: recStalled, voice: .idle, captions: capPartial, now: t0
        ).model {
            XCTAssertEqual(pStall.icon, .audioStalled)
            XCTAssertEqual(pStall.text, "未收到麦克风音频 · 07:59")
        } else {
            XCTFail("Expected stalled audio watchdog notice")
        }

        // 4. Mismatched caption sessionID is ignored (stale late callback guard)
        let staleCap = CaptionBufferSnapshot(
            session: .meeting("old-rec"),
            partialText: "过期残留字幕",
            partialUpdatedAt: t0,
            lastTextAt: t0
        )
        if case .meeting(let pGuarded) = LiveCaptionDockPresenter.resolve(
            meeting: recLive, voice: .idle, captions: staleCap, now: t0
        ).model {
            XCTAssertEqual(pGuarded.text, "录音中 · 07:59")
        } else {
            XCTFail("Expected guarded timer text")
        }

        // 5. Blocker precedence: linkLost > call > manual
        let multiBlocked = MeetingDockSnapshot(
            meetingID: meetingID,
            title: "产品评审",
            phase: .live(blockers: [.manual, .call, .linkLost(deadline: t0.addingTimeInterval(8))], activeDurationMs: 479_000)
        )
        let rLost = LiveCaptionDockPresenter.resolve(meeting: multiBlocked, voice: .idle, captions: capPartial, now: t0)
        if case .meeting(let pLost) = rLost.model {
            XCTAssertEqual(pLost.icon, .linkDisconnected)
            XCTAssertEqual(pLost.text, "蓝牙已断开 · 8秒后自动保存")
            XCTAssertEqual(pLost.actionKind, .saveImmediately)
            XCTAssertNotNil(rLost.nextWakeAt)
        } else {
            XCTFail("Expected linkLost precedence")
        }

        // 6. Phase-scoped dismissal: dismissing `.processing` NEVER suppresses `.ready` or `.failed`!
        var vis = DockVisibilityState(isSceneActive: true)
        vis.dismiss(DockPhaseKey(meetingID: meetingID, phaseKind: .processing))
        let procSnap = MeetingDockSnapshot(meetingID: meetingID, title: "产品评审", phase: .processing(stage: .transcribing, startedAt: t0))
        XCTAssertEqual(
            LiveCaptionDockPresenter.resolve(meeting: procSnap, voice: .idle, captions: capSilent, now: t0, visibility: vis).model,
            .hidden
        )
        let readySnap = MeetingDockSnapshot(meetingID: meetingID, title: "产品评审", phase: .ready(at: t0.addingTimeInterval(15)))
        vis.noteVisible(readySnap.phaseKey, at: t0.addingTimeInterval(15))
        if case .meeting(let pReady) = LiveCaptionDockPresenter.resolve(
            meeting: readySnap, voice: .idle, captions: capSilent, now: t0.addingTimeInterval(18), visibility: vis
        ).model {
            XCTAssertEqual(pReady.icon, .readyCheck)
            XCTAssertEqual(pReady.actionKind, .openDetail)
        } else {
            XCTFail("Dismissing processing must not suppress ready")
        }

        // 7. Visible-only TTL pauses while scene is inactive (background/lock screen)
        vis.setSceneActive(false, at: t0.addingTimeInterval(20)) // 5s accumulated
        // 60 seconds pass while locked/background -> still only 5s visible elapsed -> still visible!
        if case .meeting = LiveCaptionDockPresenter.resolve(
            meeting: readySnap, voice: .idle, captions: capSilent, now: t0.addingTimeInterval(80), visibility: vis
        ).model {
            // Expected: paused in background
        } else {
            XCTFail("TTL must pause while scene is inactive")
        }
        vis.setSceneActive(true, at: t0.addingTimeInterval(80))
        // 3.5 more active seconds (5 + 3.5 = 8.5s >= 8s) -> expires to .hidden with nil nextWakeAt!
        let rExpired = LiveCaptionDockPresenter.resolve(
            meeting: readySnap, voice: .idle, captions: capSilent, now: t0.addingTimeInterval(83.5), visibility: vis
        )
        XCTAssertEqual(rExpired.model, .hidden)
        XCTAssertNil(rExpired.nextWakeAt)

        // 8. Multiple ready meetings merge cleanly into "2 份纪要已生成"
        let readyA = MeetingDockSnapshot(meetingID: "mA", title: "会A", phase: .ready(at: t0))
        let readyB = MeetingDockSnapshot(meetingID: "mB", title: "会B", phase: .ready(at: t0.addingTimeInterval(2)))
        var multiVis = DockVisibilityState(isSceneActive: true)
        multiVis.noteVisible(readyA.phaseKey, at: t0)
        multiVis.noteVisible(readyB.phaseKey, at: t0.addingTimeInterval(2))
        if case .meeting(let pMerged) = LiveCaptionDockPresenter.resolve(
            meetings: [readyA, readyB], voice: .idle, captions: CaptionBufferSnapshot(), now: t0.addingTimeInterval(3), visibility: multiVis
        ).model {
            XCTAssertEqual(pMerged.text, "2 份纪要已生成")
            XCTAssertEqual(pMerged.actionKind, .openMeetingList)
            XCTAssertEqual(Set(pMerged.mergedMeetingIDs), Set(["mA", "mB"]))
        } else {
            XCTFail("Expected merged multi-ready banner")
        }

        // 9. Voice mode produces .voice (no meeting action possible) and is suppressed during live meeting
        let voiceCap = CaptionBufferSnapshot(session: .voice("v1"), partialText: "你好小智", partialUpdatedAt: t0, lastTextAt: t0)
        let rVoice = LiveCaptionDockPresenter.resolve(
            meeting: nil, voice: .listening(sessionID: "v1"), captions: voiceCap, now: t0
        )
        if case .voice(let vModel) = rVoice.model {
            XCTAssertEqual(vModel.icon, .voiceListening)
            XCTAssertEqual(vModel.text, "你好小智")
            XCTAssertFalse(vModel.canStopSpeaking)
            XCTAssertNil(rVoice.nextWakeAt)
        } else {
            XCTFail("Expected .voice model")
        }
        if case .meeting = LiveCaptionDockPresenter.resolve(
            meeting: recLive, voice: .listening(sessionID: "v1"), captions: voiceCap, now: t0
        ).model {
            // Expected: live meeting suppresses voice mode
        } else {
            XCTFail("Expected live meeting to suppress voice mode")
        }
    }

    func testNextWakeAtStrictlyAdvancesAndNeverDeadlocks() {
        let t0 = Date(timeIntervalSince1970: 1_750_000_000)

        // 1. Live caption -> advances strictly to t0 + 10s, then transitions to statusTimer (nil)
        let live = MeetingDockSnapshot(
            meetingID: "m-wake",
            title: "会议",
            phase: .live(blockers: [], activeDurationMs: 12_000)
        )
        let cap = CaptionBufferSnapshot(
            session: .meeting("m-wake"),
            partialText: "正在发言中",
            partialUpdatedAt: t0,
            lastTextAt: t0
        )
        let r0 = LiveCaptionDockPresenter.resolve(meeting: live, voice: .idle, captions: cap, now: t0)
        let rMid = LiveCaptionDockPresenter.resolve(meeting: live, voice: .idle, captions: cap, now: t0.addingTimeInterval(3.3))
        XCTAssertEqual(r0.nextWakeAt, rMid.nextWakeAt, "Unrelated mid-interval renders must yield bit-for-bit identical nextWakeAt")
        let wake0 = try! XCTUnwrap(r0.nextWakeAt)
        XCTAssertGreaterThan(wake0, t0)
        let rAtWake = LiveCaptionDockPresenter.resolve(meeting: live, voice: .idle, captions: cap, now: wake0)
        XCTAssertNil(rAtWake.nextWakeAt, "At silence boundary, must switch to statusTimer with nil nextWakeAt (zero deadlock)")

        // 2. Link-lost 10s countdown steps monotonically through every boundary to nil
        let deadline = t0.addingTimeInterval(10)
        let linkLost = MeetingDockSnapshot(
            meetingID: "m-wake",
            title: "会议",
            phase: .live(blockers: [.linkLost(deadline: deadline)], activeDurationMs: 12_000)
        )
        var cursor = t0
        var steps = 0
        while steps < 20 {
            let res = LiveCaptionDockPresenter.resolve(meeting: linkLost, voice: .idle, captions: CaptionBufferSnapshot(), now: cursor)
            guard let next = res.nextWakeAt else { break }
            XCTAssertGreaterThan(next, cursor, "nextWakeAt must strictly exceed now at step \(steps)")
            // Mid-step unrelated render must yield identical anchor boundary
            let mid = cursor.addingTimeInterval(min(0.25, next.timeIntervalSince(cursor) * 0.5))
            let midRes = LiveCaptionDockPresenter.resolve(meeting: linkLost, voice: .idle, captions: CaptionBufferSnapshot(), now: mid)
            XCTAssertEqual(midRes.nextWakeAt, next)
            cursor = next
            steps += 1
        }
        XCTAssertLessThan(steps, 20, "Link-lost countdown must terminate cleanly instead of spinning")
        XCTAssertGreaterThanOrEqual(cursor, deadline)

        // 3. Ready TTL anchor stability & exact termination
        let ready = MeetingDockSnapshot(meetingID: "m-ready", title: "会", phase: .ready(at: t0))
        var vis = DockVisibilityState(isSceneActive: true, visibleDockCount: 1)
        vis.noteVisible(ready.phaseKey, at: t0)
        let rReady0 = LiveCaptionDockPresenter.resolve(meeting: ready, voice: .idle, captions: CaptionBufferSnapshot(), now: t0, visibility: vis)
        let rReadyMid = LiveCaptionDockPresenter.resolve(meeting: ready, voice: .idle, captions: CaptionBufferSnapshot(), now: t0.addingTimeInterval(2.7), visibility: vis)
        XCTAssertEqual(rReady0.nextWakeAt, rReadyMid.nextWakeAt, "Ready expiry Date must not drift across unrelated renders")
        let readyWake = try! XCTUnwrap(rReady0.nextWakeAt)
        XCTAssertGreaterThan(readyWake, t0)
        let rReadyDone = LiveCaptionDockPresenter.resolve(meeting: ready, voice: .idle, captions: CaptionBufferSnapshot(), now: readyWake, visibility: vis)
        XCTAssertEqual(rReadyDone.model, .hidden)
        XCTAssertNil(rReadyDone.nextWakeAt)
    }

    func testDockVisibilityPausesWhenUncoveredOrMultiMounted() {
        let t0 = Date(timeIntervalSince1970: 1_750_000_000)
        let ready = MeetingDockSnapshot(meetingID: "m-vis", title: "会", phase: .ready(at: t0))
        let key = ready.phaseKey

        // App active, but no dock visible (covered by sheet / navigated away) -> TTL must NOT advance
        var vis = DockVisibilityState(isSceneActive: true, visibleDockCount: 0)
        vis.noteVisible(key, at: t0)
        XCTAssertEqual(vis.visibleElapsed(for: key, at: t0.addingTimeInterval(30)), 0, accuracy: 0.001)
        let hiddenWake = LiveCaptionDockPresenter.resolve(meeting: ready, voice: .idle, captions: CaptionBufferSnapshot(), now: t0.addingTimeInterval(30), visibility: vis)
        XCTAssertNil(hiddenWake.nextWakeAt, "Uncovered dock must not schedule TTL wakeups")

        // Two docks mounted simultaneously -> still accumulates at 1x rate (never 2x)
        vis.incrementVisibleDock(at: t0.addingTimeInterval(30))
        vis.incrementVisibleDock(at: t0.addingTimeInterval(30))
        XCTAssertEqual(vis.visibleDockCount, 2)
        XCTAssertEqual(vis.visibleElapsed(for: key, at: t0.addingTimeInterval(34)), 4.0, accuracy: 0.001)

        // One dock unmounts -> still 1 visible, continues 1x
        vis.decrementVisibleDock(at: t0.addingTimeInterval(34))
        XCTAssertEqual(vis.visibleElapsed(for: key, at: t0.addingTimeInterval(36)), 6.0, accuracy: 0.001)

        // Last dock covered/unmounted -> freezes at 6s even 100s later
        vis.decrementVisibleDock(at: t0.addingTimeInterval(36))
        XCTAssertEqual(vis.visibleElapsed(for: key, at: t0.addingTimeInterval(136)), 6.0, accuracy: 0.001)

        // Dock reappears -> expires after remaining 2s
        vis.incrementVisibleDock(at: t0.addingTimeInterval(136))
        XCTAssertEqual(vis.visibleElapsed(for: key, at: t0.addingTimeInterval(138)), 8.0, accuracy: 0.001)
        let expired = LiveCaptionDockPresenter.resolve(meeting: ready, voice: .idle, captions: CaptionBufferSnapshot(), now: t0.addingTimeInterval(138), visibility: vis)
        XCTAssertEqual(expired.model, .hidden)
    }

    func testFinalizeLocallyHonorsDisconnectEndedAt() throws {
        let tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-endedat-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }
        let storage = MeetingRecordingStorage(rootURL: tempRoot)

        let start = Date(timeIntervalSince1970: 1_750_000_000)
        let linkLostAt = start.addingTimeInterval(12)
        let foregroundReturnAt = start.addingTimeInterval(1800) // 30 min later after suspension

        var clock = start
        let receiver = try MeetingRecordingReceiver(
            recID: 9,
            deviceID: "PhoneAgent-Test",
            storage: storage,
            startedAt: start,
            nowProvider: { clock }
        )

        // Feed 10 x 60ms Opus frames (600 ms audio)
        for seq in 0..<10 {
            let frame = TonoLinkMeetingFrame(
                flags: [.speech],
                recID: 9,
                seq: UInt32(seq),
                tsMs: UInt32(seq * 60),
                opusPayload: MeetingOpusPacket.silence(milliseconds: 60)
            )
            _ = try receiver.handleFrame(frame)
        }

        // Simulate app suspended for 30 minutes and reconciled upon foreground return
        clock = foregroundReturnAt
        let actions = try receiver.finalizeLocally(endedAt: linkLostAt)
        XCTAssertEqual(actions.count, 1)
        let saved = try storage.loadSession(in: receiver.directory)
        XCTAssertEqual(saved.state, .recorded)
        XCTAssertEqual(saved.endedAt, MeetingRecordingStorage.iso8601String(from: linkLostAt))
        XCTAssertEqual(saved.durationMs, 600, "Duration must come from audio frames, not 30-min wall-clock suspension")
    }

    func testRepairOrphanedOggOpusTruncatesCorruptTailAndAppendsEOS() throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-repair-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let opusURL = tempDir.appendingPathComponent("audio.opus")
        let writer = try IncrementalOggOpusWriter(url: opusURL)
        // Write 20 x 60ms frames (= 1200ms) and flush WITHOUT calling finish() (simulates OS kill)
        for _ in 0..<20 {
            try writer.append(packet: MeetingOpusPacket.silence(milliseconds: 60))
        }
        try writer.flushAndSync()

        // Append a simulated half-written corrupt tail page
        let handle = try FileHandle(forWritingTo: opusURL)
        try handle.seekToEnd()
        try handle.write(contentsOf: Data("OggS\u{00}\u{00}CORRUPTED_PARTIAL_TAIL".utf8))
        try handle.close()

        let repair = try MeetingOggOpusDemuxer.repairOrphanedStream(at: opusURL)
        XCTAssertGreaterThan(repair.validAudioPages, 0)
        XCTAssertGreaterThan(repair.truncatedBytes, 0)
        XCTAssertTrue(repair.appendedEOS)
        XCTAssertGreaterThanOrEqual(repair.repairedDurationMs, 1100)

        // Verify repaired file parses cleanly with RFC 7845 demuxer and ends with EOS
        let repairedData = try Data(contentsOf: opusURL)
        let parsed = try MeetingOggOpusDemuxer.parse(repairedData)
        XCTAssertEqual(parsed.packets.count, 20)
        XCTAssertEqual(parsed.pages.last?.isEndOfStream, true)

        // Also verify corrupt/garbage-only file is rejected (validAudioPages == 0)
        let badURL = tempDir.appendingPathComponent("bad.opus")
        try Data(repeating: 0xAA, count: 512).write(to: badURL)
        let badRepair = try MeetingOggOpusDemuxer.repairOrphanedStream(at: badURL)
        XCTAssertEqual(badRepair.validAudioPages, 0)
    }

    func testFallbackTranscriptIsNotReusedAsFlashDiarized() throws {
        let seg = MeetingTranscriptSegment(startMs: 0, endMs: 1200, speaker: nil, text: "实时转写草稿")
        let fallback = MeetingTranscript(language: "zh", segments: [seg], source: .streamingFallback, schemaVersion: 1)
        XCTAssertFalse(fallback.isReusableFlashTranscript, "Streaming fallback must never be reused as Flash diarized")

        let legacyNoSource = MeetingTranscript(language: "zh", segments: [seg])
        XCTAssertFalse(legacyNoSource.isReusableFlashTranscript, "Legacy transcript without provenance must not skip Flash retry")

        let emptyFlash = MeetingTranscript(language: "zh", segments: [], source: .flashDiarized, schemaVersion: 1)
        XCTAssertFalse(emptyFlash.isReusableFlashTranscript, "Empty Flash transcript must not be reused")

        let validFlash = MeetingTranscript(
            language: "zh",
            segments: [MeetingTranscriptSegment(startMs: 0, endMs: 1200, speaker: "Speaker 1", text: "正式转写")],
            source: .flashDiarized,
            schemaVersion: 1
        )
        XCTAssertTrue(validFlash.isReusableFlashTranscript)

        // JSON round-trip & backward compatibility with legacy transcript.json lacking `source`
        let encoded = try JSONEncoder().encode(fallback)
        let decoded = try JSONDecoder().decode(MeetingTranscript.self, from: encoded)
        XCTAssertEqual(decoded.source, .streamingFallback)
        XCTAssertEqual(decoded.schemaVersion, 1)
        XCTAssertFalse(decoded.isReusableFlashTranscript)

        let legacyJSON = Data("{\"language\":\"zh\",\"segments\":[{\"start_ms\":0,\"end_ms\":500,\"text\":\"hello\"}]}".utf8)
        let decodedLegacy = try JSONDecoder().decode(MeetingTranscript.self, from: legacyJSON)
        XCTAssertNil(decodedLegacy.source)
        XCTAssertFalse(decodedLegacy.isReusableFlashTranscript)
    }

    func testMidStreamReattachDurationUsesRelativeOffsetNotHardwareClock() throws {
        let tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-reattach-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }
        let storage = MeetingRecordingStorage(rootURL: tempRoot)
        let receiver = try MeetingRecordingReceiver(recID: 4585, deviceID: "PhoneAgent-Test", storage: storage)

        // Mid-stream frame at seq 15282 with cumulative hardware tsMs = 1_238_700 (~20m38s)
        let frame = TonoLinkMeetingFrame(
            flags: [.speech],
            recID: 4585,
            seq: 15_282,
            tsMs: 1_238_700,
            opusPayload: MeetingOpusPacket.silence(milliseconds: 60)
        )
        _ = try receiver.handleFrame(frame)
        XCTAssertEqual(receiver.metadata.totalFrames, 1)
        XCTAssertEqual(receiver.metadata.durationMs, 60, "Single mid-stream frame must report 60ms, not cumulative 20m38s hardware offset")
    }

    func testOggOpusCRCAndRepairMatchesIndependentRFC3533Reference() throws {
        // Independent bit-by-bit RFC 3533 Ogg CRC-32 reference (poly 0x04C11DB7, non-reflected, init 0, no final XOR)
        func referenceRFC3533CRC(_ bytes: [UInt8]) -> UInt32 {
            var crc: UInt32 = 0
            for b in bytes {
                crc ^= UInt32(b) << 24
                for _ in 0..<8 {
                    if (crc & 0x8000_0000) != 0 {
                        crc = (crc << 1) ^ 0x04C1_1DB7
                    } else {
                        crc <<= 1
                    }
                }
            }
            return crc
        }

        // Canonical RFC 3533 Ogg CRC-32 check vector: CRC-32/CKSUM without final XOR (~0x765E7680 == 0x89A1897F)
        let checkBytes = Array("123456789".utf8)
        XCTAssertEqual(referenceRFC3533CRC(checkBytes), 0x89A1_897F)
        XCTAssertEqual(MeetingOggCRC.checksum(Data(checkBytes)), 0x89A1_897F)

        // Build an independent golden Ogg Opus page (OpusHead) using only the reference CRC
        var headPayload = Data("OpusHead".utf8)
        headPayload.append(contentsOf: [1, 1, 0x38, 0x01, 0x80, 0x3E, 0x00, 0x00, 0x00, 0x00, 0]) // 19 bytes
        var goldenPage = Data("OggS".utf8)
        goldenPage.append(contentsOf: [0, 0x02]) // version 0, BOS
        goldenPage.append(contentsOf: [0, 0, 0, 0, 0, 0, 0, 0]) // granule 0
        goldenPage.append(contentsOf: [0x78, 0x56, 0x34, 0x12]) // serial 0x12345678
        goldenPage.append(contentsOf: [0, 0, 0, 0]) // page seq 0
        goldenPage.append(contentsOf: [0, 0, 0, 0]) // crc placeholder
        goldenPage.append(1) // 1 segment
        goldenPage.append(UInt8(headPayload.count))
        goldenPage.append(headPayload)
        var refCRC = referenceRFC3533CRC([UInt8](goldenPage)).littleEndian
        Swift.withUnsafeBytes(of: &refCRC) { goldenPage.replaceSubrange(22..<26, with: $0) }

        // Direction 1: Our demuxer accepts the independently constructed golden Ogg page
        let parsedGolden = try MeetingOggOpusDemuxer.pages(goldenPage)
        XCTAssertEqual(parsedGolden.count, 1)
        XCTAssertTrue(parsedGolden[0].isBeginningOfStream)

        // Direction 2: Every page of a repaired orphaned file passes the independent reference CRC
        // AND decodes cleanly into PCM16 WAV via Apple CoreAudio / AudioToolbox (`boostOggOpusToWavIfEligible`)
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-golden-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let opusURL = tempDir.appendingPathComponent("audio.opus")
        let writer = try IncrementalOggOpusWriter(url: opusURL)
        for _ in 0..<25 {
            try writer.append(packet: MeetingOpusPacket.silence(milliseconds: 60))
        }
        try writer.flushAndSync()
        let handle = try FileHandle(forWritingTo: opusURL)
        try handle.seekToEnd()
        try handle.write(contentsOf: Data([0x4F, 0x67, 0x67, 0x53, 0x00, 0xFF, 0xDE, 0xAD]))
        try handle.close()

        let repair = try MeetingOggOpusDemuxer.repairOrphanedStream(at: opusURL)
        XCTAssertTrue(repair.appendedEOS)
        XCTAssertGreaterThan(repair.validAudioPages, 0)

        let repairedBytes = [UInt8](try Data(contentsOf: opusURL))
        var offset = 0
        var verifiedPageCount = 0
        while offset < repairedBytes.count {
            XCTAssertEqual(Array(repairedBytes[offset..<(offset + 4)]), Array("OggS".utf8))
            let segCount = Int(repairedBytes[offset + 26])
            let headerLen = 27 + segCount
            let bodyLen = repairedBytes[(offset + 27)..<(offset + headerLen)].reduce(0) { $0 + Int($1) }
            let pageLen = headerLen + bodyLen
            var copy = Array(repairedBytes[offset..<(offset + pageLen)])
            let stored = UInt32(copy[22]) | (UInt32(copy[23]) << 8) | (UInt32(copy[24]) << 16) | (UInt32(copy[25]) << 24)
            copy[22] = 0; copy[23] = 0; copy[24] = 0; copy[25] = 0
            XCTAssertEqual(referenceRFC3533CRC(copy), stored, "Independent RFC 3533 CRC mismatch on repaired page \(verifiedPageCount)")
            verifiedPageCount += 1
            offset += pageLen
        }
        XCTAssertGreaterThanOrEqual(verifiedPageCount, 4)
        let wav = MeetingFarFieldAudioBoost.boostOggOpusToWavIfEligible(Data(repairedBytes))
        XCTAssertNotNil(wav, "Repaired Ogg Opus stream must decode cleanly through system Opus decoder")
    }

    func testColdStartDropsLateFrameForExistingRecIDOnDisk() {
        let now = Date(timeIntervalSince1970: 1_750_000_000)
        // Cold start: in-memory recentlyFinalizedAt is nil, but recID 4585 exists on disk
        XCTAssertTrue(MeetingRecordingGuards.shouldDropOrphanFrame(
            recID: 4585,
            flags: [.speech],
            recentlyFinalizedAt: nil,
            onDiskRecIDs: [4585],
            now: now
        ))
        // Late LAST or REPLAY frame for unknown recID is also dropped
        XCTAssertTrue(MeetingRecordingGuards.shouldDropOrphanFrame(
            recID: 9999,
            flags: [.last],
            recentlyFinalizedAt: nil,
            onDiskRecIDs: [],
            now: now
        ))
        XCTAssertTrue(MeetingRecordingGuards.shouldDropOrphanFrame(
            recID: 9999,
            flags: [.replay],
            recentlyFinalizedAt: nil,
            onDiskRecIDs: [],
            now: now
        ))
        // Genuine brand-new live recording frame is accepted
        XCTAssertFalse(MeetingRecordingGuards.shouldDropOrphanFrame(
            recID: 4586,
            flags: [.speech],
            recentlyFinalizedAt: nil,
            onDiskRecIDs: [4585],
            now: now
        ))
    }

    func testCancelledPipelineNeverOverwritesPhase() {
        // Cancelled by beginBackgroundTask expiration handler -> MUST NOT overwrite failed state
        XCTAssertFalse(MeetingRecordingGuards.canCommitPipelineTransition(
            isTaskCancelled: true,
            currentDiskState: .summarizing,
            expectedDiskStates: [.summarizing]
        ))
        // Disk state already moved to summarizingFailed by expiration handler -> MUST NOT overwrite
        XCTAssertFalse(MeetingRecordingGuards.canCommitPipelineTransition(
            isTaskCancelled: false,
            currentDiskState: .summarizingFailed,
            expectedDiskStates: [.summarizing]
        ))
        // Active uncancelled task matching expected disk state -> allowed
        XCTAssertTrue(MeetingRecordingGuards.canCommitPipelineTransition(
            isTaskCancelled: false,
            currentDiskState: .summarizing,
            expectedDiskStates: [.summarizing]
        ))
    }

    func testOfflineBroadcastLevelerBoostsFarFieldWithoutClippingCloseSpeechOrHiss() {
        let sampleRate = 16_000
        // 12 seconds total:
        // [0..4s] quiet room floor (~ -60 dBFS)
        // [4..8s] far-field 1 kHz speech-band tone (~ -50 dBFS, +10 dB above floor)
        // [8..12s] close 1 kHz speech-band tone (~ -26 dBFS, +34 dB above floor)
        let total = sampleRate * 12
        var samples = [Float](repeating: 0, count: total)
        let floorAmp: Float = powf(10.0, -60.0 / 20.0)
        let farAmp: Float = powf(10.0, -50.0 / 20.0) * sqrtf(2.0)
        let closeAmp: Float = powf(10.0, -26.0 / 20.0) * sqrtf(2.0)
        for i in 0..<total {
            // Deterministic pseudo-floor at 450 Hz + 1.7 kHz so HPF doesn't strip it
            let t = Float(i) / Float(sampleRate)
            var v = floorAmp * sinf(2.0 * .pi * 450.0 * t)
            if i >= sampleRate * 4 && i < sampleRate * 8 {
                v += farAmp * sinf(2.0 * .pi * 1_000.0 * t)
            } else if i >= sampleRate * 8 {
                v += closeAmp * sinf(2.0 * .pi * 1_000.0 * t)
            }
            samples[i] = v
        }

        let leveled = MeetingFarFieldAudioBoost.levelFloat16kSamples(samples)
        XCTAssertEqual(leveled.count, samples.count)

        func rmsDB(_ slice: ArraySlice<Float>) -> Float {
            var sq: Float = 0
            for v in slice { sq += v * v }
            return 20.0 * log10f(max(1e-7, sqrtf(sq / Float(slice.count))))
        }

        // Measure interior of each region away from the 1.5s smoothing transition
        let quietDB = rmsDB(leveled[(sampleRate * 1)..<(sampleRate * 2)])
        let farDB = rmsDB(leveled[(sampleRate * 5)..<(sampleRate * 7)])
        let closeDB = rmsDB(leveled[(sampleRate * 10)..<(sampleRate * 11)])
        let maxPeak = leveled.map { abs($0) }.max() ?? 0

        // Quiet floor stays controlled (<= -28 dBFS) instead of exploding into white noise
        XCTAssertLessThanOrEqual(quietDB, -28.0)
        // Far-field speech is lifted from -50 dBFS into the healthy -26..-15 dBFS ASR band
        XCTAssertGreaterThan(farDB, -26.0)
        XCTAssertLessThan(farDB, -14.0)
        // Close speech is leveled near -20 dBFS without hard clipping
        XCTAssertGreaterThan(closeDB, -24.0)
        XCTAssertLessThan(closeDB, -15.0)
        XCTAssertLessThanOrEqual(maxPeak, 0.995)
    }

    func testBoostOggOpusForASRTiersWavAndReencodedOgg() throws {
        // Build a valid short Ogg Opus stream (40 silence frames = 2.4s -> ~76.8 KB PCM16)
        let dir = tempRoot.appendingPathComponent("tier-test", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let opusURL = dir.appendingPathComponent("audio.opus")
        let writer = try IncrementalOggOpusWriter(url: opusURL)
        for _ in 0..<40 {
            try writer.append(packet: MeetingOpusPacket.silence60ms)
        }
        try writer.finish()
        let oggData = try Data(contentsOf: opusURL)

        // Tier 1: under maxWavBytes -> lossless WAV
        let wavTier = MeetingFarFieldAudioBoost.boostOggOpusForASR(oggData, maxWavBytes: 1_024 * 1024)
        XCTAssertEqual(wavTier?.format, "wav")
        XCTAssertEqual(wavTier?.data.prefix(4), Data("RIFF".utf8))

        // Tier 2: over maxWavBytes (simulating >25 min meeting) -> re-encoded 32 kbps Ogg Opus
        let oggTier = MeetingFarFieldAudioBoost.boostOggOpusForASR(oggData, maxWavBytes: 1_024)
        XCTAssertEqual(oggTier?.format, "ogg")
        XCTAssertEqual(oggTier?.data.prefix(4), Data("OggS".utf8))
        if let reencoded = oggTier?.data {
            let parsed = try MeetingOggOpusDemuxer.parse(reencoded)
            XCTAssertGreaterThan(parsed.packets.count, 50)
        }
    }

    func testOmiBLEAudioPacketReassemblyWrapAroundAndDropRecovery() {
        var reassembler = OmiBLEAudioPacketReassembler()

        func makeChunk(packetID: UInt16, index: UInt8, bytes: [UInt8]) -> Data {
            var d = Data([UInt8(packetID & 0xFF), UInt8(packetID >> 8), index])
            d.append(contentsOf: bytes)
            return d
        }

        // Packet 65535 split across 2 BLE notifications
        XCTAssertNil(reassembler.ingest(makeChunk(packetID: 65535, index: 0, bytes: [0x58, 0x01, 0x02])))
        XCTAssertNil(reassembler.ingest(makeChunk(packetID: 65535, index: 1, bytes: [0x03, 0x04])))

        // Wrap-around to packet 0 completes packet 65535
        let f0 = reassembler.ingest(makeChunk(packetID: 0, index: 0, bytes: [0x58, 0xAA]))
        XCTAssertEqual(f0, Data([0x58, 0x01, 0x02, 0x03, 0x04]))
        // Simulate missing fragment 1 on packet 0 (index jumps 0 -> 2)
        XCTAssertNil(reassembler.ingest(makeChunk(packetID: 0, index: 2, bytes: [0xBB])))

        // Packet 1 arrives cleanly: corrupted packet 0 is dropped, not emitted!
        XCTAssertNil(reassembler.ingest(makeChunk(packetID: 1, index: 0, bytes: [0x58, 0xCC, 0xDD])))
        XCTAssertEqual(reassembler.droppedFrames, 1)

        // Flush emits intact trailing packet 1
        let f1 = reassembler.flush()
        XCTAssertEqual(f1, Data([0x58, 0xCC, 0xDD]))
        XCTAssertEqual(reassembler.completedFrames, 2)
    }

    func testOpenDeviceLANContentTypeAndIncrementalOggDemuxer() throws {
        XCTAssertEqual(
            OpenDeviceLANAudioFormat.parse(contentType: "audio/ogg; codecs=opus"),
            .oggOpus
        )
        XCTAssertEqual(
            OpenDeviceLANAudioFormat.parse(contentType: "audio/L16; rate=16000; channels=1"),
            .l16BigEndian(sampleRate: 16_000, channels: 1)
        )
        XCTAssertEqual(
            OpenDeviceLANAudioFormat.parse(contentType: "audio/pcm; rate=8000; channels=1; endian=little"),
            .pcm16LittleEndian(sampleRate: 8_000, channels: 1)
        )
        XCTAssertNil(OpenDeviceLANAudioFormat.parse(contentType: "application/json"))

        // Stream URL derivation from enrolled MCP URL
        let mcpURL = URL(string: "https://pdsh-a1b2c3.local:8443/mcp")!
        XCTAssertEqual(
            OpenDeviceLANAudioStreamClient.audioStreamURL(fromMCPURL: mcpURL)?.absoluteString,
            "https://pdsh-a1b2c3.local:8443/audio/stream?codec=opus"
        )
        XCTAssertNil(OpenDeviceLANAudioStreamClient.audioStreamURL(fromMCPURL: URL(string: "http://example.com/mcp")!))

        // Build a valid Ogg Opus stream and feed it 7 bytes at a time into IncrementalOggOpusDemuxer
        let dir = tempRoot.appendingPathComponent("lan-demux", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let opusURL = dir.appendingPathComponent("audio.opus")
        let writer = try IncrementalOggOpusWriter(url: opusURL)
        for i in 0..<25 {
            try writer.append(packet: makeOpusPacket(byte: UInt8(i + 1), payloadLength: 40))
        }
        try writer.finish()
        let fullOgg = try Data(contentsOf: opusURL)

        var demuxer = IncrementalOggOpusDemuxer()
        var recovered: [Data] = []
        var offset = 0
        while offset < fullOgg.count {
            let end = min(fullOgg.count, offset + 7)
            recovered.append(contentsOf: demuxer.ingest(fullOgg[offset..<end]))
            offset = end
        }
        XCTAssertEqual(recovered.count, 25)
        XCTAssertEqual(demuxer.emittedAudioPackets, 25)
    }

    func testRealtimeOpusEncoderAndPCMConvertersRoundTrip() throws {
        // RFC 2586 Big-Endian L16 -> 16 kHz Float32
        var l16BE = Data()
        for sample: Int16 in [0, 16_384, -16_384, 32_767] {
            var be = sample.bigEndian
            Swift.withUnsafeBytes(of: &be) { l16BE.append(contentsOf: $0) }
        }
        let floats = MeetingPCMConverter.pcm16ToFloat16k(l16BE, sampleRate: 16_000, channels: 1, bigEndian: true)
        XCTAssertEqual(floats.count, 4)
        XCTAssertEqual(floats[1], 0.5, accuracy: 0.001)
        XCTAssertEqual(floats[2], -0.5, accuracy: 0.001)

        // G.711 u-law 8 kHz -> 16 kHz upsampling
        let ulaw = Data(repeating: 0xFF, count: 160) // silence in G.711 u-law (20 ms @ 8 kHz)
        let ulaw16k = MeetingPCMConverter.muLawToFloat16k(ulaw, sampleRate: 8_000)
        XCTAssertEqual(ulaw16k.count, 320)
        XCTAssertEqual(ulaw16k[0], 0.0, accuracy: 0.01)

        // Real-time 16 kHz Float32 -> 20 ms Opus packets -> Ogg Opus -> offline leveler WAV
        let encoder = try XCTUnwrap(MeetingRealtimeOpusEncoder(bitRate: 32_000))
        let tone = (0..<3_200).map { i -> Float in
            0.25 * sinf(2.0 * .pi * 1_000.0 * Float(i) / 16_000.0)
        }
        let opusPackets = encoder.encode(samples: tone)
        XCTAssertGreaterThanOrEqual(opusPackets.count, 8)

        let dir = tempRoot.appendingPathComponent("rt-opus", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let opusURL = dir.appendingPathComponent("audio.opus")
        let writer = try IncrementalOggOpusWriter(
            url: opusURL,
            options: MeetingOggOpusOptions(inputSampleRate: 16_000, channels: 1, frameMilliseconds: 20, outputGainQ78: 0)
        )
        for pkt in opusPackets {
            try writer.append(packet: pkt)
        }
        try writer.finish()
        let oggData = try Data(contentsOf: opusURL)
        let boosted = MeetingFarFieldAudioBoost.boostOggOpusForASR(oggData)
        XCTAssertEqual(boosted?.format, "wav")
        XCTAssertEqual(boosted?.data.prefix(4), Data("RIFF".utf8))
    }

    func testLinkifyTimestampsUnwrapsBackticksRangesAndPreservesRealCode() {
        // Real LLM output from 20261208-012323_rec4588/summary.md (backtick-wrapped timestamps)
        let backticked = "并要求先确认价格。 `[01:14]` `[01:17]`"
        XCTAssertEqual(
            MeetingSummaryComposer.linkifyTimestamps(in: backticked),
            "并要求先确认价格。 [01:14](meeting-seek://74000) [01:17](meeting-seek://77000)"
        )

        // Backtick-wrapped range from 20261207-231902_rec4585/summary.md
        let ranged = "说明如下。 `[06:04]–[07:40]`、`[08:00]`"
        XCTAssertEqual(
            MeetingSummaryComposer.linkifyTimestamps(in: ranged),
            "说明如下。 [06:04](meeting-seek://364000)–[07:40](meeting-seek://460000)、[08:00](meeting-seek://480000)"
        )

        // Single-bracket range (with or without backticks)
        let singleBracketRange = "见 `[01:14–01:17]` 和 [02:00-02:30]"
        XCTAssertEqual(
            MeetingSummaryComposer.linkifyTimestamps(in: singleBracketRange),
            "见 [01:14](meeting-seek://74000)–[01:17](meeting-seek://77000) 和 [02:00](meeting-seek://120000)-[02:30](meeting-seek://150000)"
        )

        // Real inline code and fenced code blocks must remain untouched
        let codeMixed = "调用 `foo[01:14]` 后见 `[01:14]`\n```\n[02:00]\n```"
        XCTAssertEqual(
            MeetingSummaryComposer.linkifyTimestamps(in: codeMixed),
            "调用 `foo[01:14]` 后见 [01:14](meeting-seek://74000)\n```\n[02:00]\n```"
        )
    }
}
