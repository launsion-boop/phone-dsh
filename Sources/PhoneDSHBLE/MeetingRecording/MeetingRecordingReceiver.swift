// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Reliable meeting recording receiver state machine.
//
// Enforces spec §6.1:
// - Deduplication by (rec_id, seq) and ordered incremental write to `audio.opus`
// - Strict durability: flush + fsync BEFORE emitting `rec_ack <rec_id> <durableSeq>`
//   every 20 frames or on pause/end
// - Gap detection: waiting 300 ms for `seq > expectedSeq` triggers `rec_pull`
// - Unrecoverable gap (`ev rec_pull_done` with `expectedSeq < oldest`): fills
//   `[expectedSeq, oldest)` with 60 ms Opus silence (`0x18`), increments
//   `dropped_frames`, and advances `durableSeq`
// - Reconnect recovery: heartbeat `rec_buf > 0` triggers `rec_info` + `rec_pull`
// - End closure: `ev rec_end` / `LAST` pulls remaining gaps before final `rec_ack`
//   and EOS page finalization.

import Foundation

public enum MeetingReceiverAction: Equatable, Sendable {
    case sendRecAck(recID: UInt32, ackSeq: UInt32)
    case sendRecPull(recID: UInt32, fromSeq: UInt32, count: UInt32)
    case sendRecInfo
    case sessionFinalized(MeetingSessionMetadata)
}

public enum MeetingLivePhase: Equatable, Sendable {
    case idle
    case recording
    case paused(reason: TonoLinkMeetingPauseReason)
    case finalizing
    case completed
}

/// Deterministic reliable receiver state machine for a single meeting recording session.
/// Not bound to `@MainActor`; callers drive it from an actor or serial queue.
public final class MeetingRecordingReceiver {
    public static let ackBatchFrames = 20
    public static let gapWaitInterval: TimeInterval = 0.300
    public static let maxPullBatch: UInt32 = 64
    public static let maxReorderWindow: Int = 512

    public let recID: UInt32
    public let directory: MeetingDirectory
    public let storage: MeetingRecordingStorage
    public let writer: IncrementalOggOpusWriter

    public private(set) var phase: MeetingLivePhase = .recording
    public private(set) var metadata: MeetingSessionMetadata
    /// Next contiguous sequence number expected to be written to `audio.opus`.
    public private(set) var expectedSeq: UInt32 = 0
    /// Highest contiguous sequence number flushed & `fsync`ed on disk (nil before seq 0).
    public private(set) var durableSeq: UInt32? = nil
    /// Highest sequence number for which a `rec_ack` action has been emitted.
    public private(set) var lastAckedSeq: UInt32? = nil
    public private(set) var framesWrittenSinceAck: Int = 0
    public private(set) var lastSpeechDetected: Bool = false
    public private(set) var lastBufferedFrames: UInt32 = 0

    private var reorderBuffer: [UInt32: TonoLinkMeetingFrame] = [:]
    private var gapDetectedAt: Date?
    private var lastPullRequestedAt: Date?
    private var lastRecInfoRequestedAt: Date?
    private var endTargetFrames: UInt32?
    private var endDurationMs: UInt64?
    private var baseFrameTsMs: UInt32?
    private var recordedMarkSeqs: Set<UInt32> = []
    private let nowProvider: () -> Date

    public init(recID: UInt32,
                deviceID: String,
                storage: MeetingRecordingStorage,
                directory: MeetingDirectory? = nil,
                startedAt: Date? = nil,
                oggOptions: MeetingOggOpusOptions = MeetingOggOpusOptions(),
                syncHandler: ((Int32) throws -> Void)? = nil,
                nowProvider: @escaping () -> Date = Date.init) throws {
        self.recID = recID
        self.storage = storage
        self.nowProvider = nowProvider
        let start = startedAt ?? nowProvider()
        let dir = try directory ?? storage.createMeetingDirectory(recID: recID, startedAt: start)
        self.directory = dir
        self.writer = try IncrementalOggOpusWriter(url: dir.audioURL, options: oggOptions, syncHandler: syncHandler)
        self.metadata = MeetingSessionMetadata(
            recID: recID,
            deviceID: deviceID,
            title: MeetingRecordingStorage.defaultTitle(startedAt: start),
            startedAt: MeetingRecordingStorage.iso8601String(from: start),
            state: .recording
        )
        try storage.saveSession(metadata, in: dir)
    }

