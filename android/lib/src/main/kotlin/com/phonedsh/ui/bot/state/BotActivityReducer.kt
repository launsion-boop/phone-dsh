// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.projection.BotSessionLogRecord
import java.net.URI

/**
 * Deterministic open-turn activity reducer (`activity-evidence-v3`, aligned with
 * iOS `BotActivityReducer` & `BotActivityEvidence` in `BotRuntimePresentation.swift`).
 *
 * Priority per visible tool call:
 * 1. Per-call model intent (`activity` on exact 7 native tools, `bash.description`,
 *    `Task.task_title`/`description`, goal `objective`, card/routine `title`).
 * 2. Same-turn, same-step public progress (`assistant/stream` text channel or
 *    `assistant/message`).
 * 3. Short object fallback (basename, query, host) joined to the action label.
 * 4. Concrete tool action label (unknown visible tools → `等待操作结果`).
 */
public object BotActivityReducer {

    public data class Resolution(
        public val text: String,
        public val category: BotActivityCategory,
    )

    private enum class ObjectKind { PLAIN, URL, QUERY, LINKS }

    private data class Rule(
        val category: BotActivityCategory,
        val label: String,
        val intentKeys: List<String> = emptyList(),
        val objectKeys: List<String> = emptyList(),
        val objectKind: ObjectKind = ObjectKind.PLAIN,
        val pathKeys: Set<String> = emptySet(),
        val secondaryKeys: List<String> = emptyList(),
        val allowsPublicText: Boolean = true,
    )

    private val exactActivityToolNames: Set<String> = setOf(
        "read", "glob", "grep", "web_search", "web_fetch", "write", "edit",
    )

