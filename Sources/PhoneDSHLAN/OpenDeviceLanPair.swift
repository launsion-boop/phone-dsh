// SPDX-License-Identifier: MIT
import Foundation
import Security

/// Strict JSON tree used by the `open-device-v1` enrollment and LAN-pair decoders.
///
/// The platform JSON parser silently keeps the last of two duplicate members, so these
/// wire documents are parsed here instead: duplicate member names are rejected at every
/// depth, numbers keep their integer/non-integer distinction, and the document must be
/// one complete value with no trailing bytes (open-device.md §2.3, §2.3.1).
enum StrictJSONValue: Equatable, Sendable {
    case object([String: StrictJSONValue])
    case array([StrictJSONValue])
    case string(String)
    case integer(Int)
    case number(Double)
    case bool(Bool)
    case null
}

enum StrictJSONError: Error, Equatable, Sendable {
    case invalidUTF8
    case invalidJSON
    case duplicateMember
    case tooDeep
}

enum StrictJSON {
    static let maxDepth = 32

    static func parse(_ raw: String) throws -> StrictJSONValue {
        guard let data = raw.data(using: .utf8), String(data: data, encoding: .utf8) != nil else {
            throw StrictJSONError.invalidUTF8
        }
        var parser = Parser(bytes: Array(raw.utf8))
        let value = try parser.parseDocument()
        return value
    }

    private struct Parser {
        let bytes: [UInt8]
        var index = 0

        mutating func parseDocument() throws -> StrictJSONValue {
            skipWhitespace()
            let value = try parseValue(depth: 0)
            skipWhitespace()
            guard index == bytes.count else { throw StrictJSONError.invalidJSON }
            return value
        }

        mutating func skipWhitespace() {
            while index < bytes.count {
                switch bytes[index] {
                case 0x20, 0x09, 0x0A, 0x0D: index += 1
                default: return
                }
            }
        }

        mutating func expect(_ byte: UInt8) throws {
            guard index < bytes.count, bytes[index] == byte else { throw StrictJSONError.invalidJSON }
            index += 1
        }

        mutating func parseValue(depth: Int) throws -> StrictJSONValue {
            guard depth <= StrictJSON.maxDepth else { throw StrictJSONError.tooDeep }
            guard index < bytes.count else { throw StrictJSONError.invalidJSON }
            switch bytes[index] {
            case UInt8(ascii: "{"): return try parseObject(depth: depth)
            case UInt8(ascii: "["): return try parseArray(depth: depth)
            case UInt8(ascii: "\""): return .string(try parseString())
            case UInt8(ascii: "t"): try literal("true"); return .bool(true)
            case UInt8(ascii: "f"): try literal("false"); return .bool(false)
            case UInt8(ascii: "n"): try literal("null"); return .null
            default: return try parseNumber()
            }
        }

        mutating func literal(_ text: String) throws {
            let expected = Array(text.utf8)
            guard index + expected.count <= bytes.count,
                  Array(bytes[index..<(index + expected.count)]) == expected else {
                throw StrictJSONError.invalidJSON
            }
            index += expected.count
        }

        mutating func parseObject(depth: Int) throws -> StrictJSONValue {
            try expect(UInt8(ascii: "{"))
            skipWhitespace()
            var members: [String: StrictJSONValue] = [:]
            if index < bytes.count, bytes[index] == UInt8(ascii: "}") {
                index += 1
                return .object(members)
            }
            while true {
                skipWhitespace()
                guard index < bytes.count, bytes[index] == UInt8(ascii: "\"") else {
                    throw StrictJSONError.invalidJSON
                }
                let key = try parseString()
                guard members[key] == nil else { throw StrictJSONError.duplicateMember }
                skipWhitespace()
                try expect(UInt8(ascii: ":"))
                skipWhitespace()
                members[key] = try parseValue(depth: depth + 1)
                skipWhitespace()
                guard index < bytes.count else { throw StrictJSONError.invalidJSON }
                if bytes[index] == UInt8(ascii: ",") {
                    index += 1
                    continue
                }
                if bytes[index] == UInt8(ascii: "}") {
                    index += 1
                    return .object(members)
                }
                throw StrictJSONError.invalidJSON
            }
        }

        mutating func parseArray(depth: Int) throws -> StrictJSONValue {
            try expect(UInt8(ascii: "["))
            skipWhitespace()
            var values: [StrictJSONValue] = []
            if index < bytes.count, bytes[index] == UInt8(ascii: "]") {
                index += 1
                return .array(values)
            }
            while true {
                skipWhitespace()
                values.append(try parseValue(depth: depth + 1))
                skipWhitespace()
                guard index < bytes.count else { throw StrictJSONError.invalidJSON }
                if bytes[index] == UInt8(ascii: ",") {
                    index += 1
                    continue
                }
                if bytes[index] == UInt8(ascii: "]") {
                    index += 1
                    return .array(values)
                }
                throw StrictJSONError.invalidJSON
            }
        }

