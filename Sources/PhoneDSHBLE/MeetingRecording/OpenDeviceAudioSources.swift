// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Universal audio input sources & open-device-audio-v1
// clients (RFC 7845 / RFC 2586 LAN HTTPS stream + Omi BLE Audio GATT + real-time Opus encoder).

import Foundation
#if canImport(AVFoundation)
import AVFoundation
#endif
#if canImport(CoreBluetooth)
import CoreBluetooth
#endif

// MARK: - Universal Audio Source Descriptor

public enum MeetingAudioSourceKind: String, Codable, Equatable, Hashable, Sendable {
    case systemBuiltIn = "system_builtin"
    case systemBluetooth = "system_bluetooth"
    case systemWiredOrUSB = "system_wired_usb"
    case tonoLinkBoard = "tonolink_board"
    case openDeviceBLE = "open_device_ble"
    case openDeviceLAN = "open_device_lan"

    public var isSystemOSRoute: Bool {
        switch self {
        case .systemBuiltIn, .systemBluetooth, .systemWiredOrUSB:
            return true
        case .tonoLinkBoard, .openDeviceBLE, .openDeviceLAN:
            return false
        }
    }
}

/// Source-agnostic descriptor for any audio input capable of feeding phoneDSH
/// meeting recording, live captions, offline ASR, and summary generation.
public struct MeetingAudioSourceDescriptor: Identifiable, Equatable, Hashable, Sendable {
    public var id: String
    public var kind: MeetingAudioSourceKind
    public var name: String
    public var detail: String
    public var portUID: String?
    public var peripheralID: UUID?
    public var streamURL: URL?
    public var bearerToken: String?
    public var isAvailable: Bool

    public init(id: String,
                kind: MeetingAudioSourceKind,
                name: String,
                detail: String,
                portUID: String? = nil,
                peripheralID: UUID? = nil,
                streamURL: URL? = nil,
                bearerToken: String? = nil,
                isAvailable: Bool = true) {
        self.id = id
        self.kind = kind
        self.name = name
        self.detail = detail
        self.portUID = portUID
        self.peripheralID = peripheralID
        self.streamURL = streamURL
        self.bearerToken = bearerToken
        self.isAvailable = isAvailable
    }

    /// Stable `device_id` stored in `session.json` for attribution.
    public var sessionDeviceID: String {
        switch kind {
        case .systemBuiltIn:
            return "iPhone-Mic"
        case .systemBluetooth:
            return "BT-\(name)"
        case .systemWiredOrUSB:
            return "ExtMic-\(name)"
        case .tonoLinkBoard:
            return name
        case .openDeviceBLE:
            return "OpenBLE-\(name)"
        case .openDeviceLAN:
            return "OpenLAN-\(name)"
        }
    }

    public var sfSymbolName: String {
        switch kind {
        case .systemBuiltIn: return "iphone"
        case .systemBluetooth: return "airpodspro"
        case .systemWiredOrUSB: return "mic.fill"
        case .tonoLinkBoard: return "dot.radiowaves.left.and.right"
        case .openDeviceBLE: return "wave.3.right.circle.fill"
        case .openDeviceLAN: return "wifi"
        }
    }
}

// MARK: - Open-Device Audio v1: Omi BLE Audio GATT Protocol (`19B10000-...`)

public enum OmiBLEAudioUUIDs {
    public static let service = "19B10000-E8F2-537E-4F6C-D104768A1214"
    public static let audioData = "19B10001-E8F2-537E-4F6C-D104768A1214"
    public static let codecType = "19B10002-E8F2-537E-4F6C-D104768A1214"
}

public enum OmiBLEAudioCodec: UInt8, Equatable, Sendable {
    case pcm16 = 0    // 16 kHz, 16-bit LE mono
    case pcm8 = 1     // 8 kHz, 16-bit LE mono
    case mulaw16 = 10 // 16 kHz, G.711 u-law mono
    case mulaw8 = 11  // 8 kHz, G.711 u-law mono
    case opus = 20    // 16 kHz raw Opus frames (default in Omi v1.0.3+)

    public var sampleRate: Int {
        switch self {
        case .pcm8, .mulaw8: return 8_000
        case .pcm16, .mulaw16, .opus: return 16_000
        }
    }
}

