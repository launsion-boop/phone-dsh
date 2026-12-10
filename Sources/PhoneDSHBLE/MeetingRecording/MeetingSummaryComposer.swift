// SPDX-License-Identifier: MIT
// phone-dsh — PhoneDSHBLE: Structured meeting summary prompt & Markdown composer
// producing the 5 required sections from spec §6.3 with [MM:SS] timestamps and
// `marks[]` highlighting.

import Foundation

public enum MeetingSummaryError: LocalizedError, Equatable, Sendable {
    case missingTranscript
    case httpError(status: Int, message: String)
    case invalidResponse(String)
    case transportError(String)

    public var errorDescription: String? {
        switch self {
        case .missingTranscript: return "尚未完成转写，无法生成会议纪要"
        case .httpError(let status, let msg): return "纪要生成失败（HTTP \(status)）：\(msg)"
        case .invalidResponse(let msg): return "模型响应格式异常：\(msg)"
        case .transportError(let msg): return "模型网络请求失败：\(msg)"
        }
    }
}

/// Abstraction for an LLM backend that turns a system + user prompt into Markdown.
public protocol MeetingSummaryModel: Sendable {
    func complete(systemPrompt: String, userPrompt: String) async throws -> String
}

/// Configuration for OpenAI-compatible (`/v1/chat/completions`) or Anthropic-compatible (`/v1/messages`) summary calls.
public struct MeetingSummaryModelConfiguration: Equatable, Sendable {
    public enum WireFormat: String, Sendable {
        case openAIChatCompletions
        case anthropicMessages
    }

    public var baseURL: URL
    public var apiKey: String?
    public var model: String
    public var wireFormat: WireFormat
    public var timeout: TimeInterval

    public init(baseURL: URL,
                apiKey: String? = nil,
                model: String,
                wireFormat: WireFormat? = nil,
                timeout: TimeInterval = 120) {
        self.baseURL = baseURL
        self.apiKey = apiKey
        self.model = model
        if let wireFormat {
            self.wireFormat = wireFormat
        } else if baseURL.path.lowercased().contains("anthropic") {
            self.wireFormat = .anthropicMessages
        } else {
            self.wireFormat = .openAIChatCompletions
        }
        self.timeout = timeout
    }
}

/// HTTP summary client supporting both OpenAI-compatible and Anthropic-compatible endpoints.
public struct HTTPMetadataMeetingSummaryModel: MeetingSummaryModel, Sendable {
    public let configuration: MeetingSummaryModelConfiguration
    private let transport: @Sendable (URLRequest) async throws -> (Data, URLResponse)

    public init(configuration: MeetingSummaryModelConfiguration, session: URLSession = .shared) {
        self.configuration = configuration
        self.transport = { request in try await session.data(for: request) }
    }

    public init(configuration: MeetingSummaryModelConfiguration,
                transport: @escaping @Sendable (URLRequest) async throws -> (Data, URLResponse)) {
        self.configuration = configuration
        self.transport = transport
    }

    public func complete(systemPrompt: String, userPrompt: String) async throws -> String {
        let request = try buildRequest(systemPrompt: systemPrompt, userPrompt: userPrompt)
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await transport(request)
        } catch {
            throw MeetingSummaryError.transportError(error.localizedDescription)
        }
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            let preview = String(decoding: data.prefix(240), as: UTF8.self)
            throw MeetingSummaryError.httpError(status: status, message: preview)
        }
        return try parseResponse(data)
    }

    private func buildRequest(systemPrompt: String, userPrompt: String) throws -> URLRequest {
        switch configuration.wireFormat {
        case .openAIChatCompletions:
            let url = configuration.baseURL.appendingPathComponent("chat/completions")
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.timeoutInterval = configuration.timeout
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            if let key = configuration.apiKey, !key.isEmpty {
                request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            }
            let payload: [String: Any] = [
                "model": configuration.model,
                "temperature": 0.2,
                "messages": [
                    ["role": "system", "content": systemPrompt],
                    ["role": "user", "content": userPrompt],
                ],
            ]
            request.httpBody = try JSONSerialization.data(withJSONObject: payload)
            return request

        case .anthropicMessages:
            let url = configuration.baseURL.appendingPathComponent("v1/messages")
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.timeoutInterval = configuration.timeout
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            if let key = configuration.apiKey, !key.isEmpty {
                request.setValue(key, forHTTPHeaderField: "x-api-key")
                request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            }
            let payload: [String: Any] = [
                "model": configuration.model,
                "max_tokens": 4096,
                "system": systemPrompt,
                "messages": [
                    ["role": "user", "content": userPrompt],
                ],
            ]
            request.httpBody = try JSONSerialization.data(withJSONObject: payload)
            return request
        }
    }

    private func parseResponse(_ data: Data) throws -> String {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw MeetingSummaryError.invalidResponse("not JSON")
        }
        switch configuration.wireFormat {
        case .openAIChatCompletions:
            if let choices = object["choices"] as? [[String: Any]],
               let message = choices.first?["message"] as? [String: Any],
               let content = message["content"] as? String {
                let trimmed = content.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty { return trimmed }
            }
            throw MeetingSummaryError.invalidResponse("missing choices[0].message.content")

        case .anthropicMessages:
            if let content = object["content"] as? [[String: Any]] {
                let text = content.compactMap { block -> String? in
                    guard (block["type"] as? String) == "text" else { return nil }
                    return block["text"] as? String
                }.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
                if !text.isEmpty { return text }
            }
            throw MeetingSummaryError.invalidResponse("missing Anthropic content text")
        }
    }
}

