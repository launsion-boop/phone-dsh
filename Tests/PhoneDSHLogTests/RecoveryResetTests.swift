// SPDX-License-Identifier: MIT
// PhoneDSHLog: the mid-materialization reset keeps the tree and drops the WAL.

import Foundation
import XCTest
@testable import PhoneDSHLog

final class RecoveryResetTests: XCTestCase {
    private func root() throws -> URL {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("pdsh-reset-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root.appendingPathComponent("wal"),
                                                withIntermediateDirectories: true)
        return root
    }

    func testAdoptMaterializedTreeDropsTheRetainedWAL() throws {
        let root = try root()
        defer { try? FileManager.default.removeItem(at: root) }
        let wal = root.appendingPathComponent("wal")
        let retained = wal.appendingPathComponent("00000001.000000.xlwal")
        let openEpoch = wal.appendingPathComponent("00000002.000000.xlwal")
        try Data([1, 2, 3]).write(to: retained)
        try Data([4, 5, 6]).write(to: openEpoch)

        let store = ManifestStore(root: root)
        let manifest = Manifest(bootID: "9a2a4dccccb58486fed0c3f9dd6fbff6",
                                materializedUptoMseq: 17,
                                lastMseq: 19,
                                lastDurableEpoch: 1,
                                segments: [ManifestSegment(file: "wal/00000001.000000.xlwal",
                                                           epoch: 1, firstMseq: 1, lastMseq: 5)])
        try store.write(manifest)

        let watermark = try RecoveryReset.adoptMaterializedTree(root: root)
        XCTAssertEqual(watermark, 17)
        XCTAssertFalse(FileManager.default.fileExists(atPath: retained.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: openEpoch.path))
        let rewritten = try XCTUnwrap(store.read())
        XCTAssertEqual(rewritten.segments, [])
        XCTAssertEqual(rewritten.materializedUptoMseq, 17)
        XCTAssertEqual(rewritten.lastMseq, 19)
    }

    func testOnlyTheMaterializedDivergenceIsRecognised() {
        XCTAssertTrue(LogError.corrupt(
            "materialized copy diverges from the retained WAL: contentMismatch x")
            .isMaterializedDivergence)
        XCTAssertFalse(LogError.corrupt("manifest.json is not valid").isMaterializedDivergence)
        XCTAssertFalse(LogError.quotaExceeded(resource: .wal, limit: 1, used: 2)
            .isMaterializedDivergence)
    }

    // BUG-IOS-345: an uncommitted tail WAL (watermark below the tail, a torn
    // tail, a missing blob) is recoverable by adopting the durable materialized
    // tree; corrupt/missing `manifest.json` and an uncovered epoch fence are not.
    func testRecoverableByAdoptingMaterializedTreeCoversUncommittedTailCorruption() async throws {
        XCTAssertTrue(LogError.corrupt(
            "the materialized watermark 3330 is below the WAL tail 3391 without a pending VFS_RESYNC")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertTrue(LogError.corrupt("blob abcdef referenced by a retained record is missing")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertTrue(LogError.materializationFailed("missing base")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertFalse(LogError.corrupt("manifest.json is missing")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertFalse(LogError.corrupt("manifest.json is not valid")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertFalse(LogError.epochCoverageFailed("the durable fence is below the WAL tail")
            .isRecoverableByAdoptingMaterializedTree)
        XCTAssertFalse(LogError.quotaExceeded(resource: .wal, limit: 1, used: 2)
            .isRecoverableByAdoptingMaterializedTree)
    }

    /// End-to-end: after adopting the materialized tree the log boots cleanly
    /// from the adopted watermark, with the unprovable tail dropped.
    func testAdoptingTheTreeHealsAnUncommittedTailBoot() async throws {
        let root = try root()
        defer { try? FileManager.default.removeItem(at: root) }
        let wal = root.appendingPathComponent("wal")
        try Data([1, 2, 3]).write(to: wal.appendingPathComponent("00000177.000000.xlwal"))
        try Data([4, 5, 6]).write(to: wal.appendingPathComponent("00000178.000000.xlwal"))
        let store = ManifestStore(root: root)
        try store.write(Manifest(bootID: "967b33f550caeab9d62220e51ea35f83",
                                 materializedUptoMseq: 3330,
                                 lastMseq: 3330,
                                 lastDurableEpoch: 177,
                                 segments: [ManifestSegment(file: "wal/00000177.000000.xlwal",
                                                            epoch: 177, firstMseq: 3287, lastMseq: 3330)]))
        let watermark = try RecoveryReset.adoptMaterializedTree(root: root)
        XCTAssertEqual(watermark, 3330)
        let log = try WorkspaceLog(configuration: WorkspaceLogConfiguration(root: root),
                                   bootID: Data(repeating: 0xAA, count: 16))
        let report = try await log.recover()
        XCTAssertEqual(report.materializedUptoMseq, 3330)
        XCTAssertEqual(report.nextMseq, 3331)
    }
}