/// Reassembles fragmented Omi BLE Audio GATT notifications (`packet_id: u16le | frag_index: u8 | payload`).
/// Pure Swift, deterministic, handles 16-bit packet_id wrap-around and drops corrupted/gapped frames cleanly.
public struct OmiBLEAudioPacketReassembler: Sendable {
    private var activePacketID: UInt16?
    private var expectedNextIndex: UInt8 = 0
    private var corrupted = false
    private var buffer = Data()

    public private(set) var completedFrames: Int = 0
    public private(set) var droppedFrames: Int = 0

    public init() {}

    public mutating func reset() {
        activePacketID = nil
        expectedNextIndex = 0
        corrupted = false
        buffer.removeAll(keepingCapacity: true)
    }

    /// Feeds one BLE notification from `19B10001`.
    /// Returns a completed frame payload when a new packet boundary completes the previous packet.
    public mutating func ingest(_ notification: Data) -> Data? {
        guard notification.count > 3 else { return nil }
        let start = notification.startIndex
        let packetID = UInt16(notification[start]) | (UInt16(notification[start + 1]) << 8)
        let fragIndex = notification[start + 2]
        let payload = notification[(start + 3)...]

        if let current = activePacketID {
            if packetID == current {
                if !corrupted && fragIndex == expectedNextIndex {
                    buffer.append(payload)
                    expectedNextIndex &+= 1
                } else {
                    corrupted = true
                }
                return nil
            } else {
                // New packet boundary arrived -> emit previous packet if intact.
                var emitted: Data?
                if !corrupted && !buffer.isEmpty {
                    emitted = buffer
                    completedFrames += 1
                } else if !buffer.isEmpty || corrupted {
                    droppedFrames += 1
                }
                buffer.removeAll(keepingCapacity: true)
                activePacketID = packetID
                if fragIndex == 0 {
                    corrupted = false
                    buffer.append(payload)
                    expectedNextIndex = 1
                } else {
                    corrupted = true
                    expectedNextIndex = 0
                }
                return emitted
            }
        } else {
            activePacketID = packetID
            if fragIndex == 0 {
                corrupted = false
                buffer.append(payload)
                expectedNextIndex = 1
            } else {
                corrupted = true
                expectedNextIndex = 0
            }
            return nil
        }
    }

    /// Flushes any intact trailing packet on graceful disconnect/stop.
    public mutating func flush() -> Data? {
        defer { reset() }
        guard !corrupted, !buffer.isEmpty else { return nil }
        completedFrames += 1
        return buffer
    }
}

// MARK: - PCM / u-Law Conversion Helpers (Pure Swift)

public enum MeetingPCMConverter {
    /// Decodes a single ITU-T G.711 u-law byte to signed 16-bit linear PCM.
    public static func decodeMuLawByte(_ byte: UInt8) -> Int16 {
        let u = ~byte
        let sign = (u & 0x80) != 0
        let exponent = Int((u >> 4) & 0x07)
        let mantissa = Int(u & 0x0F)
        let magnitude = (((mantissa << 3) + 0x84) << exponent) - 0x84
        return Int16(clamping: sign ? -magnitude : magnitude)
    }

    /// Converts PCM16 (little-endian or RFC 2586 big-endian L16) mono/multi-channel bytes to 16 kHz mono Float32.
    public static func pcm16ToFloat16k(_ data: Data,
                                       sampleRate: Int = 16_000,
                                       channels: Int = 1,
                                       bigEndian: Bool = false) -> [Float] {
        let ch = max(1, channels)
        let bytesPerFrame = ch * 2
        let frameCount = data.count / bytesPerFrame
        guard frameCount > 0 else { return [] }

        var mono = [Float](repeating: 0, count: frameCount)
        data.withUnsafeBytes { raw in
            guard let ptr = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            let invScale: Float = 1.0 / 32_768.0
            for f in 0..<frameCount {
                var sum: Float = 0
                for c in 0..<ch {
                    let off = (f * ch + c) * 2
                    let raw16: UInt16 = bigEndian
                        ? ((UInt16(ptr[off]) << 8) | UInt16(ptr[off + 1]))
                        : (UInt16(ptr[off]) | (UInt16(ptr[off + 1]) << 8))
                    sum += Float(Int16(bitPattern: raw16)) * invScale
                }
                mono[f] = sum / Float(ch)
            }
        }
        return resampleLinearTo16k(mono, fromRate: sampleRate)
    }

