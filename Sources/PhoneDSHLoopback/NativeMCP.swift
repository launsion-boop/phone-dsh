// SPDX-License-Identifier: MIT
import Foundation

/// An in-process MCP endpoint on the existing authenticated loopback origin.
/// Implementations never bind another listener or receive unauthenticated requests.
public protocol NativeMCPServing: AnyObject, Sendable {
    func handle(_ request: LoopbackRequest) async -> NativeMCPResponse
    func cancelPendingOperations() async
}

public extension NativeMCPServing {
    func cancelPendingOperations() async {}
}

public struct NativeMCPResponse: Sendable {
    public var status: Int
    public var body: Data
    public init(status: Int = 200, body: Data = Data()) {
        self.status = status
        self.body = body
    }
}

/// When a long `/mcp/native` `tools/call` switches to SSE and how often it emits
/// keepalive comment frames (aligned with `spec/bot/v1/mcp-endpoint.md §2`).
public struct NativeMCPLongCallTiming: Equatable, Sendable {
    public var streamAfter: Duration
    public var keepaliveInterval: Duration

    public init(streamAfter: Duration = .seconds(5), keepaliveInterval: Duration = .seconds(15)) {
        self.streamAfter = streamAfter
        self.keepaliveInterval = keepaliveInterval
    }

    public static let standard = NativeMCPLongCallTiming()
}

/// Streamable HTTP SSE helpers for `/mcp/native` long `tools/call` requests (GAP-36).
public enum NativeMCPStreaming {
    public static let keepaliveBytes = Data(": keepalive\n\n".utf8)

    /// RFC 9110 explicit media-type check for `text/event-stream`.
    /// Wildcards (`*/*`, `text/*`) and `q=0` parameters are rejected.
    public static func acceptsEventStream(_ accept: String?) -> Bool {
        guard let accept, !accept.isEmpty else { return false }
        for rawRange in accept.split(separator: ",") {
            let parts = rawRange.split(separator: ";", omittingEmptySubsequences: false)
            guard let first = parts.first else { continue }
            let mediaType = first.trimmingCharacters(in: .whitespaces).lowercased()
            guard mediaType == "text/event-stream" else { continue }
            var qualityAllowed = true
            for param in parts.dropFirst() {
                let trimmed = param.trimmingCharacters(in: .whitespaces)
                guard let eq = trimmed.firstIndex(of: "=") else { continue }
                let key = trimmed[..<eq].trimmingCharacters(in: .whitespaces).lowercased()
                guard key == "q" else { continue }
                let rawValue = trimmed[trimmed.index(after: eq)...].trimmingCharacters(in: .whitespaces)
                guard let q = Double(rawValue), q.isFinite, q > 0.0 else {
                    qualityAllowed = false
                    break
                }
            }
            if qualityAllowed { return true }
        }
        return false
    }

    /// Decision table matching `spec/v1/golden/mcp-long-call/cases.json`.
    public static func streamsLongCall(
        method: String?,
        batch: Bool,
        hasID: Bool = true,
        accept: String?
    ) -> Bool {
        guard !batch, hasID, method == "tools/call" else { return false }
        return acceptsEventStream(accept)
    }

    /// Inspects an HTTP request targeting `/mcp/native` and returns whether it qualifies
    /// for long-call SSE streaming (POST, single non-batch JSON-RPC `tools/call` with `id`,
    /// and explicit `Accept: text/event-stream`).
    public static func shouldStreamLongCall(
        httpMethod: String,
        body: Data,
        accept: String?
    ) -> Bool {
        guard httpMethod == "POST", acceptsEventStream(accept) else { return false }
        guard let object = try? JSONSerialization.jsonObject(with: body) else { return false }
        guard let dict = object as? [String: Any] else { return false }
        let rpcMethod = dict["method"] as? String
        let hasID = dict.keys.contains("id")
        return streamsLongCall(method: rpcMethod, batch: false, hasID: hasID, accept: accept)
    }

    /// Formats one JSON-RPC response body as an SSE `message` event whose single `data:`
    /// line never contains raw CR or LF bytes.
    public static func eventFrame(for body: Data) -> Data {
        let singleLine = compactSingleLineJSON(body)
        var frame = Data("event: message\ndata: ".utf8)
        frame.append(singleLine)
        frame.append(Data("\n\n".utf8))
        return frame
    }

    private static func compactSingleLineJSON(_ body: Data) -> Data {
        let hasLineBreak = body.contains(0x0A) || body.contains(0x0D)
        if !hasLineBreak { return body }
        if let object = try? JSONSerialization.jsonObject(with: body, options: [.fragmentsAllowed]),
           let compact = try? JSONSerialization.data(withJSONObject: object, options: [.fragmentsAllowed]),
           !compact.contains(0x0A), !compact.contains(0x0D) {
            return compact
        }
        return Data(body.filter { $0 != 0x0A && $0 != 0x0D })
    }
}
