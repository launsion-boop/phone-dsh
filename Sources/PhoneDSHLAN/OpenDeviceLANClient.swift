// SPDX-License-Identifier: MIT
import Foundation

// MARK: - device.meta & Hardware Logo Models (`spec/device/v1/open-device.md` §4)

/// Built-in hardware icon presets (`open-device.md` §4.3).
public enum OpenDevicePresetLogo: String, CaseIterable, Codable, Sendable, Equatable {
    case espressif
    case robot
    case sensor
    case light
    case display
    case audio
    case `switch`
    case board
    case generic
}

/// One geometric drawing path inside a restricted `vector` hardware logo (`open-device.md` §4.3).
public struct OpenDeviceVectorPath: Sendable, Equatable {
    public let d: String
    public let fill: String?
    public let stroke: String?
    public let strokeWidth: Double?

    public init(d: String, fill: String? = nil, stroke: String? = nil, strokeWidth: Double? = nil) {
        self.d = d
        self.fill = fill
        self.stroke = stroke
        self.strokeWidth = strokeWidth
    }
}

/// Restricted vector logo (`open-device.md` §4.3): square `viewbox` 16..1024, 1..16 paths,
/// no elliptical arc `A/a` commands, ≤ 128 commands per path, |coord| ≤ viewbox * 4, ≤ 2048 B UTF-8.
public struct OpenDeviceVectorLogo: Sendable, Equatable {
    public static let maxSerializedBytes = 2048
    public static let minViewbox = 16
    public static let maxViewbox = 1024
    public static let maxPaths = 16
    public static let maxCommandsPerPath = 128

    public let viewbox: Int
    public let bg: String?
    public let paths: [OpenDeviceVectorPath]

    public init(viewbox: Int, bg: String? = nil, paths: [OpenDeviceVectorPath]) {
        self.viewbox = viewbox
        self.bg = bg
        self.paths = paths
    }
}

/// Validated custom hardware logo (`vector` or `preset`). Invalid logos degrade to `nil`
/// without blocking device connection or control (`open-device.md` §4.3).
public enum OpenDeviceLogo: Sendable, Equatable {
    case vector(OpenDeviceVectorLogo)
    case preset(OpenDevicePresetLogo)

    public static func parse(_ obj: [String: Any]) -> OpenDeviceLogo? {
        guard let type = obj["type"] as? String else { return nil }
        switch type {
        case "preset":
            guard obj.count == 2,
                  let name = obj["name"] as? String,
                  let preset = OpenDevicePresetLogo(rawValue: name) else {
                return nil
            }
            return .preset(preset)

        case "vector":
            let allowedKeys: Set<String> = ["type", "viewbox", "bg", "paths"]
            guard Set(obj.keys).isSubset(of: allowedKeys) else { return nil }
            guard let serialized = try? JSONSerialization.data(withJSONObject: obj, options: []),
                  serialized.count <= OpenDeviceVectorLogo.maxSerializedBytes else {
                return nil
            }
            guard let viewbox = strictInt(obj["viewbox"]),
                  (OpenDeviceVectorLogo.minViewbox...OpenDeviceVectorLogo.maxViewbox).contains(viewbox) else {
                return nil
            }
            let bg: String?
            if let rawBg = obj["bg"] {
                guard let bgStr = rawBg as? String, isHexRGB(bgStr) else { return nil }
                bg = bgStr
            } else {
                bg = nil
            }
            guard let rawPaths = obj["paths"] as? [[String: Any]],
                  (1...OpenDeviceVectorLogo.maxPaths).contains(rawPaths.count) else {
                return nil
            }
            let maxCoord = Double(viewbox * 4)
            let maxStrokeWidth = Double(viewbox) / 2.0
            let allowedPathKeys: Set<String> = ["d", "fill", "stroke", "stroke_width"]
            var paths: [OpenDeviceVectorPath] = []
            paths.reserveCapacity(rawPaths.count)

            for rawPath in rawPaths {
                guard Set(rawPath.keys).isSubset(of: allowedPathKeys),
                      let d = rawPath["d"] as? String,
                      isValidVectorPathData(d, maxCoord: maxCoord) else {
                    return nil
                }
                let fill: String?
                if let rawFill = rawPath["fill"] {
                    guard let fillStr = rawFill as? String, isHexRGBA(fillStr) else { return nil }
                    fill = fillStr
                } else {
                    fill = nil
                }
                let stroke: String?
                if let rawStroke = rawPath["stroke"] {
                    guard let strokeStr = rawStroke as? String, isHexRGBA(strokeStr) else { return nil }
                    stroke = strokeStr
                } else {
                    stroke = nil
                }
                guard fill != nil || stroke != nil else { return nil }

                let strokeWidth: Double?
                if let rawSW = rawPath["stroke_width"] {
                    guard let sw = strictFiniteDouble(rawSW),
                          sw > 0, sw <= maxStrokeWidth else {
                        return nil
                    }
                    strokeWidth = sw
                } else {
                    strokeWidth = nil
                }
                paths.append(OpenDeviceVectorPath(d: d, fill: fill, stroke: stroke, strokeWidth: strokeWidth))
            }
            return .vector(OpenDeviceVectorLogo(viewbox: viewbox, bg: bg, paths: paths))

        default:
            return nil
        }
    }

    private static func isHexRGB(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard bytes.count == 7, bytes[0] == 35 /* '#' */ else { return false }
        return bytes.dropFirst().allSatisfy(isHexDigit)
    }