    /// Converts G.711 u-law bytes (8 kHz or 16 kHz mono) to 16 kHz mono Float32.
    public static func muLawToFloat16k(_ data: Data, sampleRate: Int = 16_000) -> [Float] {
        guard !data.isEmpty else { return [] }
        let invScale: Float = 1.0 / 32_768.0
        let mono = data.map { Float(decodeMuLawByte($0)) * invScale }
        return resampleLinearTo16k(mono, fromRate: sampleRate)
    }

    public static func floatToPCM16LE(_ samples: [Float]) -> Data {
        var pcm = Data(capacity: samples.count * 2)
        for v in samples {
            var s = Int16(max(-1.0, min(1.0, v)) * 32_767.0).littleEndian
            Swift.withUnsafeBytes(of: &s) { pcm.append(contentsOf: $0) }
        }
        return pcm
    }

    public static func resampleLinearTo16k(_ input: [Float], fromRate: Int) -> [Float] {
        guard !input.isEmpty else { return [] }
        let sr = max(1_000, fromRate)
        if sr == 16_000 { return input }
        let ratio = Double(sr) / 16_000.0
        let outCount = max(1, Int((Double(input.count) / ratio).rounded()))
        var out = [Float](repeating: 0, count: outCount)
        let lastIdx = input.count - 1
        for i in 0..<outCount {
            let pos = Double(i) * ratio
            let lo = min(lastIdx, Int(pos))
            let hi = min(lastIdx, lo + 1)
            let frac = Float(pos - Double(lo))
            out[i] = input[lo] * (1.0 - frac) + input[hi] * frac
        }
        return out
    }
}

// MARK: - Open-Device Audio v1: Streaming Incremental Ogg Opus Demuxer (RFC 3533 / RFC 7845)

/// Consumes streaming bytes from `GET /audio/stream` (`Content-Type: audio/ogg`) incrementally
/// and emits validated raw Opus audio packets (skipping `OpusHead` and `OpusTags`).
public struct IncrementalOggOpusDemuxer: Sendable {
    private var buffer = Data()
    private var partialPacket = Data()
    private var headerPacketsSeen = 0
    public private(set) var emittedAudioPackets = 0

    public init() {}

    public mutating func ingest(_ chunk: Data) -> [Data] {
        guard !chunk.isEmpty else { return [] }
        buffer.append(chunk)
        var emitted: [Data] = []

        while true {
            // Locate "OggS" sync pattern.
            guard let syncIdx = findOggSync(in: buffer) else {
                if buffer.count > 3 {
                    buffer = Data(buffer.suffix(3))
                }
                break
            }
            if syncIdx > 0 {
                buffer.removeFirst(syncIdx)
            }
            guard buffer.count >= 27 else { break }

            let segCount = Int(buffer[buffer.startIndex + 26])
            let headerLen = 27 + segCount
            guard buffer.count >= headerLen else { break }

            var bodyLen = 0
            for i in 0..<segCount {
                bodyLen += Int(buffer[buffer.startIndex + 27 + i])
            }
            let pageLen = headerLen + bodyLen
            guard buffer.count >= pageLen else { break }

            let page = Data(buffer.prefix(pageLen))
            buffer.removeFirst(pageLen)

            // Validate Ogg CRC-32 before trusting page contents.
            let storedCRC = UInt32(page[22])
                | (UInt32(page[23]) << 8)
                | (UInt32(page[24]) << 16)
                | (UInt32(page[25]) << 24)
            var verify = page
            verify[22] = 0; verify[23] = 0; verify[24] = 0; verify[25] = 0
            guard MeetingOggCRC.checksum(verify) == storedCRC else {
                partialPacket.removeAll(keepingCapacity: true)
                continue
            }

            let flags = page[5]
            if (flags & 0x01) == 0 && !partialPacket.isEmpty {
                partialPacket.removeAll(keepingCapacity: true)
            }

            var cursor = headerLen
            for i in 0..<segCount {
                let lacing = Int(page[27 + i])
                partialPacket.append(page[cursor..<(cursor + lacing)])
                cursor += lacing
                if lacing < 255 {
                    let pkt = partialPacket
                    partialPacket.removeAll(keepingCapacity: true)
                    if headerPacketsSeen == 0 && pkt.starts(with: Data("OpusHead".utf8)) {
                        headerPacketsSeen = 1
                    } else if headerPacketsSeen == 1 && pkt.starts(with: Data("OpusTags".utf8)) {
                        headerPacketsSeen = 2
                    } else if !pkt.isEmpty {
                        if headerPacketsSeen < 2 { headerPacketsSeen = 2 }
                        emittedAudioPackets += 1
                        emitted.append(pkt)
                    }
                }
            }
        }
        return emitted
    }

