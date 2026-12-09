// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: RFC 7845 incremental Ogg Opus writer and demuxer.
//
// Encapsulates 16 kHz mono 60 ms raw Opus packets into standard `.opus` files
// incrementally on disk (one Ogg page per ~16–17 frames ≈ 1 s) so multi-hour
// meetings keep constant RAM usage and survive crashes once flushed/fsynced.

import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

public enum MeetingOggOpusError: Error, Equatable, Sendable {
    case invalidPacket(index: Int, reason: String)
    case invalidStream(String)
    case alreadyFinished
    case ioFailure(String)
}

/// Opus packet helpers (RFC 6716 §3.1).
public enum MeetingOpusPacket {
    /// 60 ms mono SILK silence/PLC TOC byte (`config = 3`, `code = 0`, `mono = 0` -> `3 << 3 == 0x18`).
    public static let silence60ms = Data([0x18])

    /// 48 kHz samples per frame for each TOC configuration number.
    private static func frameSamples(config: Int) -> Int {
        switch config {
        case 0...11: return [480, 960, 1920, 2880][config % 4]   // SILK 10/20/40/60 ms
        case 12...15: return [480, 960][config % 2]               // hybrid 10/20 ms
        default: return [120, 240, 480, 960][config % 4]          // CELT 2.5/5/10/20 ms
        }
    }

    /// Duration of an Opus packet in 48 kHz samples, or nil if malformed.
    public static func sampleCount48k(_ packet: Data) -> Int? {
        guard let toc = packet.first else { return nil }
        let perFrame = frameSamples(config: Int(toc >> 3))
        let frames: Int
        switch toc & 0x03 {
        case 0: frames = 1
        case 1, 2: frames = 2
        default:
            guard packet.count >= 2 else { return nil }
            frames = Int(packet[packet.startIndex + 1] & 0x3F)
        }
        let total = perFrame * frames
        guard frames > 0, total <= 5760 else { return nil }
        return total
    }

    /// One-byte TOC-only silence packet for the requested duration in milliseconds.
    public static func silence(milliseconds: Int = 60) -> Data {
        let config: UInt8
        switch milliseconds {
        case ..<15: config = 0
        case ..<30: config = 1
        case ..<50: config = 2
        default: config = 3
        }
        return Data([config << 3])
    }
}

/// Ogg CRC-32: polynomial 0x04C11DB7, non-reflected, init 0, no final XOR.
public enum MeetingOggCRC {
    private static let table: [UInt32] = (0..<256).map { index -> UInt32 in
        var value = UInt32(index) << 24
        for _ in 0..<8 {
            value = (value & 0x8000_0000) != 0 ? ((value << 1) ^ 0x04C1_1DB7) : (value << 1)
        }
        return value
    }

    public static func checksum(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0
        for byte in data {
            crc = (crc << 8) ^ table[Int(((crc >> 24) ^ UInt32(byte)) & 0xFF)]
        }
        return crc
    }
}

/// Configuration for Ogg Opus headers and page flushing.
public struct MeetingOggOpusOptions: Equatable, Sendable {
    public var serialNumber: UInt32
    /// 48 kHz encoder lookahead samples dropped by decoder (libopus default: 312 = 6.5 ms).
    public var preSkip: UInt16
    public var inputSampleRate: UInt32
    public var channels: UInt8
    public var vendor: String
    public var comments: [String]
    /// Flush an Ogg page once accumulated 48 kHz samples reach this threshold (~1 s = 17 x 60 ms).
    public var maxPageSamples: Int
    public var frameMilliseconds: Int
    /// RFC 7845 §5.1 `OpusHead` output gain in Q7.8 dB (`24 * 256 = 6144` => +24 dB).
    /// Compensates for low-level far-field hardware mic capture (~ -55 dBFS) so both
    /// local playback and ASR decoders (e.g. Volcengine Flash) receive crisp speech levels.
    public var outputGainQ78: Int16

