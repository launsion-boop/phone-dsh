// SPDX-License-Identifier: MIT

import Foundation

/// One freestanding Metalio SDK C header extracted from `FirmwareBuilder/metalio-sdk.js`.
public struct MetalioSDKHeaderFile: Equatable, Sendable {
    public let fileName: String
    public let content: String
    public let data: Data

    public init(fileName: String, content: String) {
        self.fileName = fileName
        self.content = content
        self.data = Data(content.utf8)
    }
}

public enum MetalioSDKHeadersError: Error, Equatable, Sendable, LocalizedError {
    case sdkObjectNotFound
    case malformedJSONObject
    case missingRequiredHeader(String)

    public var errorDescription: String? {
        switch self {
        case .sdkObjectNotFound:
            return "METALIO_SDK_FILES object literal not found in metalio-sdk.js"
        case .malformedJSONObject:
            return "METALIO_SDK_FILES object literal is not valid JSON"
        case .missingRequiredHeader(let key):
            return "Required Metalio SDK header missing or empty: \(key)"
        }
    }
}

/// Single-source-of-truth extractor and workspace-materialization helper for the
/// freestanding Metalio E-Ink 4 Plus SDK C headers (`app_api.h`, `app_util.h`, `decimal.h`).
///
/// The canonical header bytes live in `FirmwareBuilder/metalio-sdk.js` (`METALIO_SDK_FILES`).
/// Materializing them into each `metalio:`-bound Bot's workspace (`./imports/sdk/`) lets
/// the Bot's `Read` / `bash` tools inspect the exact ABI structs and function signatures
/// directly instead of burning trial `MetalioAppBuild` compiles.
public enum MetalioSDKHeaders {
    /// Entry name passed to `phone/importBegin` (`<botRoot>/imports/sdk/`).
    public static let entryName = "sdk"
    /// Path relative to the Bot's workspace root (`cwd`).
    public static let relativeDirectory = "imports/sdk"

    /// Canonical `(metalio-sdk.js key, output filename)` pairs materialized for Metalio Bots.
    public static let requiredHeaders: [(jsKey: String, fileName: String)] = [
        ("/sdk/app_api.h", "app_api.h"),
        ("/common/app_util.h", "app_util.h"),
        ("/common/decimal.h", "decimal.h"),
    ]

    /// Extracts `app_api.h`, `app_util.h`, and `decimal.h` directly from `metalio-sdk.js`.
    public static func extract(fromFileURL url: URL) throws -> [MetalioSDKHeaderFile] {
        let source = try String(contentsOf: url, encoding: .utf8)
        return try extract(fromJavaScriptSource: source)
    }

