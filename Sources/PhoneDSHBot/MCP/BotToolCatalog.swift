// SPDX-License-Identifier: MIT

import Foundation

public enum BotToolCatalog {
    public static let p0Names = [
        "ask_user", "show_next_steps", "show_attachment", "show_document", "show_progress",
        "show_checklist", "show_link", "UpdateMemory", "ReadMemory", "RecallMemory", "Task", "AwaitTask",
        "StopSubagent", "UpdateRoutine", "ListRoutines", "RequestApproval", "SendToUser",
    ]
    public static let p1TargetNames = ["show_table", "show_callout", "show_info", "show_payload", "show_library"]
    public static let volatileContextName = "BotVolatileContext"
    /// One existing image handed to the model as an MCP image content block.
    /// Not in `p0Names`: it is an additive vision capability, so the frozen P0
    /// golden and every non-vision deployment stay unchanged.
    public static let attachToModelName = "attach_to_model"
    public static let cardToolNames = Set(p0Names.prefix(7))
    /// The five content cards accept the P26 `final` control flag. `ask_user` and
    /// `show_next_steps` already end the turn and do not take it.
    public static let contentCardNames = Set(p0Names[2..<7])
    /// Team tools are routed through `BotTeamToolHandling` rather than the
    /// catalog dispatch switch. They are advertised separately so the
    /// upstream P0 golden stays untouched.
    public static let teamToolNames = ["SendToAgent", "CreateTeammate"]
    public static let sendToAgentName = "SendToAgent"
    public static let createTeammateName = "CreateTeammate"

    /// FishAction is advertised by the catalog but executed through the same
    /// host-tool seam as the team tools. The model-facing enum is the upstream
    /// `FISH_REACTIONS` vocabulary; `isRegistered` stays false so the runtime
    /// never lets the generic catalog dispatch claim the cosmetic call.
    public static let fishActionName = "FishAction"
    public static let fishActionNames = [fishActionName]
    public static let fishActions = BotFishReactionVocabulary.actions
    public static let fishExpressions = BotFishReactionVocabulary.expressions
    public static let fishReactions = BotFishReactionVocabulary.reactions

    /// Grok-Bot-style live activity status tool: updates the ephemeral
    /// status bubble above the composer with a concise user-language progress
    /// phrase. Zero side effects; hidden from the chat transcript.
    public static let setStatusName = "SetStatus"

