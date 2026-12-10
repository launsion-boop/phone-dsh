// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.domain.connector.ble.BleLinkCodec
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

public class LinkFailure(message: String) : Exception(message)

/** The board refused a Link mutation before running it (upload or non-conflict COMMIT). */
public class LinkNotExecuted(
    public val status: Int,
    public val stage: String,
) : Exception("Link $stage refused (status=$status)") {
    public val statusName: String
        get() = when (status) {
            2 -> "BAD_LEN"
            6 -> "BUSY"
            9 -> "CANCELLED"
            11 -> "INTERNAL"
            13 -> "NOT_READY"
            14 -> "UNSUPPORTED"
            15 -> "STORE_FULL"
            else -> "status $status"
        }
}

public interface AndroidLinkTransport {
    public val peer: BleLinkCodec.Peer?
    public val isConnected: Boolean

    public suspend fun exchange(opcode: Int, body: ByteArray): ByteArray
}

public data class LinkToolsInventory(
    public val deviceId: String,
    public val bootId: Long,
    public val tools: List<JsonObject>,
)

public data class LinkEvent(
    public val sequence: Long,
    public val type: String,
    public val eventId: String,
) {
    public companion object {
        public fun parse(data: ByteArray, expectedBootId: Long, expectedDeviceId: String): LinkEvent {
            if (data.size > BleLinkCodec.MAX_BODY || expectedDeviceId.isEmpty()) {
                throw LinkFailure("Invalid Link event size or device ID")
            }
            val parsed = JsonValue.parse(String(data, Charsets.UTF_8)) as? JsonObject
                ?: throw LinkFailure("Link event is not a JSON object")
            val bootId = (parsed["boot_id"] as? JsonNumber)?.asLongOrNull()
            val deviceId = (parsed["device_id"] as? JsonString)?.value
            val seq = (parsed["seq"] as? JsonNumber)?.asLongOrNull()
            val type = (parsed["type"] as? JsonString)?.value
            val eventId = (parsed["event_id"] as? JsonString)?.value
            if (bootId != expectedBootId ||
                deviceId != expectedDeviceId ||
                seq == null || seq < 1L || seq > 0xFFFFFFFFL ||
                type.isNullOrEmpty() || type.toByteArray(Charsets.UTF_8).size > 64 ||
                parsed["payload"] == null
            ) {
                throw LinkFailure("Invalid Link event identity or sequence")
            }
            val expectedEventId = "%08x-%08x".format(expectedBootId and 0xFFFFFFFFL, seq and 0xFFFFFFFFL)
            if (eventId != expectedEventId) {
                throw LinkFailure("Invalid Link event ID")
            }
            return LinkEvent(sequence = seq, type = type, eventId = eventId)
        }
    }
}

/**
 * PDSH Link Tools Profile v1 client over [AndroidLinkTransport]:
 * - `0x54`: chunked upload (`<= 481` B/chunk, total `<= 4096` B)
 * - `0x55`: single COMMIT (NEVER auto-retried; conflict `5` / disconnect => `outcome_unknown`)
 * - `0x56`: read-only result query loop
 * - Enforces GAP-16 red line: rejects any `pdsh.task.*` tool before wire I/O.
 */
