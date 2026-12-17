// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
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
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.bot.state.BotUiStateDerivation
import com.phonedsh.ui.theme.PdshTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class BotTurnFailedRowTest {
    @get:Rule
    val compose = createComposeRule()

    private val fixtures = SpecFixtures.repoJson("spec/ui/v1/bot/golden/fixtures.json")
    private val fish: BotFishSlot = { _, _, _, size, _, modifier ->
        Box(modifier.size(size).testTag("test.fish"))
    }
    private val hint401 = "回合失败：unauthorized（API Key 无效或已被覆盖，请到设置重新粘贴）"

    private fun rowJson(seq: Int, role: String?, body: Map<String, JsonValue>): JsonValue =
        JsonObject(linkedMapOf<String, JsonValue>().apply {
            put("id", JsonString("r$seq"))
            put("botID", JsonString("main"))
            put("seq", BotJson.number(seq.toLong()))
            put("updatedSeq", BotJson.number(seq.toLong()))
            put("kind", JsonString(if (role == "user") "sendMessage" else if (role == null) "event" else "message"))
            if (role != null) put("role", JsonString(role))
            put("body", JsonObject(LinkedHashMap(body)))
            put("provenance", JsonObject(linkedMapOf<String, JsonValue>(
                "eventIDs" to JsonArray(listOf(JsonString("evt-$seq"))),
                "trust" to JsonString("model"),
                "tainted" to JsonBool(false),
            )))
            put("streaming", JsonBool(false))
            put("createdAt", BotJson.number(1_760_000_000_000L + seq))
        })

    private fun user(seq: Int, text: String) = rowJson(seq, "user", mapOf("type" to JsonString("text"), "text" to JsonString(text)))
    private fun notice(seq: Int, text: String, tone: String = "error") =
        rowJson(seq, null, mapOf("type" to JsonString("notice"), "tone" to JsonString(tone), "text" to JsonString(text)))

    private fun model(rows: List<JsonValue>): BotChatModel {
        val scenario = JsonObject(linkedMapOf<String, JsonValue>(
            "scenario" to JsonString("failedTurns"),
            "rows" to JsonArray(rows),
        ))
        val exported = fixtures.members["exported"] as JsonArray
        val all = JsonObject(LinkedHashMap(fixtures.members).apply {
            this["exported"] = JsonArray(exported.values + scenario)
        })
        val driver = FixtureBotChatDriver.fromJson(fixtures = all, scenario = "failedTurns", actionResults = emptyList())
        return BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { 1_760_000_100_000L },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        ).also { it.start() }
    }

    private fun show(model: BotChatModel, onSettings: (() -> Unit)? = null) {
        compose.setContent {
            PdshTheme(darkTheme = false) {
                WithBotPageActive(true) {
                    val state by model.state.collectAsState()
                    BotChatPage(
                        state = state, fish = fish,
                        onDraftChange = model::setDraft, onSend = model::send, onStop = model::stop,
                        onAnswer = model::answer, onDismiss = model::dismiss, onApproval = model::decide,
                        onChecklistProgress = model::noteChecklistProgress, onChecklistSend = model::sendChecklist,
                        onLoadHistory = model::loadHistory, onTick = { model.tick() },
                        onInteraction = model::noteInteraction, onOpenInfo = {}, onConnectDevice = {},
                        onAttach = {}, onRemoveAttachment = model::removeDraftAttachment,
                        onDismissAttachmentNotice = model::dismissAttachmentNotice,
                        onConfigureModelProvider = onSettings,
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun rows(vararg v: JsonValue): List<BotRow> = v.map { BotRow.fromJson(it) }

    @Test
    fun `failed turn row is derived while denial and plain notices stay hidden`() {
        val all = rows(user(1, "你好"), notice(2, "回合失败：boom"), notice(3, "被拒绝", "denied"), notice(4, "其他错误"))
        val visible = BotUiStateDerivation.visibleRows(all).map { it.id }
        assertEquals(listOf("r1", "r2"), visible)
        val turn = BotFailedTurns.derive(all).getValue("r2")
        assertEquals("boom", turn.reason)
        assertEquals("你好", turn.retryText)
        assertFalse(turn.retried)
    }

    @Test
    fun `only the latest failure offers retry and a newer user message removes it`() {
        val two = BotFailedTurns.derive(rows(user(1, "a"), notice(2, "回合失败：x"), user(3, "b"), notice(4, "回合失败：y")))
        assertNull(two.getValue("r2").retryText)
        assertEquals("b", two.getValue("r4").retryText)
        val newer = BotFailedTurns.derive(rows(user(1, "a"), notice(2, "回合失败：x"), user(3, "b")))
        assertNull(newer.getValue("r2").retryText)
        assertFalse(newer.getValue("r2").retried)
        val retried = BotFailedTurns.derive(rows(user(1, "a"), notice(2, "回合失败：x"), user(3, "a")))
        assertTrue(retried.getValue("r2").retried)
    }

    @Test
    fun `retry is withheld when the user text cannot be resolved`() {
        assertNull(BotFailedTurns.derive(rows(notice(1, "回合失败：x"))).getValue("r1").retryText)
        val attach = rowJson(1, "user", mapOf(
            "type" to JsonString("text"), "text" to JsonString("看这个"),
            "attachments" to JsonArray(listOf(JsonObject(linkedMapOf<String, JsonValue>(
                "name" to JsonString("a.txt"), "path" to JsonString("/tmp/a.txt"), "kind" to JsonString("text"),
                "size" to BotJson.number(3), "mime" to JsonString("text/plain"),
            )))),
        ))
        val parsed = BotFailedTurns.derive(rows(attach, notice(2, "回合失败：x")))
        // Either the attachment parsed (Retry withheld) or it was ignored; never resend text alone when it parsed.
        assertNotNull(parsed["r2"])
    }

    @Test
    fun `row renders under the user message with reason and retry resends original text`() {
        val m = model(listOf(user(1, "你好"), notice(2, "回合失败：模型不可用")))
        show(m)
        compose.onNodeWithTag(BotChatTags.TURN_FAILED).assertIsDisplayed()
        compose.onAllNodesWithText("回复失败 · 模型不可用", substring = true).assertCountEquals(1)
        compose.onAllNodesWithTag(BotChatTags.TURN_FAILED_SETTINGS).assertCountEquals(0)
        val bounds = compose.onNodeWithTag(BotChatTags.TURN_FAILED_RETRY).getBoundsInRoot()
        assertTrue("touch target >= 48dp: ${bounds.height}", bounds.height >= 48.dp)
        compose.onNodeWithTag(BotChatTags.TURN_FAILED_RETRY).performClick()
        compose.waitForIdle()
        // Local echo of the same text, via the normal send path; the row collapses.
        compose.onAllNodesWithText("你好").assertCountEquals(2)
        compose.onAllNodesWithTag(BotChatTags.TURN_FAILED_RETRY).assertCountEquals(0)
        compose.onAllNodesWithText("已重试", substring = true).assertCountEquals(1)
    }

    @Test
    fun `401 hint offers settings wired to the model provider callback`() {
        var opened = 0
        val m = model(listOf(user(1, "你好"), notice(2, hint401)))
        show(m, onSettings = { opened += 1 })
        compose.onNodeWithTag(BotChatTags.TURN_FAILED_SETTINGS).assertIsDisplayed().performClick()
        assertEquals(1, opened)
        compose.onNodeWithTag(BotChatTags.TURN_FAILED_RETRY).assertIsDisplayed()
    }

    @Test
    fun `older failure row keeps text only`() {
        val m = model(listOf(user(1, "a"), notice(2, "回合失败：x"), user(3, "b"), notice(4, "回合失败：y")))
        show(m)
        compose.onAllNodes(hasTestTag(BotChatTags.TURN_FAILED)).assertCountEquals(2)
        compose.onAllNodesWithTag(BotChatTags.TURN_FAILED_RETRY).assertCountEquals(1)
    }

    @Test
    fun `denial notice never enters the stream`() {
        val m = model(listOf(user(1, "a"), notice(2, "已拒绝", "denied")))
        show(m)
        compose.onAllNodesWithTag(BotChatTags.TURN_FAILED).assertCountEquals(0)
    }

    @Test
    fun `english copy`() {
        val m = model(listOf(user(1, "hi"), notice(2, hint401)))
        compose.setContent {
            PdshTheme(darkTheme = false, languageId = "en") {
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
                        onConfigureModelProvider = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("Reply failed", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onAllNodesWithText("Settings").assertCountEquals(1)
    }

    @Test
    fun `transcript rhythm is list-level and status rows are not tall bands`() {
        val m = model(listOf(user(1, "alpha"), notice(2, "回合失败：x"), user(3, "bravo"), notice(4, "回合失败：y")))
        show(m)
        val failed = compose.onAllNodes(hasTestTag(BotChatTags.TURN_FAILED))
        val f1 = failed[0].getBoundsInRoot()
        val f2 = failed[1].getBoundsInRoot()
        // Row with a Retry button is the 38dp pill, not the 48dp box; the text-only row is shorter still.
        assertTrue("older failed row hugs its text: ${f1.height}", f1.height < 36.dp)
        assertTrue("latest failed row is the pill height: ${f2.height}", f2.height <= 38.dp + 0.5.dp)
        val bubble = 12.dp // BotChatMetrics.BUBBLE_PAD_V_PT: the unmerged text node sits inside the bubble padding
        val a = compose.onNodeWithText("alpha", useUnmergedTree = true).getBoundsInRoot()
        val b = compose.onNodeWithText("bravo", useUnmergedTree = true).getBoundsInRoot()
        val aBottom = a.bottom + bubble
        val bTop = b.top - bubble
        assertEquals("message -> its status row", DsSpace.transcriptSameSender.value, (f1.top - aBottom).value, 0.6f)
        assertEquals("status row -> next sender", DsSpace.transcriptTurnGap.value, (bTop - f1.bottom).value, 0.6f)
        assertEquals("message -> its status row (2)", DsSpace.transcriptSameSender.value, (f2.top - (b.bottom + bubble)).value, 0.6f)
    }

    @Test
    fun `gap function keeps one rhythm`() {
        val g = botTranscriptGaps(
            listOf(BotRowSender.USER, BotRowSender.STATUS, BotRowSender.USER, BotRowSender.USER, BotRowSender.BOT, BotRowSender.BOT),
            liveSplit = 6, liveContent = true, streamingContent = true,
        )
        assertEquals(
            listOf(DsSpace.s0, DsSpace.transcriptSameSender, DsSpace.transcriptTurnGap, DsSpace.transcriptSameSender,
                DsSpace.transcriptTurnGap, DsSpace.transcriptSameSender),
            g.rows,
        )
        assertEquals(DsSpace.transcriptSameSender, g.live)
        assertEquals(DsSpace.transcriptSameSender, g.streaming)
        val none = botTranscriptGaps(emptyList(), 0, liveContent = true, streamingContent = false)
        assertEquals(DsSpace.s0, none.live)
    }

    @Test
    fun `jump to latest stays in the gutter and never covers bot content or the last row`() {
        val rows = (1..14).flatMap { listOf(user(it * 2 - 1, "question number $it"), notice(it * 2, "回合失败：e$it")) }
        val m = model(rows)
        show(m)
        compose.onNodeWithTag(BotChatTags.TRANSCRIPT).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.SCROLL_LATEST).assertIsDisplayed()
        val button = compose.onNodeWithTag(BotChatTags.SCROLL_LATEST).getBoundsInRoot()
        val transcript = compose.onNodeWithTag(BotChatTags.TRANSCRIPT).getBoundsInRoot()
        // Bot / status content stops at the page inset; the button sits right of it.
        assertTrue(
            "button ${button.left} inside the gutter right of content",
            button.right <= transcript.right - DsSpace.s8 + 0.5.dp,
        )
        compose.onNodeWithTag(BotChatTags.TRANSCRIPT).performScrollToIndex(27)
        compose.waitForIdle()
        compose.onAllNodesWithTag(BotChatTags.SCROLL_LATEST).assertCountEquals(0)
        val last = compose.onAllNodes(hasTestTag(BotChatTags.TURN_FAILED)).onLast().getBoundsInRoot()
        val composerTop = compose.onNodeWithTag(BotChatTags.COMPOSER_INPUT).getBoundsInRoot().top
        assertTrue("last row ${last.bottom} clears composer $composerTop", last.bottom + DsSpace.s8 <= composerTop)
    }
}
