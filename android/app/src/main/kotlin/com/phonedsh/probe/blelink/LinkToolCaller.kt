// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.deviceapp.DeviceAppRules
import com.phonedsh.bot.deviceapp.DeviceAppTools
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

public enum class LinkCallOrigin {
    AGENT,
    USER,
}

public sealed interface LinkCallOutcome {
    public data class Completed(public val requestId: UUID, public val reply: JsonValue) : LinkCallOutcome

    public data class Running(public val requestId: UUID) : LinkCallOutcome

    public data class NotExecuted(
        public val requestId: UUID,
        public val stage: String,
        public val status: String,
    ) : LinkCallOutcome

    public data class OutcomeUnknown(
        public val requestId: UUID,
        public val message: String,
    ) : LinkCallOutcome
}

/** Admission rejection: another Link operation owns this device; thrown BEFORE any journal write. */
public class LinkBusy : Exception("Link device is busy")

/** Agent-origin call of a host-only `app.*` tool; thrown BEFORE journal and radio. */
public class LinkHostOnly(public val name: String) : Exception(
    "not_executed (host_only): $name is installed by the phone itself, never through ble_link_call. Nothing ran.",
)

/** GAP-16 red line: plaintext `pdsh.task.*` tool rejected BEFORE journal and radio. */
public class LinkUnsupportedTask(public val name: String) : Exception(
    "not_executed (unsupported): $name plaintext BLE task tool is disabled (GAP-16). Nothing ran.",
)

public data class LinkAdmission(
    public val deviceId: String,
    public val origin: LinkCallOrigin,
    public val token: Long,
)

public interface LinkToolStorePort {
    public suspend fun admitLink(deviceId: String, origin: LinkCallOrigin): LinkAdmission

    public suspend fun releaseLink(admission: LinkAdmission)

    public suspend fun authorizeLink(
        deviceId: String,
        name: String,
        arguments: JsonValue?,
        userApprovedDeviceApp: Boolean = false,
    )

    public suspend fun invokeAdmittedLink(
        admission: LinkAdmission,
        requestId: UUID,
        name: String,
        arguments: JsonValue,
        wireKey: String,
    ): JsonValue?

    public suspend fun queryAdmittedLink(
        admission: LinkAdmission,
        requestId: UUID,
    ): JsonValue?
}

/**
 * Single governed entry point for Link tool calls:
 * admission (busy first, before journal) -> GAP-16 & host-only preflight ->
 * authorization -> durable journal intent -> invoke (fresh) or query-only (duplicate key).
 */
public object LinkToolCaller {
    public suspend fun call(
        deviceId: String,
        name: String,
        arguments: JsonValue,
        idempotencyKey: String,
        origin: LinkCallOrigin,
        store: LinkToolStorePort,
        journal: LinkToolJournal,
    ): LinkCallOutcome = withAdmission(store, deviceId, origin) { admission ->
        // GAP-16: reject plaintext BLE task tools before journal and radio.
        if (AndroidLinkClient.isForbiddenPlaintextTaskTool(name)) {
            throw LinkUnsupportedTask(name)
        }
        // device-app-v1 §7: agent-origin write app.* calls rejected before journal and radio.
        if (origin == LinkCallOrigin.AGENT && name in DeviceAppTools.hostOnly) {
            throw LinkHostOnly(name)
        }
        // Authorization precedes durable intent; user-approved waiver covers ONLY the 8 `app.*`
        // names for USER origin (never Agent origin, never `home.http` or panel presets).
        store.authorizeLink(
            deviceId = deviceId,
            name = name,
            arguments = arguments,
            userApprovedDeviceApp = origin == LinkCallOrigin.USER && name in DeviceAppTools.all,
        )
        val prepared = journal.prepare(
            key = idempotencyKey,
            deviceId = deviceId,
            name = name,
            arguments = arguments,
        )
        val reply = try {
            if (prepared.fresh) {
                val wireKey = DeviceAppRules.sha256Hex(idempotencyKey.toByteArray(Charsets.UTF_8))
                store.invokeAdmittedLink(
                    admission = admission,
                    requestId = prepared.intent.requestId,
                    name = name,
                    arguments = arguments,
                    wireKey = wireKey,
                )
            } else {
                // Duplicate key: query recorded request ONLY; never re-upload/replay.
                store.queryAdmittedLink(admission, prepared.intent.requestId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (refused: LinkNotExecuted) {
            return@withAdmission LinkCallOutcome.NotExecuted(
                requestId = prepared.intent.requestId,
                stage = refused.stage,
                status = refused.statusName,
            )
        } catch (t: Throwable) {
            return@withAdmission LinkCallOutcome.OutcomeUnknown(
                requestId = prepared.intent.requestId,
                message = t.message ?: t.javaClass.simpleName,
            )
        }
        if (reply == null) {
            LinkCallOutcome.Running(prepared.intent.requestId)
        } else {
            LinkCallOutcome.Completed(prepared.intent.requestId, reply)
        }
    }

    public suspend fun query(
        deviceId: String,
        requestId: UUID,
        origin: LinkCallOrigin,
        store: LinkToolStorePort,
        journal: LinkToolJournal,
    ): LinkCallOutcome = withAdmission(store, deviceId, origin) { admission ->
        val intent = journal.find(deviceId = deviceId, requestId = requestId)
        store.authorizeLink(
            deviceId = deviceId,
            name = intent.name,
            arguments = null,
            userApprovedDeviceApp = origin == LinkCallOrigin.USER && intent.name in DeviceAppTools.all,
        )
        val reply = try {
            store.queryAdmittedLink(admission, requestId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return@withAdmission LinkCallOutcome.OutcomeUnknown(
                requestId = requestId,
                message = t.message ?: t.javaClass.simpleName,
            )
        }
        if (reply == null) {
            LinkCallOutcome.Running(requestId)
        } else {
            LinkCallOutcome.Completed(requestId, reply)
        }
    }

    private suspend fun <T> withAdmission(
        store: LinkToolStorePort,
        deviceId: String,
        origin: LinkCallOrigin,
        block: suspend (LinkAdmission) -> T,
    ): T {
        val admission = store.admitLink(deviceId, origin)
        return try {
            block(admission)
        } finally {
            store.releaseLink(admission)
        }
    }
}