    private val rules: Map<String, Rule> = mapOf(
        "bash" to Rule(BotActivityCategory.RUNNING, "正在运行命令", intentKeys = listOf("description")),
        "read" to Rule(
            BotActivityCategory.READING, "在翻文件",
            intentKeys = listOf("activity"),
            objectKeys = listOf("file_path", "path", "filePath"),
            pathKeys = setOf("file_path", "path", "filePath"),
        ),
        "write" to Rule(
            BotActivityCategory.WRITING, "在写文件",
            intentKeys = listOf("activity"),
            objectKeys = listOf("file_path", "path", "filePath"),
            pathKeys = setOf("file_path", "path", "filePath"),
        ),
        "edit" to Rule(
            BotActivityCategory.WRITING, "在改文件",
            intentKeys = listOf("activity"),
            objectKeys = listOf("file_path", "path", "filePath"),
            pathKeys = setOf("file_path", "path", "filePath"),
        ),
        "str_replace_editor" to Rule(
            BotActivityCategory.WRITING, "在改文件",
            objectKeys = listOf("file_path", "path", "filePath"),
            pathKeys = setOf("file_path", "path", "filePath"),
        ),
        "glob" to Rule(
            BotActivityCategory.SEARCHING, "在找文件",
            intentKeys = listOf("activity"),
            objectKeys = listOf("pattern"),
        ),
        "grep" to Rule(
            BotActivityCategory.SEARCHING, "在搜内容",
            intentKeys = listOf("activity"),
            objectKeys = listOf("pattern"),
            secondaryKeys = listOf("path"),
        ),
        "web_search" to Rule(
            BotActivityCategory.SEARCHING, "在网上搜",
            intentKeys = listOf("activity"),
            objectKeys = listOf("query", "queries"),
            objectKind = ObjectKind.QUERY,
        ),
        "web_fetch" to Rule(
            BotActivityCategory.BROWSING, "在开网页",
            intentKeys = listOf("activity"),
            objectKeys = listOf("url"),
            objectKind = ObjectKind.URL,
        ),
        "job_list" to Rule(BotActivityCategory.RUNNING, "看看进展"),
        "job_output" to Rule(BotActivityCategory.RUNNING, "等待结果"),
        "job_kill" to Rule(BotActivityCategory.RUNNING, "停止任务"),
        "todo_write" to Rule(BotActivityCategory.WRITING, "整理待办"),
        "create_goal" to Rule(BotActivityCategory.WRITING, "定个目标", objectKeys = listOf("objective")),
        "get_goal" to Rule(BotActivityCategory.READING, "看看目标"),
        "update_goal" to Rule(BotActivityCategory.WRITING, "更新目标", objectKeys = listOf("objective")),
        "task" to Rule(BotActivityCategory.MESSAGING, "启动子任务", intentKeys = listOf("task_title", "description")),
        "awaittask" to Rule(BotActivityCategory.RUNNING, "等子任务结果"),
        "stopsubagent" to Rule(BotActivityCategory.RUNNING, "停止子任务"),
        "updatememory" to Rule(
            BotActivityCategory.MEMORY, "在记笔记",
            objectKeys = listOf("path"), pathKeys = setOf("path"),
        ),
        "readmemory" to Rule(
            BotActivityCategory.MEMORY, "在翻记忆",
            objectKeys = listOf("path"), pathKeys = setOf("path"),
        ),
        "recallmemory" to Rule(BotActivityCategory.MEMORY, "回想一下", objectKeys = listOf("query")),
        "updateroutine" to Rule(BotActivityCategory.WRITING, "修改例行任务", objectKeys = listOf("title")),
        "listroutines" to Rule(BotActivityCategory.READING, "看看例行任务"),
        "sendtouser" to Rule(BotActivityCategory.MESSAGING, "整理回复", allowsPublicText = false),
        "send_to_user" to Rule(BotActivityCategory.MESSAGING, "整理回复", allowsPublicText = false),
        "ask_user" to Rule(BotActivityCategory.MESSAGING, "想问问你", allowsPublicText = false),
        "show_next_steps" to Rule(BotActivityCategory.MESSAGING, "给你选项", allowsPublicText = false),
        "show_attachment" to Rule(
            BotActivityCategory.MESSAGING, "送上附件",
            objectKeys = listOf("path"), pathKeys = setOf("path"), allowsPublicText = false,
        ),
        "show_document" to Rule(
            BotActivityCategory.READING, "打开文档",
            objectKeys = listOf("title", "path"), pathKeys = setOf("path"), allowsPublicText = false,
        ),
        "show_progress" to Rule(
            BotActivityCategory.WRITING, "更新进度",
            objectKeys = listOf("title"), allowsPublicText = false,
        ),
        "show_checklist" to Rule(
            BotActivityCategory.WRITING, "列个清单",
            objectKeys = listOf("title"), allowsPublicText = false,
        ),
        "show_link" to Rule(
            BotActivityCategory.MESSAGING, "放上链接",
            objectKeys = listOf("links", "url"), objectKind = ObjectKind.LINKS, allowsPublicText = false,
        ),
        "requestapproval" to Rule(
            BotActivityCategory.MESSAGING, "请你确认",
            objectKeys = listOf("detail"), allowsPublicText = false,
        ),
        "sendtoagent" to Rule(
            BotActivityCategory.MESSAGING, "给其他 Bot 发消息",
            objectKeys = listOf("bot_name"), allowsPublicText = false,
        ),
        "createteammate" to Rule(
            BotActivityCategory.MESSAGING, "创建协作 Bot",
            objectKeys = listOf("name"), allowsPublicText = false,
        ),
    )

    private val unknownRule = Rule(BotActivityCategory.GENERIC, "等待操作结果")

    private val genericFillers: Set<String> = setOf(
        "思考中", "整理思绪", "准备下一步", "马上就好", "正在处理", "处理中",
        "等待响应", "正在回复", "好的", "我来看看", "我看一下", "稍等", "开始",
    )

    private val completionPrefixes: List<String> = listOf(
        "已完成", "已成功", "已验证", "已确认", "已修复", "已合并", "已发送", "已删除", "已通过", "已解决",
        "completed", "verified", "done", "all tests passed",
    )

