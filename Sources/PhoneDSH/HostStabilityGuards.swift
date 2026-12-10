// SPDX-License-Identifier: MIT
// Stability guards shared by PhoneDSH host callers (Probe App & unit tests):
//   1. Single authoritative busy-turn aggregation covering both main DSH chat
//      and every Bot session before any `plannedRestart`.
//   2. Per-operation VFS refusal delta evaluation (preventing a historical
//      cumulative `vfsRefusals > 0` count from triggering a restart on every
//      future Bot deletion).
//   3. Rate-limited, deduplicated, path-redacted `VfsRefusalError` reporting
//      so refusal bursts never storm `reportError` or leak user filenames.

import CryptoKit
import Foundation

// MARK: - Unified busy-turn check

/// Authoritative busy-turn snapshot covering both the main DSH chat session
/// and every active Bot session.
///
/// Every caller considering a `plannedRestart` (Bot transport stall recovery,
/// VFS quota reclamation, periodic restart policy) must consult this single
/// check so one subsystem never silently cuts an active turn in another.
public struct HostBusyTurnSnapshot: Equatable, Sendable {
    /// Whether the main DSH chat session currently has a turn in flight.
    public let mainChatTurnRunning: Bool
    /// IDs of Bot sessions currently running a live turn, remote busy turn,
    /// or routine turn.
    public let busyBotIDs: Set<String>

    public init(mainChatTurnRunning: Bool, busyBotIDs: Set<String> = []) {
        self.mainChatTurnRunning = mainChatTurnRunning
        self.busyBotIDs = busyBotIDs
    }

    /// True when any turn (main chat or any Bot session) is currently busy.
    public var hasAnyBusyTurn: Bool {
        mainChatTurnRunning || !busyBotIDs.isEmpty
    }

    /// Whether a Bot transport stall for `stalledBotID` may trigger a
    /// `plannedRestart` right now.
    ///
    /// - Returns `false` (defer/skip) whenever the main chat turn is active
    ///   or another Bot session (`id != stalledBotID`) has a live turn, so a
    ///   stalled Bot transport never silently cuts an active turn elsewhere.
    /// - Returns `true` only when main chat is idle and no other Bot is busy
    ///   (the stalled Bot itself may still be marked busy because its own
    ///   transport stopped answering).
    public func allowsTransportStallRestart(for stalledBotID: String) -> Bool {
        if mainChatTurnRunning { return false }
        return busyBotIDs.allSatisfy { $0 == stalledBotID }
    }

    /// Whether a background maintenance / VFS quota reclaim `plannedRestart`
    /// may run right now without cutting any active main chat or Bot turn.
    public var allowsMaintenanceRestart: Bool {
        !hasAnyBusyTurn
    }
}

// MARK: - Per-operation VFS refusal delta

/// Evaluates whether a Bot deletion should trigger a VFS quota reclaim restart
/// using a per-operation refusal delta rather than the monotonic cumulative
/// `PhoneDSHDiagnostics.vfsRefusals` counter.
public struct VFSRefusalPressureEvaluator: Sendable {
    /// Highest cumulative `vfsRefusals` count already observed on the current
    /// host incarnation. Used as fallback baseline if a caller cannot supply
    /// an explicit pre-operation sample.
    public private(set) var lastObservedRefusals: UInt64

    public init(initialRefusals: UInt64 = 0) {
        self.lastObservedRefusals = initialRefusals
    }

    /// Resets tracking when a fresh `PhoneDSHHost` incarnation starts.
    public mutating func reset(to refusals: UInt64 = 0) {
        lastObservedRefusals = refusals
    }

    /// Returns `true` only when a new refusal occurred during this operation
    /// (`currentRefusals > baseline`) OR session storage usage is at or above
    /// 80% (`used * 5 >= limit * 4`).
    public mutating func shouldReclaimAfterOperation(
        baselineRefusals: UInt64?,
        currentRefusals: UInt64,
        sessionBytesUsed: Int,
        sessionBytesLimit: Int
    ) -> Bool {
        let baseline = baselineRefusals ?? lastObservedRefusals
        let refusalDelta = currentRefusals > baseline ? (currentRefusals - baseline) : 0
        lastObservedRefusals = max(lastObservedRefusals, currentRefusals)
        let quotaPressured = sessionBytesLimit > 0 && sessionBytesUsed * 5 >= sessionBytesLimit * 4
        return refusalDelta > 0 || quotaPressured
    }
}

// MARK: - Throttled, deduplicated, path-redacted VfsRefusalError reporting

/// Redacted summary of one `VfsRefusalError` / `host VFS resource refusal`
/// console line. Contains only the error code and a truncated SHA-256 hash of
/// the offending path — never raw file paths or user filenames.
public struct VFSRefusalSummary: Equatable, Sendable {
    public let code: String
    public let pathHash: String

    public init(code: String, pathHash: String) {
        self.code = code
        self.pathHash = pathHash
    }

    /// Safe diagnostic string suitable for status logs and error reporting.
    public var redactedSummary: String {
        "code=\(code) pathHash=\(pathHash)"
    }
}

/// Rate-limits and deduplicates `VfsRefusalError` reporting by `(code, pathHash)`
/// with a token bucket, and redacts file paths/filenames before reporting.
public struct VFSRefusalReportLimiter: Sendable {
    public struct DedupKey: Hashable, Sendable {
        public let code: String
        public let pathHash: String

        public init(code: String, pathHash: String) {
            self.code = code
            self.pathHash = pathHash
        }
    }

