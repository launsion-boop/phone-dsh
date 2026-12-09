// JVM unit tests for HostMcpController and phone/mcp* Worker RPC protocol (BUG-AND-714).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.MCPConnection
import com.phonedsh.ui.page.MCPFailureReason
import com.phonedsh.ui.page.MCPHeaderDraft
import com.phonedsh.ui.page.MCPServerDraft
import com.phonedsh.ui.page.MCPTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostMcpControllerTest {

    @Test
    fun `buildMcpUpsertRequest encodes valid HTTP server with headers and timeout`() {
        val draft = MCPServerDraft(
            name = "home_bridge",
            transport = MCPTransport.HTTP,
            url = "https://mcp.example.com/v1",
            enabled = true,
            toolCallTimeoutMs = "45000",
            headers = listOf(
                MCPHeaderDraft(name = "Authorization", envName = "MCP_HOME_TOKEN", value = ""),
                MCPHeaderDraft(name = "X-Device-Secret", envName = "", value = "ephemeral-secret"),
            ),
        )

        val result = buildMcpUpsertRequest(draft)
        assertTrue(result.isSuccess)
        val request = (result.getOrThrow()["request"] as JsonObject)
        assertEquals("home_bridge", (request["serverName"] as JsonString).value)
        assertEquals("https://mcp.example.com/v1", (request["url"] as JsonString).value)
        assertEquals(true, (request["enabled"] as JsonBool).value)
        assertEquals("45000", (request["toolCallTimeoutMs"] as JsonNumber).raw)
        val headersFromEnv = request["headersFromEnv"] as JsonObject
        assertEquals("MCP_HOME_TOKEN", (headersFromEnv["Authorization"] as JsonString).value)
        val hostManaged = (request["hostManagedHeaders"] as JsonArray).values.map { (it as JsonString).value }
        assertEquals(listOf("X-Device-Secret"), hostManaged)
    }

    @Test
    fun `buildMcpUpsertRequest rejects stdio transport and invalid names`() {
        val stdio = buildMcpUpsertRequest(
            MCPServerDraft(name = "local", transport = MCPTransport.STDIO, command = "/bin/echo"),
        )
        assertTrue(stdio.isFailure)

        val badName = buildMcpUpsertRequest(
            MCPServerDraft(name = "bad name!", transport = MCPTransport.HTTP, url = "https://mcp.example.com"),
        )
        assertTrue(badName.isFailure)

        val badUrl = buildMcpUpsertRequest(
            MCPServerDraft(name = "ok", transport = MCPTransport.HTTP, url = "ftp://mcp.example.com"),
        )
        assertTrue(badUrl.isFailure)
    }

    @Test
    fun `buildMcpUpsertRequest preserves existing host URL when editing with blank URL`() {
        val draft = MCPServerDraft(
            id = "alpha",
            name = "alpha",
            transport = MCPTransport.HTTP,
            url = "",
            enabled = false,
        )
        val result = buildMcpUpsertRequest(draft, existingUrl = "https://existing.example.com/mcp")
        assertTrue(result.isSuccess)
        val request = result.getOrThrow()["request"] as JsonObject
        assertEquals("https://existing.example.com/mcp", (request["url"] as JsonString).value)
        assertEquals(false, (request["enabled"] as JsonBool).value)
    }

    @Test
    fun `parseMcpListSnapshot projects servers and keeps stored URL private`() {
        val raw = JsonObject(
            mapOf(
                "file" to JsonString("/dsh/home/mcp.json"),
                "servers" to JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "name" to JsonString("lab"),
                                "url" to JsonString("https://secret-host.example/mcp"),
                                "enabled" to JsonBool(true),
                                "status" to JsonString("connected"),
                                "toolCount" to JsonNumber("4"),
                                "toolCallTimeoutMs" to JsonNumber("60000"),
                                "headersFromEnv" to JsonObject(mapOf("Authorization" to JsonString("MCP_LAB_AUTH"))),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val state = parseMcpListSnapshot(raw, writable = FactState.YES)
        assertNull(state.registry.failure)
        val servers = state.registry.servers
        assertNotNull(servers)
        assertEquals(1, servers!!.size)
        assertEquals("lab", servers[0].id)
        assertEquals(MCPConnection.CONNECTED, servers[0].connection)
        assertEquals(4, servers[0].toolCount)

        val editor = state.editorFactsFor("lab")
        assertFalse(editor.targetUnreadable)
        assertEquals(FactState.YES, editor.writable)
        assertEquals(FactState.YES, editor.server?.urlStored)
        assertEquals("60000", editor.server?.toolCallTimeoutMs)
        assertEquals(1, editor.server?.headers?.size)
        assertEquals("MCP_LAB_AUTH", editor.server?.headers?.first()?.envName)
    }

    @Test
    fun `controller reports HOST_NOT_RUNNING when stopped and executes list upsert remove when ready`() = runBlocking {
        var ready = false
        val calls = mutableListOf<String>()
        val servers = linkedMapOf<String, JsonObject>()
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val controller = HostMcpController(
                callRpc = { endpoint, args ->
                    calls += endpoint
                    when (endpoint) {
                        "phone/mcpList" -> JsonObject(
                            mapOf("servers" to JsonArray(servers.values.toList())),
                        )
                        "phone/mcpUpsert" -> {
                            val req = args["request"] as JsonObject
                            val name = (req["serverName"] as JsonString).value
                            val entry = JsonObject(
                                mapOf(
                                    "name" to JsonString(name),
                                    "url" to req["url"]!!,
                                    "enabled" to (req["enabled"] ?: JsonBool(true)),
                                    "status" to JsonString("connected"),
                                    "toolCount" to JsonNumber("2"),
                                ),
                            )
                            servers[name] = entry
                            entry
                        }
                        "phone/mcpRemove" -> {
                            val req = args["request"] as JsonObject
                            val name = (req["serverName"] as JsonString).value
                            servers.remove(name)
                            JsonObject(mapOf("removed" to JsonBool(true)))
                        }
                        else -> error("unexpected endpoint: $endpoint")
                    }
                },
                isEngineReady = { ready },
                scope = scope,
            )

            controller.refresh()
            assertEquals(MCPFailureReason.HOST_NOT_RUNNING, controller.state.value.registry.failure)
            assertEquals(FactState.NO, controller.state.value.editorWritable)

            ready = true
            val saved = controller.save(
                MCPServerDraft(name = "svc_1", transport = MCPTransport.HTTP, url = "https://svc1.example.com/mcp"),
            )
            assertTrue(saved.succeeded)
            assertEquals(listOf("phone/mcpUpsert", "phone/mcpList"), calls)
            assertEquals(1, controller.state.value.registry.servers?.size)
            assertEquals("svc_1", controller.state.value.registry.servers?.first()?.id)

            val removed = controller.remove("svc_1")
            assertTrue(removed.succeeded)
            assertEquals(0, controller.state.value.registry.servers?.size)
        } finally {
            scope.cancel()
        }
    }
}