    public static let definitions: [BotMCPToolDefinition] = [
        tool("ask_user", "Show a question card with 2-4 concrete suggested replies. The host assigns each option a stable optionID. Put a clearly best option first, mark at most one option recommended:true (or style:primary), and never recommend a danger option. A successful card ends the turn.", schema([
            "question": string(), "options": array(object([
                "label": string(), "value": string(), "style": enumString(["primary", "default", "danger"]),
                "recommended": bool(), "description": string(),
            ], required: ["label"]), minItems: 2, maxItems: 4),
            "helpText": string(),
        ], required: ["question", "options"])),
        tool("show_next_steps", "Offer 2-4 tappable suggested next actions after your reply. Write your complete answer first, then call this as the last action; a successful card ends the turn, so output nothing after it. Put a clearly best step first, mark at most one step recommended:true (or style:primary), and never recommend a danger step. Keep labels concise and actionable; omit descriptions and non-action fillers such as not now, no thanks, skip, none or other. If fewer than two meaningful actions exist, do not call this tool. Use objects only for recommendation/style or a value that differs from its label.", schema([
            "steps": array(.object(["anyOf": .array([string(), object([
                "label": string(), "value": string(), "description": string(),
                "style": enumString(["primary", "default", "danger"]), "recommended": bool(),
            ], required: ["label"])])]), minItems: 2, maxItems: 4),
        ], required: ["steps"])),
        tool("show_attachment", "Attach a file to the chat as an attachment card. Pass final:true on the wrap-up card; a successful final call suppresses later assistant text and SendToUser.", schema([
            "path": string(), "caption": string(), "final": contentCardFinal(),
        ], required: ["path"])),
        tool("show_document", "Show a document card for an existing workspace document or inline Markdown. Pass final:true on the wrap-up card; a successful final call suppresses later assistant text and SendToUser.", schema([
            "title": string(), "summary": string(), "path": string(), "content": string(),
            "toc": array(string()), "parseHeadings": bool(),
            "kind": enumString(["document", "markdown", "table", "pdf", "code", "library"]),
            "kindLabel": string(), "fileName": string(), "size": string(),
            "final": contentCardFinal(),
        ], additionalProperties: false)),
        tool("show_progress", "Show or update a progress card. Reuse cardKey to update the same row. Omit final for mid-task updates; pass final:true on the wrap-up card so a successful call suppresses later assistant text and SendToUser.", schema([
            "title": string(), "state": enumString(["running", "done", "paused", "failed", "cancelled"]),
            "percent": .object(["type": .string("integer"), "minimum": .number(0), "maximum": .number(100)]),
            "summary": string(),
            "steps": array(object([
                "label": string(), "state": enumString(["pending", "active", "done", "failed", "skipped"]),
                "detail": string(),
            ], required: ["label"]), maxItems: 8),
            "eta": string(), "cardKey": string(), "final": contentCardFinal(),
        ], required: ["title"], additionalProperties: false)),
        tool("show_checklist", "Show a checklist card with 1-12 items. Pass final:true on the wrap-up card; a successful final call suppresses later assistant text and SendToUser.", schema([
            "title": string(),
            "items": array(object(["text": string(), "done": bool(), "note": string()], required: ["text"]), minItems: 1, maxItems: 12),
            "summary": string(), "interactive": bool(), "final": contentCardFinal(),
        ], required: ["title", "items"], additionalProperties: false)),
        tool("show_link", "Show 1-4 HTTP/HTTPS links as a link-preview card. Pass final:true on the wrap-up card; a successful final call suppresses later assistant text and SendToUser.", schema([
            "title": string(),
            "links": array(object([
                "url": string(), "title": string(), "site": string(), "description": string(),
                "kind": enumString(["doc", "repo", "article", "video", "tool", "other"]),
            ], required: ["url"]), minItems: 1, maxItems: 4),
            "final": contentCardFinal(),
        ], required: ["links"], additionalProperties: false)),
        tool("UpdateMemory", "Write, locally modify, move, delete or restore one Markdown memory document. Memory has exactly two roots: user/ (about the user, shared and visible to every Bot) and agent/ (this Bot's own working knowledge, invisible to other Bots). You choose subdirectories and length; there is no tier. Every call must carry the expected_version you just read (0 means the document must not exist); a stale version is rejected. A write to user/ needs a real user turn and at least one evidence reference to a user message; pass the reserved entry \"current-user-turn\" to cite the user message that opened this turn (host-resolved; hidden, held, agent, routine, Task and maintainer turns cannot use it). Facts about the user belong in user/. Each root's INDEX.md is injected every turn and is capped at 1,500 characters; an over-limit write is rejected. Keep verified rules, decisions and commitments, preferences, strategies and reasons; do not copy what raw records already hold — leave a record:// reference when you need the exact source. When correcting a preference, rewrite the original document and remove the old value unless the user asked to keep history. Task and routine sessions may only write agent/inbox/<their own session>/. Set marked_contradiction=true when this write records one side of a contradiction that later background maintenance must resolve or mark uncertain. 可选 `review` 记录这次写入核对到什么程度，它是你的核验断言、不是系统认证：`verified` 必须给 `basis`（不能是 `model-inference`）且 `refs` 至少一条可解析的真实记录；`disputed` 要在 `refs` 里至少给出冲突一方，能给双方时都给出；没有核对就用 `unverified` + `basis:\"model-inference\"`，不要自称 verified。`method`/`at_ms` 是可选的说明，宿主不会据此认证。 内容只要来自某条会话记录、工具结果或用户原话，就带至少一条 `evidence`（`record://` 或 `current-user-turn`）；只有自己的推断才可以不带引用，并在正文里写明是推断。", schema([
            "action": enumString(["write", "append", "replace", "move", "delete", "restore"]),
            "path": string(), "content": string(), "find": string(), "replace": string(), "to": string(),
            "expected_version": .object(["type": .string("integer"), "minimum": .number(0)]),
            "restore_version": .object(["type": .string("integer"), "minimum": .number(1)]),
            "evidence": array(string(), maxItems: 8),
            "marked_contradiction": .object(["type": .string("boolean")]),
            "review": .object([
                "type": .string("object"),
                "required": .array([.string("state"), .string("basis")]),
                "properties": .object([
                    "state": enumString(["verified", "unverified", "disputed"]),
                    "basis": enumString([
                        "user-statement", "observation", "record-recheck", "model-inference",
                    ]),
                    "method": .object([
                        "type": .string("string"), "minLength": .number(1),
                        "maxLength": .number(200),
                    ]),
                    "at_ms": .object([
                        "type": .string("integer"), "minimum": .number(0),
                    ]),
                    "refs": .object([
                        "type": .string("array"),
                        "maxItems": .number(8),
                        "items": .object([
                            "oneOf": .array([
                                .object([
                                    "type": .string("string"),
                                    "pattern": .string("^record://(session/(?!\\.{1,2}#)[A-Za-z0-9._-]{1,64}#(0|[1-9][0-9]*)|event/[1-9][0-9]*)$"),
                                    "maxLength": .number(128),
                                ]),
                                .object(["const": .string("current-user-turn")]),
                            ]),
                        ]),
                    ]),
                ]),
                "additionalProperties": .bool(false),
            ]),
        ], required: ["action", "path", "expected_version"], additionalProperties: false)),
        tool("ReadMemory", "Read one memory document (optionally a historical version) or list a directory under user/ or agent/. Paths and versions come from the same durable authority as the injected INDEX.md. 返回的 `evidence_status` 与 `evidence` 同序，给出每条原始记录的 `observed_at_ms`；`null` 表示记录取不到或没有时间，`review` 缺省表示没有记录核对判断，`source_version` 本版一律 `null`，不要用文档版本冒充来源版本。", schema([
            "path": string(),
            "version": .object(["type": .string("integer"), "minimum": .number(1)]),
        ], required: ["path"], additionalProperties: false)),
        tool("RecallMemory", "Search memory document bodies with BM25 and CJK tokenization. Returns the path, a snippet and the document's evidence references; agent hits are this Bot's only, user hits are shared. 返回的 `evidence_status` 与 `evidence` 同序，给出每条原始记录的 `observed_at_ms`；`null` 表示记录取不到或没有时间，`review` 缺省表示没有记录核对判断，`source_version` 本版一律 `null`，不要用文档版本冒充来源版本。", schema([
            "query": string(), "limit": .object(["type": .string("number"), "minimum": .number(1), "maximum": .number(50)]),
            "scope": enumString(["agent", "user", "all"]),
        ], additionalProperties: false)),
        tool("Task", "Delegate work to another DSH session in the same runtime. Give a checkable completion condition when the result matters; an async Task with completion is verified read-only before its wake, and the wake carries the verifier's evidence, not the child's self-report.", schema([
            "description": string(), "prompt": string(), "task_description": string(), "task_title": string(),
            "completion": .object(["type": .string("string"), "minLength": .number(1), "maxLength": .number(4_000)]),
            "purpose": .object(["type": .string("string"), "maxLength": .number(2_000)]),
            "constraints": .object(["type": .string("array"), "maxItems": .number(8), "items": .object(["type": .string("string"), "maxLength": .number(500)])]),
            "budget": .object(["type": .string("object"), "properties": .object([
                "max_duration_ms": .object(["type": .string("integer"), "minimum": .number(1_000), "maximum": .number(300_000)]),
            ]), "additionalProperties": .bool(false)]),
            "subagent_type": enumString(["executor"]), "async": bool(),
            "model": string(), "model_override": string(), "allowed_write_directories": array(string()),
            "max_mode_override": bool(), "default_expanded_while_running": bool(), "agent_id": string(),
            "attachments": array(string()), "mode": string(), "responding_to_message_ids": array(string()),
            "environment": string(), "machine": .object(["type": .string("object")]), "timeout_ms": .object(["type": .string("number")]),
        ])),
        tool("AwaitTask", "Wait for an async Task; a timeout leaves it running.", schema([
            "task_id": string(), "timeout_ms": .object(["type": .string("number")]),
        ], required: ["task_id"], additionalProperties: false)),
        tool("StopSubagent", "Cancel one running Task and keep its partial result.", schema([
            "task_id": string(), "id": string(),
        ], additionalProperties: false)),
        tool("UpdateRoutine", "Create, update, delete, inspect, pause or resume routines.", schema([
            "action": enumString(["create", "update", "delete", "list", "get", "pause", "resume"]),
            "routine_id": string(), "title": string(), "prompt": string(),
            "schedule": .object(["oneOf": .array([string(), object([
                "kind": enumString(["interval", "daily", "weekly", "cron"]),
                "everyMinutes": .object(["type": .string("integer")]), "time": string(),
                "weekdays": array(.object(["type": .string("integer")])), "expr": string(), "timezone": string(),
            ], required: ["kind"])])]),
            "enabled": bool(), "delivery": enumString(["held", "interrupt"]),
            "interrupt_reason": string(), "urgent": bool(), "urgent_reason": string(),
        ], required: ["action"], additionalProperties: false)),
        tool("ListRoutines", "List this bot's routines (read-only).", schema([:], additionalProperties: false)),
        tool("RequestApproval", "Ask the user for permission and block until they answer; timeout denies.", schema([
            "action": string(), "detail": string(), "command": string(),
        ], required: ["action"])),
        tool("SendToUser", "Send one message to the user in this chat.", schema([
            "message": string(),
        ], required: ["message"])),
    ]

