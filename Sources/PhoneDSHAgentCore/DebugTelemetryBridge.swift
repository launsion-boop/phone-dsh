// SPDX-License-Identifier: MIT
import Foundation

#if DEBUG
/// Zero-dependency DEBUG-only telemetry bridge shared across host modules
/// (`PhoneDSHGateway`, `PhoneDSH`, `PhoneDSHBot`, etc.).
///
/// The App installs a concrete sink (e.g. `ADBTelemetry.record`) at launch.
/// In Release builds this symbol does not exist and emits zero code/network traffic.
public enum DebugTelemetryBridge {
    private final class SinkBox: @unchecked Sendable {
        private let lock = NSLock()
        private var sink: (@Sendable (String, [String: Any]) -> Void)?

        func install(_ handler: @escaping @Sendable (String, [String: Any]) -> Void) {
            lock.withLock { sink = handler }
        }

        func record(_ event: String, fields: [String: Any]) {
            let current = lock.withLock { sink }
            current?(event, fields)
        }
    }

    private static let box = SinkBox()

    public static func install(_ handler: @escaping @Sendable (String, [String: Any]) -> Void) {
        box.install(handler)
    }

    public static func record(_ event: String, fields: [String: Any] = [:]) {
        box.record(event, fields: fields)
    }

    public static func preview(_ text: String, maxChars: Int = 180) -> String {
        let single = text
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard single.count > maxChars else { return single }
        return String(single.prefix(maxChars)) + "…"
    }
}
#endif
