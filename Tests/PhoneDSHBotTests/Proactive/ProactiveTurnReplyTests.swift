// SPDX-License-Identifier: MIT

import Foundation
import XCTest
@testable import PhoneDSHBot

final class ProactiveTurnReplyTests: XCTestCase {
    func testCandidateShape() throws {
        let c = try XCTUnwrap(ProactiveSources.turnReplyCandidate(
            botId: "bot-b", botName: " 小智 ", sessionId: "sess-1", turn: "3", seq: 41,
            text: "明天上海多云，\n\n  18–24°C。 ", now: 1_778_587_200_000))
        XCTAssertEqual(c.id, "task-done:reply:sess-1:3")
        XCTAssertEqual(c.dedupeKey, c.id)
        XCTAssertEqual(c.kind, .taskDone)
        XCTAssertEqual(c.trigger, "turn.end")
        XCTAssertEqual(c.taskId, "reply:sess-1:3")
        XCTAssertEqual(c.status, "completed")
        XCTAssertEqual(c.title, "XiaoZhi Bot · 小智")
        XCTAssertEqual(c.body, "明天上海多云， 18–24°C。")
        XCTAssertEqual(c.rowId, "e-sess-1-41")
    }

    func testEmptyNameAndEmptyText() {
        let c = ProactiveSources.turnReplyCandidate(
            botId: "b", botName: "  ", sessionId: "s", turn: "1", seq: 2, text: "hi", now: 1)
        XCTAssertNotNil(c)
        XCTAssertNil(c?.title)
        XCTAssertNil(ProactiveSources.turnReplyCandidate(
            botId: "b", botName: "x", sessionId: "s", turn: "1", seq: 2, text: " \n ", now: 1))
    }

    private func ev(_ type: String, seq: Int, data: [String: BotJSONValue]) -> BotJSONValue {
        .object(["type": .string(type), "seq": .number(Double(seq)), "data": .object(data)])
    }
    private func msg(_ blocks: [(String, String)]) -> [String: BotJSONValue] {
        ["turn": .number(3), "message": .object(["content": .array(blocks.map {
            .object(["type": .string($0.0), "text": .string($0.1)]) })])]
    }
    private func end(_ kind: String, seq: Int) -> BotJSONValue {
        ev("turn/end", seq: seq, data: ["turn": .number(3), "reason": .object(["kind": .string(kind)])])
    }

    func testTrackerYieldsLastVisibleTextOnceOnCompleted() {
        var t = ProactiveTurnReplyTracker()
        XCTAssertNil(t.observe(sessionId: "s", event: ev("turn/start", seq: 1, data: ["turn": .number(3)])))
        XCTAssertNil(t.observe(sessionId: "s", event: ev("assistant/message", seq: 2,
            data: msg([("text", "first")]))))
        XCTAssertNil(t.observe(sessionId: "s", event: ev("assistant/message", seq: 5,
            data: msg([("reasoning", "hmm"), ("text", "fi"), ("text", "nal")]))))
        XCTAssertNil(t.observe(sessionId: "s", event: ev("assistant/message", seq: 6,
            data: msg([("tool_use", "x")]))))
        let reply = t.observe(sessionId: "s", event: end("completed", seq: 7))
        XCTAssertEqual(reply, ProactiveTurnReply(sessionId: "s", turn: "3", seq: 5, text: "final"))
        XCTAssertNil(t.observe(sessionId: "s", event: end("completed", seq: 8)))
    }

    func testTrackerIgnoresNonCompletedAndResetsPerTurn() {
        var t = ProactiveTurnReplyTracker()
        _ = t.observe(sessionId: "s", event: ev("assistant/message", seq: 2, data: msg([("text", "x")])))
        XCTAssertNil(t.observe(sessionId: "s", event: end("aborted", seq: 3)))
        XCTAssertNil(t.observe(sessionId: "s", event: end("completed", seq: 4)))
    }
}
