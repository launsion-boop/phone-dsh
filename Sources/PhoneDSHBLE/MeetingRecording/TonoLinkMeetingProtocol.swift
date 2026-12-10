// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Link <-> dshbot meeting recording wire protocol (v1).
//
// Control commands (`cmd` 2D0EA61C-...):
//   `<seq> rec_start [rec_id]`
//   `<seq> rec_pause <rec_id>`
//   `<seq> rec_resume <rec_id>`
//   `<seq> rec_mark <rec_id>`
//   `<seq> rec_stop <rec_id>`
//   `<seq> rec_ack <rec_id> <ack_seq>`
//   `<seq> rec_pull <rec_id> <from_seq> <count>`
//   `<seq> rec_info`
//
// Status notifications (`status` 4DF6DE7E-...):
//   `ev rec_start`, `ev rec_pause`, `ev rec_resume`, `ev rec_mark`,
//   `ev rec_end`, `ev rec_pull_done`, `ev rec_info`, and `st ... rec= rec_id= rec_buf=`
//
// Binary audio frames (`audio` 7A1C9E52-... and USB NCM TCP kind=5):
//   magic 0xA5 0x52 | flags u8 | rec_id u32le | seq u32le | ts_ms u32le | crc16 u16le | opus_payload

import Foundation

// MARK: - CRC-16/CCITT-FALSE

/// CRC-16/CCITT-FALSE: polynomial 0x1021, init 0xFFFF, no reflection, no final XOR.
/// Standard test vector: `checksum(Data("123456789".utf8)) == 0x29B1`.
public enum TonoLinkCRC16 {
    private static let table: [UInt16] = (0..<256).map { index -> UInt16 in
        var crc = UInt16(index) << 8
        for _ in 0..<8 {
            crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1)
        }
        return crc
    }

    public static func checksum(_ data: Data) -> UInt16 {
        checksum(data, initial: 0xFFFF)
    }

    public static func checksum<C: Collection>(_ bytes: C, initial: UInt16 = 0xFFFF) -> UInt16 where C.Element == UInt8 {
        var crc = initial
        for byte in bytes {
            let idx = Int(((crc >> 8) ^ UInt16(byte)) & 0xFF)
            crc = (crc << 8) ^ table[idx]
        }
        return crc
    }
}

// MARK: - Meeting Recording Commands

public enum TonoLinkMeetingCommand {
    public static let maxPullCount: UInt32 = 64

    /// `<seq> rec_start [rec_id]`. Omitting `recID` lets Link allocate a non-zero ID.
    public static func recStart(seq: UInt16, recID: UInt32? = nil) throws -> Data {
        if let recID {
            return try TonoLinkBLECommand.line("\(seq) rec_start \(recID)")
        }
        return try TonoLinkBLECommand.line("\(seq) rec_start")
    }

    /// `<seq> rec_pause <rec_id>` (`0` targets the active session).
    public static func recPause(seq: UInt16, recID: UInt32 = 0) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_pause \(recID)")
    }

    /// `<seq> rec_resume <rec_id>` (`0` targets the active session).
    public static func recResume(seq: UInt16, recID: UInt32 = 0) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_resume \(recID)")
    }

    /// `<seq> rec_mark <rec_id>` (`0` targets the active session).
    public static func recMark(seq: UInt16, recID: UInt32 = 0) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_mark \(recID)")
    }

    /// `<seq> rec_stop <rec_id>` (`0` targets the active session).
    public static func recStop(seq: UInt16, recID: UInt32 = 0) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_stop \(recID)")
    }

    /// `<seq> rec_ack <rec_id> <ack_seq>`.
    public static func recAck(seq: UInt16, recID: UInt32, ackSeq: UInt32) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_ack \(recID) \(ackSeq)")
    }

    /// `<seq> rec_pull <rec_id> <from_seq> <count>` (`count` in `1...64`).
    public static func recPull(seq: UInt16, recID: UInt32, fromSeq: UInt32, count: UInt32) throws -> Data {
        guard count >= 1, count <= maxPullCount else {
            throw TonoLinkUSBOTAError("rec_pull count must be in 1...\(maxPullCount)")
        }
        return try TonoLinkBLECommand.line("\(seq) rec_pull \(recID) \(fromSeq) \(count)")
    }

    /// `<seq> rec_info`.
    public static func recInfo(seq: UInt16) throws -> Data {
        try TonoLinkBLECommand.line("\(seq) rec_info")
    }
}

// MARK: - Meeting Recording Events & Heartbeat

public enum TonoLinkMeetingRecorderState: UInt8, Codable, Equatable, Sendable {
    case idle = 0
    case recording = 1
    case paused = 2
}

public enum TonoLinkMeetingPauseReason: String, Codable, Equatable, Sendable {
    case user
    case call
}

