// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Meeting recording storage models (`session.json`,
// `transcript.json`, `summary.md`) and directory management matching spec §6.2.

import Foundation

public enum MeetingSessionState: String, Codable, Equatable, Sendable {
    case recording
    case paused
    case finalizing
    case recorded
    case transcribing
    case transcribingFailed = "transcribing_failed"
    case summarizing
    case summarizingFailed = "summarizing_failed"
    case summarized
}

public struct MeetingCodecInfo: Codable, Equatable, Sendable {
    public var name: String
    public var sampleRate: Int
    public var channels: Int
    public var frameMs: Int

    enum CodingKeys: String, CodingKey {
        case name
        case sampleRate = "sample_rate"
        case channels
        case frameMs = "frame_ms"
    }

    public init(name: String = "opus", sampleRate: Int = 16_000, channels: Int = 1, frameMs: Int = 60) {
        self.name = name
        self.sampleRate = sampleRate
        self.channels = channels
        self.frameMs = frameMs
    }
}

public struct MeetingMark: Codable, Equatable, Hashable, Identifiable, Sendable {
    public var id: UInt32 { seq }
    public var seq: UInt32
    public var tsMs: UInt32
    public var wallTime: String
    public var note: String

    enum CodingKeys: String, CodingKey {
        case seq
        case tsMs = "ts_ms"
        case wallTime = "wall_time"
        case note
    }

    public init(seq: UInt32, tsMs: UInt32, wallTime: String, note: String = "") {
        self.seq = seq
        self.tsMs = tsMs
        self.wallTime = wallTime
        self.note = note
    }
}

public struct MeetingFilesManifest: Codable, Equatable, Sendable {
    public var audio: String
    public var transcript: String
    public var summary: String

    public init(audio: String = "audio.opus",
                transcript: String = "transcript.json",
                summary: String = "summary.md") {
        self.audio = audio
        self.transcript = transcript
        self.summary = summary
    }
}

/// On-disk `session.json` schema (spec §6.2).
public struct MeetingSessionMetadata: Codable, Equatable, Identifiable, Sendable {
    public var id: String { "\(startedAt)_rec\(recID)" }

    public var recID: UInt32
    public var deviceID: String
    public var title: String
    public var startedAt: String
    public var endedAt: String?
    public var durationMs: UInt64
    public var totalFrames: Int
    public var droppedFrames: Int
    public var codec: MeetingCodecInfo
    public var marks: [MeetingMark]
    public var state: MeetingSessionState
    public var files: MeetingFilesManifest
    public var lastError: String?

    enum CodingKeys: String, CodingKey {
        case recID = "rec_id"
        case deviceID = "device_id"
        case title
        case startedAt = "started_at"
        case endedAt = "ended_at"
        case durationMs = "duration_ms"
        case totalFrames = "total_frames"
        case droppedFrames = "dropped_frames"
        case codec
        case marks
        case state
        case files
        case lastError = "last_error"
    }

    public init(recID: UInt32,
                deviceID: String,
                title: String,
                startedAt: String,
                endedAt: String? = nil,
                durationMs: UInt64 = 0,
                totalFrames: Int = 0,
                droppedFrames: Int = 0,
                codec: MeetingCodecInfo = MeetingCodecInfo(),
                marks: [MeetingMark] = [],
                state: MeetingSessionState = .recording,
                files: MeetingFilesManifest = MeetingFilesManifest(),
                lastError: String? = nil) {
        self.recID = recID
        self.deviceID = deviceID
        self.title = title
        self.startedAt = startedAt
        self.endedAt = endedAt
        self.durationMs = durationMs
        self.totalFrames = totalFrames
        self.droppedFrames = droppedFrames
        self.codec = codec
        self.marks = marks
        self.state = state
        self.files = files
        self.lastError = lastError
    }
}

/// One segment inside `transcript.json` (spec §6.3).
public struct MeetingTranscriptSegment: Codable, Equatable, Hashable, Identifiable, Sendable {
    public var id: String { "\(startMs)-\(endMs)-\(text.prefix(16))" }

