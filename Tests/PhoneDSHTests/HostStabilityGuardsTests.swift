// SPDX-License-Identifier: MIT
// Unit tests for PhoneDSH stability guards:
//   - Unified busy-turn check before plannedRestart (main chat + all Bot sessions)
//   - Per-operation VFS refusal delta evaluation
//   - Throttled, deduplicated, path-redacted VfsRefusalError reporting

import Foundation
import XCTest
import PhoneDSH

final class HostStabilityGuardsTests: XCTestCase {

    // MARK: - Unified busy-turn check

    func testUnifiedBusyTurnCheckBlocksStallRestartWhileMainChatIsRunning() {
        let mainBusy = HostBusyTurnSnapshot(
            mainChatTurnRunning: true,
            busyBotIDs: []
        )
        XCTAssertTrue(mainBusy.hasAnyBusyTurn)
        XCTAssertFalse(mainBusy.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertFalse(mainBusy.allowsMaintenanceRestart)

        let mainAndStalledBotBusy = HostBusyTurnSnapshot(
            mainChatTurnRunning: true,
            busyBotIDs: ["agent-stalled"]
        )
        XCTAssertFalse(mainAndStalledBotBusy.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertFalse(mainAndStalledBotBusy.allowsMaintenanceRestart)
    }

    func testUnifiedBusyTurnCheckBlocksStallRestartWhileAnotherBotIsRunning() {
        let otherBotBusy = HostBusyTurnSnapshot(
            mainChatTurnRunning: false,
            busyBotIDs: ["agent-other"]
        )
        XCTAssertTrue(otherBotBusy.hasAnyBusyTurn)
        XCTAssertFalse(otherBotBusy.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertFalse(otherBotBusy.allowsMaintenanceRestart)

        let bothBotsBusy = HostBusyTurnSnapshot(
            mainChatTurnRunning: false,
            busyBotIDs: ["agent-stalled", "agent-other"]
        )
        XCTAssertFalse(bothBotsBusy.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertFalse(bothBotsBusy.allowsMaintenanceRestart)
    }

    func testUnifiedBusyTurnCheckAllowsStallRestartWhenOnlyStalledBotOrIdle() {
        let onlyStalledBot = HostBusyTurnSnapshot(
            mainChatTurnRunning: false,
            busyBotIDs: ["agent-stalled"]
        )
        XCTAssertTrue(onlyStalledBot.hasAnyBusyTurn)
        XCTAssertTrue(onlyStalledBot.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertFalse(onlyStalledBot.allowsMaintenanceRestart)

        let allIdle = HostBusyTurnSnapshot(
            mainChatTurnRunning: false,
            busyBotIDs: []
        )
        XCTAssertFalse(allIdle.hasAnyBusyTurn)
        XCTAssertTrue(allIdle.allowsTransportStallRestart(for: "agent-stalled"))
        XCTAssertTrue(allIdle.allowsMaintenanceRestart)
    }

    // MARK: - Per-operation VFS refusal delta

    func testHistoricalCumulativeVFSRefusalDoesNotTriggerFutureBotDeletionRestarts() {
        var evaluator = VFSRefusalPressureEvaluator()

        // Earlier in the process lifetime, 2 VFS refusals occurred.
        // Now the user deletes a Bot while session usage is low (10 MiB / 50 MiB)
        // and NO new refusal occurred during the deletion (baseline == current == 2).
        let shouldReclaimFirst = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 2,
            currentRefusals: 2,
            sessionBytesUsed: 10 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertFalse(shouldReclaimFirst,
                       "historical cumulative vfsRefusals > 0 with zero delta must not trigger a restart")

        // Deleting another Bot later with the same historical count also does not trigger.
        let shouldReclaimSecond = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 2,
            currentRefusals: 2,
            sessionBytesUsed: 12 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertFalse(shouldReclaimSecond)
    }

    func testPerOperationVFSRefusalDeltaTriggersOnceThenStops() {
        var evaluator = VFSRefusalPressureEvaluator()

        // A refusal occurred *during* this Bot deletion (baseline 2 -> current 3).
        let duringRefusal = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 2,
            currentRefusals: 3,
            sessionBytesUsed: 15 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertTrue(duringRefusal, "new refusal during deletion (delta=1) must trigger reclaim")

        // Next Bot deletion sees no new refusal (baseline 3 -> current 3).
        let afterRefusal = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 3,
            currentRefusals: 3,
            sessionBytesUsed: 15 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertFalse(afterRefusal)

        // Fallback when baseline is nil uses the lastObservedRefusals watermark (3).
        let nilBaselineNoDelta = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: nil,
            currentRefusals: 3,
            sessionBytesUsed: 15 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertFalse(nilBaselineNoDelta)

        let nilBaselineWithDelta = evaluator.shouldReclaimAfterOperation(
            baselineRefusals: nil,
            currentRefusals: 4,
            sessionBytesUsed: 15 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        )
        XCTAssertTrue(nilBaselineWithDelta)
    }

    func testSessionQuotaAtOrAboveEightyPercentStillTriggersReclaim() {
        var evaluator = VFSRefusalPressureEvaluator()

        XCTAssertFalse(evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 0,
            currentRefusals: 0,
            sessionBytesUsed: 39 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        ))
        XCTAssertTrue(evaluator.shouldReclaimAfterOperation(
            baselineRefusals: 0,
            currentRefusals: 0,
            sessionBytesUsed: 40 * 1_048_576,
            sessionBytesLimit: 50 * 1_048_576
        ))
    }

    // MARK: - VfsRefusalError throttling, dedup, and path redaction

    func testVFSRefusalReportingRedactsUserPathsAndFilenames() {
        let rawLine = "worker entry: host VFS resource refusal; keeping the ordered channel open "
            + "ENOSPC /dsh/workspace/private-payroll-2026-zhangsan.xlsx"
        let summary = VFSRefusalReportLimiter.parseAndRedact(rawLine)
        XCTAssertEqual(summary.code, "ENOSPC")
        XCTAssertEqual(summary.pathHash.count, 12)
        XCTAssertFalse(summary.redactedSummary.contains("payroll"))
        XCTAssertFalse(summary.redactedSummary.contains("zhangsan"))
        XCTAssertFalse(summary.redactedSummary.contains("/dsh/workspace"))
        XCTAssertTrue(summary.redactedSummary.hasPrefix("code=ENOSPC pathHash="))

        let redactedLine = VFSRefusalReportLimiter.redactPaths(in: rawLine)
        XCTAssertFalse(redactedLine.contains("private-payroll-2026-zhangsan.xlsx"))
        XCTAssertTrue(redactedLine.contains("<path:\(summary.pathHash)>"))
    }

    func testVFSRefusalReportLimiterDeduplicatesWithinCooldownAndRateLimitsBurst() {
        var limiter = VFSRefusalReportLimiter(
            dedupCooldown: 30,
            bucketCapacity: 3,
            refillInterval: 10
        )
        let t0 = Date(timeIntervalSince1970: 1_700_000_000)

        let lineA = "worker entry: host VFS resource refusal; keeping the ordered channel open ENOSPC /dsh/workspace/secret-a.txt"
        let lineB = "worker entry: host VFS resource refusal; keeping the ordered channel open ENOSPC /dsh/workspace/secret-b.txt"
        let lineC = "worker entry: host VFS resource refusal; keeping the ordered channel open EFBIG /dsh/workspace/secret-c.bin"
        let lineD = "worker entry: host VFS resource refusal; keeping the ordered channel open ENOSPC /dsh/workspace/secret-d.txt"

        // 1. First report for (ENOSPC, secret-a) succeeds.
        guard case .report(let summaryA) = limiter.evaluate(consoleText: lineA, now: t0) else {
            return XCTFail("first refusal should be reported")
        }
        XCTAssertEqual(summaryA.code, "ENOSPC")

        // 2. Immediate duplicate for the same (code, pathHash) is suppressed by cooldown.
        guard case .suppressed(let dupSummary, reason: .duplicateWithinCooldown) =
            limiter.evaluate(consoleText: lineA, now: t0.addingTimeInterval(5)) else {
            return XCTFail("duplicate refusal within cooldown must be suppressed")
        }
        XCTAssertEqual(dupSummary, summaryA)

        // 3. Two more distinct paths consume the remaining 2 bucket tokens.
        guard case .report = limiter.evaluate(consoleText: lineB, now: t0.addingTimeInterval(1)) else {
            return XCTFail("second distinct refusal within capacity should be reported")
        }
        guard case .report = limiter.evaluate(consoleText: lineC, now: t0.addingTimeInterval(2)) else {
            return XCTFail("third distinct refusal within capacity should be reported")
        }

        // 4. Fourth distinct path immediately after exhausts the bucket -> rateLimited.
        guard case .suppressed(_, reason: .rateLimited) =
            limiter.evaluate(consoleText: lineD, now: t0.addingTimeInterval(3)) else {
            return XCTFail("fourth distinct refusal exceeding bucket capacity must be rate-limited")
        }

        // 5. After refillInterval elapses, one token refills and lineD is permitted.
        guard case .report = limiter.evaluate(consoleText: lineD, now: t0.addingTimeInterval(13)) else {
            return XCTFail("refusal after token refill should be permitted")
        }

        // 6. After dedupCooldown (30s) + refill, lineA is permitted again.
        guard case .report = limiter.evaluate(consoleText: lineA, now: t0.addingTimeInterval(31)) else {
            return XCTFail("duplicate refusal after cooldown elapsed should be permitted again")
        }
    }
}