    public init(serialNumber: UInt32 = UInt32.random(in: 1...UInt32.max),
                preSkip: UInt16 = 312,
                inputSampleRate: UInt32 = 16_000,
                channels: UInt8 = 1,
                vendor: String = "phone-dsh",
                comments: [String] = [],
                maxPageSamples: Int = 48_000,
                frameMilliseconds: Int = 60,
                outputGainQ78: Int16 = 8192) {
        self.serialNumber = serialNumber
        self.preSkip = preSkip
        self.inputSampleRate = inputSampleRate
        self.channels = channels
        self.vendor = vendor
        self.comments = comments
        self.maxPageSamples = maxPageSamples
        self.frameMilliseconds = frameMilliseconds
        self.outputGainQ78 = outputGainQ78
    }
}

/// Incremental RFC 3533 / RFC 7845 page builder that emits completed pages immediately.
public struct MeetingOggPageEncoder: Sendable {
    private static let maxSegments = 255

    public let serial: UInt32
    private var sequence: UInt32 = 0
    private var segments: [UInt8] = []
    private var body = Data()
    private var pageGranule: UInt64 = .max
    private var lastCommittedGranule: UInt64 = 0
    private var isFirstPage = true
    private var continued = false

    public init(serial: UInt32) {
        self.serial = serial
    }

    public var hasPendingData: Bool { !segments.isEmpty }
    public var pageCount: UInt32 { sequence }

    public mutating func appendPacket(_ packet: Data,
                                      granule: UInt64,
                                      flushAfter: Bool,
                                      endOfStream: Bool = false) -> [Data] {
        var emitted: [Data] = []
        var remaining = packet[...]
        var started = false
        while true {
            if segments.count == Self.maxSegments {
                if let page = flushPage(endOfStream: false) {
                    emitted.append(page)
                }
                continued = started
            }
            started = true
            let chunk = min(255, remaining.count)
            segments.append(UInt8(chunk))
            body.append(remaining.prefix(chunk))
            remaining = remaining.dropFirst(chunk)
            if chunk < 255 { break }
        }
        pageGranule = granule
        lastCommittedGranule = granule
        if flushAfter || endOfStream {
            if let page = flushPage(endOfStream: endOfStream) {
                emitted.append(page)
            }
        }
        return emitted
    }

    /// Flushes any buffered packets into an Ogg page without setting EOS.
    public mutating func flushPending(endOfStream: Bool = false) -> Data? {
        flushPage(endOfStream: endOfStream)
    }

    /// Emits a final EOS page: flushes pending packets with EOS if any exist,
    /// otherwise emits a zero-segment EOS page carrying the final granule position.
    public mutating func finishStream() -> Data {
        if let page = flushPage(endOfStream: true) {
            return page
        }
        return buildPage(flags: 0x04, granule: lastCommittedGranule, segments: [], body: Data())
    }

    private mutating func flushPage(endOfStream: Bool) -> Data? {
        guard !segments.isEmpty else { return nil }
        var flags: UInt8 = 0
        if continued { flags |= 0x01 }
        if isFirstPage { flags |= 0x02 }
        if endOfStream { flags |= 0x04 }
        let page = buildPage(flags: flags, granule: pageGranule, segments: segments, body: body)
        segments.removeAll(keepingCapacity: true)
        body.removeAll(keepingCapacity: true)
        pageGranule = .max
        isFirstPage = false
        continued = false
        return page
    }

    private mutating func buildPage(flags: UInt8, granule: UInt64, segments: [UInt8], body: Data) -> Data {
        var page = Data("OggS".utf8)
        page.append(0)
        page.append(flags)
        appendLE(granule, to: &page)
        appendLE(serial, to: &page)
        appendLE(sequence, to: &page)
        let crcOffset = page.count
        appendLE(UInt32(0), to: &page)
        page.append(UInt8(segments.count))
        page.append(contentsOf: segments)
        page.append(body)
        let crc = MeetingOggCRC.checksum(page)
        var leCRC = crc.littleEndian
        Swift.withUnsafeBytes(of: &leCRC) {
            page.replaceSubrange(crcOffset..<(crcOffset + 4), with: $0)
        }
        sequence &+= 1
        return page
    }
}

/// Builds RFC 7845 OpusHead and OpusTags header packets.
public enum MeetingOpusHeaders {
    public static func opusHead(options: MeetingOggOpusOptions) -> Data {
        var data = Data("OpusHead".utf8)
        data.append(1) // version
        data.append(options.channels)
        appendLE(options.preSkip, to: &data)
        appendLE(options.inputSampleRate, to: &data)
        appendLE(UInt16(bitPattern: options.outputGainQ78), to: &data) // RFC 7845 Q7.8 output gain
        data.append(0) // mapping family 0
        return data
    }

