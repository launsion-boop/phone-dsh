// SPDX-License-Identifier: MIT
// Presentation of the §13.2 canonical credit strings and of the cloud's ISO
// timestamps. The QA pass on the device showed `3069.37` (no grouping) and
// `May 22, 2027` (English months) inside an otherwise Chinese page; these tests
// pin the fixed rendering and the fact that the canonical value is unchanged.

import Foundation
import XCTest
@testable import PhoneDSH

final class TonoCreditPresentationTests: XCTestCase {
    // MARK: - Thousands separators

    func testGroupedKeepsFractionAndSign() {
        XCTAssertEqual(TonoCreditPresentation.grouped("3069.37"), "3,069.37")
        XCTAssertEqual(TonoCreditPresentation.grouped("4000"), "4,000")
        XCTAssertEqual(TonoCreditPresentation.grouped("6000"), "6,000")
        XCTAssertEqual(TonoCreditPresentation.grouped("30000"), "30,000")
        XCTAssertEqual(TonoCreditPresentation.grouped("0"), "0")
        XCTAssertEqual(TonoCreditPresentation.grouped("0.01"), "0.01")
        XCTAssertEqual(TonoCreditPresentation.grouped("999"), "999")
        XCTAssertEqual(TonoCreditPresentation.grouped("1000"), "1,000")
        XCTAssertEqual(TonoCreditPresentation.grouped("1234567"), "1,234,567")
        XCTAssertEqual(TonoCreditPresentation.grouped("-1.23"), "-1.23")
        XCTAssertEqual(TonoCreditPresentation.grouped("-6000"), "-6,000")
        XCTAssertEqual(TonoCreditPresentation.grouped("+6000"), "+6,000")
        // Anything that is not a number is returned untouched, never reformatted.
        XCTAssertEqual(TonoCreditPresentation.grouped("—"), "—")
        XCTAssertEqual(TonoCreditPresentation.grouped("abc"), "abc")
    }

    func testIntegerCreditsShowWithoutFraction() {
        // Whole credits: no `.00` suffix, grouped.
        XCTAssertEqual(TonoCreditPresentation.credits("4000000000"), "4,000")
        XCTAssertEqual(TonoCreditPresentation.credits("6000000000"), "6,000")
        XCTAssertEqual(TonoCreditPresentation.credits("30000000000"), "30,000")
        // A real fractional balance keeps its two decimals.
        XCTAssertEqual(TonoCreditPresentation.credits("3069370000"), "3,069.37")
        XCTAssertEqual(TonoCreditPresentation.credits("10000"), "0.01")
        XCTAssertEqual(TonoCreditPresentation.credits("-1"), "—")
    }

    func testTinyDebtNeverRoundsToZero() {
        for micro in ["1", "2", "5000", "9999"] {
            let text = TonoCreditPresentation.debt(micro)
            XCTAssertNotEqual(text, "0", micro)
            XCTAssertEqual(text, "0.01", micro)
        }
        XCTAssertEqual(TonoCreditPresentation.debt("0"), "0")
        XCTAssertEqual(TonoCreditPresentation.debt("1000000"), "1")
        XCTAssertEqual(TonoCreditPresentation.debt("1234567000"), "1,234.57")
    }

    func testDeltasAreSignedAndGrouped() {
        XCTAssertEqual(TonoCreditPresentation.delta("6000000000"), "+6,000")
        XCTAssertEqual(TonoCreditPresentation.delta("-1234567"), "-1.23")
        XCTAssertEqual(TonoCreditPresentation.delta("5000"), "+0.01")
        XCTAssertEqual(TonoCreditPresentation.delta("-5000"), "-0.01")
        XCTAssertEqual(TonoCreditPresentation.delta("0"), "0")
        XCTAssertEqual(TonoCreditPresentation.delta("3069000000"), "+3,069")
    }

    // MARK: - Chinese dates

    func testDatesAreChineseAndLocalized() {
        let shanghai = TimeZone(identifier: "Asia/Shanghai")!
        // The device showed "May 22, 2027"; the page must say this instead.
        XCTAssertEqual(TonoCreditPresentation.day("2027-05-22", timeZone: shanghai), "2027年5月22日")
        XCTAssertEqual(TonoCreditPresentation.day("2027-05-22"), "2027年5月22日")
        XCTAssertEqual(TonoCreditPresentation.day("2026-12-11T02:11:55Z", timeZone: shanghai), "2026年12月11日")
        // An instant is shown in the person's zone: 02:11Z is 10:11 in +0800.
        XCTAssertEqual(TonoCreditPresentation.dayTime("2026-12-11T02:11:55Z", timeZone: shanghai), "12月11日 10:11")
        XCTAssertEqual(TonoCreditPresentation.dayTime("2026-12-11T02:11:55.123Z", timeZone: shanghai), "12月11日 10:11")
        XCTAssertEqual(TonoCreditPresentation.usageDay("2026-12-11"), "2026年12月11日")
        // Unparseable input is shown as-is rather than as a wrong date.
        XCTAssertEqual(TonoCreditPresentation.day("not-a-date"), "not-a-date")
        XCTAssertEqual(TonoCreditPresentation.dayTime("not-a-date"), "not-a-date")
    }

    func testDateFromDateValue() {
        let shanghai = TimeZone(identifier: "Asia/Shanghai")!
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = shanghai
        let date = calendar.date(from: DateComponents(year: 2027, month: 5, day: 22))!
        XCTAssertEqual(TonoCreditPresentation.day(date, timeZone: shanghai), "2027年5月22日")
        XCTAssertEqual(TonoCreditPresentation.dayTime(date, timeZone: shanghai), "5月22日 00:00")
    }

    /// The canonical strings stay exactly what the shared golden vectors pin; the
    /// grouped form is a rendering on top of them.
    func testCanonicalFormatIsUnchanged() {
        XCTAssertEqual(TonoCreditFormat.amount("3069370000"), "3069.37")
        XCTAssertEqual(TonoCreditFormat.amount("4000000000"), "4000")
        XCTAssertEqual(TonoCreditFormat.debt("5000"), "0.01")
        XCTAssertEqual(TonoCreditFormat.delta("6000000000"), "+6000")
    }
}