    private val credentialRegex = Regex(
        """(?i)(bearer\s+\S+|(?:api[_-]?key|token|password|secret)\s*[:=]\s*\S+|sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xox[a-z]-[A-Za-z0-9-]+|AKIA[0-9A-Z]{8,})""",
    )

    private fun bareToolName(rawName: String): String {
        val trimmed = rawName.trim()
        val lastSep = trimmed.lastIndexOf("__")
        return if (lastSep >= 0 && lastSep + 2 < trimmed.length) {
            trimmed.substring(lastSep + 2)
        } else {
            trimmed
        }
    }

    private fun ruleFor(rawName: String): Rule =
        rules[bareToolName(rawName).lowercase()] ?: unknownRule

    private data class PendingCall(
        val id: String,
        val name: String,
        val time: Long,
        val resolution: Resolution,
    )

    private data class LastReturn(
        val call: PendingCall,
        val index: Int,
        val failed: Boolean,
        val time: Long,
    )

    private data class Phase(
        val index: Int,
        val streaming: Boolean,
        val time: Long,
    )

    /** Fold the open turn's ordered events into the single visible [BotActivity]. */
    public fun activity(events: List<BotSessionLogRecord>): BotActivity? {
        val firstEvent = events.firstOrNull() ?: return null
        val startTime = firstEvent.time.coerceAtLeast(0L)
        val pending = mutableListOf<PendingCall>()
        val seenIds = mutableSetOf<String>()
        var lastReturn: LastReturn? = null
        var phase: Phase? = null
        var currentStep: Int? = null
        var streamText = ""
        var messageText: String? = null
        var candidateStep: Int? = null

        fun clearCandidate() {
            streamText = ""
            messageText = null
            candidateStep = null
        }

        fun candidate(): String? = messageText ?: streamText.takeIf { it.isNotEmpty() }

        events.forEachIndexed { index, event ->
            val time = event.time.coerceAtLeast(0L)
            val eventStep = (event.data["step"] as? JsonNumber)?.asLongOrNull()?.toInt()
            when (event.type) {
                "turn/start" -> {
                    currentStep = null
                    clearCandidate()
                }
                "step/start" -> {
                    currentStep = eventStep
                    phase = Phase(index, streaming = false, time = time)
                    clearCandidate()
                }
                "assistant/stream" -> {
                    val channel = (event.data["channel"] as? JsonString)?.value
                    val chunk = (event.data["text"] as? JsonString)?.value
                    if (channel == "text" && !chunk.isNullOrBlank()) {
                        messageText = null
                        streamText += chunk
                        candidateStep = eventStep ?: currentStep
                        phase = Phase(index, streaming = true, time = time)
                    }
                }
                "assistant/message" -> {
                    val text = publicMessageText(event.data)
                    if (text != null) {
                        streamText = ""
                        messageText = text
                        candidateStep = eventStep ?: currentStep
                        phase = Phase(index, streaming = true, time = time)
                    }
                }
                "tool/call" -> {
                    val id = (event.data["callId"] as? JsonString)?.value?.trim().orEmpty()
                    val callStep = eventStep ?: currentStep
                    val usable = candidate()?.let { text ->
                        if (candidateStep != null && callStep != null) {
                            if (candidateStep == callStep) text else null
                        } else {
                            text
                        }
                    }
                    clearCandidate()
                    if (id.isNotEmpty() && !seenIds.add(id)) return@forEachIndexed
                    val name = (event.data["name"] as? JsonString)?.value.orEmpty()
                    val args = parseArguments(event.data["arguments"])
                    pending += PendingCall(
                        id = id,
                        name = name,
                        time = time,
                        resolution = sentence(toolName = name, arguments = args, publicText = usable),
                    )
                }
                "tool/result" -> {
                    clearCandidate()
                    val id = toolResultCallId(event.data) ?: return@forEachIndexed
                    val matchIndex = if (id.isEmpty()) {
                        if (pending.size == 1) 0 else -1
                    } else {
                        pending.indexOfFirst { it.id.isNotEmpty() && it.id == id }
                    }
                    if (matchIndex < 0) return@forEachIndexed
                    val call = pending.removeAt(matchIndex)
                    val messageObj = (event.data["message"] as? JsonObject)?.members
                    val isError = (messageObj?.get("isError") as? JsonBool)?.value == true ||
                        event.data["error"] is JsonObject
                    lastReturn = LastReturn(call, index, isError, time)
                }
                "turn/end" -> {
                    clearCandidate()
                    return null
                }
            }
        }

        val activeCall = pending.lastOrNull()
        if (activeCall != null) {
            return BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = activeCall.resolution.text,
                category = activeCall.resolution.category,
                startedAt = activeCall.time,
            )
        }
        val latestPhase = phase
        if (latestPhase != null && latestPhase.streaming && latestPhase.index > (lastReturn?.index ?: -1)) {
            return BotActivity(
                status = BotActivityStatus.STREAMING,
                detail = "正在回复",
                category = BotActivityCategory.REPLYING,
                startedAt = latestPhase.time,
            )
        }
        val ret = lastReturn
        if (ret != null) {
            val started = if (latestPhase != null && latestPhase.index > ret.index) latestPhase.time else ret.time
            return BotActivity(
                status = BotActivityStatus.THINKING,
                detail = if (ret.failed) "这步遇到问题" else ret.call.resolution.text,
                category = BotActivityCategory.REVIEWING,
                startedAt = started,
            )
        }
        return BotActivity(
            status = BotActivityStatus.THINKING,
            detail = "",
            category = BotActivityCategory.THINKING,
            startedAt = latestPhase?.time ?: startTime,
        )
    }

    public fun sentence(
        toolName: String,
        arguments: Map<String, JsonValue>,
        publicText: String?,
    ): Resolution {
        val rule = ruleFor(toolName)
        for (key in rule.intentKeys) {
            if (key == "activity" && toolName !in exactActivityToolNames) continue
            val raw = (arguments[key] as? JsonString)?.value ?: continue
            val text = displayText(raw) ?: continue
            return Resolution(text = text, category = rule.category)
        }
        if (rule.allowsPublicText && publicText != null) {
            val text = displayText(publicText)
            if (text != null) return Resolution(text = text, category = rule.category)
        }
        var label = rule.label
        val obj = objectText(rule, arguments)
        if (obj != null) label = "$label · $obj"
        val sec = secondaryText(rule, arguments)
        if (sec != null) {
            val candidate = "$label · $sec"
            if (fitsShortBound(candidate)) label = candidate
        }
        return Resolution(text = shortened(label), category = rule.category)
    }

    internal fun displayText(raw: String): String? {
        val cleaned = cleanOneLine(raw)
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase()
        if (cleaned in genericFillers) return null
        if (cleaned.startsWith("已收到") && cleaned.endsWith("结果")) return null
        if (completionPrefixes.any { lower.startsWith(it) }) return null
        if (credentialRegex.containsMatchIn(cleaned)) return null
        return shortened(cleaned)
    }

    private fun cleanOneLine(raw: String): String {
        val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() } ?: return ""
        val collapsed = firstLine.trim().replace(Regex("\\s+"), " ")
        return collapsed.trimEnd('。', '！', '？', '!', '?', '；', ';', '，', ',', '、', '.', '…')
    }

    private fun shortBound(text: String): Int {
        val hasCjk = text.any { ch ->
            val block = Character.UnicodeBlock.of(ch)
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
                block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
        }
        return if (hasCjk) 28 else 56
    }

    private fun fitsShortBound(text: String): Boolean = text.length <= shortBound(text)

    private fun shortened(text: String): String {
        val bound = shortBound(text)
        if (text.length <= bound) return text
        val slice = text.substring(0, bound)
        val cut = slice.lastIndexOfAny(charArrayOf('。', '！', '？', '；', '，', '、', '.', '!', '?', ';', ','))
        if (cut >= bound / 2) {
            return slice.substring(0, cut).trimEnd()
        }
        return slice.substring(0, (bound - 1).coerceAtLeast(1)).trimEnd() + "…"
    }

    private fun objectText(rule: Rule, args: Map<String, JsonValue>): String? {
        for (key in rule.objectKeys) {
            val v = args[key] ?: continue
            when (rule.objectKind) {
                ObjectKind.QUERY -> {
                    val q = (v as? JsonString)?.value
                        ?: (v as? JsonArray)?.values?.firstOrNull()?.let { (it as? JsonString)?.value }
                    if (!q.isNullOrBlank()) return shortened(cleanOneLine(q))
                }
                ObjectKind.URL -> {
                    val u = (v as? JsonString)?.value
                    if (!u.isNullOrBlank()) return shortened(displayHost(u))
                }
                ObjectKind.LINKS -> {
                    val u = (v as? JsonString)?.value
                        ?: (v as? JsonArray)?.values?.firstOrNull()?.let { item ->
                            (item as? JsonString)?.value
                                ?: ((item as? JsonObject)?.members?.get("url") as? JsonString)?.value
                        }
                    if (!u.isNullOrBlank()) return shortened(displayHost(u))
                }
                ObjectKind.PLAIN -> {
                    val s = (v as? JsonString)?.value
                    if (!s.isNullOrBlank()) {
                        val value = if (key in rule.pathKeys) basename(s) else cleanOneLine(s)
                        if (value.isNotEmpty()) return shortened(value)
                    }
                }
            }
        }
        return null
    }

    private fun secondaryText(rule: Rule, args: Map<String, JsonValue>): String? {
        for (key in rule.secondaryKeys) {
            val s = (args[key] as? JsonString)?.value ?: continue
            if (s.isBlank()) continue
            return shortened(basename(s))
        }
        return null
    }

    private fun basename(path: String): String {
        val trimmed = path.trim().trimEnd('/', '\\')
        val idx = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
        return if (idx >= 0 && idx + 1 < trimmed.length) trimmed.substring(idx + 1) else trimmed
    }

    private fun displayHost(rawUrl: String): String = try {
        val uri = URI(rawUrl.trim())
        uri.host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: cleanOneLine(rawUrl)
    } catch (_: Exception) {
        cleanOneLine(rawUrl)
    }

    private fun parseArguments(value: JsonValue?): Map<String, JsonValue> = when (value) {
        is JsonObject -> value.members
        is JsonString -> try {
            (JsonValue.parse(value.value) as? JsonObject)?.members ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        else -> emptyMap()
    }

    private fun toolResultCallId(data: Map<String, JsonValue>): String? {
        val direct = (data["callId"] as? JsonString)?.value?.trim()
        if (direct != null) return direct
        val messageObj = (data["message"] as? JsonObject)?.members ?: return null
        return (messageObj["toolCallId"] as? JsonString)?.value?.trim()
            ?: (messageObj["callId"] as? JsonString)?.value?.trim()
    }

    private fun publicMessageText(data: Map<String, JsonValue>): String? {
        val content = ((data["message"] as? JsonObject)?.members?.get("content")) ?: data["content"]
        if (content is JsonString) {
            return content.value.takeIf { it.isNotBlank() }
        }
        val array = content as? JsonArray ?: return null
        val texts = array.values.mapNotNull { part ->
            val obj = (part as? JsonObject)?.members ?: return@mapNotNull null
            if ((obj["type"] as? JsonString)?.value != "text") return@mapNotNull null
            (obj["text"] as? JsonString)?.value?.takeIf { it.isNotBlank() }
        }
        return texts.joinToString("\n").takeIf { it.isNotBlank() }
    }
}
