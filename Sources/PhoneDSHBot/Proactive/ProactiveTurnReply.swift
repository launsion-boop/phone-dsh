// SPDX-License-Identifier: MIT

import Foundation

/// The last visible reply of a finished turn (PC-20261215-bot-reply-notifications).
public struct ProactiveTurnReply: Sendable, Equatable {
    public var sessionId: String
    public var turn: String
    public var seq: Int
    public var text: String

    public init(sessionId: String, turn: String, seq: Int, text: String) {
        self.sessionId = sessionId
        self.turn = turn
        self.seq = seq
        self.text = text
    }
}

/// Tracks one Bot session's live `assistant/message` events and yields the
/// turn-reply when `turn/end` carries `reason.kind == "completed"`.
/// Pure state machine; the host feeds it the same events the live observer sees.
public struct ProactiveTurnReplyTracker: Sendable {
    private var lastText: (seq: Int, text: String)?
    private var firedTurns: Set<String> = []

    public init() {}

    /// `event` is the durable DSH session event (`type`, `seq`, `data`).
    public mutating func observe(sessionId: String, event: BotJSONValue) -> ProactiveTurnReply? {
        let type = event["type"]?.stringValue ?? ""
        let data = event["data"]
        switch type {
        case "turn/start":
            lastText = nil
            return nil
        case "assistant/message":
            guard let seq = event["seq"]?.intValue else { return nil }
            let text = Self.visibleText(data?["message"]?["content"])
            if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                lastText = (seq, text)
            }
            return nil
        case "turn/end":
            defer { lastText = nil }
            guard data?["reason"]?["kind"]?.stringValue == "completed",
                  let last = lastText else { return nil }
            let turn = data?["turn"]?.intValue.map(String.init)
                ?? event["seq"]?.intValue.map(String.init)
            guard let turn else { return nil }
            let key = "\(sessionId):\(turn)"
            guard firedTurns.insert(key).inserted else { return nil }
            return ProactiveTurnReply(sessionId: sessionId, turn: turn, seq: last.seq, text: last.text)
        default:
            return nil
        }
    }

    /// Only `text` blocks, joined, like the row projection's `contentText`.
    static func visibleText(_ content: BotJSONValue?) -> String {
        guard case .array(let blocks)? = content else { return "" }
        return blocks.compactMap { block -> String? in
            guard case .object(let object) = block,
                  case .string("text")? = object["type"],
                  case .string(let text)? = object["text"] else { return nil }
            return text
        }.joined()
    }
}

extension ProactiveSources {
    /// Turn-reply `task-done` candidate. Nil when the text has no visible content.
    public static func turnReplyCandidate(botId: String, botName: String?, sessionId: String,
                                          turn: String, seq: Int, text: String,
                                          now: Int64) -> ProactiveCandidate? {
        let body = text.split(whereSeparator: { $0.isWhitespace }).joined(separator: " ")
        guard !body.isEmpty else { return nil }
        let name = botName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let key = "task-done:reply:\(sessionId):\(turn)"
        return ProactiveCandidate(
            id: key, kind: .taskDone, botId: botId, dedupeKey: key, trigger: "turn.end",
            createdAt: now,
            title: name.isEmpty ? nil : "XiaoZhi Bot · \(name)",
            body: body, taskId: "reply:\(sessionId):\(turn)", status: "completed",
            rowId: "e-\(sessionId)-\(seq)")
    }
}