    /// Parses the `export const METALIO_SDK_FILES = { ... };` object literal from `metalio-sdk.js`.
    public static func extract(fromJavaScriptSource source: String) throws -> [MetalioSDKHeaderFile] {
        guard let anchorRange = source.range(of: "METALIO_SDK_FILES") else {
            throw MetalioSDKHeadersError.sdkObjectNotFound
        }
        guard let openBrace = source[anchorRange.upperBound...].firstIndex(of: "{") else {
            throw MetalioSDKHeadersError.sdkObjectNotFound
        }
        guard let closeBrace = findMatchingClosingBrace(in: source, startingAt: openBrace) else {
            throw MetalioSDKHeadersError.sdkObjectNotFound
        }
        let jsonSlice = String(source[openBrace...closeBrace])
        guard let jsonData = jsonSlice.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: jsonData) as? [String: String] else {
            throw MetalioSDKHeadersError.malformedJSONObject
        }
        var results: [MetalioSDKHeaderFile] = []
        results.reserveCapacity(requiredHeaders.count)
        for (jsKey, fileName) in requiredHeaders {
            guard let content = object[jsKey], !content.isEmpty else {
                throw MetalioSDKHeadersError.missingRequiredHeader(jsKey)
            }
            results.append(MetalioSDKHeaderFile(fileName: fileName, content: content))
        }
        return results
    }

    /// Host-disk materialized directory (`<workspaceRoot>/materialized/workspace/<relBotRoot>/imports/sdk`)
    /// corresponding to `/dsh/workspace/<relBotRoot>/imports/sdk` in the Worker VFS.
    public static func materializedSDKDirectory(
        workspaceRoot: URL,
        botID: String,
        botDataDirectory: String = BotWorkspaceLayout.defaultBotDataDirectory
    ) -> URL {
        let botRoot = BotWorkspaceLayout.botRoot(botId: botID, dataDirectory: botDataDirectory)
        let vfsPrefix = "/dsh/workspace/"
        let relativeBotRoot: String
        if botRoot.hasPrefix(vfsPrefix) {
            relativeBotRoot = String(botRoot.dropFirst(vfsPrefix.count))
        } else {
            relativeBotRoot = botRoot.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        }
        return workspaceRoot
            .appendingPathComponent("materialized", isDirectory: true)
            .appendingPathComponent("workspace", isDirectory: true)
            .appendingPathComponent(relativeBotRoot, isDirectory: true)
            .appendingPathComponent(relativeDirectory, isDirectory: true)
    }

    /// Returns `true` iff every required header already exists in the materialized Bot workspace
    /// (`imports/sdk/` or a matching `imports/sdk-*` directory) with byte-identical content.
    public static func isAlreadyMaterialized(
        files: [MetalioSDKHeaderFile],
        workspaceRoot: URL,
        botID: String,
        botDataDirectory: String = BotWorkspaceLayout.defaultBotDataDirectory
    ) -> Bool {
        let primaryDir = materializedSDKDirectory(
            workspaceRoot: workspaceRoot,
            botID: botID,
            botDataDirectory: botDataDirectory
        )
        if directoryMatches(primaryDir, files: files) {
            return true
        }
        let importsDir = primaryDir.deletingLastPathComponent()
        guard let entries = try? FileManager.default.contentsOfDirectory(atPath: importsDir.path) else {
            return false
        }
        let prefix = entryName + "-"
        for entry in entries where entry.hasPrefix(prefix) {
            let candidate = importsDir.appendingPathComponent(entry, isDirectory: true)
            if directoryMatches(candidate, files: files) {
                return true
            }
        }
        return false
    }

    /// Idempotently writes all header files into `directory`, creating parent directories as needed.
    /// Returns `true` if any file was created or updated, `false` if all files already matched.
    @discardableResult
    public static func materialize(
        files: [MetalioSDKHeaderFile],
        into directory: URL
    ) throws -> Bool {
        if directoryMatches(directory, files: files) {
            return false
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var changed = false
        for file in files {
            let target = directory.appendingPathComponent(file.fileName, isDirectory: false)
            if let existing = try? Data(contentsOf: target), existing == file.data {
                continue
            }
            try file.data.write(to: target, options: .atomic)
            changed = true
        }
        return changed
    }

    private static func directoryMatches(_ directory: URL, files: [MetalioSDKHeaderFile]) -> Bool {
        for file in files {
            let target = directory.appendingPathComponent(file.fileName, isDirectory: false)
            guard let existing = try? Data(contentsOf: target), existing == file.data else {
                return false
            }
        }
        return !files.isEmpty
    }

    private static func findMatchingClosingBrace(in text: String, startingAt start: String.Index) -> String.Index? {
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while index < text.endIndex {
            let ch = text[index]
            if inString {
                if escaped {
                    escaped = false
                } else if ch == "\\" {
                    escaped = true
                } else if ch == "\"" {
                    inString = false
                }
            } else {
                if ch == "\"" {
                    inString = true
                } else if ch == "{" {
                    depth += 1
                } else if ch == "}" {
                    depth -= 1
                    if depth == 0 {
                        return index
                    }
                }
            }
            index = text.index(after: index)
        }
        return nil
    }
}