    /// Patches an existing Ogg Opus stream's page-0 `OpusHead` output gain (and recomputes
    /// page-0 CRC-32) when the stream currently has `outputGain == 0` so older low-level
    /// recordings get automatic loudness boost without re-encoding.
    public static func ensureMinimumOutputGain(in oggData: Data, minGainQ78: Int16 = 6144) -> Data {
        guard oggData.count >= 47,
              oggData.prefix(4) == Data("OggS".utf8) else {
            return oggData
        }
        let segCount = Int(oggData[oggData.startIndex + 26])
        let headerEnd = 27 + segCount
        guard oggData.count >= headerEnd + 19 else { return oggData }
        var bodyLen = 0
        for i in 0..<segCount {
            bodyLen += Int(oggData[oggData.startIndex + 27 + i])
        }
        let pageEnd = headerEnd + bodyLen
        guard pageEnd <= oggData.count,
              oggData[headerEnd..<(headerEnd + 8)] == Data("OpusHead".utf8) else {
            return oggData
        }
        let gainOffset = headerEnd + 16
        let curRaw = UInt16(oggData[gainOffset]) | (UInt16(oggData[gainOffset + 1]) << 8)
        let curGain = Int16(bitPattern: curRaw)
        guard curGain < minGainQ78 else { return oggData }

        var patched = oggData
        var leGain = UInt16(bitPattern: minGainQ78).littleEndian
        Swift.withUnsafeBytes(of: &leGain) {
            patched.replaceSubrange(gainOffset..<(gainOffset + 2), with: $0)
        }
        patched.replaceSubrange(22..<26, with: Data([0, 0, 0, 0]))
        let crc = MeetingOggCRC.checksum(patched[0..<pageEnd])
        var leCRC = crc.littleEndian
        Swift.withUnsafeBytes(of: &leCRC) {
            patched.replaceSubrange(22..<26, with: $0)
        }
        return patched
    }

    public static func opusTags(options: MeetingOggOpusOptions) -> Data {
        var data = Data("OpusTags".utf8)
        let vendor = Data(options.vendor.utf8)
        appendLE(UInt32(vendor.count), to: &data)
        data.append(vendor)
        appendLE(UInt32(options.comments.count), to: &data)
        for comment in options.comments {
            let bytes = Data(comment.utf8)
            appendLE(UInt32(bytes.count), to: &data)
            data.append(bytes)
        }
        return data
    }
}

/// Incremental disk-backed Ogg Opus writer. Flushes pages incrementally (~1 s)
/// and guarantees `flushAndSync()` performs an `fsync` before returning.
public final class IncrementalOggOpusWriter {
    public let url: URL
    public let options: MeetingOggOpusOptions

    private let fileHandle: FileHandle
    private var encoder: MeetingOggPageEncoder
    private var granule: UInt64 = 0
    private var pageSamples: Int = 0
    private var lastTOC: UInt8?
    private let syncHandler: ((Int32) throws -> Void)

    public private(set) var packetsWritten: Int = 0
    public private(set) var pagesWritten: Int = 0
    public private(set) var bytesWritten: Int = 0
    public private(set) var syncCount: Int = 0
    public private(set) var isFinished: Bool = false

    public init(url: URL,
                options: MeetingOggOpusOptions = MeetingOggOpusOptions(),
                syncHandler: ((Int32) throws -> Void)? = nil) throws {
        self.url = url
        self.options = options
        self.encoder = MeetingOggPageEncoder(serial: options.serialNumber)
        self.syncHandler = syncHandler ?? { fd in
            if fsync(fd) != 0 {
                let code = errno
                throw MeetingOggOpusError.ioFailure("fsync failed (errno=\(code))")
            }
        }

        let dir = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        guard FileManager.default.createFile(atPath: url.path, contents: nil) else {
            throw MeetingOggOpusError.ioFailure("unable to create \(url.path)")
        }
        do {
            self.fileHandle = try FileHandle(forWritingTo: url)
        } catch {
            throw MeetingOggOpusError.ioFailure("open failed: \(error.localizedDescription)")
        }

        // Write BOS OpusHead page and OpusTags page immediately.
        let headPages = encoder.appendPacket(MeetingOpusHeaders.opusHead(options: options), granule: 0, flushAfter: true)
        let tagPages = encoder.appendPacket(MeetingOpusHeaders.opusTags(options: options), granule: 0, flushAfter: true)
        try writePages(headPages + tagPages)
    }

