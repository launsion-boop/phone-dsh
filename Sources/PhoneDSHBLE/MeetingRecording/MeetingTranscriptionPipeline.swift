// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Whisper/OpenAI-compatible ASR client, silence/duration
// chunking for long meetings (>25 MB or >30 min), and timestamp merging into
// `transcript.json` with retryable `transcribing_failed` persistence.

import Foundation

public enum MeetingASRError: LocalizedError, Equatable, Sendable {
    case missingAudioFile
    case invalidConfiguration(String)
    case httpError(status: Int, message: String)
    case invalidResponse(String)
    case transportError(String)

    public var errorDescription: String? {
        switch self {
        case .missingAudioFile: return "录音文件 audio.opus 不存在"
        case .invalidConfiguration(let msg): return "ASR 配置无效：\(msg)"
        case .httpError(let status, let msg): return "ASR 请求失败（HTTP \(status)）：\(msg)"
        case .invalidResponse(let msg): return "ASR 响应解析失败：\(msg)"
        case .transportError(let msg): return "ASR 网络传输失败：\(msg)"
        }
    }
}

/// One Ogg Opus chunk prepared for ASR upload.
public struct MeetingAudioChunk: Equatable, Sendable {
    public var index: Int
    public var startOffsetMs: UInt64
    public var durationMs: UInt64
    public var data: Data

    public init(index: Int, startOffsetMs: UInt64, durationMs: UInt64, data: Data) {
        self.index = index
        self.startOffsetMs = startOffsetMs
        self.durationMs = durationMs
        self.data = data
    }
}

/// Splits an Ogg Opus file into uploadable chunks when it exceeds the size
/// limit (default 25 MB) or duration limit (default 30 min), preferring silence
/// / low-energy Opus frames inside the tail search window.
public struct MeetingAudioChunker: Sendable {
    public static let defaultMaxChunkBytes = 25 * 1024 * 1024
    public static let defaultMaxChunkDurationMs: UInt64 = 30 * 60 * 1000
    public static let defaultSearchWindowMs: UInt64 = 30_000

    public var maxChunkBytes: Int
    public var maxChunkDurationMs: UInt64
    public var searchWindowMs: UInt64
    /// Packets with payload length `<= silenceMaxBytes` (such as 1-byte `0x18` silence or DTX)
    /// are treated as preferred split boundaries.
    public var silenceMaxBytes: Int

    public init(maxChunkBytes: Int = defaultMaxChunkBytes,
                maxChunkDurationMs: UInt64 = defaultMaxChunkDurationMs,
                searchWindowMs: UInt64 = defaultSearchWindowMs,
                silenceMaxBytes: Int = 3) {
        self.maxChunkBytes = max(4096, maxChunkBytes)
        self.maxChunkDurationMs = max(1000, maxChunkDurationMs)
        self.searchWindowMs = min(searchWindowMs, maxChunkDurationMs / 2)
        self.silenceMaxBytes = max(1, silenceMaxBytes)
    }