/// Composes structured meeting minutes (`summary.md`) with the 5 required sections
/// defined in spec §6.3, highlighting `marks[]` moments and `[MM:SS]` timestamps.
public struct MeetingSummaryComposer: Sendable {
    public static let requiredSectionHeadings: [String] = [
        "## 1. 会议概览",
        "## 2. 关键结论与决策",
        "## 3. 待办事项（Action Items）",
        "## 4. 重点讨论拆解",
        "## 5. 未决问题与后续风险",
    ]

    public static let defaultSystemPrompt = """
    你是一位资深项目经理兼高管会议秘书，极其擅长从口语化、含多说话人标签的语音转写记录中提炼核心价值、决策理由链与可执行待办。请严格依据提供的会议转写原文（含 [MM:SS] 时间戳与说话人标签）及「用户重点标记时刻」，输出逻辑严密、排版清晰的结构化 Markdown 会议纪要。

    【写作原则与防幻觉约束】
    - 语义纠偏与去噪：自动过滤无意义口头禅、语气词（如“嗯/啊/那个”）与口吃重复，结合上下文修正明显的同音识别错别字；保留所有关键术语、人名、数字、金额与日期。
    - 严禁凭空捏造（Zero Hallucination）：所有结论、人名、时间节点与承诺必须严格源自转写原文；若原文未提及，统一写「待明确」或「未提及」。
    - 说话人归因：结合说话人标签（如 Speaker 1 / Speaker 2 或已命名的真实姓名）准确归类各方观点、诉求与分歧。

    【固定结构要求（以下 5 个二级标题名称与顺序不可更改）】
    ## 1. 会议概览
    - 列出会议时间、时长、参会说话人（从原文提取）、核心主题、以及一句话核心结论摘要。

    ## 2. 关键结论与决策
    - 按重要性罗列达成的共识或敲定的最终决策；每条必须写明「决策结论 + 决策背景/理由」，并附带对应的 [MM:SS] 时间戳方便点击回听（时间戳直接写 [MM:SS]，不要用反引号包裹）。若无明确决策请写「本次讨论未形成最终决策」。

    ## 3. 待办事项（Action Items）
    - 严格使用 Markdown 表格输出，列为：`| 序号 | 待办任务 | 责任人 | 截止时间 | 交付物/备注 |`。
    - 若原文未明确责任人或截止时间，必须在对应单元格填写「待明确」，严禁猜测。

    ## 4. 重点讨论拆解
    - 按议题分段（使用 `### 议题一：...`），每项包含：**讨论要点**、**各方观点**（按说话人列出，附 [MM:SS] 时间戳，不要用反引号包裹）与**分歧/待定点**。
    - 对标注了 `★用户重点标记时刻附近` 的片段，务必使用加粗与引用块重点高亮展开。

    ## 5. 未决问题与后续风险
    - 列出尚未敲定的开放问题、潜在阻塞风险及下一步同步节点（附对应 [MM:SS] 时间戳，不要用反引号包裹）。
    """

    public let storage: MeetingRecordingStorage
    public let model: any MeetingSummaryModel

    public init(storage: MeetingRecordingStorage, model: any MeetingSummaryModel) {
        self.storage = storage
        self.model = model
    }

