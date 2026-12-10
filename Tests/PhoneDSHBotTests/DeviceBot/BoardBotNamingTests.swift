// SPDX-License-Identifier: MIT
import PhoneDSHBot
import XCTest

/// `spec/device/v1/device-bot.md` §5: one XiaoZhi Link board ↔ one Bot, named from the
/// fixed template plus the board's hardware suffix (`小智Link-7356`), so three boards can
/// never collapse into three identically named 「手机助手」 rows.
final class BoardBotNamingTests: XCTestCase {
    func testBoardNameUsesFixedTemplatePlusHardwareSuffix() {
        XCTAssertEqual(DeviceBotText.boardName, "小智Link")
        XCTAssertEqual(DeviceBotText.boardName(bleName: "PhoneAgent-7356"), "小智Link-7356")
        XCTAssertEqual(DeviceBotText.boardName(bleName: "TonoLink_9A02"), "小智Link-9A02")
        XCTAssertEqual(DeviceBotText.boardName(bleName: "小智Link-4C1D"), "小智Link-4C1D")
    }

    func testBoardNameFallsBackToTheTemplateWithoutASuffix() {
        XCTAssertEqual(DeviceBotText.boardName(bleName: ""), "小智Link")
        XCTAssertEqual(DeviceBotText.boardName(bleName: "PhoneAgent"), "小智Link")
        XCTAssertEqual(DeviceBotText.boardName(bleName: "   "), "小智Link")
        // A canonical MAC keeps only its last two octets, so two boards stay distinguishable.
        XCTAssertEqual(DeviceBotText.boardName(bleName: "aa:bb:cc:dd:ee:ff"), "小智Link-EEFF")
    }

    func testTwoBoardsNeverShareADefaultName() {
        let first = DeviceBotText.boardName(bleName: "PhoneAgent-7356")
        let second = DeviceBotText.boardName(bleName: "PhoneAgent-9A02")
        XCTAssertNotEqual(first, second)
        XCTAssertLessThanOrEqual(first.unicodeScalars.count, DeviceBotText.nameMaxScalars)
        XCTAssertLessThanOrEqual(second.unicodeScalars.count, DeviceBotText.nameMaxScalars)
    }
}