    /// Team tools without a roster line. `allDefinitions(roster:callerBotID:)`
    /// rebuilds both descriptions with the live sendable roster.
    public static let baseTeamDefinitions: [BotMCPToolDefinition] = [
        teamTool(sendToAgentName,
                 sendToAgentDescription,
                 schema([
                     "agent_id": string(), "message": string(),
                     "priority": bool(), "delivery": enumString(["now", "queued"]),
                     "title": string(),
                     "target_id": string(), "bot_name": string(),
                     "agentId": string(), "text": string(),
                 ], required: ["agent_id", "message"])),
        teamTool(createTeammateName,
                 createTeammateDescription,
                 schema([
                     "name": string(), "description": string(),
                     "color": enumString(BotFishColor.allCases.map(\.rawValue)),
                     "hairstyle": enumString(BotFishHairstyle.allCases.map(\.rawValue)),
                     "section_id": string(),
                 ], required: ["name"], additionalProperties: false)),
    ]

    /// Both descriptions contain the sendable roster, excluding the caller and
    /// every Bot the user hid. A hidden Bot is still reachable by id/name; it
    /// is only absent from the model-facing list, like the upstream roster
    /// injection with the phone privacy fix applied.
    ///
    /// `CreateTeammate` is only advertised to the roster's main Bot. A caller
    /// that cannot be identified (`nil`) keeps the historical two-tool list so
    /// a standard MCP client that never sends caller identity sees no change;
    /// the execution path still enforces the main-Bot rule.
    public static func teamDefinitions(roster: BotRoster,
                                        callerBotID: String?) -> [BotMCPToolDefinition] {
        let line = availableBotsLine(roster: roster, callerBotID: callerBotID)
        var definitions = [
            teamTool(sendToAgentName, sendToAgentDescription + "\n" + line,
                     baseTeamDefinitions[0].inputSchema),
            teamTool(createTeammateName, createTeammateDescription + "\n" + line,
                     baseTeamDefinitions[1].inputSchema),
        ]
        if let callerBotID, roster.mainBotID != callerBotID {
            definitions.removeAll { $0.name == createTeammateName }
        }
        return definitions
    }