    public var bufferedOutOfOrderCount: Int { reorderBuffer.count }

    /// Processes a CRC-validated binary meeting audio frame.
    @discardableResult
    public func handleFrame(_ frame: TonoLinkMeetingFrame) throws -> [MeetingReceiverAction] {
        guard phase != .completed, frame.recID == recID else { return [] }
        lastSpeechDetected = frame.flags.contains(.speech)

        if frame.flags.contains(.mark) {
            recordMark(seq: frame.seq, tsMs: frame.tsMs)
        }

        // Empty LAST frame marks the end boundary at `frame.seq` (valid frames 0..<frame.seq).
        if frame.flags.contains(.last) && frame.opusPayload.isEmpty {
            let target = frame.seq
            if endTargetFrames == nil || target > endTargetFrames! {
                endTargetFrames = target
            }
            if endDurationMs == nil {
                endDurationMs = UInt64(frame.tsMs)
            }
            return try checkClosure(allowImmediatePull: true)
        }

        // Non-empty LAST frame carries the last audio packet at `frame.seq` (total = seq + 1).
        if frame.flags.contains(.last) {
            let target = frame.seq &+ 1
            if endTargetFrames == nil || target > endTargetFrames! {
                endTargetFrames = target
            }
        }

        // Mid-recording reattach guard: when a fresh receiver attaches to an already-running
        // hardware recording whose sequence has moved far ahead of 0 (e.g. after app restart),
        // snap expectedSeq to the first live frame instead of backfilling thousands of evicted
        // PSRAM frames with silence synchronously on the main thread.
        if metadata.totalFrames == 0 && expectedSeq == 0 && frame.seq > UInt32(Self.maxReorderWindow) {
            expectedSeq = frame.seq
        }

        // Dedup: drop frames already written or already buffered.
        if frame.seq < expectedSeq || reorderBuffer[frame.seq] != nil {
            return []
        }

        var actions: [MeetingReceiverAction] = []
        if frame.seq == expectedSeq {
            try writeFrame(frame)
            try drainReorderBuffer()
            if framesWrittenSinceAck >= Self.ackBatchFrames {
                if let ack = try flushAndEmitAck() {
                    actions.append(ack)
                }
            }
        } else {
            if reorderBuffer.count < Self.maxReorderWindow {
                reorderBuffer[frame.seq] = frame
            }
            if gapDetectedAt == nil {
                gapDetectedAt = nowProvider()
            }
        }

        if endTargetFrames != nil {
            actions.append(contentsOf: try checkClosure(allowImmediatePull: true))
        }
        return actions
    }

    /// Periodic tick (e.g., every 100 ms) that fires 300 ms gap detection.
    @discardableResult
    public func pollTimers() throws -> [MeetingReceiverAction] {
        guard phase != .completed else { return [] }
        let now = nowProvider()

        if let nextBuffered = reorderBuffer.keys.min(), nextBuffered > expectedSeq {
            if gapDetectedAt == nil { gapDetectedAt = now }
            guard let since = gapDetectedAt, now.timeIntervalSince(since) >= Self.gapWaitInterval else {
                return []
            }
            if let lastPull = lastPullRequestedAt, now.timeIntervalSince(lastPull) < Self.gapWaitInterval {
                return []
            }
            let gap = nextBuffered - expectedSeq
            let count = min(Self.maxPullBatch, gap)
            lastPullRequestedAt = now
            return [.sendRecPull(recID: recID, fromSeq: expectedSeq, count: count)]
        }

        if let target = endTargetFrames, expectedSeq < target {
            if let lastPull = lastPullRequestedAt, now.timeIntervalSince(lastPull) < Self.gapWaitInterval {
                return []
            }
            let count = min(Self.maxPullBatch, target - expectedSeq)
            lastPullRequestedAt = now
            return [.sendRecPull(recID: recID, fromSeq: expectedSeq, count: count)]
        }

        return []
    }

