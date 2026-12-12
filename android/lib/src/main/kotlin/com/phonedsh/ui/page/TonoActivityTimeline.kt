// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 账户与用量 › 明细 (iOS `TonoActivityTimeline.swift`).
//
// Wallet changes and daily usage in one timeline, grouped by day, newest
// first. Tabs 全部 / 对话 / 语音合成 / 语音识别 / 通话 narrow it to one service's
// spending; 配置模型 on the first date's line opens that 模型服务 tab. The host
// reads the cloud (`TonoAccountLoadActivity`) and hands over [TonoActivityFacts].
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.TonoAccountMetrics
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId

/** One route's spending on one day (`llm.anthropic`, `tts`, …). */
@Immutable
public data class TonoActivityRoute(public val route: String, public val chargedMicroCredits: String)

/** One line of 明细: a wallet change, or one day's usage. */
@Immutable
public data class TonoActivityItem(
    public val id: String,
    /** `yyyy-MM-dd` in Asia/Shanghai. */
    public val day: String,
    public val usage: Boolean,
    /** The change's label (领取, 充值, …); ignored for usage. */
    public val title: String = "",
    /** Signed for changes; the day's charge for usage. */
    public val microCredits: String,
    public val routes: List<TonoActivityRoute> = emptyList(),
)

@Immutable
public data class TonoActivityFacts(
    public val items: List<TonoActivityItem> = emptyList(),
    public val loading: Boolean = false,
    public val failed: Boolean = false,
    public val loaded: Boolean = false,
    public val canLoadMore: Boolean = false,
)

/** Which part of 明细 to show. */
public enum class TonoActivityFilter(public val zh: String, public val en: String) {
    ALL("全部", "All"),
    LLM("对话", "Chat"),
    TTS("语音合成", "Speech synthesis"),
    ASR("语音识别", "Speech recognition"),
    CALL("通话", "Calls");

    /** The usage routes that belong to this service. */
    public fun matches(route: String): Boolean {
        val r = route.lowercase()
        return when (this) {
            ALL -> true
            LLM -> r == "chat" || r.startsWith("llm")
            TTS -> r.startsWith("tts")
            ASR -> r.startsWith("asr") || r.startsWith("stt")
            CALL -> r.startsWith("call") || r.startsWith("phone") || r.startsWith("telephony")
        }
    }

    /** The 模型服务 tab 配置模型 opens. */
    public val modelKind: ModelServiceKind
        get() = when (this) {
            TTS -> ModelServiceKind.TTS
            ASR -> ModelServiceKind.ASR
            ALL, LLM, CALL -> ModelServiceKind.CHAT
        }
}

public object TonoActivityTags {
    public const val FILTER_PREFIX: String = "pdsh.activity.filter."
    public const val CONFIGURE_MODEL: String = "pdsh.activity.configureModel"
    public const val LOAD_MORE: String = "pdsh.activity.loadMore"
    public const val RETRY: String = "pdsh.activity.retry"
}

/** 明细 with its filter chips beside the label. */
@Composable
public fun TonoActivityHeader(
    filter: TonoActivityFilter,
    onFilter: (TonoActivityFilter) -> Unit,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = TonoAccountMetrics.nativePaddingV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.nativeSpacing),
    ) {
        BasicText(
            text = native("明细", "Activity"),
            style = type.body.copy(fontSize = TonoAccountMetrics.smallTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.filterChipGap),
        ) {
            TonoActivityFilter.entries.forEach { item ->
                val on = item == filter
                val pill = RoundedCornerShape(percent = 50)
                Box(
                    modifier = Modifier
                        .heightIn(min = TonoAccountMetrics.filterChipHeight)
                        .clip(pill)
                        .background(if (on) tokens.colors.primaryButton else tokens.colors.textPrimary.copy(alpha = 0.06f), pill)
                        .clickable(role = Role.Tab) { onFilter(item) }
                        .padding(horizontal = TonoAccountMetrics.filterChipPaddingH)
                        .testTag(TonoActivityTags.FILTER_PREFIX + item.name.lowercase()),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = native(item.zh, item.en),
                        style = type.body.copy(
                            fontSize = TonoAccountMetrics.smallTextSize,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (on) tokens.colors.primaryButtonInk else tokens.colors.textSecondary,
                        ),
                    )
                }
            }
        }
    }
}