    private func findOggSync(in data: Data) -> Int? {
        guard data.count >= 4 else { return nil }
        let bytes = Array(data)
        for i in 0...(bytes.count - 4) {
            if bytes[i] == 0x4F && bytes[i + 1] == 0x67 && bytes[i + 2] == 0x67 && bytes[i + 3] == 0x53 {
                return i
            }
        }
        return nil
    }
}

// MARK: - Open-Device Audio v1: LAN Content-Type Negotiation & HTTPS Stream Client

public enum OpenDeviceLANAudioFormat: Equatable, Sendable {
    case oggOpus
    case l16BigEndian(sampleRate: Int, channels: Int)
    case pcm16LittleEndian(sampleRate: Int, channels: Int)

    public static func parse(contentType: String?) -> OpenDeviceLANAudioFormat? {
        guard let raw = contentType?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        let parts = raw.split(separator: ";").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
        guard let mediaType = parts.first?.lowercased() else { return nil }
        var params: [String: String] = [:]
        for item in parts.dropFirst() {
            let kv = item.split(separator: "=", maxSplits: 1)
            if kv.count == 2 {
                params[kv[0].trimmingCharacters(in: .whitespaces).lowercased()] =
                    kv[1].trimmingCharacters(in: .whitespaces).lowercased()
            }
        }
        let rate = Int(params["rate"] ?? "") ?? 16_000
        let channels = Int(params["channels"] ?? "") ?? 1

        if mediaType == "audio/ogg" || mediaType == "application/ogg" || mediaType == "audio/opus" {
            return .oggOpus
        }
        if mediaType == "audio/l16" {
            if params["endian"] == "little" {
                return .pcm16LittleEndian(sampleRate: rate, channels: channels)
            }
            return .l16BigEndian(sampleRate: rate, channels: channels)
        }
        if mediaType == "audio/pcm" {
            if params["endian"] == "big" {
                return .l16BigEndian(sampleRate: rate, channels: channels)
            }
            return .pcm16LittleEndian(sampleRate: rate, channels: channels)
        }
        return nil
    }
}

public enum OpenDeviceAudioError: Error, LocalizedError, Equatable, Sendable {
    case invalidStreamURL
    case httpError(status: Int, code: String?, message: String)
    case unsupportedContentType(String)
    case encoderUnavailable
    case disconnected(String)

    public var errorDescription: String? {
        switch self {
        case .invalidStreamURL:
            return "音频流地址无效"
        case .httpError(let status, let code, let message):
            if let code, !code.isEmpty {
                return "硬件音频流错误（HTTP \(status) \(code)）：\(message)"
            }
            return "硬件音频流错误（HTTP \(status)）：\(message)"
        case .unsupportedContentType(let ct):
            return "不支持的音频流格式：\(ct)"
        case .encoderUnavailable:
            return "系统 Opus 编码器不可用"
        case .disconnected(let reason):
            return "硬件音频流断开：\(reason)"
        }
    }
}

/// Real-time 16 kHz mono Float32 -> 20 ms Opus packet encoder using Apple `AVAudioConverter`.
#if canImport(AVFoundation)
public final class MeetingRealtimeOpusEncoder: @unchecked Sendable {
    private let inFormat: AVAudioFormat
    private let opusFormat: AVAudioFormat
    private let converter: AVAudioConverter
    private var pendingSamples: [Float] = []
    private let frameSamples = 320 // 20 ms @ 16 kHz