    public var startMs: UInt64
    public var endMs: UInt64
    public var speaker: String?
    public var text: String

    enum CodingKeys: String, CodingKey {
        case startMs = "start_ms"
        case endMs = "end_ms"
        case speaker
        case text
    }

    public init(startMs: UInt64, endMs: UInt64, speaker: String? = nil, text: String) {
        self.startMs = startMs
        self.endMs = endMs
        self.speaker = speaker
        self.text = text
    }
}

/// Provenance of `transcript.json` so a live-streaming fallback (without diarization)
/// never poisons a later Flash ASR retry.
public enum MeetingTranscriptSource: String, Codable, Equatable, Sendable {
    case flashDiarized = "flash"
    case streamingFallback = "streamingFallback"
}

/// On-disk `transcript.json` schema (spec §6.3).
public struct MeetingTranscript: Codable, Equatable, Sendable {
    public var language: String
    public var segments: [MeetingTranscriptSegment]
    public var source: MeetingTranscriptSource?
    public var schemaVersion: Int?

    public var isReusableFlashTranscript: Bool {
        source == .flashDiarized && !segments.isEmpty
    }

    public init(language: String = "zh",
                segments: [MeetingTranscriptSegment],
                source: MeetingTranscriptSource? = nil,
                schemaVersion: Int? = nil) {
        self.language = language
        self.segments = segments
        self.source = source
        self.schemaVersion = schemaVersion
    }
}

/// Pure guards shared by `MeetingRecordingStore` and tests for cold-start ghost-frame
/// rejection and cancelled background-pipeline phase protection.
public enum MeetingRecordingGuards {
    /// Returns true when an incoming audio frame with no active receiver MUST be dropped
    /// (and ACKed) instead of spawning a new ghost meeting directory. Works across cold starts
    /// by checking `onDiskRecIDs` even when the in-memory `recentlyFinalizedAt` cache is empty.
    public static func shouldDropOrphanFrame(
        recID: UInt32,
        flags: TonoLinkMeetingFrameFlags,
        recentlyFinalizedAt: Date?,
        onDiskRecIDs: Set<UInt32>,
        now: Date,
        recentWindowSeconds: TimeInterval = 120
    ) -> Bool {
        if flags.contains(.last) || flags.contains(.replay) {
            return true
        }
        if let finalizedAt = recentlyFinalizedAt, now.timeIntervalSince(finalizedAt) < recentWindowSeconds {
            return true
        }
        if onDiskRecIDs.contains(recID) {
            return true
        }
        return false
    }

    /// Returns true only when a pipeline task has NOT been cancelled (e.g. by a
    /// `beginBackgroundTask` expiration handler) and the on-disk state still belongs
    /// to an expected active stage.
    public static func canCommitPipelineTransition(
        isTaskCancelled: Bool,
        currentDiskState: MeetingSessionState,
        expectedDiskStates: Set<MeetingSessionState>
    ) -> Bool {
        guard !isTaskCancelled else { return false }
        return expectedDiskStates.contains(currentDiskState)
    }
}

/// Folder handle for one meeting under `Documents/Meetings/<YYYYMMDD-HHMMSS>_rec<rec_id>/`.
public struct MeetingDirectory: Equatable, Hashable, Identifiable, Sendable {
    public var id: String { folderURL.lastPathComponent }
    public let folderURL: URL

    public init(folderURL: URL) {
        self.folderURL = folderURL
    }

    public var audioURL: URL { folderURL.appendingPathComponent("audio.opus") }
    public var sessionURL: URL { folderURL.appendingPathComponent("session.json") }
    public var transcriptURL: URL { folderURL.appendingPathComponent("transcript.json") }
    public var summaryURL: URL { folderURL.appendingPathComponent("summary.md") }
}

/// Manages `Documents/Meetings/<YYYYMMDD-HHMMSS>_rec<rec_id>/` persistence.
public struct MeetingRecordingStorage: Sendable {
    public let rootURL: URL

