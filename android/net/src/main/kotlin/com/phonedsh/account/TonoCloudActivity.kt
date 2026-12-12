// phone-dsh — :net / com.phonedsh.account: usage summary and wallet ledger.
// SPDX-License-Identifier: MIT
//
// The Kotlin end of spec/v1/tono-account.md `GET /v1/usage/summary` and
// `GET /v1/wallet/ledger`, ported from
// `Sources/PhoneDSH/TonoAccount/TonoUsageSummary.swift` and
// `TonoWalletLedger.swift`. Read only with a signed-in user's access token. The
// shared cases (`usage_summary_windows`, `usage_summary_responses`,
// `ledger_responses`) judge this file.

package com.phonedsh.account

import com.phonedsh.gateway.GatewayJson
import com.phonedsh.gateway.JsonValue
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

data class TonoUsageRoute(
    val route: String,
    val count: Int,
    val chargedMicroCredits: String,
    val quantity: Map<String, Int>,
)

data class TonoUsageDay(val date: String, val chargedMicroCredits: String, val routes: List<TonoUsageRoute>)

data class TonoUsageSummary(
    val since: String,
    val until: String,
    val timeZone: String,
    val priceVersions: List<String>,
    val days: List<TonoUsageDay>,
) {
    val totalMicroCredits: String
        get() = days.fold(java.math.BigInteger.ZERO) { sum, day -> sum + day.chargedMicroCredits.toBigInteger() }.toString()

    /** A window without today can be kept; today's numbers still move. */
    fun cacheable(today: String): Boolean = days.none { it.date == today }
}

sealed interface TonoUsageWindowOutcome {
    data class Window(val since: String, val until: String, val timeZone: String, val days: Int) : TonoUsageWindowOutcome
    data object InvalidDate : TonoUsageWindowOutcome
    data object InvalidTimeZone : TonoUsageWindowOutcome
    data object InvalidRange : TonoUsageWindowOutcome
    data object RangeTooLarge : TonoUsageWindowOutcome
}

sealed interface TonoUsageOutcome {
    data class Summary(val summary: TonoUsageSummary) : TonoUsageOutcome
    data object RangeTooLarge : TonoUsageOutcome
    data object InvalidRequest : TonoUsageOutcome
    data object ProtocolError : TonoUsageOutcome
    data object Unauthorized : TonoUsageOutcome
    data object Rejected : TonoUsageOutcome
    data object Transient : TonoUsageOutcome
}

object TonoUsageProtocol {
    const val PATH: String = "/v1/usage/summary"
    const val MAX_DAYS: Int = 92
    const val DEFAULT_DAYS: Int = 30
    const val DEFAULT_TIME_ZONE: String = "Asia/Shanghai"

    fun window(
        since: String? = null,
        until: String? = null,
        timeZone: String = DEFAULT_TIME_ZONE,
        today: String,
    ): TonoUsageWindowOutcome {
        if (!isValidTimeZone(timeZone)) return TonoUsageWindowOutcome.InvalidTimeZone
        day(today) ?: return TonoUsageWindowOutcome.InvalidDate
        val untilText = until ?: today
        val untilDay = day(untilText) ?: return TonoUsageWindowOutcome.InvalidDate
        val sinceDay = if (since != null) day(since) ?: return TonoUsageWindowOutcome.InvalidDate
        else untilDay.minusDays((DEFAULT_DAYS - 1).toLong())
        if (sinceDay > untilDay) return TonoUsageWindowOutcome.InvalidRange
        val days = (untilDay.toEpochDay() - sinceDay.toEpochDay() + 1).toInt()
        if (days > MAX_DAYS) return TonoUsageWindowOutcome.RangeTooLarge
        return TonoUsageWindowOutcome.Window(sinceDay.toString(), untilText, timeZone, days)
    }

    fun today(timeZone: String = DEFAULT_TIME_ZONE): String? =
        runCatching { ZonedDateTime.now(ZoneId.of(timeZone)).toLocalDate().toString() }.getOrNull()

    fun sinceDate(lastDays: Int, until: String): String? {
        if (lastDays < 1) return null
        return day(until)?.minusDays((lastDays - 1).toLong())?.toString()
    }

    fun request(origin: String, window: TonoUsageWindowOutcome.Window, accessToken: String): TonoAccountRequest =
        getRequest(origin, PATH, listOf("since" to window.since, "until" to window.until, "tz" to window.timeZone), accessToken)

