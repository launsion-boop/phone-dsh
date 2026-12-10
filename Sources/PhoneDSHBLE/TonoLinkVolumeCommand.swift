// SPDX-License-Identifier: MIT
import Foundation

/// A single relative change to the iPhone's current media/output volume.
public enum TonoLinkVolumeDirection: Sendable, Equatable {
    case up
    case down
}

/// Narrow, model-free voice routing for commands that have a safe one-step meaning.
/// Unknown or compound requests remain with the normal chat/UI agent path.
public enum TonoLinkVolumeIntent {
    private static let volumeUp: Set<String> = [
        "调大音量", "把音量调大", "帮我把音量调大", "增大音量", "提高音量", "调高音量",
        "音量调大一点", "音量调高一点", "音量大一点", "声音调大一点", "声音大一点", "大一点声", "大点声",
        "volumeup", "turnupthevolume", "increasevolume",
    ]
    private static let volumeDown: Set<String> = [
        "调小音量", "把音量调小", "帮我把音量调小", "减小音量", "降低音量", "调低音量",
        "音量调小一点", "音量调低一点", "音量小一点", "声音调小一点", "声音小一点", "小一点声", "小点声",
        "volumedown", "turndownthevolume", "decreasevolume",
    ]

    /// Matches only standalone, unambiguous relative volume requests. It intentionally does not
    /// interpret percentages, mute, ringer/Silent-mode wording, or compound requests.
    public static func direction(for text: String) -> TonoLinkVolumeDirection? {
        var normalized = text.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
        for wake in ["你好小智", "小智"] where normalized.hasPrefix(wake) {
            normalized.removeFirst(wake.count)
            break
        }
        normalized = String(normalized.unicodeScalars.filter {
            !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.punctuationCharacters.contains($0)
        })
        if volumeUp.contains(normalized) { return .up }
        if volumeDown.contains(normalized) { return .down }
        return nil
    }
}

/// Outcome of observing `AVAudioSession.outputVolume` after sending one HID consumer volume step.
/// Strictly read-only: observing never resends a HID key.
public struct TonoLinkVolumeObservation: Sendable, Equatable {
    public let before: Float
    public let after: Float
    public let changed: Bool
    public let atLimit: Bool
    public let samples: Int

    public init(before: Float, after: Float, changed: Bool, atLimit: Bool, samples: Int) {
        self.before = before
        self.after = after
        self.changed = changed
        self.atLimit = atLimit
        self.samples = samples
    }

    public func reply(for direction: TonoLinkVolumeDirection) -> String {
        if changed {
            return direction == .up ? "手机媒体音量已调高。" : "手机媒体音量已调低。"
        }
        if atLimit {
            return direction == .up ? "手机媒体音量已经最大。" : "手机媒体音量已经最小。"
        }
        return "音量键已发送，但系统音量没有可观察到的变化；我没有重复发送。"
    }
}

/// Bounded read-back polling for iOS `outputVolume` animation latency.
/// Replaces the single 250 ms read that falsely reported failure while the system volume HUD was still animating.
public enum TonoLinkVolumeObserver {
    public static let defaultInterval: Duration = .milliseconds(150)
    public static let defaultTimeout: Duration = .milliseconds(1500)
    public static let defaultTolerance: Float = 0.001

    public static func confirmChange(
        direction: TonoLinkVolumeDirection,
        before: Float,
        interval: Duration = defaultInterval,
        timeout: Duration = defaultTimeout,
        tolerance: Float = defaultTolerance,
        readVolume: @Sendable () -> Float,
        sleep: @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) }
    ) async -> TonoLinkVolumeObservation {
        guard before.isFinite else {
            return TonoLinkVolumeObservation(before: before, after: before, changed: false, atLimit: false, samples: 0)
        }
        let tol = (tolerance.isFinite && tolerance >= 0) ? tolerance : defaultTolerance
        let atLimit = direction == .up ? before >= 1.0 - tol : before <= tol
        if atLimit {
            return TonoLinkVolumeObservation(before: before, after: before, changed: false, atLimit: true, samples: 0)
        }

        func didChange(_ value: Float) -> Bool {
            guard value.isFinite else { return false }
            return direction == .up ? value > before + tol : value < before - tol
        }

        var last = before
        let first = readVolume()
        var samples = 1
        if first.isFinite { last = first }
        if didChange(first) {
            return TonoLinkVolumeObservation(before: before, after: first, changed: true, atLimit: false, samples: samples)
        }

        guard interval > .zero, timeout > .zero else {
            return TonoLinkVolumeObservation(before: before, after: last, changed: false, atLimit: false, samples: samples)
        }

        var elapsed: Duration = .zero
        while elapsed < timeout {
            if Task.isCancelled { break }
            let remaining = timeout - elapsed
            let step = remaining < interval ? remaining : interval
            do {
                try await sleep(step)
            } catch {
                break
            }
            if Task.isCancelled { break }
            elapsed += step
            let current = readVolume()
            samples += 1
            if current.isFinite { last = current }
            if didChange(current) {
                return TonoLinkVolumeObservation(before: before, after: current, changed: true, atLimit: false, samples: samples)
            }
        }
        return TonoLinkVolumeObservation(before: before, after: last, changed: false, atLimit: false, samples: samples)
    }
}