    public enum SuppressionReason: Equatable, Sendable {
        case duplicateWithinCooldown
        case rateLimited
    }

    public enum Decision: Equatable, Sendable {
        case report(VFSRefusalSummary)
        case suppressed(VFSRefusalSummary, reason: SuppressionReason)
    }

    public let dedupCooldown: TimeInterval
    public let bucketCapacity: Double
    public let refillInterval: TimeInterval

    private var lastReportedByKey: [DedupKey: Date] = [:]
    private var tokens: Double
    private var lastRefillAt: Date?

    public init(
        dedupCooldown: TimeInterval = 30,
        bucketCapacity: Int = 3,
        refillInterval: TimeInterval = 10
    ) {
        self.dedupCooldown = max(0, dedupCooldown)
        self.bucketCapacity = Double(max(1, bucketCapacity))
        self.refillInterval = max(0.001, refillInterval)
        self.tokens = Double(max(1, bucketCapacity))
    }

    /// Parses, redacts, deduplicates, and rate-limits one refusal console line.
    public mutating func evaluate(consoleText: String, now: Date = Date()) -> Decision {
        let summary = Self.parseAndRedact(consoleText)
        let key = DedupKey(code: summary.code, pathHash: summary.pathHash)

        // Evict expired dedup entries opportunistically to keep memory bounded.
        if lastReportedByKey.count > 64 {
            lastReportedByKey = lastReportedByKey.filter {
                now.timeIntervalSince($0.value) < dedupCooldown
            }
        }

        if let last = lastReportedByKey[key], now.timeIntervalSince(last) < dedupCooldown {
            return .suppressed(summary, reason: .duplicateWithinCooldown)
        }

        refillTokens(now: now)
        guard tokens >= 1.0 else {
            return .suppressed(summary, reason: .rateLimited)
        }

        tokens -= 1.0
        lastReportedByKey[key] = now
        return .report(summary)
    }

    /// Resets cooldown and token bucket state (e.g. after a fresh host boot).
    public mutating func reset() {
        lastReportedByKey.removeAll()
        tokens = bucketCapacity
        lastRefillAt = nil
    }

    private mutating func refillTokens(now: Date) {
        guard let last = lastRefillAt else {
            lastRefillAt = now
            return
        }
        let elapsed = now.timeIntervalSince(last)
        if elapsed > 0 {
            tokens = min(bucketCapacity, tokens + elapsed / refillInterval)
            lastRefillAt = now
        }
    }

    /// Extracts the refusal code and hashes any file path so no raw user path
    /// or filename ever leaves this boundary.
    public static func parseAndRedact(_ text: String) -> VFSRefusalSummary {
        let code = extractCode(from: text)
        let pathHash = extractRawPath(from: text).map { sha256Prefix($0) } ?? "none"
        return VFSRefusalSummary(code: code, pathHash: pathHash)
    }

    /// Replaces any path-like tokens (`/foo/bar`, `~/secret`, `file://...`)
    /// with `<path:<sha256-12>>` so user filenames are never leaked in logs.
    public static func redactPaths(in text: String) -> String {
        let pattern = #"(?:file://[^\s,;'")\]}]+|(?<![A-Za-z0-9_.:-])(?:~|/)[^\s,;'")\]}]+)"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else {
            return "<redacted>"
        }
        let nsRange = NSRange(text.startIndex..<text.endIndex, in: text)
        let matches = regex.matches(in: text, range: nsRange)
        guard !matches.isEmpty else { return text }
        var result = text
        for match in matches.reversed() {
            guard let range = Range(match.range, in: result) else { continue }
            let raw = String(result[range])
            let replacement = "<path:\(sha256Prefix(raw))>"
            result.replaceSubrange(range, with: replacement)
        }
        return result
    }

    private static let knownCodes: [String] = [
        "VFS_QUOTA_EXCEEDED",
        "VFS_REFUSED",
        "ENOSPC",
        "EFBIG",
        "EDQUOT",
        "EROFS",
        "EACCES",
    ]

    private static func extractCode(from text: String) -> String {
        for candidate in knownCodes {
            if text.range(of: #"\b\#(candidate)\b"#, options: .regularExpression) != nil {
                return candidate
            }
        }
        return "VFS_REFUSED"
    }

    private static func extractRawPath(from text: String) -> String? {
        // Prefer explicit `path=...` if present, otherwise first `/...`, `~/...`,
        // or `file://...` token.
        let patterns = [
            #"(?:\bpath[=:]\s*["']?)([^\s,"'\]})]+)"#,
            #"(file://[^\s,;'")\]}]+)"#,
            #"(?:^|[\s"'(\[=:,])((?:~|/)[^\s,;'")\]}]+)"#,
        ]
        for pattern in patterns {
            guard let regex = try? NSRegularExpression(pattern: pattern) else { continue }
            let nsRange = NSRange(text.startIndex..<text.endIndex, in: text)
            if let match = regex.firstMatch(in: text, range: nsRange),
               match.numberOfRanges >= 2,
               let range = Range(match.range(at: 1), in: text) {
                let candidate = String(text[range])
                if !candidate.isEmpty { return candidate }
            }
        }
        return nil
    }

    private static func sha256Prefix(_ value: String, length: Int = 12) -> String {
        let hex = SHA256.hash(data: Data(value.utf8))
            .map { String(format: "%02x", $0) }
            .joined()
        return String(hex.prefix(max(1, length)))
    }
}
