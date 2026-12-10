// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.session.BotFollowConnection
import com.phonedsh.bot.session.BotSessionTransport
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.bot.fish.BotFishLifecycle
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * K6a: the production driver over the real P25 store/projector and an explicit
 * local [com.phonedsh.bot.session.BotSessionTransport]. No Android type and no
 * UI renderer is constructed here.
 */
class AppBotChatDriverTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private lateinit var file: File
    private lateinit var sql: JdbcBotSqlDriver
    private lateinit var store: BotDomainStore
    private lateinit var transport: LocalBotSessionTransport
    private lateinit var driver: AppBotChatDriver
    private val sharedStoreLock = Any()

    @Before
    fun setUp() {
        file = Files.createTempFile("pdsh-app-bot-", ".sqlite").toFile()
        sql = JdbcBotSqlDriver.open(file)
        store = BotDomainStore(sql)
        transport = LocalBotSessionTransport(clock = { 1_000L })
        driver = AppBotChatDriver(
            store = store,
            transport = transport,
            clock = { 1_000L },
            storeLock = sharedStoreLock,
        )
    }

    @After
    fun tearDown() {
        driver.close()
        runCatching { store.close() }
    }

    @Test
    fun historyStartsEmptyAndBecomesTheDurableUserRow() = runBlocking {
        val empty = driver.history(null, 20)
        assertTrue(empty.rows.isEmpty())
        assertNull(empty.nextCursor)

        val action = chat("nonce-1", "你好")
        val result = driver.perform(action)
        assertTrue(result is BotActionResult.Accepted)
        val eventId = (result as BotActionResult.Accepted).eventID
        assertNotNull(synchronized(sharedStoreLock) { store.event(eventId) })

        val page = awaitHistory { rows ->
            rows.any { row ->
                row.body.type == BotRowBodyType.TEXT &&
                    (row.body["text"] as? JsonString)?.value == "你好"
            }
        }
        val user = page.rows.first { (it.body["text"] as? JsonString)?.value == "你好" }
        assertEquals("user", user.role)
        assertEquals(eventId, user.provenance.eventIDs.single())
        assertTrue(user.chatActionNonce == null || user.chatActionNonce == "nonce-1")
    }

    @Test
    fun performIsIdempotentPerNonce() = runBlocking {
        val action = chat("nonce-dup", "只发一次")
        val first = driver.perform(action)
        val second = driver.perform(action)
        assertTrue(first is BotActionResult.Accepted)
        assertTrue(second is BotActionResult.Duplicate)
        assertEquals(
            (first as BotActionResult.Accepted).eventID,
            (second as BotActionResult.Duplicate).eventID,
        )
        assertEquals(
            1,
            synchronized(sharedStoreLock) { store.events(0, 100) }.count { it.type == "conversation.user_message" },
        )
    }

    @Test
    fun watchEmitsTheProjectedUserAndAssistantRows() = runBlocking {
        driver.perform(chat("nonce-watch", "watch me"))

        // A watch batch is a delta: the first one may carry only the user row.
        val deltaTexts = withTimeout(10_000) {
            var assistantSeen = false
            var userSeen = false
            driver.watch(0).first { batch ->
                for (row in batch.rows) {
                    when ((row.body["text"] as? JsonString)?.value) {
                        "watch me" -> userSeen = true
                        "收到：watch me" -> assistantSeen = true
                    }
                }
                assistantSeen
            }
            userSeen to assistantSeen
        }
        assertTrue(deltaTexts.first)
        assertTrue(deltaTexts.second)
        val rows = driver.history(null, 50).rows
        assertTrue(rows.any { it.role == "user" })
        assertTrue(rows.any { it.role == "assistant" })
    }

    @Test
    fun presentationTracksTheLiveTurnAndClearsOnTurnEnd() = runBlocking {
        transport.autoComplete = false
        assertEquals(BotFishLifecycle.IDLE, driver.presentation().first().fishState)

        driver.perform(chat("nonce-live", "still running"))
        val running = withTimeout(10_000) {
            driver.presentation().first { it.runningTurnID != null }
        }
        assertEquals("turn-1", running.runningTurnID)
        assertEquals(BotFishLifecycle.THINKING, running.fishState)

        driver.stopCurrentTurn(running.runningTurnID)
        val stopped = withTimeout(10_000) {
            driver.presentation().first { it.runningTurnID == null }
        }
        assertEquals(BotFishLifecycle.IDLE, stopped.fishState)
        assertTrue(transport.calls.contains("session/cancel"))
    }

    @Test
    fun stopWithoutASessionDoesNotOpenOne() = runBlocking {
        driver.stopCurrentTurn("turn-1")
        assertTrue(transport.calls.none { it == "session/create" || it == "session/cancel" })
    }

    @Test
    fun turnProcessesExposeToolNamesButNeverRows() = runBlocking {
        val action = chat("nonce-tools", "tools")
        driver.perform(action)
        awaitHistory { rows -> rows.any { it.role == "assistant" } }
        // The local transport emits no tool calls; the projection must still be
        // an empty map rather than inventing process rows.
        assertTrue(driver.turnProcesses().isEmpty())
    }

    @Test
    fun historyPagesBeforeAnAnchor() = runBlocking {
        repeat(3) { index ->
            driver.perform(chat("nonce-page-$index", "line $index"))
        }
        val all = awaitHistory { it.size >= 3 }
        assertTrue(all.rows.size >= 3)
        val anchor = all.rows[all.rows.size / 2].id
        val page = driver.history(anchor, 1)
        assertEquals(1, page.rows.size)
        assertEquals(all.rows[all.rows.size / 2 - 1].id, page.rows.single().id)
        assertTrue(page.hasMore)
    }

    @Test
    fun coldReopenProjectsPersistedLifecycleAndWorkerJournalOnce() = runBlocking {
        driver.perform(chat("cold-1", "你好"))
        awaitHistory { rows -> rows.any { rowText(it) == "收到：你好" } }
        driver.close()

        // `JdbcBotSqlDriver.close()` deletes its file, so the second connection
        // is the process-reopen analogue while the first store object (the
        // "old process") is still alive. WAL has the durable events committed.
        val reopenedStore = BotDomainStore(JdbcBotSqlDriver.open(file))
        val reopened = AppBotChatDriver(
            store = reopenedStore,
            transport = transport,
            clock = { 2_000L },
            storeLock = sharedStoreLock,
        )
        try {
            val page = awaitHistoryOf(reopened) { rows ->
                rows.any { rowText(it) == "你好" } &&
                    rows.any { rowText(it) == "收到：你好" }
            }
            assertEquals(1, page.rows.count { rowText(it) == "你好" })
            assertEquals(1, page.rows.count { rowText(it) == "收到：你好" })

            val lifecycle = reopenedStore.events(0, 500)
                .filter { it.type == "runtime.started" }
            assertTrue("runtime.started must survive the force-stop", lifecycle.isNotEmpty())
            assertTrue(lifecycle.all { it.principal.botId == "main" })
            assertTrue(lifecycle.all { it.principal.kind == "chat" })
            val data = (lifecycle.last().data as? JsonObject)?.members
            assertNotNull(data?.get("sessionId"))
            assertEquals("chat", lifecycle.last().principal.kind)
            assertTrue(data?.get("cwd") is JsonString)
        } finally {
            reopened.close()
            reopenedStore.close()
        }
    }

    @Test
    fun coldReopenShowsTheMaterializedConversationWithoutAWorker() = runBlocking {
        driver.perform(chat("before-restart", "你好"))
        awaitHistory { rows -> rows.any { rowText(it) == "收到：你好" } }
        driver.close()

        val golden = File(
            System.getProperty("pdsh.repo.root"),
            "spec/bot/v1/golden/projection.phone.json",
        )
        val fixture = JsonValue.parse(golden.readText()) as JsonObject
        val valid = fixture["valid"] as JsonObject
        val conversation = (valid["dshMapping"] as JsonArray).values
            .map { it as JsonObject }
            .single { it["name"] == JsonString("user-assistant") }
        val invalid = (fixture["invalid"] as JsonArray).values
            .map { it as JsonObject }
            .single { it["name"] == JsonString("broken-json") }
        val records = (conversation["records"] as JsonArray).values
        val invalidLine = (invalid["records"] as JsonArray).values
            .map { (it as JsonString).value }
            .single { runCatching { JsonValue.parse(it) }.isFailure }

        val sessions = temporaryFolder.newFolder("sessions")
        val session = sessions.resolve("project/gb-main").apply { mkdirs() }
        val journal = session.resolve("session.v4.jsonl")
        journal.writeText(listOf(records[0], JsonString(invalidLine), records[1])
            .joinToString("\n", postfix = "\n") { (it as JsonString).value })
        session.resolve("session.v3.jsonl").apply {
            writeText(invalidLine)
            check(setLastModified(journal.lastModified() - 1_000))
        }

        val offlineWorker = object : BotSessionTransport {
            override fun call(endpoint: String, args: JsonObject): JsonObject = error("Worker offline")
            override fun openFollow(): BotFollowConnection = error("Worker offline")
        }
        val reopenedStore = BotDomainStore(JdbcBotSqlDriver.open(file))
        val reopened = AppBotChatDriver(
            store = reopenedStore,
            transport = offlineWorker,
            materializedSessions = sessions.toPath(),
        )
        try {
            val page = withTimeout(3_000) {
                reopened.watch(0).first { it.rows.isNotEmpty() }
            }
            assertEquals(listOf("你好", "可见回复"), page.rows.map(::rowText))
        } finally {
            reopened.close()
            reopenedStore.close()
        }
    }

    @Test
    fun legacyMintedWorkerSessionIsRecoveredWithoutADurableLifecycle() = runBlocking {
        driver.perform(chat("legacy-1", "旧消息"))
        awaitHistory { rows -> rows.any { rowText(it) == "收到：旧消息" } }
        driver.close()

        val freshFile = Files.createTempFile("pdsh-app-bot-legacy-", ".sqlite").toFile()
        val freshStore = BotDomainStore(JdbcBotSqlDriver.open(freshFile))
        val recovered = AppBotChatDriver(
            store = freshStore,
            transport = transport,
            clock = { 3_000L },
            storeLock = sharedStoreLock,
        )
        try {
            val page = awaitHistoryOf(recovered) { rows ->
                rows.any { rowText(it) == "收到：旧消息" }
            }
            assertTrue(page.rows.any { rowText(it) == "旧消息" })
            // The pre-fix install has no lifecycle event; recovery must read
            // the Worker journal, not invent or persist a new epoch.
            assertTrue(freshStore.events(0, 100).none { it.type == "runtime.started" })
        } finally {
            recovered.close()
            freshStore.close()
        }
    }

    @Test
    fun twoDriversSharingOneStoreSerializeThroughTheInjectedLock() = runBlocking {
        val secondTransport = LocalBotSessionTransport(clock = { 1_000L })
        val second = AppBotChatDriver(
            store = store,
            transport = secondTransport,
            clock = { 1_000L },
            storeLock = sharedStoreLock,
        )
        try {
            val results = coroutineScope {
                listOf(
                    async(Dispatchers.IO) { driver.perform(chat("shared-a", "one")) },
                    async(Dispatchers.IO) { second.perform(chat("shared-b", "two")) },
                    async(Dispatchers.IO) { driver.perform(chat("shared-c", "three")) },
                    async(Dispatchers.IO) { second.perform(chat("shared-d", "four")) },
                ).awaitAll()
            }
            assertTrue(results.all { it is BotActionResult.Accepted })
            assertEquals(
                4,
                synchronized(sharedStoreLock) { store.events(0, 200) }.count { it.type == "conversation.user_message" },
            )
        } finally {
            second.close()
        }
    }

    @Test
    fun resumedSessionSyncsCurrentModelViaSelectModelAndTracksChanges() = runBlocking {
        // First turn creates & persists `gb-main` under an older model.
        var activeModel = com.phonedsh.bot.session.BotModelSelection(
            provider = "deepseek-official",
            model = "deepseek-flash",
        )
        val selectCalls = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val recordingTransport = object : BotSessionTransport {
            override fun call(endpoint: String, args: JsonObject): JsonObject {
                if (endpoint == "session/selectModel") selectCalls += args
                return transport.call(endpoint, args)
            }

            override fun openFollow(): BotFollowConnection = transport.openFollow()
        }

        val initial = AppBotChatDriver(
            store = store,
            transport = recordingTransport,
            clock = { 1_000L },
            storeLock = sharedStoreLock,
            targetModel = { activeModel },
        )
        try {
            initial.perform(chat("m-1", "hi_old"))
            awaitHistoryOf(initial) { rows -> rows.any { rowText(it) == "收到：hi_old" } }
            assertEquals(1, selectCalls.size)
            val firstReq = selectCalls[0]["request"] as JsonObject
            assertEquals("deepseek-flash", (firstReq["model"] as JsonString).value)

            // Steady-state second turn with unchanged model does not repeat selectModel.
            initial.perform(chat("m-2", "hi_same"))
            awaitHistoryOf(initial) { rows -> rows.any { rowText(it) == "收到：hi_same" } }
            assertEquals(1, selectCalls.size)
        } finally {
            initial.close()
        }

        // Now user configures custom model + effort and reopens the existing session.
        activeModel = com.phonedsh.bot.session.BotModelSelection(
            provider = "deepseek-official",
            model = "deepseek-v4.1-flash-1017",
            reasoningEffort = "medium",
        )
        val reopenedStore = BotDomainStore(JdbcBotSqlDriver.open(file))
        val resumed = AppBotChatDriver(
            store = reopenedStore,
            transport = recordingTransport,
            clock = { 2_000L },
            storeLock = sharedStoreLock,
            targetModel = { activeModel },
        )
        try {
            resumed.perform(chat("m-3", "hi_resumed"))
            awaitHistoryOf(resumed) { rows -> rows.any { rowText(it) == "收到：hi_resumed" } }
            assertEquals(2, selectCalls.size)
            val resumedReq = selectCalls[1]["request"] as JsonObject
            assertEquals("deepseek-official", (resumedReq["provider"] as JsonString).value)
            assertEquals("deepseek-v4.1-flash-1017", (resumedReq["model"] as JsonString).value)
            assertEquals("medium", (resumedReq["reasoningEffort"] as JsonString).value)

            // Switching target model mid-session immediately re-syncs before the next prompt.
            activeModel = com.phonedsh.bot.session.BotModelSelection(
                provider = "deepseek-official",
                model = "claude-sonnet-4-5",
            )
            resumed.perform(chat("m-4", "hi_switched"))
            awaitHistoryOf(resumed) { rows -> rows.any { rowText(it) == "收到：hi_switched" } }
            assertEquals(3, selectCalls.size)
            val switchedReq = selectCalls[2]["request"] as JsonObject
            assertEquals("claude-sonnet-4-5", (switchedReq["model"] as JsonString).value)
            assertNull(switchedReq["reasoningEffort"])
        } finally {
            resumed.close()
            reopenedStore.close()
        }
    }

    @Test
    fun liveUserMessageFrameReconcilesOptimisticRowWithoutDuplicateBubble() = runBlocking {
        var now = 1_000L
        val clock = { now += 10L; now }
        val timedTransport = LocalBotSessionTransport(clock = clock)
        val timedDriver = AppBotChatDriver(
            store = store,
            transport = timedTransport,
            clock = clock,
            storeLock = sharedStoreLock,
        )
        try {
            val first = timedDriver.perform(chat("dup-nonce-1", "Give 12 numbered tips for Android UX."))
            assertTrue(first is BotActionResult.Accepted)
            val firstEventId = (first as BotActionResult.Accepted).eventID
            awaitHistoryOf(timedDriver) { rows -> rows.any { rowText(it) == "收到：Give 12 numbered tips for Android UX." } }

            val second = timedDriver.perform(chat("dup-nonce-2", "ping_second_turn"))
            assertTrue(second is BotActionResult.Accepted)
            val secondEventId = (second as BotActionResult.Accepted).eventID
            val page = awaitHistoryOf(timedDriver) { rows -> rows.any { rowText(it) == "收到：ping_second_turn" } }

            val userRows = page.rows.filter { it.role == "user" }
            assertEquals(
                "each sent user message must project to exactly one user bubble after live user/message frame arrives",
                2,
                userRows.size,
            )
            assertEquals(
                listOf(
                    "Give 12 numbered tips for Android UX.",
                    "收到：Give 12 numbered tips for Android UX.",
                    "ping_second_turn",
                    "收到：ping_second_turn",
                ),
                page.rows.map(::rowText),
            )
            assertEquals(firstEventId, userRows[0].provenance.eventIDs.single())
            assertEquals(secondEventId, userRows[1].provenance.eventIDs.single())
        } finally {
            timedDriver.close()
        }
    }

    private fun rowText(row: com.phonedsh.bot.rows.BotRow): String? =
        (row.body["text"] as? JsonString)?.value

    private fun chat(nonce: String, text: String): BotUserAction = BotUserAction(
        nonce = nonce,
        botID = "main",
        kind = BotUserActionKind.CHAT,
        text = text,
    )

    private suspend fun awaitHistory(
        predicate: (List<com.phonedsh.bot.rows.BotRow>) -> Boolean,
    ): com.phonedsh.ui.bot.state.BotUIHistoryPage =
        awaitHistoryOf(driver, predicate)

    private suspend fun awaitHistoryOf(
        source: AppBotChatDriver,
        predicate: (List<com.phonedsh.bot.rows.BotRow>) -> Boolean,
    ): com.phonedsh.ui.bot.state.BotUIHistoryPage = withTimeout(10_000) {
        var page = source.history(null, 50)
        while (!predicate(page.rows)) {
            kotlinx.coroutines.delay(10)
            page = source.history(null, 50)
        }
        page
    }
}