    public init?(bitRate: Int = 32_000) {
        guard let inFmt = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: 16_000,
            channels: 1,
            interleaved: false
        ) else {
            return nil
        }
        var opusDesc = AudioStreamBasicDescription(
            mSampleRate: 48_000,
            mFormatID: kAudioFormatOpus,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: 960, // 20 ms @ 48 kHz
            mBytesPerFrame: 0,
            mChannelsPerFrame: 1,
            mBitsPerChannel: 0,
            mReserved: 0
        )
        guard let outFmt = AVAudioFormat(streamDescription: &opusDesc),
              let conv = AVAudioConverter(from: inFmt, to: outFmt) else {
            return nil
        }
        conv.bitRate = bitRate
        self.inFormat = inFmt
        self.opusFormat = outFmt
        self.converter = conv
    }

    /// Appends 16 kHz mono Float32 samples and returns any completed 20 ms Opus packets.
    public func encode(samples: [Float]) -> [Data] {
        guard !samples.isEmpty else { return [] }
        pendingSamples.append(contentsOf: samples)
        var packets: [Data] = []
        while pendingSamples.count >= frameSamples {
            let chunkCount = min(pendingSamples.count - (pendingSamples.count % frameSamples), frameSamples * 10)
            let batch = Array(pendingSamples.prefix(chunkCount))
            pendingSamples.removeFirst(chunkCount)
            packets.append(contentsOf: convertBatch(batch))
        }
        return packets
    }

    private func convertBatch(_ batch: [Float]) -> [Data] {
        var cursor = 0
        var packets: [Data] = []
        while cursor < batch.count {
            let outBuf = AVAudioCompressedBuffer(
                format: opusFormat,
                packetCapacity: 16,
                maximumPacketSize: 1_024
            )
            var err: NSError?
            var fed = false
            let status = converter.convert(to: outBuf, error: &err) { _, outStatus in
                if fed || cursor >= batch.count {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                let n = batch.count - cursor
                guard let pcmBuf = AVAudioPCMBuffer(pcmFormat: inFormat, frameCapacity: AVAudioFrameCount(n)),
                      let ch = pcmBuf.floatChannelData?[0] else {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                pcmBuf.frameLength = AVAudioFrameCount(n)
                _ = batch.withUnsafeBufferPointer { src in
                    memcpy(ch, src.baseAddress!.advanced(by: cursor), n * MemoryLayout<Float>.size)
                }
                cursor += n
                fed = true
                outStatus.pointee = .haveData
                return pcmBuf
            }
            if err != nil { break }
            if outBuf.packetCount > 0, let descs = outBuf.packetDescriptions {
                let base = outBuf.data
                for i in 0..<Int(outBuf.packetCount) {
                    let d = descs[i]
                    let size = Int(d.mDataByteSize)
                    if size > 0 {
                        packets.append(Data(bytes: base.advanced(by: Int(d.mStartOffset)), count: size))
                    }
                }
            }
            if status == .error || status == .endOfStream || !fed { break }
        }
        return packets
    }

    public func reset() {
        pendingSamples.removeAll(keepingCapacity: true)
        converter.reset()
    }
}
#endif

/// Streams audio from an `open-device-audio-v1` LAN endpoint (`GET /audio/stream`)
/// over a caller-provided (SPKI-pinned) `URLSession`.
public final class OpenDeviceLANAudioStreamClient: @unchecked Sendable {
    public struct AudioDelivery: Sendable {
        public var opusPackets: [Data]
        public var pcm16LE: Data?

        public init(opusPackets: [Data], pcm16LE: Data? = nil) {
            self.opusPackets = opusPackets
            self.pcm16LE = pcm16LE
        }
    }

    private let session: URLSession
    private var streamTask: Task<Void, Never>?

    public init(session: URLSession) {
        self.session = session
    }

    /// Derives `https://H[:port]/audio/stream` from an enrolled LAN MCP URL (`https://H[:port]/mcp`).
    public static func audioStreamURL(fromMCPURL mcpURL: URL) -> URL? {
        guard var comps = URLComponents(url: mcpURL, resolvingAgainstBaseURL: false),
              comps.scheme?.lowercased() == "https",
              let host = comps.host, !host.isEmpty else {
            return nil
        }
        comps.path = "/audio/stream"
        comps.query = "codec=opus"
        comps.fragment = nil
        return comps.url
    }

    public func start(streamURL: URL,
                      bearerToken: String?,
                      onAudio: @escaping @Sendable (AudioDelivery) -> Void,
                      onClosed: @escaping @Sendable (Error?) -> Void) {
        stop()
        streamTask = Task { [session] in
            do {
                var request = URLRequest(url: streamURL)
                request.httpMethod = "GET"
                request.timeoutInterval = 30
                request.setValue("audio/ogg, audio/L16;q=0.8, audio/pcm;q=0.7", forHTTPHeaderField: "Accept")
                if let bearerToken, !bearerToken.isEmpty {
                    request.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
                }

                let (bytes, response) = try await session.bytes(for: request)
                guard let http = response as? HTTPURLResponse else {
                    throw OpenDeviceAudioError.disconnected("非 HTTP 响应")
                }
                guard (200..<300).contains(http.statusCode) else {
                    var errBytes = Data()
                    for try await byte in bytes {
                        errBytes.append(byte)
                        if errBytes.count >= 512 { break }
                    }
                    let parsed = (try? JSONSerialization.jsonObject(with: errBytes)) as? [String: Any]
                    let code = parsed?["code"] as? String
                    let msg = (parsed?["message"] as? String)
                        ?? String(decoding: errBytes.prefix(160), as: UTF8.self)
                    throw OpenDeviceAudioError.httpError(status: http.statusCode, code: code, message: msg)
                }

                let ct = http.value(forHTTPHeaderField: "Content-Type")
                guard let format = OpenDeviceLANAudioFormat.parse(contentType: ct) else {
                    throw OpenDeviceAudioError.unsupportedContentType(ct ?? "<missing>")
                }

                switch format {
                case .oggOpus:
                    var demuxer = IncrementalOggOpusDemuxer()
                    var chunk = Data()
                    chunk.reserveCapacity(4_096)
                    for try await byte in bytes {
                        if Task.isCancelled { break }
                        chunk.append(byte)
                        if chunk.count >= 512 {
                            let packets = demuxer.ingest(chunk)
                            chunk.removeAll(keepingCapacity: true)
                            if !packets.isEmpty {
                                onAudio(AudioDelivery(opusPackets: packets, pcm16LE: nil))
                            }
                        }
                    }
                    if !chunk.isEmpty {
                        let packets = demuxer.ingest(chunk)
                        if !packets.isEmpty {
                            onAudio(AudioDelivery(opusPackets: packets, pcm16LE: nil))
                        }
                    }
                case .l16BigEndian(let sr, let ch), .pcm16LittleEndian(let sr, let ch):
                    let isBE: Bool
                    if case .l16BigEndian = format { isBE = true } else { isBE = false }
                    #if canImport(AVFoundation)
                    guard let encoder = MeetingRealtimeOpusEncoder(bitRate: 32_000) else {
                        throw OpenDeviceAudioError.encoderUnavailable
                    }
                    let frameBytes = max(2, ch * 2)
                    let batchTargetBytes = max(frameBytes * 320, (sr / 50) * frameBytes * 4) // ~80 ms
                    var pcmBuf = Data()
                    pcmBuf.reserveCapacity(batchTargetBytes)
                    for try await byte in bytes {
                        if Task.isCancelled { break }
                        pcmBuf.append(byte)
                        if pcmBuf.count >= batchTargetBytes {
                            let usable = pcmBuf.count - (pcmBuf.count % frameBytes)
                            let slice = Data(pcmBuf.prefix(usable))
                            pcmBuf.removeFirst(usable)
                            let floats = MeetingPCMConverter.pcm16ToFloat16k(
                                slice,
                                sampleRate: sr,
                                channels: ch,
                                bigEndian: isBE
                            )
                            let packets = encoder.encode(samples: floats)
                            let pcm16 = MeetingPCMConverter.floatToPCM16LE(floats)
                            if !packets.isEmpty || !pcm16.isEmpty {
                                onAudio(AudioDelivery(opusPackets: packets, pcm16LE: pcm16))
                            }
                        }
                    }
                    #else
                    throw OpenDeviceAudioError.encoderUnavailable
                    #endif
                }
                onClosed(nil)
            } catch is CancellationError {
                onClosed(nil)
            } catch {
                onClosed(error)
            }
        }
    }

    public func stop() {
        streamTask?.cancel()
        streamTask = nil
    }
}

// MARK: - Open-Device Audio v1: Omi BLE Audio GATT Scanner & Client

#if canImport(CoreBluetooth)
/// Discovers nearby Omi / `open-device-audio-v1` BLE Audio peripherals (`19B10000-...`)
/// and streams their audio packets into the unified meeting recording pipeline.
@MainActor
public final class OmiBLEAudioClient: NSObject, @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    public struct DiscoveredDevice: Identifiable, Equatable, Sendable {
        public let id: UUID
        public var name: String
        public var rssi: Int
        public var isConnected: Bool
    }

    public private(set) var discoveredDevices: [DiscoveredDevice] = []
    public private(set) var isStreaming = false
    public var onDevicesChanged: (([DiscoveredDevice]) -> Void)?

    private var central: CBCentralManager?
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var audioDataChar: CBCharacteristic?
    private var codecTypeChar: CBCharacteristic?
    private var pendingTargetID: UUID?
    private var codec: OmiBLEAudioCodec = .opus
    private var reassembler = OmiBLEAudioPacketReassembler()
    #if canImport(AVFoundation)
    private var opusEncoder: MeetingRealtimeOpusEncoder?
    #endif

    private var onAudio: ((OpenDeviceLANAudioStreamClient.AudioDelivery) -> Void)?
    private var onStateError: ((String) -> Void)?

    private let serviceUUID = CBUUID(string: OmiBLEAudioUUIDs.service)
    private let audioDataUUID = CBUUID(string: OmiBLEAudioUUIDs.audioData)
    private let codecTypeUUID = CBUUID(string: OmiBLEAudioUUIDs.codecType)

    public override init() {
        super.init()
    }

    private func ensureCentral() -> CBCentralManager {
        if let central { return central }
        let manager = CBCentralManager(delegate: self, queue: .main)
        self.central = manager
        return manager
    }

    public func startScan() {
        let manager = ensureCentral()
        refreshSystemConnectedOmiPeripherals(manager)
        guard manager.state == .poweredOn else { return }
        manager.scanForPeripherals(withServices: [serviceUUID], options: [
            CBCentralManagerScanOptionAllowDuplicatesKey: false,
        ])
    }

    public func stopScan() {
        central?.stopScan()
    }

    public func startStreaming(peripheralID: UUID,
                               onAudio: @escaping (OpenDeviceLANAudioStreamClient.AudioDelivery) -> Void,
                               onError: @escaping (String) -> Void) {
        stopStreaming()
        self.onAudio = onAudio
        self.onStateError = onError
        self.pendingTargetID = peripheralID
        self.reassembler.reset()
        self.codec = .opus
        #if canImport(AVFoundation)
        self.opusEncoder = MeetingRealtimeOpusEncoder(bitRate: 32_000)
        #endif

        let manager = ensureCentral()
        refreshSystemConnectedOmiPeripherals(manager)
        if let peripheral = peripherals[peripheralID] {
            connectOrSubscribe(peripheral, manager: manager)
        } else if manager.state == .poweredOn {
            manager.scanForPeripherals(withServices: [serviceUUID], options: nil)
        }
    }

    public func stopStreaming() {
        if let trailing = reassembler.flush() {
            deliverReassembledFrame(trailing)
        }
        if let activePeripheral, let audioDataChar, activePeripheral.state == .connected {
            activePeripheral.setNotifyValue(false, for: audioDataChar)
        }
        if let activePeripheral {
            central?.cancelPeripheralConnection(activePeripheral)
        }
        activePeripheral = nil
        audioDataChar = nil
        codecTypeChar = nil
        pendingTargetID = nil
        isStreaming = false
        onAudio = nil
        onStateError = nil
    }

    private func refreshSystemConnectedOmiPeripherals(_ manager: CBCentralManager) {
        guard manager.state == .poweredOn else { return }
        let retrieved = manager.retrieveConnectedPeripherals(withServices: [serviceUUID])
        for p in retrieved {
            recordDiscovered(p, rssi: -55)
        }
    }

    private func recordDiscovered(_ peripheral: CBPeripheral, rssi: Int) {
        peripherals[peripheral.identifier] = peripheral
        let name = peripheral.name?.trimmingCharacters(in: .whitespacesAndNewlines)
        let displayName = (name?.isEmpty == false) ? name! : "Omi 蓝牙麦"
        let item = DiscoveredDevice(
            id: peripheral.identifier,
            name: displayName,
            rssi: rssi,
            isConnected: peripheral.state == .connected
        )
        if let idx = discoveredDevices.firstIndex(where: { $0.id == item.id }) {
            discoveredDevices[idx] = item
        } else {
            discoveredDevices.append(item)
        }
        onDevicesChanged?(discoveredDevices)
    }

    private func connectOrSubscribe(_ peripheral: CBPeripheral, manager: CBCentralManager) {
        activePeripheral = peripheral
        peripheral.delegate = self
        if peripheral.state == .connected {
            peripheral.discoverServices([serviceUUID])
        } else {
            manager.connect(peripheral, options: nil)
        }
    }

    // MARK: CBCentralManagerDelegate

    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            refreshSystemConnectedOmiPeripherals(central)
            if let target = pendingTargetID, let p = peripherals[target] {
                connectOrSubscribe(p, manager: central)
            } else {
                central.scanForPeripherals(withServices: [serviceUUID], options: nil)
            }
        }
    }

    public func centralManager(_ central: CBCentralManager,
                               didDiscover peripheral: CBPeripheral,
                               advertisementData: [String: Any],
                               rssi RSSI: NSNumber) {
        recordDiscovered(peripheral, rssi: RSSI.intValue)
        if pendingTargetID == peripheral.identifier {
            central.stopScan()
            connectOrSubscribe(peripheral, manager: central)
        }
    }

    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        recordDiscovered(peripheral, rssi: -50)
        peripheral.delegate = self
        peripheral.discoverServices([serviceUUID])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if peripheral.identifier == activePeripheral?.identifier {
            isStreaming = false
            onStateError?("连接 BLE 音频设备失败：\(error?.localizedDescription ?? "未知错误")")
        }
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        recordDiscovered(peripheral, rssi: -90)
        if peripheral.identifier == activePeripheral?.identifier && isStreaming {
            isStreaming = false
            onStateError?("BLE 音频设备已断开")
        }
    }

    // MARK: CBPeripheralDelegate

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil,
              let service = peripheral.services?.first(where: { $0.uuid == serviceUUID }) else {
            onStateError?("设备未提供 Omi BLE Audio 服务")
            return
        }
        peripheral.discoverCharacteristics([audioDataUUID, codecTypeUUID], for: service)
    }

    public func peripheral(_ peripheral: CBPeripheral,
                           didDiscoverCharacteristicsFor service: CBService,
                           error: Error?) {
        guard error == nil, let chars = service.characteristics else {
            onStateError?("读取 BLE 音频特征失败")
            return
        }
        audioDataChar = chars.first(where: { $0.uuid == audioDataUUID })
        codecTypeChar = chars.first(where: { $0.uuid == codecTypeUUID })
        if let codecTypeChar {
            peripheral.readValue(for: codecTypeChar)
        } else if let audioDataChar {
            isStreaming = true
            peripheral.setNotifyValue(true, for: audioDataChar)
        } else {
            onStateError?("缺少 Audio Data (19B10001) 特征")
        }
    }

    public func peripheral(_ peripheral: CBPeripheral,
                           didUpdateValueFor characteristic: CBCharacteristic,
                           error: Error?) {
        guard error == nil, let data = characteristic.value else { return }
        if characteristic.uuid == codecTypeUUID {
            if let rawByte = data.first, let parsed = OmiBLEAudioCodec(rawValue: rawByte) {
                codec = parsed
            }
            if let audioDataChar {
                isStreaming = true
                peripheral.setNotifyValue(true, for: audioDataChar)
            }
            return
        }
        if characteristic.uuid == audioDataUUID {
            if let frame = reassembler.ingest(data) {
                deliverReassembledFrame(frame)
            }
        }
    }

    private func deliverReassembledFrame(_ frame: Data) {
        switch codec {
        case .opus:
            onAudio?(OpenDeviceLANAudioStreamClient.AudioDelivery(opusPackets: [frame], pcm16LE: nil))
        case .pcm16, .pcm8:
            #if canImport(AVFoundation)
            let floats = MeetingPCMConverter.pcm16ToFloat16k(frame, sampleRate: codec.sampleRate, channels: 1, bigEndian: false)
            let packets = opusEncoder?.encode(samples: floats) ?? []
            let pcm16 = MeetingPCMConverter.floatToPCM16LE(floats)
            if !packets.isEmpty || !pcm16.isEmpty {
                onAudio?(OpenDeviceLANAudioStreamClient.AudioDelivery(opusPackets: packets, pcm16LE: pcm16))
            }
            #endif
        case .mulaw16, .mulaw8:
            #if canImport(AVFoundation)
            let floats = MeetingPCMConverter.muLawToFloat16k(frame, sampleRate: codec.sampleRate)
            let packets = opusEncoder?.encode(samples: floats) ?? []
            let pcm16 = MeetingPCMConverter.floatToPCM16LE(floats)
            if !packets.isEmpty || !pcm16.isEmpty {
                onAudio?(OpenDeviceLANAudioStreamClient.AudioDelivery(opusPackets: packets, pcm16LE: pcm16))
            }
            #endif
        }
    }
}
#endif
