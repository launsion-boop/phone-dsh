// SPDX-License-Identifier: MIT
// Universal DEBUG page & feature telemetry for the probe app.
//
// Two levels, both opt-in and both free in Release:
//  - `DebugTelemetry.pageAppear/pageDisappear` and the `.trackDebugPage(_:)` view
//    modifier record `ui.page.*` for every page, sheet and full-screen cover, so
//    a report says which screen the person was on and for how long;
//  - `DebugTelemetry.action/result` record `feature.<domain>.<action>` for the
//    feature points inside those pages (a tap, a network outcome, an error).
//
// Everything lands in `ADBTelemetry`, the DEBUG-only 80-event ring the in-app
// issue reporter attaches to a report. No field stripping happens here: the
// caller decides what is safe to name, and long strings stay bounded through
// `ADBTelemetry.preview`. Under `!DEBUG` every method and the modifier are a
// complete no-op — no ring entry, no formatting, no network traffic — so the
// Release binary is the same as before this file existed.

import Foundation
import SwiftUI
#if DEBUG
import PhoneDSHADB
#endif

enum DebugTelemetry {
    // MARK: - Pages

    static func pageAppear(_ page: String, fields: [String: Any] = [:]) {
        #if DEBUG
        var payload = fields
        payload["page"] = page
        ADBTelemetry.record("ui.page.appear", fields: payload)
        #endif
    }

    static func pageDisappear(_ page: String, durationMs: Int, fields: [String: Any] = [:]) {
        #if DEBUG
        var payload = fields
        payload["page"] = page
        payload["duration_ms"] = durationMs
        ADBTelemetry.record("ui.page.disappear", fields: payload)
        #endif
    }

    // MARK: - Feature points

    static func action(_ feature: String, _ action: String, fields: [String: Any] = [:]) {
        #if DEBUG
        ADBTelemetry.record("feature.\(feature).\(action)", fields: fields)
        #endif
    }

    static func result(_ feature: String, _ action: String, ok: Bool, durationMs: Int? = nil,
                       error: String? = nil, fields: [String: Any] = [:]) {
        #if DEBUG
        var payload = fields
        payload["ok"] = ok
        if let durationMs { payload["duration_ms"] = durationMs }
        if let error, !error.isEmpty {
            payload["error"] = ADBTelemetry.preview(error, maxChars: 200)
        }
        ADBTelemetry.record("feature.\(feature).\(action).result", fields: payload)
        #endif
    }

    // MARK: - Field helpers

    /// A bounded, single-line rendering for a field that carries user, device or
    /// network text. Debug builds truncate; Release returns the input unchanged
    /// so a shared call site stays type-correct without any work.
    static func text(_ value: String, maxChars: Int = 120) -> String {
        #if DEBUG
        return ADBTelemetry.preview(value, maxChars: maxChars)
        #else
        return value
        #endif
    }

    static func ms(_ duration: Duration) -> Int {
        #if DEBUG
        let components = duration.components
        return max(0, Int(components.seconds * 1000 + components.attoseconds / 1_000_000_000_000_000))
        #else
        return 0
        #endif
    }

    static func ms(since start: Date) -> Int {
        #if DEBUG
        return max(0, Int(Date().timeIntervalSince(start) * 1000))
        #else
        return 0
        #endif
    }
}

#if DEBUG
/// One page's lifetime. `onAppear` can fire again after a background/foreground
/// cycle, so the timestamp resets there and `duration_ms` measures the last
/// visible stretch only.
private struct DebugPageTracker: ViewModifier {
    let page: String
    let fields: [String: Any]
    @State private var appearedAt = Date()

    func body(content: Content) -> some View {
        content
            .onAppear {
                appearedAt = Date()
                DebugTelemetry.pageAppear(page, fields: fields)
            }
            .onDisappear {
                DebugTelemetry.pageDisappear(
                    page,
                    durationMs: DebugTelemetry.ms(since: appearedAt),
                    fields: fields
                )
            }
    }
}

extension View {
    /// Records `ui.page.appear` / `ui.page.disappear` for one page, sheet or
    /// full-screen cover. Release builds get `self` back unchanged.
    func trackDebugPage(_ page: String, fields: [String: Any] = [:]) -> some View {
        modifier(DebugPageTracker(page: page, fields: fields))
    }
}
#else
extension View {
    /// Release: no wrapper view, no `onAppear`/`onDisappear` pair, no state.
    @inline(__always)
    func trackDebugPage(_ page: String, fields: [String: Any] = [:]) -> some View { self }
}
#endif
