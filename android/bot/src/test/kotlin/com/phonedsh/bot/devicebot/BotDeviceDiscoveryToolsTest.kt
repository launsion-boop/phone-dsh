// SPDX-License-Identifier: MIT
package com.phonedsh.bot.devicebot

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.authz.BotToolEffectClassifier
import com.phonedsh.bot.authz.BotToolMutability
import com.phonedsh.bot.authz.BotToolPolicy
import com.phonedsh.bot.gateway.BotToolNames
import com.phonedsh.bot.mcp.BotAttributionPort
import com.phonedsh.bot.mcp.BotMCPEvent
import com.phonedsh.bot.mcp.BotMCPEventSink
import com.phonedsh.bot.mcp.BotMCPHandler
import com.phonedsh.bot.mcp.BotMCPPrincipal
import com.phonedsh.bot.mcp.BotMCPPrincipalKind
import com.phonedsh.bot.mcp.BotMCPToolRuntime
import com.phonedsh.bot.mcp.BotResolvedToolCall
import com.phonedsh.bot.mcp.BotTokenPrincipalPort
import com.phonedsh.bot.mcp.BotToolCatalog
import com.phonedsh.bot.mcp.MCPTestSupport
import com.phonedsh.bot.projection.BotProjectionEvent
import com.phonedsh.bot.projection.BotProjectionOrigin.*
import com.phonedsh.bot.projection.BotSessionLogProjector
import com.phonedsh.bot.projection.BotSessionLogRecord
import com.phonedsh.bot.rows.BotDisplayContract
import com.phonedsh.bot.rows.BotDisplayProfile
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotWidgetCardType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class BotDeviceDiscoveryToolsTest {
    private class StubAttribution(
        private val principal: BotMCPPrincipal,
        private val isUserTurn: Boolean = true,
        private val hiddenTurn: Boolean = false,
    ) : BotAttributionPort {
        override suspend fun claim(
            runtimeId: String,
            name: String,
            arguments: JsonValue,
        ): BotResolvedToolCall = BotResolvedToolCall(
            principal = principal,
            callId = "call-1",
            isUserTurn = isUserTurn,
            hiddenTurn = hiddenTurn,
        )
    }

    private class RecordingEvents : BotMCPEventSink {
        val events = ArrayList<BotMCPEvent>()
        override suspend fun append(event: BotMCPEvent) {
            events += event
        }
    }

    private fun chatPrincipal(botId: String = "main", sessionId: String = "sess-1") =
        BotMCPPrincipal(botId = botId, sessionId = sessionId, kind = BotMCPPrincipalKind.CHAT)

    @Test
    fun registrationAndP0InvariantsStayIntact() {
        assertTrue(
            "DiscoverDevices must be in BotToolNames.DEFAULT_KNOWN",
            BotDeviceDiscoveryToolNames.DISCOVER_DEVICES in BotToolNames.DEFAULT_KNOWN,
        )
        assertFalse(BotToolCatalog.P0_NAMES.contains("DiscoverDevices"))
        assertFalse(BotToolCatalog.isRegistered("DiscoverDevices"))
        assertEquals("device_connect", BotWidgetCardType.DEVICE_CONNECT.wire)
        assertFalse(BotWidgetCardType.DEVICE_CONNECT.isPhoneP0)
        assertFalse(BotWidgetCardType.DEVICE_CONNECT in BotWidgetCardType.P1_CARD_TYPES)
    }

    @Test
    fun effectClassifierMarksDiscoverDevicesReadAuto() {
        val effect = BotToolEffectClassifier.effect("mcp__phone__DiscoverDevices")
        assertEquals("device.discovery.read", effect.operation)
        assertEquals("device:discovery", effect.resource)
        assertEquals(BotToolMutability.READ, effect.mutability)
        assertEquals(BotToolPolicy.AUTO, effect.policy)
        assertTrue(effect.known)
        assertTrue(effect.isMcp)
    }

    @Test
    fun displayContractProjectsDeviceConnectCard() {
        val withCandidates = BotDisplayContract.project(
            mapOf(
                "kind" to JsonString("card"),
                "cardType" to JsonString("device_connect"),
                "candidates" to JsonArray(listOf(BotJson.objectOf("id" to JsonString("tv:1")))),
            ),
            BotDisplayProfile.PHONE_P0,
        )
        assertEquals("device-connect-card", withCandidates.surface)
        assertEquals("widget", withCandidates.wire.type)
        assertTrue(withCandidates.renderable)

        val withTroubleshootingOnly = BotDisplayContract.project(
            mapOf(
                "kind" to JsonString("card"),
                "cardType" to JsonString("device_connect"),
                "connected" to JsonArray(emptyList()),
                "candidates" to JsonArray(emptyList()),
                "troubleshooting" to JsonArray(listOf(BotJson.objectOf("code" to JsonString("same_wifi")))),
            ),
            BotDisplayProfile.PHONE_P0,
        )
        assertEquals("device-connect-card", withTroubleshootingOnly.surface)
        assertTrue(withTroubleshootingOnly.renderable)

        val empty = BotDisplayContract.project(
            mapOf(
                "kind" to JsonString("card"),
                "cardType" to JsonString("device_connect"),
                "connected" to JsonArray(emptyList()),
                "candidates" to JsonArray(emptyList()),
            ),
            BotDisplayProfile.PHONE_P0,
        )
        assertFalse(empty.renderable)
    }

    @Test
    fun liveScanMergesConnectedAndPreservesMultiTvCandidates() = runBlocking {
        val scanCalls = AtomicInteger(0)
        val events = RecordingEvents()
        val runtime = BotMCPToolRuntime(
            catalogProvider = MCPTestSupport.catalog(),
            attribution = StubAttribution(chatPrincipal()),
            events = events,
        )
        runtime.setDeviceDiscoveryTools(object : BotDeviceDiscoveryHost {
            override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot {
                scanCalls.incrementAndGet()
                return BotDeviceDiscoverySnapshot(
                    connected = listOf(
                        BotConnectedDeviceItem(
                            id = "adb:tv:192.168.1.20",
                            name = "客厅电视",
                            category = "tv",
                            transport = "adb",
                            botId = "bot-tv-living",
                            online = true,
                            endpoint = "192.168.1.20:5555",
                        ),
                    ),
                    candidates = listOf(
                        // Duplicate of online connected TV should be deduplicated out of candidates
                        BotCandidateDeviceItem(
                            id = "tv:192.168.1.20:5555",
                            name = "客厅电视",
                            category = "tv",
                            transport = "adb",
                            address = "192.168.1.20",
                            port = 5555,
                            connectable = true,
                        ),
                        // Two distinct unbound TVs must BOTH remain in candidates (never collapsed)
                        BotCandidateDeviceItem(
                            id = "tv:192.168.1.35:5555",
                            name = "卧室电视",
                            category = "tv",
                            transport = "adb",
                            address = "192.168.1.35",
                            port = 5555,
                            connectable = true,
                        ),
                        BotCandidateDeviceItem(
                            id = "tv:192.168.1.48:5555",
                            name = "书房电视",
                            category = "tv",
                            transport = "adb",
                            address = "192.168.1.48",
                            port = 5555,
                            connectable = true,
                        ),
                    ),
                )
            }
        })

        val result = runtime.execute(
            "DiscoverDevices",
            BotJson.objectOf(
                "query" to JsonString("卧室电视"),
                "categories" to JsonArray(listOf(JsonString("tv"), JsonString("ble"))),
                "timeout_ms" to JsonNumber("3000"),
            ),
        )

        assertFalse(result.isError)
        assertEquals(1, scanCalls.get())
        assertEquals(BotDeviceConnectCardBuilder.DISCOVER_DEVICES_TEXT, result.text())
        assertTrue(runtime.isTextSuppressed("sess-1"))

        assertEquals(2, events.events.size)
        val presented = events.events.first { it.type == "card.presented" }
        val fallback = events.events.first { it.type == "ui.send_to_user" }
        val data = (presented.data as JsonObject).members
        val cardId = (data["id"] as JsonString).value
        assertEquals("device_connect", (data["cardType"] as JsonString).value)
        val fallbackText = (data["fallbackText"] as JsonString).value
        assertTrue(fallbackText.isNotEmpty())
        val fallbackData = (fallback.data as JsonObject).members
        assertEquals("fallback-$cardId", (fallbackData["id"] as JsonString).value)
        assertEquals(cardId, (fallbackData["fallbackForCardID"] as JsonString).value)
        assertEquals(fallbackText, (fallbackData["text"] as JsonString).value)
        val connected = (data["connected"] as JsonArray).values
        val candidates = (data["candidates"] as JsonArray).values
        assertEquals(1, connected.size)
        assertEquals(2, candidates.size)
        // Query ranking lifts "卧室电视" to index 0 without dropping "书房电视"
        assertEquals("卧室电视", ((candidates[0] as JsonObject).members["name"] as JsonString).value)
        assertEquals("书房电视", ((candidates[1] as JsonObject).members["name"] as JsonString).value)
        assertNull(data["troubleshooting"])
    }

    @Test
    fun emptyScanEmitsCompactTroubleshootingFilteredToScannedCategories() = runBlocking {
        val events = RecordingEvents()
        val runtime = BotMCPToolRuntime(
            catalogProvider = MCPTestSupport.catalog(),
            attribution = StubAttribution(chatPrincipal()),
            events = events,
        )
        runtime.setDeviceDiscoveryTools(object : BotDeviceDiscoveryHost {
            override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot =
                BotDeviceDiscoverySnapshot(connected = emptyList(), candidates = emptyList())
        })

        val bleOnly = runtime.execute(
            "DiscoverDevices",
            BotJson.objectOf("categories" to JsonArray(listOf(JsonString("ble")))),
        )
        assertFalse(bleOnly.isError)
        val bleCard = ((bleOnly.structuredContent as JsonObject).members["card"] as JsonObject).members
        val bleTrouble = (bleCard["troubleshooting"] as JsonArray).values
        assertTrue(bleTrouble.isNotEmpty())
        assertTrue(bleTrouble.all { ((it as JsonObject).members["label"] as JsonString).value.length <= 32 })
        assertTrue(bleTrouble.none { ((it as JsonObject).members["action"] as? JsonString)?.value == "open_manual_adb" })

        val tvOnly = runtime.execute(
            "DiscoverDevices",
            BotJson.objectOf("categories" to JsonArray(listOf(JsonString("tv")))),
        )
        assertFalse(tvOnly.isError)
        val tvCard = ((tvOnly.structuredContent as JsonObject).members["card"] as JsonObject).members
        val tvTrouble = (tvCard["troubleshooting"] as JsonArray).values
        assertTrue(tvTrouble.any { ((it as JsonObject).members["action"] as? JsonString)?.value == "open_manual_adb" })
    }

    @Test
    fun nonChatAndHiddenPrincipalsFailClosedWithPermissionDenied() = runBlocking {
        val scanCalls = AtomicInteger(0)
        val host = object : BotDeviceDiscoveryHost {
            override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot {
                scanCalls.incrementAndGet()
                return BotDeviceDiscoverySnapshot()
            }
        }
        val deniedCases = listOf(
            StubAttribution(BotMCPPrincipal("main", "s-task", BotMCPPrincipalKind.TASK)),
            StubAttribution(BotMCPPrincipal("main", "s-routine", BotMCPPrincipalKind.ROUTINE)),
            StubAttribution(BotMCPPrincipal("main", "s-verifier", BotMCPPrincipalKind.VERIFIER)),
            StubAttribution(chatPrincipal("main", "s-hidden"), isUserTurn = true, hiddenTurn = true),
            StubAttribution(chatPrincipal("main", "s-nonuser"), isUserTurn = false, hiddenTurn = false),
        )
        for (attr in deniedCases) {
            val runtime = BotMCPToolRuntime(
                catalogProvider = MCPTestSupport.catalog(),
                attribution = attr,
            )
            runtime.setDeviceDiscoveryTools(host)
            val result = runtime.execute("DiscoverDevices", JsonObject(emptyMap()))
            assertTrue(result.isError)
            val errCode = (((result.structuredContent as JsonObject).members["error"] as JsonObject)
                .members["code"] as JsonString).value
            assertEquals("permission_denied", errCode)
        }
        assertEquals(0, scanCalls.get())
    }

    @Test
    fun invalidArgumentsAreRejectedWithoutRunningScan() = runBlocking {
        val scanCalls = AtomicInteger(0)
        val runtime = BotMCPToolRuntime(
            catalogProvider = MCPTestSupport.catalog(),
            attribution = StubAttribution(chatPrincipal()),
        )
        runtime.setDeviceDiscoveryTools(object : BotDeviceDiscoveryHost {
            override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot {
                scanCalls.incrementAndGet()
                return BotDeviceDiscoverySnapshot()
            }
        })

        val badCat = runtime.execute(
            "DiscoverDevices",
            BotJson.objectOf("categories" to JsonArray(listOf(JsonString("zigbee")))),
        )
        assertTrue(badCat.isError)
        assertEquals(
            "invalid_arguments",
            (((badCat.structuredContent as JsonObject).members["error"] as JsonObject).members["code"] as JsonString).value,
        )

        val badTimeout = runtime.execute(
            "DiscoverDevices",
            BotJson.objectOf("timeout_ms" to JsonNumber("200")),
        )
        assertTrue(badTimeout.isError)
        assertEquals(
            "invalid_arguments",
            (((badTimeout.structuredContent as JsonObject).members["error"] as JsonObject).members["code"] as JsonString).value,
        )
        assertEquals(0, scanCalls.get())
    }

    @Test
    fun mcpHandlerAdvertisesDiscoverDevicesForChatAndHidesForTask() = runBlocking {
        val runtime = BotMCPToolRuntime(
            catalogProvider = MCPTestSupport.catalog(),
            attribution = StubAttribution(chatPrincipal()),
        )
        runtime.setDeviceDiscoveryTools(object : BotDeviceDiscoveryHost {
            override suspend fun discover(request: BotDeviceDiscoveryRequest) = BotDeviceDiscoverySnapshot()
        })
        val tokens = object : BotTokenPrincipalPort {
            override suspend fun principalForSessionToken(token: String): BotMCPPrincipal? = null
            override suspend fun principalForSessionId(sessionId: String): BotMCPPrincipal? = when (sessionId) {
                "sess-chat" -> chatPrincipal("main", "sess-chat")
                "sess-task" -> BotMCPPrincipal("main", "sess-task", BotMCPPrincipalKind.TASK)
                else -> null
            }
        }
        val handler = BotMCPHandler(MCPTestSupport.catalog(), runtime, tokens)

        val allList = handler.rpc("tools/list", id = JsonNumber("1"))
        val allNames = (((allList.members["result"] as JsonObject).members["tools"] as JsonArray).values)
            .mapNotNull { ((it as? JsonObject)?.members?.get("name") as? JsonString)?.value }
        assertTrue("DiscoverDevices" in allNames)

        val chatList = handler.rpc("tools/list", id = JsonNumber("2"), headers = mapOf("x-pdsh-bot-session" to "sess-chat"))
        val chatNames = (((chatList.members["result"] as JsonObject).members["tools"] as JsonArray).values)
            .mapNotNull { ((it as? JsonObject)?.members?.get("name") as? JsonString)?.value }
        assertTrue("DiscoverDevices" in chatNames)

        val taskList = handler.rpc("tools/list", id = JsonNumber("3"), headers = mapOf("x-pdsh-bot-session" to "sess-task"))
        val taskNames = (((taskList.members["result"] as JsonObject).members["tools"] as JsonArray).values)
            .mapNotNull { ((it as? JsonObject)?.members?.get("name") as? JsonString)?.value }
        assertFalse("DiscoverDevices" in taskNames)
    }

    @Test
    fun sessionLogProjectorProjectsDeviceConnectCardAndSuppressesTrailingAssistantText() {
        val projector = BotSessionLogProjector()
        val card = BotDeviceConnectCardBuilder.buildCard(
            BotDeviceDiscoveryRequest(categories = listOf("tv")),
            BotDeviceDiscoverySnapshot(),
        )
        val uiEvent = BotProjectionEvent(
            eventId = "ev-card-1",
            commitSeq = 10L,
            time = 2_000L,
            type = "card.presented",
            principalBotId = "main",
            principalSessionId = "sess-1",
            turnId = null,
            runId = null,
            origin = Local("mcp"),
            data = BotJson.objectOf(
                "id" to JsonString("card-dev-1"),
                "card" to card,
                "tool" to JsonString("DiscoverDevices"),
            ),
        )
        val dshRecords = listOf(
            BotSessionLogRecord(
                seq = 1L,
                time = 1_000L,
                type = "tool/call",
                data = mapOf("name" to JsonString("mcp__phone__DiscoverDevices"), "callId" to JsonString("c1")),
            ),
            BotSessionLogRecord(
                seq = 2L,
                time = 1_500L,
                type = "tool/result",
                data = mapOf(
                    "callId" to JsonString("c1"),
                    "message" to BotJson.objectOf(
                        "toolCallId" to JsonString("c1"),
                        "content" to JsonArray(listOf(BotJson.objectOf(
                            "type" to JsonString("text"),
                            "text" to JsonString(BotDeviceConnectCardBuilder.DISCOVER_DEVICES_TEXT),
                        ))),
                    ),
                ),
            ),
            BotSessionLogRecord(
                seq = 3L,
                time = 1_800L,
                type = "assistant/message",
                data = mapOf(
                    "message" to BotJson.objectOf(
                        "content" to JsonArray(listOf(BotJson.objectOf(
                            "type" to JsonString("text"),
                            "text" to JsonString("冗余说明"),
                        ))),
                    ),
                ),
            ),
        )
        val snap = projector.project(
            botID = "main",
            sessionID = "sess-1",
            sessionEvents = dshRecords,
            uiEvents = listOf(uiEvent),
        )
        val cardRow = snap.rows.firstOrNull { it.id == "card-dev-1" }
        assertNotNull(cardRow)
        assertEquals(BotRowBodyType.WIDGET, cardRow!!.body.type)
        assertEquals(BotWidgetCardType.DEVICE_CONNECT, cardRow.body.cardType)
        // Rollback-safe render-only suppression: trailing text stays durable with suppressedByCardType.
        val trailing = snap.rows.filter { it.body.type == BotRowBodyType.TEXT && it.role == "assistant" }
        assertEquals(1, trailing.size)
        assertEquals(
            "device_connect",
            (trailing.single().body["suppressedByCardType"] as? JsonString)?.value,
        )
    }

    @Test
    fun injectedRuntimeContextUserMessageDoesNotResetAwaitingCardSuppression() {
        val projector = BotSessionLogProjector()
        val card = BotDeviceConnectCardBuilder.buildCard(
            BotDeviceDiscoveryRequest(categories = listOf("tv", "ble")),
            BotDeviceDiscoverySnapshot(),
        )
        val uiEvent = BotProjectionEvent(
            eventId = "ev-card-ctx-1",
            commitSeq = 10L,
            time = 2_000L,
            type = "card.presented",
            principalBotId = "main",
            principalSessionId = "sess-1",
            turnId = null,
            runId = null,
            origin = Local("mcp"),
            data = BotJson.objectOf(
                "id" to JsonString("card-dev-ctx-1"),
                "card" to card,
                "tool" to JsonString("DiscoverDevices"),
            ),
        )
        val dshRecords = listOf(
            BotSessionLogRecord(
                seq = 1L,
                time = 1_000L,
                type = "tool/call",
                data = mapOf("name" to JsonString("mcp__phone__DiscoverDevices"), "callId" to JsonString("c1")),
            ),
            BotSessionLogRecord(
                seq = 2L,
                time = 1_500L,
                type = "tool/result",
                data = mapOf(
                    "callId" to JsonString("c1"),
                    "message" to BotJson.objectOf(
                        "toolCallId" to JsonString("c1"),
                        "content" to JsonArray(listOf(BotJson.objectOf(
                            "type" to JsonString("text"),
                            "text" to JsonString(BotDeviceConnectCardBuilder.DISCOVER_DEVICES_TEXT),
                        ))),
                    ),
                ),
            ),
            // DSH injects a synthetic `Current runtime context.` user/message before the model's final step.
            BotSessionLogRecord(
                seq = 3L,
                time = 1_600L,
                type = "user/message",
                data = mapOf(
                    "role" to JsonString("user"),
                    "content" to JsonArray(listOf(BotJson.objectOf(
                        "type" to JsonString("text"),
                        "text" to JsonString("Current runtime context. This snapshot supersedes earlier runtime-context snapshots."),
                    ))),
                ),
            ),
            // Trailing assistant prose after DiscoverDevices MUST still be suppressed.
            BotSessionLogRecord(
                seq = 4L,
                time = 1_800L,
                type = "assistant/message",
                data = mapOf(
                    "message" to BotJson.objectOf(
                        "content" to JsonArray(listOf(BotJson.objectOf(
                            "type" to JsonString("text"),
                            "text" to JsonString("附近设备卡片已经出来了，点连接就行。"),
                        ))),
                    ),
                ),
            ),
            // A real steered user message MUST clear awaitingCard so the next reply renders.
            BotSessionLogRecord(
                seq = 5L,
                time = 2_500L,
                type = "user/message",
                data = mapOf(
                    "role" to JsonString("user"),
                    "surfaceOp" to JsonString("append"),
                    "content" to JsonArray(listOf(BotJson.objectOf(
                        "type" to JsonString("text"),
                        "text" to JsonString("好的，我再看看"),
                    ))),
                ),
            ),
            BotSessionLogRecord(
                seq = 6L,
                time = 2_800L,
                type = "assistant/message",
                data = mapOf(
                    "message" to BotJson.objectOf(
                        "content" to JsonArray(listOf(BotJson.objectOf(
                            "type" to JsonString("text"),
                            "text" to JsonString("随时告诉我！"),
                        ))),
                    ),
                ),
            ),
        )
        val snap = projector.project(
            botID = "main",
            sessionID = "sess-1",
            sessionEvents = dshRecords,
            uiEvents = listOf(uiEvent),
        )
        assertNotNull(snap.rows.firstOrNull { it.id == "card-dev-ctx-1" })
        val assistantRows = snap.rows.filter { it.body.type == BotRowBodyType.TEXT && it.role == "assistant" }
        val suppressedRows = assistantRows.filter {
            (it.body["suppressedByCardType"] as? JsonString)?.value == "device_connect"
        }
        val unsuppressedTexts = assistantRows
            .filter { (it.body["suppressedByCardType"] as? JsonString)?.value == null }
            .mapNotNull { (it.body["text"] as? JsonString)?.value }
        assertEquals(1, suppressedRows.size)
        assertEquals(listOf("随时告诉我！"), unsuppressedTexts)
    }

    @Test
    fun onlineBoundMetalioDeduplicatesAgainstLiveLanCandidateByNormalizedHostWhileKeepingSecondDevice() {
        val snapshot = BotDeviceDiscoverySnapshot(
            connected = listOf(
                BotConnectedDeviceItem(
                    id = "metalio:metalio-000001.example.test",
                    name = "Metalio 墨水屏",
                    category = "metalio",
                    transport = "open_device",
                    botId = "bot-metalio-1",
                    online = true,
                    endpoint = "metalio-000001.example.test",
                ),
            ),
            candidates = listOf(
                // Same physical device discovered via LAN URL with port — MUST dedup into connected[] only
                BotCandidateDeviceItem(
                    id = "metalio:https://metalio-000001.example.test:8443/mcp",
                    name = "Metalio E-Ink 4 Plus",
                    category = "metalio",
                    transport = "open_device",
                    address = "metalio-000001.example.test",
                    port = 8443,
                    connectable = true,
                ),
                // Second physical Metalio device — MUST remain in candidates[]
                BotCandidateDeviceItem(
                    id = "metalio:https://metalio-99ff00.example.test:8443/mcp",
                    name = "Metalio Study",
                    category = "metalio",
                    transport = "open_device",
                    address = "metalio-99ff00.example.test",
                    port = 8443,
                    connectable = true,
                ),
            ),
        )
        val card = BotDeviceConnectCardBuilder.buildCard(
            request = BotDeviceDiscoveryRequest(categories = listOf("tv", "ble", "lan")),
            snapshot = snapshot,
        )
        val connected = (card.members["connected"] as JsonArray).values
        val candidates = (card.members["candidates"] as JsonArray).values
        assertEquals(1, connected.size)
        assertEquals(1, candidates.size)
        assertEquals(
            "metalio:https://metalio-99ff00.example.test:8443/mcp",
            ((candidates[0] as JsonObject).members["id"] as JsonString).value,
        )
    }

    @Test
    fun deviceHubStewardPersonaUsesDynamicBotName() {
        val renamed = com.phonedsh.bot.profile.BotProfile.deviceHubStewardPersona("智能硬件管家")
        assertTrue(renamed.contains("你是「智能硬件管家」"))
        assertFalse(renamed.contains("你是「我的设备」"))
        val blankFallback = com.phonedsh.bot.profile.BotProfile.deviceHubStewardPersona("   ")
        assertTrue(blankFallback.contains("你是「我的设备」"))
    }

    @Test
    fun connectRouteMatchesSwiftParity() {
        assertEquals(
            BotDeviceConnectRoute.DIRECT_ADB,
            BotDeviceConnectCardBuilder.connectRoute("tv", "adb"),
        )
        assertEquals(
            BotDeviceConnectRoute.DIRECT_BLE,
            BotDeviceConnectCardBuilder.connectRoute("board", "ble"),
        )
        assertEquals(
            BotDeviceConnectRoute.OPEN_METALIO_QR,
            BotDeviceConnectCardBuilder.connectRoute(
                category = "metalio",
                transport = "open_device",
                name = "Metalio E-Ink 4 Plus",
                address = "metalio-000001.example.test",
            ),
        )
        assertEquals(
            BotDeviceConnectRoute.OPEN_METALIO_QR,
            BotDeviceConnectCardBuilder.connectRoute(
                category = "lan",
                transport = "lan_mcp",
                name = "Metalio E-Ink 4 Plus",
                address = "metalio-000001.example.test",
            ),
        )
        assertEquals(
            BotDeviceConnectRoute.OPEN_LAN_MCP_CONNECT,
            BotDeviceConnectCardBuilder.connectRoute(
                category = "lan",
                transport = "lan_mcp",
                name = "Office MCP",
                address = "192.168.1.80",
            ),
        )
    }

    @Test
    fun sharedGoldenFixturesDriveRealKotlinDefinitionsAndParser() {
        val candidates = listOf(
            java.io.File("../../spec/bot/v1/golden"),
            java.io.File("../spec/bot/v1/golden"),
            java.io.File("spec/bot/v1/golden"),
        )
        val goldenDir = candidates.firstOrNull { it.isDirectory }
        assertTrue("Expected spec/bot/v1/golden directory", goldenDir != null)

        // (1) tool-catalog.phone.json -> deviceDiscovery.tools matches BotDeviceDiscoveryToolDefinitions.all
        val catalogObj = com.phonedsh.agentcore.JsonValue.parse(
            java.io.File(goldenDir, "tool-catalog.phone.json").readText(Charsets.UTF_8),
        ) as JsonObject
        val section = catalogObj.members["deviceDiscovery"] as JsonObject
        val goldenTools = (section.members["tools"] as JsonArray).values
        assertEquals(BotDeviceDiscoveryToolDefinitions.all.size, goldenTools.size)
        for ((expectedVal, actual) in goldenTools.zip(BotDeviceDiscoveryToolDefinitions.all)) {
            val expected = expectedVal as JsonObject
            assertEquals((expected.members["name"] as JsonString).value, actual.name)
            assertEquals((expected.members["description"] as JsonString).value, actual.description)
            assertEquals(expected.members["inputSchema"], actual.inputSchema)
        }

        // (2) card-payload.phone.json -> deviceConnect.valid drives real request parser + builder parity + BotRowBody codec
        val cardsObj = com.phonedsh.agentcore.JsonValue.parse(
            java.io.File(goldenDir, "card-payload.phone.json").readText(Charsets.UTF_8),
        ) as JsonObject
        val dc = cardsObj.members["deviceConnect"] as JsonObject
        val validCases = (dc.members["valid"] as JsonArray).values
        val invalidCases = (dc.members["invalid"] as JsonArray).values
        val schemaInvalidCases = (dc.members["schemaInvalid"] as JsonArray).values
        assertTrue(validCases.isNotEmpty())
        assertTrue(invalidCases.isNotEmpty())
        assertTrue(schemaInvalidCases.isNotEmpty())
        for (item in validCases) {
            val obj = item as JsonObject
            val args = obj.members["args"]!!
            val parsedRequest = BotDeviceConnectCardBuilder.parseRequest(args)
            val result = obj.members["result"] as JsonObject
            val card = result.members["card"] as JsonObject

            val connectedItems = ((card.members["connected"] as? JsonArray)?.values.orEmpty()).map { raw ->
                val m = (raw as JsonObject).members
                BotConnectedDeviceItem(
                    id = (m["id"] as JsonString).value,
                    name = (m["name"] as JsonString).value,
                    category = (m["category"] as JsonString).value,
                    transport = (m["transport"] as JsonString).value,
                    botId = (m["botId"] as? JsonString)?.value,
                    bound = (m["bound"] as? JsonBool)?.value,
                    online = (m["online"] as JsonBool).value,
                    endpoint = (m["endpoint"] as? JsonString)?.value,
                )
            }
            val candidateItems = ((card.members["candidates"] as? JsonArray)?.values.orEmpty()).map { raw ->
                val m = (raw as JsonObject).members
                BotCandidateDeviceItem(
                    id = (m["id"] as JsonString).value,
                    name = (m["name"] as JsonString).value,
                    category = (m["category"] as JsonString).value,
                    transport = (m["transport"] as JsonString).value,
                    address = (m["address"] as? JsonString)?.value,
                    port = (m["port"] as? JsonNumber)?.asLongOrNull()?.toInt(),
                    peripheralId = (m["peripheralId"] as? JsonString)?.value,
                    bound = (m["bound"] as? JsonBool)?.value,
                    online = (m["online"] as? JsonBool)?.value,
                    connectable = (m["connectable"] as? JsonBool)?.value ?: true,
                )
            }
            val builtCard = BotDeviceConnectCardBuilder.buildCard(
                request = parsedRequest,
                snapshot = BotDeviceDiscoverySnapshot(
                    connected = connectedItems,
                    candidates = candidateItems,
                    title = (card.members["title"] as? JsonString)?.value,
                ),
                cardKey = (card.members["cardKey"] as? JsonString)?.value,
            )
            assertEquals("Kotlin builder output MUST match valid golden vector exactly", card, builtCard)
            assertTrue(BotDeviceConnectCardBuilder.validateCardPayload(card))

            val withType = JsonObject(linkedMapOf("type" to JsonString("widget")) + card.members)
            val body = com.phonedsh.bot.rows.BotRowBody.fromJson(withType)
            assertEquals(com.phonedsh.bot.rows.BotWidgetCardType.DEVICE_CONNECT, body.cardType)
        }
        // (3) deviceConnect.invalid asserts stable errorCode enum values (never prose strings)
        for (item in invalidCases) {
            val obj = item as JsonObject
            val args = obj.members["args"]!!
            val expectedCode = ((obj.members["result"] as JsonObject).members["errorCode"] as JsonString).value
            var actualCode: String? = null
            try {
                BotDeviceConnectCardBuilder.parseRequest(args)
            } catch (error: BotDeviceDiscoveryException) {
                actualCode = error.errorCode.wire
            }
            assertEquals("Mismatched errorCode for invalid deviceConnect args: $args", expectedCode, actualCode)
        }
        // (4) deviceConnect.schemaInvalid asserts real payload validator rejects every malformed card
        for (item in schemaInvalidCases) {
            val obj = item as JsonObject
            val card = (obj.members["result"] as JsonObject).members["card"]!!
            assertFalse(
                "Expected schemaInvalid card to be rejected: $card",
                BotDeviceConnectCardBuilder.validateCardPayload(card),
            )
        }
    }
}
