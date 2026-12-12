// phone-dsh — :net tests: usage summary and wallet ledger on Android.
// SPDX-License-Identifier: MIT
//
// The shared `usage_summary_windows`, `usage_summary_responses` and
// `ledger_responses` cases judge the Kotlin readers, as they judge
// `TonoUsageSummary.swift` and `TonoWalletLedger.swift`.

package com.phonedsh.account

import com.phonedsh.gateway.GatewayJson
import com.phonedsh.gateway.GatewayVectorRunner
import com.phonedsh.gateway.JsonValue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TonoCloudActivityCasesTest {
    private val fixture: JsonValue.Obj by lazy {
        val path = GatewayVectorRunner.findRepositoryRoot().resolve("spec/v1/golden/tono-account/cases.json")
        GatewayJson.parse(Files.readString(path, StandardCharsets.UTF_8)) as JsonValue.Obj
    }

    private fun cases(name: String) = requireNotNull(fixture.array(name)).map { it as JsonValue.Obj }

    private fun answer(item: JsonValue.Obj): TonoAccountAnswer {
        val body = item.string("body_text")?.toByteArray(StandardCharsets.UTF_8)
            ?: item.get("body")?.let { GatewayJson.canonicalBytes(it) } ?: ByteArray(0)
        return TonoAccountAnswer(item.int("status")!!, emptyMap(), body)
    }


    @Test
    fun constantsMatch() {
        val c = fixture.obj("constants")!!
        assertEquals(TonoLedgerProtocol.PATH, c.string("ledger_path"))
        assertEquals(TonoLedgerProtocol.DEFAULT_LIMIT, c.int("ledger_default_limit"))
        assertEquals(TonoUsageProtocol.PATH, c.string("usage_summary_path"))
        assertEquals(TonoUsageProtocol.DEFAULT_DAYS, c.int("usage_summary_default_days"))
        assertEquals(TonoUsageProtocol.MAX_DAYS, c.int("usage_summary_max_days"))
        assertEquals(TonoUsageProtocol.DEFAULT_TIME_ZONE, c.string("usage_summary_default_tz"))
    }

    @Test
    fun usageWindows() {
        val all = cases("usage_summary_windows")
        assertTrue(all.isNotEmpty())
        for (item in all) {
            val name = item.string("name")!!
            val expect = item.obj("expect")!!
            val outcome = TonoUsageProtocol.window(
                since = (item.get("since") as? JsonValue.Str)?.value,
                until = (item.get("until") as? JsonValue.Str)?.value,
                timeZone = item.string("tz") ?: TonoUsageProtocol.DEFAULT_TIME_ZONE,
                today = item.string("today")!!,
            )
            val wire = when (outcome) {
                is TonoUsageWindowOutcome.Window -> {
                    assertEquals(name, expect.string("since"), outcome.since)
                    assertEquals(name, expect.string("until"), outcome.until)
                    assertEquals(name, expect.int("days"), outcome.days)
                    "window"
                }
                TonoUsageWindowOutcome.InvalidDate -> "invalid_date"
                TonoUsageWindowOutcome.InvalidTimeZone -> "invalid_time_zone"
                TonoUsageWindowOutcome.InvalidRange -> "invalid_range"
                TonoUsageWindowOutcome.RangeTooLarge -> "range_too_large"
            }
            assertEquals(name, expect.string("outcome"), wire)
        }
    }

    @Test
    fun usageResponses() {
        val all = cases("usage_summary_responses")
        assertTrue(all.isNotEmpty())
        for (item in all) {
            val name = item.string("name")!!
            val expect = item.obj("expect")!!
            val wire = when (val outcome = TonoUsageProtocol.classify(answer(item))) {
                is TonoUsageOutcome.Summary -> {
                    val s = outcome.summary
                    expect.string("since")?.let { assertEquals(name, it, s.since) }
                    expect.string("until")?.let { assertEquals(name, it, s.until) }
                    assertEquals(name, expect.int("days"), s.days.size)
                    assertEquals(name, expect.string("total"), s.totalMicroCredits)
                    item.string("today")?.let { today -> assertEquals(name, expect.bool("cacheable"), s.cacheable(today)) }
                    "summary"
                }
                TonoUsageOutcome.RangeTooLarge -> "range_too_large"
                TonoUsageOutcome.InvalidRequest -> "invalid_request"
                TonoUsageOutcome.ProtocolError -> "protocol_error"
                TonoUsageOutcome.Unauthorized -> "unauthorized"
                TonoUsageOutcome.Rejected -> "rejected"
                TonoUsageOutcome.Transient -> "transient"
            }
            assertEquals(name, expect.string("outcome"), wire)
        }
    }

    @Test
    fun ledgerResponses() {
        val all = cases("ledger_responses")
        assertTrue(all.isNotEmpty())
        for (item in all) {
            val name = item.string("name")!!
            val expect = item.obj("expect")!!
            val wire = when (val outcome = TonoLedgerProtocol.classify(answer(item))) {
                is TonoLedgerOutcome.Page -> {
                    val page = outcome.page
                    assertEquals(name, expect.int("count"), page.entries.size)
                    assertEquals(name, (expect.get("next_cursor") as? JsonValue.Str)?.value, page.nextCursor)
                    expect.array("kinds")?.let { kinds ->
                        assertEquals(name, kinds.map { (it as JsonValue.Str).value }, page.entries.map { it.kind.wire ?: "unknown" })
                    }
                    expect.array("labels")?.let { labels ->
                        assertEquals(name, labels.map { (it as JsonValue.Str).value }, page.entries.map { it.kind.label })
                    }
                    "page"
                }
                TonoLedgerOutcome.InvalidCursor -> "invalid_cursor"
                TonoLedgerOutcome.ProtocolError -> "protocol_error"
                TonoLedgerOutcome.Unauthorized -> "unauthorized"
                TonoLedgerOutcome.Rejected -> "rejected"
                TonoLedgerOutcome.Transient -> "transient"
            }
            assertEquals(name, expect.string("outcome"), wire)
        }
    }
}