    private static func isHexRGBA(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (bytes.count == 7 || bytes.count == 9), bytes[0] == 35 /* '#' */ else { return false }
        return bytes.dropFirst().allSatisfy(isHexDigit)
    }

    private static func isHexDigit(_ byte: UInt8) -> Bool {
        (48...57).contains(byte) || (65...70).contains(byte) || (97...102).contains(byte)
    }

    /// Validates pure geometric SVG path data per `open-device.md` §4.3:
    /// - Allowed commands: `M m L l H h V v C c S s Q q T t Z z` (NO `A/a` arcs)
    /// - Allowed characters: command letters, digits `0-9`, `+`, `-`, `.`, `e/E`, `,`, ASCII space
    /// - 1..128 command letters
    /// - Every numeric coordinate is finite with `abs(value) <= maxCoord`
    private static func isValidVectorPathData(_ d: String, maxCoord: Double) -> Bool {
        let bytes = Array(d.utf8)
        guard !bytes.isEmpty else { return false }

        let allowedCommands: Set<UInt8> = Set("MmLlHhVvCcSsQqTtZz".utf8)
        var commandCount = 0
        var idx = 0
        var sawCommandBeforeNumber = false

        while idx < bytes.count {
            let b = bytes[idx]
            if b == 32 /* ' ' */ || b == 44 /* ',' */ {
                idx += 1
                continue
            }
            if allowedCommands.contains(b) {
                commandCount += 1
                if commandCount > OpenDeviceVectorLogo.maxCommandsPerPath {
                    return false
                }
                sawCommandBeforeNumber = true
                idx += 1
                continue
            }
            // Must be the start of a number: +, -, ., or 0-9
            guard sawCommandBeforeNumber,
                  b == 43 || b == 45 || b == 46 || (48...57).contains(b) else {
                return false
            }
            let numStart = idx
            if bytes[idx] == 43 || bytes[idx] == 45 {
                idx += 1
            }
            var hasDigits = false
            while idx < bytes.count, (48...57).contains(bytes[idx]) {
                hasDigits = true
                idx += 1
            }
            if idx < bytes.count, bytes[idx] == 46 /* '.' */ {
                idx += 1
                while idx < bytes.count, (48...57).contains(bytes[idx]) {
                    hasDigits = true
                    idx += 1
                }
            }
            guard hasDigits else { return false }
            if idx < bytes.count, (bytes[idx] == 101 || bytes[idx] == 69) /* 'e'/'E' */ {
                idx += 1
                if idx < bytes.count, (bytes[idx] == 43 || bytes[idx] == 45) {
                    idx += 1
                }
                var expDigits = false
                while idx < bytes.count, (48...57).contains(bytes[idx]) {
                    expDigits = true
                    idx += 1
                }
                guard expDigits else { return false }
            }
            guard let token = String(bytes: bytes[numStart..<idx], encoding: .ascii),
                  let number = Double(token),
                  number.isFinite,
                  abs(number) <= maxCoord else {
                return false
            }
        }
        return commandCount >= 1
    }
}

/// Optional `audio_in` hint inside `device.meta` (`spec/device/v1/open-device-audio.md` §2).
public struct OpenDeviceAudioInHint: Sendable, Equatable {
    public let sampleRate: Int
    public let channels: Int
    public let codecs: [String]

    public init(sampleRate: Int = 16_000, channels: Int = 1, codecs: [String] = []) {
        self.sampleRate = sampleRate
        self.channels = channels
        self.codecs = codecs
    }

    public static let maxCodecs = 16
    public static let maxCodecLength = 32
    public static let maxSampleRate = 384_000
    public static let maxChannels = 8

    public static func parse(_ obj: [String: Any]) -> OpenDeviceAudioInHint? {
        let allowedKeys: Set<String> = ["sample_rate", "channels", "codecs"]
        guard Set(obj.keys).isSubset(of: allowedKeys) else { return nil }
        let sampleRate: Int
        if let rawSR = obj["sample_rate"] {
            guard let parsedSR = strictInt(rawSR) else { return nil }
            sampleRate = parsedSR
        } else {
            sampleRate = 16_000
        }
        let channels: Int
        if let rawCh = obj["channels"] {
            guard let parsedCh = strictInt(rawCh) else { return nil }
            channels = parsedCh
        } else {
            channels = 1
        }
        guard (1...maxSampleRate).contains(sampleRate), (1...maxChannels).contains(channels) else { return nil }
        let codecs: [String]
        if let rawCodecs = obj["codecs"] {
            guard let arr = rawCodecs as? [String],
                  arr.count <= maxCodecs,
                  arr.allSatisfy({ c in
                      let bytes = c.utf8
                      return (1...maxCodecLength).contains(bytes.count)
                          && bytes.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E })
                  }) else {
                return nil
            }
            codecs = arr
        } else {
            codecs = []
        }
        return OpenDeviceAudioInHint(sampleRate: sampleRate, channels: channels, codecs: codecs)
    }
}

/// Parsed metadata from `device.meta` (`pdsh-device-meta/1`, `spec/device/v1/open-device.md` §4.2).
public struct OpenDeviceMeta: Sendable, Equatable {
    public static let maxLANBytes = 32_768
    public static let maxTitleLength = 40
    public static let maxFwVersionLength = 32

    public static let supportedChips: Set<String> = [
        "esp32", "esp32s2", "esp32s3", "esp32s31", "esp32c3", "esp32c6",
        "esp32h2", "esp32p4", "rp2040", "nrf52", "stm32", "generic",
    ]
    public static let supportedCaps: Set<String> = [
        "mcp", "ble_link", "ota", "audio_in", "device_app", "metalio_elf_app",
    ]