    public static func allDefinitions(roster: BotRoster,
                                      callerBotID: String?) -> [BotMCPToolDefinition] {
        definitions + [fishActionDefinition, setStatusDefinition, volatileContextDefinition,
                       attachToModelDefinition,
                       BotFeedbackTools.definition]
            + teamDefinitions(roster: roster, callerBotID: callerBotID)
    }

    /// `name (id: <id>[, main Bot])` entries for the sendable roster.
    public static func availableBotEntries(roster: BotRoster,
                                           callerBotID: String?) -> [String] {
        roster.visibleBots.compactMap { bot in
            guard bot.id != callerBotID else { return nil }
            if bot.id == roster.mainBotID {
                return "\(bot.name) (id: \(bot.id), main Bot)"
            }
            return "\(bot.name) (id: \(bot.id))"
        }
    }

    public static func availableBotsLine(roster: BotRoster,
                                         callerBotID: String?) -> String {
        let entries = availableBotEntries(roster: roster, callerBotID: callerBotID)
        return "Available bots: \(entries.isEmpty ? "(none)" : entries.joined(separator: "; "))."
    }

    /// Upstream `tools/fish.cjs` description, verbatim: cosmetic, at most once
    /// per reply, never completion evidence, and never forced on a plain or
    /// serious answer.
    public static let fishActionDescription =
        "Play one cosmetic gesture or temporary facial expression on the DS big-fish character. "
        + "Use it at most once per reply, only when the emotional beat genuinely fits (celebration, apology, shyness, cheering the user up). "
        + "It never changes task state, progress, files, approvals or what actually happened; never use it as evidence that work is done. "
        + "Do not use it when the user asks for a plain, serious answer. "
        + "Actions: \(fishActions.joined(separator: ", ")). "
        + "Expressions: \(fishExpressions.joined(separator: ", "))."