/** The day groups, 配置模型 on the first date line, and 加载更多 while older records may exist. */
@Composable
public fun TonoActivityList(
    facts: TonoActivityFacts,
    filter: TonoActivityFilter,
    onConfigureModel: (ModelServiceKind) -> Unit,
    onLoad: (more: Boolean) -> Unit,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val days = groups(facts.items, filter)
    val configure: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .clickable(role = Role.Button) { onConfigureModel(filter.modelKind) }
                .testTag(TonoActivityTags.CONFIGURE_MODEL),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = native("配置模型", "Configure model"),
                style = type.body.copy(fontSize = TonoAccountMetrics.smallTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
            )
            PdshIconView(PdshIcon.CHEVRON_RIGHT, TonoAccountMetrics.filterChipGap * 2, tokens.colors.textPrimary, null)
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = tokens.geometry.pageOuterMarginH),
        verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.dayGap),
    ) {
        if (days.isEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = TonoAccountMetrics.dayLabelInset), verticalAlignment = Alignment.CenterVertically) {
                val text = when {
                    !facts.loaded || facts.loading -> native("正在加载…", "Loading…")
                    facts.failed -> native("暂时读不到明细", "Couldn't load activity")
                    else -> native("暂无记录", "No records yet")
                }
                BasicText(text, Modifier.weight(1f), style = type.body.copy(fontSize = TonoAccountMetrics.rowTitleTextSize, color = tokens.colors.textSecondary))
                if (facts.failed) {
                    BasicText(
                        native("重试", "Retry"),
                        Modifier.clickable(role = Role.Button) { onLoad(false) }.testTag(TonoActivityTags.RETRY),
                        style = type.body.copy(fontSize = TonoAccountMetrics.rowTitleTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
                    )
                } else if (facts.loaded) configure()
            }
            return@Column
        }
        days.forEachIndexed { index, (day, items) ->
            Column(verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.filterChipGap)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = TonoAccountMetrics.dayLabelInset), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        dayLabel(day, native),
                        Modifier.weight(1f),
                        style = type.body.copy(fontSize = TonoAccountMetrics.smallTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                    )
                    if (index == 0) configure()
                }
                SettingsGroupCard {
                    items.forEachIndexed { i, item ->
                        if (i > 0) SettingsHairline(Modifier.padding(horizontal = TonoAccountMetrics.nativePaddingH))
                        ActivityRow(item, filter, native)
                    }
                }
            }
        }
        if (facts.canLoadMore) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                BasicText(
                    if (facts.loading) native("正在加载…", "Loading…") else native("加载更多", "Load more"),
                    Modifier
                        .clickable(enabled = !facts.loading, role = Role.Button) { onLoad(true) }
                        .padding(vertical = TonoAccountMetrics.nativePaddingV)
                        .testTag(TonoActivityTags.LOAD_MORE),
                    style = type.body.copy(fontSize = TonoAccountMetrics.smallTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                )
            }
        }
    }
}

@Composable
private fun ActivityRow(item: TonoActivityItem, filter: TonoActivityFilter, native: (String, String) -> String) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val title = when {
        !item.usage -> item.title
        filter == TonoActivityFilter.ALL -> native("用量", "Usage")
        else -> native(filter.zh, filter.en)
    }
    val detail = if (item.usage && filter == TonoActivityFilter.ALL) {
        item.routes.map { routeLabel(it.route, native) }.distinct().joinToString(" · ")
    } else ""
    val amount = if (item.usage) "-" + display(item.microCredits) else signed(item.microCredits)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = TonoAccountMetrics.nativeMinHeight)
            .padding(horizontal = TonoAccountMetrics.nativePaddingH, vertical = TonoAccountMetrics.nativePaddingV),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(title, style = type.body.copy(fontSize = TonoAccountMetrics.rowTitleTextSize, color = tokens.colors.textPrimary), maxLines = 1)
            if (detail.isNotEmpty()) {
                BasicText(detail, style = type.body.copy(fontSize = TonoAccountMetrics.smallTextSize, color = tokens.colors.textSecondary), maxLines = 1)
            }
        }
        BasicText(
            amount,
            style = type.body.copy(
                fontSize = TonoAccountMetrics.rowTitleTextSize,
                fontWeight = FontWeight.Medium,
                color = if (amount.startsWith("+")) tokens.colors.success else tokens.colors.textPrimary,
            ),
        )
    }
}

/** Day groups for [filter]: a service view keeps only that service's daily spending. */
internal fun groups(items: List<TonoActivityItem>, filter: TonoActivityFilter): List<Pair<String, List<TonoActivityItem>>> {
    val shown = if (filter == TonoActivityFilter.ALL) items else items.mapNotNull { item ->
        if (!item.usage) return@mapNotNull null
        val routes = item.routes.filter { filter.matches(it.route) }
        val total = routes.fold(BigInteger.ZERO) { sum, r -> sum + (r.chargedMicroCredits.toBigIntegerOrNull() ?: BigInteger.ZERO) }
        if (total.signum() <= 0) null else item.copy(routes = routes, microCredits = total.toString())
    }
    return shown.groupBy { it.day }.toList().sortedByDescending { it.first }
}

private fun routeLabel(route: String, native: (String, String) -> String): String {
    TonoActivityFilter.entries.drop(1).firstOrNull { it.matches(route) }?.let { return native(it.zh, it.en) }
    val r = route.lowercase()
    return if (r.startsWith("search") || r.startsWith("web_search")) native("搜索", "Search") else route
}

private fun dayLabel(day: String, native: (String, String) -> String): String {
    val today = runCatching { LocalDate.now(ZoneId.of("Asia/Shanghai")) }.getOrNull()
    val date = runCatching { LocalDate.parse(day) }.getOrNull() ?: return day
    return when {
        date == today -> native("今天", "Today")
        date == today?.minusDays(1) -> native("昨天", "Yesterday")
        date.year == today?.year -> native("${date.monthValue}月${date.dayOfMonth}日", "${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${date.dayOfMonth}")
        else -> native("${date.year}年${date.monthValue}月${date.dayOfMonth}日", date.toString())
    }
}

/** Micro-credits → credits, truncated to two decimals (spec/v1/tono-account.md §10). */
internal fun display(micro: String): String {
    val digits = micro.trimStart('-').trimStart('0').padStart(7, '0')
    val integer = digits.dropLast(6)
    val fraction = digits.takeLast(6).take(2).trimEnd('0')
    return if (fraction.isEmpty()) integer else "$integer.$fraction"
}

private fun signed(micro: String): String = (if (micro.startsWith("-")) "-" else "+") + display(micro)
