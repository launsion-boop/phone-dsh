// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Real-time Volcengine SeedASR 2.0 SAUC v3 WebSocket
// streaming client (`api/v3/sauc/bigmodel_async`), incrementally wrapping raw
// 60 ms Opus packets into RFC 7845 Ogg Opus pages and emitting live partial +
// committed utterances.

import Foundation
#if canImport(AVFoundation)
import AVFoundation
#endif

public struct VolcengineStreamingUtterance: Equatable, Sendable, Identifiable {
    public var id: String { "\(startMs)-\(endMs)-\(text.prefix(16))" }
    public var text: String
    public var startMs: UInt64
    public var endMs: UInt64
    public var definite: Bool
    public var speaker: String?

    public init(text: String, startMs: UInt64, endMs: UInt64, definite: Bool, speaker: String? = nil) {
        self.text = text
        self.startMs = startMs
        self.endMs = endMs
        self.definite = definite
        self.speaker = speaker
    }
}

public struct VolcengineStreamingUpdate: Equatable, Sendable {
    public var partialText: String
    public var committedUtterances: [VolcengineStreamingUtterance]
    public var fullText: String
    public var isFinal: Bool

    public init(partialText: String,
                committedUtterances: [VolcengineStreamingUtterance],
                fullText: String,
                isFinal: Bool) {
        self.partialText = partialText
        self.committedUtterances = committedUtterances
        self.fullText = fullText
        self.isFinal = isFinal
    }
}

public struct VolcengineStreamingConfiguration: Equatable, Sendable {
    public var endpointURL: URL
    public var apiKey: String
    public var resourceID: String
    public var language: String?
    public var sampleRate: Int
    public var channels: Int
    public var packetsPerFlush: Int

    public init(endpointURL: URL,
                apiKey: String,
                resourceID: String = "volc.seedasr.sauc.duration",
                language: String? = "zh",
                sampleRate: Int = 16_000,
                channels: Int = 1,
                packetsPerFlush: Int = 3) {
        self.endpointURL = endpointURL
        self.apiKey = apiKey
        self.resourceID = resourceID
        self.language = language
        self.sampleRate = sampleRate
        self.channels = channels
        self.packetsPerFlush = max(1, packetsPerFlush)
    }

    /// Derives a SAUC v3 streaming configuration from an existing Volcengine ASR HTTP config.
    public static func from(baseURL: URL,
                            apiKey: String,
                            model: String,
                            language: String? = "zh") -> VolcengineStreamingConfiguration? {
        let trimmedKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedKey.isEmpty,
              WhisperMeetingASRClient.isVolcengineBigModel(baseURL: baseURL, model: model),
              let wsURL = streamingEndpointURL(from: baseURL) else {
            return nil
        }
        return VolcengineStreamingConfiguration(
            endpointURL: wsURL,
            apiKey: trimmedKey,
            resourceID: streamingResourceID(from: model),
            language: language
        )
    }

    public static func streamingEndpointURL(from baseURL: URL) -> URL? {
        guard var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false) else {
            return nil
        }
        switch components.scheme?.lowercased() {
        case "https", "wss": components.scheme = "wss"
        case "http", "ws": components.scheme = "ws"
        default: components.scheme = "wss"
        }
        if !components.path.lowercased().contains("/sauc/") {
            components.path = "/api/v3/sauc/bigmodel_async"
        }
        components.query = nil
        components.fragment = nil
        return components.url
    }

    public static func streamingResourceID(from model: String) -> String {
        let lower = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.contains(".sauc.") {
            return model.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if lower.hasPrefix("volc.bigasr.") {
            return "volc.bigasr.sauc.duration"
        }
        return "volc.seedasr.sauc.duration"
    }
}

/// Binary wire codec for Volcengine SAUC v3 WebSocket frames (4-byte header + big-endian length).
public enum VolcengineSAUCWire {
    public static let msgFullClientRequest: UInt8 = 0x1
    public static let msgAudioOnlyRequest: UInt8 = 0x2
    public static let msgFullServerResponse: UInt8 = 0x9
    public static let msgErrorResponse: UInt8 = 0xF

    public static let flagNoSequence: UInt8 = 0x0
    public static let flagPosSequence: UInt8 = 0x1
    public static let flagNegNoSequence: UInt8 = 0x2
    public static let flagNegWithSequence: UInt8 = 0x3

    public static let serNone: UInt8 = 0x0
    public static let serJSON: UInt8 = 0x1

    public static let compNone: UInt8 = 0x0

    public enum ParsedServerFrame: Equatable, Sendable {
        case response(update: VolcengineStreamingUpdate, rawLogID: String?)
        case error(code: UInt32, message: String)
        case ignored
    }

    public static func packFrame(msgType: UInt8,
                                 flags: UInt8,
                                 serialization: UInt8,
                                 compression: UInt8 = compNone,
                                 payload: Data) -> Data {
        var data = Data(capacity: 8 + payload.count)
        data.append(0x11) // version=1, header_size=1 (4 bytes)
        data.append(((msgType & 0x0F) << 4) | (flags & 0x0F))
        data.append(((serialization & 0x0F) << 4) | (compression & 0x0F))
        data.append(0x00)
        var lengthBE = UInt32(payload.count).bigEndian
        Swift.withUnsafeBytes(of: &lengthBE) { data.append(contentsOf: $0) }
        data.append(payload)
        return data
    }