    public let version: Int
    public let deviceId: String
    public let title: String
    public let chip: String
    public let fwVersion: String
    public let caps: [String]
    public let logo: OpenDeviceLogo?
    public let audioIn: OpenDeviceAudioInHint?

    public init(
        version: Int = 1,
        deviceId: String,
        title: String,
        chip: String,
        fwVersion: String,
        caps: [String],
        logo: OpenDeviceLogo? = nil,
        audioIn: OpenDeviceAudioInHint? = nil
    ) {
        self.version = version
        self.deviceId = deviceId
        self.title = title
        self.chip = chip
        self.fwVersion = fwVersion
        self.caps = caps
        self.logo = logo
        self.audioIn = audioIn
    }

    /// Parses and validates a `pdsh-device-meta/1` closed object dictionary.
    /// Invalid optional `logo` degrades cleanly to `nil` (`open-device.md` §4.3).
    public static func parse(_ obj: [String: Any]) -> OpenDeviceMeta? {
        let allowedKeys: Set<String> = ["v", "device_id", "title", "chip", "fw_version", "caps", "logo", "audio_in"]
        guard Set(obj.keys).isSubset(of: allowedKeys) else { return nil }
        guard strictInt(obj["v"]) == 1 else { return nil }
        guard let deviceId = obj["device_id"] as? String, isLowercaseUUID(deviceId) else { return nil }
        guard let title = obj["title"] as? String, isValidTitle(title) else { return nil }
        guard let chip = obj["chip"] as? String, supportedChips.contains(chip) else { return nil }
        guard let fwVersion = obj["fw_version"] as? String, isValidFwVersion(fwVersion) else { return nil }
        guard let rawCaps = obj["caps"] as? [String],
              Set(rawCaps).count == rawCaps.count,
              rawCaps.allSatisfy({ supportedCaps.contains($0) }) else {
            return nil
        }

        let logo: OpenDeviceLogo?
        if let rawLogo = obj["logo"] as? [String: Any] {
            logo = OpenDeviceLogo.parse(rawLogo)
        } else {
            logo = nil
        }

        let audioIn: OpenDeviceAudioInHint?
        if let rawAudio = obj["audio_in"] as? [String: Any] {
            audioIn = OpenDeviceAudioInHint.parse(rawAudio)
        } else {
            audioIn = nil
        }

        return OpenDeviceMeta(
            version: 1,
            deviceId: deviceId,
            title: title,
            chip: chip,
            fwVersion: fwVersion,
            caps: rawCaps,
            logo: logo,
            audioIn: audioIn
        )
    }

    public static func parse(data: Data) -> OpenDeviceMeta? {
        guard data.count <= maxLANBytes,
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return parse(obj)
    }

    private static func isLowercaseUUID(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard bytes.count == 36 else { return false }
        let dashPositions: Set<Int> = [8, 13, 18, 23]
        for (idx, b) in bytes.enumerated() {
            if dashPositions.contains(idx) {
                guard b == 45 /* '-' */ else { return false }
            } else {
                let hex = (48...57).contains(b) || (97...102).contains(b)
                guard hex else { return false }
            }
        }
        return true
    }

    private static func isValidTitle(_ value: String) -> Bool {
        guard (1...maxTitleLength).contains(value.count) else { return false }
        return value.unicodeScalars.allSatisfy { $0.value >= 0x20 && $0.value != 0x7F }
    }

    private static func isValidFwVersion(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (1...maxFwVersionLength).contains(bytes.count) else { return false }
        return bytes.allSatisfy { b in
            (48...57).contains(b) || (65...90).contains(b) || (97...122).contains(b)
                || b == 46 /* '.' */ || b == 95 /* '_' */ || b == 43 /* '+' */ || b == 45 /* '-' */
        }
    }
}

// MARK: - Strict JSON Number Helpers

private func strictInt(_ value: Any?) -> Int? {
    guard let number = value as? NSNumber else { return nil }
    guard CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    let dbl = number.doubleValue
    guard dbl.isFinite, floor(dbl) == dbl else { return nil }
    let intVal = number.intValue
    guard Double(intVal) == dbl else { return nil }
    return intVal
}

private func strictFiniteDouble(_ value: Any?) -> Double? {
    guard let number = value as? NSNumber else { return nil }
    guard CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    let dbl = number.doubleValue
    return dbl.isFinite ? dbl : nil
}

// MARK: - Client Errors