public enum TonoLinkMeetingEndReason: String, Codable, Equatable, Sendable {
    case stop
    case error
}

public enum TonoLinkMeetingEvent: Equatable, Sendable {
    case recStart(id: UInt32, rate: UInt32, channels: UInt8, frameMs: UInt32, codec: String)
    case recPause(id: UInt32, frames: UInt32, durationMs: UInt64, reason: TonoLinkMeetingPauseReason)
    case recResume(id: UInt32, frames: UInt32, durationMs: UInt64)
    case recMark(id: UInt32, seq: UInt32, tsMs: UInt32)
    case recEnd(id: UInt32, frames: UInt32, durationMs: UInt64, reason: TonoLinkMeetingEndReason)
    case recPullDone(id: UInt32, from: UInt32, sent: UInt32, oldest: UInt32?, newest: UInt32?)
    case recInfo(id: UInt32, state: TonoLinkMeetingRecorderState, oldest: UInt32?, newest: UInt32?, acked: UInt32?, durationMs: UInt64)

    /// Parses a `status` notification line beginning with `ev rec_*`.
    public static func parse(_ line: String) -> TonoLinkMeetingEvent? {
        let tokens = line.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: " ")
        guard tokens.count >= 2, tokens[0] == "ev" else { return nil }
        var members: [Substring: Substring] = [:]
        for token in tokens.dropFirst(2) {
            guard let equals = token.firstIndex(of: "=") else { return nil }
            let key = token[..<equals]
            if members[key] == nil {
                members[key] = token[token.index(after: equals)...]
            }
        }
        switch tokens[1] {
        case "rec_start":
            guard let id = decimalU32(members["id"]),
                  let rate = decimalU32(members["rate"]),
                  let ch = decimalU32(members["ch"]), ch <= UInt32(UInt8.max),
                  let frameMs = decimalU32(members["frame_ms"]),
                  let codec = members["codec"], !codec.isEmpty else { return nil }
            return .recStart(id: id, rate: rate, channels: UInt8(ch), frameMs: frameMs, codec: String(codec))

        case "rec_pause":
            guard let id = decimalU32(members["id"]),
                  let frames = decimalU32(members["frames"]),
                  let durationMs = decimalU64(members["duration_ms"]),
                  let rawReason = members["reason"],
                  let reason = TonoLinkMeetingPauseReason(rawValue: String(rawReason)) else { return nil }
            return .recPause(id: id, frames: frames, durationMs: durationMs, reason: reason)

        case "rec_resume":
            guard let id = decimalU32(members["id"]),
                  let frames = decimalU32(members["frames"]),
                  let durationMs = decimalU64(members["duration_ms"]) else { return nil }
            return .recResume(id: id, frames: frames, durationMs: durationMs)

        case "rec_mark":
            guard let id = decimalU32(members["id"]),
                  let seq = decimalU32(members["seq"]),
                  let tsMs = decimalU32(members["ts_ms"]) else { return nil }
            return .recMark(id: id, seq: seq, tsMs: tsMs)

        case "rec_end":
            guard let id = decimalU32(members["id"]),
                  let frames = decimalU32(members["frames"]),
                  let durationMs = decimalU64(members["duration_ms"]),
                  let rawReason = members["reason"],
                  let reason = TonoLinkMeetingEndReason(rawValue: String(rawReason)) else { return nil }
            return .recEnd(id: id, frames: frames, durationMs: durationMs, reason: reason)

        case "rec_pull_done":
            guard let id = decimalU32(members["id"]),
                  let from = decimalU32(members["from"]),
                  let sent = decimalU32(members["sent"]),
                  let oldestToken = members["oldest"],
                  let newestToken = members["newest"] else { return nil }
            let oldest: UInt32?
            if oldestToken == "-" { oldest = nil }
            else if let parsed = decimalU32(oldestToken) { oldest = parsed }
            else { return nil }
            let newest: UInt32?
            if newestToken == "-" { newest = nil }
            else if let parsed = decimalU32(newestToken) { newest = parsed }
            else { return nil }
            return .recPullDone(id: id, from: from, sent: sent, oldest: oldest, newest: newest)

        case "rec_info":
            guard let id = decimalU32(members["id"]),
                  let rawState = decimalU32(members["state"]),
                  rawState <= UInt32(UInt8.max),
                  let state = TonoLinkMeetingRecorderState(rawValue: UInt8(rawState)),
                  let oldestToken = members["oldest"],
                  let newestToken = members["newest"],
                  let ackedToken = members["acked"],
                  let durationMs = decimalU64(members["duration_ms"]) else { return nil }
            let oldest: UInt32?
            if oldestToken == "-" { oldest = nil }
            else if let parsed = decimalU32(oldestToken) { oldest = parsed }
            else { return nil }
            let newest: UInt32?
            if newestToken == "-" { newest = nil }
            else if let parsed = decimalU32(newestToken) { newest = parsed }
            else { return nil }
            let acked: UInt32?
            if ackedToken == "-" { acked = nil }
            else if let parsed = decimalU32(ackedToken) { acked = parsed }
            else { return nil }
            return .recInfo(id: id, state: state, oldest: oldest, newest: newest, acked: acked, durationMs: durationMs)

        default:
            return nil
        }
    }

    static func decimalU32(_ value: Substring?) -> UInt32? {
        guard let value, !value.isEmpty, value.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        return UInt32(value)
    }

    static func decimalU64(_ value: Substring?) -> UInt64? {
        guard let value, !value.isEmpty, value.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        return UInt64(value)
    }
}

