// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — host-only inactive VFS subtree pruning.
//
// Removes caller-nominated dead VFS subtrees (for example, archived session
// logs and workspaces left behind by deleted Bots) through standard P02 WAL
// `.remove` mutations when no Worker is running. Because `.remove` runs
// through `WorkspaceLog`, `VfsLogicalIndex`, the materialized tree, the epoch
// watermark and the next boot overlay all stay consistent with the WAL.

import Foundation
import PhoneDSHLog
import PhoneDSHWire

/// Summary of one host-only inactive VFS pruning pass.
public struct PhoneDSHVFSPruneResult: Equatable, Sendable {
    public var removedPaths: [String]
    public var lastMseq: UInt64?
    public var droppedSegments: [String]

    public init(removedPaths: [String] = [],
                lastMseq: UInt64? = nil,
                droppedSegments: [String] = []) {
        self.removedPaths = removedPaths
        self.lastMseq = lastMseq
        self.droppedSegments = droppedSegments
    }
}

/// Pure validation + WAL application helpers for host-only VFS subtree pruning.
enum VFSPathPruning {
    private static let allowedPrefixes: [String] = [
        "/dsh/home/sessions/",
        "/dsh/workspace/",
        "/dsh/home/storages/session_projcache/sessions/",
    ]

    /// Returns true only for normalized strict descendants of the permitted
    /// prune roots (never the roots themselves, never relative or escaping paths).
    static func isAllowedPath(_ path: String) -> Bool {
        guard !path.isEmpty,
              !path.contains("\0"),
              !path.hasSuffix("/"),
              !path.contains("//"),
              path.utf8.count <= WireLimits.maxPathBytes else {
            return false
        }
        guard let matchedPrefix = allowedPrefixes.first(where: { path.hasPrefix($0) }) else {
            return false
        }
        let remainder = path.dropFirst(matchedPrefix.count)
        guard !remainder.isEmpty else { return false }
        for component in remainder.split(separator: "/", omittingEmptySubsequences: false) {
            if component.isEmpty || component == "." || component == ".." {
                return false
            }
        }
        return true
    }

    static func materializedURL(for path: String, paths: WorkspacePaths) -> URL? {
        guard isAllowedPath(path) else { return nil }
        if path.hasPrefix("/dsh/home/") {
            let rel = String(path.dropFirst("/dsh/home/".count))
            return paths.materializedHomeDirectory.appendingPathComponent(rel)
        }
        if path.hasPrefix("/dsh/workspace/") {
            let rel = String(path.dropFirst("/dsh/workspace/".count))
            return paths.materializedWorkspaceDirectory.appendingPathComponent(rel)
        }
        return nil
    }

    /// Removes each existing allowed path through the WAL, closes the epoch,
    /// and compacts droppable segments. Must only be called while no Worker is
    /// running (before boot or while parked).
    static func apply(paths requestedPaths: [String],
                      workspaceRoot: URL,
                      log: WorkspaceLog) async throws -> PhoneDSHVFSPruneResult {
        guard !requestedPaths.isEmpty else { return PhoneDSHVFSPruneResult() }
        let wsPaths = WorkspacePaths(root: workspaceRoot)
        guard !FileManager.default.fileExists(atPath: wsPaths.reconcileMarkerURL.path) else {
            return PhoneDSHVFSPruneResult()
        }
        var seen = Set<String>()
        var existing: [String] = []
        for raw in requestedPaths.sorted() {
            guard isAllowedPath(raw), seen.insert(raw).inserted else { continue }
            guard let url = materializedURL(for: raw, paths: wsPaths),
                  FileManager.default.fileExists(atPath: url.path) else {
                continue
            }
            existing.append(raw)
        }
        guard !existing.isEmpty else { return PhoneDSHVFSPruneResult() }

        let mutations = existing.map { path in
            VfsMutationBody(op: .remove, mode: 0, path: path, data: Data())
        }
        let mseqs = try await log.appendBatch(mutations)
        _ = try await log.closeEpoch()
        let dropped = try await log.compactDroppableSegments()
        return PhoneDSHVFSPruneResult(
            removedPaths: existing,
            lastMseq: mseqs.last,
            droppedSegments: dropped)
    }
}
