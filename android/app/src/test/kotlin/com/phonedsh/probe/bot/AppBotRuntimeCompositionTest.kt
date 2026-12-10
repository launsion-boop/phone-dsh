// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.bot.store.BotDomainStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** K6b: composition and the foreground/background lifecycle, without Android. */
class AppBotRuntimeCompositionTest {
    private lateinit var file: File
    private lateinit var sql: JdbcBotSqlDriver
    private lateinit var store: BotDomainStore
    private lateinit var transport: LocalBotSessionTransport
    private lateinit var driver: AppBotChatDriver

    @Before
    fun setUp() {
        file = Files.createTempFile("pdsh-app-bot-runtime-", ".sqlite").toFile()
        sql = JdbcBotSqlDriver.open(file)
        store = BotDomainStore(sql)
        transport = LocalBotSessionTransport(clock = { 1_000L })
        driver = AppBotChatDriver(
            store = store,
            transport = transport,
            clock = { 1_000L },
        )
    }

    @After
    fun tearDown() {
        runCatching { driver.close() }
        runCatching { store.close() }
    }

    @Test
    fun startAndStopAreIdempotentAndPublishTheWorkerEnvironmentOnlyWhileLive() {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18888/mcp")
        val routines = FakeRoutineService()
        val runtime = newRuntime(mcp, routines)

        assertTrue(runtime.workerEnvironment().isEmpty())
        assertTrue(mcp.url != null)
        assertNotNull(runtime.mcpUrl)

        runtime.start()
        runtime.start()
        assertEquals(1, mcp.starts)
        assertEquals(1, routines.starts)
        assertEquals(
            "http://127.0.0.1:18888/mcp",
            runtime.workerEnvironment()["PDSH_PHONE_MCP_URL"],
        )
        assertEquals(
            "phone-host-injects-bot-mcp-token",
            runtime.workerEnvironment()["PDSH_PHONE_MCP_TOKEN"],
        )

        runtime.stop()
        runtime.stop()
        assertEquals(1, mcp.stops)
        assertEquals(1, routines.stops)
        assertTrue(runtime.workerEnvironment().isEmpty())
    }

    @Test
    fun aFailedListenerDoesNotStopTheRoutineServiceOrCrashTheApp() {
        val mcp = FakeMcpServer(url = null, failStart = true)
        val routines = FakeRoutineService()
        val logs = mutableListOf<String>()
        val runtime = newRuntime(mcp, routines, logs)

        runtime.start()

        assertEquals(1, routines.starts)
        assertEquals(0, mcp.starts)
        assertTrue(logs.any { it.contains("bot mcp start failed") })
        assertTrue(runtime.workerEnvironment().isEmpty())
    }

    @Test
    fun pauseRoutinesKeepsMcpListenerAliveAndResumesOnNextStart() {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18890/mcp")
        val routines = FakeRoutineService()
        val runtime = newRuntime(mcp, routines)

        runtime.start()
        assertEquals(1, mcp.starts)
        assertEquals(1, routines.starts)

        runtime.pauseRoutines()
        runtime.pauseRoutines()
        assertEquals(0, mcp.stops)
        assertEquals(1, routines.stops)
        assertEquals("http://127.0.0.1:18890/mcp", runtime.workerEnvironment()["PDSH_PHONE_MCP_URL"])

        runtime.start()
        assertEquals(1, mcp.starts)
        assertEquals(2, routines.starts)

        runtime.stop()
        assertEquals(1, mcp.stops)
        assertEquals(2, routines.stops)
        assertTrue(runtime.workerEnvironment().isEmpty())
    }