/// Meeting-recording fields appended to the 1 Hz `st ...` heartbeat line.
public struct TonoLinkMeetingHeartbeat: Equatable, Sendable {
    public var state: TonoLinkMeetingRecorderState
    public var recID: UInt32
    public var bufferedFrames: UInt32

    public init(state: TonoLinkMeetingRecorderState, recID: UInt32, bufferedFrames: UInt32) {
        self.state = state
        self.recID = recID
        self.bufferedFrames = bufferedFrames
    }

    /// Parses `st ... rec=<0|1|2> rec_id=<u32> rec_buf=<u32>`, returning nil if the line
    /// is not a heartbeat or lacks meeting-recording fields (older firmware).
    public static func parse(_ line: String) -> TonoLinkMeetingHeartbeat? {
        let tokens = line.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: " ")
        guard tokens.count >= 2, tokens[0] == "st" else { return nil }
        var members: [Substring: Substring] = [:]
        for token in tokens.dropFirst() {
            guard let equals = token.firstIndex(of: "=") else { continue }
            let key = token[..<equals]
            if members[key] == nil {
                members[key] = token[token.index(after: equals)...]
            }
        }
        guard let rawState = TonoLinkMeetingEvent.decimalU32(members["rec"]),
              rawState <= UInt32(UInt8.max),
              let state = TonoLinkMeetingRecorderState(rawValue: UInt8(rawState)),
              let recID = TonoLinkMeetingEvent.decimalU32(members["rec_id"]),
              let buffered = TonoLinkMeetingEvent.decimalU32(members["rec_buf"]) else {
            return nil
        }
        return TonoLinkMeetingHeartbeat(state: state, recID: recID, bufferedFrames: buffered)
    }
}

// MARK: - Binary Audio Frame & Demux

public struct TonoLinkMeetingFrameFlags: OptionSet, Equatable, Hashable, Sendable {
    public let rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }

    public static let first  = TonoLinkMeetingFrameFlags(rawValue: 0x01)
    public static let last   = TonoLinkMeetingFrameFlags(rawValue: 0x02)
    public static let replay = TonoLinkMeetingFrameFlags(rawValue: 0x04)
    public static let mark   = TonoLinkMeetingFrameFlags(rawValue: 0x08)
    public static let speech = TonoLinkMeetingFrameFlags(rawValue: 0x10)
}

/// One binary meeting recording frame carried by BLE `audio` (F0A3) or USB TCP `kind=5`.
public struct TonoLinkMeetingFrame: Equatable, Sendable {
    public static let magic0: UInt8 = 0xA5
    public static let magic1: UInt8 = 0x52
    public static let headerBytes = 17
    public static let maxPayloadBytes = 220

    public var flags: TonoLinkMeetingFrameFlags
    public var recID: UInt32
    public var seq: UInt32
    public var tsMs: UInt32
    public var crc16: UInt16
    public var opusPayload: Data

    public init(flags: TonoLinkMeetingFrameFlags,
                recID: UInt32,
                seq: UInt32,
                tsMs: UInt32,
                opusPayload: Data,
                crc16: UInt16? = nil) {
        self.flags = flags
        self.recID = recID
        self.seq = seq
        self.tsMs = tsMs
        self.opusPayload = opusPayload
        self.crc16 = crc16 ?? Self.computeCRC16(flags: flags, recID: recID, seq: seq, tsMs: tsMs, opusPayload: opusPayload)
    }

    public static func hasMagic(_ data: Data) -> Bool {
        guard data.count >= headerBytes else { return false }
        let start = data.startIndex
        return data[start] == magic0 && data[data.index(after: start)] == magic1
    }