    deinit {
        try? fileHandle.close()
    }

    /// Appends one Opus packet (empty payload becomes a 60 ms silence TOC packet `0x18`).
    public func append(packet original: Data) throws {
        guard !isFinished else { throw MeetingOggOpusError.alreadyFinished }
        var packet = original
        if packet.isEmpty {
            packet = lastTOC.map { Data([$0 & 0xFC]) } ?? MeetingOpusPacket.silence(milliseconds: options.frameMilliseconds)
        }
        let samples = MeetingOpusPacket.sampleCount48k(packet) ?? (options.frameMilliseconds * 48)
        lastTOC = packet.first
        granule &+= UInt64(samples)
        pageSamples += samples
        packetsWritten += 1

        let shouldFlush = pageSamples >= options.maxPageSamples
        let pages = encoder.appendPacket(packet, granule: granule, flushAfter: shouldFlush)
        if shouldFlush { pageSamples = 0 }
        try writePages(pages)
    }

    /// Appends `count` 60 ms Opus silence frames (`0x18`) to preserve timeline over unrecoverable gaps.
    public func appendSilenceFrames(count: Int) throws {
        guard count > 0 else { return }
        let silence = MeetingOpusPacket.silence(milliseconds: options.frameMilliseconds)
        for _ in 0..<count {
            try append(packet: silence)
        }
    }

    /// Flushes any open Ogg page to disk and calls `fsync` so all appended frames are durable.
    public func flushAndSync() throws {
        guard !isFinished else { return }
        if let page = encoder.flushPending(endOfStream: false) {
            pageSamples = 0
            try writePages([page])
        }
        try syncHandler(fileHandle.fileDescriptor)
        syncCount += 1
    }

    /// Finalizes the Ogg stream with an EOS page, performs a final `fsync`, and closes the file.
    public func finish() throws {
        guard !isFinished else { return }
        let eosPage = encoder.finishStream()
        pageSamples = 0
        try writePages([eosPage])
        try syncHandler(fileHandle.fileDescriptor)
        syncCount += 1
        try fileHandle.close()
        isFinished = true
    }

    private func writePages(_ pages: [Data]) throws {
        for page in pages {
            do {
                try fileHandle.write(contentsOf: page)
            } catch {
                throw MeetingOggOpusError.ioFailure("write failed: \(error.localizedDescription)")
            }
            pagesWritten += 1
            bytesWritten += page.count
        }
    }
}

/// One-shot in-memory muxer used for chunk re-muxing during long-meeting ASR uploads.
public struct MeetingOggOpusMuxer: Sendable {
    public var options: MeetingOggOpusOptions

    public init(options: MeetingOggOpusOptions = MeetingOggOpusOptions()) {
        self.options = options
    }

    public func mux(_ packets: [Data]) throws -> Data {
        var encoder = MeetingOggPageEncoder(serial: options.serialNumber)
        var output = Data()
        for page in encoder.appendPacket(MeetingOpusHeaders.opusHead(options: options), granule: 0, flushAfter: true) {
            output.append(page)
        }
        for page in encoder.appendPacket(MeetingOpusHeaders.opusTags(options: options), granule: 0, flushAfter: true, endOfStream: packets.isEmpty) {
            output.append(page)
        }
        var granule: UInt64 = 0
        var pageSamples = 0
        var lastTOC: UInt8?
        for (index, original) in packets.enumerated() {
            var packet = original
            if packet.isEmpty {
                packet = lastTOC.map { Data([$0 & 0xFC]) } ?? MeetingOpusPacket.silence(milliseconds: options.frameMilliseconds)
            }
            guard let samples = MeetingOpusPacket.sampleCount48k(packet) else {
                throw MeetingOggOpusError.invalidPacket(index: index, reason: "bad TOC / frame count")
            }
            lastTOC = packet.first
            granule &+= UInt64(samples)
            pageSamples += samples
            let isLast = index == packets.count - 1
            let shouldFlush = isLast || pageSamples >= options.maxPageSamples
            for page in encoder.appendPacket(packet, granule: granule, flushAfter: shouldFlush, endOfStream: isLast) {
                output.append(page)
            }
            if shouldFlush { pageSamples = 0 }
        }
        return output
    }
}