    public static func buildUserPrompt(session: MeetingSessionMetadata, transcript: MeetingTranscript) -> String {
        var lines: [String] = []
        lines.append("会议标题：\(session.title)")
        lines.append("开始时间：\(session.startedAt)")
        if let endedAt = session.endedAt {
            lines.append("结束时间：\(endedAt)")
        }
        lines.append("录音时长：\(MeetingRecordingStorage.formatTimestamp(ms: session.durationMs))（\(session.durationMs / 1000) 秒）")
        if session.droppedFrames > 0 {
            lines.append("注：录音期间因断链缓存覆盖有 \(session.droppedFrames) 帧静音补齐。")
        }

        lines.append("")
        if session.marks.isEmpty {
            lines.append("用户重点标记时刻：无")
        } else {
            lines.append("用户重点标记时刻（请在「重点讨论拆解」中重点高亮以下时刻附近内容）：")
            for (index, mark) in session.marks.enumerated() {
                let ts = MeetingRecordingStorage.formatTimestamp(ms: UInt64(mark.tsMs))
                let noteSuffix = mark.note.isEmpty ? "" : "（备注：\(mark.note)）"
                lines.append("- 标记 #\(index + 1) [\(ts)] (seq=\(mark.seq))\(noteSuffix)")
            }
        }

        lines.append("")
        let hasSpeakers = transcript.segments.contains { !($0.speaker?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true) }
        if !hasSpeakers && !transcript.segments.isEmpty {
            lines.append("注：本转写无说话人分离信息，且实时转写中途可能存在短暂断线缺口；严禁编造发言人姓名/编号或推断缺口期间内容，直接按议题和内容要点归纳。")
        }
        lines.append("会议转写原文（语言：\(transcript.language)）：")
        if transcript.segments.isEmpty {
            lines.append("（无语音转写内容）")
        } else {
            for seg in transcript.segments {
                let startTs = MeetingRecordingStorage.formatTimestamp(ms: seg.startMs)
                let speakerPrefix = seg.speaker.map { "\($0): " } ?? ""
                let nearMark = session.marks.contains { mark in
                    let markMs = UInt64(mark.tsMs)
                    let windowStart = markMs >= 10_000 ? markMs - 10_000 : 0
                    let windowEnd = markMs + 10_000
                    return seg.startMs <= windowEnd && seg.endMs >= windowStart
                }
                let markTag = nearMark ? " ★用户重点标记时刻附近" : ""
                lines.append("[\(startTs)] \(speakerPrefix)\(seg.text)\(markTag)")
            }
        }
        return lines.joined(separator: "\n")
    }

    /// Generates `summary.md` from `transcript.json` and `session.json`, saving the file
    /// and updating `session.state = .summarized`.
    @discardableResult
    public func compose(directory: MeetingDirectory) async throws -> String {
        var session = try storage.loadSession(in: directory)
        guard let transcript = try storage.loadTranscript(in: directory) else {
            session.state = .summarizingFailed
            session.lastError = MeetingSummaryError.missingTranscript.localizedDescription
            try? storage.saveSession(session, in: directory)
            throw MeetingSummaryError.missingTranscript
        }

        session.state = .summarizing
        session.lastError = nil
        try storage.saveSession(session, in: directory)

        let userPrompt = Self.buildUserPrompt(session: session, transcript: transcript)
        do {
            let rawMarkdown = try await model.complete(systemPrompt: Self.defaultSystemPrompt, userPrompt: userPrompt)
            let normalized = Self.ensureStructuredSections(rawMarkdown, session: session)
            try storage.saveSummary(normalized, in: directory)
            session.state = .summarized
            session.lastError = nil
            try storage.saveSession(session, in: directory)
            return normalized
        } catch {
            session.state = .summarizingFailed
            session.lastError = error.localizedDescription
            try? storage.saveSession(session, in: directory)
            throw error
        }
    }

    /// Ensures the generated Markdown contains all 5 spec §6.3 sections even if a model
    /// omits a heading on short or empty recordings.
    public static func ensureStructuredSections(_ markdown: String, session: MeetingSessionMetadata) -> String {
        var output = markdown.trimmingCharacters(in: .whitespacesAndNewlines)
        if output.isEmpty {
            output = "# \(session.title)"
        }
        for heading in requiredSectionHeadings {
            if !output.contains(heading) {
                output += "\n\n\(heading)\n- 待明确"
            }
        }
        return output + "\n"
    }

