// SPDX-License-Identifier: MIT
// Regression tests for BUG-IOS-403: VfsLogicalIndex must canonicalize symlinked
// roots (such as Darwin's /var -> /private/var) when seeding materialized sizes.

import Foundation
import XCTest
@testable import PhoneDSHLog
import PhoneDSHWire

final class VfsLogicalIndexSymlinkTests: XCTestCase {
    private func makeSymlinkedRoot() throws -> (realRoot: URL, symlinkRoot: URL) {
        let container = FileManager.default.temporaryDirectory
            .appendingPathComponent("pdsh-vfs-symlink-\(UUID().uuidString)", isDirectory: true)
        let realParent = container.appendingPathComponent("real", isDirectory: true)
        let linkParent = container.appendingPathComponent("link", isDirectory: true)
        try FileManager.default.createDirectory(at: realParent, withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(at: linkParent, withDestinationURL: realParent)
        addTeardownBlock {
            try? FileManager.default.removeItem(at: container)
        }
        return (
            realParent.appendingPathComponent("workspace", isDirectory: true),
            linkParent.appendingPathComponent("workspace", isDirectory: true)
        )
    }

    func testRelativePathMatchesResolvedEntryUnderSymlinkedRoot() throws {
        let (realRoot, symlinkRoot) = try makeSymlinkedRoot()
        let realDir = realRoot.appendingPathComponent("sub", isDirectory: true)
        try FileManager.default.createDirectory(at: realDir, withIntermediateDirectories: true)
        let realFile = realDir.appendingPathComponent("note.txt")
        try Data("abc".utf8).write(to: realFile)

        // Mimic FileManager.enumerator on Darwin returning canonical entry URLs
        // while the caller passed a symlinked root URL.
        let resolvedFile = URL(fileURLWithPath: LogFile.canonicalPath(realFile))
        XCTAssertEqual(VfsLogicalIndex.relativePath(of: resolvedFile, under: symlinkRoot),
                       "sub/note.txt")
    }

    func testSeedFromMaterializedCopyCountsFilesThroughSymlinkedRoot() throws {
        let (_, symlinkRoot) = try makeSymlinkedRoot()
        let paths = WorkspacePaths(root: symlinkRoot)
        let workspaceFile = paths.materializedWorkspaceDirectory
            .appendingPathComponent("a.bin")
        let nestedFile = paths.materializedWorkspaceDirectory
            .appendingPathComponent("nested/b.bin")
        let sessionFile = paths.materializedHomeDirectory
            .appendingPathComponent("sessions/s1/c.jsonl")

        try FileManager.default.createDirectory(
            at: nestedFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.createDirectory(
            at: sessionFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(repeating: 0x11, count: 1024).write(to: workspaceFile)
        try Data(repeating: 0x22, count: 2048).write(to: nestedFile)
        try Data(repeating: 0x33, count: 512).write(to: sessionFile)

        let quota = VfsQuota(logicalBytes: 4096, workspaceBytes: 3500,
                             sessionBytes: 2048, tmpBytes: 1024)
        let index = try VfsLogicalIndex(paths: paths,
                                        materializedUptoMseq: 0,
                                        singleFileLimitBytes: 2500,
                                        quota: quota)

        XCTAssertEqual(index.sizes["/dsh/workspace/a.bin"], 1024)
        XCTAssertEqual(index.sizes["/dsh/workspace/nested/b.bin"], 2048)
        XCTAssertEqual(index.sizes["/dsh/home/sessions/s1/c.jsonl"], 512)
        XCTAssertEqual(index.totalBytes, 3584)
        XCTAssertEqual(index.sum(of: .workspace), 3072)
        XCTAssertEqual(index.sum(of: .sessions), 512)

        // Writing 500 more bytes into workspace crosses the 3500-byte workspace quota.
        let overWorkspace = VfsMutationBody(op: .write, mode: 0o644,
                                            path: "/dsh/workspace/extra.bin",
                                            data: Data(repeating: 0x44, count: 500))
        XCTAssertThrowsError(try index.validate(overWorkspace)) { error in
            guard case LogError.vfsQuotaExceeded(let path, let bucket, let limit, let projected) = error else {
                return XCTFail("expected vfsQuotaExceeded, got \(error)")
            }
            XCTAssertEqual(path, "/dsh/workspace/extra.bin")
            XCTAssertEqual(bucket, "workspace")
            XCTAssertEqual(limit, 3500)
            XCTAssertEqual(projected, 3572)
        }

        // Appending 500 bytes to nested/b.bin (2048 bytes) crosses singleFileLimitBytes (2500).
        let overSingleFile = VfsMutationBody(op: .write, mode: 0o644,
                                             mflags: .appended, appendFrom: 2048,
                                             path: "/dsh/workspace/nested/b.bin",
                                             data: Data(repeating: 0x55, count: 500))
        XCTAssertThrowsError(try index.validate(overSingleFile)) { error in
            guard case LogError.vfsRefused(let path, let limit, let projected) = error else {
                return XCTFail("expected vfsRefused, got \(error)")
            }
            XCTAssertEqual(path, "/dsh/workspace/nested/b.bin")
            XCTAssertEqual(limit, 2500)
            XCTAssertEqual(projected, 2548)
        }
    }

    func testWorkspaceLogRestartThroughSymlinkedRootEnforcesQuota() async throws {
        let (_, symlinkRoot) = try makeSymlinkedRoot()
        let quota = VfsQuota(logicalBytes: 8192, workspaceBytes: 4096,
                             sessionBytes: 4096, tmpBytes: 4096)

        func makeConfiguration() -> WorkspaceLogConfiguration {
            var configuration = WorkspaceLogConfiguration(root: symlinkRoot,
                                                          singleFileLimitBytes: 8192,
                                                          groupCommitDelay: 0)
            configuration.vfsQuota = quota
            return configuration
        }

        // First boot: materialize 3072 bytes and advance materializedUptoMseq via closeEpoch.
        let firstBoot = try WorkspaceLog(configuration: makeConfiguration(),
                                         bootID: LogTestSupport.bootID(0x01))
        _ = try await firstBoot.recover()
        _ = try await firstBoot.append(VfsMutationBody(
            op: .write, mode: 0o644, path: "/dsh/workspace/existing.bin",
            data: Data(repeating: 0xAA, count: 3072)))
        _ = try await firstBoot.closeEpoch()

        // Cold restart: WAL tail after materializedUptoMseq is empty, so quota
        // accounting relies completely on seedFromMaterializedCopy.
        let secondBoot = try WorkspaceLog(configuration: makeConfiguration(),
                                          bootID: LogTestSupport.bootID(0x02))
        _ = try await secondBoot.recover()
        do {
            _ = try await secondBoot.append(VfsMutationBody(
                op: .write, mode: 0o644, path: "/dsh/workspace/overflow.bin",
                data: Data(repeating: 0xBB, count: 1025)))
            XCTFail("workspace quota must still be enforced after restart through symlinked root")
        } catch LogError.vfsQuotaExceeded(let path, let bucket, let limit, let projected) {
            XCTAssertEqual(path, "/dsh/workspace/overflow.bin")
            XCTAssertEqual(bucket, "workspace")
            XCTAssertEqual(limit, 4096)
            XCTAssertEqual(projected, 4097)
        }
    }
}
