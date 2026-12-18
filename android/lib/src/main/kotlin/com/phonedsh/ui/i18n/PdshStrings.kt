// Central bilingual string resolver and formatter bridging legacy UiStrings/BotUiStrings/PcLinkText (BUG-AND-711).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.bot.driver.BotModelProviderPrompt
import com.phonedsh.ui.bot.page.chat.BotChatCopy
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.page.PcLinkText
import com.phonedsh.ui.state.ChatProcessCategory
import com.phonedsh.ui.state.ChatTurnState
import com.phonedsh.ui.state.EngineLifecycleStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Central bilingual translation and formatting layer for `:lib` and `:app`.
 *
 * Keeps all legacy `UiStrings` / `BotUiStrings` / `BotChatCopy` / `PcLinkText` constants intact
 * for golden & unit test compatibility while translating every user-visible UI label,
 * state badge, menu item, relative timestamp, and host-originated status consistently when
 * the active locale is English.
 */
public object PdshStrings {
    private const val MINUTE_MS: Long = 60_000L
    private const val HOUR_MS: Long = 3_600_000L
    private const val DAY_MS: Long = 86_400_000L

    private val EN_MONTH_DAY: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)

    /** Formats a relative timestamp in either English or Simplified Chinese. */
    public fun formatRelativeTime(
        updatedAtMs: Long,
        nowMs: Long,
        zone: ZoneId,
        isEnglish: Boolean,
    ): String {
        val delta = (nowMs - updatedAtMs).coerceAtLeast(0L)
        return if (isEnglish) {
            when {
                delta < MINUTE_MS -> "Just now"
                delta < HOUR_MS -> "${delta / MINUTE_MS} min ago"
                delta < DAY_MS -> "${delta / HOUR_MS} hr ago"
                else -> Instant.ofEpochMilli(updatedAtMs).atZone(zone).format(EN_MONTH_DAY)
            }
        } else {
            when {
                delta < MINUTE_MS -> UiStrings.JUST_NOW
                delta < HOUR_MS -> UiStrings.MINUTES_AGO.format(delta / MINUTE_MS)
                delta < DAY_MS -> UiStrings.HOURS_AGO.format(delta / HOUR_MS)
                else -> {
                    val date = Instant.ofEpochMilli(updatedAtMs).atZone(zone)
                    UiStrings.MONTH_DAY.format(date.monthValue, date.dayOfMonth)
                }
            }
        }
    }

    /** Formats a relative timestamp using [languageId] (`"en"`, `"zh"`, `"system"`, or `null`). */
    public fun formatRelativeTime(
        updatedAtMs: Long,
        nowMs: Long,
        zone: ZoneId,
        languageId: String?,
    ): String = formatRelativeTime(
        updatedAtMs = updatedAtMs,
        nowMs = nowMs,
        zone = zone,
        isEnglish = pdshIsEnglishForLanguage(languageId),
    )

    /** Localizes a [BotModelProviderPrompt] without breaking its Chinese companion constants. */
    public fun localizeBotPrompt(
        prompt: BotModelProviderPrompt,
        isEnglish: Boolean,
    ): BotModelProviderPrompt {
        if (!isEnglish) return prompt
        return when (prompt) {
            BotModelProviderPrompt.MISSING_PROVIDER -> BotModelProviderPrompt(
                title = "One step left: set up a model provider",
                detail = "Choose a model provider and enter your API key to start chatting with Bot.",
                actionTitle = "Configure",
            )
            BotModelProviderPrompt.MISSING_API_KEY -> BotModelProviderPrompt(
                title = "One step left: add an API key",
                detail = "The selected model provider has no API key yet. Add one to send messages.",
                actionTitle = "Configure",
            )
            BotModelProviderPrompt.CLOUD_SIGN_IN_OR_PROVIDER -> BotModelProviderPrompt(
                title = "One step left: set up a model provider",
                detail = "Sign in to your Tono account, or configure a model provider and API key in Settings.",
                actionTitle = "Configure",
            )
            BotModelProviderPrompt.UNREADABLE_API_KEY -> BotModelProviderPrompt(
                title = "Unable to read API key",
                detail = "Unlock your device and try again, or re-enter the key in Model providers.",
                actionTitle = "Configure",
            )
            else -> BotModelProviderPrompt(
                title = localize(prompt.title, true),
                detail = localize(prompt.detail, true),
                actionTitle = localize(prompt.actionTitle, true),
            )
        }
    }

    /** Localizes [EngineLifecycleStatus] labels cleanly for both Chinese and English. */
    public fun engineStatusLabel(status: EngineLifecycleStatus, isEnglish: Boolean): String =
        if (isEnglish) {
            when (status) {
                EngineLifecycleStatus.UNKNOWN -> "Unknown"
                EngineLifecycleStatus.STOPPED -> "Stopped"
                EngineLifecycleStatus.STARTING -> "Starting"
                EngineLifecycleStatus.RUNNING -> "Running"
                EngineLifecycleStatus.RECOVERING -> "Recovering"
                EngineLifecycleStatus.FAILED -> "Failed"
            }
        } else {
            when (status) {
                EngineLifecycleStatus.UNKNOWN -> UiStrings.UNKNOWN
                EngineLifecycleStatus.STOPPED -> "已停止"
                EngineLifecycleStatus.STARTING -> "启动中"
                EngineLifecycleStatus.RUNNING -> "运行中"
                EngineLifecycleStatus.RECOVERING -> "恢复中"
                EngineLifecycleStatus.FAILED -> "异常"
            }
        }

    /**
     * Resolves an engine status label from optional wire text [rawLabel] and [status],
     * preventing raw lowercase wire words (`running`, `stopped`, etc.) from leaking into
     * Chinese or English UI surfaces (BUG-AND-727).
     */
    public fun engineStatusText(
        rawLabel: String?,
        status: EngineLifecycleStatus?,
        isEnglish: Boolean,
    ): String {
        val wireStatus = when (rawLabel?.trim()?.lowercase(Locale.ROOT)) {
            "unknown" -> EngineLifecycleStatus.UNKNOWN
            "stopped" -> EngineLifecycleStatus.STOPPED
            "starting" -> EngineLifecycleStatus.STARTING
            "running" -> EngineLifecycleStatus.RUNNING
            "recovering" -> EngineLifecycleStatus.RECOVERING
            "failed" -> EngineLifecycleStatus.FAILED
            else -> null
        }
        if (wireStatus != null) return engineStatusLabel(wireStatus, isEnglish)
        if (!rawLabel.isNullOrBlank()) return localize(rawLabel, isEnglish)
        if (status != null) return engineStatusLabel(status, isEnglish)
        return if (isEnglish) "Unknown" else UiStrings.UNKNOWN
    }

    /** Formats a DSH turn-process header (`已完成，用时 30秒` / `Completed in 30s`). */
    public fun formatTurnProcessLabel(
        outcome: ChatTurnState,
        elapsedMillis: Long?,
        isEnglish: Boolean,
    ): String = if (isEnglish) {
        when (outcome) {
            ChatTurnState.RUNNING -> "Processing"
            ChatTurnState.STOPPED -> "Stopped"
            ChatTurnState.FAILED -> "Failed"
            ChatTurnState.COMPLETED -> elapsedMillis?.let { "Completed in ${formatRunDuration(it, true)}" } ?: "Completed"
        }
    } else {
        when (outcome) {
            ChatTurnState.RUNNING -> "正在处理"
            ChatTurnState.STOPPED -> "已停止"
            ChatTurnState.FAILED -> "处理失败"
            ChatTurnState.COMPLETED -> elapsedMillis?.let { "已完成，用时 ${formatRunDuration(it, false)}" } ?: "已完成"
        }
    }

    /** Formats an elapsed turn duration (`30秒` / `30s`, `1分12秒` / `1m 12s`). */
    public fun formatRunDuration(elapsedMillis: Long, isEnglish: Boolean): String {
        val total = (elapsedMillis.coerceAtLeast(1_000L) / 1_000L).toInt()
        val hours = total / 3600
        val minutes = (total / 60) % 60
        val seconds = total % 60
        return if (isEnglish) {
            buildString {
                if (hours > 0) append("${hours}h ")
                if (total >= 60) append("${minutes}m ")
                append("${seconds}s")
            }
        } else {
            buildString {
                if (hours > 0) append("${hours}小时")
                if (total >= 60) append("${minutes}分")
                append("${seconds}秒")
            }
        }
    }

    /** Formats a DSH process-group summary title in Chinese or English. */
    public fun formatProcessGroupTitle(
        categories: List<ChatProcessCategory>,
        running: Boolean,
        isEnglish: Boolean,
    ): String {
        if (!isEnglish) return ChatProcessCategory.title(categories, running)
        val unique = categories.distinct()
        val first = unique.firstOrNull() ?: ChatProcessCategory.THINKING
        if (running) {
            return if (unique.size == 1) first.englishRunningLabel()
            else unique.take(2).joinToString(" and ") { it.englishRunningLabel().replaceFirstChar(Char::lowercase) }
                .replaceFirstChar(Char::uppercase)
        }
        if (unique.size == 1) return first.englishFinishedLabel()
        if (unique.size == 2) {
            val second = unique[1].englishFinishedLabel().replaceFirstChar(Char::lowercase)
            return "${first.englishFinishedLabel()} and $second"
        }
        return unique.take(3).joinToString(", ") { it.englishFinishedLabel().replaceFirstChar(Char::lowercase) }
            .replaceFirstChar(Char::uppercase)
    }

    private fun ChatProcessCategory.englishRunningLabel(): String = when (this) {
        ChatProcessCategory.THINKING -> "Analyzing request"
        ChatProcessCategory.READ -> "Reading files"
        ChatProcessCategory.READ_IMAGE -> "Reading image"
        ChatProcessCategory.SEARCH -> "Searching code"
        ChatProcessCategory.EDIT -> "Editing files"
        ChatProcessCategory.WRITE -> "Writing files"
        ChatProcessCategory.COMMANDS -> "Running commands"
        ChatProcessCategory.CODE -> "Running code"
        ChatProcessCategory.WEB_SEARCH -> "Searching the web"
        ChatProcessCategory.WEB_FETCH -> "Fetching web page"
        ChatProcessCategory.SUBAGENTS -> "Coordinating subagents"
        ChatProcessCategory.PLAN -> "Updating plan"
        ChatProcessCategory.QUESTIONS -> "Waiting for your input"
        ChatProcessCategory.TOOLS -> "Calling tools"
    }

    private fun ChatProcessCategory.englishFinishedLabel(): String = when (this) {
        ChatProcessCategory.THINKING -> "Analyzed"
        ChatProcessCategory.READ -> "Read files"
        ChatProcessCategory.READ_IMAGE -> "Read image"
        ChatProcessCategory.SEARCH -> "Searched code"
        ChatProcessCategory.EDIT -> "Edited files"
        ChatProcessCategory.WRITE -> "Wrote files"
        ChatProcessCategory.COMMANDS -> "Ran commands"
        ChatProcessCategory.CODE -> "Ran code"
        ChatProcessCategory.WEB_SEARCH -> "Searched the web"
        ChatProcessCategory.WEB_FETCH -> "Fetched web page"
        ChatProcessCategory.SUBAGENTS -> "Coordinated subagents"
        ChatProcessCategory.PLAN -> "Updated plan"
        ChatProcessCategory.QUESTIONS -> "Asked a question"
        ChatProcessCategory.TOOLS -> "Used tools"
    }

    /** Localizes the Me -> Connected computer trailing status (`未配对` / `离线` / computer name). */
    public fun connectedComputerValue(value: String?, isEnglish: Boolean): String {
        if (value == null) return if (isEnglish) "Unknown" else UiStrings.UNKNOWN
        if (!isEnglish) return value
        return when (value) {
            "未配对" -> "Unpaired"
            "离线" -> "Offline"
            "在线" -> "Online"
            "未知" -> "Unknown"
            else -> value
        }
    }

    private const val PATTERN_CACHE_MAX_SIZE: Int = 512
    private val patternCache = ConcurrentHashMap<String, String>()

    /**
     * Translates known Chinese UI strings into English when [isEnglish] is `true`.
     * Returns [text] untouched when [isEnglish] is `false` or when [text] is user data.
     */
    public fun localize(text: String, isEnglish: Boolean): String {
        if (!isEnglish || text.isEmpty()) return text
        // Fast path: every key in EXACT_ZH_TO_EN and every regex/prefix pattern contains
        // at least one non-ASCII character, so pure ASCII strings (English copy, model
        // names, URLs, timestamps, code) never match and skip regex evaluation entirely.
        if (isPureAscii(text)) return text
        EXACT_ZH_TO_EN[text]?.let { return it }
        patternCache[text]?.let { return it }
        val translated = localizePattern(text) ?: text
        if (patternCache.size < PATTERN_CACHE_MAX_SIZE) {
            patternCache.putIfAbsent(text, translated)
        }
        return translated
    }

    private fun isPureAscii(text: String): Boolean {
        for (i in 0 until text.length) {
            if (text[i].code > 0x7F) return false
        }
        return true
    }

    private fun localizePattern(text: String): String? {
        MINUTES_AGO_RE.matchEntire(text)?.let { return "${it.groupValues[1]} min ago" }
        HOURS_AGO_RE.matchEntire(text)?.let { return "${it.groupValues[1]} hr ago" }
        MONTH_DAY_RE.matchEntire(text)?.let { match ->
            val month = match.groupValues[1].toIntOrNull() ?: return null
            val day = match.groupValues[2].toIntOrNull() ?: return null
            val monthNames = arrayOf(
                "Jan", "Feb", "Mar", "Apr", "May", "Jun",
                "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
            )
            if (month in 1..12) return "${monthNames[month - 1]} $day"
        }
        PERMISSIONS_SUMMARY_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} / ${it.groupValues[2]} allowed"
        }
        QUEUED_COUNT_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} queued"
        }
        PENDING_SLOT_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} pending"
        }
        BOT_MENU_SUMMARY_RE.matchEntire(text)?.let {
            return "Following ${it.groupValues[1]} · Needs attention ${it.groupValues[2]}"
        }
        BOT_PENDING_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} pending approval"
        }
        BOT_UNREAD_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} unread"
        }
        BOT_WAITING_PLURAL_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} waiting for confirmation"
        }
        BOT_SELECTED_RE.matchEntire(text)?.let {
            return "Selected: ${it.groupValues[1]}"
        }
        BOT_EMPTY_TITLE_RE.matchEntire(text)?.let {
            return "Hi, I'm ${it.groupValues[1]}"
        }
        BOT_ASK_PLACEHOLDER_RE.matchEntire(text)?.let {
            return "Ask ${it.groupValues[1]}"
        }
        BOT_PROGRESS_PERCENT_RE.matchEntire(text)?.let {
            return "Progress ${it.groupValues[1]}%"
        }
        BOT_PROGRESS_MORE_RE.matchEntire(text)?.let {
            return "Show all ${it.groupValues[1]} steps"
        }
        BOT_DURATION_RE.matchEntire(text)?.let {
            return "Took ${it.groupValues[1]}s"
        }
        BOT_ACTION_FAILED_RE.matchEntire(text)?.let {
            return "Failed to send: ${it.groupValues[1]}"
        }
        NEW_SESSION_INDEXED_RE.matchEntire(text)?.let {
            return "New Session ${it.groupValues[1]}"
        }
        PHONE_WORKSPACE_INDEXED_RE.matchEntire(text)?.let {
            return "Phone Workspace ${it.groupValues[1]}"
        }
        TURN_LABEL_RE.matchEntire(text)?.let {
            return "Turn ${it.groupValues[1]}"
        }
        SIGNED_VERSION_DEBUG_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} · Debug signing, not for release"
        }
        SIGNED_VERSION_RELEASE_RE.matchEntire(text)?.let {
            return "${it.groupValues[1]} · Release signing, releasable"
        }
        if (text.startsWith("当前：")) {
            return "Current: ${localize(text.removePrefix("当前："), true)}"
        }
        if (text.startsWith("模型：")) {
            return "Model: ${text.removePrefix("模型：")}"
        }
        if (text.startsWith("接口：")) {
            return "Endpoint: ${text.removePrefix("接口：")}"
        }
        if (text.startsWith("密钥尾号：")) {
            return "Key suffix: ${text.removePrefix("密钥尾号：")}"
        }
        if (text.startsWith("后台任务（") && text.endsWith("）")) {
            val n = text.removePrefix("后台任务（").removeSuffix("）")
            return "Background jobs ($n)"
        }
        if (text.startsWith("定时任务（") && text.endsWith("）")) {
            val n = text.removePrefix("定时任务（").removeSuffix("）")
            return "Scheduled tasks ($n)"
        }
        if (text.startsWith("回合失败")) {
            val apiKeyHintZh = "（API Key 无效或已被覆盖，请到设置重新粘贴）"
            val apiKeyHintEn = " (API key is invalid or was overwritten; please re-enter it in Settings)"
            val hasApiKeyHint = text.contains(apiKeyHintZh)
            val withoutHint = text.replace(apiKeyHintZh, "")
            val detail = withoutHint.removePrefix("回合失败").removePrefix("：").removePrefix(":").trim()
            val base = if (detail.isEmpty()) "Turn failed" else "Turn failed: $detail"
            return if (hasApiKeyHint) base + apiKeyHintEn else base
        }
        MODEL_DEFAULT_EFFORT_RE.matchEntire(text)?.let {
            return "Default effort · ${localize(it.groupValues[1], true)}"
        }
        ACCESS_MODE_LABEL_RE.matchEntire(text)?.let {
            return "Permission: ${localize(it.groupValues[1], true)}"
        }
        ACCESS_MODE_CONFIRM_OPEN_RE.matchEntire(text)?.let {
            return "Enable “${localize(it.groupValues[1], true)}”?"
        }
        CODE_EXPAND_ALL_RE.matchEntire(text)?.let {
            return "Show all ${it.groupValues[1]} lines"
        }
        CONTEXT_GROUP_COUNT_RE.matchEntire(text)?.let {
            return "· ${it.groupValues[1]}"
        }
        return null
    }

    private val MINUTES_AGO_RE = Regex("^(\\d+)\\s*分钟前$")
    private val HOURS_AGO_RE = Regex("^(\\d+)\\s*小时前$")
    private val MONTH_DAY_RE = Regex("^(\\d+)月(\\d+)日$")
    private val PERMISSIONS_SUMMARY_RE = Regex("^(\\d+)\\s*/\\s*(\\d+)\\s*已允许$")
    private val QUEUED_COUNT_RE = Regex("^排队中\\s*(\\d+)\\s*条$")
    private val PENDING_SLOT_RE = Regex("^(\\d+)\\s*项需要处理$")
    private val BOT_MENU_SUMMARY_RE = Regex("^跟进中\\s*(\\d+)\\s*·\\s*需要你处理\\s*(\\d+)$")
    private val BOT_PENDING_RE = Regex("^(\\d+)\\s*项待审批$")
    private val BOT_UNREAD_RE = Regex("^(\\d+)\\s*条未读$")
    private val BOT_WAITING_PLURAL_RE = Regex("^(\\d+)\\s*项等你确认$")
    private val BOT_SELECTED_RE = Regex("^已选择：(.+)$")
    private val BOT_EMPTY_TITLE_RE = Regex("^嗨，我是\\s*(.+)$")
    private val BOT_ASK_PLACEHOLDER_RE = Regex("^向\\s*(.+)\\s*提问$")
    private val BOT_PROGRESS_PERCENT_RE = Regex("^完成进度\\s*(\\d+)%$")
    private val BOT_PROGRESS_MORE_RE = Regex("^显示全部\\s*(\\d+)\\s*步$")
    private val BOT_DURATION_RE = Regex("^用时\\s*(.+)\\s*秒$")
    private val BOT_ACTION_FAILED_RE = Regex("^未能送出：(.+)$")
    private val NEW_SESSION_INDEXED_RE = Regex("^新会话\\s*(\\d+)$")
    private val PHONE_WORKSPACE_INDEXED_RE = Regex("^手机工作区\\s*(\\d+)$")
    private val TURN_LABEL_RE = Regex("^第\\s*(\\d+)\\s*回合$")
    private val SIGNED_VERSION_DEBUG_RE = Regex("^(.+)\\s*·\\s*调试签名，不可发布$")
    private val SIGNED_VERSION_RELEASE_RE = Regex("^(.+)\\s*·\\s*正式签名，可发布$")
    private val MODEL_DEFAULT_EFFORT_RE = Regex("^默认强度\\s*·\\s*(.+)$")
    private val ACCESS_MODE_LABEL_RE = Regex("^权限：(.+)$")
    private val ACCESS_MODE_CONFIRM_OPEN_RE = Regex("^开启「(.+)」？$")
    private val CODE_EXPAND_ALL_RE = Regex("^展开全部\\s*(\\d+)\\s*行$")
    private val CONTEXT_GROUP_COUNT_RE = Regex("^·\\s*(\\d+)\\s*条$")

    /** Comprehensive exact Chinese -> English map covering all high-frequency UI surfaces. */
    private val HAND_ZH_TO_EN: Map<String, String> = mapOf(
        // Common actions & states
        "保存" to "Save",
        "关闭抽屉" to "Close drawer",
        "取消" to "Cancel",
        "完成" to "Done",
        "返回" to "Back",
        "关闭" to "Close",
        "好" to "OK",
        "重试" to "Retry",
        "删除" to "Delete",
        "编辑" to "Edit",
        "创建" to "Create",
        "创建中…" to "Creating…",
        "复制" to "Copy",
        "已复制" to "Copied",
        "分享" to "Share",
        "未知" to "Unknown",
        "不可用" to "Unavailable",
        "未设置" to "Not set",
        "已选择" to "Selected",
        "已展开" to "Expanded",
        "已折叠" to "Collapsed",
        "已收起" to "Collapsed",
        "展开" to "Expand",
        "收起" to "Collapse",
        "展开全部" to "Expand all",
        "是" to "Yes",
        "否" to "No",
        "更多" to "More",
        "刷新" to "Refresh",
        "读取不到这项状态，未做任何假设" to "Couldn't read this status; nothing is assumed",
        "通知权限" to "Notifications",
        "前台服务通知可见，后台回合能显示进度" to "The foreground-service notification is visible; background turns can show progress",
        "降级" to "Degraded",
        "通知不可见：后台回合降级为仅前台，被杀或中断的下次打开时报告" to "Notifications hidden: background turns run in the foreground only; killed or interrupted turns are reported next launch",
        "电池优化" to "Battery optimization",
        "已豁免" to "Exempt",
        "后台回合不受电池优化限制" to "Background turns are not limited by battery optimization",
        "未豁免" to "Not exempt",
        "后台回合可能被系统中断；分发政策只引导用户关闭，不申请豁免" to "Background turns may be interrupted by the system; the app only guides you to turn it off and does not request an exemption",
        "返回手势" to "Back gesture",
        "系统预测性返回" to "System predictive back",
        "返回由系统手势承载，页面栈逐级出栈" to "Back follows the system gesture, one page at a time",
        "返回按系统默认处理" to "Back uses the system default",
        "白名单为空：任何出网请求都会被拒绝。这是当前生效的策略，不是读取失败，也不是没有数据。" to "The allow list is empty: every outbound request is denied. This is the policy in effect, not a read failure or missing data.",
        "规则包含 *：任何 http(s) 目标都会被放行，白名单不再限制出网" to "The rules include *: any http(s) destination is allowed; the allow list no longer limits outbound traffic",
        "宿主没有报告出网白名单，无法判断放行还是拒绝" to "The host did not report an allow list, so allow or deny can't be determined",
        "地址" to "Addresses",
        "%d 个地址" to "%d addresses",
        "当前策略" to "Current policy",
        "全部拒绝" to "Deny all",
        "全部放行" to "Allow all",
        "白名单状态未知" to "Allow list status unknown",
        "出网白名单读取失败" to "Couldn't read the network allow list",
        "规则语法" to "Rule syntax",
        "允许连任何网站" to "Allow any website",
        "打开之后，下面这些地址就不起作用了。" to "When on, the addresses below don't apply.",
        "现在不起作用" to "Not in effect",
        "恢复成默认的" to "Restore defaults",
        "添加地址" to "Add address",
        "添加" to "Add",
        "删除这个地址" to "Delete this address",
        "删除这个地址？" to "Delete this address?",
        "删掉之后,这个地址就连不上了。" to "Once deleted, this address can't be reached.",
        "只写域名,不用写 http://" to "Domain only, no http://",
        "还没有定时任务" to "No scheduled tasks yet",
        "到点让它自己跑，结果回到原会话。" to "Runs on its own at the set time; results come back to the original chat.",
        "新建任务" to "New task",
        "知道了" to "Got it",
        "继续" to "Continue",
        "允许" to "Allow",
        "拒绝" to "Deny",
        "提交" to "Submit",
        "暂停" to "Pause",
        "清除" to "Clear",
        "导入" to "Import",
        "打开" to "Open",
        "搜索" to "Search",
        "重命名" to "Rename",
        "编辑名称" to "Rename",
        "归档" to "Archive",
        "恢复" to "Restore",
        "刚刚" to "Just now",
        "空闲" to "Idle",
        "等待" to "Waiting",
        "运行中" to "Running",
        "启动中" to "Starting",
        "未启动" to "Stopped",
        "恢复中" to "Recovering",
        "失败" to "Failed",
        "已完成" to "Completed",
        "已取消" to "Cancelled",
        "进行中" to "In progress",
        "已暂停" to "Paused",
        "受阻" to "Blocked",
        "已开启" to "On",
        "已关闭" to "Off",
        "已启用" to "Enabled",
        "已停用" to "Disabled",
        "在线" to "Online",
        "离线" to "Offline",
        "未配对" to "Unpaired",
        "需要设置" to "Setup required",
        "待配置模型" to "Model setup required",
        "待配置模型服务" to "Model setup required",
        "引擎启动中" to "Engine starting",
        "引擎未启动" to "Engine not started",
        "引擎就绪" to "Engine ready",
        "状态未知" to "Status unknown",
        "调试签名，不可发布" to "Debug signing, not for release",
        "正式签名，可发布" to "Release signing, releasable",

        // Bottom bar & Navigation
        "发现" to "Discover",
        "我的" to "Me",
        "设置" to "Settings",
        "对话" to "Chat",
        "会话" to "Sessions",
        "会话列表" to "Sessions",
        "会话抽屉" to "Session drawer",
        "工作文件夹" to "Workspace folders",
        "文件夹" to "Folders",
        "默认文件夹" to "Default folder",
        "手机工作区" to "Phone Workspace",
        "手机" to "Phone",
        "工作区" to "Workspace",

        // Context menus (tokens.json interaction.contextMenu)
        "在这里新建会话" to "New session here",
        "删除文件夹" to "Delete folder",
        "删除文件夹？" to "Delete folder?",
        "新建文件夹" to "New folder",
        "重命名文件夹" to "Rename folder",
        "重命名会话" to "Rename session",
        "会话名称" to "Session name",
        "文件夹名称" to "Folder name",
        "查看来源" to "View source",
        "查看全文" to "View full text",
        "设为主 Bot" to "Set as main Bot",
        "改名" to "Rename",
        "外观" to "Appearance",
        // Bot appearance picker (PC-20261215-botfish-elephant-3d): outfit
        // label, the four elephant outfits and their accessibility hints.
        "造型" to "Style",
        "颜色" to "Color",
        "经典原版" to "Classic",
        "元气蝴蝶结" to "Bow",
        "耳机星芒夹" to "Headphones",
        "贝雷帽围巾" to "Beret & scarf",
        "经典原版・纯色小象" to "Classic · plain elephant",
        "元气蝴蝶结・耳根珍珠蝴蝶结" to "Bow · pearl bows by the ears",
        "耳机星芒夹・挂颈耳机与星芒发夹" to "Headphones · neck headphones and star clip",
        "贝雷帽围巾・贝雷帽与针织围巾" to "Beret & scarf · beret and knit scarf",
        "修改外观" to "Edit appearance",
        "隐藏" to "Hide",
        "取消隐藏" to "Unhide",
        "删除 Bot" to "Delete Bot",
        "删除服务" to "Delete Provider",

        // Home Drawer
        "新会话" to "New Session",
        "新建会话" to "New Session",
        "当前会话" to "Current session",
        "当前回合进行中" to "Turn in progress",
        "还没有会话" to "No sessions yet",
        "文件夹列表未知" to "Folder list unknown",
        "已归档，可在 我的 › 已归档会话 里找回" to "Archived. Find it in Me › Archived sessions",
        "正在归档" to "Archiving",
        "里面的会话会留着，只是不再放在这个文件夹里。" to "Sessions inside will be kept and moved out of this folder.",
        "会话和文件夹列表读取失败，请重试" to "Failed to load sessions and folders. Please try again.",
        "未能在此文件夹中新建会话，请刷新后重试" to "Could not create a session in this folder. Refresh and try again.",
        "会话或文件夹修改失败，请刷新后重试" to "Failed to update session or folder. Refresh and try again.",
        "会话或文件夹修改未确认，请刷新列表后重试" to "Update was not confirmed. Refresh and try again.",
        "归档结果与此会话不匹配，归档状态未确认" to "Archive response did not match this session.",
        "归档未完成，会话仍保留，可重试" to "Archive did not complete. Session kept; you can retry.",
        "此主机暂不支持归档，会话仍保留" to "Archiving is not supported on this host.",
        "归档状态未确认，请刷新列表后再试" to "Archive status unconfirmed. Refresh and try again.",

        // PC Link & Connected Computer
        "已连接的电脑" to "Connected computer",
        "连接电脑" to "Connect computer",
        "配对新电脑" to "Pair new computer",
        "解除配对" to "Unpair",
        "解除当前配对" to "Unpair current computer",
        "还没有连接电脑" to "No computer connected",
        "在电脑上运行 pclink pair 打开配对，然后用这台手机扫码或粘贴配对链接。" to "Run pclink pair on your computer, then scan the QR code or paste the pairing link on this phone.",
        "电脑" to "Computer",
        "本机" to "This phone",
        "名称" to "Name",
        "DSH 版本" to "DSH version",
        "在线状态" to "Status",
        "本机指纹" to "Device fingerprint",
        "配对方式" to "Pairing method",
        "配对时间" to "Paired at",
        "中继" to "Relay",
        "未分组" to "Ungrouped",
        "未获取（电脑离线）" to "Unavailable (computer offline)",
        PcLinkText.PAIR_DESCRIPTION to "Once connected, this phone can continue DSH sessions on your computer.",
        PcLinkText.CONNECTING_TITLE to "Connecting to computer",
        PcLinkText.RESUME_CONNECTING to "This computer was in the background and is reconnecting.",
        PcLinkText.CACHED_RECONNECTING to "Connecting to computer. Showing the last cached list below.",
        PcLinkText.OFFLINE_TITLE to "Computer offline",
        PcLinkText.LOADING_PC_SESSIONS to "Loading PC sessions…",
        PcLinkText.NO_PC_SESSIONS to "No PC sessions yet. Tap New Session above to start one on your computer.",
        PcLinkText.PC_NEW_SESSION_UNPAIRED to "Connect a computer to start a PC session",
        PcLinkText.PC_NEW_SESSION_CONNECTING to "Connecting to computer",
        PcLinkText.PC_NEW_SESSION_OFFLINE to "Computer offline; cannot create session",
        PcLinkText.LONG_OFFLINE to "This computer has been offline for a long time. If its identity changed or it was unpaired, unpair it manually.",
        PcLinkText.LONG_OFFLINE_RECOVERY to "Unpair manually in Me › Connected computer.",
        PcLinkText.PC_UNPAIRED_PROMPT to "This computer unpaired from this phone",
        PcLinkText.COMPUTER_ONLINE_FOOTER to "This phone is connected to the DSH workspace on your computer. Sessions, approvals, and files stay on your computer.",
        PcLinkText.COMPUTER_OFFLINE_FOOTER to "While offline, the drawer stays on PC and will not switch back to Phone automatically.",
        PcLinkText.FINGERPRINT_FOOTER to "This fingerprint identifies your phone. Scanning the QR code or entering the pairing code confirms pairing directly.",
        PcLinkText.UNPAIR_CONFIRM_TITLE to "Unpair computer?",
        PcLinkText.UNPAIR_CONFIRM_MESSAGE to "This removes the pairing record only on this phone. Run pclink unpair on your computer as well to revoke it there.",
        PcLinkText.ALREADY_PAIRED_TITLE to "A computer is already paired",
        PcLinkText.ALREADY_PAIRED_MESSAGE to "Only one computer can be paired at a time. Unpair the current computer before pairing a new one.",
        PcLinkText.UNPAIR_FAILED_TITLE to "Unpair did not complete",
        PcLinkText.CAMERA_UNAVAILABLE to "Camera is unavailable or permission was denied. Allow camera access or use another method.",
        PcLinkText.SCAN_HINT to "Scan the QR code shown in your terminal",
        PcLinkText.MANUAL_CODE_HINT to "16 characters, single-use, valid for 5 minutes.",

        // Settings & Subpages
        "模型服务" to "Model providers",
        "还没有配置模型服务" to "No model providers configured",
        "添加一个模型服务并填写密钥后即可开始对话。" to "Add a model provider and API key to start chatting.",
        "服务" to "Services",
        "添加模型服务" to "Add model provider",
        "编辑默认服务" to "Edit default provider",
        "启动本地引擎" to "Start local engine",
        "重新启动引擎" to "Restart engine",
        "默认" to "Default",
        "待生效" to "Pending",
        "连接" to "Connection",
        "API 密钥" to "API Key",
        "替换 API 密钥" to "Replace API Key",
        "粘贴或输入 API 密钥" to "Paste or enter API key",
        "例如 DeepSeek" to "e.g. DeepSeek",
        "接口地址" to "API URL",
        "从剪贴板导入密钥" to "Paste key from clipboard",
        "模型" to "Model",
        "获取模型列表" to "Fetch models",
        "正在获取…" to "Fetching…",
        "默认模型" to "Default model",
        "高级设置" to "Advanced",
        "密钥与连接" to "Key & connection",
        "测试连接" to "Test connection",
        "正在测试…" to "Testing…",
        "正在保存…" to "Saving…",
        "删除已保存的密钥" to "Remove saved API key",
        "添加模型" to "Add model",
        "删除模型" to "Delete model",
        "推理强度" to "Reasoning effort",
        "模型 ID" to "Model ID",
        "上下文上限" to "Context window",
        "最大输出" to "Max output",
        "文本输入" to "Text input",
        "图片输入" to "Image input",
        "低" to "Low",
        "中" to "Medium",
        "高" to "High",
        "最高" to "Max",
        "保存或切换配置后，启动本地引擎即可生效。" to "Save or switch a provider, then start the local engine to apply.",
        "保存或切换配置后会自动应用；若当前有对话运行，将在本轮结束后生效。" to "Changes apply automatically; if a turn is running, they take effect after it finishes.",
        "当前运行时统一使用 Anthropic Messages 协议（请求 /v1/messages，密钥走 x-api-key）；请填写兼容 Anthropic Messages 的接口地址。" to "This runtime uses the Anthropic Messages protocol (/v1/messages with x-api-key). Enter an Anthropic Messages compatible endpoint.",
        "已保存模型服务，将在当前回合结束后自动生效" to "Model provider saved. It will take effect after the current turn finishes.",
        "已保存模型服务，正在自动应用" to "Model provider saved and applying now.",
        "读取模型列表失败" to "Failed to fetch model list.",
        UiStrings.PROVIDER_KEY_SAVED_LINE to "API key saved on this device.",
        UiStrings.PROVIDER_KEY_NONE_LINE to "No API key saved yet.",
        UiStrings.PROVIDER_KEY_UNREADABLE_LINE to "Saved API key could not be read. Re-enter or unlock device.",
        UiStrings.PROVIDER_KEY_STORE_HINT to "API keys are encrypted in Android Keystore and never written to logs.",
        UiStrings.PROVIDER_CONNECTION_FOOTER to "Enter your provider name, API key, and endpoint URL.",
        UiStrings.PROVIDER_MODEL_FOOTER to "Fetch or choose the default model for new sessions.",
        UiStrings.PROVIDER_ADVANCED_FOOTER to "Configure provider ID, reasoning effort, custom models, and connection test.",
        UiStrings.PROVIDER_EFFECT to "Changes take effect automatically without restarting the app.",
        UiStrings.PROVIDER_EMPTY_HINT to "Add a model provider and API key so the engine can send requests.",

        // DSH Composer, Model menu, Access mode menu, Thinking, Tools, Code block & Metrics (BUG-AND-727)
        UiStrings.COMPOSER_PLACEHOLDER_IDLE to "Send a message or task, / for commands, @ for files or chats",
        UiStrings.COMPOSER_PLACEHOLDER_STEER to "Add to current task…",
        UiStrings.COMPOSER_PLACEHOLDER_QUEUE to "Queue for next turn…",
        UiStrings.COMPOSER_SEND_LABEL to "Send message",
        UiStrings.COMPOSER_SEND_LABEL_STEER to "Add to current task",
        UiStrings.COMPOSER_SEND_LABEL_QUEUE to "Queue for next turn",
        UiStrings.COMPOSER_STOP_LABEL to "Stop",
        UiStrings.COMPOSER_STOPPING to "Stopping",
        UiStrings.COMPOSER_RUNNING to "Running",
        UiStrings.MODEL_UNAVAILABLE to "Model catalog unavailable",
        UiStrings.MODEL_SECTION_EFFORT to "Effort",
        UiStrings.MODEL_SECTION_MODEL to "Model",
        UiStrings.MODEL_DEFAULT_EFFORT to "Default effort",
        UiStrings.MODEL_LABEL to "Select model",
        UiStrings.EFFORT_OFF to "Off",
        UiStrings.ACCESS_MODE_UNAVAILABLE to "Unavailable",
        UiStrings.ACCESS_MODE_NONE to "No permission modes available.",
        UiStrings.ACCESS_MODE_HEADER_ALLOW to "No prompt before writing",
        UiStrings.ACCESS_MODE_HEADER_ASK to "Ask before every write",
        UiStrings.ACCESS_MODE_TITLE_FALLBACK to "Permission",
        UiStrings.ACCESS_MODE_CONFIRM_TITLE to "Switch permission?",
        UiStrings.ACCESS_MODE_CONFIRM_MESSAGE to "Edits and commands will run without asking.",
        UiStrings.ACCESS_MODE_CONFIRM_ACTION to "Enable",
        UiStrings.THINKING to "Thinking",
        UiStrings.CODE_COPY_ACTION to "Copy code",
        UiStrings.CODE_COLLAPSE to "Collapse",
        "复制成功" to "Copied",
        "分享回答" to "Share answer",
        UiStrings.TURN_USAGE_TITLE to "Turn usage",
        UiStrings.TURN_USAGE_PREFIX to "Usage",
        UiStrings.TURN_USAGE_CACHE_HIT to "Cache hit",
        UiStrings.TURN_USAGE_UNCACHED_INPUT to "Uncached input",
        UiStrings.TURN_USAGE_CACHE_READ to "Cache read",
        UiStrings.TURN_USAGE_CACHE_WRITE to "Cache write",
        UiStrings.TURN_USAGE_OUTPUT to "Output",
        UiStrings.TURN_USAGE_REASONING to "Reasoning",
        UiStrings.TURN_USAGE_TOTAL to "Total",
        "会话统计" to "Session stats",
        "Token 用量" to "Token usage",
        "上下文" to "Context",
        "轮 / 步" to "Turns / Steps",
        "模型用时" to "Model time",
        "工具调用用时" to "Tool time",
        "首 token 平均（TTFT）" to "Avg. TTFT",
        "输出速度（TPS）" to "Output speed (TPS)",
        "上下文已用" to "Context used",
        "估算用量 / 容量" to "Estimated usage / window",
        "系统提示" to "System prompt",
        "工具" to "Tools",
        "运行命令" to "Run command",
        "读取" to "Read",
        "读取图片" to "Read image",
        "搜索文件内容" to "Search files",
        "查找文件" to "Find files",
        "网页获取" to "Web fetch",
        "写入" to "Write",
        "更新任务清单" to "Update checklist",
        "提问" to "Question",
        "提交计划" to "Submit plan",
        UiStrings.CONTEXT_SOURCE_APPROVAL to "Approved",
        UiStrings.CONTEXT_SOURCE_FILES to "Files read",
        UiStrings.CONTEXT_SOURCE_COMMAND to "Command output",
        UiStrings.CONTEXT_SOURCE_SEARCH to "Search results",
        UiStrings.CONTEXT_COPY to "Copy context",

        // About, Runtime, Permissions, Archived, Folders, Tono, Bluetooth, MCP, WebSearch
        "关于" to "About",
        "关于 Phone DSH" to "About Phone DSH",
        "版本" to "Version",
        "构建" to "Build",
        "开源许可" to "Open-source licenses",
        "后台运行" to "Background running",
        "导出诊断信息" to "Export diagnostics",
        "导出诊断" to "Export diagnostics",
        "平台差异" to "Platform",
        "通知" to "Notifications",
        "电池优化豁免" to "Battery optimization exemption",
        "预测返回" to "Predictive back",
        "运行状态" to "Runtime status",
        "本次运行" to "This run",
        "最近出错" to "Last error",
        "已归档会话" to "Archived sessions",
        "手机权限" to "Phone permissions",
        "个人信息" to "Personal",
        "设备与传感器" to "Device & sensors",
        "系统与通知" to "System & notifications",
        "文件与数据" to "Files & data",
        "家庭与媒体" to "Home & media",
        "通讯录" to "Contacts",
        "日历" to "Calendar",
        "提醒事项" to "Reminders",
        "健康" to "Health",
        "照片" to "Photos",
        "相机" to "Camera",
        "麦克风" to "Microphone",
        "语音识别" to "Speech recognition",
        "定位" to "Location",
        "运动与健身" to "Motion & fitness",
        "蓝牙" to "Bluetooth",
        "蓝牙设备" to "Bluetooth devices",
        "设备连接" to "Devices",
        "本地网络" to "Local network",
        "生物识别" to "Biometrics",
        "面容确认" to "Biometric confirmation",
        "专注模式" to "Focus / Do Not Disturb",
        "实时活动" to "Live Activities",
        "快捷指令" to "Shortcuts",
        "文件与文件夹" to "Files & folders",
        "剪贴板" to "Clipboard",
        "设备状态" to "Device status",
        "家庭" to "Home",
        "音乐" to "Music",
        "已允许" to "Allowed",
        "已拒绝" to "Denied",
        "未请求" to "Not requested",
        "受系统限制" to "Restricted",
        "当前设备不可用" to "Unavailable on this device",
        "常开" to "Always on",
        "未验证 · 点击测试" to "Unverified · Tap to test",
        "可能已拒绝" to "May be denied",
        "已允许 · 写操作前确认" to "Allowed · Confirm before writes",
        "去系统设置" to "Open Settings",
        "DSH 常设授权" to "DSH standing approvals",
        "下一步建议用量" to "Next steps usage",
        "最近使用审计" to "Recent usage audit",
        "宿主没有报告使用审计" to "Usage audit not reported by host",
        "暂无使用记录" to "No usage records yet",
        "Tono 账号" to "Tono account",
        "定时任务" to "Scheduled tasks",
        "后台任务" to "Background jobs",
        "网页搜索" to "Web search",
        "网络访问" to "Network access",
        "MCP 与局域网设备" to "MCP & LAN devices",
        "SSH 主机" to "SSH hosts",
        "插件与工具" to "Plugins & tools",
        "Agent 预设" to "Agent presets",
        "新会话默认权限" to "Default permissions",
        "工作过程" to "Work details",
        "字号" to "Font size",
        "语言" to "Language",
        "跟随系统" to "System",
        "浅色" to "Light",
        "深色" to "Dark",

        // DSH Chat Page
        UiStrings.WAITING_ENGINE to "Waiting for engine…",
        UiStrings.WAITING_ENGINE_HINT to "Messages will appear here once the engine is ready",
        UiStrings.EMPTY_CHAT to "No messages yet",
        UiStrings.COMPOSER_LABEL to "Message",
        UiStrings.SEND to "Send",
        UiStrings.STOP to "Stop",
        UiStrings.QUEUED to "Queued",
        UiStrings.QUEUED_TAG to "Queued",
        UiStrings.STEERED_TAG to "Steered into current turn",
        UiStrings.SENDING_TAG to "Sending…",
        UiStrings.THINKING to "Thinking",
        UiStrings.TOOL_OK to "Done",
        UiStrings.TOOL_STOPPED to "Stopped",
        UiStrings.TOOL_NO_DETAIL to "No more details",
        UiStrings.ALLOW_ONCE to "Allow once",
        UiStrings.ALLOW_ALWAYS to "Always allow",
        UiStrings.MORE_PENDING to "1 more pending",
        UiStrings.APPROVAL_TITLE to "Approval required",
        UiStrings.QUESTION_TITLE to "Answer required",
        UiStrings.TURN_FAILED to "Turn failed",
        UiStrings.SEND_FAILED to "Send failed, draft kept",
        UiStrings.TOOL_FAILED to "Tool failed",
        UiStrings.PROVIDER_SETUP_TITLE to "One step left: set up a model provider",
        UiStrings.PROVIDER_SETUP_HINT to "Configure a model provider and API key to start chatting.",
        UiStrings.PROVIDER_SETUP_ACTION to "Set up model provider",
        UiStrings.ENGINE_NOT_STARTED to "Local engine not started",
        UiStrings.ENGINE_NOT_STARTED_HINT to "Start the local engine to begin chatting.",
        UiStrings.START_ENGINE to "Start local engine",
        UiStrings.STARTING_ENGINE to "Starting…",
        UiStrings.READY_TITLE to "Phone DSH",
        UiStrings.READY_SUBTITLE to "DeepSeek Harness on your phone",
        UiStrings.RUN_STATUS_STARTED to "Running",
        UiStrings.RUN_STATUS_PARKED to "Parked",
        UiStrings.RUN_STATUS_STOPPED to "Stopped",
        "朗读最近回复" to "Read last reply aloud",
        "当前选择" to "Selected",
        UiStrings.COMPOSER_ADD_MENU to "Add",
        UiStrings.COMPOSER_ADD_FILE to "Add file",
        UiStrings.COMPOSER_ADD_IMAGE to "Add photo",
        UiStrings.COMPOSER_ADD_REFERENCE to "Reference file",
        UiStrings.COMPOSER_ADD_COMMAND to "Slash command",
        UiStrings.COMPOSER_SLASH_LOADING to "Loading commands…",
        UiStrings.COMPOSER_SLASH_EMPTY to "No matching commands",
        UiStrings.COMPOSER_REFERENCE_EMPTY to "No matching files",
        UiStrings.COMPOSER_TRUNCATED to "Draft truncated to max length",
        UiStrings.COMPOSER_STEER_ATTACHMENT to "Attachments are queued for the next turn",
        UiStrings.RENAME_DIALOG_TITLE to "Rename session",
        UiStrings.RENAME_FIELD to "Session name",
        UiStrings.RENAME_SAVE to "Save",
        "回到最新" to "Latest",
        "导出对话记录" to "Export transcript",
        "本会话设置" to "Session settings",
        "右侧边栏" to "Workbench",
        "产物" to "Artifacts",
        "加载更早消息" to "Load earlier messages",
        "工作区还没有文件" to "No workspace files yet",
        "连接引擎后可导入或浏览工作区" to "Connect the engine to import or browse workspace files",
        "没有可显示的设置项" to "No settings to display",

        // Bot UI
        BotChatCopy.DRAWER_OPEN to "Open Bot list",
        BotChatCopy.INFO_OPEN to "Bot info",
        BotChatCopy.MENU_INFO to "Bot info & settings",
        BotChatCopy.MENU_MEMORY to "Memory",
        BotChatCopy.MENU_ROUTINES to "Routines",
        BotChatCopy.MENU_APPROVALS to "Approvals",
        BotChatCopy.EMPTY_BODY to "I can handle tasks, organize files, and look up information.\nHow can I help?",
        BotChatCopy.ATTACH to "Add attachment",
        BotChatCopy.SEND to "Send message",
        BotChatCopy.STEER to "Send and steer",
        BotChatCopy.STOP to "Stop current turn",
        BotChatCopy.DISMISS_ATTACHMENT_NOTICE to "Dismiss attachment notice",
        BotChatCopy.DISMISS_CARD to "Dismiss card",
        BotChatCopy.RECOMMENDED to "Recommended",
        BotChatCopy.SHOW_STEPS to "Show steps",
        BotChatCopy.HIDE_STEPS to "Hide steps",
        BotChatCopy.TASK_TITLE_FALLBACK to "Background task",
        BotChatCopy.DOCUMENT_TITLE_FALLBACK to "Document",
        BotChatCopy.DOCUMENT_CONTENTS to "Contents",
        BotChatCopy.DOCUMENT_NO_BODY to "No inline body.",
        BotChatCopy.CHECKLIST_SEND to "Send checklist to Bot",
        BotChatCopy.CHECKLIST_SENT to "Checklist sent",
        BotChatCopy.APPROVAL_FALLBACK_ACTION to "Action",
        BotChatCopy.APPROVAL_TITLE to "Allow this action?",
        BotChatCopy.APPROVAL_COMMAND to "Command",
        BotChatCopy.APPROVAL_ALLOW to "Allow",
        BotChatCopy.APPROVAL_ONCE to "Allow once",
        BotChatCopy.APPROVAL_ALWAYS to "Always allow",
        BotChatCopy.APPROVAL_SESSION to "Allow for this chat",
        BotChatCopy.APPROVAL_PERSISTENT to "User away; moved to pending.",
        BotChatCopy.APPROVAL_HIGH_RISK to "High risk",
        BotChatCopy.AUTOMATION_URGENT to "Urgent",
        BotChatCopy.AUTOMATION_QUIET to "Quiet hours",
        BotChatCopy.ACTION_NOT_COMPLETED to "Action did not complete",
        "正在加载历史" to "Loading history",
        "向上加载历史" to "Load earlier history",
        "消息来源" to "Message source",
        "表面" to "Surface",
        "序号" to "Sequence",
        "信任" to "Trust",
        "外部内容" to "External content",
        "关闭提示" to "Dismiss prompt",
        "图片" to "Image",
        "音频" to "Audio",
        "视频" to "Video",
        "表格" to "Table",
        "文档" to "Document",
        "压缩包" to "Archive",
        "文件" to "File",
        "每条消息最多 10 个附件。" to "Up to 10 attachments per message.",
        "无法读取所选附件。" to "Unable to read the selected attachment.",
        BotUiStrings.DRAWER_MANAGE to "Manage Bots",
        BotUiStrings.DRAWER_ADD to "Add Bot",
        BotUiStrings.DRAWER_EMPTY to "No Bots yet. Tap \"Add Bot\" above to create one.",
        BotUiStrings.DRAWER_STATE_THINKING to "Thinking",
        BotUiStrings.DRAWER_STATE_WORKING to "Running tool",
        BotUiStrings.DRAWER_STATE_REPLYING to "Replying",
        BotUiStrings.DRAWER_STATE_ALERTING to "Waiting for confirmation",
        BotUiStrings.DRAWER_STATE_SLEEPING to "Resting",
        BotUiStrings.DRAWER_NOMESSAGES to "No messages yet",
        BotUiStrings.DRAWER_MENU_LASTBOT to "This is the last Bot and cannot be deleted.",
        BotUiStrings.DRAWER_DELETE_CONFIRM to "Deleting stops active turns, denies pending approvals, revokes grants, archives sessions, and erases this Bot's memory, routines, and pending messages. This cannot be undone.",
        BotUiStrings.DRAWER_ERROR_UNKNOWNBOT to "This Bot no longer exists.",
        BotUiStrings.VALIDATION_NAME_EMPTY to "Name cannot be empty.",
        BotUiStrings.ERROR_RUNTIMEUNAVAILABLE to "Bot runtime disconnected: action was not performed.",
        BotUiStrings.RUNTIME_QUEUEDSEND to "Queued; will send automatically once the engine is ready",
        BotUiStrings.RUNTIME_ENGINENEEDSRESET to "Engine must be restarted to continue",
        BotUiStrings.RUNTIME_ENGINESTOPPED to "Engine stopped; messages are queued and will send when started",
        BotUiStrings.RUNTIME_ENGINESTART to "Start",
        BotUiStrings.REALTIME_DEGRADED to "Live updates interrupted, reconnecting…",
        "正在连接 Bot…" to "Connecting to Bot…",
        BotUiStrings.SETTLEMENT_SENT to "Sent",
        BotUiStrings.SETTLEMENT_SKIPPED to "Skipped",
        BotUiStrings.SETTLEMENT_CHECKLISTSENT to "Checklist sent",
        "已略过，视为拒绝" to "Skipped (treated as denied)",
        BotUiStrings.SETTLEMENT_APPROVALALLOWEDONCE to "Allowed once",
        BotUiStrings.SETTLEMENT_APPROVALSESSIONALLOWED to "Allowed for this chat",
        BotUiStrings.SETTLEMENT_APPROVALALWAYS to "Always allowed",
        BotUiStrings.SETTLEMENT_APPROVALDENIED to "Denied",
        BotUiStrings.SETTLEMENT_APPROVALTIMEDOUT to "Timed out (treated as denied)",
        BotUiStrings.SETTLEMENT_APPROVALEXPIRED to "Expired (treated as denied)",
        BotUiStrings.SETTLEMENT_APPROVALHANDLED to "Handled",
        BotUiStrings.SETTLEMENT_STEPSSUGGESTION to "Suggested next steps",
        BotUiStrings.SETTLEMENT_SUPERSEDED to "Expired; use the latest card",
        BotUiStrings.CHOICE_PENDING to "Sending…",
        BotUiStrings.CHOICE_REFUSAL_CARDEXPIRED to "This card expired. Use the latest one.",
        BotUiStrings.CHOICE_REFUSAL_ALREADYANSWERED to "Already answered",
        BotUiStrings.CHOICE_REFUSAL_ANSWERINFLIGHT to "Sending, please wait",
        BotUiStrings.CHOICE_REFUSAL_CARDDISMISSED to "This card was dismissed",
        BotUiStrings.CHOICE_REFUSAL_UNKNOWNCARD to "This card is no longer valid",
        BotUiStrings.ACTIVITY_THINKING_PRIMARY to "Thinking",
        BotUiStrings.ACTIVITY_READING_PRIMARY to "Reading files",
        BotUiStrings.ACTIVITY_SEARCHING_PRIMARY to "Searching",
        BotUiStrings.ACTIVITY_BROWSING_PRIMARY to "Opening page",
        BotUiStrings.ACTIVITY_RUNNING_PRIMARY to "Working",
        BotUiStrings.ACTIVITY_WRITING_PRIMARY to "Writing files",
        BotUiStrings.ACTIVITY_MEMORY_PRIMARY to "Checking memory",
        BotUiStrings.ACTIVITY_MESSAGING_PRIMARY to "Drafting reply",
        BotUiStrings.ACTIVITY_REVIEWING_PRIMARY to "Reviewing results",
        BotUiStrings.ACTIVITY_WAITING_PRIMARY to "Waiting for you",
        BotUiStrings.ACTIVITY_REPLYING_PRIMARY to "Replying",
        BotUiStrings.ACTIVITY_THINKING_ROTATION_0 to "Thinking…",
        BotUiStrings.ACTIVITY_THINKING_ROTATION_1 to "Organizing thoughts…",
        BotUiStrings.ACTIVITY_THINKING_ROTATION_2 to "Preparing next step…",
        BotUiStrings.ACTIVITY_REVIEWING_ROTATION_0 to "Reviewing results…",
        BotUiStrings.ACTIVITY_REVIEWING_ROTATION_1 to "Double-checking…",
        BotUiStrings.ACTIVITY_REVIEWING_ROTATION_2 to "Summarizing…",
        BotUiStrings.ACTIVITY_REPLYING_ROTATION_0 to "Replying…",
        BotUiStrings.ACTIVITY_REPLYING_ROTATION_1 to "Writing response…",
        BotUiStrings.ACTIVITY_REPLYING_ROTATION_2 to "Finishing reply…",
        BotUiStrings.ACTIVITY_GENERIC_ROTATION_0 to "Working…",
        BotUiStrings.ACTIVITY_GENERIC_ROTATION_1 to "In progress…",
        BotUiStrings.ACTIVITY_GENERIC_ROTATION_2 to "Almost ready…",
    )

    /** Phase B bridge entries first, so the hand-written table above wins on any overlap. */
    private val EXACT_ZH_TO_EN: Map<String, String> = PdshBridgeEntries.ALL + HAND_ZH_TO_EN
}

/** Composable shorthand: translates known Chinese UI copy when [LocalAppLocale] is English. */
@Composable
@ReadOnlyComposable
public fun pdshLocalize(text: String, languageId: String? = null): String =
    PdshStrings.localize(text, pdshIsEnglish(languageId))