    /// Processes a parsed `ev rec_*` event from the BLE `status` characteristic.
    @discardableResult
    public func handleEvent(_ event: TonoLinkMeetingEvent) throws -> [MeetingReceiverAction] {
        guard phase != .completed else { return [] }

        switch event {
        case .recStart(let id, let rate, let channels, let frameMs, let codec):
            guard id == recID else { return [] }
            phase = .recording
            metadata.state = .recording
            metadata.codec = MeetingCodecInfo(name: codec, sampleRate: Int(rate), channels: Int(channels), frameMs: Int(frameMs))
            try storage.saveSession(metadata, in: directory)
            return []

        case .recPause(let id, _, let durationMs, let reason):
            guard id == recID else { return [] }
            phase = .paused(reason: reason)
            metadata.state = .paused
            metadata.durationMs = max(metadata.durationMs, durationMs)
            var actions: [MeetingReceiverAction] = []
            if let ack = try flushAndEmitAck() {
                actions.append(ack)
            }
            try storage.saveSession(metadata, in: directory)
            return actions

        case .recResume(let id, _, let durationMs):
            guard id == recID else { return [] }
            phase = .recording
            metadata.state = .recording
            metadata.durationMs = max(metadata.durationMs, durationMs)
            try storage.saveSession(metadata, in: directory)
            return []

        case .recMark(let id, let seq, let tsMs):
            guard id == recID else { return [] }
            recordMark(seq: seq, tsMs: tsMs)
            try storage.saveSession(metadata, in: directory)
            return []

        case .recEnd(let id, let frames, let durationMs, _):
            guard id == recID else { return [] }
            endTargetFrames = frames
            endDurationMs = durationMs
            metadata.durationMs = max(metadata.durationMs, durationMs)
            return try checkClosure(allowImmediatePull: true)

        case .recPullDone(let id, _, let sent, let oldest, let newest):
            guard id == recID else { return [] }
            lastPullRequestedAt = nil
            var actions: [MeetingReceiverAction] = []

            // Spec §6.1(3): if expectedSeq < oldest, older frames were evicted from Link's PSRAM ring.
            // Fill [expectedSeq, fillUntil) with 60 ms Opus silence (0x18) to preserve timeline.
            if let oldest, expectedSeq < oldest {
                let fillUntil = endTargetFrames.map { min($0, oldest) } ?? oldest
                if fillUntil > expectedSeq {
                    try fillUnrecoverableGap(upTo: fillUntil)
                    try drainReorderBuffer()
                    if let ack = try flushAndEmitAck() {
                        actions.append(ack)
                    }
                }
            } else if oldest == nil, sent == 0, let target = endTargetFrames, expectedSeq < target {
                // Device buffer is empty during final closure; fill remaining unrecoverable frames.
                try fillUnrecoverableGap(upTo: target)
                try drainReorderBuffer()
                if let ack = try flushAndEmitAck() {
                    actions.append(ack)
                }
            }

            if endTargetFrames != nil {
                actions.append(contentsOf: try checkClosure(allowImmediatePull: true))
            } else if let newest, expectedSeq <= newest, let nextBuffered = reorderBuffer.keys.min(), nextBuffered > expectedSeq {
                let gap = nextBuffered - expectedSeq
                actions.append(.sendRecPull(recID: recID, fromSeq: expectedSeq, count: min(Self.maxPullBatch, gap)))
                lastPullRequestedAt = nowProvider()
            } else if let newest, expectedSeq <= newest, sent > 0 {
                let gap = newest - expectedSeq + 1
                actions.append(.sendRecPull(recID: recID, fromSeq: expectedSeq, count: min(Self.maxPullBatch, gap)))
                lastPullRequestedAt = nowProvider()
            }
            return actions

        case .recInfo(let id, let state, let oldest, let newest, _, let durationMs):
            guard id == recID else { return [] }
            lastRecInfoRequestedAt = nil
            metadata.durationMs = max(metadata.durationMs, durationMs)
            switch state {
            case .recording:
                if case .paused = phase { phase = .recording; metadata.state = .recording }
            case .paused:
                if phase == .recording { phase = .paused(reason: .user); metadata.state = .paused }
            case .idle:
                break
            }

            var actions: [MeetingReceiverAction] = []
            if metadata.totalFrames == 0, expectedSeq == 0,
               let oldest, oldest > UInt32(Self.maxReorderWindow) {
                // Reattaching mid-recording after restart: snap to live edge instead of backfilling minutes of silence.
                expectedSeq = newest ?? oldest
            }
            if let oldest, expectedSeq < oldest {
                let fillUntil = endTargetFrames.map { min($0, oldest) } ?? oldest
                if fillUntil > expectedSeq {
                    try fillUnrecoverableGap(upTo: fillUntil)
                    try drainReorderBuffer()
                    if let ack = try flushAndEmitAck() {
                        actions.append(ack)
                    }
                }
            }
            if let newest, expectedSeq <= newest {
                let count = min(Self.maxPullBatch, newest - expectedSeq + 1)
                lastPullRequestedAt = nowProvider()
                actions.append(.sendRecPull(recID: recID, fromSeq: expectedSeq, count: count))
            } else if endTargetFrames != nil {
                actions.append(contentsOf: try checkClosure(allowImmediatePull: true))
            }
            return actions
        }
    }

