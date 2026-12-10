// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.attachments.BotWorkspaceLayout
import com.phonedsh.bot.metalio.MetalioSdkHeaders
import com.phonedsh.bot.session.BotSessionTransport
import com.phonedsh.probe.bot.DshBotSessionTransport
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Materializes the official Metalio C SDK headers (`app_api.h`, `app_util.h`, `decimal.h`)
 * into a `metalio:`-bound Bot's live Worker VFS + WAL at `./imports/sdk/` using the sanctioned
 * `phone/importBegin` -> `phone/importWrite` -> `phone/importCommit` RPC lane.
 *
 * Idempotent: if all three files already exist in the materialized workspace mirror with matching
 * bytes (or were already committed in this process lifetime), no import RPC is issued so
 * `imports/sdk-2` is never created.
 */
internal class MetalioSdkWorkspaceMaterializer(
    private val transport: BotSessionTransport,
    private val materializedWorkspace: Path?,
    private val headersProvider: () -> Map<String, String>,
    private val logger: (String) -> Unit = {},
    private val dataDirectory: String = BotWorkspaceLayout.DEFAULT_BOT_DATA_DIRECTORY,
) {
    private val botLocks = ConcurrentHashMap<String, Mutex>()
    private val completedBots = ConcurrentHashMap.newKeySet<String>()

    suspend fun ensureMaterialized(
        botId: String,
        ensureSession: () -> String,
    ): Boolean = withContext(Dispatchers.IO) {
        val headers = headersProvider()
        if (headers.isEmpty()) return@withContext false

        val lock = botLocks.computeIfAbsent(botId) { Mutex() }
        lock.withLock {
            if (botId in completedBots) {
                return@withLock true
            }
            if (isAlreadyMaterializedOnDisk(botId, headers)) {
                completedBots.add(botId)
                return@withLock true
            }

            val root = BotWorkspaceLayout.botRoot(botId, dataDirectory)
            var sessionId: String? = null
            var importId: String? = null
            fun call(method: String, vararg args: Pair<String, JsonValue>): JsonObject {
                val fields = mapOf(
                    "v" to JsonNumber("1"),
                    "sessionId" to JsonString(checkNotNull(sessionId)),
                ) + args
                return transport.call(method, JsonObject(mapOf("request" to JsonObject(fields))))
            }

            try {
                (transport as? DshBotSessionTransport)?.awaitImportChannel()
                sessionId = ensureSession()

                val encodedFiles = headers.entries.map { (name, content) ->
                    name to content.toByteArray(Charsets.UTF_8)
                }
                val totalBytes = encodedFiles.sumOf { it.second.size.toLong() }
                val manifest = encodedFiles.map { (name, bytes) ->
                    JsonObject(
                        mapOf(
                            "path" to JsonString(name),
                            "size" to JsonNumber(bytes.size.toString()),
                        ),
                    )
                }

                val begin = call(
                    "phone/importBegin",
                    "targetDirectory" to JsonString(root),
                    "entryName" to JsonString(MetalioSdkHeaders.IMPORT_ENTRY_NAME),
                    "directories" to JsonArray(emptyList()),
                    "files" to JsonArray(manifest),
                    "totalBytes" to JsonNumber(totalBytes.toString()),
                )
                val id = (begin["importId"] as? JsonString)?.value?.takeIf { it.isNotEmpty() }
                    ?: error("phone/importBegin returned no importId")
                importId = id

                val chunkSize = 256 * 1024
                for ((name, bytes) in encodedFiles) {
                    var offset = 0
                    while (offset < bytes.size) {
                        currentCoroutineContext().ensureActive()
                        val end = minOf(offset + chunkSize, bytes.size)
                        val chunk = bytes.copyOfRange(offset, end)
                        val response = call(
                            "phone/importWrite",
                            "importId" to JsonString(id),
                            "path" to JsonString(name),
                            "offset" to JsonNumber(offset.toString()),
                            "dataBase64" to JsonString(Base64.getEncoder().encodeToString(chunk)),
                        )
                        offset = end
                        val received = (response["received"] as? JsonNumber)?.asLongOrNull()
                        check(received == offset.toLong()) {
                            "phone/importWrite short ack for $name: expected $offset got $received"
                        }
                    }
                }

                currentCoroutineContext().ensureActive()
                val commit = call("phone/importCommit", "importId" to JsonString(id))
                val committedDir = (commit["absolutePath"] as? JsonString)?.value.orEmpty()
                importId = null
                completedBots.add(botId)
                logger("MetalioSdkWorkspaceMaterializer: materialized ${encodedFiles.size} headers into $committedDir")
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                logger("MetalioSdkWorkspaceMaterializer: failed for $botId: ${err.javaClass.simpleName}: ${err.message}")
                false
            } finally {
                importId?.let { id ->
                    runCatching { call("phone/importAbort", "importId" to JsonString(id)) }
                }
            }
        }
    }

    internal fun isAlreadyMaterializedOnDisk(
        botId: String,
        headers: Map<String, String>,
    ): Boolean {
        val workspace = materializedWorkspace ?: return false
        val relBotRoot = BotWorkspaceLayout.botRoot(botId, dataDirectory)
            .removePrefix("/dsh/workspace")
            .trimStart('/')
        val sdkDir = workspace.resolve(relBotRoot).resolve(MetalioSdkHeaders.WORKSPACE_SUBDIR)
        if (!Files.isDirectory(sdkDir)) return false
        for ((name, expectedText) in headers) {
            val file = sdkDir.resolve(name)
            if (!Files.isRegularFile(file)) return false
            val expectedBytes = expectedText.toByteArray(Charsets.UTF_8)
            val actualBytes = runCatching { Files.readAllBytes(file) }.getOrNull() ?: return false
            if (!actualBytes.contentEquals(expectedBytes)) return false
        }
        return true
    }
}
