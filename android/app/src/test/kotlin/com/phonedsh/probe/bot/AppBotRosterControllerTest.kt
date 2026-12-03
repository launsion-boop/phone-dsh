// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.ui.bot.state.BotDrawerIntent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppBotRosterControllerTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun createdBotHasItsOwnDriverAndSurvivesReopeningTheRoster() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("bot-test", Context.MODE_PRIVATE)
        val root = directory.newFolder()
        val database = File(root, "bot.sqlite")
        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            fun open() = AppBotRosterController(AppBotProfileStore(root) { 1L }, { 1L }, prefs) { id ->
                AppBotChatDriver(store, LocalBotSessionTransport(), botId = id)
            }
            val newId = open().use { roster ->
                val mainDriver = roster.state.value.driver
                roster.apply(BotDrawerIntent.Create("  QA Bot  ", BotFishColor.TEAL, BotFishHairstyle.BOB))
                val created = roster.state.value
                assertEquals("QA Bot", created.context.botName)
                assertEquals(2, created.roster.size)
                assertEquals(BotFishColor.TEAL, created.appearance.color)
                assertNotSame(mainDriver, created.driver)
                created.context.botID
            }
            open().use { reopened ->
                assertEquals(newId, reopened.state.value.context.botID)
                assertEquals("QA Bot", reopened.state.value.context.botName)
                assertEquals(2, reopened.state.value.roster.size)
            }
        }
    }

    @Test
    fun messageActivityPersistsLastMessageAtToRosterAndSurvivesReopen() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("bot-last-msg-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val root = directory.newFolder()
        val database = File(root, "bot-last-msg.sqlite")
        var now = 1_764_000_000_000L
        val clock = { now += 1_000L; now }
        BotDomainStore(JdbcBotSqlDriver.open(database)).use { store ->
            var notifyActivity: (String, Long) -> Unit = { _, _ -> }
            fun open() = AppBotRosterController(AppBotProfileStore(root, clock), clock, prefs) { id ->
                AppBotChatDriver(
                    store = store,
                    transport = LocalBotSessionTransport(clock = clock),
                    botId = id,
                    clock = clock,
                    onMessageActivity = { ts -> notifyActivity(id, ts) },
                )
            }
            val expectedTimestamp = open().use { roster ->
                notifyActivity = roster::recordMessageActivity
                val mainBefore = roster.state.value.roster.single { it.id == AppBotRoster.DEFAULT_BOT_ID }
                assertNull(mainBefore.lastMessageAt)

                val mainDriver = roster.state.value.driver
                mainDriver.perform(
                    BotUserAction(
                        nonce = "activity-nonce-1",
                        botID = AppBotRoster.DEFAULT_BOT_ID,
                        kind = BotUserActionKind.CHAT,
                        text = "hello drawer timestamp",
                    ),
                )
                // Wait for the assistant reply turn to settle so background activity updates
                // complete before snapshotting expectedTimestamp and reopening from disk.
                var attempts = 0
                while ((mainDriver.history(null, 20).rows.none { it.role == "assistant" } || roster.hasAnyBusyTurn()) && attempts < 100) {
                    kotlinx.coroutines.delay(10)
                    attempts++
                }
                val mainAfter = roster.state.value.roster.single { it.id == AppBotRoster.DEFAULT_BOT_ID }
                assertNotNull("lastMessageAt must be populated after chat turn", mainAfter.lastMessageAt)

                // Monotonic guard: an older timestamp must never regress lastMessageAt.
                val latest = mainAfter.lastMessageAt!!
                roster.recordMessageActivity(AppBotRoster.DEFAULT_BOT_ID, latest - 5_000L)
                assertEquals(latest, roster.state.value.roster.single { it.id == AppBotRoster.DEFAULT_BOT_ID }.lastMessageAt)
                latest
            }
            open().use { reopened ->
                val persisted = reopened.state.value.roster.single { it.id == AppBotRoster.DEFAULT_BOT_ID }
                assertEquals(expectedTimestamp, persisted.lastMessageAt)
            }
        }
    }
}