/// Non-secret errors emitted by `OpenDeviceLANClient`. Never contains Bearer tokens.
public enum OpenDeviceLANError: Error, Equatable, LocalizedError, Sendable {
    case invalidEndpoint
    case missingPin
    case missingToken
    case tlsPinFailure(LANCertificatePinDiagnostic)
    case redirectDisallowed(statusCode: Int)
    case unauthorized
    case forbiddenHost
    case httpError(statusCode: Int, code: String?, message: String?)
    case invalidResponse(String)
    case mcpRPCError(code: Int?, message: String)
    case mcpToolError(tool: String, message: String)
    case transportError(host: String, message: String)

    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint:
            return "Invalid open-device-v1 HTTPS endpoint URL"
        case .missingPin:
            return "No enrolled SPKI certificate pin found for endpoint (tls_pin_mismatch)"
        case .missingToken:
            return "No stored Bearer token found for endpoint"
        case .tlsPinFailure(let diagnostic):
            return "TLS certificate pinning failed (\(diagnostic.rawValue))"
        case .redirectDisallowed(let statusCode):
            return "HTTP redirect disallowed on authenticated LAN endpoint (HTTP \(statusCode))"
        case .unauthorized:
            return "Authentication failed (HTTP 401): invalid or rotated Bearer token"
        case .forbiddenHost:
            return "Request rejected by device (HTTP 403): Host validation failed"
        case .httpError(let statusCode, let code, let message):
            let detail = [code, message].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ": ")
            return detail.isEmpty ? "HTTP \(statusCode)" : "HTTP \(statusCode): \(detail)"
        case .invalidResponse(let detail):
            return "Invalid response from device: \(detail)"
        case .mcpRPCError(_, let message):
            return message
        case .mcpToolError(_, let message):
            return message
        case .transportError(let host, let message):
            return "HTTPS connection to \(host) failed: \(message)"
        }
    }
}

// MARK: - Scoped MCP Session

/// An initialized `open-device-v1` Streamable HTTP MCP session running over a strict SPKI-pinned `URLSession`.
public final class OpenDeviceMCPSession: @unchecked Sendable {
    public let endpoint: LANEndpoint
    public let mcpURL: URL
    public let sessionId: String?

    private let token: String
    private let client: OpenDeviceLANClient
    private let session: URLSession
    private let delegate: OpenDeviceStrictPinnedDelegate
    private let lock = NSLock()
    private var nextRequestID: Int = 2

    internal init(
        endpoint: LANEndpoint,
        mcpURL: URL,
        sessionId: String?,
        token: String,
        client: OpenDeviceLANClient,
        session: URLSession,
        delegate: OpenDeviceStrictPinnedDelegate
    ) {
        self.endpoint = endpoint
        self.mcpURL = mcpURL
        self.sessionId = sessionId
        self.token = token
        self.client = client
        self.session = session
        self.delegate = delegate
    }

    private func allocateRequestID() -> Int {
        lock.withLock {
            let id = nextRequestID
            nextRequestID += 1
            return id
        }
    }

    /// Calls MCP `tools/list` and returns the raw tool descriptor dictionaries.
    public func listTools() async throws -> [[String: Any]] {
        let payload: [String: Any] = [
            "jsonrpc": "2.0",
            "id": allocateRequestID(),
            "method": "tools/list",
            "params": [String: Any](),
        ]
        let (rpcObj, _) = try await client.performMCPRequest(
            url: mcpURL,
            endpoint: endpoint,
            token: token,
            sessionId: sessionId,
            payload: payload,
            session: session,
            delegate: delegate
        )
        if let err = rpcObj["error"] as? [String: Any] {
            let code = strictInt(err["code"])
            let msg = (err["message"] as? String) ?? "MCP tools/list failed"
            throw OpenDeviceLANError.mcpRPCError(code: code, message: OpenDeviceLANClient.scrubToken(msg, token: token))
        }
        guard let result = rpcObj["result"] as? [String: Any],
              let tools = result["tools"] as? [[String: Any]] else {
            throw OpenDeviceLANError.invalidResponse("missing result.tools in tools/list response")
        }
        guard tools.count <= OpenDeviceLANClient.maxToolsPerDevice else {
            throw OpenDeviceLANError.invalidResponse("tools/list exceeds \(OpenDeviceLANClient.maxToolsPerDevice) tools limit")
        }
        return tools
    }

    /// Calls an MCP tool via `tools/call` and returns its decoded JSON object payload
    /// (`structuredContent`, JSON decoded from `content[0].text`, or `result` itself).
    public func callTool(name: String, arguments: [String: Any] = [:]) async throws -> [String: Any] {
        let payload: [String: Any] = [
            "jsonrpc": "2.0",
            "id": allocateRequestID(),
            "method": "tools/call",
            "params": [
                "name": name,
                "arguments": arguments,
            ],
        ]
        let (rpcObj, _) = try await client.performMCPRequest(
            url: mcpURL,
            endpoint: endpoint,
            token: token,
            sessionId: sessionId,
            payload: payload,
            session: session,
            delegate: delegate
        )
        if let err = rpcObj["error"] as? [String: Any] {
            let code = strictInt(err["code"])
            let msg = (err["message"] as? String) ?? "MCP tool \(name) failed"
            throw OpenDeviceLANError.mcpRPCError(code: code, message: OpenDeviceLANClient.scrubToken(msg, token: token))
        }
        guard let result = rpcObj["result"] as? [String: Any] else {
            throw OpenDeviceLANError.invalidResponse("missing result in tools/call (\(name))")
        }
        if (result["isError"] as? Bool) == true {
            let text = OpenDeviceLANClient.extractFirstText(from: result) ?? "MCP tool \(name) returned error"
            throw OpenDeviceLANError.mcpToolError(tool: name, message: OpenDeviceLANClient.scrubToken(text, token: token))
        }
        if let structured = result["structuredContent"] as? [String: Any] {
            return structured
        }
        if let text = OpenDeviceLANClient.extractFirstText(from: result),
           let textData = text.data(using: .utf8),
           let decoded = try? JSONSerialization.jsonObject(with: textData) as? [String: Any] {
            return decoded
        }
        return result
    }