    public func split(audioData: Data, frameMs: Int = 60) throws -> [MeetingAudioChunk] {
        guard !audioData.isEmpty else { return [] }
        let stream = try MeetingOggOpusDemuxer.parse(audioData)
        let totalDurationMs = UInt64(max(0, stream.packets.count * frameMs))

        if audioData.count <= maxChunkBytes && totalDurationMs <= maxChunkDurationMs {
            return [MeetingAudioChunk(index: 0, startOffsetMs: 0, durationMs: totalDurationMs, data: audioData)]
        }

        let packets = stream.packets
        guard !packets.isEmpty else { return [] }

        var chunks: [MeetingAudioChunk] = []
        var cursor = 0
        var chunkIndex = 0
        // Leave headroom for Ogg headers & page framing (~2 KB + 10% overhead).
        let targetPayloadBudget = max(1024, Int(Double(maxChunkBytes - 2048) * 0.9))

        while cursor < packets.count {
            let chunkStartIdx = cursor
            var accBytes = 0
            var accMs: UInt64 = 0
            var hardEnd = chunkStartIdx

            while hardEnd < packets.count {
                let pktBytes = packets[hardEnd].count + 2 // packet + lacing estimate
                let pktMs = UInt64(packetDurationMs(packets[hardEnd], fallback: frameMs))
                if hardEnd > chunkStartIdx && (accBytes + pktBytes > targetPayloadBudget || accMs + pktMs > maxChunkDurationMs) {
                    break
                }
                accBytes += pktBytes
                accMs += pktMs
                hardEnd += 1
            }

            // If we haven't reached the end, look back within `searchWindowMs` for a silence packet.
            var splitEnd = hardEnd
            if hardEnd < packets.count {
                var backMs: UInt64 = 0
                var candidate: Int?
                var idx = hardEnd - 1
                while idx > chunkStartIdx {
                    backMs += UInt64(packetDurationMs(packets[idx], fallback: frameMs))
                    if backMs > searchWindowMs { break }
                    if packets[idx].count <= silenceMaxBytes {
                        candidate = idx + 1
                        break
                    }
                    idx -= 1
                }
                if let candidate, candidate > chunkStartIdx {
                    splitEnd = candidate
                }
            }

            let slice = Array(packets[chunkStartIdx..<splitEnd])
            let startOffsetMs = UInt64(chunkStartIdx) * UInt64(frameMs)
            let chunkDurationMs = slice.reduce(UInt64(0)) { $0 + UInt64(packetDurationMs($1, fallback: frameMs)) }
            let options = MeetingOggOpusOptions(
                serialNumber: UInt32(truncatingIfNeeded: chunkIndex + 1),
                preSkip: stream.preSkip,
                inputSampleRate: stream.inputSampleRate,
                channels: stream.channels,
                vendor: stream.vendor,
                comments: stream.comments,
                frameMilliseconds: frameMs
            )
            let muxed = try MeetingOggOpusMuxer(options: options).mux(slice)
            chunks.append(MeetingAudioChunk(index: chunkIndex, startOffsetMs: startOffsetMs, durationMs: chunkDurationMs, data: muxed))
            chunkIndex += 1
            cursor = splitEnd
        }

        return chunks
    }

    private func packetDurationMs(_ packet: Data, fallback: Int) -> Int {
        guard let samples = MeetingOpusPacket.sampleCount48k(packet) else { return fallback }
        return max(1, samples / 48)
    }
}

/// Abstraction for uploading a single audio chunk to an ASR backend.
public protocol MeetingASRTranscriber: Sendable {
    func transcribeChunk(_ chunk: MeetingAudioChunk, language: String?, prompt: String?) async throws -> MeetingTranscript
}

/// Configuration for Whisper / OpenAI-compatible `POST {baseURL}/audio/transcriptions`.
public struct WhisperMeetingASRConfiguration: Equatable, Sendable {
    public var baseURL: URL
    public var apiKey: String?
    public var model: String
    public var transcriptionPath: String
    public var language: String?
    public var timeout: TimeInterval
    public var maxChunkBytes: Int
    public var maxChunkDurationMs: UInt64
    public var expectedSpeakerCount: Int?

    public init(baseURL: URL,
                apiKey: String? = nil,
                model: String = "whisper-1",
                transcriptionPath: String = "audio/transcriptions",
                language: String? = "zh",
                timeout: TimeInterval = 300,
                maxChunkBytes: Int = MeetingAudioChunker.defaultMaxChunkBytes,
                maxChunkDurationMs: UInt64 = MeetingAudioChunker.defaultMaxChunkDurationMs,
                expectedSpeakerCount: Int? = nil) {
        self.baseURL = baseURL
        self.apiKey = apiKey
        self.model = model
        self.transcriptionPath = transcriptionPath
        self.language = language
        self.timeout = timeout
        self.maxChunkBytes = maxChunkBytes
        self.maxChunkDurationMs = maxChunkDurationMs
        self.expectedSpeakerCount = expectedSpeakerCount
    }
}

/// OpenAI / Whisper-compatible multipart HTTP ASR client.
public struct WhisperMeetingASRClient: MeetingASRTranscriber, Sendable {
    public let configuration: WhisperMeetingASRConfiguration
    private let transport: @Sendable (URLRequest) async throws -> (Data, URLResponse)

    public init(configuration: WhisperMeetingASRConfiguration,
                session: URLSession = .shared) {
        self.configuration = configuration
        self.transport = { request in
            try await session.data(for: request)
        }
    }

    public init(configuration: WhisperMeetingASRConfiguration,
                transport: @escaping @Sendable (URLRequest) async throws -> (Data, URLResponse)) {
        self.configuration = configuration
        self.transport = transport
    }

    public static func isVolcengineBigModel(baseURL: URL, model: String) -> Bool {
        let path = baseURL.path.lowercased()
        let lowerModel = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return path.contains("/auc/bigmodel") || lowerModel.hasPrefix("volc.")
    }

