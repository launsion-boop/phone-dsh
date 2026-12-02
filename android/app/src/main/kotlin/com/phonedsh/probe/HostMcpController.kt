// Real Worker /api bridge for Streamable HTTP MCP registry (BUG-AND-714).
// SPDX-License-Identifier: MIT
//
// Spec: `plugins/phone-mcp/src/protocol.ts` and `plugins/phone-mcp/src/schema.ts`.
// The Worker owns `/dsh/home/mcp.json` and exposes `phone/mcpList`, `phone/mcpUpsert`,
// `phone/mcpRemove`, and `phone/mcpReconnect` over the existing `/api` RPC channel.
//
// Security boundary: stored URLs and header values never enter UI facts
// ([MCPRegistryFacts] / [MCPEditorFacts]); this controller keeps only the host-side
// URL lookup needed when an edit keeps the stored URL unchanged, and never logs
// any secret or header value.
package com.phonedsh.probe

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.MCPConnection
import com.phonedsh.ui.page.MCPEditorFacts
import com.phonedsh.ui.page.MCPEditorFailureReason
import com.phonedsh.ui.page.MCPFailureReason
import com.phonedsh.ui.page.MCPRegistryFacts
import com.phonedsh.ui.page.MCPServer
import com.phonedsh.ui.page.MCPServerDraft
import com.phonedsh.ui.page.MCPStoredHeader
import com.phonedsh.ui.page.MCPStoredServer
import com.phonedsh.ui.page.MCPTransport
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One host-side MCP registry entry (URL kept host-private, never copied to UI facts). */
internal data class HostMcpServerEntry(
    val server: MCPServer,
    val stored: MCPStoredServer,
    val url: String?,
)

/** Snapshot published by [HostMcpController] to the reactive host coordinator. */
internal data class HostMcpState(
    val registry: MCPRegistryFacts = MCPRegistryFacts(),
    val entries: Map<String, HostMcpServerEntry> = emptyMap(),
    val editorWritable: FactState = FactState.NO,
    val editorFailure: MCPEditorFailureReason? = null,
    val busy: Boolean = false,
) {
    /** Builds the read-only editor facts for adding (`serverId == null`) or editing a server. */
    fun editorFactsFor(serverId: String?): MCPEditorFacts {
        if (serverId.isNullOrBlank()) {
            return MCPEditorFacts(
                server = null,
                targetUnreadable = false,
                failure = editorFailure,
                writable = editorWritable,
            )
        }
        val stored = entries[serverId]?.stored
        return MCPEditorFacts(
            server = stored,
            targetUnreadable = stored == null,
            failure = editorFailure,
            writable = editorWritable,
        )
    }
}

/** Result of a single MCP save/delete/reconnect command. */
internal data class HostMcpOperationResult(
    val succeeded: Boolean,
    val message: String,
)

private val MCP_SERVER_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")
private const val MCP_TIMEOUT_MIN_MS = 1_000L
private const val MCP_TIMEOUT_MAX_MS = 300_000L

/**
 * Pure request builder for `phone/mcpUpsert`, enforcing `plugins/phone-mcp/src/schema.ts`.
 *
 * Returns `Result.failure` with a safe Chinese user-facing error when the draft violates
 * the Worker schema (e.g. STDIO transport, invalid server name, or non-HTTP URL).
 */