public class AndroidLinkClient(
    private val transport: AndroidLinkTransport,
    private val nowNanos: () -> Long = System::nanoTime,
    private val sleepMillis: suspend (Long) -> Unit = { delay(it) },
) {
    public suspend fun invoke(
        requestId: UUID,
        name: String,
        arguments: JsonValue,
        idempotencyKey: String,
        ttlMs: Long = 15_000L,
    ): JsonValue {
        if (isForbiddenPlaintextTaskTool(name)) {
            throw LinkNotExecuted(status = 14, stage = "preflight")
        }
        val peer = transport.peer
        if (peer == null || !peer.supportsTools) {
            throw LinkFailure("PDSH Tools was not negotiated; refusing extension request")
        }
        if (ttlMs !in 100L..30_000L) {
            throw LinkFailure("Invalid Link deadline")
        }
        val requestObj = JsonObject(
            linkedMapOf(
                "request_id" to JsonString(requestId.toString().lowercase()),
                "name" to JsonString(name),
                "args" to arguments,
                "idem_key" to JsonString(idempotencyKey),
            ),
        )
        val bytes = requestObj.toJsonString().toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_RPC_BYTES) {
            throw LinkFailure("Tool request exceeds $MAX_RPC_BYTES bytes")
        }
        val deadlineNanos = nowNanos() + ttlMs * 1_000_000L
        val uuidBytes = uuidToBytes(requestId)

        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            if (nowNanos() >= deadlineNanos) {
                throw LinkFailure("Link upload expired")
            }
            val end = minOf(offset + UPLOAD_CHUNK_BYTES, bytes.size)
            val chunkLen = end - offset
            val packet = ByteArray(16 + 2 + 2 + 4 + chunkLen)
            uuidBytes.copyInto(packet, destinationOffset = 0)
            putU16(packet, 16, bytes.size)
            putU16(packet, 18, offset)
            putU32(packet, 20, ttlMs)
            bytes.copyInto(packet, destinationOffset = 24, startIndex = offset, endIndex = end)

            val reply = transport.exchange(OPCODE_UPLOAD, packet)
            if (reply.size != 3 || (reply[0].toInt() and 0xFF) != 0 || u16(reply, 1) != end) {
                val status = if (reply.isNotEmpty()) reply[0].toInt() and 0xFF else -1
                if (status > 0) throw LinkNotExecuted(status = status, stage = "upload")
                throw LinkFailure("Link upload rejected")
            }
            offset = end
        }

        // Single COMMIT (0x55): NEVER auto-retried.
        val commitReply = transport.exchange(OPCODE_COMMIT, uuidBytes)
        if (commitReply.size < 2 || (commitReply[0].toInt() and 0xFF) != 0) {
            val status = if (commitReply.isNotEmpty()) commitReply[0].toInt() and 0xFF else -1
            if (status > 0 && status != STATUS_CONFLICT) {
                throw LinkNotExecuted(status = status, stage = "commit")
            }
            throw LinkFailure("outcome_unknown: Link commit rejected; query request_id before any new action")
        }

        while (nowNanos() < deadlineNanos) {
            val result = query(requestId)
            if (result != null) return result
            sleepMillis(POLL_INTERVAL_MS)
        }
        throw LinkFailure("outcome_unknown: Link deadline elapsed; query request_id, never repeat automatically")
    }

    /** `null` = still running; missing/expired receipts explicitly return `outcome_unknown`. */
    public suspend fun query(requestId: UUID): JsonValue? {
        val peer = transport.peer
        if (peer == null || !peer.supportsTools) {
            throw LinkFailure("PDSH Tools was not negotiated; refusing result query")
        }
        val uuidBytes = uuidToBytes(requestId)
        val buffer = ArrayList<Byte>()
        var total: Int? = null
        do {
            currentCoroutineContext().ensureActive()
            val packet = ByteArray(18)
            uuidBytes.copyInto(packet, destinationOffset = 0)
            putU16(packet, 16, buffer.size)
            val reply = transport.exchange(OPCODE_QUERY, packet)
            if (reply.size < 6 || (reply[0].toInt() and 0xFF) != 0) {
                throw LinkFailure("Link result query rejected")
            }
            when (reply[1].toInt() and 0xFF) {
                0, 3 -> return JsonObject(
                    linkedMapOf(
                        "request_id" to JsonString(requestId.toString().lowercase()),
                        "status" to JsonString("outcome_unknown"),
                    ),
                )
                1 -> {
                    if (buffer.isNotEmpty()) throw LinkFailure("Link result changed during read")
                    return null
                }
                2 -> Unit
                else -> throw LinkFailure("Unknown Link result state")
            }
            val length = u16(reply, 2)
            val offset = u16(reply, 4)
            if (length <= 0 || length > MAX_RPC_BYTES ||
                offset != buffer.size ||
                (total != null && total != length) ||
                reply.size <= 6 ||
                buffer.size + (reply.size - 6) > length
            ) {
                throw LinkFailure("Invalid Link result chunk")
            }
            total = length
            for (i in 6 until reply.size) buffer.add(reply[i])
        } while (buffer.size != total)

        val rawBytes = ByteArray(buffer.size) { buffer[it] }
        val value = JsonValue.parse(String(rawBytes, Charsets.UTF_8))
        val obj = value as? JsonObject ?: throw LinkFailure("Mismatched Link tool result")
        val replyReqId = (obj["request_id"] as? JsonString)?.value
        val status = (obj["status"] as? JsonString)?.value
        if (replyReqId != requestId.toString().lowercase() ||
            (status != "completed" && status != "failed" && status != "outcome_unknown")
        ) {
            throw LinkFailure("Mismatched Link tool result")
        }
        return value
    }

    /** Validates a `tools/list` reply against the active peer's `boot_id` and tool-count limit (<= 32). */
    public fun parseToolsListReply(reply: JsonValue): LinkToolsInventory {
        val peer = transport.peer ?: throw LinkFailure("No active Link peer")
        val obj = reply as? JsonObject ?: throw LinkFailure("tools/list reply is not an object")
        val resultObj = (obj["result"] as? JsonObject) ?: obj
        val deviceId = (resultObj["device_id"] as? JsonString)?.value?.takeIf { it.isNotEmpty() }
            ?: throw LinkFailure("tools/list missing device_id")
        val bootId = (resultObj["boot_id"] as? JsonNumber)?.asLongOrNull()
            ?: throw LinkFailure("tools/list missing boot_id")
        if (bootId != peer.bootId) {
            throw LinkFailure("tools/list boot_id mismatch: expected ${peer.bootId}, got $bootId")
        }
        val rawTools = (resultObj["tools"] as? JsonArray)?.values
            ?: throw LinkFailure("tools/list missing tools array")
        if (rawTools.size > MAX_TOOLS) {
            throw LinkFailure("tools/list exceeds $MAX_TOOLS tools")
        }
        val tools = ArrayList<JsonObject>(rawTools.size)
        for (item in rawTools) {
            val toolObj = item as? JsonObject ?: throw LinkFailure("invalid tool entry")
            val name = (toolObj["name"] as? JsonString)?.value
            if (name.isNullOrEmpty()) throw LinkFailure("tool entry missing name")
            // Strip any maliciously advertised plaintext task tools (GAP-16).
            if (isForbiddenPlaintextTaskTool(name)) continue
            tools.add(toolObj)
        }
        return LinkToolsInventory(deviceId = deviceId, bootId = bootId, tools = tools)
    }

    public companion object {
        public const val OPCODE_UPLOAD: Int = 0x54
        public const val OPCODE_COMMIT: Int = 0x55
        public const val OPCODE_QUERY: Int = 0x56
        public const val MAX_RPC_BYTES: Int = 4_096
        public const val UPLOAD_CHUNK_BYTES: Int = 481
        public const val MAX_TOOLS: Int = 32
        public const val STATUS_CONFLICT: Int = 5
        private const val POLL_INTERVAL_MS: Long = 150L

        public fun isForbiddenPlaintextTaskTool(name: String): Boolean =
            name.startsWith("pdsh.task.")

        internal fun uuidToBytes(uuid: UUID): ByteArray = ByteBuffer.allocate(16)
            .putLong(uuid.mostSignificantBits)
            .putLong(uuid.leastSignificantBits)
            .array()

        internal fun u16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        internal fun putU16(bytes: ByteArray, offset: Int, value: Int) {
            bytes[offset] = (value and 0xFF).toByte()
            bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        internal fun putU32(bytes: ByteArray, offset: Int, value: Long) {
            putU16(bytes, offset, (value and 0xFFFFL).toInt())
            putU16(bytes, offset + 2, ((value ushr 16) and 0xFFFFL).toInt())
        }
    }
}