    public init(rootURL: URL? = nil) {
        if let rootURL {
            self.rootURL = rootURL
        } else {
            let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            self.rootURL = docs.appendingPathComponent("Meetings", isDirectory: true)
        }
    }

    public static func folderName(startedAt: Date, recID: UInt32) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone.current
        formatter.dateFormat = "yyyyMMdd-HHmmss"
        return "\(formatter.string(from: startedAt))_rec\(recID)"
    }

    public static func defaultTitle(startedAt: Date) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone.current
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return "\(formatter.string(from: startedAt)) 会议录音"
    }

    public static func iso8601String(from date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.timeZone = TimeZone.current
        formatter.formatOptions = [.withInternetDateTime]
        return formatter.string(from: date)
    }

    public static func formatTimestamp(ms: UInt64) -> String {
        let totalSeconds = ms / 1000
        let minutes = totalSeconds / 60
        let seconds = totalSeconds % 60
        return String(format: "%02llu:%02llu", minutes, seconds)
    }

    public func createMeetingDirectory(recID: UInt32, startedAt: Date = Date()) throws -> MeetingDirectory {
        try FileManager.default.createDirectory(at: rootURL, withIntermediateDirectories: true)
        let baseName = Self.folderName(startedAt: startedAt, recID: recID)
        var candidate = rootURL.appendingPathComponent(baseName, isDirectory: true)
        var suffix = 1
        while FileManager.default.fileExists(atPath: candidate.path) {
            candidate = rootURL.appendingPathComponent("\(baseName)_\(suffix)", isDirectory: true)
            suffix += 1
        }
        try FileManager.default.createDirectory(at: candidate, withIntermediateDirectories: true)
        return MeetingDirectory(folderURL: candidate)
    }

    public func saveSession(_ metadata: MeetingSessionMetadata, in directory: MeetingDirectory) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(metadata)
        try data.write(to: directory.sessionURL, options: .atomic)
    }

    public func loadSession(in directory: MeetingDirectory) throws -> MeetingSessionMetadata {
        let data = try Data(contentsOf: directory.sessionURL)
        return try JSONDecoder().decode(MeetingSessionMetadata.self, from: data)
    }

    public func saveTranscript(_ transcript: MeetingTranscript, in directory: MeetingDirectory) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(transcript)
        try data.write(to: directory.transcriptURL, options: .atomic)
    }

    public func loadTranscript(in directory: MeetingDirectory) throws -> MeetingTranscript? {
        guard FileManager.default.fileExists(atPath: directory.transcriptURL.path) else { return nil }
        let data = try Data(contentsOf: directory.transcriptURL)
        return try JSONDecoder().decode(MeetingTranscript.self, from: data)
    }

    public func saveSummary(_ markdown: String, in directory: MeetingDirectory) throws {
        try Data(markdown.utf8).write(to: directory.summaryURL, options: .atomic)
    }

    public func loadSummary(in directory: MeetingDirectory) throws -> String? {
        guard FileManager.default.fileExists(atPath: directory.summaryURL.path) else { return nil }
        return try String(contentsOf: directory.summaryURL, encoding: .utf8)
    }

    public func listMeetings() -> [(directory: MeetingDirectory, session: MeetingSessionMetadata)] {
        guard let urls = try? FileManager.default.contentsOfDirectory(
            at: rootURL,
            includingPropertiesForKeys: [.isDirectoryKey],
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }
        var items: [(MeetingDirectory, MeetingSessionMetadata)] = []
        for url in urls {
            let dir = MeetingDirectory(folderURL: url)
            if let session = try? loadSession(in: dir) {
                items.append((dir, session))
            }
        }
        return items.sorted { $0.1.startedAt > $1.1.startedAt }
    }

    public func deleteMeeting(in directory: MeetingDirectory) throws {
        if FileManager.default.fileExists(atPath: directory.folderURL.path) {
            try FileManager.default.removeItem(at: directory.folderURL)
        }
    }
}
