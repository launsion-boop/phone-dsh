// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotRosterEntry
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.bot.session.BotFollowConnection
import com.phonedsh.bot.session.BotSessionTransport
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.bot.wake.BotOnboarding
import com.phonedsh.bot.wake.BotWakeInboxStore
import com.phonedsh.bot.wake.WakeInbox
import com.phonedsh.probe.blelink.AndroidDeviceBotRegistry
import com.phonedsh.ui.bot.state.BotDrawerIntent
import com.phonedsh.ui.bot.state.BotUIRendering
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BotOnboardingWiringTest {
    @get:Rule val directory = TemporaryFolder()

    private class RecordingTransport(
        private val delegate: LocalBotSessionTransport,
    ) : BotSessionTransport {
        val prompts = CopyOnWriteArrayList<String>()

        override fun call(endpoint: String, args: JsonObject): JsonObject {
            if (endpoint == "session/prompt") {
                val request = args.members["request"] as? JsonObject
                val content = request?.members?.get("content") as? JsonArray
                val firstText = (content?.values?.firstOrNull() as? JsonObject)
                    ?.members?.get("text") as? JsonString
                if (firstText != null) prompts += firstText.value
            }
            return delegate.call(endpoint, args)
        }

        override fun openFollow(): BotFollowConnection = delegate.openFollow()
    }

    @Test
    fun manualCreateEnqueuesOnboardingOnceAndWakesVisibleOpeningTurn() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("onboarding-manual-${System.nanoTime()}", Context.MODE_PRIVATE)
        val root = directory.newFolder()
        val database = File(root, "bot.sqlite")
        var now = 1_764_000_000_000L
        val clock = { now += 1_000L; now }
        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            val transport = RecordingTransport(LocalBotSessionTransport(clock = clock))
            val inboxes = LinkedHashMap<String, WakeInbox>()
            fun inboxFor(id: String) = inboxes.getOrPut(id) { WakeInbox(BotWakeInboxStore(store, clock), id) }
            val createdIds = ArrayList<String>()
            val workspacePrepCount = AtomicInteger(0)

            val roster = AppBotRosterController(
                store = AppBotProfileStore(root, clock),
                clock = clock,
                preferences = prefs,
                onBotCreated = { id ->
                    createdIds += id
                    inboxFor(id).enqueue(BotOnboarding.item(id, clock()))
                    // Re-enqueuing must be deduped by deterministic requestId.
                    inboxFor(id).enqueue(BotOnboarding.item(id, clock()))
                },
            ) { id ->
                AppBotChatDriver(
                    store = store,
                    transport = transport,
                    botId = id,
                    clock = clock,
                    heldInbox = inboxFor(id),
                    prepareBotWorkspace = { _, ensureSession ->
                        workspacePrepCount.incrementAndGet()
                        ensureSession()
                    },
                )
            }

            roster.use { controller ->
                controller.apply(BotDrawerIntent.Create("新助手", BotFishColor.TEAL, BotFishHairstyle.BOB))
                val botId = controller.state.value.context.botID
                assertEquals(listOf(botId), createdIds)
                val inbox = inboxFor(botId)
                assertTrue(BotOnboarding.hasPending(inbox))
                assertEquals(1, inbox.items().size)

                val driver = requireNotNull(controller.driverFor(botId))
                driver.wakeHeldMessages()

                assertEquals(1, workspacePrepCount.get())
                assertEquals(1, transport.prompts.size)
                val sent = transport.prompts.single()
                assertTrue(sent.contains("<held_agent_messages>"))
                assertTrue(sent.contains("- [onboarding] "))
                assertTrue(sent.contains("show_next_steps"))
                assertFalse(BotOnboarding.hasPending(inbox))
                assertTrue(inbox.items().isEmpty())

                val page = driver.history(null, 20)
                val visible = BotUIRendering.visibleRows(page.rows)
                assertTrue(
                    "Assistant opening message should be visible",
                    visible.any { it.role == "assistant" && it.body.type == BotRowBodyType.TEXT },
                )
                assertTrue(
                    "Held onboarding prompt must not render as a user bubble",
                    visible.none { it.role == "user" },
                )
            }
        }
    }

    @Test
    fun deviceBotCreationNotifiesOnlyAfterDeviceKeyBindingIsPersisted() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("onboarding-device-${System.nanoTime()}", Context.MODE_PRIVATE)
        val root = directory.newFolder()
        val database = File(root, "device-bot.sqlite")
        var now = 1_764_000_000_000L
        val clock = { now += 1_000L; now }

        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            val rosterCreated = ArrayList<String>()
            val deviceCreatedEvents = ArrayList<Pair<String, Boolean>>()
            val mapStore = DeviceBotMapStore()
            var registryRef: AndroidDeviceBotRegistry? = null

            val roster = AppBotRosterController(
                store = AppBotProfileStore(root, clock),
                clock = clock,
                preferences = prefs,
                onBotCreated = { id -> rosterCreated += id },
            ) { id ->
                AppBotChatDriver(
                    store = store,
                    transport = LocalBotSessionTransport(clock = clock),
                    botId = id,
                    clock = clock,
                )
            }

            roster.use { controller ->
                val createdMap = LinkedHashMap<String, String>()
                val registry = AndroidDeviceBotRegistry(
                    store = mapStore,
                    host = object : DeviceBotHost {
                        override suspend fun roster(): List<DeviceBotRosterEntry> = controller.deviceBotRoster()
                        override suspend fun createdBots(): Map<String, String> = createdMap.toMap()
                        override suspend fun createDeviceBot(
                            name: String,
                            description: String,
                            key: String,
                            creationId: String,
                        ): String {
                            createdMap[creationId]?.let { return it }
                            val id = controller.createDeviceBot(name = name, description = description)
                            createdMap[creationId] = id
                            return id
                        }
                    },
                    nowMillis = clock,
                    onDeviceBotCreated = { botId ->
                        deviceCreatedEvents += botId to (registryRef?.isMetalioBot(botId) == true)
                    },
                )
                registryRef = registry

                val createdId = requireNotNull(
                    registry.ensureMetalioBot(host = "192.168.1.50", label = "Metalio-Test"),
                )
                // createDeviceBot must NOT fire roster's onBotCreated before the metalio: binding is saved.
                assertTrue(rosterCreated.isEmpty())
                assertEquals(listOf(createdId to true), deviceCreatedEvents)

                // Re-ensuring the same Metalio device must not re-fire creation onboarding.
                val existingId = registry.ensureMetalioBot(host = "192.168.1.50", label = "Metalio-Test")
                assertEquals(createdId, existingId)
                assertEquals(1, deviceCreatedEvents.size)
            }
        }
    }

    @Test
    fun watchAutoWakesPendingOnboardingWhenWorkerIsAvailable() = runBlocking {
        val root = directory.newFolder()
        val database = File(root, "watch-onboarding.sqlite")
        var now = 1_764_000_000_000L
        val clock = { now += 1_000L; now }

        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            val transport = RecordingTransport(LocalBotSessionTransport(clock = clock))
            val inbox = WakeInbox(BotWakeInboxStore(store, clock), "bot-watch-1")
            inbox.enqueue(BotOnboarding.item("bot-watch-1", clock()))

            AppBotChatDriver(
                store = store,
                transport = transport,
                botId = "bot-watch-1",
                clock = clock,
                heldInbox = inbox,
                isWakeAvailable = { true },
            ).use { driver ->
                withTimeout(10_000) {
                    driver.watch(0).first { batch ->
                        batch.rows.any { it.role == "assistant" }
                    }
                }
                var waited = 0
                while (inbox.items().isNotEmpty() && waited < 100) {
                    delay(10)
                    waited++
                }
                assertTrue(inbox.items().isEmpty())
                assertEquals(1, transport.prompts.size)
                assertTrue(transport.prompts.single().contains("- [onboarding] "))
            }
        }
    }

    @Test
    fun staleOnboardingIsDroppedWithoutSendingWhenPriorConversationExists() = runBlocking {
        val root = directory.newFolder()
        val database = File(root, "stale-onboarding.sqlite")
        var now = 1_764_000_000_000L
        val clock = { now += 1_000L; now }

        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            val transport = RecordingTransport(LocalBotSessionTransport(clock = clock))
            val inbox = WakeInbox(BotWakeInboxStore(store, clock), "bot-stale-1")

            AppBotChatDriver(
                store = store,
                transport = transport,
                botId = "bot-stale-1",
                clock = clock,
                heldInbox = inbox,
            ).use { driver ->
                driver.perform(
                    BotUserAction(
                        nonce = "prior-chat-1",
                        botID = "bot-stale-1",
                        kind = BotUserActionKind.CHAT,
                        text = "先帮我查天气",
                    ),
                )
                var attempts = 0
                while (driver.history(null, 20).rows.none { it.role == "assistant" } && attempts < 100) {
                    delay(10)
                    attempts++
                }
                assertEquals(1, transport.prompts.size)

                // Enqueue onboarding AFTER conversation already happened: wake must drop it quietly.
                inbox.enqueue(BotOnboarding.item("bot-stale-1", clock()))
                assertTrue(BotOnboarding.hasPending(inbox))

                driver.wakeHeldMessages()

                assertEquals(1, transport.prompts.size)
                assertTrue(inbox.items().isEmpty())
            }
        }
    }
}