    public static let fishActionDefinition = BotMCPToolDefinition(
        name: fishActionName,
        description: fishActionDescription,
        inputSchema: schema([
            "action": enumString(fishReactions),
        ], required: ["action"], additionalProperties: false))

    public static let setStatusDescription =
        "Update the ephemeral live status line shown above the chat composer during multi-step work. "
        + "Pass one concise user-language progress phrase (about 4-19 Chinese characters or up to 60 Latin characters) "
        + "naming the current task object and step (for example '正在查东京周五航班' or 'Checking flight prices'). "
        + "Always emit SetStatus IN PARALLEL in the same assistant turn alongside real tool call(s) that lack an `activity` field "
        + "or when batching multiple tools into one phase label — never spend a standalone turn on SetStatus before calling tools. "
        + "Skip SetStatus for single calls that already carry `activity` / `bash.description` / `Task.task_title`, "
        + "and never call SetStatus alone on quick or tool-free pure-reasoning replies. "
        + "Never put raw commands, full paths, long URLs, internal IDs, or credentials here; has no side effects."

    public static let setStatusDefinition = BotMCPToolDefinition(
        name: setStatusName,
        description: setStatusDescription,
        inputSchema: .object([
            "type": .string("object"),
            "properties": .object([
                "status": .object([
                    "type": .string("string"),
                    "minLength": .number(1),
                    "maxLength": .number(80),
                    "description": .string("Concise user-language progress phrase for the live status indicator."),
                ]),
            ]),
            "required": .array([.string("status")]),
            "additionalProperties": .bool(false),
        ]))

    public static let volatileContextDefinition = BotMCPToolDefinition(
        name: volatileContextName,
        description: "Return only the caller session's current Bot variant, persona, memory and automation snapshot.",
        inputSchema: .object([
            "type": .string("object"),
            "required": .array([.string("sessionId")]),
            "properties": .object(["sessionId": .object([
                "type": .string("string"), "minLength": .number(1), "maxLength": .number(200),
            ])]),
            "additionalProperties": .bool(false),
        ]))

