// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.attachments.BotWorkspaceLayout
import com.phonedsh.bot.metalio.MetalioSdkHeaders
import com.phonedsh.bot.session.BotFollowConnection
import com.phonedsh.bot.session.BotSessionTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetalioSdkWorkspaceMaterializerTest {

    private class RecordingImportTransport : BotSessionTransport {
        val methods = mutableListOf<String>()
        var beginTargetDir: String? = null
        var beginEntryName: String? = null
        var beginTotalBytes: Long = 0L
        val written = LinkedHashMap<String, ByteArrayOutputStream>()
        var committed = false

        override fun call(endpoint: String, args: JsonObject): JsonObject {
            methods += endpoint
            val req = (args["request"] as? JsonObject)?.members ?: emptyMap()
            return when (endpoint) {
                "phone/importBegin" -> {
                    beginTargetDir = (req["targetDirectory"] as? JsonString)?.value
                    beginEntryName = (req["entryName"] as? JsonString)?.value
                    beginTotalBytes = (req["totalBytes"] as? JsonNumber)?.asLongOrNull() ?: 0L
                    JsonObject(mapOf("importId" to JsonString("imp-sdk-1")))
                }
                "phone/importWrite" -> {
                    val path = (req["path"] as? JsonString)?.value.orEmpty()
                    val offset = (req["offset"] as? JsonNumber)?.asLongOrNull() ?: 0L
                    val b64 = (req["dataBase64"] as? JsonString)?.value.orEmpty()
                    val bytes = Base64.getDecoder().decode(b64)
                    val out = written.getOrPut(path) { ByteArrayOutputStream() }
                    assertEquals(offset, out.size().toLong())
                    out.write(bytes)
                    JsonObject(mapOf("received" to JsonNumber(out.size().toString())))
                }
                "phone/importCommit" -> {
                    committed = true
                    val abs = "${beginTargetDir}/imports/${beginEntryName}"
                    JsonObject(
                        mapOf(
                            "absolutePath" to JsonString(abs),
                            "workspacePath" to JsonString("imports/${beginEntryName}"),
                            "fileCount" to JsonNumber(written.size.toString()),
                            "totalBytes" to JsonNumber(beginTotalBytes.toString()),
                        ),
                    )
                }
                else -> JsonObject(emptyMap())
            }
        }

        override fun openFollow(): BotFollowConnection = error("unused")
    }

    private fun loadRealSdkHeaders(): Map<String, String> {
        val candidates = listOf(
            File("../../examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
            File("../examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
            File("examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
        )
        val sdkFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected examples/probe-app/FirmwareBuilder/metalio-sdk.js", sdkFile)
        return MetalioSdkHeaders.parseFromJs(sdkFile!!.readText(Charsets.UTF_8))
    }

    @Test
    fun materializesThreeHeadersIntoImportsSdkAndSkipsRepeatImport() = runBlocking {
        val workspaceDir = Files.createTempDirectory("metalio-sdk-ws-test")
        try {
            val headers = loadRealSdkHeaders()
            val transport = RecordingImportTransport()
            val materializer = MetalioSdkWorkspaceMaterializer(
                transport = transport,
                materializedWorkspace = workspaceDir,
                headersProvider = { headers },
            )
            val botId = "bot-metalio-01"
            val expectedRoot = BotWorkspaceLayout.botRoot(botId)

            val first = materializer.ensureMaterialized(botId) { "gb-bot-metalio-01" }
            assertTrue(first)
            assertTrue(transport.committed)
            assertEquals(expectedRoot, transport.beginTargetDir)
            assertEquals("sdk", transport.beginEntryName)
            assertEquals(listOf("app_api.h", "app_util.h", "decimal.h"), transport.written.keys.toList())
            for ((name, expected) in headers) {
                assertEquals(expected, transport.written.getValue(name).toByteArray().toString(Charsets.UTF_8))
            }

            // Second call in same process must be a no-op (never creates sdk-2).
            val callCountAfterFirst = transport.methods.size
            val second = materializer.ensureMaterialized(botId) { "gb-bot-metalio-01" }
            assertTrue(second)
            assertEquals(callCountAfterFirst, transport.methods.size)

            // Cold restart with matching files already materialized on host mirror must issue 0 RPCs.
            val sdkDiskDir = workspaceDir
                .resolve(".dshbot/agents/${BotWorkspaceLayout.safePathComponent(botId)}/imports/sdk")
            Files.createDirectories(sdkDiskDir)
            for ((name, content) in headers) {
                Files.write(sdkDiskDir.resolve(name), content.toByteArray(Charsets.UTF_8))
            }
            val coldTransport = RecordingImportTransport()
            val coldMaterializer = MetalioSdkWorkspaceMaterializer(
                transport = coldTransport,
                materializedWorkspace = workspaceDir,
                headersProvider = { headers },
            )
            assertTrue(coldMaterializer.isAlreadyMaterializedOnDisk(botId, headers))
            assertTrue(coldMaterializer.ensureMaterialized(botId) { error("should not start session") })
            assertTrue(coldTransport.methods.isEmpty())

            // Partial / mismatched disk file must not short-circuit.
            Files.write(sdkDiskDir.resolve("app_api.h"), "/* stale */".toByteArray(Charsets.UTF_8))
            assertFalse(coldMaterializer.isAlreadyMaterializedOnDisk(botId, headers))
        } finally {
            workspaceDir.toFile().deleteRecursively()
        }
    }
}