// MARK: - Demuxer (for chunking & RFC 7845 verification)

public struct MeetingOggPage: Equatable, Sendable {
    public var headerType: UInt8
    public var granulePosition: UInt64
    public var serialNumber: UInt32
    public var sequenceNumber: UInt32
    public var checksum: UInt32
    public var segmentTable: [UInt8]
    public var body: Data

    public var isContinued: Bool { headerType & 0x01 != 0 }
    public var isBeginningOfStream: Bool { headerType & 0x02 != 0 }
    public var isEndOfStream: Bool { headerType & 0x04 != 0 }
}

public struct MeetingOggOpusStream: Equatable, Sendable {
    public var channels: UInt8
    public var preSkip: UInt16
    public var inputSampleRate: UInt32
    public var outputGain: Int16
    public var vendor: String
    public var comments: [String]
    public var packets: [Data]
    public var pages: [MeetingOggPage]

    public var finalGranule: UInt64 {
        pages.last(where: { $0.granulePosition != .max })?.granulePosition ?? 0
    }

    public var durationSeconds: TimeInterval {
        TimeInterval(finalGranule > UInt64(preSkip) ? finalGranule - UInt64(preSkip) : 0) / 48_000.0
    }
}

/// Outcome of scanning and repairing an orphaned `audio.opus` file after an OS kill.
public struct MeetingOggOpusRepairResult: Equatable, Sendable {
    public var validAudioPages: Int
    public var repairedDurationMs: UInt64
    public var truncatedBytes: Int
    public var appendedEOS: Bool

    public init(validAudioPages: Int,
                repairedDurationMs: UInt64,
                truncatedBytes: Int,
                appendedEOS: Bool) {
        self.validAudioPages = validAudioPages
        self.repairedDurationMs = repairedDurationMs
        self.truncatedBytes = truncatedBytes
        self.appendedEOS = appendedEOS
    }
}