internal fun buildMcpUpsertRequest(
    draft: MCPServerDraft,
    existingUrl: String? = null,
): Result<JsonObject> {
    if (draft.transport != MCPTransport.HTTP) {
        return Result.failure(
            IllegalArgumentException("当前本地引擎仅支持 Streamable HTTP MCP 服务器，不支持本地 stdio 命令"),
        )
    }
    val name = draft.name.trim().ifBlank { draft.id.trim() }
    if (!MCP_SERVER_NAME_REGEX.matches(name)) {
        return Result.failure(
            IllegalArgumentException("MCP 服务器名称仅支持 1-32 位字母、数字、下划线或连字符"),
        )
    }
    val resolvedUrl = draft.url.trim().ifBlank { existingUrl?.trim().orEmpty() }
    val parsedUri = runCatching { URI(resolvedUrl) }.getOrNull()
    val scheme = parsedUri?.scheme?.lowercase()
    if (resolvedUrl.isBlank() || parsedUri == null || scheme !in setOf("http", "https") || parsedUri.host.isNullOrBlank()) {
        return Result.failure(
            IllegalArgumentException("MCP URL 必须是有效的 http 或 https 地址"),
        )
    }
    val timeoutText = draft.toolCallTimeoutMs.trim()
    val timeoutMs: Long? = if (timeoutText.isEmpty()) {
        null
    } else {
        val parsed = timeoutText.toLongOrNull()
        if (parsed == null || parsed !in MCP_TIMEOUT_MIN_MS..MCP_TIMEOUT_MAX_MS) {
            return Result.failure(
                IllegalArgumentException("工具调用超时需在 ${MCP_TIMEOUT_MIN_MS}–${MCP_TIMEOUT_MAX_MS} ms 之间"),
            )
        }
        parsed
    }

    val headersFromEnv = linkedMapOf<String, JsonValue>()
    val hostManagedHeaders = mutableListOf<JsonValue>()
    val seenHostManaged = mutableSetOf<String>()
    draft.headers.forEach { header ->
        val headerName = header.name.trim()
        if (headerName.isEmpty()) return@forEach
        val envName = header.envName.trim()
        if (envName.isNotEmpty()) {
            headersFromEnv[headerName] = JsonString(envName)
        } else if (header.value.isNotEmpty() || header.hasStoredValue == FactState.YES) {
            if (seenHostManaged.add(headerName.lowercase())) {
                hostManagedHeaders += JsonString(headerName)
            }
        }
    }

    val request = linkedMapOf<String, JsonValue>(
        "serverName" to JsonString(name),
        "url" to JsonString(resolvedUrl),
        "enabled" to JsonBool(draft.enabled),
    )
    if (headersFromEnv.isNotEmpty()) {
        request["headersFromEnv"] = JsonObject(headersFromEnv)
    }
    if (hostManagedHeaders.isNotEmpty()) {
        request["hostManagedHeaders"] = JsonArray(hostManagedHeaders)
    }
    if (timeoutMs != null) {
        request["toolCallTimeoutMs"] = JsonNumber(timeoutMs.toString())
    }
    return Result.success(JsonObject(mapOf("request" to JsonObject(request))))
}

/** Parses one `phone/mcpList` JSON response into [HostMcpState] (pure, testable). */
internal fun parseMcpListSnapshot(
    raw: JsonValue,
    writable: FactState,
): HostMcpState {
    val root = raw as? JsonObject ?: return HostMcpState(
        registry = MCPRegistryFacts(servers = null, failure = MCPFailureReason.REGISTRY_UNREADABLE),
        editorWritable = writable,
    )
    val errorText = (root["error"] as? JsonString)?.value?.takeIf(String::isNotBlank)
    val serverNodes = (root["servers"] as? JsonArray)?.values
    if (serverNodes == null) {
        return HostMcpState(
            registry = MCPRegistryFacts(
                servers = null,
                failure = if (errorText != null) MCPFailureReason.REGISTRY_UNREADABLE else MCPFailureReason.UNKNOWN,
            ),
            editorWritable = writable,
        )
    }
    val parsedEntries = linkedMapOf<String, HostMcpServerEntry>()
    val rows = mutableListOf<MCPServer>()
    serverNodes.forEach { node ->
        val obj = node as? JsonObject ?: return@forEach
        val entry = parseMcpServerEntry(obj) ?: return@forEach
        parsedEntries[entry.server.id] = entry
        rows += entry.server
    }
    return HostMcpState(
        registry = MCPRegistryFacts(
            servers = rows,
            failure = if (errorText != null && rows.isEmpty()) MCPFailureReason.REGISTRY_UNREADABLE else null,
        ),
        entries = parsedEntries,
        editorWritable = writable,
        editorFailure = null,
        busy = false,
    )
}

