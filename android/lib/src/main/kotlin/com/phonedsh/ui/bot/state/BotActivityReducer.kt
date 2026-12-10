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
        // Built-in browser (P04 native MCP tools) — one concrete phrase each so the
        // activity line names the actual browser step instead of "等待操作结果".
        "browser_navigate" to Rule(BotActivityCategory.BROWSING, "正在打开网页", objectKeys = listOf("url"), objectKind = ObjectKind.URL),
        "browser_snapshot" to Rule(BotActivityCategory.BROWSING, "正在查看页面"),
        "browser_screenshot" to Rule(BotActivityCategory.BROWSING, "正在截取网页"),
        "browser_click" to Rule(BotActivityCategory.BROWSING, "正在点击网页元素"),
        "browser_fill" to Rule(BotActivityCategory.BROWSING, "正在填写网页表单"),
        "browser_press" to Rule(BotActivityCategory.BROWSING, "正在操作网页"),
        "browser_select_option" to Rule(BotActivityCategory.BROWSING, "正在选择网页选项"),
        "browser_scroll" to Rule(BotActivityCategory.BROWSING, "正在滚动页面"),
        "browser_wait_for" to Rule(BotActivityCategory.BROWSING, "正在等待页面响应"),
        "browser_fetch" to Rule(BotActivityCategory.BROWSING, "正在请求网页接口"),
        "browser_eval" to Rule(BotActivityCategory.BROWSING, "正在检查页面状态"),
        "browser_handoff" to Rule(BotActivityCategory.WAITING, "等你操作浏览器", allowsPublicText = false),
        // Device discovery / phone control / BLE families (P26 host tools).
        "bluetooth.scan" to Rule(BotActivityCategory.SEARCHING, "找找设备"),
        "network.browse" to Rule(BotActivityCategory.SEARCHING, "看看网络"),
        "android_connect" to Rule(BotActivityCategory.RUNNING, "连接手机"),
        "android_status" to Rule(BotActivityCategory.READING, "看看手机状态"),
        "android_device_info" to Rule(BotActivityCategory.READING, "看设备信息"),
        "android_shell" to Rule(BotActivityCategory.RUNNING, "在手机上操作"),
        "android_screenshot" to Rule(BotActivityCategory.READING, "看看屏幕"),
        "android_ui_dump" to Rule(BotActivityCategory.READING, "看看界面"),
        "android_tap" to Rule(BotActivityCategory.RUNNING, "点点屏幕"),
        "android_swipe" to Rule(BotActivityCategory.RUNNING, "滑一下屏幕"),
        "android_key" to Rule(BotActivityCategory.RUNNING, "按一下键"),
        "android_input_text" to Rule(BotActivityCategory.RUNNING, "输入文字"),
        "android_launch_app" to Rule(BotActivityCategory.RUNNING, "打开应用"),
        "android_force_stop" to Rule(BotActivityCategory.RUNNING, "关掉应用"),
        "android_clear_app_data" to Rule(BotActivityCategory.RUNNING, "清除应用数据"),
        "android_set_app_enabled" to Rule(BotActivityCategory.RUNNING, "启用或停用应用"),
        "android_install_apk" to Rule(
            BotActivityCategory.RUNNING, "安装应用",
            objectKeys = listOf("path"), pathKeys = setOf("path"),
        ),
        "android_install_existing_app" to Rule(BotActivityCategory.RUNNING, "恢复应用"),
        "android_uninstall_app" to Rule(BotActivityCategory.RUNNING, "卸载应用"),
        "android_app_permission" to Rule(BotActivityCategory.RUNNING, "调整应用权限"),
        "android_list_packages" to Rule(BotActivityCategory.SEARCHING, "看看有哪些应用", objectKeys = listOf("query")),
        "android_package_info" to Rule(BotActivityCategory.READING, "看看应用信息"),
        "android_list_users" to Rule(BotActivityCategory.READING, "看看用户"),
        "android_open_uri" to Rule(
            BotActivityCategory.BROWSING, "打开链接",
            objectKeys = listOf("uri", "url"), objectKind = ObjectKind.URL,
        ),
        "android_logcat" to Rule(BotActivityCategory.READING, "看看手机情况"),
        "android_list_apk_files" to Rule(BotActivityCategory.SEARCHING, "找找安装包"),
        "android_delete_apk_file" to Rule(
            BotActivityCategory.RUNNING, "删除安装包",
            objectKeys = listOf("path"), pathKeys = setOf("path"),
        ),
        "android_command_help" to Rule(BotActivityCategory.READING, "看看怎么操作"),
        "ble_devices" to Rule(BotActivityCategory.SEARCHING, "找找设备"),
        "ble_read" to Rule(BotActivityCategory.READING, "看看设备状态", objectKeys = listOf("device_name", "deviceName")),
        "ble_alert" to Rule(BotActivityCategory.RUNNING, "让设备提醒", objectKeys = listOf("device_name", "deviceName")),
        "ble_link_tools" to Rule(BotActivityCategory.READING, "看看设备功能", objectKeys = listOf("device_name", "deviceName")),
        "ble_link_call" to Rule(BotActivityCategory.RUNNING, "操作设备", objectKeys = listOf("device_name", "deviceName")),
        "ble_link_result" to Rule(BotActivityCategory.READING, "看看设备反馈", objectKeys = listOf("device_name", "deviceName")),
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

    private val leadingIsRegex = Regex("(?i)^is\\s+")
    private val whitespaceRegex = Regex("\\s+")
    private val trailingSetStatusPunctuation = setOf('。', '！', '？', '!', '?', '；', ';', '，', ',', '、', '.')

    /**
     * Grok-Bot-style `SetStatus` sanitizer (`qDt`): collapses whitespace,
     * strips a leading `"is "`, rejects credential-like strings, capitalizes
     * leading ASCII letters, and caps length (28 chars for CJK, 60 for Latin).
     */
    public fun cleanSetStatus(raw: String?): String? {
        if (raw == null) return null
        var text = raw.trim().replace(whitespaceRegex, " ")
        if (text.isEmpty()) return null
        text = text.replaceFirst(leadingIsRegex, "")
        while (text.isNotEmpty() && text.last() in trailingSetStatusPunctuation) {
            text = text.dropLast(1)
        }
        text = text.trim()
        if (text.isEmpty()) return null
        if (credentialRegex.containsMatchIn(text)) return null
        val first = text.first()
        if (first in 'a'..'z') {
            text = first.uppercaseChar() + text.substring(1)
        }
        val hasCjk = text.any { ch -> ch.code in 0x3400..0x4DBF || ch.code in 0x4E00..0x9FFF }
        val limit = if (hasCjk) 28 else 60
        return if (text.length > limit) text.take(limit - 1) + "…" else text
    }

    private fun isSetStatusTool(rawName: String): Boolean =
        bareToolName(rawName).equals("SetStatus", ignoreCase = true)

    /**
     * The turn's latest `SetStatus` phrase. It is ephemeral: it survives its own
     * `tool/result` and is replaced by a newer `SetStatus`, a visible tool call,
     * a streaming reply, or `turn/end` (spec/bot/v1/tool-contracts.md §13).
     */
    private data class ActiveSetStatus(
        val text: String,
        val index: Int,
        val time: Long,
    )

    /** Fold the open turn's ordered events into the single visible [BotActivity]. */
    public fun activity(events: List<BotSessionLogRecord>): BotActivity? {
        val firstEvent = events.firstOrNull() ?: return null
        val startTime = firstEvent.time.coerceAtLeast(0L)
        val pending = mutableListOf<PendingCall>()
        val seenIds = mutableSetOf<String>()
        var lastReturn: LastReturn? = null
        var activeSetStatus: ActiveSetStatus? = null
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
                    activeSetStatus = null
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
                    if (isSetStatusTool(name)) {
                        // Ephemeral status: never enters the pending/visible tool list,
                        // never reaches the transcript (BotDisplayContract hides it).
                        val rawStatus = (args["status"] as? JsonString)?.value
                            ?: (args["detail"] as? JsonString)?.value
                        cleanSetStatus(rawStatus)?.let { cleaned ->
                            activeSetStatus = ActiveSetStatus(text = cleaned, index = index, time = time)
                        }
                        return@forEachIndexed
                    }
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
                    // Cosmetic-only tools (`FishAction`, `SetStatus`) never become the
                    // visible activity step even when a result arrives for them.
                    if (!com.phonedsh.bot.rows.BotDisplayContract.isToolCallVisible(call.name)) {
                        return@forEachIndexed
                    }
                    val messageObj = (event.data["message"] as? JsonObject)?.members
                    val isError = (messageObj?.get("isError") as? JsonBool)?.value == true ||
                        event.data["error"] is JsonObject
                    lastReturn = LastReturn(call, index, isError, time)
                }
                "turn/end" -> {
                    activeSetStatus = null
                    clearCandidate()
                    return null
                }
            }
        }

        val activeCall = pending.lastOrNull {
            com.phonedsh.bot.rows.BotDisplayContract.isToolCallVisible(it.name)
        }
        if (activeCall != null) {
            return BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = activeCall.resolution.text,
                category = activeCall.resolution.category,
                startedAt = activeCall.time,
            )
        }
        val latestPhase = phase
        val lastToolOrStatusIndex = maxOf(lastReturn?.index ?: -1, activeSetStatus?.index ?: -1)
        if (latestPhase != null && latestPhase.streaming && latestPhase.index > lastToolOrStatusIndex) {
            return BotActivity(
                status = BotActivityStatus.STREAMING,
                detail = "正在输入…",
                category = BotActivityCategory.REPLYING,
                startedAt = latestPhase.time,
            )
        }
        val status = activeSetStatus
        val ret = lastReturn
        if (ret != null && ret.failed) {
            if (status != null && status.index > ret.index) {
                return BotActivity(
                    status = BotActivityStatus.TOOL_RUNNING,
                    detail = status.text,
                    category = BotActivityCategory.GENERIC,
                    startedAt = status.time,
                )
            }
            val started = if (latestPhase != null && latestPhase.index > ret.index) latestPhase.time else ret.time
            return BotActivity(
                status = BotActivityStatus.THINKING,
                detail = "上一步遇到问题，正在调整…",
                category = BotActivityCategory.REVIEWING,
                startedAt = started,
            )
        }
        if (status != null) {
            return BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = status.text,
                category = BotActivityCategory.GENERIC,
                startedAt = status.time,
            )
        }
        if (ret != null) {
            // Carry forward the completed tool call's action phrase and category
            // instead of flashing a transient "正在整理结果…" that the next
            // SetStatus, tool call or streaming reply immediately replaces.
            return BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = ret.call.resolution.text,
                category = ret.call.resolution.category,
                startedAt = ret.call.time,
            )
        }
        return BotActivity(
            status = BotActivityStatus.THINKING,
            detail = "正在思考…",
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
