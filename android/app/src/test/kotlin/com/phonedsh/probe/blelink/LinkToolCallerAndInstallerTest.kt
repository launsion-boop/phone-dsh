// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.bot.deviceapp.DeviceAppFileEntry
import com.phonedsh.bot.deviceapp.DeviceAppRules
import com.phonedsh.bot.deviceapp.DeviceAppTools
import com.phonedsh.domain.connector.ble.BleLinkCodec
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security & protocol tests for [AndroidLinkClient], [LinkToolJournal],
 * [LinkToolCaller], and [DeviceAppInstaller]:
 * - GAP-16: `pdsh.task.*` rejected BEFORE journal and radio; stripped from `tools/list`.
 * - Host-only: Agent calls to 7 mutating `app.*` rejected BEFORE journal and radio.
 * - Busy rejected BEFORE journal write.
 * - Duplicate idempotency key is query-only (never replays COMMIT).
 * - Adaptive chunking 512 -> 256 -> 128 on lost `app.put`, `app.commit` verified via `app.info`,
 *   `no_space` + memory -> `no_memory`, staging intents pruned while `app.commit` survives.
 */
class LinkToolCallerAndInstallerTest {
    private fun tempDir(): File = Files.createTempDirectory("pdsh-link-test").toFile()

    private class FakeStorePort(
        var busy: Boolean = false,
    ) : LinkToolStorePort {
        var nextToken = 1L
        val authorizedCalls = ArrayList<Pair<String, Boolean>>()
        val invokedNames = ArrayList<String>()
        val queriedIds = ArrayList<UUID>()
        var nextInvokeReply: (() -> JsonValue?) = { JsonObject(mapOf("status" to JsonString("completed"))) }
        var nextQueryReply: (() -> JsonValue?) = { JsonObject(mapOf("status" to JsonString("completed"))) }

        override suspend fun admitLink(deviceId: String, origin: LinkCallOrigin): LinkAdmission {
            if (busy) throw LinkBusy()
            return LinkAdmission(deviceId, origin, nextToken++)
        }

        override suspend fun releaseLink(admission: LinkAdmission) = Unit

        override suspend fun authorizeLink(
            deviceId: String,
            name: String,
            arguments: JsonValue?,
            userApprovedDeviceApp: Boolean,
        ) {
            authorizedCalls.add(name to userApprovedDeviceApp)
        }

        override suspend fun invokeAdmittedLink(
            admission: LinkAdmission,
            requestId: UUID,
            name: String,
            arguments: JsonValue,
            wireKey: String,
        ): JsonValue? {
            invokedNames.add(name)
            return nextInvokeReply()
        }

        override suspend fun queryAdmittedLink(admission: LinkAdmission, requestId: UUID): JsonValue? {
            queriedIds.add(requestId)
            return nextQueryReply()
        }
    }

    @Test
    fun gap16HostOnlyAndBusyRejectBeforeJournalAndRadio() = runBlocking {
        val dir = tempDir()
        val journal = LinkToolJournal(dir)
        val store = FakeStorePort()

        // GAP-16: all plaintext pdsh.task.* tools rejected BEFORE journal write or authorize/radio.
        for (taskTool in listOf("pdsh.task.next", "pdsh.task.accept", "pdsh.task.complete", "pdsh.task.fail")) {
            val res = runCatching {
                LinkToolCaller.call("dev-1", taskTool, JsonObject(emptyMap()), "k-$taskTool", LinkCallOrigin.AGENT, store, journal)
            }
            assertTrue("$taskTool must fail with LinkUnsupportedTask", res.exceptionOrNull() is LinkUnsupportedTask)
        }

        // Agent-origin mutating app.* rejected with LinkHostOnly BEFORE journal write.
        for (tool in DeviceAppTools.hostOnly) {
            val res = runCatching {
                LinkToolCaller.call("dev-1", tool, JsonObject(emptyMap()), "k-$tool", LinkCallOrigin.AGENT, store, journal)
            }
            assertTrue("$tool must fail with LinkHostOnly", res.exceptionOrNull() is LinkHostOnly)
        }

        // Busy rejected BEFORE journal write.
        store.busy = true
        val busyRes = runCatching {
            LinkToolCaller.call("dev-1", "light.set", JsonObject(emptyMap()), "k-busy", LinkCallOrigin.USER, store, journal)
        }
        assertTrue(busyRes.exceptionOrNull() is LinkBusy)

        // Zero journal files written, zero radio calls, zero authorizations!
        assertEquals(0, dir.listFiles()?.size ?: 0)
        assertEquals(0, store.authorizedCalls.size)
        assertEquals(0, store.invokedNames.size)

        // User-origin waives Settings grant ONLY for 8 device-app-v1 tools (NOT for light.set).
        store.busy = false
        LinkToolCaller.call("dev-1", DeviceAppTools.RUN, JsonObject(emptyMap()), "k-user-run", LinkCallOrigin.USER, store, journal)
        LinkToolCaller.call("dev-1", "light.set", JsonObject(emptyMap()), "k-user-light", LinkCallOrigin.USER, store, journal)
        LinkToolCaller.call("dev-1", DeviceAppTools.INFO, JsonObject(emptyMap()), "k-agent-info", LinkCallOrigin.AGENT, store, journal)
        assertEquals(
            listOf(
                DeviceAppTools.RUN to true,
                "light.set" to false,
                DeviceAppTools.INFO to false,
            ),
            store.authorizedCalls,
        )
    }