        mutating func parseString() throws -> String {
            try expect(UInt8(ascii: "\""))
            var out: [UInt8] = []
            while index < bytes.count {
                let byte = bytes[index]
                index += 1
                switch byte {
                case UInt8(ascii: "\""):
                    return String(decoding: out, as: UTF8.self)
                case UInt8(ascii: "\\"):
                    guard index < bytes.count else { throw StrictJSONError.invalidJSON }
                    let escape = bytes[index]
                    index += 1
                    switch escape {
                    case UInt8(ascii: "\""): out.append(UInt8(ascii: "\""))
                    case UInt8(ascii: "\\"): out.append(UInt8(ascii: "\\"))
                    case UInt8(ascii: "/"): out.append(UInt8(ascii: "/"))
                    case UInt8(ascii: "b"): out.append(0x08)
                    case UInt8(ascii: "f"): out.append(0x0C)
                    case UInt8(ascii: "n"): out.append(0x0A)
                    case UInt8(ascii: "r"): out.append(0x0D)
                    case UInt8(ascii: "t"): out.append(0x09)
                    case UInt8(ascii: "u"):
                        let scalar = try parseUnicodeEscape()
                        appendScalar(scalar, to: &out)
                    default:
                        throw StrictJSONError.invalidJSON
                    }
                case 0x00...0x1F:
                    throw StrictJSONError.invalidJSON
                default:
                    out.append(byte)
                }
            }
            throw StrictJSONError.invalidJSON
        }

        mutating func parseUnicodeEscape() throws -> UInt32 {
            var value: UInt32 = 0
            for _ in 0..<4 {
                guard index < bytes.count else { throw StrictJSONError.invalidJSON }
                let digit = bytes[index]
                index += 1
                let nibble: UInt32
                switch digit {
                case UInt8(ascii: "0")...UInt8(ascii: "9"): nibble = UInt32(digit - UInt8(ascii: "0"))
                case UInt8(ascii: "a")...UInt8(ascii: "f"): nibble = UInt32(digit - UInt8(ascii: "a")) + 10
                case UInt8(ascii: "A")...UInt8(ascii: "F"): nibble = UInt32(digit - UInt8(ascii: "A")) + 10
                default: throw StrictJSONError.invalidJSON
                }
                value = value << 4 | nibble
            }
            return value
        }

        mutating func appendScalar(_ scalar: UInt32, to out: inout [UInt8]) {
            // JSON strings may carry a raw UTF-16 surrogate pair; encode as one scalar.
            var value = scalar
            if (0xD800...0xDBFF).contains(scalar),
               index + 6 <= bytes.count,
               bytes[index] == UInt8(ascii: "\\"),
               bytes[index + 1] == UInt8(ascii: "u") {
                let saved = index
                index += 2
                if let low = try? parseUnicodeEscape(), (0xDC00...0xDFFF).contains(low) {
                    value = 0x10000 + ((scalar - 0xD800) << 10) + (low - 0xDC00)
                } else {
                    index = saved
                }
            }
            if let unicode = Unicode.Scalar(value) {
                out.append(contentsOf: Array(String(Character(unicode)).utf8))
            }
        }