    /**
     * vaca22 review #2: the reload guard must see Bot session turns, not only
     * the main chat turn. A live Bot turn defers the restart; once it ends the
     * deferred restart proceeds.
     */
    @Test
    fun anActiveBotTurnDefersThePortChangeRestartUntilTheTurnSettles() = runBlocking {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18890/mcp")
        val runtime = newRuntime(mcp, FakeRoutineService())
        val workerOrigin = "http://127.0.0.1:18890"
        val reboundOrigin = "http://127.0.0.1:18891"

        assertFalse("an idle Bot runtime holds no turn", runtime.isAnyTurnBusy())
        assertEquals(
            BotMcpWorkerRecovery.RESTART_ENGINE,
            BotMcpWorkerRecovery.decide(workerOrigin, reboundOrigin, engineLive = true, turnRunning = false),
        )

        transport.autoComplete = false
        assertTrue(driver.perform(chat("nonce-bot-turn", "跑一轮")) is BotActionResult.Accepted)
        awaitBusy(runtime)

        assertEquals(
            "a live Bot turn must defer the Worker reload, never be cut into worker_restarted",
            BotMcpWorkerRecovery.RESTART_WHEN_IDLE,
            BotMcpWorkerRecovery.decide(
                workerOrigin, reboundOrigin, engineLive = true, turnRunning = runtime.isAnyTurnBusy(),
            ),
        )

        transport.completeTurn()
        awaitIdle(runtime)
        assertEquals(
            "the deferred reload proceeds once the Bot turn ended",
            BotMcpWorkerRecovery.RESTART_ENGINE,
            BotMcpWorkerRecovery.decide(
                workerOrigin, reboundOrigin, engineLive = true, turnRunning = runtime.isAnyTurnBusy(),
            ),
        )
    }

    /** A routine session turn runs on the same Bot transport and defers the reload too. */
    @Test
    fun anActiveRoutineSessionTurnAlsoDefersThePortChangeRestart() {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18890/mcp")
        val routines = FakeRoutineService(turnBusy = true)
        val runtime = newRuntime(mcp, routines)

        assertEquals(
            BotMcpWorkerRecovery.RESTART_WHEN_IDLE,
            BotMcpWorkerRecovery.decide(
                "http://127.0.0.1:18890", "http://127.0.0.1:18891",
                engineLive = true, turnRunning = runtime.isAnyTurnBusy(),
            ),
        )

        routines.turnBusy = false
        assertEquals(
            BotMcpWorkerRecovery.RESTART_ENGINE,
            BotMcpWorkerRecovery.decide(
                "http://127.0.0.1:18890", "http://127.0.0.1:18891",
                engineLive = true, turnRunning = runtime.isAnyTurnBusy(),
            ),
        )
    }

    private suspend fun awaitBusy(runtime: AppBotRuntime) = withTimeout(10_000) {
        while (!runtime.isAnyTurnBusy()) delay(5)
    }

    private suspend fun awaitIdle(runtime: AppBotRuntime) = withTimeout(10_000) {
        while (runtime.isAnyTurnBusy()) delay(5)
    }

    private fun chat(nonce: String, text: String): BotUserAction = BotUserAction(
        nonce = nonce,
        botID = "main",
        kind = BotUserActionKind.CHAT,
        text = text,
    )

    @Test
    fun closeReleasesTheListenerAndDriver() {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18889/mcp")
        val routines = FakeRoutineService()
        val runtime = newRuntime(mcp, routines)
        runtime.start()
        runtime.close()
        assertEquals(1, routines.stops)
        assertTrue(mcp.stops >= 1)

        // The driver is closed: its projection still answers but no live
        // session is open. Closing twice is a no-op.
        runtime.close()
    }