    /// Processes a 1 Hz `st ...` heartbeat. If `rec_buf > 0` after reconnect or idle stall,
    /// issues `rec_info` so buffered PSRAM frames are recovered via `rec_pull`.
    @discardableResult
    public func handleHeartbeat(_ heartbeat: TonoLinkMeetingHeartbeat,
                                afterReconnect: Bool = false) -> [MeetingReceiverAction] {
        guard phase != .completed else { return [] }
        lastBufferedFrames = heartbeat.bufferedFrames
        guard heartbeat.bufferedFrames > 0 else { return [] }
        guard heartbeat.recID == 0 || heartbeat.recID == recID else { return [] }

        let now = nowProvider()
        if !afterReconnect,
           let last = lastRecInfoRequestedAt,
           now.timeIntervalSince(last) < 2.0 {
            return []
        }
        // Only trigger rec_info on reconnect or when we have a gap/finalizing or > ackBatchFrames buffered.
        let needsRecovery = afterReconnect
            || !reorderBuffer.isEmpty
            || endTargetFrames != nil
            || heartbeat.bufferedFrames >= UInt32(Self.ackBatchFrames)
        guard needsRecovery else { return [] }

        lastRecInfoRequestedAt = now
        return [.sendRecInfo]
    }

    /// Forces local finalization (for example if the user aborts or link is permanently lost).
    @discardableResult
    public func forceFinalize() throws -> [MeetingReceiverAction] {
        guard phase != .completed else { return [] }
        try finalizeSession(finalAckSeq: expectedSeq > 0 ? expectedSeq - 1 : nil)
        var actions: [MeetingReceiverAction] = []
        if let ackSeq = durableSeq, lastAckedSeq != ackSeq {
            lastAckedSeq = ackSeq
            actions.append(.sendRecAck(recID: recID, ackSeq: ackSeq))
        }
        actions.append(.sessionFinalized(metadata))
        return actions
    }

    // MARK: - Internal helpers

    private func writeFrame(_ frame: TonoLinkMeetingFrame) throws {
        try writer.append(packet: frame.opusPayload)
        expectedSeq &+= 1
        framesWrittenSinceAck += 1
        metadata.totalFrames += 1
        if baseFrameTsMs == nil {
            baseFrameTsMs = frame.seq == 0 ? 0 : frame.tsMs
        }
        let base = baseFrameTsMs ?? 0
        let frameEndMs: UInt64 = frame.tsMs >= base
            ? UInt64(frame.tsMs - base) + UInt64(metadata.codec.frameMs)
            : UInt64(metadata.totalFrames) * UInt64(metadata.codec.frameMs)
        if frameEndMs > metadata.durationMs {
            metadata.durationMs = frameEndMs
        }
    }

    private func drainReorderBuffer() throws {
        while let next = reorderBuffer.removeValue(forKey: expectedSeq) {
            try writeFrame(next)
        }
        if reorderBuffer.isEmpty {
            gapDetectedAt = nil
        }
    }