    /// G-2 r3 internal additive tool: exposed through `tools/list` so the
    /// Worker pre-step provider can call it, but deliberately absent from the
    /// frozen P26 `definitions`/golden. It is read-only, host-validated and
    /// returns only the current session's bounded block; it grants nothing.
    public static let decisionContextName = BotDecisionTool.name

    public static let decisionContextDefinition = BotMCPToolDefinition(
        name: decisionContextName,
        description: "Return this session's bounded decision materials for the current turn and step. The host validates the claimed session/turn/step and returns only this session's materials; the call is read-only and grants nothing.",
        inputSchema: .object([
            "type": .string("object"),
            "required": .array([
                .string("schema"), .string("session_id"), .string("turn_id"), .string("step"),
                .string("stage"), .string("query"), .string("scopes"), .string("limits"),
            ]),
            "properties": .object([
                "schema": .object(["const": .string("bot-decision-context-request/v1")]),
                "session_id": .object([
                    "type": .string("string"), "minLength": .number(1), "maxLength": .number(64),
                ]),
                "turn_id": .object([
                    "type": .string("string"), "minLength": .number(1), "maxLength": .number(200),
                ]),
                "step": .object(["type": .string("integer"), "minimum": .number(1)]),
                "stage": .object(["enum": .array([.string("pre_step"), .string("pre_delivery")])]),
                "query": .object(["type": .string("string"), "maxLength": .number(600)]),
                "origin": .object(["enum": .array([
                    .string("user"), .string("bot"), .string("routine"),
                    .string("task"), .string("proactive"),
                ])]),
                "scopes": .object([
                    "type": .string("array"), "minItems": .number(1), "maxItems": .number(2),
                    "uniqueItems": .bool(true),
                    "items": .object(["enum": .array([.string("user"), .string("agent")])]),
                ]),
                "limits": .object([
                    "type": .string("object"),
                    "required": .array([
                        .string("max_materials"), .string("max_characters"),
                        .string("max_snippet_characters"), .string("deadline_ms"),
                    ]),
                    "properties": .object([
                        "max_materials": .object([
                            "type": .string("integer"), "minimum": .number(1), "maximum": .number(6),
                        ]),
                        "max_characters": .object([
                            "type": .string("integer"), "minimum": .number(240), "maximum": .number(2400),
                        ]),
                        "max_snippet_characters": .object([
                            "type": .string("integer"), "minimum": .number(60), "maximum": .number(300),
                        ]),
                        "deadline_ms": .object([
                            "type": .string("integer"), "minimum": .number(100), "maximum": .number(3000),
                        ]),
                    ]),
                    "additionalProperties": .bool(false),
                ]),
            ]),
            "additionalProperties": .bool(false),
        ]))

    public static let attachToModelDefinition = BotMCPToolDefinition(
        name: attachToModelName,
        description: "Attach one image from the Bot workspace or an Office artifact to the model's context so you can actually see it. Pass exactly one of path, fileId or photoId; for a PDF pass page (1-8, default 1) to pick the page image; purpose is shown to the user in the approval card. The user must approve sending the image to the model service. Use this after camera.capture or when a user attached an image and you need its pixels; do not guess from metadata alone.",
        inputSchema: schema([
            "path": string(), "fileId": string(), "photoId": string(),
            "page": .object(["type": .string("integer"), "minimum": .number(1), "maximum": .number(8)]),
            "purpose": string(),
        ], required: ["purpose"], additionalProperties: false))

    public static var allDefinitions: [BotMCPToolDefinition] {
        definitions + baseTeamDefinitions
            + [fishActionDefinition, setStatusDefinition, volatileContextDefinition,
               attachToModelDefinition, BotFeedbackTools.definition]
    }

    public static func isRegistered(_ name: String) -> Bool {
        name == volatileContextName || name == attachToModelName
            || name == decisionContextName
            || name == setStatusName
            || name == BotFeedbackTools.definition.name
            || p0Names.contains(name)
    }