        mutating func parseNumber() throws -> StrictJSONValue {
            let start = index
            if index < bytes.count, bytes[index] == UInt8(ascii: "-") { index += 1 }
            guard index < bytes.count else { throw StrictJSONError.invalidJSON }
            if bytes[index] == UInt8(ascii: "0") {
                index += 1
            } else {
                guard (UInt8(ascii: "1")...UInt8(ascii: "9")).contains(bytes[index]) else {
                    throw StrictJSONError.invalidJSON
                }
                while index < bytes.count, (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(bytes[index]) {
                    index += 1
                }
            }
            var isInteger = true
            if index < bytes.count, bytes[index] == UInt8(ascii: ".") {
                isInteger = false
                index += 1
                let digitsStart = index
                while index < bytes.count, (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(bytes[index]) {
                    index += 1
                }
                guard index > digitsStart else { throw StrictJSONError.invalidJSON }
            }
            if index < bytes.count, bytes[index] == UInt8(ascii: "e") || bytes[index] == UInt8(ascii: "E") {
                isInteger = false
                index += 1
                if index < bytes.count, bytes[index] == UInt8(ascii: "+") || bytes[index] == UInt8(ascii: "-") {
                    index += 1
                }
                let digitsStart = index
                while index < bytes.count, (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(bytes[index]) {
                    index += 1
                }
                guard index > digitsStart else { throw StrictJSONError.invalidJSON }
            }
            let text = String(decoding: bytes[start..<index], as: UTF8.self)
            if isInteger, let integer = Int(text) {
                return .integer(integer)
            }
            guard let double = Double(text), double.isFinite else { throw StrictJSONError.invalidJSON }
            return .number(double)
        }
    }
}

// MARK: - pdsh-lan-pair-v1 (open-device.md §2.3.1)

/// Non-secret validation errors; never embeds the pair secret or any credential.
public enum OpenDeviceLanPairError: Error, Equatable, LocalizedError, Sendable {
    case payloadTooLarge
    case invalidJSON
    case invalidSchema
    case invalidClientName
    case invalidPairSecret
    case invalidResponse

    public var errorDescription: String? {
        switch self {
        case .payloadTooLarge: return "LAN pairing payload exceeds its size limit"
        case .invalidJSON: return "LAN pairing payload is not one complete JSON value"
        case .invalidSchema: return "LAN pairing payload must be a closed pdsh-lan-pair-v1 object"
        case .invalidClientName: return "clientName must be 1..32 characters without control characters"
        case .invalidPairSecret: return "pairSecret must be 32 lowercase hex characters (128 bits)"
        case .invalidResponse: return "LAN pairing response is not a closed pdsh-lan-pair-v1 response"
        }
    }
}

/// Validated `POST /pair/request` body.
public struct OpenDeviceLanPairRequest: Sendable, Equatable {
    public static let maxJsonBytes = 512
    public static let pairSecretHexLength = 32
    public static let maxClientNameScalars = 32

    public let clientName: String
    public let pairSecret: String

    public init(clientName: String, pairSecret: String) throws {
        guard Self.isValidClientName(clientName) else { throw OpenDeviceLanPairError.invalidClientName }
        guard Self.isValidPairSecret(pairSecret) else { throw OpenDeviceLanPairError.invalidPairSecret }
        self.clientName = clientName
        self.pairSecret = pairSecret
    }

    /// Canonical compact wire form: `{"v":1,"clientName":"…","pairSecret":"…"}` in that member order.
    public var encoded: Data {
        let name = OpenDeviceLanPairJSON.escape(clientName)
        return Data("{\"v\":1,\"clientName\":\"\(name)\",\"pairSecret\":\"\(pairSecret)\"}".utf8)
    }

    public static func parse(_ raw: String) throws -> OpenDeviceLanPairRequest {
        guard raw.utf8.count <= maxJsonBytes else { throw OpenDeviceLanPairError.payloadTooLarge }
        let value: StrictJSONValue
        do {
            value = try StrictJSON.parse(raw)
        } catch StrictJSONError.duplicateMember {
            throw OpenDeviceLanPairError.invalidSchema
        } catch {
            throw OpenDeviceLanPairError.invalidJSON
        }
        guard case .object(let members) = value,
              Set(members.keys) == ["v", "clientName", "pairSecret"],
              case .integer(let version)? = members["v"], version == 1,
              case .string(let clientName)? = members["clientName"],
              case .string(let pairSecret)? = members["pairSecret"] else {
            throw OpenDeviceLanPairError.invalidSchema
        }
        return try OpenDeviceLanPairRequest(clientName: clientName, pairSecret: pairSecret)
    }

    public static func isValidPairSecret(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard bytes.count == pairSecretHexLength else { return false }
        return bytes.allSatisfy { (0x30...0x39).contains($0) || (0x61...0x66).contains($0) }
    }

    public static func isValidClientName(_ value: String) -> Bool {
        guard !value.isEmpty, value.count <= maxClientNameScalars else { return false }
        return value.unicodeScalars.allSatisfy { $0.value >= 0x20 && $0.value != 0x7F }
    }

    /// 128-bit CSPRNG secret, lowercase hex.
    public static func generatePairSecret() -> String? {
        var bytes = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { return nil }
        return bytes.map { String(format: "%02x", $0) }.joined()
    }
}

/// Validated `POST /pair/poll` body.
public struct OpenDeviceLanPairPoll: Sendable, Equatable {
    public static let maxJsonBytes = 256

    public let pairSecret: String

    public init(pairSecret: String) throws {
        guard OpenDeviceLanPairRequest.isValidPairSecret(pairSecret) else {
            throw OpenDeviceLanPairError.invalidPairSecret
        }
        self.pairSecret = pairSecret
    }

    public var encoded: Data {
        Data("{\"v\":1,\"pairSecret\":\"\(pairSecret)\"}".utf8)
    }

    public static func parse(_ raw: String) throws -> OpenDeviceLanPairPoll {
        guard raw.utf8.count <= maxJsonBytes else { throw OpenDeviceLanPairError.payloadTooLarge }
        let value: StrictJSONValue
        do {
            value = try StrictJSON.parse(raw)
        } catch StrictJSONError.duplicateMember {
            throw OpenDeviceLanPairError.invalidSchema
        } catch {
            throw OpenDeviceLanPairError.invalidJSON
        }
        guard case .object(let members) = value,
              Set(members.keys) == ["v", "pairSecret"],
              case .integer(let version)? = members["v"], version == 1,
              case .string(let pairSecret)? = members["pairSecret"] else {
            throw OpenDeviceLanPairError.invalidSchema
        }
        return try OpenDeviceLanPairPoll(pairSecret: pairSecret)
    }
}

/// Parsed `POST /pair/request` / `POST /pair/poll` response.
public enum OpenDeviceLanPairResponse: Sendable, Equatable {
    case pending(expiresIn: Int?)
    case denied
    case expired
    case approved(OpenDeviceEnrollmentBundle)
    case error(code: String, message: String?)

    /// Strict decoder for the closed response object (open-device.md §2.3.1).
    public static func parse(_ raw: String) throws -> OpenDeviceLanPairResponse {
        let value: StrictJSONValue
        do {
            value = try StrictJSON.parse(raw)
        } catch StrictJSONError.duplicateMember {
            throw OpenDeviceLanPairError.invalidSchema
        } catch {
            throw OpenDeviceLanPairError.invalidJSON
        }
        guard case .object(let members) = value else { throw OpenDeviceLanPairError.invalidSchema }
        guard case .bool(let ok)? = members["ok"] else { throw OpenDeviceLanPairError.invalidSchema }
        if ok {
            guard case .string(let status)? = members["status"] else {
                throw OpenDeviceLanPairError.invalidSchema
            }
            switch status {
            case "pending", "denied", "expired":
                guard Set(members.keys).isSubset(of: ["ok", "status", "expiresIn"]) else {
                    throw OpenDeviceLanPairError.invalidSchema
                }
                var expiresIn: Int?
                if let rawExpires = members["expiresIn"] {
                    guard case .integer(let seconds) = rawExpires, (10...300).contains(seconds) else {
                        throw OpenDeviceLanPairError.invalidSchema
                    }
                    expiresIn = seconds
                }
                if status == "denied" { return .denied }
                if status == "expired" { return .expired }
                return .pending(expiresIn: expiresIn)
            case "approved":
                guard Set(members.keys) == ["ok", "status", "enrollment"],
                      case .object(let enrollment)? = members["enrollment"] else {
                    throw OpenDeviceLanPairError.invalidSchema
                }
                guard case .string(let url)? = enrollment["url"],
                      case .array(let pinValues)? = enrollment["pins"],
                      case .string(let token)? = enrollment["token"],
                      case .integer(let version)? = enrollment["v"], version == 1,
                      Set(enrollment.keys) == ["v", "url", "pins", "token"] else {
                    throw OpenDeviceLanPairError.invalidSchema
                }
                var pins: [String] = []
                for item in pinValues {
                    guard case .string(let pin) = item else { throw OpenDeviceLanPairError.invalidSchema }
                    pins.append(pin)
                }
                do {
                    return .approved(try OpenDeviceEnrollmentBundle(url: url, pinStrings: pins, token: token))
                } catch {
                    throw OpenDeviceLanPairError.invalidResponse
                }
            default:
                throw OpenDeviceLanPairError.invalidSchema
            }
        }
        guard Set(members.keys).isSubset(of: ["ok", "code", "message"]),
              case .string(let code)? = members["code"],
              ["bad_request", "unsupported_media_type", "pair_busy", "pair_not_found"].contains(code) else {
            throw OpenDeviceLanPairError.invalidSchema
        }
        var message: String?
        if let rawMessage = members["message"] {
            guard case .string(let text) = rawMessage, (1...160).contains(text.count) else {
                throw OpenDeviceLanPairError.invalidSchema
            }
            message = text
        }
        return .error(code: code, message: message)
    }
}

enum OpenDeviceLanPairJSON {
    /// RFC 8259 string escaping (control characters use the short forms; all other scalars
    /// stay raw UTF-8). The canonical encoder never reorders members.
    static func escape(_ value: String) -> String {
        var out = ""
        out.reserveCapacity(value.utf8.count)
        for scalar in value.unicodeScalars {
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\u{08}": out += "\\b"
            case "\u{0C}": out += "\\f"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if scalar.value < 0x20 {
                    out += String(format: "\\u%04x", scalar.value)
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        return out
    }
}
