// SPDX-License-Identifier: MIT
import XCTest
@testable import PhoneDSHBLE

/// The persisted TonoLink layout (`phone-dsh.tonolink.phone-layout.v1`) and when its learned
/// mirror route must be learned again.
final class TonoLinkPhoneLayoutTests: XCTestCase {
    private let now = Date(timeIntervalSinceReferenceDate: 800_000_000)

    func testLayoutSavedByAnOlderBuildIsNotLearned() throws {
        let legacy = Data(#"""
        {"assistiveButton":{"x":913,"y":566},"assistiveHome":{"x":662,"y":680},
         "assistiveControlCenter":{"x":826,"y":820},"mirrorButton":{"x":401,"y":564},"mirrorTarget":{"x":567,"y":579}}
        """#.utf8)
        let layout = try JSONDecoder().decode(TonoLinkPhoneLayout.self, from: legacy)
        XCTAssertNil(layout.mirrorRouteLearned)
        XCTAssertFalse(layout.mirrorRouteUsable, "another phone's defaults are never tapped blind")
        XCTAssertTrue(layout.mirrorRouteNeedsLearning(now: now))
    }

    func testLearnedRouteIsReusedForAWeekThenRelearned() {
        var layout = TonoLinkPhoneLayout()
        layout.markMirrorRouteLearned(at: now)
        XCTAssertTrue(layout.mirrorRouteUsable)
        XCTAssertFalse(layout.mirrorRouteNeedsLearning(now: now.addingTimeInterval(6 * 24 * 3600)))
        XCTAssertTrue(layout.mirrorRouteNeedsLearning(now: now.addingTimeInterval(8 * 24 * 3600)))
        XCTAssertTrue(layout.mirrorRouteUsable, "age alone does not stop a blind restart")
        XCTAssertTrue(layout.mirrorRouteNeedsLearning(now: now.addingTimeInterval(-3600)),
                      "a learning date in the future (clock change) counts as stale")
    }

    func testRouteLearnedWithoutADateIsRelearned() {
        var layout = TonoLinkPhoneLayout()
        layout.mirrorRouteLearned = true
        XCTAssertTrue(layout.mirrorRouteUsable)
        XCTAssertTrue(layout.mirrorRouteNeedsLearning(now: now))
    }

    func testInvalidatedRouteIsNeitherReplayedNorTrusted() throws {
        var layout = TonoLinkPhoneLayout()
        layout.markMirrorRouteLearned(at: now)
        layout.invalidateMirrorRoute()
        XCTAssertFalse(layout.mirrorRouteUsable)
        XCTAssertTrue(layout.mirrorRouteNeedsLearning(now: now))
        let decoded = try JSONDecoder().decode(TonoLinkPhoneLayout.self, from: JSONEncoder().encode(layout))
        XCTAssertEqual(decoded, layout)
        XCTAssertFalse(decoded.mirrorRouteUsable)
    }

    func testPhoneControlSnapshotTransitionsFromUnmirroredToReady() {
        // Initial state: USB reachable, HID idle, not mirroring and route not learned yet.
        let unmirrored = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": false], "airplay": ["mirror_active": false]],
            mirrorRouteLearned: false
        )
        XCTAssertFalse(unmirrored.isReady)
        XCTAssertEqual(unmirrored.problems.count, 1)
        XCTAssertTrue(unmirrored.problems[0].contains("还没有投屏过"))

        // User starts Screen Mirroring in Control Center -> board reports mirror_active == true.
        let mirrorActive = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": false], "airplay": ["mirror_active": true]],
            mirrorRouteLearned: false
        )
        XCTAssertTrue(mirrorActive.isReady)
        XCTAssertTrue(mirrorActive.problems.isEmpty)

        // Fresh frames arriving on local TonoLinkScreen also count as live mirroring.
        var freshStats = TonoLinkScreenStats()
        freshStats.connected = true
        freshStats.decodedFrames = 12
        freshStats.lastDecodedAgeMs = 400
        let viaFreshFrame = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": false], "airplay": ["mirror_active": false]],
            mirrorRouteLearned: false,
            screenStats: freshStats
        )
        XCTAssertTrue(viaFreshFrame.isReady)

        // A stale cached frame from an ended mirror must NOT falsely report ready.
        var staleStats = TonoLinkScreenStats()
        staleStats.connected = true
        staleStats.decodedFrames = 12
        staleStats.lastDecodedAgeMs = 12_000
        let viaStaleFrame = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": false], "airplay": ["mirror_active": false]],
            mirrorRouteLearned: false,
            screenStats: staleStats
        )
        XCTAssertFalse(viaStaleFrame.isReady)

        // Learned mirror route stays ready even while mirror_active is false.
        let viaLearnedRoute = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": false], "airplay": ["mirror_active": false]],
            mirrorRouteLearned: true
        )
        XCTAssertTrue(viaLearnedRoute.isReady)

        // Unreachable USB reports USB problem; active HID without keyboard/pointer reports HID problem.
        let usbDown = TonoLinkPhoneControlSnapshot(phoneStatus: nil, mirrorRouteLearned: true)
        XCTAssertFalse(usbDown.isReady)
        XCTAssertTrue(usbDown.problems[0].contains("连不上板子的 USB"))

        let hidMissing = TonoLinkPhoneControlSnapshot(
            phoneStatus: ["hid": ["input_mode": true, "keyboard": false, "absolute": true],
                          "airplay": ["mirror_active": true]],
            mirrorRouteLearned: true
        )
        XCTAssertFalse(hidMissing.isReady)
        XCTAssertTrue(hidMissing.problems[0].contains("键盘鼠标"))
    }
}
