// SPDX-License-Identifier: MIT
import PhoneDSHBot
import XCTest

final class AndroidTVGuideTests: XCTestCase {
    func testGuideFitsBudgetAndIncludesPlayOnTVContract() {
        XCTAssertEqual(AndroidTVGuide.version, 4)
        let guide = AndroidTVGuide.text(endpoint: "192.0.2.25:5555")
        XCTAssertLessThanOrEqual(guide.unicodeScalars.count, AndroidTVGuide.maxScalars)
        XCTAssertTrue(guide.contains("192.0.2.25:5555"))
        XCTAssertTrue(guide.contains("com.voicestick.tv"))
        XCTAssertTrue(guide.contains("com.tonoteam.playontv"))
        XCTAssertTrue(guide.contains("/sdcard/Android/data/com.tonoteam.playontv/files/apps/<app-id>/"))
        XCTAssertTrue(guide.contains("「帮我在电视上安装 PlayOnTV」"))
        XCTAssertTrue(guide.contains("「帮我关掉电视上的广告」"))
        XCTAssertTrue(guide.contains("api.github.com/repos/TonoTeam/PlayOnTV/releases/latest"))
        XCTAssertTrue(guide.contains("pm disable-user --user 0"))
        XCTAssertTrue(guide.contains("com.mitv.tvhome"))
        XCTAssertTrue(guide.contains("0=默认启用"))
        XCTAssertTrue(guide.contains("playontv://open/<app-id>"))
        XCTAssertTrue(guide.contains("playontv://url?src="))
        XCTAssertTrue(guide.contains("playontv://home"))
        XCTAssertTrue(guide.contains("playontv://dsu?host="))
        XCTAssertTrue(guide.contains("26760"))
        XCTAssertTrue(guide.contains("/sdk/w3c-bridge.js"))
        XCTAssertTrue(guide.contains("navigator.getGamepads()"))
        XCTAssertTrue(guide.contains("deviceorientation"))
        XCTAssertTrue(guide.contains("/sdk/motion.js"))
        XCTAssertTrue(guide.contains("/tv-vendor-three.js"))
        XCTAssertTrue(guide.contains("Chromium 66"))
        XCTAssertTrue(guide.contains("电视遥控"))
    }

    func testDecorateAppliesOnlyToAndroidTVBots() async throws {
        let decorated = AndroidTVGuide.decorate(
            persona: { _, _, _ in "base persona" },
            isAndroidTVBot: { $0 == "tv-bot" },
            endpoint: { "192.0.2.25:5555" }
        )
        let other = try await decorated("other-bot", "s1", .chat)
        XCTAssertEqual(other, "base persona")
        let tv = try await decorated("tv-bot", "s1", .chat)
        XCTAssertTrue(tv.hasPrefix("base persona\n\n"))
        XCTAssertTrue(tv.contains("playontv://open/<app-id>"))
    }

    func testAndroidTVDeviceBotKeyNamingAndLegacyAlias() {
        XCTAssertEqual(DeviceBotKey.androidTV(deviceID: "192.0.2.25:5555"), "adb:tv:192.0.2.25-5555")
        XCTAssertEqual(DeviceBotKey.androidTVDeviceID(inKey: "adb:tv:192.0.2.25-5555"), "192.0.2.25-5555")
        XCTAssertTrue(DeviceBotKey.isAndroidTVKey("adb:tv"))
        XCTAssertTrue(DeviceBotKey.isAndroidTVKey("adb:tv:192.0.2.25-5555"))
        XCTAssertFalse(DeviceBotKey.isAndroidTVKey("lan:192.0.2.25"))

        XCTAssertEqual(DeviceBotText.androidTVName(deviceLabel: nil), "Android 电视")
        XCTAssertEqual(DeviceBotText.androidTVName(deviceLabel: "Android 电视"), "Android 电视")
        XCTAssertEqual(DeviceBotText.androidTVName(deviceLabel: "MiTV-ASTP0"), "Android 电视-MiTV-ASTP0")

        let firstKey = "adb:tv:192.0.2.25-5555"
        let secondKey = "adb:tv:192.0.2.26-5555"
        XCTAssertEqual(
            DeviceBotBinding.androidTVLegacyAlias(forKey: firstKey, bindings: ["adb:tv": "bot-1"]),
            "adb:tv"
        )
        XCTAssertNil(
            DeviceBotBinding.androidTVLegacyAlias(
                forKey: secondKey,
                bindings: ["adb:tv": "bot-1", firstKey: "bot-1"]
            )
        )
    }
}