    /// Custom URL scheme used to turn inline `[MM:SS]` / `[HH:MM:SS]` timestamps
    /// in rendered meeting summaries into clickable audio-seek links.
    public static let seekURLScheme = "meeting-seek"

    /// Rewrites plain `[MM:SS]` and `[HH:MM:SS]` timestamps in Markdown into clickable
    /// `[01:27](meeting-seek://87000)` links so users can tap any timestamp inline to seek.
    /// - Unwraps backtick-quoted timestamp spans emitted by LLMs (e.g. `` `[01:14]` `` or
    ///   `` `[06:04]–[07:40]` ``) so they render as real clickable links instead of raw code text.
    /// - Expands single-bracket ranges (`[01:14–01:17]`) into separate clickable links.
    /// - Preserves real inline code spans and fenced code blocks (```` ```...``` ````) untouched.
    /// - Existing Markdown links (`[01:27](...)`) are left untouched; adjacent timestamps
    ///   (`[00:10][00:29]`) are separated by a space for comfortable touch targets.
    public static func linkifyTimestamps(in markdown: String) -> String {
        // Split around fenced code blocks (``` ... ```) so code fences are never modified.
        let fencePattern = #"(?m)^```[\s\S]*?^```[ \t]*$"#
        guard let fenceRegex = try? NSRegularExpression(pattern: fencePattern) else {
            return linkifyNonFencedMarkdown(markdown)
        }
        let nsText = markdown as NSString
        let fences = fenceRegex.matches(in: markdown, range: NSRange(location: 0, length: nsText.length))
        guard !fences.isEmpty else {
            return linkifyNonFencedMarkdown(markdown)
        }
        var out = ""
        out.reserveCapacity(markdown.count + 64)
        var cursor = 0
        for match in fences {
            if match.range.location > cursor {
                let plain = nsText.substring(with: NSRange(location: cursor, length: match.range.location - cursor))
                out += linkifyNonFencedMarkdown(plain)
            }
            out += nsText.substring(with: match.range)
            cursor = match.range.location + match.range.length
        }
        if cursor < nsText.length {
            out += linkifyNonFencedMarkdown(nsText.substring(from: cursor))
        }
        return out
    }

    private static func linkifyNonFencedMarkdown(_ markdown: String) -> String {
        // 1) Unwrap inline-code spans that contain ONLY timestamps and punctuation/separators,
        //    e.g. `` `[01:14]` ``, `` `[06:04]–[07:40]` ``, `` `[01:14] [01:17]` ``.
        let tsAtom = #"(?:\d{1,2}:)?\d{1,3}:\d{2}"#
        let tsBracketOrRange = #"\["# + tsAtom + #"(?:[ \t]*[–—\-~][ \t]*"# + tsAtom + #")?\]"#
        let codeWrappedTSPattern = #"`[ \t]*("# + tsBracketOrRange + #"(?:[ \t]*[–—\-~、,，/]?[ \t]*"# + tsBracketOrRange + #")*)[ \t]*`"#
        var normalized = markdown
        if let codeTSRegex = try? NSRegularExpression(pattern: codeWrappedTSPattern) {
            normalized = codeTSRegex.stringByReplacingMatches(
                in: normalized,
                range: NSRange(location: 0, length: (normalized as NSString).length),
                withTemplate: "$1"
            )
        }

        // 2) Split single-bracket ranges like `[01:14–01:17]` into `[01:14]–[01:17]`.
        let rangePattern = #"\[((?:\d{1,2}:)?\d{1,3}:\d{2})[ \t]*([–—\-~])[ \t]*((?:\d{1,2}:)?\d{1,3}:\d{2})\](?!\()"#
        if let rangeRegex = try? NSRegularExpression(pattern: rangePattern) {
            normalized = rangeRegex.stringByReplacingMatches(
                in: normalized,
                range: NSRange(location: 0, length: (normalized as NSString).length),
                withTemplate: "[$1]$2[$3]"
            )
        }

        // 3) Leave any remaining real inline-code spans (`...`) untouched while linkifying plain text.
        guard let inlineCodeRegex = try? NSRegularExpression(pattern: #"`[^`\n]+`"#) else {
            return linkifyPlainSegment(normalized)
        }
        let nsNorm = normalized as NSString
        let codeSpans = inlineCodeRegex.matches(in: normalized, range: NSRange(location: 0, length: nsNorm.length))
        guard !codeSpans.isEmpty else {
            return linkifyPlainSegment(normalized)
        }
        var out = ""
        out.reserveCapacity(normalized.count + 64)
        var cursor = 0
        for span in codeSpans {
            if span.range.location > cursor {
                let seg = nsNorm.substring(with: NSRange(location: cursor, length: span.range.location - cursor))
                out += linkifyPlainSegment(seg)
            }
            out += nsNorm.substring(with: span.range)
            cursor = span.range.location + span.range.length
        }
        if cursor < nsNorm.length {
            out += linkifyPlainSegment(nsNorm.substring(from: cursor))
        }
        return out
    }

