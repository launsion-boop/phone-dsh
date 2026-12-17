// SPDX-License-Identifier: MIT

import Foundation

public struct XiaozhiWorkspaceError: Error, Equatable, Sendable {
    public var message: String
    public init(_ message: String) { self.message = message }
}

/// Read-only view of one Bot's workspace for the Xiaozhi tools.
///
/// `root` is the native directory that mirrors the Bot's VFS root
/// (`/dsh/workspace/.dshbot/agents/<id>`). Every path is resolved inside it:
/// absolute paths are taken relative to the root (or to the VFS root when they
/// spell it out), `..` is refused, and symlinks are resolved before the
/// containment check, so nothing outside the Bot's own workspace can be read.
/// There is no write path.
public struct XiaozhiWorkspaceReader: Sendable {
    public struct Entry: Equatable, Sendable {
        public var name: String
        public var isDirectory: Bool
        public var size: Int
    }

    public struct Listing: Equatable, Sendable {
        public var path: String
        public var entries: [Entry]
        /// Entries past ``XiaozhiWorkspaceReader/listLimit``.
        public var omitted: Int
        /// Dot-files, never listed.
        public var hidden: Int
    }

    public struct Excerpt: Equatable, Sendable {
        public var path: String
        public var text: String
        public var firstLine: Int
        public var lastLine: Int
        public var totalLines: Int
        /// The excerpt hit the character cap before ``lastLine``'s end.
        public var clipped: Bool
    }

    public static let listLimit = 60
    public static let defaultLines = 80
    public static let maxLines = 200
    public static let maxCharacters = 6000
    /// Larger files are read only from their end (`tail_lines`).
    public static let maxWholeFileBytes = 2 * 1024 * 1024
    public static let tailWindowBytes = 256 * 1024

    public let root: URL
    /// The VFS spelling of `root`, accepted as a prefix of absolute paths.
    public let vfsRoot: String?

    public init(root: URL, vfsRoot: String? = nil) {
        self.root = root
        self.vfsRoot = vfsRoot
    }

    public func list(_ path: String) throws -> Listing {
        let (url, relative) = try resolve(path)
        var isDirectory: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDirectory) else {
            if relative.isEmpty { return Listing(path: "", entries: [], omitted: 0, hidden: 0) }
            throw XiaozhiWorkspaceError("没有找到 \(relative)。")
        }
        guard isDirectory.boolValue else {
            throw XiaozhiWorkspaceError("\(relative) 是文件，不是文件夹。可以用 read_file 查看。")
        }
        let names = (try? FileManager.default.contentsOfDirectory(atPath: url.path)) ?? []
        var hidden = 0
        var entries: [Entry] = []
        for name in names {
            if name.hasPrefix(".") { hidden += 1; continue }
            let child = url.appendingPathComponent(name)
            let values = try? child.resourceValues(forKeys: [.isDirectoryKey, .fileSizeKey])
            entries.append(Entry(name: name, isDirectory: values?.isDirectory == true,
                                 size: values?.fileSize ?? 0))
        }
        entries.sort {
            if $0.isDirectory != $1.isDirectory { return $0.isDirectory }
            return $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        let omitted = max(0, entries.count - Self.listLimit)
        return Listing(path: relative, entries: Array(entries.prefix(Self.listLimit)),
                       omitted: omitted, hidden: hidden)
    }

    public func read(_ path: String, startLine: Int? = nil, maxLines: Int? = nil,
                     tailLines: Int? = nil) throws -> Excerpt {
        let (url, relative) = try resolve(path)
        guard !relative.isEmpty else { throw XiaozhiWorkspaceError("请给出要查看的文件路径。") }
        let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey, .fileSizeKey])
        if values?.isDirectory == true {
            throw XiaozhiWorkspaceError("\(relative) 是文件夹。可以用 list_files 查看里面有什么。")
        }
        guard values?.isRegularFile == true else { throw XiaozhiWorkspaceError("没有找到 \(relative)。") }
        let size = values?.fileSize ?? 0
        let tail = tailLines.map { min(max($0, 1), Self.maxLines) }

        let data: Data
        var cutAtStart = false
        if size > Self.maxWholeFileBytes {
            guard tail != nil else {
                throw XiaozhiWorkspaceError(
                    "\(relative) 太大（\(XiaozhiMCPServer.size(size))），只能用 tail_lines 看最后几行。")
            }
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            try handle.seek(toOffset: UInt64(size - Self.tailWindowBytes))
            data = handle.readData(ofLength: Self.tailWindowBytes)
            cutAtStart = true
        } else {
            data = try Data(contentsOf: url)
        }
        if data.prefix(8192).contains(0) {
            throw XiaozhiWorkspaceError("\(relative) 是二进制文件，不能按文本查看。")
        }
        var lines = String(decoding: data, as: UTF8.self)
            .split(separator: "\n", omittingEmptySubsequences: false)
            .map { $0.hasSuffix("\r") ? String($0.dropLast()) : String($0) }
        if cutAtStart, !lines.isEmpty { lines.removeFirst() }   // a partial first line
        if lines.last == "" { lines.removeLast() }
        let total = lines.count
        guard total > 0 else {
            return Excerpt(path: relative, text: "", firstLine: 0, lastLine: 0, totalLines: 0,
                           clipped: false)
        }

        let first: Int
        let count: Int
        if let tail {
            count = min(tail, total)
            first = total - count + 1
        } else {
            first = min(max(startLine ?? 1, 1), total)
            count = min(min(max(maxLines ?? Self.defaultLines, 1), Self.maxLines), total - first + 1)
        }
        var shown: [String] = []
        var used = 0
        var clipped = false
        for index in (first - 1)..<(first - 1 + count) {
            let line = lines[index]
            let cost = line.count + (shown.isEmpty ? 0 : 1)
            if used + cost > Self.maxCharacters {
                clipped = true
                // One very long line: show its start rather than nothing.
                if shown.isEmpty { shown.append(String(line.prefix(Self.maxCharacters))) }
                break
            }
            shown.append(line)
            used += cost
        }
        // A tail read of a huge file counts lines only inside the window.
        return Excerpt(path: relative, text: shown.joined(separator: "\n"), firstLine: first,
                       lastLine: first + shown.count - 1, totalLines: total, clipped: clipped)
    }

    /// Path inside the Bot workspace → (native URL, normalized relative path).
    func resolve(_ raw: String) throws -> (URL, String) {
        var path = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let vfsRoot, path == vfsRoot || path.hasPrefix(vfsRoot + "/") {
            path = String(path.dropFirst(vfsRoot.count))
        }
        let parts = path.split(separator: "/").map(String.init).filter { $0 != "." && !$0.isEmpty }
        if parts.contains("..") {
            throw XiaozhiWorkspaceError("只能查看这个 Bot 自己工作区里的文件。")
        }
        let base = root.standardizedFileURL.resolvingSymlinksInPath()
        let candidate = parts.reduce(base) { $0.appendingPathComponent($1) }
            .resolvingSymlinksInPath()
        guard candidate.path == base.path || candidate.path.hasPrefix(base.path + "/") else {
            throw XiaozhiWorkspaceError("只能查看这个 Bot 自己工作区里的文件。")
        }
        return (candidate, parts.joined(separator: "/"))
    }
}