    @Test
    fun duplicateIdempotencyKeyQueriesOnlyAndNeverReplaysCommit() = runBlocking {
        val dir = tempDir()
        val journal = LinkToolJournal(dir)
        val store = FakeStorePort()
        val args = JsonObject(mapOf("on" to JsonBool(true)))

        // First call returns OutcomeUnknown on transport error (preserving requestId).
        store.nextInvokeReply = { throw LinkFailure("link dropped after commit") }
        val first = LinkToolCaller.call("dev-1", "light.set", args, "idem-1", LinkCallOrigin.USER, store, journal)
        assertTrue(first is LinkCallOutcome.OutcomeUnknown)
        val reqId = (first as LinkCallOutcome.OutcomeUnknown).requestId
        assertEquals(1, store.invokedNames.size)
        assertEquals(0, store.queriedIds.size)

        // Repeating the same idempotencyKey MUST query ONLY (never call invokeAdmittedLink again).
        val second = LinkToolCaller.call("dev-1", "light.set", args, "idem-1", LinkCallOrigin.USER, store, journal)
        assertTrue(second is LinkCallOutcome.Completed)
        assertEquals(1, store.invokedNames.size)
        assertEquals(listOf(reqId), store.queriedIds)

        // Reusing the same idempotencyKey with conflicting args fails.
        val conflict = runCatching {
            LinkToolCaller.call("dev-1", "light.set", JsonObject(mapOf("on" to JsonBool(false))), "idem-1", LinkCallOrigin.USER, store, journal)
        }
        assertTrue(conflict.isFailure)
    }

    @Test
    fun clientStripsTaskToolsAndNeverRetriesCommitOnConflict() = runBlocking {
        val sentOpcodes = ArrayList<Int>()
        val transport = object : AndroidLinkTransport {
            override val peer = BleLinkCodec.Peer(version = 0x0102, capabilities = 1L shl 20, bootId = 99L, supportsTools = true)
            override val isConnected = true
            override suspend fun exchange(opcode: Int, body: ByteArray): ByteArray {
                sentOpcodes.add(opcode)
                return when (opcode) {
                    AndroidLinkClient.OPCODE_UPLOAD -> {
                        val total = AndroidLinkClient.u16(body, 16)
                        val offset = AndroidLinkClient.u16(body, 18)
                        val chunkLen = body.size - 24
                        val next = offset + chunkLen
                        byteArrayOf(0, (next and 0xFF).toByte(), ((next ushr 8) and 0xFF).toByte())
                    }
                    AndroidLinkClient.OPCODE_COMMIT -> byteArrayOf(AndroidLinkClient.STATUS_CONFLICT.toByte())
                    else -> error("unexpected opcode $opcode")
                }
            }
        }
        val client = AndroidLinkClient(transport, sleepMillis = {})

        // GAP-16: parseToolsListReply strips pdsh.task.* even if device advertises them.
        val toolsReply = JsonValue.parse(
            """{"device_id":"d1","boot_id":99,"tools":[{"name":"light.set"},{"name":"pdsh.task.next"}]}""",
        )
        val inv = client.parseToolsListReply(toolsReply)
        assertEquals(listOf("light.set"), inv.tools.map { (it["name"] as JsonString).value })

        // COMMIT conflict (5) -> throws outcome_unknown LinkFailure and sends COMMIT strictly ONCE.
        val res = runCatching {
            client.invoke(UUID.randomUUID(), "light.set", JsonObject(mapOf("on" to JsonBool(true))), "a".repeat(64))
        }
        assertTrue(res.exceptionOrNull() is LinkFailure)
        assertTrue(res.exceptionOrNull()!!.message!!.contains("outcome_unknown"))
        assertEquals(1, sentOpcodes.count { it == AndroidLinkClient.OPCODE_COMMIT })
    }

