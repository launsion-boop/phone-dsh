// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

// PC-20261215-bot-message-actions: Share / Regenerate in the long-press menu and
// the 「回到最新」 jump button. Rows go through the real fixture driver, model and page.
import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.ui.SpecFixtures
import com.phonedsh.ui.bot.driver.BotChatModel
import com.phonedsh.ui.bot.driver.FixtureBotChatDriver
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.state.BotFailedTurns
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.theme.PdshTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class BotMessageActionsTest {
    @get:Rule
    val compose = createComposeRule()

    private val fixtures = SpecFixtures.repoJson("spec/ui/v1/bot/golden/fixtures.json")
    private val fish: BotFishSlot = { _, _, _, size, _, modifier ->
        Box(modifier.size(size).testTag("test.fish"))
    }

    private fun rowJson(seq: Int, role: String, text: String, extra: Map<String, JsonValue> = emptyMap()): JsonValue =
        JsonObject(linkedMapOf<String, JsonValue>().apply {
            put("id", JsonString("r$seq"))
            put("botID", JsonString("main"))
            put("seq", BotJson.number(seq.toLong()))
            put("updatedSeq", BotJson.number(seq.toLong()))
            put("kind", JsonString(if (role == "user") "sendMessage" else "message"))
            put("role", JsonString(role))
            put("body", JsonObject(linkedMapOf<String, JsonValue>(
                "type" to JsonString("text"), "text" to JsonString(text),
            ).apply { putAll(extra) }))
            put("provenance", JsonObject(linkedMapOf<String, JsonValue>(
                "eventIDs" to JsonArray(listOf(JsonString("evt-$seq"))),
                "trust" to JsonString("model"),
                "tainted" to JsonBool(false),
            )))
            put("streaming", JsonBool(false))
            put("createdAt", BotJson.number(1_760_000_000_000L + seq))
        })

    private fun model(rows: List<JsonValue>): BotChatModel {
        val scenario = JsonObject(linkedMapOf<String, JsonValue>(
            "scenario" to JsonString("messageActions"),
            "rows" to JsonArray(rows),
        ))
        val exported = fixtures.members["exported"] as JsonArray
        val all = JsonObject(LinkedHashMap(fixtures.members).apply {
            this["exported"] = JsonArray(exported.values + scenario)
        })
        val driver = FixtureBotChatDriver.fromJson(fixtures = all, scenario = "messageActions", actionResults = emptyList())
        return BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { 1_760_000_100_000L },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        ).also { it.start() }
    }

    private fun show(m: BotChatModel, languageId: String? = null) {
        compose.setContent {
            PdshTheme(darkTheme = false, languageId = languageId) {
                WithBotPageActive(true) {
                    val state by m.state.collectAsState()
                    BotChatPage(
                        state = state, fish = fish,
                        onDraftChange = m::setDraft, onSend = m::send, onStop = m::stop,
                        onAnswer = m::answer, onDismiss = m::dismiss, onApproval = m::decide,
                        onChecklistProgress = m::noteChecklistProgress, onChecklistSend = m::sendChecklist,
                        onLoadHistory = m::loadHistory, onTick = { m.tick() },
                        onInteraction = m::noteInteraction, onOpenInfo = {}, onConnectDevice = {},
                        onAttach = {}, onRemoveAttachment = m::removeDraftAttachment,
                        onDismissAttachmentNotice = m::dismissAttachmentNotice,
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun longPress(rowId: String) {
        compose.onNodeWithTag(BotChatTags.row(rowId)).performTouchInput { longClick() }
        compose.waitForIdle()
    }

    private fun rows(vararg v: JsonValue): List<BotRow> = v.map { BotRow.fromJson(it) }

    private val attachment = mapOf<String, JsonValue>(
        "attachments" to JsonArray(listOf(JsonObject(linkedMapOf<String, JsonValue>(
            "name" to JsonString("a.txt"), "path" to JsonString("/tmp/a.txt"), "kind" to JsonString("text"),
            "size" to BotJson.number(3), "mime" to JsonString("text/plain"),
        )))),
    )

    @Test
    fun `regeneration targets only the latest answer with a resolvable user text`() {
        val u1 = rowJson(1, "user", "你好")
        val a1 = rowJson(2, "assistant", "答一")
        val u2 = rowJson(3, "user", "再来")
        val a2 = rowJson(4, "assistant", "答二")
        assertEquals("r4", BotFailedTurns.regeneration(rows(u1, a1, u2, a2))?.answerRowID)
        assertEquals("再来", BotFailedTurns.regeneration(rows(u1, a1, u2, a2))?.userText)
        assertNull(BotFailedTurns.regeneration(rows(u1, a1, u2)))
        assertNull(BotFailedTurns.regeneration(rows(a1)))
        assertNull(BotFailedTurns.regeneration(rows(rowJson(1, "user", "看这个", attachment), a1)))
    }

    @Test
    fun `menu offers copy share and view source on every text row and regenerate only on the latest answer`() {
        show(model(listOf(
            rowJson(1, "user", "你好"), rowJson(2, "assistant", "答一"),
            rowJson(3, "user", "再来"), rowJson(4, "assistant", "答二"),
        )))
        longPress("r3")
        listOf("复制", "分享", "查看来源").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onAllNodesWithText("重新生成").assertCountEquals(0)
    }

    @Test
    fun `latest answer shows regenerate and it resends the user text through the normal path`() {
        show(model(listOf(rowJson(1, "user", "你好"), rowJson(2, "assistant", "答一"))))
        longPress("r2")
        compose.onNodeWithText("重新生成").assertIsDisplayed().performClick()
        compose.waitForIdle()
        // The original plus the local echo of the re-sent text.
        compose.onAllNodesWithText("你好").assertCountEquals(2)
    }

    @Test
    fun `older answer and attachment-bearing user message hide regenerate`() {
        show(model(listOf(
            rowJson(1, "user", "你好"), rowJson(2, "assistant", "答一"),
            rowJson(3, "user", "再来"), rowJson(4, "assistant", "答二"),
        )))
        longPress("r2")
        compose.onAllNodesWithText("重新生成").assertCountEquals(0)
    }

    @Test
    fun `attachment user message hides regenerate on its answer`() {
        show(model(listOf(rowJson(1, "user", "看这个", attachment), rowJson(2, "assistant", "答一"))))
        longPress("r2")
        compose.onNodeWithText("分享").assertIsDisplayed()
        compose.onAllNodesWithText("重新生成").assertCountEquals(0)
    }

    @Test
    fun `share opens a system chooser carrying the message text`() {
        show(model(listOf(rowJson(1, "user", "你好"), rowJson(2, "assistant", "答一"))))
        longPress("r2")
        compose.onNodeWithText("分享").performClick()
        compose.waitForIdle()
        val started = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        val send = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("答一", send.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `english labels`() {
        show(model(listOf(rowJson(1, "user", "hi"), rowJson(2, "assistant", "hello"))), languageId = "en")
        longPress("r2")
        listOf("Copy", "Share", "Regenerate", "View source").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
    }

    private fun longConversation(): List<JsonValue> = (1..60).map {
        rowJson(it, if (it % 2 == 1) "user" else "assistant", "消息 $it " + "内容".repeat(40))
    }

    @Test
    fun `jump button hidden at the bottom shown after scrolling up and returns to the end`() {
        show(model(longConversation()))
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST).assertCountEquals(0)
        compose.onNodeWithTag(BotChatTags.TRANSCRIPT).performScrollToIndex(0)
        compose.waitForIdle()
        val button = compose.onNodeWithTag(BotChatTags.SCROLL_LATEST).assertIsDisplayed()
        compose.onNode(hasContentDescription("回到最新")).assertHasClickAction()
        val bounds = button.getBoundsInRoot()
        assertTrue("touch target >= 48dp: ${bounds.height}", bounds.height >= 48.dp)
        button.performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST).assertCountEquals(0)
    }

    @Test
    fun `jump button english description`() {
        show(model(longConversation()), languageId = "en")
        compose.onNodeWithTag(BotChatTags.TRANSCRIPT).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Jump to latest")).assertHasClickAction()
    }

    @Test
    fun `dot appears only for rows that arrive while the button is shown`() {
        var count by mutableIntStateOf(60)
        compose.setContent {
            PdshTheme(darkTheme = false) {
                val list = rememberLazyListState()
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize().testTag("list")) {
                        items(count) { BasicText("row $it", Modifier.height(80.dp)) }
                    }
                    BotJumpToLatest(state = list, rowCount = count)
                }
            }
        }
        compose.onNodeWithTag("list").performScrollToIndex(count - 1)
        compose.waitForIdle()
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST).assertCountEquals(0)
        compose.onNodeWithTag("list").performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.SCROLL_LATEST).assertIsDisplayed()
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST_DOT).assertCountEquals(0)
        count += 1
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.SCROLL_LATEST_DOT, useUnmergedTree = true).assertIsDisplayed()
    }

    /**
     * Regression (emulator 2026-12-15): with one very tall last item (a long AI
     * answer), the button hid itself mid-animation and its scope was cancelled,
     * so the scroll stopped about one screen short of the end.
     */
    @Test
    fun `jump reaches the true end even when the last item is taller than the screen`() {
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        compose.setContent {
            PdshTheme(darkTheme = false) {
                list = rememberLazyListState()
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize().testTag("list")) {
                        items(40) { BasicText("row $it", Modifier.height(80.dp)) }
                        item { BasicText("long answer", Modifier.height(2400.dp)) }
                    }
                    BotJumpToLatest(state = list, rowCount = 41)
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(BotChatTags.SCROLL_LATEST).assertIsDisplayed().performClick()
        // Frame by frame, so the button can recompose away mid-animation as on a device.
        repeat(600) { compose.mainClock.advanceTimeByFrame() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        org.junit.Assert.assertFalse("must reach the end of the list", list.canScrollForward)
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST).assertCountEquals(0)
    }
}