    public func transcribeChunk(_ chunk: MeetingAudioChunk,
                                language: String?,
                                prompt: String?) async throws -> MeetingTranscript {
        if Self.isVolcengineBigModel(baseURL: configuration.baseURL, model: configuration.model) {
            return try await transcribeVolcengineBigModelChunk(chunk, language: language)
        }
        return try await transcribeWhisperMultipartChunk(chunk, language: language, prompt: prompt)
    }

    private func transcribeVolcengineBigModelChunk(_ chunk: MeetingAudioChunk,
                                                   language: String?) async throws -> MeetingTranscript {
        let lowerPath = configuration.baseURL.path.lowercased()
        let endpointURL: URL
        if lowerPath.contains("/recognize/flash") {
            endpointURL = configuration.baseURL
        } else {
            endpointURL = configuration.baseURL.appendingPathComponent("api/v3/auc/bigmodel/recognize/flash")
        }

        let trimmedModel = configuration.model.trimmingCharacters(in: .whitespacesAndNewlines)
        let resourceID = trimmedModel.lowercased().hasPrefix("volc.") ? trimmedModel : "volc.seedasr.auc"

        let uploadData: Data
        let uploadFormat: String
        if let boosted = MeetingFarFieldAudioBoost.boostOggOpusForASR(chunk.data) {
            uploadData = boosted.data
            uploadFormat = boosted.format
        } else {
            uploadData = MeetingOpusHeaders.ensureMinimumOutputGain(in: chunk.data, minGainQ78: 8192)
            uploadFormat = "ogg"
        }
        var audioObj: [String: Any] = [
            "data": uploadData.base64EncodedString(),
            "format": uploadFormat,
        ]
        if let lang = Self.normalizeLanguage(language ?? configuration.language) {
            audioObj["language"] = lang == "zh" ? "zh-CN" : lang
        }

        var requestObj: [String: Any] = [
            "model_name": "bigmodel",
            "enable_itn": true,
            "enable_punc": true,
            "enable_ddc": true,
            "show_utterances": true,
            "enable_speaker_info": true,
        ]
        if let speakerCount = configuration.expectedSpeakerCount, speakerCount > 0 {
            requestObj["speaker_num"] = speakerCount
        }

        let payload: [String: Any] = [
            "user": ["uid": "phone-dsh"],
            "audio": audioObj,
            "request": requestObj,
        ]
        let body = try JSONSerialization.data(withJSONObject: payload, options: [])

        var request = URLRequest(url: endpointURL)
        request.httpMethod = "POST"
        request.timeoutInterval = configuration.timeout
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let apiKey = configuration.apiKey, !apiKey.isEmpty {
            request.setValue(apiKey, forHTTPHeaderField: "X-Api-Key")
        }
        request.setValue(resourceID, forHTTPHeaderField: "X-Api-Resource-Id")
        request.setValue(UUID().uuidString.lowercased(), forHTTPHeaderField: "X-Api-Request-Id")
        request.setValue("-1", forHTTPHeaderField: "X-Api-Sequence")
        request.httpBody = body

        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await transport(request)
        } catch {
            throw MeetingASRError.transportError(error.localizedDescription)
        }

        let httpResponse = response as? HTTPURLResponse
        let statusCode = httpResponse?.statusCode ?? 0
        let apiStatus = httpResponse?.value(forHTTPHeaderField: "X-Api-Status-Code")
        let apiMessage = httpResponse?.value(forHTTPHeaderField: "X-Api-Message")