    /// Calls `device.meta` and parses `pdsh-device-meta/1`.
    /// Per `open-device.md` §4.1, devices that do not implement `device.meta` (RPC/tool error)
    /// return `nil` without failing the session.
    public func fetchDeviceMeta() async throws -> OpenDeviceMeta? {
        do {
            let obj = try await callTool(name: "device.meta", arguments: [:])
            if JSONSerialization.isValidJSONObject(obj),
               let encoded = try? JSONSerialization.data(withJSONObject: obj),
               encoded.count > OpenDeviceMeta.maxLANBytes {
                return nil
            }
            return OpenDeviceMeta.parse(obj)
        } catch OpenDeviceLANError.mcpToolError, OpenDeviceLANError.mcpRPCError {
            return nil
        }
    }
}

// MARK: - Unified Open-Device v1 LAN HTTPS + MCP Client

/// Reusable `open-device-v1` LAN HTTPS + MCP + binary streaming client.
/// Enforces strict fail-closed SPKI pinning, Keychain-only Bearer token persistence,
/// token scrubbing on all error paths, bounded response bodies, and zero HTTP redirects.
public final class OpenDeviceLANClient: Sendable {
    public static let shared = OpenDeviceLANClient()
    public static let mcpProtocolVersion = "2025-06-18"
    public static let maxToolsPerDevice = 64
    public static let maxResponseBytes = 1_048_576
    public static let defaultClientName = "phone-dsh-ios"
    public static let defaultClientVersion = "1.0.0"

    public let pinStore: LANCertificatePinStore
    public let tokenStore: OpenDeviceTokenStore
    private let clientName: String
    private let clientVersion: String
    private let maxResponseBytesLimit: Int
    private let sessionFactory: @Sendable (LANEndpoint, TimeInterval, TimeInterval, LANCertificatePinStore) -> (URLSession, OpenDeviceStrictPinnedDelegate)

    public init(
        pinStore: LANCertificatePinStore = .shared,
        tokenStore: OpenDeviceTokenStore = .shared,
        clientName: String = OpenDeviceLANClient.defaultClientName,
        clientVersion: String = OpenDeviceLANClient.defaultClientVersion
    ) {
        self.pinStore = pinStore
        self.tokenStore = tokenStore
        self.clientName = clientName
        self.clientVersion = clientVersion
        self.maxResponseBytesLimit = Self.maxResponseBytes
        self.sessionFactory = { endpoint, requestTimeout, resourceTimeout, store in
            let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(
                requestTimeout: requestTimeout,
                resourceTimeout: resourceTimeout
            )
            let delegate = OpenDeviceStrictPinnedDelegate(expectedEndpoint: endpoint, pinStore: store)
            let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
            return (session, delegate)
        }
    }

    /// Internal initializer allowing deterministic unit tests with custom `URLProtocol` session factories
    /// and response-size limits.
    internal init(
        pinStore: LANCertificatePinStore,
        tokenStore: OpenDeviceTokenStore,
        clientName: String = OpenDeviceLANClient.defaultClientName,
        clientVersion: String = OpenDeviceLANClient.defaultClientVersion,
        maxResponseBytes: Int = OpenDeviceLANClient.maxResponseBytes,
        sessionFactory: @escaping @Sendable (LANEndpoint, TimeInterval, TimeInterval, LANCertificatePinStore) -> (URLSession, OpenDeviceStrictPinnedDelegate)
    ) {
        self.pinStore = pinStore
        self.tokenStore = tokenStore
        self.clientName = clientName
        self.clientVersion = clientVersion
        self.maxResponseBytesLimit = max(1, maxResponseBytes)
        self.sessionFactory = sessionFactory
    }

    // MARK: - Enrollment & Credentials

    /// Atomically enrolls SPKI pins into `LANCertificatePinStore` and saves the Bearer token
    /// into `OpenDeviceTokenStore` (Keychain). Rolls back pin enrollment if Keychain save fails.
    @discardableResult
    public func enroll(bundle: OpenDeviceEnrollmentBundle) throws -> LANCertificatePinEntry {
        let entry = try pinStore.enroll(url: bundle.url, pins: bundle.pins)
        do {
            try tokenStore.save(token: bundle.token, host: entry.host, port: entry.port)
        } catch {
            pinStore.forget(host: entry.host, port: entry.port)
            throw error
        }
        return entry
    }

    /// Parses a `pdsh-enroll-v1` JSON string and atomically enrolls pins + Keychain Bearer token.
    @discardableResult
    public func enroll(json: String) throws -> (entry: LANCertificatePinEntry, bundle: OpenDeviceEnrollmentBundle) {
        let bundle = try OpenDeviceEnrollmentBundle.parse(json)
        let entry = try enroll(bundle: bundle)
        return (entry, bundle)
    }

