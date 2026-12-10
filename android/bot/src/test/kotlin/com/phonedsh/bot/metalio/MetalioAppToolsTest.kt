// SPDX-License-Identifier: MIT
package com.phonedsh.bot.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.bot.authz.BotApprovalOutcome
import com.phonedsh.bot.authz.BotToolEffectClassifier
import com.phonedsh.bot.devicebot.DeviceBotKey
import com.phonedsh.bot.gateway.BotGatewayPrincipal
import com.phonedsh.bot.mcp.BotAttributionPort
import com.phonedsh.bot.mcp.BotMCPHandler
import com.phonedsh.bot.mcp.BotMCPPrincipal
import com.phonedsh.bot.mcp.BotMCPPrincipalKind
import com.phonedsh.bot.mcp.BotMCPProtocol
import com.phonedsh.bot.mcp.BotMCPToolRuntime
import com.phonedsh.bot.mcp.BotResolvedToolCall
import com.phonedsh.bot.mcp.BotTokenPrincipalPort
import com.phonedsh.bot.mcp.BotToolCatalog
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.wake.BotTurnAuthority
import com.phonedsh.bot.wake.BotTurnOriginKind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetalioAppToolsTest {
    private val sampleElfSha = "2".repeat(64)
    private val pin1 = "sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
    private val pin2 = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val secretToken = "pdsh_secret_token_0123456789ABCDEF!@#\$%"

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir")).canonicalFile
        repeat(5) {
            if (File(dir, "spec/bot/v1/golden/tool-catalog.phone.json").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }

    private class TestRig(
        val host: MetalioAppToolHost,
        val events: MutableList<String>,
        var failNextConnectWith: String? = null,
    )

    private fun makeHost(): TestRig {
        val events = mutableListOf<String>()
        var hostIp: String? = "192.168.4.1"
        var transport = MetalioTransportMode.STOCK
        var rigRef: TestRig? = null
        val apps = listOf(MetalioInstalledApp(name = "hello", sizeBytes = 3_072))
        val host = MetalioAppToolHost(
            deviceKey = { botId -> if (botId == "bot-metalio") DeviceBotKey.METALIO else null },
            connectDevice = { req ->
                val failMsg = rigRef?.failNextConnectWith
                if (failMsg != null) {
                    rigRef?.failNextConnectWith = null
                    return@MetalioAppToolHost MetalioConnectOutcome.Failed("connect_failed", failMsg)
                }
                val h = req.host ?: MetalioAppBinding.DEFAULT_HOTSPOT_HOST
                events += "connect:$h"
                hostIp = h
                transport = MetalioTransportMode.STOCK
                MetalioConnectOutcome.Connected(
                    MetalioDeviceSnapshot(h, true, 16_000_000, 12_000_000, apps, MetalioTransportMode.STOCK),
                )
            },
            buildApp = {
                events += "build"
                MetalioBuildOutcome.Built(
                    MetalioBuildInfo(
                        elfSha256 = sampleElfSha,
                        bytes = 3_072,
                        compileMs = 420,
                        linkMs = 180,
                        totalMs = 600,
                    ),
                )
            },
            listApps = {
                events += "list"
                val h = hostIp ?: return@MetalioAppToolHost MetalioListOutcome.NotConnected
                MetalioListOutcome.Loaded(MetalioDeviceSnapshot(h, true, 16_000_000, 12_000_000, apps, transport))
            },
            lookupBuild = { sha -> if (sha == sampleElfSha) MetalioCachedBuild(sha, 3_072) else null },
            connectedHost = { hostIp },
            installApp = { req ->
                events += "install:${req.name}"
                val h = hostIp ?: return@MetalioAppToolHost MetalioInstallOutcome.NotConnected
                MetalioInstallOutcome.Installed(h, req.name, req.appId, 3_072, 650)
            },
            removeApp = { req ->
                events += "remove:${req.name}"
                val h = hostIp ?: return@MetalioAppToolHost MetalioRemoveOutcome.NotConnected
                MetalioRemoveOutcome.Removed(h, req.name, 3)
            },
        )
        return TestRig(host, events).also { rigRef = it }
    }

    @Test
    fun toolDefinitionsMatchFrozenGoldenCatalog() {
        val file = File(repoRoot(), "spec/bot/v1/golden/tool-catalog.phone.json")
        val root = JsonValue.parse(file.readText(Charsets.UTF_8)) as JsonObject
        val section = root.members["metalioElfApp"] as JsonObject
        val goldenTools = (section.members["tools"] as JsonArray).values
        assertEquals(goldenTools.size, MetalioAppToolDefinitions.all.size)
        for (i in goldenTools.indices) {
            val g = goldenTools[i] as JsonObject
            val def = MetalioAppToolDefinitions.all[i]
            assertEquals((g.members["name"] as JsonString).value, def.name)
            assertEquals((g.members["description"] as JsonString).value, def.description)
            assertEquals(g.members["inputSchema"], def.inputSchema)
        }
    }

    @Test
    fun effectClassifierMatchesFrozenGoldenVectors() {
        val file = File(repoRoot(), "spec/bot/v1/golden/tool-effects.phone.json")
        val root = JsonValue.parse(file.readText(Charsets.UTF_8)) as JsonObject
        val valid = (root.members["valid"] as JsonArray).values
        val vectors = valid.filter { item ->
            val obj = item as JsonObject
            ((obj.members["name"] as? JsonString)?.value ?: "").startsWith("Metalio")
        }
        assertEquals(5, vectors.size)
        for (item in vectors) {
            val vec = item as JsonObject
            val name = (vec.members["name"] as JsonString).value
            val args = vec.members["args"] ?: JsonObject(emptyMap())
            val expected = vec.members["effect"] as JsonObject
            val actual = BotToolEffectClassifier.effect(name, args)
            assertEquals(name, (expected.members["tool"] as JsonString).value, actual.tool)
            assertEquals(name, (expected.members["operation"] as JsonString).value, actual.operation)
            assertEquals(name, (expected.members["resource"] as JsonString).value, actual.resource)
            assertEquals(name, (expected.members["mutability"] as JsonString).value, actual.mutability.wire)
            assertEquals(name, (expected.members["policy"] as JsonString).value, actual.policy.wire)
        }
    }

    @Test
    fun validatorsRejectUnsafeHostsAndNames() {
        assertEquals("192.168.4.1", MetalioAppBinding.normalizeTransferHost("192.168.4.1"))
        assertEquals("192.168.1.50", MetalioAppBinding.normalizeTransferHost("http://192.168.1.50/"))
        assertNull(MetalioAppBinding.normalizeTransferHost("8.8.8.8"))
        assertNull(MetalioAppBinding.normalizeTransferHost("127.0.0.1"))
        assertNull(MetalioAppBinding.normalizeTransferHost("https://192.168.4.1"))
        assertNull(MetalioAppBinding.normalizeTransferHost("example.com"))

        assertTrue(MetalioAppBinding.isValidAppId("pomodoro_v1"))
        assertFalse(MetalioAppBinding.isValidAppId("BadUpper"))
        assertFalse(MetalioAppBinding.isValidAppName("../escape"))
        assertFalse(MetalioAppBinding.isValidAppName("a/b"))
        assertTrue(MetalioAppBinding.isValidAppName("番茄钟"))
        assertTrue(MetalioAppBinding.isValidVersion("1.0.0"))
        assertFalse(MetalioAppBinding.isValidVersion("v1"))
    }

    @Test
    fun mcpHandlerListsToolsOnlyForAllCallersAndBoundMetalioBot() = runBlocking {
        val rig = makeHost()
        val host = rig.host
        val catalog = BotToolCatalog.fromDefinitions(emptyList())
        val tokenPort = object : BotTokenPrincipalPort {
            override suspend fun principalForSessionToken(token: String): BotMCPPrincipal? = null
            override suspend fun principalForSessionId(sessionId: String): BotMCPPrincipal? = when (sessionId) {
                "gb-mt" -> BotMCPPrincipal("bot-metalio", "gb-mt", BotMCPPrincipalKind.CHAT)
                "gb-ot" -> BotMCPPrincipal("bot-other", "gb-ot", BotMCPPrincipalKind.CHAT)
                else -> null
            }
        }
        val attribution = object : BotAttributionPort {
            override suspend fun claim(runtimeId: String, name: String, arguments: JsonValue): BotResolvedToolCall =
                BotResolvedToolCall(BotMCPPrincipal("bot-metalio", "gb-mt", BotMCPPrincipalKind.CHAT), "call-1")
        }
        val runtime = BotMCPToolRuntime(catalogProvider = catalog, attribution = attribution)
        runtime.setMetalioAppTools(host)
        val handler = BotMCPHandler(catalog = catalog, tools = runtime, tokens = tokenPort)

        fun listedNames(headers: Map<String, String>): Set<String> = runBlocking {
            val resp = handler.rpc(BotMCPProtocol.METHOD_TOOLS_LIST, JsonObject(emptyMap()), JsonString("1"), headers)
            val result = resp.members["result"] as JsonObject
            val tools = (result.members["tools"] as JsonArray).values
            tools.mapNotNull { ((it as? JsonObject)?.members?.get("name") as? JsonString)?.value }.toSet()
        }

        val allNames = listedNames(emptyMap())
        assertTrue(MetalioAppToolNames.ALL.all { it in allNames })

        val boundNames = listedNames(mapOf(BotMCPProtocol.CALLER_SESSION_HEADER to "gb-mt"))
        assertTrue(MetalioAppToolNames.ALL.all { it in boundNames })

        val unboundNames = listedNames(mapOf(BotMCPProtocol.CALLER_SESSION_HEADER to "gb-ot"))
        assertTrue(MetalioAppToolNames.ALL.none { it in unboundNames })
    }

    @Test
    fun hostExecutesBuildInstallRemoveAndRejectsUnboundBot() = runBlocking {
        val rig = makeHost()
        val host = rig.host
        val events = rig.events
        val okPrincipal = BotGatewayPrincipal(
            botId = "bot-metalio",
            sessionId = "gb-mt",
            kind = BotSessionKind.CHAT,
            expiresAt = 0L,
            incarnation = "test",
        )
        val badPrincipal = okPrincipal.copy(botId = "bot-other", sessionId = "gb-ot")
        val authority = BotTurnAuthority("rpc-1", null, "gb-mt", BotTurnOriginKind.USER, isUserTurn = true)

        val denied = host.list(JsonObject(emptyMap()), badPrincipal)
        assertTrue(denied.isError)

        val badHost = host.connect(
            JsonObject(linkedMapOf("host" to JsonString("8.8.8.8"))),
            okPrincipal,
        )
        assertTrue(badHost.isError)

        val built = host.build(JsonObject(emptyMap()), okPrincipal)
        assertFalse(built.isError)

        val installed = host.install(
            JsonObject(
                linkedMapOf(
                    "elfSha256" to JsonString(sampleElfSha),
                    "appId" to JsonString("demo_counter"),
                    "name" to JsonString("hello"),
                    "version" to JsonString("1.0.0"),
                ),
            ),
            okPrincipal,
            authority,
        ) { BotApprovalOutcome(ok = true, allowed = true, pending = false, approvalId = "a1") }
        assertFalse(installed.isError)

        val removed = host.remove(
            JsonObject(linkedMapOf("name" to JsonString("hello"))),
            okPrincipal,
            authority,
        ) { BotApprovalOutcome(ok = true, allowed = true, pending = false, approvalId = "a2") }
        assertFalse(removed.isError)

        assertEquals(listOf("build", "install:hello", "list", "remove:hello"), events)
    }

    @Test
    fun sdkHeadersParseFromSingleSourceMetalioSdkJs() {
        val candidates = listOf(
            java.io.File("../../examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
            java.io.File("../examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
            java.io.File("examples/probe-app/FirmwareBuilder/metalio-sdk.js"),
        )
        val sdkFile = candidates.firstOrNull { it.isFile }
        assertTrue("Expected examples/probe-app/FirmwareBuilder/metalio-sdk.js to exist", sdkFile != null)
        val headers = MetalioSdkHeaders.parseFromJs(sdkFile!!.readText(Charsets.UTF_8))
        assertEquals(listOf("app_api.h", "app_util.h", "decimal.h"), headers.keys.toList())
        assertTrue(headers.getValue("app_api.h").contains("typedef struct"))
        assertTrue(headers.getValue("app_api.h").contains("xz_app_api_t"))
        assertTrue(headers.getValue("app_util.h").contains("AppInit"))
        assertTrue(headers.getValue("decimal.h").contains("AppFormatNumber"))
    }
}