    private func fillUnrecoverableGap(upTo target: UInt32) throws {
        while expectedSeq < target {
            if let buffered = reorderBuffer.removeValue(forKey: expectedSeq) {
                try writeFrame(buffered)
            } else {
                try writer.append(packet: MeetingOpusPacket.silence(milliseconds: metadata.codec.frameMs))
                expectedSeq &+= 1
                framesWrittenSinceAck += 1
                metadata.totalFrames += 1
                metadata.droppedFrames += 1
                let estDuration = UInt64(metadata.totalFrames) * UInt64(metadata.codec.frameMs)
                if estDuration > metadata.durationMs {
                    metadata.durationMs = estDuration
                }
            }
        }
        if reorderBuffer.isEmpty {
            gapDetectedAt = nil
        }
    }

    /// STRICT DURABILITY RULE: flushes and `fsync`s `audio.opus` BEFORE emitting `rec_ack`.
    private func flushAndEmitAck() throws -> MeetingReceiverAction? {
        guard expectedSeq > 0 else { return nil }
        let candidate = expectedSeq - 1
        try writer.flushAndSync()
        try? storage.saveSession(metadata, in: directory)
        durableSeq = candidate
        framesWrittenSinceAck = 0
        guard lastAckedSeq == nil || candidate > lastAckedSeq! else { return nil }
        lastAckedSeq = candidate
        return .sendRecAck(recID: recID, ackSeq: candidate)
    }

    /// Forces local finalization of an in-progress recording when the hardware disconnects
    /// permanently or `rec_stop` cannot reach the board. Flushes and closes `audio.opus`
    /// with a valid Ogg EOS page, persists `session.json`, and emits `.sessionFinalized`.
    /// Passing `endedAt` (e.g. `linkLostAt` or `lastAudioFrameAt`) preserves accurate
    /// session end timestamp even when reconciliation fires after background suspension.
    @discardableResult
    public func finalizeLocally(endedAt: Date? = nil) throws -> [MeetingReceiverAction] {
        guard phase != .completed else { return [] }
        let ackSeq: UInt32? = expectedSeq > 0 ? expectedSeq - 1 : nil
        try finalizeSession(finalAckSeq: ackSeq, endedAt: endedAt)
        return [.sessionFinalized(metadata)]
    }

    private func checkClosure(allowImmediatePull: Bool) throws -> [MeetingReceiverAction] {
        guard let target = endTargetFrames else { return [] }
        if expectedSeq >= target {
            let finalAck: UInt32? = target > 0 ? target - 1 : nil
            try finalizeSession(finalAckSeq: finalAck)
            var actions: [MeetingReceiverAction] = []
            if let finalAck, lastAckedSeq == nil || finalAck > lastAckedSeq! {
                lastAckedSeq = finalAck
                actions.append(.sendRecAck(recID: recID, ackSeq: finalAck))
            }
            actions.append(.sessionFinalized(metadata))
            return actions
        }

        phase = .finalizing
        metadata.state = .finalizing
        if allowImmediatePull {
            let gap = target - expectedSeq
            let count = min(Self.maxPullBatch, gap)
            lastPullRequestedAt = nowProvider()
            return [.sendRecPull(recID: recID, fromSeq: expectedSeq, count: count)]
        }
        return []
    }

    private func finalizeSession(finalAckSeq: UInt32?, endedAt: Date? = nil) throws {
        try writer.finish()
        if let finalAckSeq {
            durableSeq = max(durableSeq ?? 0, finalAckSeq)
        }
        framesWrittenSinceAck = 0
        phase = .completed
        metadata.state = .recorded
        metadata.endedAt = MeetingRecordingStorage.iso8601String(from: endedAt ?? nowProvider())
        if let endDurationMs, endDurationMs > metadata.durationMs {
            metadata.durationMs = endDurationMs
        }
        try storage.saveSession(metadata, in: directory)
    }

    private func recordMark(seq: UInt32, tsMs: UInt32) {
        guard !recordedMarkSeqs.contains(seq) else { return }
        recordedMarkSeqs.insert(seq)
        let mark = MeetingMark(
            seq: seq,
            tsMs: tsMs,
            wallTime: MeetingRecordingStorage.iso8601String(from: nowProvider()),
            note: ""
        )
        metadata.marks.append(mark)
        metadata.marks.sort { $0.seq < $1.seq }
    }
}