public enum MeetingOggOpusDemuxer {
    /// Crash-recovery scanner for an orphaned `audio.opus` file:
    /// 1. Walks page-by-page validating `OggS`, version 0, length bounds, and RFC 3533 CRC-32;
    /// 2. Stops at the last valid page boundary (truncating any partial/corrupt crash tail);
    /// 3. Validates `OpusHead` + `OpusTags` + at least one valid audio page;
    /// 4. Appends a valid RFC 3533 EOS (`0x04`) page if missing and writes atomically.
    @discardableResult
    public static func repairOrphanedStream(at url: URL) throws -> MeetingOggOpusRepairResult {
        let rawData = try Data(contentsOf: url)
        let bytes = [UInt8](rawData)
        var validPages: [MeetingOggPage] = []
        var offset = 0
        var lastValidEnd = 0

        while offset < bytes.count {
            guard bytes.count - offset >= 27,
                  bytes[offset] == 0x4F, bytes[offset + 1] == 0x67,
                  bytes[offset + 2] == 0x67, bytes[offset + 3] == 0x53,
                  bytes[offset + 4] == 0 else {
                break
            }
            let segmentCount = Int(bytes[offset + 26])
            let headerLength = 27 + segmentCount
            guard bytes.count - offset >= headerLength else { break }
            let table = Array(bytes[(offset + 27)..<(offset + headerLength)])
            let bodyLength = table.reduce(0) { $0 + Int($1) }
            let pageLength = headerLength + bodyLength
            guard bytes.count - offset >= pageLength else { break }

            var pageBytes = Data(bytes[offset..<(offset + pageLength)])
            let storedCRC = readLE(UInt32.self, bytes[(offset + 22)..<(offset + 26)])
            pageBytes.replaceSubrange(22..<26, with: [0, 0, 0, 0])
            guard MeetingOggCRC.checksum(pageBytes) == storedCRC else { break }

            let page = MeetingOggPage(
                headerType: bytes[offset + 5],
                granulePosition: readLE(UInt64.self, bytes[(offset + 6)..<(offset + 14)]),
                serialNumber: readLE(UInt32.self, bytes[(offset + 14)..<(offset + 18)]),
                sequenceNumber: readLE(UInt32.self, bytes[(offset + 18)..<(offset + 22)]),
                checksum: storedCRC,
                segmentTable: table,
                body: Data(bytes[(offset + headerLength)..<(offset + pageLength)])
            )
            if let first = validPages.first {
                guard page.serialNumber == first.serialNumber,
                      page.sequenceNumber == first.sequenceNumber &+ UInt32(validPages.count) else {
                    break
                }
            }
            validPages.append(page)
            offset += pageLength
            lastValidEnd = offset
        }

        let truncatedBytes = bytes.count - lastValidEnd
        // Need at least OpusHead (page 0), OpusTags (page 1), and >=1 audio page.
        guard validPages.count >= 3 else {
            return MeetingOggOpusRepairResult(
                validAudioPages: 0,
                repairedDurationMs: 0,
                truncatedBytes: truncatedBytes,
                appendedEOS: false
            )
        }

        var repairedData = Data(bytes[0..<lastValidEnd])
        let parsedPrefix: MeetingOggOpusStream
        do {
            parsedPrefix = try parse(repairedData)
        } catch {
            return MeetingOggOpusRepairResult(
                validAudioPages: 0,
                repairedDurationMs: 0,
                truncatedBytes: truncatedBytes,
                appendedEOS: false
            )
        }
        guard !parsedPrefix.packets.isEmpty else {
            return MeetingOggOpusRepairResult(
                validAudioPages: 0,
                repairedDurationMs: 0,
                truncatedBytes: truncatedBytes,
                appendedEOS: false
            )
        }

        let lastPage = validPages[validPages.count - 1]
        var appendedEOS = false
        if !lastPage.isEndOfStream {
            let finalGranule = validPages.last(where: { $0.granulePosition != .max })?.granulePosition ?? 0
            var eosPage = Data("OggS".utf8)
            eosPage.append(0)
            eosPage.append(0x04) // EOS flag
            appendLE(finalGranule, to: &eosPage)
            appendLE(lastPage.serialNumber, to: &eosPage)
            appendLE(lastPage.sequenceNumber &+ 1, to: &eosPage)
            let crcOffset = eosPage.count
            appendLE(UInt32(0), to: &eosPage)
            eosPage.append(0) // 0 segments
            let crc = MeetingOggCRC.checksum(eosPage)
            var leCRC = crc.littleEndian
            Swift.withUnsafeBytes(of: &leCRC) {
                eosPage.replaceSubrange(crcOffset..<(crcOffset + 4), with: $0)
            }
            repairedData.append(eosPage)
            appendedEOS = true
        }

        if truncatedBytes > 0 || appendedEOS {
            try repairedData.write(to: url, options: .atomic)
        }

        let durationMs = UInt64(max(0, parsedPrefix.durationSeconds * 1000.0).rounded())
        return MeetingOggOpusRepairResult(
            validAudioPages: validPages.count - 2,
            repairedDurationMs: durationMs,
            truncatedBytes: truncatedBytes,
            appendedEOS: appendedEOS
        )
    }

    public static func pages(_ data: Data) throws -> [MeetingOggPage] {
        let bytes = [UInt8](data)
        var result: [MeetingOggPage] = []
        var offset = 0
        while offset < bytes.count {
            guard bytes.count - offset >= 27,
                  bytes[offset] == 0x4F, bytes[offset + 1] == 0x67,
                  bytes[offset + 2] == 0x67, bytes[offset + 3] == 0x53 else {
                throw MeetingOggOpusError.invalidStream("no OggS capture pattern at offset \(offset)")
            }
            guard bytes[offset + 4] == 0 else {
                throw MeetingOggOpusError.invalidStream("unsupported Ogg version")
            }
            let segmentCount = Int(bytes[offset + 26])
            let headerLength = 27 + segmentCount
            guard bytes.count - offset >= headerLength else {
                throw MeetingOggOpusError.invalidStream("truncated page header")
            }
            let table = Array(bytes[(offset + 27)..<(offset + headerLength)])
            let bodyLength = table.reduce(0) { $0 + Int($1) }
            let pageLength = headerLength + bodyLength
            guard bytes.count - offset >= pageLength else {
                throw MeetingOggOpusError.invalidStream("truncated page body")
            }

            var pageBytes = Data(bytes[offset..<(offset + pageLength)])
            let storedCRC = readLE(UInt32.self, bytes[(offset + 22)..<(offset + 26)])
            pageBytes.replaceSubrange(22..<26, with: [0, 0, 0, 0])
            guard MeetingOggCRC.checksum(pageBytes) == storedCRC else {
                throw MeetingOggOpusError.invalidStream("CRC mismatch on page \(result.count)")
            }

            result.append(MeetingOggPage(
                headerType: bytes[offset + 5],
                granulePosition: readLE(UInt64.self, bytes[(offset + 6)..<(offset + 14)]),
                serialNumber: readLE(UInt32.self, bytes[(offset + 14)..<(offset + 18)]),
                sequenceNumber: readLE(UInt32.self, bytes[(offset + 18)..<(offset + 22)]),
                checksum: storedCRC,
                segmentTable: table,
                body: Data(bytes[(offset + headerLength)..<(offset + pageLength)])
            ))
            offset += pageLength
        }
        return result
    }