    public static func packFullClientRequest(config: VolcengineStreamingConfiguration,
                                             useRawPCM: Bool = false) throws -> Data {
        var audioObj: [String: Any] = [
            "format": useRawPCM ? "pcm" : "ogg",
            "codec": useRawPCM ? "raw" : "opus",
            "rate": config.sampleRate,
            "bits": 16,
            "channel": config.channels,
        ]
        if let lang = config.language?.trimmingCharacters(in: .whitespacesAndNewlines), !lang.isEmpty {
            let lower = lang.lowercased()
            audioObj["language"] = (lower == "zh" || lower == "chinese") ? "zh-CN" : lang
        }
        let bodyObj: [String: Any] = [
            "user": ["uid": "phone-dsh"],
            "audio": audioObj,
            "request": [
                "model_name": "bigmodel",
                "enable_itn": true,
                "enable_punc": true,
                "enable_ddc": true,
                "enable_nonstream": true,
                "show_utterances": true,
                "end_window_size": 800,
                "force_to_speech_time": 1000,
            ],
        ]
        let json = try JSONSerialization.data(withJSONObject: bodyObj, options: [])
        return packFrame(
            msgType: msgFullClientRequest,
            flags: flagNoSequence,
            serialization: serJSON,
            compression: compNone,
            payload: json
        )
    }

    public static func packAudioFrame(_ oggChunk: Data, isLast: Bool) -> Data {
        packFrame(
            msgType: msgAudioOnlyRequest,
            flags: isLast ? flagNegNoSequence : flagNoSequence,
            serialization: serNone,
            compression: compNone,
            payload: oggChunk
        )
    }