    private static func linkifyPlainSegment(_ markdown: String) -> String {
        guard let regex = try? NSRegularExpression(pattern: #"\[(?:(\d{1,2}):)?(\d{1,3}):(\d{2})\](?!\()"#) else {
            return markdown
        }
        let nsText = markdown as NSString
        let matches = regex.matches(in: markdown, range: NSRange(location: 0, length: nsText.length))
        guard !matches.isEmpty else { return markdown }

        var result = ""
        result.reserveCapacity(markdown.count + matches.count * 24)
        var cursor = 0
        var lastMatchEnd = -1

        for match in matches where match.numberOfRanges == 4 {
            let range = match.range
            if range.location > cursor {
                result += nsText.substring(with: NSRange(location: cursor, length: range.location - cursor))
            }
            let hoursRange = match.range(at: 1)
            let minStr = nsText.substring(with: match.range(at: 2))
            let secStr = nsText.substring(with: match.range(at: 3))
            let hours = hoursRange.location != NSNotFound ? UInt64(nsText.substring(with: hoursRange)) : 0
            if let h = hours, let m = UInt64(minStr), let s = UInt64(secStr), s < 60, (hoursRange.location == NSNotFound || m < 60) {
                let totalSeconds = h * 3600 + m * 60 + s
                let ms = totalSeconds * 1000
                let label = hoursRange.location != NSNotFound
                    ? "\(nsText.substring(with: hoursRange)):\(minStr):\(secStr)"
                    : "\(minStr):\(secStr)"
                if lastMatchEnd == range.location {
                    result += " "
                }
                result += "[\(label)](\(seekURLScheme)://\(ms))"
            } else {
                result += nsText.substring(with: range)
            }
            cursor = range.location + range.length
            lastMatchEnd = cursor
        }
        if cursor < nsText.length {
            result += nsText.substring(from: cursor)
        }
        return result
    }

    /// Parses a `meeting-seek://<ms>` URL back into milliseconds.
    public static func parseSeekURL(_ url: URL) -> UInt64? {
        guard url.scheme?.lowercased() == seekURLScheme else { return nil }
        let raw = (url.host?.isEmpty == false ? url.host : nil)
            ?? url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard !raw.isEmpty, let ms = UInt64(raw) else { return nil }
        return ms
    }

    /// Extracts all `[MM:SS]` / `[HH:MM:SS]` timestamp occurrences (in milliseconds) from summary Markdown
    /// so the UI can render jumpable playback controls.
    public static func extractTimestampsMs(from markdown: String) -> [UInt64] {
        guard let regex = try? NSRegularExpression(pattern: #"\[(?:(\d{1,2}):)?(\d{1,3}):(\d{2})\]"#) else { return [] }
        let nsText = markdown as NSString
        let matches = regex.matches(in: markdown, range: NSRange(location: 0, length: nsText.length))
        var result: [UInt64] = []
        var seen: Set<UInt64> = []
        for match in matches where match.numberOfRanges == 4 {
            let hoursRange = match.range(at: 1)
            let minStr = nsText.substring(with: match.range(at: 2))
            let secStr = nsText.substring(with: match.range(at: 3))
            let hours = hoursRange.location != NSNotFound ? UInt64(nsText.substring(with: hoursRange)) : 0
            guard let h = hours, let minutes = UInt64(minStr), let seconds = UInt64(secStr),
                  seconds < 60, (hoursRange.location == NSNotFound || minutes < 60) else { continue }
            let ms = (h * 3600 + minutes * 60 + seconds) * 1000
            if seen.insert(ms).inserted {
                result.append(ms)
            }
        }
        return result
    }
}
