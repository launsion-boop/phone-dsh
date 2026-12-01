// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: PhoneAgentMcpServer idempotency, concurrency & cancel tests.
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.loopback.NativeMcpRequest
import com.phonedsh.loopback.NativeMcpResponse
import com.phonedsh.loopback.NativeMcpServing
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PhoneAgentMcpServerTest {

    private lateinit var receiptDir: Path

    @Before
    fun setUp() {
        receiptDir = Files.createTempDirectory("phone-agent-mcp-test-")
    }

    @After
    fun tearDown() {
        receiptDir.toFile().deleteRecursively()
    }

    private class FallbackMcp : NativeMcpServing {
        override suspend fun handle(request: NativeMcpRequest): NativeMcpResponse {
            val rpc = JsonValue.parse(String(request.body, Charsets.UTF_8)) as JsonObject
            val method = (rpc["method"] as? JsonString)?.value
            val result: JsonValue = if (method == "tools/list") {
                JsonObject(
                    linkedMapOf(
                        "tools" to JsonArray(
                            listOf(JsonObject(linkedMapOf("name" to JsonString("android_tap")))),
                        ),
                    ),
                )
            } else {
                JsonObject(
                    linkedMapOf(
                        "instructions" to JsonString("existing tools"),
                        "forwarded" to JsonBool(true),
                    ),
                )
            }
            val body = JsonObject(
                linkedMapOf(
                    "jsonrpc" to JsonString("2.0"),
                    "id" to (rpc["id"] ?: JsonNumber("1")),
                    "result" to result,
                ),
            ).toJsonString().toByteArray(Charsets.UTF_8)
            return NativeMcpResponse(body = body)
        }
    }

    private class FakeExecutor : PhoneAgentTaskExecuting {
        val tasks = ArrayList<String>()
        var blocked = false
        var finished = true
        var startedSignal = CompletableDeferred<Unit>()

        override suspend fun run(task: String): PhoneAgentResult {
            tasks.add(task)
            startedSignal.complete(Unit)
            if (blocked) {
                delay(60_000L)
            }
            return PhoneAgentResult(
                answer = "result for $task",
                finished = finished,
                steps = emptyList(),
                seconds = 1.0,
            )
        }
    }

    private fun server(
        executor: FakeExecutor,
        configured: Boolean = true,
        timeoutMs: Long = 600_000L,
    ): PhoneAgentMcpServer = PhoneAgentMcpServer(
        fallback = FallbackMcp(),
        executor = executor,
        receiptDirectory = receiptDir,
        executionTimeoutMs = timeoutMs,
        isConfigured = { configured },
    )

    private fun rpc(
        method: String = "tools/call",
        id: Int? = 1,
        key: String? = "session-a-call-1",
        args: Map<String, JsonValue> = mapOf("task" to JsonString("open Settings")),
        name: String = PhoneAgentMcpServer.TOOL_NAME,
        params: JsonObject? = null,
    ): NativeMcpRequest {
        val members = LinkedHashMap<String, JsonValue>()
        members["jsonrpc"] = JsonString("2.0")
        members["method"] = JsonString(method)
        members["params"] = params ?: JsonObject(
            linkedMapOf(
                "name" to JsonString(name),
                "arguments" to JsonObject(LinkedHashMap(args)),
            ),
        )
        if (id != null) members["id"] = JsonNumber(id.toString())
        val headers = if (key != null) mapOf(PhoneAgentMcpServer.IDEMPOTENCY_HEADER to key) else emptyMap()
        return NativeMcpRequest(
            method = "POST",
            headers = headers,
            body = JsonObject(members).toJsonString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun root(response: NativeMcpResponse): JsonObject =
        JsonValue.parse(String(response.body, Charsets.UTF_8)) as JsonObject

    private fun payload(response: NativeMcpResponse): JsonObject {
        val result = root(response)["result"] as JsonObject
        val content = (result["content"] as JsonArray).values.first() as JsonObject
        val text = (content["text"] as JsonString).value
        return JsonValue.parse(text) as JsonObject
    }

    @Test
    fun unconfiguredHidesToolAndConfiguredExposesAndForwardsOthers() = runBlocking {
        val executor = FakeExecutor()
        val hidden = server(executor, configured = false)
        val hiddenList = ((root(hidden.handle(rpc("tools/list")))["result"] as JsonObject)["tools"] as JsonArray)
            .values.map { ((it as JsonObject)["name"] as JsonString).value }
        assertEquals(listOf("android_tap"), hiddenList)

        val visible = server(executor, configured = true)
        val visibleList = ((root(visible.handle(rpc("tools/list")))["result"] as JsonObject)["tools"] as JsonArray)
            .values.map { ((it as JsonObject)["name"] as JsonString).value }
        assertEquals(listOf("android_tap", PhoneAgentMcpServer.TOOL_NAME), visibleList)

        val initResult = root(visible.handle(rpc("initialize")))["result"] as JsonObject
        assertTrue((initResult["instructions"] as JsonString).value.contains(PhoneAgentMcpServer.TOOL_NAME))

        val forwarded = root(visible.handle(rpc(name = "android_tap")))["result"] as JsonObject
        assertEquals(JsonBool(true), forwarded["forwarded"])
        assertTrue(executor.tasks.isEmpty())
    }

    @Test
    fun rejectsInvalidArgumentsAndMissingJournalKeyBeforeExecution() = runBlocking {
        val executor = FakeExecutor()
        val mcp = server(executor)
        val invalidArgs = listOf(
            emptyMap(),
            mapOf("task" to JsonString("   ")),
            mapOf("task" to JsonString("x".repeat(PhoneAgentMcpServer.MAX_TASK_BYTES + 1))),
            mapOf("task" to JsonString("open Settings"), "extra" to JsonString("nope")),
        )
        for (args in invalidArgs) {
            val res = mcp.handle(rpc(args = args))
            assertEquals(JsonString("invalid_arguments"), payload(res)["status"])
        }
        val noKey = mcp.handle(rpc(key = null))
        assertEquals(JsonString("journal_key_required"), payload(noKey)["status"])
        assertTrue(executor.tasks.isEmpty())
    }

    @Test
    fun completedReceiptReplaysWithoutReExecutionAndRejectsConflict() = runBlocking {
        val executor = FakeExecutor()
        val first = server(executor).handle(rpc(id = 1))
        assertEquals(JsonString("result for open Settings"), payload(first)["answer"])
        assertEquals(JsonBool(true), payload(first)["finished"])

        // Fresh server instance reloads durable receipt from disk using new RPC id.
        val reopened = server(executor)
        val retry = reopened.handle(rpc(id = 99))
        assertEquals(JsonNumber("99"), root(retry)["id"])
        assertEquals(payload(first), payload(retry))
        assertEquals(1, executor.tasks.size)

        val conflict = reopened.handle(rpc(args = mapOf("task" to JsonString("send money"))))
        assertEquals(JsonString("idempotency_conflict"), payload(conflict)["status"])
        assertEquals(1, executor.tasks.size)
    }

    @Test
    fun timeoutPersistsUncertainOutcomeWithoutReplay() = runBlocking {
        val executor = FakeExecutor().apply { blocked = true }
        val timedOut = server(executor, timeoutMs = 40L).handle(rpc())
        assertEquals(JsonString("timeout_outcome_unknown"), payload(timedOut)["status"])

        val retry = server(executor).handle(rpc(id = 4))
        assertEquals(payload(timedOut), payload(retry))
        assertEquals(1, executor.tasks.size)
    }

    @Test
    fun busyIsolationPendingCrashReceiptAndOwningCancellation() = runBlocking {
        val executor = FakeExecutor().apply { blocked = true }
        val mcp = server(executor)

        val first = async { mcp.handle(rpc(id = 1, key = "session-a-call-1")) }
        executor.startedSignal.await()

        // Different caller gets busy without leaking task details.
        val busy = mcp.handle(rpc(id = 2, key = "session-b-call-1", args = mapOf("task" to JsonString("open Photos"))))
        assertEquals(JsonString("busy"), payload(busy)["status"])
        assertFalse(String(busy.body, Charsets.UTF_8).contains("Settings"))

        // Simulated restart while pending receipt has null result -> outcome_unknown, never replays.
        val restarted = server(executor)
        val afterCrash = restarted.handle(rpc(id = 3, key = "session-a-call-1"))
        assertEquals(JsonString("outcome_unknown"), payload(afterCrash)["status"])
        assertEquals(1, executor.tasks.size)

        // Non-owning cancellation is ignored; owning cancellation cancels active task.
        val duplicate = async { mcp.handle(rpc(id = 9, key = "session-a-call-1")) }
        mcp.handle(
            rpc(
                method = "notifications/cancelled",
                id = null,
                key = "session-b-call-1",
                params = JsonObject(linkedMapOf("requestId" to JsonNumber("1"))),
            ),
        )
        assertTrue(mcp.isBusy)

        val cancelResp = mcp.handle(
            rpc(
                method = "notifications/cancelled",
                id = null,
                key = "session-a-call-1",
                params = JsonObject(linkedMapOf("requestId" to JsonNumber("1"))),
            ),
        )
        assertEquals(202, cancelResp.status)
        val cancelled = first.await()
        val joined = duplicate.await()
        assertEquals(JsonString("cancelled_outcome_unknown"), payload(cancelled)["status"])
        assertEquals(payload(cancelled), payload(joined))
        assertEquals(1, executor.tasks.size)

        // After cancellation completes, next distinct task succeeds.
        executor.blocked = false
        executor.startedSignal = CompletableDeferred()
        val next = mcp.handle(rpc(id = 2, key = "session-b-call-1", args = mapOf("task" to JsonString("open Photos"))))
        assertEquals(JsonBool(true), payload(next)["finished"])
        assertEquals(listOf("open Settings", "open Photos"), executor.tasks)
    }
}
