// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 账户与用量 › 已用用量环形图卡（iOS `TonoActivityTimeline.swift`）。
//
// Aggregates daily usage from [TonoActivityFacts] into a donut chart (total in
// the center) and a compact right-hand legend (对话 / 语音 / 搜索 / 通话 / 其他)
// with a recessed 今天 / 7天 / 30天 switcher. Non-usage wallet changes (充值 /
// 领取 / 赠送) are shown on demand in [TonoTopupHistorySheet].
package com.phonedsh.ui.page

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.TonoAccountMetrics
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** One route's spending on one day (`llm.anthropic`, `tts`, …). */
@Immutable
public data class TonoActivityRoute(public val route: String, public val chargedMicroCredits: String)

/** One record from the cloud wallet/usage endpoints (`TonoAccountHost`). */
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

/** Selectable time spans inside the 已用用量 card's recessed segmented tab. */
public enum class TonoUsageSpan(
    public val days: Int,
    public val zh: String,
    public val en: String,
    public val tagSuffix: String,
) {
    TODAY(1, "今天", "Today", "today"),
    SEVEN_DAYS(7, "7天", "7d", "7d"),
    THIRTY_DAYS(30, "30天", "30d", "30d"),
}

/** Service categories aggregated in the 已用用量 donut chart (parity with iOS). */
public enum class TonoUsageCategory(
    public val zh: String,
    public val en: String,
    private val lightArgb: Long,
    private val darkArgb: Long,
) {
    CHAT("对话", "Chat", 0xFF2563EB, 0xFF3B82F6),
    VOICE("语音", "Voice", 0xFF10B981, 0xFF34D399),
    SEARCH("搜索", "Search", 0xFFF59E0B, 0xFFFBBF24),
    CALL("通话", "Calls", 0xFF8B5CF6, 0xFFA78BFA),
    OTHER("其他", "Other", 0xFF6B7280, 0xFF9CA3AF);

    public fun color(dark: Boolean): Color = Color(if (dark) darkArgb else lightArgb)

    public companion object {
        public fun classify(route: String): TonoUsageCategory {
            val r = route.trim().lowercase()
            return when {
                r == "chat" || r.startsWith("llm") -> CHAT
                r.startsWith("tts") || r.startsWith("asr") || r.startsWith("stt") || r.startsWith("voice") -> VOICE
                r.startsWith("search") || r.startsWith("web_search") -> SEARCH
                r.startsWith("call") || r.startsWith("phone") || r.startsWith("telephony") -> CALL
                else -> OTHER
            }
        }
    }
}

/** One non-zero slice in the 已用用量 donut chart. */
@Immutable
public data class TonoUsageSlice(
    public val category: TonoUsageCategory,
    public val microCredits: BigInteger,
    public val fraction: Float,
    public val percent: Int,
) {
    public val microCreditsString: String get() = microCredits.toString()
}