    @Test
    fun installerAdaptsChunkSizeVerifiesLostCommitAndPrunesOnlyStaging() = runBlocking {
        val mainContent = "import keys\n#" + "x".repeat(700) + "\nkeys.get(1)\n"
        val appJson = """{"name":"timer","title":"计时器","version":1,"perms":[]}"""
        val files = listOf(
            DeviceAppBinaryFile("app.json", appJson.toByteArray(Charsets.UTF_8)),
            DeviceAppBinaryFile("main.py", mainContent.toByteArray(Charsets.UTF_8)),
        )
        val digest = DeviceAppRules.manifestDigest(files.map { DeviceAppFileEntry(it.path, it.bytes.size, it.sha256) })
        val bundle = DeviceAppBundle("timer", files, digest)

        val dir = tempDir()
        val journal = LinkToolJournal(dir)
        val putSizes = ArrayList<Int>()
        var putCalls = 0
        var commitCalls = 0
        val offsets = HashMap<String, Int>()
        val prunedKeys = ArrayList<String>()

        val installer = DeviceAppInstaller(
            pruneStaging = { keys ->
                prunedKeys.addAll(keys)
                journal.removeStagingIntents(keys)
            },
            callTool = { name, args, key ->
                val prepared = journal.prepare(key, "dev-1", name, args)
                val obj = args as JsonObject
                when (name) {
                    DeviceAppTools.BEGIN -> LinkCallOutcome.Completed(
                        prepared.intent.requestId,
                        JsonValue.parse(
                            """{"status":"completed","result":{"ok":true,"session":"0123abcd","chunk_max":2048,"next":{"app.json":${offsets["app.json"] ?: 0},"main.py":${offsets["main.py"] ?: 0}}}}""",
                        ),
                    )
                    DeviceAppTools.PUT -> {
                        putCalls++
                        val path = (obj["path"] as JsonString).value
                        val offset = (obj["offset"] as JsonNumber).asLongOrNull()!!.toInt()
                        val data = Base64.getDecoder().decode((obj["data"] as JsonString).value)
                        putSizes.add(data.size)
                        if (putCalls == 2) {
                            // Drop first main.py chunk (512B) -> must halve to 256B and resume via app.begin!
                            LinkCallOutcome.OutcomeUnknown(prepared.intent.requestId, "radio drop")
                        } else {
                            val next = offset + data.size
                            offsets[path] = next
                            LinkCallOutcome.Completed(
                                prepared.intent.requestId,
                                JsonValue.parse("""{"status":"completed","result":{"ok":true,"next_offset":$next}}"""),
                            )
                        }
                    }
                    DeviceAppTools.COMMIT -> {
                        commitCalls++
                        // Lost commit reply -> installer MUST NOT resend commit, MUST confirm via app.info!
                        LinkCallOutcome.OutcomeUnknown(prepared.intent.requestId, "disconnect after commit")
                    }
                    DeviceAppTools.INFO -> LinkCallOutcome.Completed(
                        prepared.intent.requestId,
                        JsonValue.parse(
                            """{"status":"completed","result":{"ok":true,"apps":[{"name":"timer","digest":"$digest"}]}}""",
                        ),
                    )
                    else -> error("unexpected tool $name")
                }
            },
        )

        val result = installer.install(bundle)
        assertEquals("timer", result.name)
        assertEquals(digest, result.digest)
        assertEquals(1, result.resumes)
        assertTrue(result.confirmedByInfo)
        assertEquals("app.commit must NEVER be sent twice", 1, commitCalls)
        // First main.py put attempted 512B (dropped), resumed chunk halved to 256B.
        assertTrue("expected 512 followed by 256 in $putSizes", putSizes.contains(512) && putSizes.contains(256))
        // Staging intents pruned, durable app.commit & app.info intents preserved in journal!
        assertTrue(prunedKeys.isNotEmpty())
        val remainingIntents = dir.listFiles()?.filter { it.name.endsWith(".json") }.orEmpty()
            .map { (JsonValue.parse(it.readText()) as JsonObject)["name"] as JsonString }
            .map { it.value }
        assertFalse(remainingIntents.any { it in DeviceAppTools.staging })
        assertTrue(DeviceAppTools.COMMIT in remainingIntents)

        // Verify no_space + memory maps to no_memory.
        assertEquals("no_memory", DeviceAppInstaller.refusalCode("no_space", "Out of Memory during compile"))
        assertEquals("no_space", DeviceAppInstaller.refusalCode("no_space", "flash full"))
    }
}