private fun parseMcpServerEntry(obj: JsonObject): HostMcpServerEntry? {
    val name = (obj["name"] as? JsonString)?.value?.trim()?.takeIf(String::isNotEmpty)
        ?: (obj["serverName"] as? JsonString)?.value?.trim()?.takeIf(String::isNotEmpty)
        ?: return null
    val url = (obj["url"] as? JsonString)?.value?.trim()?.takeIf(String::isNotEmpty)
    val enabled = (obj["enabled"] as? JsonBool)?.value ?: true
    val statusText = (obj["status"] as? JsonString)?.value?.lowercase()
    val connection = when (statusText) {
        "connected", "ready" -> MCPConnection.CONNECTED
        "connecting", "reconnecting" -> MCPConnection.CONNECTING
        "disconnected", "disabled", "error", "failed", "closed" -> MCPConnection.DISCONNECTED
        else -> MCPConnection.UNKNOWN
    }
    val toolCount = (obj["toolCount"] as? JsonNumber)?.asLongOrNull()?.toInt()?.takeIf { it >= 0 }
    val timeoutMs = (obj["toolCallTimeoutMs"] as? JsonNumber)?.asLongOrNull()?.toString()

    val storedHeaders = mutableListOf<MCPStoredHeader>()
    val seenHeaders = mutableSetOf<String>()
    val envMap = (obj["headersFromEnv"] as? JsonObject)?.members.orEmpty()
    envMap.forEach { (headerName, value) ->
        val envName = (value as? JsonString)?.value.orEmpty()
        if (seenHeaders.add(headerName.lowercase())) {
            storedHeaders += MCPStoredHeader(
                name = headerName,
                envName = envName,
                hasStoredValue = FactState.YES,
            )
        }
    }
    val managedList = (obj["hostManagedHeaders"] as? JsonArray)?.values.orEmpty()
    managedList.forEach { rawName ->
        val headerName = (rawName as? JsonString)?.value?.trim().orEmpty()
        if (headerName.isNotEmpty() && seenHeaders.add(headerName.lowercase())) {
            storedHeaders += MCPStoredHeader(
                name = headerName,
                envName = "",
                hasStoredValue = FactState.YES,
            )
        }
    }

    val server = MCPServer(
        id = name,
        name = name,
        connection = connection,
        toolCount = toolCount,
    )
    val stored = MCPStoredServer(
        id = name,
        name = name,
        transport = MCPTransport.HTTP,
        enabled = enabled,
        commandStored = FactState.NO,
        urlStored = if (url != null) FactState.YES else FactState.UNKNOWN,
        toolCallTimeoutMs = timeoutMs,
        headers = storedHeaders,
    )
    return HostMcpServerEntry(server = server, stored = stored, url = url)
}

/**
 * Process-scoped MCP registry controller backed by Worker `/api` RPCs (`phone/mcpList`,
 * `phone/mcpUpsert`, `phone/mcpRemove`, `phone/mcpReconnect`).
 */