/** Aggregated usage breakdown for one span. */
@Immutable
public data class TonoUsageBreakdown(
    public val totalMicroCredits: BigInteger,
    public val slices: List<TonoUsageSlice>,
) {
    public val isEmpty: Boolean get() = totalMicroCredits.signum() <= 0 || slices.isEmpty()
    public val totalMicroCreditsString: String get() = totalMicroCredits.toString()

    public companion object {
        private val shanghaiZone: ZoneId = ZoneId.of("Asia/Shanghai")
        private val coreCategories: List<TonoUsageCategory> = listOf(
            TonoUsageCategory.CHAT,
            TonoUsageCategory.VOICE,
            TonoUsageCategory.SEARCH,
            TonoUsageCategory.CALL,
        )

        public fun today(): LocalDate = LocalDate.now(shanghaiZone)

        public fun compute(
            items: List<TonoActivityItem>,
            span: TonoUsageSpan,
            today: LocalDate = today(),
        ): TonoUsageBreakdown {
            val since = today.minusDays((span.days - 1).toLong())
            val totals = linkedMapOf<TonoUsageCategory, BigInteger>()

            for (item in items) {
                if (!item.usage) continue
                val date = runCatching { LocalDate.parse(item.day) }.getOrNull() ?: continue
                if (date.isBefore(since) || date.isAfter(today)) continue

                var routeSum = BigInteger.ZERO
                for (route in item.routes) {
                    val charged = route.chargedMicroCredits.toBigIntegerOrNull() ?: continue
                    if (charged.signum() <= 0) continue
                    val category = TonoUsageCategory.classify(route.route)
                    totals[category] = (totals[category] ?: BigInteger.ZERO) + charged
                    routeSum += charged
                }
                if (routeSum.signum() == 0) {
                    val dayTotal = item.microCredits.toBigIntegerOrNull()
                    if (dayTotal != null && dayTotal.signum() > 0) {
                        totals[TonoUsageCategory.OTHER] = (totals[TonoUsageCategory.OTHER] ?: BigInteger.ZERO) + dayTotal
                    }
                }
            }

            val grandTotal = totals.values.fold(BigInteger.ZERO, BigInteger::add)
            val categories = buildList {
                addAll(coreCategories)
                if ((totals[TonoUsageCategory.OTHER] ?: BigInteger.ZERO).signum() > 0) add(TonoUsageCategory.OTHER)
            }

            val totalDouble = grandTotal.toDouble()
            val slices = categories.map { cat ->
                val amount = totals[cat] ?: BigInteger.ZERO
                if (grandTotal.signum() <= 0 || amount.signum() <= 0) {
                    TonoUsageSlice(category = cat, microCredits = BigInteger.ZERO, fraction = 0f, percent = 0)
                } else {
                    val frac = (amount.toDouble() / totalDouble).toFloat()
                    val pct = (frac * 100f).roundToInt().coerceIn(1, 100)
                    TonoUsageSlice(category = cat, microCredits = amount, fraction = frac, percent = pct)
                }
            }
            return TonoUsageBreakdown(totalMicroCredits = grandTotal, slices = slices)
        }
    }
}

public object TonoUsageTags {
    public const val CARD: String = "pdsh.usage.card"
    public const val SPAN_PREFIX: String = "pdsh.usage.span."
    public const val DONUT: String = "pdsh.usage.donut"
    public const val TOTAL: String = "pdsh.usage.total"
    public const val CATEGORY_PREFIX: String = "pdsh.usage.category."
    public const val EMPTY: String = "pdsh.usage.empty"
    public const val ERROR: String = "pdsh.usage.error"
    public const val RETRY: String = "pdsh.usage.retry"
    public const val ORDERS_ROW: String = "pdsh.wallet.row.orders"
    public const val ORDERS_SHEET: String = "pdsh.wallet.orders.sheet"
}

