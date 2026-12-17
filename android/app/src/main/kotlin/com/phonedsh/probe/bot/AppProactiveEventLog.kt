// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.proactive.ProactiveCandidate
import com.phonedsh.bot.proactive.ProactiveConsideration
import com.phonedsh.bot.proactive.ProactiveConsiderationSink
import com.phonedsh.bot.proactive.ProactiveDecision
import com.phonedsh.bot.proactive.ProactiveKind
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.bot.store.BotEvent
import com.phonedsh.bot.store.BotEventCodec
import com.phonedsh.bot.store.BotEventOrigin
import com.phonedsh.bot.store.BotPrincipal
import java.util.UUID

/**
 * Durable `proactive.considered` (P25) writer and fuse-recovery reader for the
 * production [com.phonedsh.bot.proactive.ProactiveEngine]. `data` follows
 * README §3.0 "持久事件与重启恢复"; unknown members are ignored by old readers.
 */
internal class AppProactiveEventLog(
    private val store: BotDomainStore,
    private val storeLock: Any,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProactiveConsiderationSink {
    override fun record(candidate: ProactiveCandidate, decision: ProactiveDecision, fuseRecorded: Boolean) {
        val data = linkedMapOf<String, JsonValue>(
            "decision" to JsonString(decision.decision.wire),
            "reason" to JsonString(decision.reason.wire),
            "kind" to JsonString(decision.kind.wire),
            "botId" to JsonString(decision.botId),
            "mode" to JsonString(decision.mode.wire),
            "channel" to JsonString(decision.channel),
            "fuseRecorded" to JsonBool(fuseRecorded),
            "dedupeKey" to JsonString(decision.dedupeKey),
        )
        candidate.trigger?.let { data["trigger"] = JsonString(it) }
        candidate.rowId?.let { data["rowId"] = JsonString(it) }
        val eventId = "proactive-${UUID.randomUUID().toString().lowercase()}"
        synchronized(storeLock) {
            store.append(BotEvent(
                schemaVersion = BotEventCodec.CURRENT_SCHEMA_VERSION,
                type = "proactive.considered",
                eventId = eventId,
                commitSeq = null,
                time = decision.at.takeIf { it > 0 } ?: clock(),
                origin = BotEventOrigin.Local("runtime"),
                traceId = "trace:$eventId",
                principal = BotPrincipal(decision.botId, null, "proactive", emptyList()),
                causationId = null,
                correlationId = null,
                data = JsonObject(data),
            ))
        }
    }

    /** Fuse inputs from the newest [tail] events: only `did`/`would` count (README §3.0). */
    fun restorable(tail: Int = RESTORE_TAIL): List<ProactiveConsideration> = synchronized(storeLock) {
        val head = store.headCommitSeq().toInt()
        val result = ArrayList<ProactiveConsideration>()
        var cursor = maxOf(0, head - tail)
        while (true) {
            val page = store.events(cursor, 500)
            if (page.isEmpty()) break
            for (event in page) {
                if (event.type != "proactive.considered") continue
                val data = (event.data as? JsonObject) ?: continue
                val decision = (data["decision"] as? JsonString)?.value
                if (decision != "did" && decision != "would") continue
                val kind = ProactiveKind.parse((data["kind"] as? JsonString)?.value) ?: continue
                val botId = (data["botId"] as? JsonString)?.value ?: continue
                val recorded = (data["fuseRecorded"] as? JsonBool)?.value
                    ?: (decision == "did" || (data["mode"] as? JsonString)?.value == "would")
                result += ProactiveConsideration(event.time, kind, botId, recorded)
            }
            cursor = checkNotNull(page.last().commitSeq).toInt()
        }
        result
    }

    private companion object {
        const val RESTORE_TAIL = 2000
    }
}