    /// Worker-only `tools/list` view: the frozen P26 model catalog stays
    /// unchanged, while the Bot gate can discover its internal status tool.
    public static var workerDefinitions: [BotMCPToolDefinition] {
        allDefinitions + [decisionContextDefinition]
    }

    public static func workerDefinitions(roster: BotRoster,
                                         callerBotID: String?) -> [BotMCPToolDefinition] {
        allDefinitions(roster: roster, callerBotID: callerBotID)
            + [decisionContextDefinition]
    }

    public static func isTeamTool(_ name: String) -> Bool {
        teamToolNames.contains(name)
    }

    public static func isFishTool(_ name: String) -> Bool {
        (name.components(separatedBy: "__").last ?? name) == fishActionName
    }

    private static let sendToAgentDescription =
        "Send an asynchronous message to another bot in the roster. The target "
        + "receives it as a normal new turn and answers in its own transcript; "
        + "its reply later arrives here as an inbound agent-comm row on the same "
        + "thread. If a teammate just handed a message to you, replying to that "
        + "same Bot with SendToAgent is a legitimate reply: it records a reply "
        + "row and writes your message into their held inbox without opening a "
        + "new hand-off, and your final answer is also written back "
        + "automatically. You must pass priority or delivery: priority true / "
        + "delivery \"now\" wakes the target now; priority false / delivery "
        + "\"queued\" holds the message for their next turn and does not wake "
        + "them. Never send to yourself and do not poll for the reply."

    private static let createTeammateDescription =
        "Create a teammate Bot in this DSH Bot roster. Only the main Bot may call "
        + "this tool; any other Bot receives a permission error. The new Bot gets "
        + "its own transcript and memory. `section_id` is accepted and ignored "
        + "(sidebar sections are not rendered)."

    private static func teamTool(_ name: String, _ description: String,
                                 _ inputSchema: BotJSONValue) -> BotMCPToolDefinition {
        BotMCPToolDefinition(name: name, description: description, inputSchema: inputSchema)
    }

    private static func tool(_ name: String, _ description: String, _ inputSchema: BotJSONValue) -> BotMCPToolDefinition {
        BotMCPToolDefinition(name: name, description: description, inputSchema: inputSchema)
    }

    private static func schema(_ properties: [String: BotJSONValue], required: [String] = [], additionalProperties: Bool? = nil) -> BotJSONValue {
        var result: [String: BotJSONValue] = ["type": .string("object"), "properties": .object(properties)]
        if !required.isEmpty { result["required"] = .array(required.map(BotJSONValue.string)) }
        if let additionalProperties { result["additionalProperties"] = .bool(additionalProperties) }
        return .object(result)
    }

    private static func object(_ properties: [String: BotJSONValue], required: [String] = []) -> BotJSONValue {
        var result: [String: BotJSONValue] = ["type": .string("object"), "properties": .object(properties)]
        if !required.isEmpty { result["required"] = .array(required.map(BotJSONValue.string)) }
        return .object(result)
    }

    private static func array(_ items: BotJSONValue, minItems: Int? = nil, maxItems: Int? = nil) -> BotJSONValue {
        var result: [String: BotJSONValue] = ["type": .string("array"), "items": items]
        if let minItems { result["minItems"] = .number(Double(minItems)) }
        if let maxItems { result["maxItems"] = .number(Double(maxItems)) }
        return .object(result)
    }

    private static func string() -> BotJSONValue { .object(["type": .string("string")]) }
    private static func bool() -> BotJSONValue { .object(["type": .string("boolean")]) }
    private static func contentCardFinal() -> BotJSONValue {
        .object([
            "type": .string("boolean"), "default": .bool(false),
            "description": .string("true = this is the wrap-up card; on success the host suppresses later assistant text and SendToUser until the turn ends. Omit or pass false for mid-task updates."),
        ])
    }
    private static func enumString(_ values: [String]) -> BotJSONValue {
        .object(["type": .string("string"), "enum": .array(values.map(BotJSONValue.string))])
    }
}