    public static func parseServerFrame(_ data: Data) -> ParsedServerFrame {
        guard data.count >= 8 else { return .ignored }
        let b0 = data[data.startIndex]
        let b1 = data[data.startIndex + 1]
        let headerBytes = Int(b0 & 0x0F) * 4
        let msgType = (b1 >> 4) & 0x0F
        let flags = b1 & 0x0F
        guard headerBytes >= 4, data.count >= headerBytes + 4 else { return .ignored }

        var offset = data.startIndex + headerBytes
        if msgType == msgErrorResponse {
            guard offset + 8 <= data.endIndex else { return .error(code: 0, message: "truncated error") }
            let code = readUInt32BE(data, at: offset)
            let len = Int(readUInt32BE(data, at: offset + 4))
            offset += 8
            let end = min(data.endIndex, offset + max(0, len))
            let msg = String(decoding: data[offset..<end], as: UTF8.self)
            return .error(code: code, message: msg)
        }

        guard msgType == msgFullServerResponse else { return .ignored }

        // Sequence number is present when bit 0 is set (`flags == 1` or `flags == 3`).
        if (flags & 0x01) != 0 {
            guard offset + 4 <= data.endIndex else { return .ignored }
            offset += 4
        }
        guard offset + 4 <= data.endIndex else { return .ignored }
        let payloadLen = Int(readUInt32BE(data, at: offset))
        offset += 4
        guard payloadLen > 0, offset + payloadLen <= data.endIndex else { return .ignored }

        let payload = data[offset..<(offset + payloadLen)]
        guard let root = try? JSONSerialization.jsonObject(with: Data(payload)) as? [String: Any] else {
            return .ignored
        }
        let result = (root["result"] as? [String: Any]) ?? [:]
        let additions = result["additions"] as? [String: Any]
        let logID = additions?["log_id"] as? String
        let fullText = ((result["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        var committed: [VolcengineStreamingUtterance] = []
        var latestPartial = ""
        if let rawUtterances = result["utterances"] as? [[String: Any]] {
            for item in rawUtterances {
                let text = ((item["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { continue }
                let startMs = UInt64(max(0, (item["start_time"] as? NSNumber)?.int64Value ?? 0))
                let endMs = max(startMs, UInt64(max(0, (item["end_time"] as? NSNumber)?.int64Value ?? Int64(startMs))))
                let definite = (item["definite"] as? Bool) ?? false
                let itemAdd = item["additions"] as? [String: Any]
                let rawSpeaker = (itemAdd?["speaker"] as? String)
                    ?? (itemAdd?["speaker"] as? NSNumber)?.stringValue
                    ?? (item["speaker"] as? String)
                let speaker = rawSpeaker?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty.map { s in
                    s.lowercased().hasPrefix("speaker") ? s : "Speaker \(s)"
                }
                let utt = VolcengineStreamingUtterance(
                    text: text,
                    startMs: startMs,
                    endMs: endMs,
                    definite: definite,
                    speaker: speaker
                )
                if definite {
                    committed.append(utt)
                } else {
                    latestPartial = text
                }
            }
        } else if !fullText.isEmpty {
            latestPartial = fullText
        }

        let isFinal = (flags & 0x02) != 0
        if isFinal && !latestPartial.isEmpty {
            committed.append(VolcengineStreamingUtterance(
                text: latestPartial,
                startMs: 0,
                endMs: 0,
                definite: true
            ))
            latestPartial = ""
        }

        return .response(
            update: VolcengineStreamingUpdate(
                partialText: latestPartial,
                committedUtterances: committed,
                fullText: fullText,
                isFinal: isFinal
            ),
            rawLogID: logID
        )
    }

    private static func readUInt32BE(_ data: Data, at index: Data.Index) -> UInt32 {
        let b0 = UInt32(data[index]) << 24
        let b1 = UInt32(data[index + 1]) << 16
        let b2 = UInt32(data[index + 2]) << 8
        let b3 = UInt32(data[index + 3])
        return b0 | b1 | b2 | b3
    }
}

private extension String {
    var nilIfEmpty: String? { isEmpty ? nil : self }
}

/// Real-time Opus-to-PCM16 decoder with 105 Hz high-pass filter, adaptive room noise-floor
/// tracker + soft noise gate (360 ms hangover), and far-field adaptive software AGC + tanh
/// soft limiter.
/// - Tracks ambient room noise floor (`~ -67..-70 dBFS`) and attenuates pure silence/hiss
///   so Volcengine ASR never hallucinates on boosted room noise;
/// - Boosts real speech (`> +5.6 dB` SNR above noise floor) up to `+40 dB` toward `-18 dBFS`
///   so both close and 2-3 m far-field voices transcribe crisply without clipping.
#if canImport(AVFoundation)
private final class StreamingOpusAGCDecoder {
    private var inFormat: AVAudioFormat
    private let outFormat: AVAudioFormat
    private var converter: AVAudioConverter
    private var configuredFrameSamples48k: UInt32
    private let channels: UInt32
    private let baselineGain: Float = powf(10.0, 28.0 / 20.0) // +28 dB standby sensitivity
    private var currentGain: Float = powf(10.0, 28.0 / 20.0)
    private let targetRMS: Float = powf(10.0, -17.0 / 20.0)   // Target -17 dBFS
    private let maxGain: Float = powf(10.0, 40.0 / 20.0)      // Max +40 dB on real speech
    // 6-second sliding window (~100 x 60 ms frames) minimum-statistics noise floor estimator.
    // Immune to upward ratcheting during long multi-minute meetings.
    private var rmsHistory: [Float] = []
    private var rmsCursor = 0
    private let rmsWindowSize = 100
    private var noiseFloorRMS: Float = 0.00040                // ~ -68 dBFS
    private let minNoiseFloor: Float = 0.00022                // -73 dBFS clamp
    private let maxNoiseFloor: Float = 0.00100                // -60 dBFS hard ceiling
    private var hangoverFrames = 0                            // 7 x 60 ms = 420 ms tail hold
    private var gateGain: Float = 0.25
    private let hpfAlpha: Float = 0.96                        // ~105 Hz 1st-order HPF @ 16 kHz
    private var hpfPrevX: Float = 0
    private var hpfPrevY: Float = 0
    private let tanhNorm: Float = tanhf(1.15)

    init?(sampleRate: Int = 16_000, channels: Int = 1) {
        var inDesc = AudioStreamBasicDescription(
            mSampleRate: 48_000,
            mFormatID: kAudioFormatOpus,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: 2_880,
            mBytesPerFrame: 0,
            mChannelsPerFrame: UInt32(max(1, channels)),
            mBitsPerChannel: 0,
            mReserved: 0
        )
        guard let inputFmt = AVAudioFormat(streamDescription: &inDesc),
              let outputFmt = AVAudioFormat(
                  commonFormat: .pcmFormatFloat32,
                  sampleRate: Double(max(8_000, sampleRate)),
                  channels: AVAudioChannelCount(max(1, channels)),
                  interleaved: false
              ),
              let conv = AVAudioConverter(from: inputFmt, to: outputFmt) else {
            return nil
        }
        self.inFormat = inputFmt
        self.outFormat = outputFmt
        self.converter = conv
        self.configuredFrameSamples48k = 2_880
        self.channels = UInt32(max(1, channels))
    }

    func decodeAndBoost(_ opusPacket: Data) -> Data? {
        guard !opusPacket.isEmpty else { return nil }
        if let pktSamples = MeetingOpusPacket.sampleCount48k(opusPacket),
           UInt32(pktSamples) != configuredFrameSamples48k {
            var newDesc = AudioStreamBasicDescription(
                mSampleRate: 48_000,
                mFormatID: kAudioFormatOpus,
                mFormatFlags: 0,
                mBytesPerPacket: 0,
                mFramesPerPacket: UInt32(pktSamples),
                mBytesPerFrame: 0,
                mChannelsPerFrame: channels,
                mBitsPerChannel: 0,
                mReserved: 0
            )
            if let newIn = AVAudioFormat(streamDescription: &newDesc),
               let newConv = AVAudioConverter(from: newIn, to: outFormat) {
                self.inFormat = newIn
                self.converter = newConv
                self.configuredFrameSamples48k = UInt32(pktSamples)
            }
        }
        let maxPktSize = max(256, opusPacket.count)
        let inBuf = AVAudioCompressedBuffer(format: inFormat, packetCapacity: 1, maximumPacketSize: maxPktSize)
        opusPacket.withUnsafeBytes { rawPtr in
            if let base = rawPtr.baseAddress {
                memcpy(inBuf.data, base, opusPacket.count)
            }
        }
        inBuf.byteLength = UInt32(opusPacket.count)
        inBuf.packetCount = 1
        inBuf.packetDescriptions?[0] = AudioStreamPacketDescription(
            mStartOffset: 0,
            mVariableFramesInPacket: 0,
            mDataByteSize: UInt32(opusPacket.count)
        )

        let outBuf = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: 1_920)!
        var consumed = false
        var convErr: NSError?
        _ = converter.convert(to: outBuf, error: &convErr) { _, outStatus in
            if consumed {
                outStatus.pointee = .noDataNow
                return nil
            }
            consumed = true
            outStatus.pointee = .haveData
            return inBuf
        }
        guard convErr == nil,
              outBuf.frameLength > 0,
              let channel = outBuf.floatChannelData?[0] else {
            return nil
        }

        let count = Int(outBuf.frameLength)
        var filtered = [Float](repeating: 0, count: count)
        var sumSq: Float = 0
        for i in 0..<count {
            let x = channel[i]
            var y = hpfAlpha * (hpfPrevY + x - hpfPrevX)
            if !y.isFinite { y = 0 }
            hpfPrevX = x
            hpfPrevY = y
            filtered[i] = y
            sumSq += y * y
        }
        let rms = sqrtf(sumSq / Float(count))

        // Update 6-second sliding-window 15th-percentile noise floor (bounded, never ratchets up).
        if rmsHistory.count < rmsWindowSize {
            rmsHistory.append(rms)
        } else {
            rmsHistory[rmsCursor] = rms
            rmsCursor = (rmsCursor + 1) % rmsWindowSize
        }
        if rmsHistory.count >= 8 {
            let sorted = rmsHistory.sorted()
            let p15 = sorted[max(0, (sorted.count * 15) / 100)]
            let clampedFloor = min(maxNoiseFloor, max(minNoiseFloor, p15))
            noiseFloorRMS = noiseFloorRMS * 0.85 + clampedFloor * 0.15
        }
        let floorRef = min(maxNoiseFloor, max(minNoiseFloor, noiseFloorRMS))
        let isSpeech = rms > floorRef * 1.55 // ~ +3.8 dB SNR above true ambient floor

        if isSpeech {
            hangoverFrames = 7 // 420 ms tail hold
            let desired = min(maxGain, max(1.0, targetRMS / rms))
            let alpha: Float = desired < currentGain ? 0.45 : 0.28
            currentGain = currentGain * (1.0 - alpha) + desired * alpha
        } else if hangoverFrames > 0 {
            hangoverFrames -= 1
        } else {
            // Gently relax standby gain back toward +28 dB during silence so a loud close burst
            // never leaves the next far-field speaker stuck at low sensitivity.
            currentGain = currentGain * 0.94 + baselineGain * 0.06
        }

        // Soft noise gate: keeps room hiss quiet while letting soft speech onsets through cleanly.
        let targetGate: Float = (isSpeech || hangoverFrames > 0) ? 1.0 : 0.20
        gateGain = gateGain * 0.6 + targetGate * 0.4
        let effectiveGain = currentGain * gateGain

        var pcm16 = Data(capacity: count * 2)
        for i in 0..<count {
            let boosted = filtered[i] * effectiveGain
            let limited = tanhf(boosted * 1.15) / tanhNorm
            let clamped = max(-1.0, min(1.0, limited))
            var sample = Int16(clamped * 32_767.0).littleEndian
            Swift.withUnsafeBytes(of: &sample) { pcm16.append(contentsOf: $0) }
        }
        return pcm16
    }

    /// Decodes all Opus packets from an Ogg Opus container into raw 16 kHz mono Float32 samples
    /// without applying real-time noise-gated AGC (for offline two-pass broadcast leveling).
    static func decodeOggOpusToFloat16k(_ oggData: Data) -> [Float]? {
        guard let stream = try? MeetingOggOpusDemuxer.parse(oggData),
              !stream.packets.isEmpty else {
            return nil
        }
        let firstFrameSamples = UInt32(MeetingOpusPacket.sampleCount48k(stream.packets[0]) ?? 2_880)
        var inDesc = AudioStreamBasicDescription(
            mSampleRate: 48_000,
            mFormatID: kAudioFormatOpus,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: firstFrameSamples,
            mBytesPerFrame: 0,
            mChannelsPerFrame: 1,
            mBitsPerChannel: 0,
            mReserved: 0
        )
        guard let inFormat = AVAudioFormat(streamDescription: &inDesc),
              let outFormat = AVAudioFormat(
                commonFormat: .pcmFormatFloat32,
                sampleRate: 16_000,
                channels: 1,
                interleaved: false
              ),
              let converter = AVAudioConverter(from: inFormat, to: outFormat) else {
            return nil
        }

        var samples: [Float] = []
        samples.reserveCapacity(stream.packets.count * 960)
        for packet in stream.packets {
            guard !packet.isEmpty else { continue }
            let inBuf = AVAudioCompressedBuffer(
                format: inFormat,
                packetCapacity: 1,
                maximumPacketSize: max(256, packet.count)
            )
            packet.withUnsafeBytes { raw in
                if let base = raw.baseAddress {
                    memcpy(inBuf.data, base, packet.count)
                }
            }
            inBuf.byteLength = UInt32(packet.count)
            inBuf.packetCount = 1
            inBuf.packetDescriptions?[0] = AudioStreamPacketDescription(
                mStartOffset: 0,
                mVariableFramesInPacket: 0,
                mDataByteSize: UInt32(packet.count)
            )
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: 1_920) else {
                continue
            }
            var consumed = false
            var convErr: NSError?
            _ = converter.convert(to: outBuf, error: &convErr) { _, outStatus in
                if consumed {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                consumed = true
                outStatus.pointee = .haveData
                return inBuf
            }
            if convErr == nil,
               outBuf.frameLength > 0,
               let channel = outBuf.floatChannelData?[0] {
                samples.append(contentsOf: UnsafeBufferPointer(start: channel, count: Int(outBuf.frameLength)))
            }
        }
        return samples.isEmpty ? nil : samples
    }

    /// Re-encodes already-leveled 16 kHz mono Float32 samples to a compact 32 kbps Ogg Opus
    /// container (with `outputGainQ78 = 0`) so meetings longer than ~25 minutes still receive
    /// full offline far-field dynamic leveling in a single ASR request without exceeding payload caps.
    static func encodeFloat16kToOggOpus(_ samples: [Float], bitRate: Int = 32_000) -> Data? {
        guard !samples.isEmpty else { return nil }
        guard let inFormat = AVAudioFormat(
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
            mFramesPerPacket: 960, // 20 ms Opus frames at 48 kHz
            mBytesPerFrame: 0,
            mChannelsPerFrame: 1,
            mBitsPerChannel: 0,
            mReserved: 0
        )
        guard let opusFormat = AVAudioFormat(streamDescription: &opusDesc),
              let converter = AVAudioConverter(from: inFormat, to: opusFormat) else {
            return nil
        }
        converter.bitRate = bitRate

        var packets: [Data] = []
        packets.reserveCapacity(max(16, samples.count / 320))
        var cursor = 0
        let chunkFrames = 3_200 // 200 ms of 16 kHz audio
        while cursor < samples.count {
            let outBuf = AVAudioCompressedBuffer(
                format: opusFormat,
                packetCapacity: 16,
                maximumPacketSize: 1_024
            )
            var convErr: NSError?
            let status = converter.convert(to: outBuf, error: &convErr) { _, outStatus in
                if cursor >= samples.count {
                    outStatus.pointee = .endOfStream
                    return nil
                }
                let count = min(chunkFrames, samples.count - cursor)
                guard let pcmBuf = AVAudioPCMBuffer(pcmFormat: inFormat, frameCapacity: AVAudioFrameCount(count)),
                      let ch = pcmBuf.floatChannelData?[0] else {
                    outStatus.pointee = .endOfStream
                    return nil
                }
                pcmBuf.frameLength = AVAudioFrameCount(count)
                _ = samples.withUnsafeBufferPointer { src in
                    memcpy(ch, src.baseAddress!.advanced(by: cursor), count * MemoryLayout<Float>.size)
                }
                cursor += count
                outStatus.pointee = .haveData
                return pcmBuf
            }
            if convErr != nil {
                return nil
            }
            if outBuf.packetCount > 0, let descs = outBuf.packetDescriptions {
                let base = outBuf.data
                for i in 0..<Int(outBuf.packetCount) {
                    let desc = descs[i]
                    let size = Int(desc.mDataByteSize)
                    if size > 0 {
                        packets.append(Data(bytes: base.advanced(by: Int(desc.mStartOffset)), count: size))
                    }
                }
            }
            if status == .endOfStream { break }
        }
        guard !packets.isEmpty else { return nil }

        let options = MeetingOggOpusOptions(
            inputSampleRate: 16_000,
            channels: 1,
            frameMilliseconds: 20,
            outputGainQ78: 0
        )
        var encoder = MeetingOggPageEncoder(serial: options.serialNumber)
        var ogg = Data()
        for page in encoder.appendPacket(MeetingOpusHeaders.opusHead(options: options), granule: 0, flushAfter: true) {
            ogg.append(page)
        }
        for page in encoder.appendPacket(MeetingOpusHeaders.opusTags(options: options), granule: 0, flushAfter: true) {
            ogg.append(page)
        }
        var granule: UInt64 = UInt64(options.preSkip)
        var pagePackets = 0
        for (idx, packet) in packets.enumerated() {
            let step = UInt64(MeetingOpusPacket.sampleCount48k(packet) ?? 960)
            granule &+= step
            pagePackets += 1
            let isLast = (idx == packets.count - 1)
            let shouldFlush = isLast || pagePackets >= 50 // ~1 s per Ogg page
            for page in encoder.appendPacket(packet, granule: granule, flushAfter: shouldFlush, endOfStream: isLast) {
                ogg.append(page)
            }
            if shouldFlush {
                pagePackets = 0
            }
        }
        return ogg.isEmpty ? nil : ogg
    }

    /// Batch-decodes an Ogg Opus chunk into a 16 kHz mono 16-bit WAV container using the
    /// offline zero-phase broadcast far-field leveler (no harsh noise-gate chopping or
    /// syllable pumping) so post-recording ASR & local playback hear both close and distant
    /// speakers clearly without consonant distortion.
    static func boostOggOpusToWav(_ oggData: Data, maxOutputBytes: Int = 48 * 1024 * 1024) -> Data? {
        guard let stream = try? MeetingOggOpusDemuxer.parse(oggData),
              !stream.packets.isEmpty else {
            return nil
        }
        let estimatedPCMBytes = stream.packets.count * 960 * 2
        guard estimatedPCMBytes + 44 <= maxOutputBytes,
              let raw = decodeOggOpusToFloat16k(oggData) else {
            return nil
        }
        let leveled = MeetingFarFieldAudioBoost.levelFloat16kSamples(raw)
        let pcm = encodeFloatAsPCM16(leveled)
        guard !pcm.isEmpty, pcm.count + 44 <= maxOutputBytes else { return nil }
        return wrapPCM16AsWAV(pcm, sampleRate: 16_000, channels: 1)
    }

    /// Offline far-field enhancement for ASR uploads of ANY meeting duration:
    /// - Under `maxWavBytes` (default 48 MB ≈ 25 min): returns lossless 16 kHz PCM16 WAV.
    /// - Over `maxWavBytes` (> 25 min): re-encodes the leveled 16 kHz PCM to 32 kbps Ogg Opus
    ///   (~0.26 MB/min) so long meetings still receive full far-field leveling in one request.
    static func boostOggOpusForASR(_ oggData: Data, maxWavBytes: Int = 48 * 1024 * 1024) -> (data: Data, format: String)? {
        guard let raw = decodeOggOpusToFloat16k(oggData) else {
            return nil
        }
        let leveled = MeetingFarFieldAudioBoost.levelFloat16kSamples(raw)
        let pcmBytes = leveled.count * 2
        if pcmBytes + 44 <= maxWavBytes {
            let pcm = encodeFloatAsPCM16(leveled)
            guard !pcm.isEmpty else { return nil }
            return (wrapPCM16AsWAV(pcm, sampleRate: 16_000, channels: 1), "wav")
        }
        if let ogg = encodeFloat16kToOggOpus(leveled) {
            return (ogg, "ogg")
        }
        return nil
    }

    private static func encodeFloatAsPCM16(_ samples: [Float]) -> Data {
        var pcm = Data(capacity: samples.count * 2)
        for v in samples {
            var sample = Int16(max(-1.0, min(1.0, v)) * 32_767.0).littleEndian
            Swift.withUnsafeBytes(of: &sample) { pcm.append(contentsOf: $0) }
        }
        return pcm
    }

    private static func wrapPCM16AsWAV(_ pcm: Data, sampleRate: UInt32, channels: UInt16) -> Data {
        let byteRate = sampleRate * UInt32(channels) * 2
        let blockAlign = channels * 2
        let dataSize = UInt32(clamping: pcm.count)
        let riffSize = dataSize &+ 36
        var wav = Data(capacity: 44 + pcm.count)
        wav.append(contentsOf: "RIFF".utf8)
        var leRiff = riffSize.littleEndian
        Swift.withUnsafeBytes(of: &leRiff) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: "WAVEfmt ".utf8)
        var fmtLen = UInt32(16).littleEndian
        Swift.withUnsafeBytes(of: &fmtLen) { wav.append(contentsOf: $0) }
        var audioFmt = UInt16(1).littleEndian // PCM
        Swift.withUnsafeBytes(of: &audioFmt) { wav.append(contentsOf: $0) }
        var leCh = channels.littleEndian
        Swift.withUnsafeBytes(of: &leCh) { wav.append(contentsOf: $0) }
        var leSR = sampleRate.littleEndian
        Swift.withUnsafeBytes(of: &leSR) { wav.append(contentsOf: $0) }
        var leBR = byteRate.littleEndian
        Swift.withUnsafeBytes(of: &leBR) { wav.append(contentsOf: $0) }
        var leBA = blockAlign.littleEndian
        Swift.withUnsafeBytes(of: &leBA) { wav.append(contentsOf: $0) }
        var bits = UInt16(16).littleEndian
        Swift.withUnsafeBytes(of: &bits) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: "data".utf8)
        var leData = dataSize.littleEndian
        Swift.withUnsafeBytes(of: &leData) { wav.append(contentsOf: $0) }
        wav.append(pcm)
        return wav
    }
}
#endif

/// Exposes offline zero-phase far-field broadcast leveling for Flash ASR and playback.
public enum MeetingFarFieldAudioBoost {
    /// Default lossless WAV ceiling (48 MB ≈ 25 minutes of 16 kHz mono PCM16; ~64 MB Base64).
    /// Recordings longer than this transparently re-encode leveled audio to 32 kbps Ogg Opus.
    public static let defaultMaxWavBytes = 48 * 1024 * 1024

    public static func boostOggOpusToWavIfEligible(_ oggData: Data,
                                                   maxOutputBytes: Int = defaultMaxWavBytes) -> Data? {
        #if canImport(AVFoundation)
        return StreamingOpusAGCDecoder.boostOggOpusToWav(oggData, maxOutputBytes: maxOutputBytes)
        #else
        return nil
        #endif
    }

    public static func boostOggOpusForASR(_ oggData: Data,
                                          maxWavBytes: Int = defaultMaxWavBytes) -> (data: Data, format: String)? {
        #if canImport(AVFoundation)
        return StreamingOpusAGCDecoder.boostOggOpusForASR(oggData, maxWavBytes: maxWavBytes)
        #else
        return nil
        #endif
    }

    /// Offline zero-phase broadcast leveler for 16 kHz mono Float32 speech:
    /// 1. 2nd-order Butterworth high-pass filter at 140 Hz (strips HVAC/desk rumble).
    /// 2. 250 ms block RMS analysis with global 15th-percentile ambient noise floor.
    /// 3. ±2.5 s sliding 90th-percentile local speech tracking targeting -20 dBFS
    ///    (up to +36 dB on speech, ambient floor capped at -32 dBFS during quiet spans).
    /// 4. 2-pass zero-phase 1.5 s gain smoothing (zero syllable pumping / consonant chopping).
    /// 5. Linear pass-through up to 0.85 (-1.4 dBFS) with soft-knee ceiling above 0.85.
    public static func levelFloat16kSamples(_ samples: [Float],
                                            targetRMSDB: Float = -20.0,
                                            minGainDB: Float = 0.0,
                                            maxGainDB: Float = 36.0,
                                            maxQuietFloorDB: Float = -32.0) -> [Float] {
        guard !samples.isEmpty else { return [] }

        // Pass 1: 2nd-order Butterworth HPF at 140 Hz (fs = 16 kHz)
        let fs = 16_000.0
        let f0 = 140.0
        let w0 = 2.0 * Double.pi * f0 / fs
        let cosw0 = cos(w0)
        let sinw0 = sin(w0)
        let alpha = sinw0 / (2.0 * 0.70710678)
        let a0 = 1.0 + alpha
        let b0 = Float(((1.0 + cosw0) / 2.0) / a0)
        let b1 = Float((-(1.0 + cosw0)) / a0)
        let b2 = b0
        let a1 = Float((-2.0 * cosw0) / a0)
        let a2 = Float((1.0 - alpha) / a0)

        var filtered = [Float](repeating: 0, count: samples.count)
        var x1: Float = 0
        var x2: Float = 0
        var y1: Float = 0
        var y2: Float = 0
        for i in 0..<samples.count {
            let x0 = samples[i]
            let y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0.isFinite ? y0 : 0
            filtered[i] = y1
        }

        // Pass 2: 250 ms block RMS & global 15th-percentile ambient floor
        let blockSize = 4_000
        let blockCount = (filtered.count + blockSize - 1) / blockSize
        var blockRMS = [Float](repeating: 0, count: blockCount)
        for b in 0..<blockCount {
            let start = b * blockSize
            let end = min(filtered.count, start + blockSize)
            var sumSq: Float = 0
            for i in start..<end {
                sumSq += filtered[i] * filtered[i]
            }
            blockRMS[b] = sqrtf(sumSq / Float(max(1, end - start)))
        }

        let sortedAll = blockRMS.sorted()
        let globalFloor = max(1e-5, sortedAll[(sortedAll.count * 15) / 100])
        let targetRMS = powf(10.0, targetRMSDB / 20.0)
        let minGain = powf(10.0, minGainDB / 20.0)
        let maxGain = powf(10.0, maxGainDB / 20.0)
        let maxFloorGain = powf(10.0, maxQuietFloorDB / 20.0) / globalFloor

        // Pass 3: ±2.5 s sliding 90th-percentile local speech envelope
        var gain = [Float](repeating: minGain, count: blockCount)
        for b in 0..<blockCount {
            let lo = max(0, b - 10)
            let hi = min(blockCount, b + 11)
            let local = blockRMS[lo..<hi].sorted()
            let p90 = local[min(local.count - 1, (local.count * 90) / 100)]
            let rawGain = targetRMS / max(globalFloor * 1.2, p90)
            let cap = (p90 > globalFloor * 1.8) ? maxGain : min(maxGain, maxFloorGain)
            gain[b] = min(cap, max(minGain, rawGain))
        }

        // Pass 4: 2-pass zero-phase smoothing (radius 6 blocks = 1.5 s)
        for _ in 0..<2 {
            var next = gain
            for b in 0..<blockCount {
                let lo = max(0, b - 6)
                let hi = min(blockCount - 1, b + 6)
                var sum: Float = 0
                for k in lo...hi {
                    sum += gain[k]
                }
                next[b] = sum / Float(hi - lo + 1)
            }
            gain = next
        }

        // Pass 5: Linear gain interpolation + transparent soft-knee limiter above 0.85
        var output = [Float](repeating: 0, count: filtered.count)
        for b in 0..<blockCount {
            let start = b * blockSize
            let end = min(filtered.count, start + blockSize)
            let g0 = gain[b]
            let g1 = (b + 1 < blockCount) ? gain[b + 1] : g0
            let invLen = 1.0 / Float(max(1, end - start))
            for i in start..<end {
                let g = g0 + (g1 - g0) * Float(i - start) * invLen
                let v = filtered[i] * g
                let a = abs(v)
                if a <= 0.85 {
                    output[i] = v
                } else {
                    output[i] = (v >= 0 ? 1 : -1) * (0.85 + 0.14 * tanhf((a - 0.85) / 0.14))
                }
            }
        }
        return output
    }
}

/// Manages one live Volcengine SAUC v3 WebSocket streaming ASR session.
/// Feed raw 60 ms Opus packets via `appendOpusPacket(_:)`; receives live
/// partial and committed utterances asynchronously via `onUpdate`.
public actor VolcengineStreamingASRSession {
    public let configuration: VolcengineStreamingConfiguration

    private let session: URLSession
    private var task: URLSessionWebSocketTask?
    private var receiveLoop: Task<Void, Never>?
    private var encoder: MeetingOggPageEncoder
    private var headersSent = false
    private var granule: UInt64 = 312
    private var bufferedPackets = 0
    private var pcmBuffer = Data()
    #if canImport(AVFoundation)
    private var opusDecoder: StreamingOpusAGCDecoder?
    #endif
    private var usesRawPCM = false
    private var isOpen = false
    private var isClosing = false

    private let onUpdate: @Sendable (VolcengineStreamingUpdate) -> Void
    private let onError: @Sendable (String) -> Void

    public init(configuration: VolcengineStreamingConfiguration,
                session: URLSession = .shared,
                onUpdate: @escaping @Sendable (VolcengineStreamingUpdate) -> Void,
                onError: @escaping @Sendable (String) -> Void = { _ in }) {
        self.configuration = configuration
        self.session = session
        self.encoder = MeetingOggPageEncoder(serial: UInt32.random(in: 1...UInt32.max))
        #if canImport(AVFoundation)
        let decoder = StreamingOpusAGCDecoder(sampleRate: configuration.sampleRate, channels: configuration.channels)
        self.opusDecoder = decoder
        self.usesRawPCM = (decoder != nil)
        #endif
        self.onUpdate = onUpdate
        self.onError = onError
    }

    public func isConnected() -> Bool {
        isOpen && !isClosing
    }

    public func start() async {
        guard !isOpen, !isClosing else { return }
        var req = URLRequest(url: configuration.endpointURL)
        req.setValue(configuration.apiKey, forHTTPHeaderField: "X-Api-Key")
        req.setValue(configuration.resourceID, forHTTPHeaderField: "X-Api-Resource-Id")
        req.setValue(UUID().uuidString.lowercased(), forHTTPHeaderField: "X-Api-Connect-Id")

        let ws = session.webSocketTask(with: req)
        self.task = ws
        ws.resume()

        do {
            let initFrame = try VolcengineSAUCWire.packFullClientRequest(
                config: configuration,
                useRawPCM: usesRawPCM
            )
            try await ws.send(.data(initFrame))
            isOpen = true
            receiveLoop = Task { [weak self] in
                await self?.runReceiveLoop(ws)
            }
        } catch {
            onError("流式 ASR 建连失败：\(error.localizedDescription)")
            ws.cancel(with: .abnormalClosure, reason: nil)
            task = nil
        }
    }

    /// Appends clean 16 kHz mono little-endian PCM16 directly (for iPhone built-in mic,
    /// Bluetooth HFP / AirPods, USB-C mic, or LAN `audio/L16` sources that do not need
    /// far-field Opus AGC). Flushes every ~180 ms (5,760 bytes) to keep live captions snappy.
    public func appendPCM16(_ pcm16LE: Data) async {
        guard isOpen, !isClosing, let ws = task, usesRawPCM, !pcm16LE.isEmpty else { return }
        pcmBuffer.append(pcm16LE)
        let flushBytes = max(3_200, configuration.sampleRate * 2 * 180 / 1_000)
        guard pcmBuffer.count >= flushBytes else { return }
        let outgoing = pcmBuffer
        pcmBuffer.removeAll(keepingCapacity: true)
        bufferedPackets = 0
        let frame = VolcengineSAUCWire.packAudioFrame(outgoing, isLast: false)
        do {
            try await ws.send(.data(frame))
        } catch {
            if !isClosing {
                onError("流式 ASR 发送中断：\(error.localizedDescription)")
            }
            await stop()
        }
    }

    /// Appends one raw Opus packet (typically 60 ms from Xiaozhi Link `0xCA 0x20`).
    /// On Apple platforms, decodes to 16 kHz PCM16 with adaptive AGC (+24..+34 dB)
    /// and flushes every ~180 ms so quiet/distant speech streams reliably.
    public func appendOpusPacket(_ packet: Data) async {
        guard isOpen, !isClosing, let ws = task, !packet.isEmpty else { return }

        #if canImport(AVFoundation)
        if usesRawPCM, let decoder = opusDecoder {
            guard let pcmChunk = decoder.decodeAndBoost(packet), !pcmChunk.isEmpty else { return }
            pcmBuffer.append(pcmChunk)
            bufferedPackets += 1
            guard bufferedPackets >= configuration.packetsPerFlush else { return }
            let outgoing = pcmBuffer
            pcmBuffer.removeAll(keepingCapacity: true)
            bufferedPackets = 0
            let frame = VolcengineSAUCWire.packAudioFrame(outgoing, isLast: false)
            do {
                try await ws.send(.data(frame))
            } catch {
                if !isClosing {
                    onError("流式 ASR 发送中断：\(error.localizedDescription)")
                }
                await stop()
            }
            return
        }
        #endif

        var outgoing = Data()
        if !headersSent {
            let oggOptions = MeetingOggOpusOptions(
                serialNumber: encoder.serial,
                preSkip: 312,
                inputSampleRate: UInt32(max(8_000, configuration.sampleRate)),
                channels: UInt8(clamping: configuration.channels),
                vendor: "phone-dsh",
                comments: []
            )
            let head = MeetingOpusHeaders.opusHead(options: oggOptions)
            let tags = MeetingOpusHeaders.opusTags(options: oggOptions)
            for page in encoder.appendPacket(head, granule: 0, flushAfter: true) {
                outgoing.append(page)
            }
            for page in encoder.appendPacket(tags, granule: 0, flushAfter: true) {
                outgoing.append(page)
            }
            headersSent = true
        }

        let samples48k = UInt64(MeetingOpusPacket.sampleCount48k(packet) ?? 2880)
        granule &+= samples48k
        bufferedPackets += 1
        let shouldFlush = bufferedPackets >= configuration.packetsPerFlush
        let pages = encoder.appendPacket(packet, granule: granule, flushAfter: shouldFlush)
        if shouldFlush {
            bufferedPackets = 0
        }
        for page in pages {
            outgoing.append(page)
        }
        guard !outgoing.isEmpty else { return }

        let frame = VolcengineSAUCWire.packAudioFrame(outgoing, isLast: false)
        do {
            try await ws.send(.data(frame))
        } catch {
            if !isClosing {
                onError("流式 ASR 发送中断：\(error.localizedDescription)")
            }
            await stop()
        }
    }

    /// Flushes remaining audio bytes with EOS and closes the streaming session cleanly.
    public func finish() async {
        guard !isClosing else { return }
        isClosing = true
        if isOpen, let ws = task {
            var tail = Data()
            if usesRawPCM {
                tail = pcmBuffer
                pcmBuffer.removeAll(keepingCapacity: false)
            } else if headersSent {
                tail.append(encoder.finishStream())
            }
            let frame = VolcengineSAUCWire.packAudioFrame(tail, isLast: true)
            _ = try? await ws.send(.data(frame))
            // Give the server a brief moment to emit the final definite response.
            try? await Task.sleep(for: .milliseconds(350))
            ws.cancel(with: .normalClosure, reason: nil)
        }
        receiveLoop?.cancel()
        receiveLoop = nil
        task = nil
        isOpen = false
    }

    public func stop() async {
        isClosing = true
        receiveLoop?.cancel()
        receiveLoop = nil
        task?.cancel(with: .normalClosure, reason: nil)
        task = nil
        isOpen = false
    }

    private func runReceiveLoop(_ ws: URLSessionWebSocketTask) async {
        while !Task.isCancelled {
            do {
                let message = try await ws.receive()
                if case .data(let raw) = message {
                    switch VolcengineSAUCWire.parseServerFrame(raw) {
                    case .response(let update, _):
                        if !update.partialText.isEmpty || !update.committedUtterances.isEmpty || update.isFinal {
                            onUpdate(update)
                        }
                        if update.isFinal {
                            return
                        }
                    case .error(let code, let msg):
                        onError("流式 ASR 服务端错误 (\(code)): \(msg)")
                        return
                    case .ignored:
                        break
                    }
                }
            } catch {
                if !isClosing && !Task.isCancelled {
                    onError("流式 ASR 连接断开：\(error.localizedDescription)")
                }
                return
            }
        }
    }
}