    @Test
    fun refreshDeviceConnectCardPersistsAppendOnlyRefreshEventAndCollapsesOnReplay() = kotlinx.coroutines.runBlocking {
        val mcp = FakeMcpServer(url = "http://127.0.0.1:18890/mcp")
        val routines = FakeRoutineService()
        val changedBots = mutableListOf<String>()
        val host = object : com.phonedsh.bot.devicebot.BotDeviceDiscoveryHost {
            override suspend fun discover(
                request: com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest,
            ): com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot =
                com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot(
                    candidates = listOf(
                        com.phonedsh.bot.devicebot.BotCandidateDeviceItem(
                            id = "tv:192.168.1.44:5555",
                            name = "书房电视",
                            category = "tv",
                            transport = "adb",
                            address = "192.168.1.44",
                            port = 5555,
                            online = true,
                            connectable = true,
                        ),
                    ),
                )
        }
        val initialCard = com.phonedsh.bot.devicebot.BotDeviceConnectCardBuilder.buildCard(
            request = com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest(categories = listOf("tv")),
            snapshot = com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot(),
            cardKey = "card-dev-1",
        )
        val initialData = LinkedHashMap(initialCard.members).apply {
            this["card"] = initialCard
            this["id"] = com.phonedsh.agentcore.JsonString("card-dev-1")
            this["cardKey"] = com.phonedsh.agentcore.JsonString("card-dev-1")
        }
        store.append(
            com.phonedsh.bot.store.BotEvent(
                schemaVersion = com.phonedsh.bot.store.BotEventCodec.CURRENT_SCHEMA_VERSION,
                type = "card.presented",
                eventId = "ev-initial-card",
                commitSeq = null,
                time = 1_000L,
                origin = com.phonedsh.bot.store.BotEventOrigin.Local("mcp"),
                traceId = "trace:card-dev-1",
                principal = com.phonedsh.bot.store.BotPrincipal(
                    botId = "main",
                    sessionId = null,
                    kind = "chat",
                    capabilities = emptyList(),
                ),
                causationId = null,
                correlationId = "card-dev-1",
                data = com.phonedsh.agentcore.JsonObject(initialData),
            ),
        )

        val runtime = newRuntime(
            mcp = mcp,
            routines = routines,
            deviceDiscoveryHost = host,
            onDomainChanged = { changedBots += it },
        )
        runtime.refreshDeviceConnectCard(
            botId = "main",
            cardRowId = "card-dev-1",
            cardKey = "card-dev-1",
            categories = listOf("tv"),
            query = null,
        )

        assertEquals(listOf("main"), changedBots)
        val persisted = store.events(after = 0, limit = 64)
        val refreshEvent = persisted.firstOrNull { it.type == "device_connect.refresh" }
        assertNotNull("Expected durable device_connect.refresh event", refreshEvent)
        assertEquals(true, refreshEvent!!.ignorable)

        val replayed = com.phonedsh.bot.projection.BotSessionLogProjector().project(
            botID = "main",
            sessionID = "s-replay",
            sessionEvents = emptyList(),
            uiEvents = persisted.map { event ->
                com.phonedsh.bot.projection.BotProjectionEvent(
                    eventId = event.eventId,
                    commitSeq = event.commitSeq,
                    time = event.time,
                    type = event.type,
                    principalBotId = event.principal.botId,
                    principalSessionId = event.principal.sessionId,
                    turnId = event.turnId,
                    runId = event.runId,
                    origin = com.phonedsh.bot.projection.BotProjectionOrigin.Local("card-bridge"),
                    data = event.data,
                )
            },
        )
        val cards = replayed.rows.filter { it.body.cardType == com.phonedsh.bot.rows.BotWidgetCardType.DEVICE_CONNECT }
        assertEquals("Append-only refresh MUST collapse via cardKey on replay", 1, cards.size)
        val candidates = (cards.single().body["candidates"] as com.phonedsh.agentcore.JsonArray).values
        assertEquals(1, candidates.size)
        assertEquals(
            "书房电视",
            ((candidates.single() as com.phonedsh.agentcore.JsonObject).members["name"] as com.phonedsh.agentcore.JsonString).value,
        )
    }

    private fun newRuntime(
        mcp: FakeMcpServer,
        routines: FakeRoutineService,
        logs: MutableList<String> = mutableListOf(),
        deviceDiscoveryHost: com.phonedsh.bot.devicebot.BotDeviceDiscoveryHost? = null,
        onDomainChanged: (String) -> Unit = {},
    ): AppBotRuntime {
        val roster = AppBotRoster.roster()
        val context = AppBotRoster.context(roster)
        val profile = roster.bots.first()
        val platform = BotPlatformConfig(
            driver = driver,
            context = context,
            appearance = com.phonedsh.bot.profile.BotFishAppearance.resolve(profile),
            roster = AppBotRoster.entries(roster),
            isMainBot = true,
            close = {
                runCatching { driver.close() }
                runCatching { store.close() }
            },
        )
        return AppBotRuntime(
            store = store,
            driver = driver,
            roster = platform.roster,
            initialPlatform = platform,
            proactiveSettings = com.phonedsh.bot.proactive.InMemoryProactiveSettingsStore(),
            mcpServer = mcp,
            routines = routines,
            logger = { logs += it },
            deviceDiscoveryHost = deviceDiscoveryHost,
            clock = { 2_000L },
            onDomainChanged = onDomainChanged,
        )
    }

    private class FakeMcpServer(
        override val url: String?,
        private val failStart: Boolean = false,
    ) : AppBotMcpServer {
        var starts = 0
        var stops = 0

        override fun start() {
            if (failStart) throw IllegalStateException("port occupied")
            starts += 1
        }

        override fun stop() {
            stops += 1
        }
    }

    private class FakeRoutineService(
        var turnBusy: Boolean = false,
    ) : AppBotRoutineService {
        var starts = 0
        var stops = 0

        override fun isTurnBusy(): Boolean = turnBusy

        override fun start() {
            starts += 1
        }

        override fun stop() {
            stops += 1
        }
    }
}