internal class HostMcpController(
    private val callRpc: suspend (endpoint: String, args: JsonObject) -> JsonValue,
    private val isEngineReady: () -> Boolean,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(HostMcpState())
    val state: StateFlow<HostMcpState> = _state.asStateFlow()

    /** Re-reads `/dsh/home/mcp.json` via `phone/mcpList` when the Worker is running. */
    fun refresh(onComplete: (String?) -> Unit = {}) {
        if (!isEngineReady()) {
            _state.value = HostMcpState(
                registry = MCPRegistryFacts(servers = null, failure = MCPFailureReason.HOST_NOT_RUNNING),
                entries = emptyMap(),
                editorWritable = FactState.NO,
                editorFailure = null,
                busy = false,
            )
            onComplete("本地引擎尚未启动，无法读取 MCP 注册表")
            return
        }
        _state.update { it.copy(busy = true, editorWritable = FactState.YES) }
        scope.launch(Dispatchers.IO) {
            try {
                val raw = callRpc("phone/mcpList", JsonObject(emptyMap()))
                _state.value = parseMcpListSnapshot(raw, writable = FactState.YES)
                onComplete(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = failure.message?.substringBefore('\n')?.take(140)
                _state.update { current ->
                    current.copy(
                        registry = current.registry.copy(failure = MCPFailureReason.REGISTRY_UNREADABLE),
                        editorWritable = if (isEngineReady()) FactState.YES else FactState.NO,
                        busy = false,
                    )
                }
                onComplete(reason ?: "MCP 注册表读取失败")
            }
        }
    }

    /** Persists one MCP server draft via `phone/mcpUpsert` and refreshes the registry. */
    suspend fun save(draft: MCPServerDraft): HostMcpOperationResult {
        if (!isEngineReady()) {
            _state.update { it.copy(editorWritable = FactState.NO, editorFailure = MCPEditorFailureReason.SAVE_FAILED) }
            return HostMcpOperationResult(false, "本地引擎尚未启动，请启动引擎后再保存 MCP 服务器")
        }
        val existingUrl = draft.id.takeIf(String::isNotBlank)?.let { _state.value.entries[it]?.url }
            ?: draft.name.trim().takeIf(String::isNotBlank)?.let { _state.value.entries[it]?.url }
        val payload = buildMcpUpsertRequest(draft, existingUrl).getOrElse { error ->
            _state.update { it.copy(editorFailure = MCPEditorFailureReason.SAVE_FAILED) }
            return HostMcpOperationResult(false, error.message ?: "MCP 配置校验失败")
        }
        _state.update { it.copy(busy = true, editorFailure = null) }
        return try {
            callRpc("phone/mcpUpsert", payload)
            val refreshed = callRpc("phone/mcpList", JsonObject(emptyMap()))
            _state.value = parseMcpListSnapshot(refreshed, writable = FactState.YES)
            HostMcpOperationResult(true, "已保存 MCP 服务器并刷新连接状态")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _state.update { it.copy(busy = false, editorFailure = MCPEditorFailureReason.SAVE_FAILED) }
            HostMcpOperationResult(
                false,
                failure.message?.substringBefore('\n')?.take(140) ?: "MCP 服务器保存失败",
            )
        }
    }

    /** Removes one MCP server via `phone/mcpRemove` and refreshes the registry. */
    suspend fun remove(serverName: String): HostMcpOperationResult {
        val trimmed = serverName.trim()
        if (trimmed.isEmpty()) {
            return HostMcpOperationResult(false, "未指定要删除的 MCP 服务器")
        }
        if (!isEngineReady()) {
            return HostMcpOperationResult(false, "本地引擎尚未启动，无法删除 MCP 服务器")
        }
        _state.update { it.copy(busy = true, editorFailure = null) }
        return try {
            callRpc(
                "phone/mcpRemove",
                JsonObject(mapOf("request" to JsonObject(mapOf("serverName" to JsonString(trimmed))))),
            )
            val refreshed = callRpc("phone/mcpList", JsonObject(emptyMap()))
            _state.value = parseMcpListSnapshot(refreshed, writable = FactState.YES)
            HostMcpOperationResult(true, "已删除 MCP 服务器：$trimmed")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _state.update { it.copy(busy = false, editorFailure = MCPEditorFailureReason.SAVE_FAILED) }
            HostMcpOperationResult(
                false,
                failure.message?.substringBefore('\n')?.take(140) ?: "MCP 服务器删除失败",
            )
        }
    }
}