        if apiStatus == "20000003" {
            let lang = Self.normalizeLanguage(language ?? configuration.language) ?? "zh"
            return MeetingTranscript(language: lang, segments: [])
        }
        guard (200..<300).contains(statusCode) else {
            let detail = [apiStatus, apiMessage, String(decoding: data.prefix(240), as: UTF8.self)]
                .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }
                .joined(separator: " ")
            throw MeetingASRError.httpError(status: statusCode, message: detail)
        }
        if let apiStatus, apiStatus != "20000000" {
            let detail = [apiStatus, apiMessage].compactMap { $0 }.joined(separator: ": ")
            throw MeetingASRError.httpError(status: statusCode, message: detail)
        }

        return try Self.parseVolcengineFlashJSON(
            data,
            fallbackDurationMs: chunk.durationMs,
            requestedLanguage: language ?? configuration.language
        )
    }

    public static func parseVolcengineFlashJSON(_ data: Data,
                                                fallbackDurationMs: UInt64,
                                                requestedLanguage: String?) throws -> MeetingTranscript {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw MeetingASRError.invalidResponse("response is not a JSON object")
        }
        let lang = normalizeLanguage(requestedLanguage) ?? "zh"
        let result = (object["result"] as? [String: Any]) ?? object

        var segments: [MeetingTranscriptSegment] = []
        if let utterances = result["utterances"] as? [[String: Any]] {
            for item in utterances {
                let text = ((item["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { continue }
                let startMs = UInt64(max(0, (item["start_time"] as? NSNumber)?.int64Value ?? 0))
                let endMs = max(startMs, UInt64(max(0, (item["end_time"] as? NSNumber)?.int64Value ?? Int64(startMs))))
                let additions = item["additions"] as? [String: Any]
                let rawSpeaker = (additions?["speaker"] as? String)
                    ?? (additions?["speaker"] as? NSNumber)?.stringValue
                    ?? (item["speaker"] as? String)
                let speaker = rawSpeaker.flatMap { value -> String? in
                    let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !trimmed.isEmpty else { return nil }
                    return trimmed.lowercased().hasPrefix("speaker") ? trimmed : "Speaker \(trimmed)"
                }
                segments.append(MeetingTranscriptSegment(
                    startMs: startMs,
                    endMs: endMs,
                    speaker: speaker,
                    text: text
                ))
            }
        } else if let text = (result["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !text.isEmpty {
            segments.append(MeetingTranscriptSegment(
                startMs: 0,
                endMs: fallbackDurationMs,
                speaker: nil,
                text: text
            ))
        }

        return MeetingTranscript(language: lang, segments: segments)
    }

    private func transcribeWhisperMultipartChunk(_ chunk: MeetingAudioChunk,
                                                 language: String?,
                                                 prompt: String?) async throws -> MeetingTranscript {
        var form = MeetingMultipartForm()
        // OpenAI-compatible Whisper endpoints accept `.ogg` (`audio/ogg`) for Ogg Opus streams.
        form.addFile(name: "file", filename: "meeting_\(chunk.index).ogg", contentType: "audio/ogg", data: chunk.data)
        form.addField(name: "model", value: configuration.model)
        form.addField(name: "response_format", value: "verbose_json")
        if let lang = Self.normalizeLanguage(language ?? configuration.language) {
            form.addField(name: "language", value: lang)
        }
        if let prompt, !prompt.isEmpty {
            form.addField(name: "prompt", value: prompt)
        }
        let body = form.finish()

        let url = configuration.baseURL.appendingPathComponent(configuration.transcriptionPath)
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = configuration.timeout
        request.setValue(form.contentType, forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let apiKey = configuration.apiKey, !apiKey.isEmpty {
            request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        }
        request.httpBody = body

        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await transport(request)
        } catch {
            throw MeetingASRError.transportError(error.localizedDescription)
        }

        let statusCode = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(statusCode) else {
            let preview = String(decoding: data.prefix(240), as: UTF8.self)
            throw MeetingASRError.httpError(status: statusCode, message: preview)
        }

        return try Self.parseWhisperJSON(data, fallbackDurationMs: chunk.durationMs, requestedLanguage: language ?? configuration.language)
    }

    public static func parseWhisperJSON(_ data: Data,
                                        fallbackDurationMs: UInt64,
                                        requestedLanguage: String?) throws -> MeetingTranscript {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw MeetingASRError.invalidResponse("response is not a JSON object")
        }
        let rawLanguage = (object["language"] as? String) ?? requestedLanguage ?? "zh"
        let language = normalizeLanguage(rawLanguage) ?? "zh"

        var segments: [MeetingTranscriptSegment] = []
        if let rawSegments = object["segments"] as? [[String: Any]] {
            for item in rawSegments {
                let text = ((item["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { continue }
                let noSpeech = item["no_speech_prob"] as? Double
                let avgLogProb = item["avg_logprob"] as? Double
                if let noSpeech, let avgLogProb, noSpeech > 0.6, avgLogProb < -1.0 {
                    continue
                }
                let startSec = max(0.0, (item["start"] as? Double) ?? 0.0)
                let endSec = max(startSec, (item["end"] as? Double) ?? startSec)
                let speaker = item["speaker"] as? String
                segments.append(MeetingTranscriptSegment(
                    startMs: UInt64((startSec * 1000.0).rounded()),
                    endMs: UInt64((endSec * 1000.0).rounded()),
                    speaker: speaker,
                    text: text
                ))
            }
        } else if let text = (object["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !text.isEmpty {
            let durationSec = object["duration"] as? Double
            let endMs = durationSec.map { UInt64(max(0.0, $0 * 1000.0).rounded()) } ?? fallbackDurationMs
            segments.append(MeetingTranscriptSegment(startMs: 0, endMs: endMs, speaker: nil, text: text))
        }

        return MeetingTranscript(language: language, segments: segments)
    }

    static func normalizeLanguage(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        let names: [String: String] = [
            "chinese": "zh", "english": "en", "japanese": "ja", "korean": "ko",
            "french": "fr", "german": "de", "spanish": "es", "cantonese": "yue",
        ]
        let lower = trimmed.lowercased()
        if let mapped = names[lower] { return mapped }
        return lower.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? lower
    }
}

/// Orchestrates chunking, ASR upload, timestamp merging, and retryable persistence
/// into `transcript.json` + `session.json`.
public struct MeetingTranscriptionPipeline: Sendable {
    public let storage: MeetingRecordingStorage
    public let chunker: MeetingAudioChunker
    public let transcriber: any MeetingASRTranscriber

    public init(storage: MeetingRecordingStorage,
                chunker: MeetingAudioChunker = MeetingAudioChunker(),
                transcriber: any MeetingASRTranscriber) {
        self.storage = storage
        self.chunker = chunker
        self.transcriber = transcriber
    }

    /// Transcribes `audio.opus` in `directory`, persisting `transcript.json` and updating
    /// `session.json`. On failure, preserves `audio.opus` intact and sets
    /// `session.state = .transcribingFailed` for one-click retry.
    @discardableResult
    public func transcribe(directory: MeetingDirectory,
                           language: String? = "zh",
                           prompt: String? = nil) async throws -> MeetingTranscript {
        var session = try storage.loadSession(in: directory)
        guard FileManager.default.fileExists(atPath: directory.audioURL.path) else {
            session.state = .transcribingFailed
            session.lastError = MeetingASRError.missingAudioFile.localizedDescription
            try? storage.saveSession(session, in: directory)
            throw MeetingASRError.missingAudioFile
        }

        session.state = .transcribing
        session.lastError = nil
        try storage.saveSession(session, in: directory)

        do {
            let audioData = try Data(contentsOf: directory.audioURL)
            let chunks = try chunker.split(audioData: audioData, frameMs: session.codec.frameMs)
            var mergedSegments: [MeetingTranscriptSegment] = []
            var detectedLanguage = language ?? "zh"

            for chunk in chunks {
                let partial = try await transcriber.transcribeChunk(chunk, language: language, prompt: prompt)
                if !partial.language.isEmpty {
                    detectedLanguage = partial.language
                }
                for seg in partial.segments {
                    mergedSegments.append(MeetingTranscriptSegment(
                        startMs: seg.startMs + chunk.startOffsetMs,
                        endMs: seg.endMs + chunk.startOffsetMs,
                        speaker: seg.speaker,
                        text: seg.text
                    ))
                }
            }
            mergedSegments.sort { $0.startMs < $1.startMs }
            let transcript = MeetingTranscript(
                language: detectedLanguage,
                segments: mergedSegments,
                source: .flashDiarized,
                schemaVersion: 1
            )
            try storage.saveTranscript(transcript, in: directory)
            return transcript
        } catch {
            session.state = .transcribingFailed
            session.lastError = error.localizedDescription
            try? storage.saveSession(session, in: directory)
            throw error
        }
    }
}

// MARK: - Multipart Form Builder (RFC 7578)

struct MeetingMultipartForm {
    let boundary = "pdsh-meeting-" + UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    private var body = Data()

    var contentType: String { "multipart/form-data; boundary=\(boundary)" }

    mutating func addField(name: String, value: String) {
        body.append(Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(escape(name))\"\r\n\r\n".utf8))
        body.append(Data(value.utf8))
        body.append(Data("\r\n".utf8))
    }

    mutating func addFile(name: String, filename: String, contentType: String, data: Data) {
        body.append(Data(("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(escape(name))\"; "
                          + "filename=\"\(escape(filename))\"\r\nContent-Type: \(contentType)\r\n\r\n").utf8))
        body.append(data)
        body.append(Data("\r\n".utf8))
    }

    func finish() -> Data {
        body + Data("--\(boundary)--\r\n".utf8)
    }

    private func escape(_ value: String) -> String {
        value.replacingOccurrences(of: "\"", with: "%22")
            .replacingOccurrences(of: "\r", with: "%0D")
            .replacingOccurrences(of: "\n", with: "%0A")
    }
}
