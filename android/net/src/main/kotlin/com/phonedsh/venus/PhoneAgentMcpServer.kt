// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: NativeMcpServing wrapper for `phone_agent_run`.
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNull
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.loopback.NativeMcpRequest
import com.phonedsh.loopback.NativeMcpResponse
import com.phonedsh.loopback.NativeMcpServing
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Exposes `phone_agent_run` over `/mcp/native` while delegating all other tools to [fallback].
 * Mirrors `Sources/PhoneDSHVenus/IPhoneAgentMCPServer.swift` with:
 * - Single active execution serialized (concurrent calls return `busy`).
 * - Atomic fsync idempotency receipts (`X-PDSH-Idempotency-Key`, max 4096 files): completed calls
 *   replay their result; interrupted calls return `outcome_unknown` and never replay physical actions.
 * - `notifications/cancelled` matching the active RPC id (+ optional key) cancels immediately.
 */
public class PhoneAgentMcpServer(
    private val fallback: NativeMcpServing,
    private val executor: PhoneAgentTaskExecuting,
    private val receiptDirectory: Path,
    private val executionTimeoutMs: Long = 600_000L,
    private val isConfigured: () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : NativeMcpServing {

    private class Active(
        val rpcId: JsonValue,
        val key: String,
        val work: Deferred<JsonValue>,
        val outer: Deferred<JsonValue>,
    )

    private val mutex = Mutex()

    @Volatile
    private var active: Active? = null

    public val isBusy: Boolean
        get() = active != null

    override suspend fun cancelPendingOperations() {
        val current = mutex.withLock { active }
        current?.work?.cancel()
        fallback.cancelPendingOperations()
        if (current != null) {
            runCatching { current.outer.await() }
        }
    }

    override suspend fun handle(request: NativeMcpRequest): NativeMcpResponse {
        if (request.method != "POST" || request.body.size > MAX_REQUEST_BYTES) {
            return fallback.handle(request)
        }
        val message = try {
            JsonValue.parse(String(request.body, Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return fallback.handle(request)

        val method = (message["method"] as? JsonString)?.value
        if (message["jsonrpc"] != JsonString("2.0") || method == null) {
            return fallback.handle(request)
        }

        val params = message["params"] as? JsonObject
        val key = request.header(IDEMPOTENCY_HEADER)

        if (method == "notifications/cancelled" && message["id"] == null) {
            val cancelled = mutex.withLock {
                val current = active
                val matchesId = current != null && params?.get("requestId") == current.rpcId
                val matchesKey = current != null && (key == null || key == current.key)
                if (matchesId && matchesKey) {
                    current!!.work.cancel()
                    true
                } else {
                    false
                }
            }
            if (cancelled) return NativeMcpResponse(202)
            return fallback.handle(request)
        }

        if (method == "initialize" || method == "tools/list") {
            val base = fallback.handle(request)
            if (!isConfigured()) return base
            val root = try {
                JsonValue.parse(String(base.body, Charsets.UTF_8)) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return base
            val result = root["result"] as? JsonObject ?: return base
            val updatedResult = LinkedHashMap(result.members)
            if (method == "tools/list") {
                val tools = (result["tools"] as? JsonArray)?.values ?: return base
                updatedResult["tools"] = JsonArray(tools + DESCRIPTOR)
            } else {
                val existing = (result["instructions"] as? JsonString)?.value.orEmpty()
                val joined = if (existing.isEmpty()) INSTRUCTIONS else "$existing $INSTRUCTIONS"
                updatedResult["instructions"] = JsonString(joined)
            }
            val updatedRoot = LinkedHashMap(root.members)
            updatedRoot["result"] = JsonObject(updatedResult)
            return NativeMcpResponse(
                status = base.status,
                body = JsonObject(updatedRoot).toJsonString().toByteArray(Charsets.UTF_8),
            )
        }

        if (method != "tools/call" || (params?.get("name") as? JsonString)?.value != TOOL_NAME) {
            return fallback.handle(request)
        }

        val id = message["id"] ?: return NativeMcpResponse(202)
        if (id !is JsonString && id !is JsonNumber) {
            return rpcResponse(JsonNull, failureResult("invalid_request"))
        }
        return call(params, id, key)
    }

    private suspend fun call(params: JsonObject, id: JsonValue, key: String?): NativeMcpResponse {
        val args = params["arguments"] as? JsonObject
        val text = (args?.get("task") as? JsonString)?.value
        if (args == null ||
            args.members.keys != setOf("task") ||
            text == null ||
            text.isBlank() ||
            text.toByteArray(Charsets.UTF_8).size > MAX_TASK_BYTES
        ) {
            return rpcResponse(id, failureResult("invalid_arguments"))
        }
        if (key.isNullOrEmpty() || key.toByteArray(Charsets.UTF_8).size > MAX_KEY_BYTES) {
            return rpcResponse(id, failureResult("journal_key_required"))
        }

        val receiptFile = receiptDirectory.resolve("${sha256Hex(key)}.json")

        val outerToAwait: Deferred<JsonValue> = mutex.withLock {
            try {
                if (Files.exists(receiptFile)) {
                    val saved = readReceipt(receiptFile)
                        ?: return rpcResponse(id, failureResult("receipt_storage_unavailable"))
                    if (saved.task != text) {
                        return rpcResponse(id, failureResult("idempotency_conflict"))
                    }
                    if (saved.result != null) {
                        return rpcResponse(id, saved.result)
                    }
                    val current = active
                    if (current != null && current.key == key) {
                        return@withLock current.outer
                    }
                    // Interrupted or crashed earlier: never replay physical device actions.
                    return rpcResponse(id, failureResult("outcome_unknown"))
                }
                if (active != null) {
                    return rpcResponse(id, failureResult("busy"))
                }
                Files.createDirectories(receiptDirectory)
                val count = Files.list(receiptDirectory).use { stream ->
                    stream.filter { it.fileName.toString().endsWith(".json") }.count()
                }
                if (count >= MAX_RECEIPTS) {
                    return rpcResponse(id, failureResult("store_full"))
                }
                saveReceiptAtomic(receiptFile, Receipt(task = text, result = null))

                val work = scope.async(start = CoroutineStart.LAZY) {
                    executeTask(text)
                }
                val outer = scope.async(start = CoroutineStart.LAZY) {
                    val outcome = try {
                        work.await()
                    } catch (_: CancellationException) {
                        failureResult("cancelled_outcome_unknown")
                    }
                    withContext(NonCancellable) {
                        val persisted = try {
                            saveReceiptAtomic(receiptFile, Receipt(task = text, result = outcome))
                            outcome
                        } catch (_: Exception) {
                            failureResult("outcome_unknown")
                        }
                        mutex.withLock {
                            if (active?.key == key) {
                                active = null
                            }
                        }
                        persisted
                    }
                }
                active = Active(rpcId = id, key = key, work = work, outer = outer)
                work.start()
                outer.start()
                outer
            } catch (_: Exception) {
                return rpcResponse(id, failureResult("receipt_storage_unavailable"))
            }
        }

        return rpcResponse(id, outerToAwait.await())
    }

    private suspend fun executeTask(task: String): JsonValue {
        return try {
            val outcome = withTimeout(executionTimeoutMs) {
                executor.run(task)
            }
            val payload = JsonObject(
                linkedMapOf(
                    "answer" to JsonString(outcome.answer),
                    "finished" to JsonBool(outcome.finished),
                    "steps" to JsonNumber(outcome.steps.size.toString()),
                    "seconds" to JsonNumber(outcome.seconds.toString()),
                    "assessment" to JsonString("model_report_not_independent_verification"),
                ),
            )
            toolResult(payload, isError = !outcome.finished)
        } catch (_: TimeoutCancellationException) {
            failureResult("timeout_outcome_unknown")
        } catch (_: CancellationException) {
            failureResult("cancelled_outcome_unknown")
        } catch (failure: Throwable) {
            failureResult("phone_agent_failed", detail = failure.message ?: failure.toString())
        }
    }

    private data class Receipt(val task: String, val result: JsonValue?)

    private fun readReceipt(path: Path): Receipt? {
        return try {
            val bytes = Files.readAllBytes(path)
            val obj = JsonValue.parse(String(bytes, Charsets.UTF_8)) as? JsonObject ?: return null
            val task = (obj["task"] as? JsonString)?.value ?: return null
            val res = obj["result"]?.takeUnless { it is JsonNull }
            Receipt(task = task, result = res)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveReceiptAtomic(path: Path, receipt: Receipt) {
        val members = LinkedHashMap<String, JsonValue>()
        members["task"] = JsonString(receipt.task)
        if (receipt.result != null) {
            members["result"] = receipt.result
        }
        val bytes = JsonObject(members).toJsonString().toByteArray(Charsets.UTF_8)
        val temp = Files.createTempFile(path.parent, ".receipt-", ".tmp")
        try {
            FileChannel.open(
                temp,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    channel.write(buf)
                }
                channel.force(true)
            }
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
            throw failure
        }
    }

    private fun rpcResponse(id: JsonValue, result: JsonValue): NativeMcpResponse = NativeMcpResponse(
        body = JsonObject(
            linkedMapOf(
                "jsonrpc" to JsonString("2.0"),
                "id" to id,
                "result" to result,
            ),
        ).toJsonString().toByteArray(Charsets.UTF_8),
    )

    public companion object {
        public const val TOOL_NAME: String = "phone_agent_run"
        public const val IDEMPOTENCY_HEADER: String = "X-PDSH-Idempotency-Key"
        public const val MAX_REQUEST_BYTES: Int = 16_384
        public const val MAX_TASK_BYTES: Int = 8_192
        public const val MAX_KEY_BYTES: Int = 256
        public const val MAX_RECEIPTS: Int = 4096

        private fun toolResult(value: JsonValue, isError: Boolean): JsonValue = JsonObject(
            linkedMapOf(
                "content" to JsonArray(
                    listOf(
                        JsonObject(
                            linkedMapOf(
                                "type" to JsonString("text"),
                                "text" to JsonString(value.toJsonString()),
                            ),
                        ),
                    ),
                ),
                "isError" to JsonBool(isError),
            ),
        )

        private fun failureResult(code: String, detail: String? = null): JsonValue {
            val members = LinkedHashMap<String, JsonValue>()
            members["status"] = JsonString(code)
            members["automatic_retry"] = JsonBool(false)
            if (!detail.isNullOrEmpty()) {
                members["detail"] = JsonString(detail.take(512))
            }
            return toolResult(JsonObject(members), isError = true)
        }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            val out = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                out.append(HEX[v ushr 4])
                out.append(HEX[v and 0x0F])
            }
            return out.toString()
        }

        private val HEX = "0123456789abcdef".toCharArray()

        public const val INSTRUCTIONS: String =
            "For Android phone UI tasks, use phone_agent_run on this device. Provide a self-contained task. " +
                "UI-Venus operates through the Android native AccessibilityService or local ADB backend; " +
                "its result is a model assessment. Do not claim success when finished is false. " +
                "Only one phone task runs at a time, so busy means wait. Never automatically replay an uncertain action; " +
                "the journal key protects retries. Report the answer or concrete blocker concisely."

        public val DESCRIPTOR: JsonValue = JsonObject(
            linkedMapOf(
                "name" to JsonString(TOOL_NAME),
                "description" to JsonString(INSTRUCTIONS),
                "inputSchema" to JsonObject(
                    linkedMapOf(
                        "type" to JsonString("object"),
                        "properties" to JsonObject(
                            linkedMapOf(
                                "task" to JsonObject(
                                    linkedMapOf(
                                        "type" to JsonString("string"),
                                        "minLength" to JsonNumber("1"),
                                        "maxLength" to JsonNumber(MAX_TASK_BYTES.toString()),
                                    ),
                                ),
                            ),
                        ),
                        "required" to JsonArray(listOf(JsonString("task"))),
                        "additionalProperties" to JsonBool(false),
                    ),
                ),
                "annotations" to JsonObject(
                    linkedMapOf(
                        "readOnlyHint" to JsonBool(false),
                        "idempotentHint" to JsonBool(false),
                    ),
                ),
            ),
        )
    }
}