/** 已用用量 card: recessed 今天/7天/30天 switcher + donut chart + compact legend. */
@Composable
public fun TonoUsedUsageCard(
    facts: TonoActivityFacts,
    onRetry: () -> Unit,
    native: (String, String) -> String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val dark = LocalUiDarkTheme.current
    var span by remember { mutableStateOf(TonoUsageSpan.THIRTY_DAYS) }
    var selectedCategory by remember { mutableStateOf<TonoUsageCategory?>(null) }

    val breakdown = remember(facts.items, span) { TonoUsageBreakdown.compute(facts.items, span) }
    val focusedSlice = selectedCategory?.let { cat ->
        breakdown.slices.firstOrNull { it.category == cat && it.microCredits.signum() > 0 }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        SettingsGroupCard(modifier = Modifier.testTag(TonoUsageTags.CARD)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(TonoAccountMetrics.usageCardPadding),
            ) {
                // Header: 已用用量 on left + recessed 今天/7天/30天 segmented tab on right.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = TonoAccountMetrics.usageHeaderBottomGap),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = native("已用用量", "Usage"),
                        style = type.body.copy(
                            fontSize = TonoAccountMetrics.usageCardTitleSize,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                    )
                    RecessedSpanTabs(
                        selected = span,
                        onSelect = { next ->
                            if (span != next) {
                                span = next
                                selectedCategory = null
                            }
                        },
                        native = native,
                    )
                }

                when {
                    !facts.loaded && facts.loading -> {
                        BasicText(
                            text = native("正在加载…", "Loading…"),
                            style = type.body.copy(
                                fontSize = TonoAccountMetrics.legendNameSize,
                                color = tokens.colors.textSecondary,
                            ),
                        )
                    }
                    facts.failed && facts.items.none { it.usage } -> {
                        Row(
                            modifier = Modifier.fillMaxWidth().testTag(TonoUsageTags.ERROR),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = native("暂时无法读取用量", "Couldn't load usage"),
                                modifier = Modifier.weight(1f),
                                style = type.body.copy(
                                    fontSize = TonoAccountMetrics.legendNameSize,
                                    color = tokens.colors.textSecondary,
                                ),
                            )
                            BasicText(
                                text = native("重试", "Retry"),
                                modifier = Modifier
                                    .clickable(role = Role.Button, onClick = onRetry)
                                    .testTag(TonoUsageTags.RETRY),
                                style = type.body.copy(
                                    fontSize = TonoAccountMetrics.legendNameSize,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.textPrimary,
                                ),
                            )
                        }
                    }
                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.donutLegendGap),
                        ) {
                            DonutRing(
                                breakdown = breakdown,
                                selectedCategory = selectedCategory,
                                focusedSlice = focusedSlice,
                                dark = dark,
                                onClearSelection = { selectedCategory = null },
                                native = native,
                            )

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.legendRowGap),
                            ) {
                                breakdown.slices.forEach { slice ->
                                    val hasUsage = slice.microCredits.signum() > 0
                                    val isFocused = hasUsage && selectedCategory == slice.category
                                    val isDimmed = selectedCategory != null && !isFocused
                                    LegendRow(
                                        slice = slice,
                                        hasUsage = hasUsage,
                                        isFocused = isFocused,
                                        isDimmed = isDimmed,
                                        dark = dark,
                                        onClick = {
                                            if (hasUsage) {
                                                selectedCategory = if (isFocused) null else slice.category
                                            }
                                        },
                                        native = native,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecessedSpanTabs(
    selected: TonoUsageSpan,
    onSelect: (TonoUsageSpan) -> Unit,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val dark = LocalUiDarkTheme.current
    val trackShape = RoundedCornerShape(TonoAccountMetrics.spanTrackRadius)
    val tabShape = RoundedCornerShape(TonoAccountMetrics.spanTabRadius)
    val trackBg = tokens.colors.textPrimary.copy(alpha = if (dark) 0.06f else 0.045f)
    val activeBg = if (dark) tokens.colors.textPrimary.copy(alpha = 0.14f) else tokens.colors.surface

    Row(
        modifier = Modifier
            .clip(trackShape)
            .background(trackBg, trackShape)
            .border(TonoAccountMetrics.hairlineWidth, tokens.colors.borderList, trackShape)
            .padding(TonoAccountMetrics.spanTrackInset),
        horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.spanTrackInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TonoUsageSpan.entries.forEach { item ->
            val on = item == selected
            Box(
                modifier = Modifier
                    .clip(tabShape)
                    .background(if (on) activeBg else Color.Transparent, tabShape)
                    .clickable(role = Role.Tab) { onSelect(item) }
                    .padding(
                        horizontal = TonoAccountMetrics.spanTabPaddingH,
                        vertical = TonoAccountMetrics.spanTabPaddingV,
                    )
                    .testTag(TonoUsageTags.SPAN_PREFIX + item.tagSuffix),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = native(item.zh, item.en),
                    style = type.body.copy(
                        fontSize = TonoAccountMetrics.spanTabTextSize,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (on) tokens.colors.textPrimary else tokens.colors.textSecondary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DonutRing(
    breakdown: TonoUsageBreakdown,
    selectedCategory: TonoUsageCategory?,
    focusedSlice: TonoUsageSlice?,
    dark: Boolean,
    onClearSelection: () -> Unit,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val trackColor = tokens.colors.textPrimary.copy(alpha = if (dark) 0.09f else 0.06f)

    Box(
        modifier = Modifier
            .size(TonoAccountMetrics.donutSize)
            .clickable(enabled = selectedCategory != null, onClick = onClearSelection)
            .testTag(TonoUsageTags.DONUT),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val baseStroke = TonoAccountMetrics.donutStroke.toPx()
            val activeStroke = TonoAccountMetrics.donutActiveStroke.toPx()
            val inset = activeStroke / 2f
            val arcSize = Size(size.width - activeStroke, size.height - activeStroke)
            val topLeft = Offset(inset, inset)

            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = baseStroke, cap = StrokeCap.Butt),
            )

            val nonZero = breakdown.slices.filter { it.microCredits.signum() > 0 }
            if (nonZero.isNotEmpty()) {
                val gapDegrees = if (nonZero.size > 1) 3f else 0f
                var startAngle = -90f
                nonZero.forEach { slice ->
                    val sweep = (slice.fraction * 360f - gapDegrees).coerceAtLeast(1f)
                    val isFocused = selectedCategory == slice.category
                    val isDimmed = selectedCategory != null && !isFocused
                    drawArc(
                        color = slice.category.color(dark).copy(alpha = if (isDimmed) 0.25f else 1f),
                        startAngle = startAngle,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(
                            width = if (isFocused) activeStroke else baseStroke,
                            cap = StrokeCap.Butt,
                        ),
                    )
                    startAngle += slice.fraction * 360f
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = TonoAccountMetrics.donutActiveStroke),
        ) {
            val numberText = if (focusedSlice != null) {
                display(focusedSlice.microCreditsString)
            } else {
                display(breakdown.totalMicroCreditsString)
            }
            val labelText = when {
                focusedSlice != null -> "${native(focusedSlice.category.zh, focusedSlice.category.en)} · ${focusedSlice.percent}%"
                breakdown.isEmpty -> native("暂无消耗", "No usage")
                else -> native("已用积分", "Used")
            }
            BasicText(
                text = numberText,
                modifier = Modifier.testTag(TonoUsageTags.TOTAL),
                style = type.body.copy(
                    fontSize = TonoAccountMetrics.donutCenterNumSize,
                    fontWeight = FontWeight.Bold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = labelText,
                style = type.caption.copy(
                    fontSize = TonoAccountMetrics.donutCenterLabelSize,
                    color = tokens.colors.textSecondary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LegendRow(
    slice: TonoUsageSlice,
    hasUsage: Boolean,
    isFocused: Boolean,
    isDimmed: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val swatchShape = RoundedCornerShape(TonoAccountMetrics.legendDotRadius)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isDimmed) 0.35f else 1f)
            .clickable(enabled = hasUsage, role = Role.Button, onClick = onClick)
            .testTag(TonoUsageTags.CATEGORY_PREFIX + slice.category.name.lowercase()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.legendDotGap),
    ) {
        Box(
            modifier = Modifier
                .size(TonoAccountMetrics.legendDotSize)
                .clip(swatchShape)
                .background(slice.category.color(dark).copy(alpha = if (hasUsage) 1f else 0.45f), swatchShape),
        )
        BasicText(
            text = native(slice.category.zh, slice.category.en),
            modifier = Modifier.weight(1f),
            style = type.body.copy(
                fontSize = TonoAccountMetrics.legendNameSize,
                fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Normal,
                color = if (hasUsage) tokens.colors.textPrimary else tokens.colors.textSecondary,
            ),
            maxLines = 1,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(TonoAccountMetrics.legendValueGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = display(slice.microCreditsString),
                style = type.body.copy(
                    fontSize = TonoAccountMetrics.legendValueSize,
                    fontWeight = FontWeight.Medium,
                    color = if (hasUsage) tokens.colors.textSecondary else tokens.colors.textTertiary,
                ),
                maxLines = 1,
            )
            BasicText(
                text = "${slice.percent}%",
                style = type.caption.copy(
                    fontSize = TonoAccountMetrics.legendPercentSize,
                    color = tokens.colors.textTertiary,
                ),
                maxLines = 1,
            )
        }
    }
}

/** Secondary sheet opened from 充值记录 › showing non-usage wallet balance records. */
@Composable
public fun TonoTopupHistorySheetContent(
    items: List<TonoActivityItem>,
    native: (String, String) -> String,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val records = remember(items) {
        items.filter { !it.usage }.sortedByDescending { it.day }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = TonoAccountMetrics.nativePaddingBottom)
            .testTag(TonoUsageTags.ORDERS_SHEET),
        verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.nativeSpacing),
    ) {
        BasicText(
            text = native("充值记录", "Top-up history"),
            modifier = Modifier.padding(horizontal = tokens.geometry.pageOuterMarginH),
            style = type.body.copy(
                fontSize = TonoAccountMetrics.accountHeaderTitleSize,
                fontWeight = FontWeight.SemiBold,
                color = tokens.colors.textPrimary,
            ),
        )
        if (records.isEmpty()) {
            BasicText(
                text = native("暂无充值记录", "No top-up records yet"),
                style = type.body.copy(
                    fontSize = TonoAccountMetrics.legendNameSize,
                    color = tokens.colors.textSecondary,
                ),
                modifier = Modifier.padding(
                    horizontal = tokens.geometry.pageOuterMarginH,
                    vertical = TonoAccountMetrics.nativePaddingV,
                ),
            )
        } else {
            SettingsGroupCard {
                records.forEachIndexed { index, item ->
                    if (index > 0) SettingsHairline(Modifier.padding(horizontal = TonoAccountMetrics.nativePaddingH))
                    val amount = signed(item.microCredits)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = TonoAccountMetrics.nativeMinHeight)
                            .padding(
                                horizontal = TonoAccountMetrics.nativePaddingH,
                                vertical = TonoAccountMetrics.nativePaddingV,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(
                                text = item.title.ifEmpty { native("充值", "Top up") },
                                style = type.body.copy(
                                    fontSize = TonoAccountMetrics.rowTitleTextSize,
                                    color = tokens.colors.textPrimary,
                                ),
                                maxLines = 1,
                            )
                            BasicText(
                                text = item.day,
                                style = type.caption.copy(
                                    fontSize = TonoAccountMetrics.smallTextSize,
                                    color = tokens.colors.textSecondary,
                                ),
                                maxLines = 1,
                            )
                        }
                        BasicText(
                            text = amount,
                            style = type.body.copy(
                                fontSize = TonoAccountMetrics.rowTitleTextSize,
                                fontWeight = FontWeight.SemiBold,
                                color = if (amount.startsWith("+")) tokens.colors.success else tokens.colors.textPrimary,
                            ),
                        )
                    }
                }
            }
        }
    }
}

/** Micro-credits → credits, truncated to two decimals (spec/v1/tono-account.md §10). */
internal fun display(micro: String): String {
    val digits = micro.trimStart('-', '+').trimStart('0').padStart(7, '0')
    val integer = digits.dropLast(6)
    val fraction = digits.takeLast(6).take(2).trimEnd('0')
    return if (fraction.isEmpty()) integer else "$integer.$fraction"
}

private fun signed(micro: String): String = (if (micro.startsWith("-")) "-" else "+") + display(micro)