    fun classify(answer: TonoAccountAnswer?): TonoUsageOutcome {
        answer ?: return TonoUsageOutcome.Transient
        return when (answer.status) {
            200 -> summary(GatewayJson.parseOrNull(answer.body) as? JsonValue.Obj)
                ?.let { TonoUsageOutcome.Summary(it) } ?: TonoUsageOutcome.ProtocolError
            400 -> if (errorCode(answer) == "range_too_large") TonoUsageOutcome.RangeTooLarge else TonoUsageOutcome.InvalidRequest
            401 -> TonoUsageOutcome.Unauthorized
            403 -> TonoUsageOutcome.Rejected
            else -> TonoUsageOutcome.Transient
        }
    }

    internal fun summary(root: JsonValue.Obj?): TonoUsageSummary? {
        root ?: return null
        val since = root.string("since")?.takeIf { day(it) != null } ?: return null
        val until = root.string("until")?.takeIf { day(it) != null } ?: return null
        val tz = root.string("tz")?.takeIf(::isValidTimeZone) ?: return null
        val versions = root.array("price_versions")?.map { (it as? JsonValue.Str)?.value ?: return null } ?: return null
        val days = root.array("days")?.map { usageDay(it) ?: return null } ?: return null
        return TonoUsageSummary(since, until, tz, versions, days)
    }

    private fun usageDay(raw: JsonValue): TonoUsageDay? {
        val obj = raw as? JsonValue.Obj ?: return null
        val date = obj.string("date")?.takeIf { day(it) != null } ?: return null
        val charged = obj.string("charged_micro_credits")?.takeIf(TonoCloudWalletProtocol::isMicroCredits) ?: return null
        val routes = obj.array("routes")?.map { item ->
            val r = item as? JsonValue.Obj ?: return null
            val route = r.string("route")?.takeIf { it.isNotEmpty() } ?: return null
            val count = count(r.get("count")) ?: return null
            val routeCharged = r.string("charged_micro_credits")?.takeIf(TonoCloudWalletProtocol::isMicroCredits) ?: return null
            val quantity = (r.get("quantity") as? JsonValue.Obj)?.members?.associate { m ->
                m.name to (count(m.value) ?: return null)
            } ?: return null
            TonoUsageRoute(route, count, routeCharged, quantity)
        } ?: return null
        return TonoUsageDay(date, charged, routes)
    }

    private fun count(raw: JsonValue?): Int? {
        val literal = (raw as? JsonValue.Num)?.literal ?: return null
        val value = literal.toDoubleOrNull() ?: return null
        if (value != Math.rint(value) || value < 0 || value > Int.MAX_VALUE) return null
        return value.toInt()
    }

    fun isValidTimeZone(name: String): Boolean =
        name.isNotEmpty() && name.toByteArray().size <= 64 && runCatching { ZoneId.of(name) }.isSuccess

    /** A `yyyy-MM-dd` civil date that round-trips, or `null`. */
    internal fun day(text: String): LocalDate? {
        if (!Regex("""\d{4}-\d{2}-\d{2}""").matches(text)) return null
        return runCatching { LocalDate.parse(text) }.getOrNull()?.takeIf { it.toString() == text }
    }
}

/** What a ledger change was. [UNKNOWN] keeps the app working when the cloud adds a kind. */
enum class TonoLedgerKind(val wire: String?, val label: String) {
    CLAIM("claim", "领取"),
    GRANT("grant", "赠送"),
    PURCHASE("purchase", "充值"),
    REFUND("refund", "退款扣回"),
    REFUND_REVERSED("refund_reversed", "退款撤销"),
    ADJUST("adjust", "调整"),
    UNKNOWN(null, "其他变动");

    companion object {
        fun of(raw: String): TonoLedgerKind = entries.firstOrNull { it.wire == raw } ?: UNKNOWN
    }
}

data class TonoLedgerEntry(
    val id: String,
    val occurredAt: String,
    val kind: TonoLedgerKind,
    val deltaMicroCredits: String,
    val lotKind: String?,
    val orderId: String?,
) {
    /** The `yyyy-MM-dd` day of the change in [zone], or `null` when unreadable. */
    fun day(zone: String = TonoUsageProtocol.DEFAULT_TIME_ZONE): String? = runCatching {
        java.time.OffsetDateTime.parse(occurredAt).atZoneSameInstant(ZoneId.of(zone)).toLocalDate().toString()
    }.getOrNull()
}