    public static func parse(_ data: Data) throws -> MeetingOggOpusStream {
        let allPages = try pages(data)
        guard let first = allPages.first else {
            throw MeetingOggOpusError.invalidStream("empty stream")
        }
        let serial = first.serialNumber
        let streamPages = allPages.filter { $0.serialNumber == serial }
        var packets: [Data] = []
        var partial = Data()
        var expectedSeq = first.sequenceNumber
        for page in streamPages {
            guard page.sequenceNumber == expectedSeq else {
                throw MeetingOggOpusError.invalidStream("page sequence gap at \(page.sequenceNumber)")
            }
            expectedSeq &+= 1
            if !page.isContinued, !partial.isEmpty {
                throw MeetingOggOpusError.invalidStream("unterminated packet before page \(page.sequenceNumber)")
            }
            var cursor = page.body.startIndex
            for lacing in page.segmentTable {
                partial.append(page.body[cursor..<(cursor + Int(lacing))])
                cursor += Int(lacing)
                if lacing < 255 {
                    packets.append(partial)
                    partial = Data()
                }
            }
        }
        guard packets.count >= 2 else {
            throw MeetingOggOpusError.invalidStream("missing OpusHead / OpusTags")
        }
        let head = [UInt8](packets[0])
        guard head.count >= 19, Data(head[0..<8]) == Data("OpusHead".utf8) else {
            throw MeetingOggOpusError.invalidStream("first packet is not OpusHead")
        }
        let tags = [UInt8](packets[1])
        guard tags.count >= 16, Data(tags[0..<8]) == Data("OpusTags".utf8) else {
            throw MeetingOggOpusError.invalidStream("second packet is not OpusTags")
        }
        var offset = 8
        func readTagU32() throws -> UInt32 {
            guard tags.count - offset >= 4 else { throw MeetingOggOpusError.invalidStream("truncated OpusTags") }
            defer { offset += 4 }
            return readLE(UInt32.self, tags[offset..<(offset + 4)])
        }
        func readTagString() throws -> String {
            let len = Int(try readTagU32())
            guard tags.count - offset >= len else { throw MeetingOggOpusError.invalidStream("truncated OpusTags string") }
            defer { offset += len }
            return String(decoding: tags[offset..<(offset + len)], as: UTF8.self)
        }
        let vendor = try readTagString()
        let commentCount = try readTagU32()
        var comments: [String] = []
        for _ in 0..<commentCount {
            comments.append(try readTagString())
        }

        return MeetingOggOpusStream(
            channels: head[9],
            preSkip: readLE(UInt16.self, head[10..<12]),
            inputSampleRate: readLE(UInt32.self, head[12..<16]),
            outputGain: Int16(bitPattern: readLE(UInt16.self, head[16..<18])),
            vendor: vendor,
            comments: comments,
            packets: Array(packets.dropFirst(2)),
            pages: streamPages
        )
    }
}

// MARK: - Little-endian helpers

private func appendLE<T: FixedWidthInteger>(_ value: T, to data: inout Data) {
    var le = value.littleEndian
    Swift.withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
}

private func readLE<T: FixedWidthInteger, C: Collection>(_ type: T.Type, _ bytes: C) -> T where C.Element == UInt8 {
    var value: T = 0
    for (index, byte) in bytes.enumerated() where index < MemoryLayout<T>.size {
        value |= T(truncatingIfNeeded: byte) << (index * 8)
    }
    return value
}