    /// Computes CRC-16/CCITT-FALSE over `header[0..14]` (with REPLAY bit `0x04` cleared) + `opusPayload`.
    public static func computeCRC16(flags: TonoLinkMeetingFrameFlags,
                                    recID: UInt32,
                                    seq: UInt32,
                                    tsMs: UInt32,
                                    opusPayload: Data) -> UInt16 {
        var headerPrefix = [UInt8]()
        headerPrefix.reserveCapacity(15)
        headerPrefix.append(magic0)
        headerPrefix.append(magic1)
        headerPrefix.append(flags.rawValue & ~TonoLinkMeetingFrameFlags.replay.rawValue)
        appendLE32(recID, to: &headerPrefix)
        appendLE32(seq, to: &headerPrefix)
        appendLE32(tsMs, to: &headerPrefix)
        let afterHeader = TonoLinkCRC16.checksum(headerPrefix, initial: 0xFFFF)
        return TonoLinkCRC16.checksum(opusPayload, initial: afterHeader)
    }

    /// Encodes the frame into the 17-byte LE wire header followed by `opusPayload`.
    public func encode() -> Data {
        var out = Data()
        out.reserveCapacity(Self.headerBytes + opusPayload.count)
        out.append(Self.magic0)
        out.append(Self.magic1)
        out.append(flags.rawValue)
        var leRecID = recID.littleEndian
        var leSeq = seq.littleEndian
        var leTs = tsMs.littleEndian
        var leCRC = crc16.littleEndian
        Swift.withUnsafeBytes(of: &leRecID) { out.append(contentsOf: $0) }
        Swift.withUnsafeBytes(of: &leSeq) { out.append(contentsOf: $0) }
        Swift.withUnsafeBytes(of: &leTs) { out.append(contentsOf: $0) }
        Swift.withUnsafeBytes(of: &leCRC) { out.append(contentsOf: $0) }
        out.append(opusPayload)
        return out
    }

    /// Parses and CRC-validates a raw meeting frame. Returns nil if magic/length/recID/CRC is invalid.
    public static func parse(_ data: Data) -> TonoLinkMeetingFrame? {
        guard data.count >= headerBytes else { return nil }
        let payloadLength = data.count - headerBytes
        guard payloadLength <= maxPayloadBytes else { return nil }
        let bytes = [UInt8](data)
        guard bytes[0] == magic0, bytes[1] == magic1 else { return nil }

        let flags = TonoLinkMeetingFrameFlags(rawValue: bytes[2])
        let recID = readLE32(bytes, offset: 3)
        let seq = readLE32(bytes, offset: 7)
        let tsMs = readLE32(bytes, offset: 11)
        let storedCRC = UInt16(bytes[15]) | (UInt16(bytes[16]) << 8)
        guard recID != 0 else { return nil }

        let payload = Data(bytes[headerBytes...])
        let expectedCRC = computeCRC16(flags: flags, recID: recID, seq: seq, tsMs: tsMs, opusPayload: payload)
        guard storedCRC == expectedCRC else { return nil }

        return TonoLinkMeetingFrame(flags: flags, recID: recID, seq: seq, tsMs: tsMs, opusPayload: payload, crc16: storedCRC)
    }

    private static func appendLE32(_ value: UInt32, to bytes: inout [UInt8]) {
        bytes.append(UInt8(value & 0xFF))
        bytes.append(UInt8((value >> 8) & 0xFF))
        bytes.append(UInt8((value >> 16) & 0xFF))
        bytes.append(UInt8((value >> 24) & 0xFF))
    }

    private static func readLE32(_ bytes: [UInt8], offset: Int) -> UInt32 {
        UInt32(bytes[offset])
            | (UInt32(bytes[offset + 1]) << 8)
            | (UInt32(bytes[offset + 2]) << 16)
            | (UInt32(bytes[offset + 3]) << 24)
    }
}

/// Demultiplexes packets arriving on BLE `audio` (`7A1C9E52-...`) per spec §5.2:
/// 1. `len >= 17 && data[0] == 0xA5 && data[1] == 0x52` -> meeting recording frame
/// 2. `len >= 9  && data[0] == 0xCA && data[1] == 0x11` -> call audio/signaling frame
/// 3. otherwise -> short voice wake `listen` frame (4-byte header)
public enum TonoLinkAudioDemuxPacket: Equatable, Sendable {
    case meeting(TonoLinkMeetingFrame)
    case meetingInvalid(Data)
    case call(Data)
    case listen(Data)
}

public enum TonoLinkAudioDemux {
    public static let callMagic0: UInt8 = 0xCA
    public static let callMagic1: UInt8 = 0x11
    public static let callMinBytes = 9

    public static func classify(_ data: Data) -> TonoLinkAudioDemuxPacket {
        if TonoLinkMeetingFrame.hasMagic(data) {
            if let frame = TonoLinkMeetingFrame.parse(data) {
                return .meeting(frame)
            }
            return .meetingInvalid(data)
        }
        if data.count >= callMinBytes {
            let start = data.startIndex
            if data[start] == callMagic0 && data[data.index(after: start)] == callMagic1 {
                return .call(data)
            }
        }
        return .listen(data)
    }
}