data class TonoLedgerPage(val entries: List<TonoLedgerEntry>, val nextCursor: String?)

sealed interface TonoLedgerOutcome {
    data class Page(val page: TonoLedgerPage) : TonoLedgerOutcome
    data object InvalidCursor : TonoLedgerOutcome
    data object ProtocolError : TonoLedgerOutcome
    data object Unauthorized : TonoLedgerOutcome
    data object Rejected : TonoLedgerOutcome
    data object Transient : TonoLedgerOutcome
}

object TonoLedgerProtocol {
    const val PATH: String = "/v1/wallet/ledger"
    const val DEFAULT_LIMIT: Int = 50
    const val MAXIMUM_LIMIT: Int = 100

    fun request(origin: String, accessToken: String, cursor: String? = null, limit: Int = DEFAULT_LIMIT): TonoAccountRequest {
        val query = mutableListOf("limit" to limit.coerceIn(1, MAXIMUM_LIMIT).toString())
        if (!cursor.isNullOrEmpty()) query += "cursor" to cursor
        return getRequest(origin, PATH, query, accessToken)
    }

    fun classify(answer: TonoAccountAnswer?): TonoLedgerOutcome {
        answer ?: return TonoLedgerOutcome.Transient
        return when (answer.status) {
            200 -> page(GatewayJson.parseOrNull(answer.body) as? JsonValue.Obj)
                ?.let { TonoLedgerOutcome.Page(it) } ?: TonoLedgerOutcome.ProtocolError
            400 -> if (errorCode(answer) == "invalid_cursor") TonoLedgerOutcome.InvalidCursor else TonoLedgerOutcome.ProtocolError
            401 -> TonoLedgerOutcome.Unauthorized
            403 -> TonoLedgerOutcome.Rejected
            404 -> TonoLedgerOutcome.ProtocolError
            else -> TonoLedgerOutcome.Transient
        }
    }

    internal fun page(root: JsonValue.Obj?): TonoLedgerPage? {
        root ?: return null
        val data = root.array("data") ?: return null
        val cursor = when (val raw = root.get("next_cursor")) {
            null, is JsonValue.Null -> null
            is JsonValue.Str -> raw.value
            else -> return null
        }
        return TonoLedgerPage(data.map { entry(it) ?: return null }, cursor)
    }

    private fun entry(raw: JsonValue): TonoLedgerEntry? {
        val obj = raw as? JsonValue.Obj ?: return null
        val id = obj.string("id")?.takeIf(::isId) ?: return null
        val occurredAt = obj.string("occurred_at")?.takeIf { it.length in 20..40 && 'T' in it } ?: return null
        val kind = obj.string("kind") ?: return null
        val delta = obj.string("delta_micro_credits")?.takeIf(::isSignedNonZero) ?: return null
        val lot = when (val rawLot = obj.get("lot_kind")) {
            null, is JsonValue.Null -> null
            is JsonValue.Str -> rawLot.value.takeIf { it == "gift" || it == "paid" } ?: return null
            else -> return null
        }
        val order = when (val rawOrder = obj.get("order_id")) {
            null, is JsonValue.Null -> null
            is JsonValue.Str -> rawOrder.value.takeIf(::isId) ?: return null
            else -> return null
        }
        return TonoLedgerEntry(id, occurredAt, TonoLedgerKind.of(kind), delta, lot, order)
    }

    private fun isSignedNonZero(value: String): Boolean {
        val digits = value.removePrefix("-")
        return TonoCloudWalletProtocol.isMicroCredits(digits) && digits.any { it != '0' }
    }

    private fun isId(value: String): Boolean =
        value.isNotEmpty() && value.length <= 128 &&
            value.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '.' || it == '_' || it == ':' || it == '-' }
}

private fun getRequest(origin: String, path: String, query: List<Pair<String, String>>, accessToken: String): TonoAccountRequest {
    val q = query.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
    return TonoAccountRequest(
        method = "GET",
        url = origin.trimEnd('/') + path + "?" + q,
        headers = linkedMapOf("Accept" to "application/json", "Authorization" to "Bearer $accessToken"),
        body = ByteArray(0),
    )
}

private fun errorCode(answer: TonoAccountAnswer): String? =
    ((GatewayJson.parseOrNull(answer.body) as? JsonValue.Obj)?.obj("error"))?.string("code")