    /// Atomically removes both SPKI pins and Keychain Bearer token for the endpoint.
    public func forget(url: String) {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return }
        forget(host: endpoint.host, port: endpoint.port)
    }

    public func forget(host: String, port: Int) {
        pinStore.forget(host: host, port: port)
        tokenStore.delete(host: host, port: port)
    }

    public func storedToken(forURL url: String) -> String? {
        tokenStore.load(forURL: url)
    }

    public func storedToken(host: String, port: Int) -> String? {
        tokenStore.load(host: host, port: port)
    }

    public func enrolledEntry(forURL url: String) -> LANCertificatePinEntry? {
        pinStore.entry(forURL: url)
    }

    public func enrolledEntry(forHost host: String) -> LANCertificatePinEntry? {
        guard let canonical = LANDeviceCandidate.hostname(host) else { return nil }
        return pinStore.allEntries().first(where: { $0.host == canonical })
    }

    // MARK: - MCP Session & Convenience Operations

    /// Opens a strict SPKI-pinned `URLSession`, completes MCP `initialize` + `notifications/initialized`,
    /// and invokes `operation` with the live `OpenDeviceMCPSession`.
    public func withMCPSession<T>(
        url: URL,
        token: String,
        timeout: TimeInterval = 15,
        resourceTimeout: TimeInterval = 30,
        operation: (OpenDeviceMCPSession) async throws -> T
    ) async throws -> T {
        let endpoint = try validatedPinnedEndpoint(for: url)
        return try await withPinnedSession(for: endpoint, timeout: timeout, resourceTimeout: resourceTimeout) { session, delegate in
            let sessionId = try await self.mcpInitialize(
                url: url,
                endpoint: endpoint,
                token: token,
                session: session,
                delegate: delegate
            )
            let mcpSession = OpenDeviceMCPSession(
                endpoint: endpoint,
                mcpURL: url,
                sessionId: sessionId,
                token: token,
                client: self,
                session: session,
                delegate: delegate
            )
            return try await operation(mcpSession)
        }
    }

    /// One-shot `device.meta` query over a strict pinned MCP session.
    public func fetchDeviceMeta(url: URL, token: String) async throws -> OpenDeviceMeta? {
        try await withMCPSession(url: url, token: token) { session in
            try await session.fetchDeviceMeta()
        }
    }

    /// One-shot MCP `tools/call` over a strict pinned MCP session.
    public func callTool(
        url: URL,
        token: String,
        name: String,
        arguments: [String: Any] = [:],
        timeout: TimeInterval = 15,
        resourceTimeout: TimeInterval = 30
    ) async throws -> [String: Any] {
        try await withMCPSession(url: url, token: token, timeout: timeout, resourceTimeout: resourceTimeout) { session in
            try await session.callTool(name: name, arguments: arguments)
        }
    }

    /// Executes an authenticated binary `POST` against a sibling path (e.g. `/metalio/apps/upload`
    /// or `/ota/upload`) on the same strict SPKI-pinned HTTPS origin as `mcpURL`.
    /// Returns raw `(statusCode, data)` so callers can handle endpoint-specific status codes
    /// (such as 404/405 fallback) while transport, TLS pin, and redirect checks remain fail-closed.
    public func postBinary(
        mcpURL: URL,
        path: String,
        token: String,
        headers: [String: String] = [:],
        body: Data,
        timeout: TimeInterval = 30,
        resourceTimeout: TimeInterval = 120
    ) async throws -> (statusCode: Int, data: Data) {
        let endpoint = try validatedPinnedEndpoint(for: mcpURL)
        let targetURL = try Self.siblingURL(fromMCPURL: mcpURL, path: path)

        return try await withPinnedSession(for: endpoint, timeout: timeout, resourceTimeout: resourceTimeout) { session, delegate in
            var req = URLRequest(url: targetURL)
            req.httpMethod = "POST"
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            req.setValue(String(body.count), forHTTPHeaderField: "Content-Length")
            let reservedHeaders: Set<String> = ["authorization", "content-type", "content-length", "host", "origin"]
            for (name, value) in headers {
                let lower = name.lowercased()
                if reservedHeaders.contains(lower) {
                    continue
                }
                if name.utf8.contains(where: { $0 == 0x0D || $0 == 0x0A })
                    || value.utf8.contains(where: { $0 == 0x0D || $0 == 0x0A }) {
                    continue
                }
                req.setValue(value, forHTTPHeaderField: name)
            }
            req.httpBody = body

            let (data, http) = try await self.performHTTP(
                req,
                endpoint: endpoint,
                token: token,
                session: session,
                delegate: delegate
            )
            return (http.statusCode, data)
        }
    }

    // MARK: - Internal Transport & Framing

    internal func validatedPinnedEndpoint(for url: URL) throws -> LANEndpoint {
        guard let endpoint = OpenDeviceEnrollmentBundle.canonicalEndpoint(forURL: url.absoluteString) else {
            throw OpenDeviceLANError.invalidEndpoint
        }
        guard pinStore.pins(forHost: endpoint.host, port: endpoint.port) != nil else {
            throw OpenDeviceLANError.missingPin
        }
        return endpoint
    }

    internal func withPinnedSession<T>(
        for endpoint: LANEndpoint,
        timeout: TimeInterval,
        resourceTimeout: TimeInterval,
        operation: (URLSession, OpenDeviceStrictPinnedDelegate) async throws -> T
    ) async throws -> T {
        try Task.checkCancellation()
        let (session, delegate) = sessionFactory(endpoint, timeout, resourceTimeout, pinStore)
        return try await withTaskCancellationHandler {
            var succeeded = false
            defer {
                if succeeded && !Task.isCancelled {
                    session.finishTasksAndInvalidate()
                } else {
                    session.invalidateAndCancel()
                }
            }
            let result = try await operation(session, delegate)
            succeeded = true
            return result
        } onCancel: {
            session.invalidateAndCancel()
        }
    }

    private func mcpInitialize(
        url: URL,
        endpoint: LANEndpoint,
        token: String,
        session: URLSession,
        delegate: OpenDeviceStrictPinnedDelegate
    ) async throws -> String? {
        let payload: [String: Any] = [
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": [
                "protocolVersion": Self.mcpProtocolVersion,
                "capabilities": [String: Any](),
                "clientInfo": [
                    "name": clientName,
                    "version": clientVersion,
                ],
            ],
        ]
        let (rpcObj, http) = try await performMCPRequest(
            url: url,
            endpoint: endpoint,
            token: token,
            sessionId: nil,
            payload: payload,
            session: session,
            delegate: delegate
        )
        if let err = rpcObj["error"] as? [String: Any] {
            let code = strictInt(err["code"])
            let msg = (err["message"] as? String) ?? "MCP initialize failed"
            throw OpenDeviceLANError.mcpRPCError(code: code, message: Self.scrubToken(msg, token: token))
        }
        let sessionId = Self.sanitizedSessionID(http.value(forHTTPHeaderField: "Mcp-Session-Id"))
        try await sendMCPNotification(
            url: url,
            endpoint: endpoint,
            token: token,
            sessionId: sessionId,
            method: "notifications/initialized",
            session: session,
            delegate: delegate
        )
        return sessionId
    }

    private static func sanitizedSessionID(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              trimmed.utf8.count <= 256,
              trimmed.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            return nil
        }
        return trimmed
    }

    private func sendMCPNotification(
        url: URL,
        endpoint: LANEndpoint,
        token: String,
        sessionId: String?,
        method: String,
        session: URLSession,
        delegate: OpenDeviceStrictPinnedDelegate
    ) async throws {
        try Task.checkCancellation()
        guard let body = try? JSONSerialization.data(withJSONObject: [
            "jsonrpc": "2.0",
            "method": method,
        ]) else {
            return
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json, text/event-stream", forHTTPHeaderField: "Accept")
        req.setValue(String(body.count), forHTTPHeaderField: "Content-Length")
        if let sessionId, !sessionId.isEmpty {
            req.setValue(sessionId, forHTTPHeaderField: "Mcp-Session-Id")
        }
        req.httpBody = body
        do {
            _ = try await performHTTP(
                req,
                endpoint: endpoint,
                token: token,
                session: session,
                delegate: delegate
            )
        } catch is CancellationError {
            throw CancellationError()
        } catch let err as OpenDeviceLANError {
            switch err {
            case .tlsPinFailure, .unauthorized, .forbiddenHost, .redirectDisallowed:
                throw err
            default:
                // Some minimal MCP servers return 202/204/404 for notifications/initialized; tolerate non-security failures.
                break
            }
        } catch {
            if Task.isCancelled { throw CancellationError() }
        }
    }

    internal func performMCPRequest(
        url: URL,
        endpoint: LANEndpoint,
        token: String,
        sessionId: String?,
        payload: [String: Any],
        session: URLSession,
        delegate: OpenDeviceStrictPinnedDelegate
    ) async throws -> ([String: Any], HTTPURLResponse) {
        let body = try JSONSerialization.data(withJSONObject: payload)
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json, text/event-stream", forHTTPHeaderField: "Accept")
        req.setValue(String(body.count), forHTTPHeaderField: "Content-Length")
        if let sessionId, !sessionId.isEmpty {
            req.setValue(sessionId, forHTTPHeaderField: "Mcp-Session-Id")
        }
        req.httpBody = body

        let (data, http) = try await performHTTP(
            req,
            endpoint: endpoint,
            token: token,
            session: session,
            delegate: delegate
        )
        guard (200...299).contains(http.statusCode) else {
            throw Self.classifyHTTPError(statusCode: http.statusCode, data: data, token: token)
        }
        let expectedRequestID = strictInt(payload["id"])
        guard let rpcObj = Self.decodeJSONRPCResponse(
            data: data,
            contentType: http.value(forHTTPHeaderField: "Content-Type"),
            expectedRequestID: expectedRequestID
        ) else {
            throw OpenDeviceLANError.invalidResponse("malformed JSON-RPC 2.0 response")
        }
        return (rpcObj, http)
    }

    internal func performHTTP(
        _ request: URLRequest,
        endpoint: LANEndpoint,
        token: String,
        session: URLSession,
        delegate: OpenDeviceStrictPinnedDelegate
    ) async throws -> (Data, HTTPURLResponse) {
        try Task.checkCancellation()
        let maxBytes = maxResponseBytesLimit
        do {
            let (bytes, response) = try await session.bytes(for: request, delegate: delegate)
            guard let http = response as? HTTPURLResponse else {
                throw OpenDeviceLANError.invalidResponse("non-HTTP response")
            }
            if (300...399).contains(http.statusCode) {
                throw OpenDeviceLANError.redirectDisallowed(statusCode: http.statusCode)
            }
            if http.expectedContentLength > Int64(maxBytes) {
                throw OpenDeviceLANError.invalidResponse("response body exceeds \(maxBytes) bytes limit")
            }
            var data = Data()
            if http.expectedContentLength > 0 {
                data.reserveCapacity(min(Int(http.expectedContentLength), maxBytes))
            }
            for try await byte in bytes {
                if data.count >= maxBytes {
                    throw OpenDeviceLANError.invalidResponse("response body exceeds \(maxBytes) bytes limit")
                }
                data.append(byte)
            }
            return (data, http)
        } catch let err as OpenDeviceLANError {
            throw err
        } catch {
            if let diagnostic = delegate.lastDiagnostic {
                throw OpenDeviceLANError.tlsPinFailure(diagnostic)
            }
            if error is CancellationError || (Task.isCancelled && (error as? URLError)?.code == .cancelled) {
                throw CancellationError()
            }
            let safeDesc = Self.scrubToken(error.localizedDescription, token: token)
            throw OpenDeviceLANError.transportError(host: endpoint.host, message: safeDesc)
        }
    }

    // MARK: - Static Reusable Protocol Helpers

    /// Builds a sibling HTTPS URL on the same canonical origin as an `/mcp` URL.
    public static func siblingURL(fromMCPURL mcpURL: URL, path: String) throws -> URL {
        guard path.hasPrefix("/"),
              path.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }),
              !path.utf8.contains(63) /* '?' */,
              !path.utf8.contains(35) /* '#' */,
              !path.split(separator: "/").contains(".."),
              var components = URLComponents(url: mcpURL, resolvingAgainstBaseURL: false) else {
            throw OpenDeviceLANError.invalidEndpoint
        }
        components.path = path
        components.query = nil
        components.fragment = nil
        guard let result = components.url else {
            throw OpenDeviceLANError.invalidEndpoint
        }
        return result
    }

    /// Decodes a Streamable HTTP MCP response body, supporting both `application/json`
    /// and WHATWG `text/event-stream` SSE payloads (including multi-line `data:` events).
    public static func decodeJSONRPCResponse(data: Data, contentType: String?) -> [String: Any]? {
        decodeJSONRPCResponse(data: data, contentType: contentType, expectedRequestID: nil)
    }

    internal static func decodeJSONRPCResponse(
        data: Data,
        contentType: String?,
        expectedRequestID: Int?
    ) -> [String: Any]? {
        if let direct = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            return direct
        }
        let lowerCT = contentType?.lowercased() ?? ""
        guard lowerCT.contains("text/event-stream"),
              let text = String(data: data, encoding: .utf8) else {
            return nil
        }

        var matchedIDResponse: [String: Any]?
        var lastRPCResponse: [String: Any]?
        var lastJSON: [String: Any]?
        var eventDataLines: [String] = []

        func flushEvent() {
            guard !eventDataLines.isEmpty else { return }
            let payload = eventDataLines.joined(separator: "\n")
            eventDataLines.removeAll(keepingCapacity: true)
            guard let payloadData = payload.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: payloadData) as? [String: Any] else {
                return
            }
            lastJSON = obj
            if obj["result"] != nil || obj["error"] != nil {
                lastRPCResponse = obj
            }
            if let expectedRequestID, strictInt(obj["id"]) == expectedRequestID {
                matchedIDResponse = obj
            }
        }

        func processLine(_ line: String) {
            if line.isEmpty {
                flushEvent()
                return
            }
            if line.hasPrefix(":") {
                return
            }
            if line.hasPrefix("data:") {
                var value = String(line.dropFirst("data:".count))
                if value.hasPrefix(" ") {
                    value.removeFirst()
                }
                eventDataLines.append(value)
            } else if line == "data" {
                eventDataLines.append("")
            }
        }

        let scalars = Array(text.unicodeScalars)
        var lineStart = 0
        var idx = 0
        while idx < scalars.count {
            let s = scalars[idx]
            if s == "\r" || s == "\n" {
                let line = String(String.UnicodeScalarView(scalars[lineStart..<idx]))
                processLine(line)
                if s == "\r", idx + 1 < scalars.count, scalars[idx + 1] == "\n" {
                    idx += 2
                } else {
                    idx += 1
                }
                lineStart = idx
            } else {
                idx += 1
            }
        }
        if lineStart < scalars.count {
            let line = String(String.UnicodeScalarView(scalars[lineStart..<scalars.count]))
            processLine(line)
        }
        flushEvent()

        return matchedIDResponse ?? lastRPCResponse ?? lastJSON
    }

    /// Extracts the first `text` item from an MCP `tools/call` `result.content` array.
    public static func extractFirstText(from result: [String: Any]) -> String? {
        guard let content = result["content"] as? [[String: Any]] else { return nil }
        for item in content {
            if let text = item["text"] as? String {
                return text
            }
        }
        return nil
    }

    /// Classifies a non-2xx HTTP response into a non-secret `OpenDeviceLANError`.
    public static func classifyHTTPError(statusCode: Int, data: Data, token: String) -> OpenDeviceLANError {
        if statusCode == 401 {
            return .unauthorized
        }
        if statusCode == 403 {
            return .forbiddenHost
        }
        if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let rawCode = (obj["code"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let rawMsg = ((obj["message"] as? String) ?? (obj["error"] as? String))?.trimmingCharacters(in: .whitespacesAndNewlines)
            let safeCode = rawCode.flatMap { $0.isEmpty ? nil : scrubToken($0, token: token) }
            let safeMsg = rawMsg.flatMap { $0.isEmpty ? nil : scrubToken($0, token: token) }
            return .httpError(statusCode: statusCode, code: safeCode, message: safeMsg)
        }
        let body = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let safeBody = body.isEmpty ? nil : scrubToken(String(body.prefix(160)), token: token)
        return .httpError(statusCode: statusCode, code: nil, message: safeBody)
    }

    /// RFC 3986 percent-encoding of UTF-8 text (unreserved `A-Za-z0-9-._~` left unescaped).
    public static func rfc3986Encode(_ value: String) -> String {
        var allowed = CharacterSet()
        allowed.insert(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }

    /// Replaces any occurrence of the Bearer token (raw or RFC 3986 percent-encoded) with `[REDACTED]`.
    public static func scrubToken(_ text: String, token: String) -> String {
        guard !token.isEmpty else { return text }
        var result = text.replacingOccurrences(of: token, with: "[REDACTED]")
        let encoded = rfc3986Encode(token)
        if encoded != token {
            result = result.replacingOccurrences(of: encoded, with: "[REDACTED]")
        }
        return result
    }
}
