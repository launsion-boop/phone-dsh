// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

// Compose UI tests for every P0 card and the header/empty states. The rows come
// from the shared fixture export (`spec/ui/v1/bot/golden/fixtures.json`) through
// the real model and K3 derivations; no test builds a look-alike card.
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotApprovalDecision
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.ui.SpecFixtures
import com.phonedsh.ui.bot.driver.BotChatModel
import com.phonedsh.ui.bot.driver.FixtureBotChatDriver
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.theme.PdshTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class BotChatPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val fixtures = SpecFixtures.repoJson("spec/ui/v1/bot/golden/fixtures.json")
    private val now = 1_760_000_000_000L

    private val fish: BotFishSlot = { _, _, crowned, size, _, modifier ->
        Box(
            modifier
                .size(size)
                .testTag(if (crowned) "test.fish.crowned" else "test.fish"),
        )
    }

    private class Harness(
        val model: BotChatModel,
        val driver: FixtureBotChatDriver,
        val documents: MutableList<BotRow>,
        val paths: MutableList<String>,
        val urls: MutableList<String>,
    )

    private fun harness(
        scenario: String,
        results: List<BotActionResult> = emptyList(),
        approvalScope: String? = null,
        botName: String = "主 Bot",
    ): Harness {
        val driver = FixtureBotChatDriver.fromJson(
            fixtures = approvalScope?.let(::fixturesWithApprovalScope) ?: fixtures,
            scenario = scenario,
            actionResults = results,
        )
        val model = BotChatModel(
            context = BotUiContext(botID = "main", botName = botName),
            driver = driver,
            clock = { now },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        )
        model.start()
        return Harness(model, driver, mutableListOf(), mutableListOf(), mutableListOf())
    }

    private fun fixturesWithApprovalScope(scope: String?): JsonObject {
        val exported = fixtures.members["exported"] as JsonArray
        val rows = exported.values.map { scenarioValue ->
            val scenario = scenarioValue as JsonObject
            if (scenario.members["scenario"] != JsonString("approval")) return@map scenarioValue
            val scenarioMembers = LinkedHashMap(scenario.members)
            val rowValues = (scenario.members["rows"] as JsonArray).values.map { rowValue ->
                val row = rowValue as JsonObject
                val rowMembers = LinkedHashMap(row.members)
                val body = row.members["body"] as JsonObject
                rowMembers["body"] = JsonObject(LinkedHashMap(body.members).apply {
                    if (scope == null) {
                        remove("alwaysScope")
                    } else {
                        this["alwaysScope"] = JsonString(scope)
                    }
                })
                JsonObject(rowMembers)
            }
            scenarioMembers["rows"] = JsonArray(rowValues)
            JsonObject(scenarioMembers)
        }
        return JsonObject(LinkedHashMap(fixtures.members).apply { this["exported"] = JsonArray(rows) })
    }

    private fun fixturesWithDocumentFallback(): JsonObject {
        val exported = fixtures.members["exported"] as JsonArray
        val rows = exported.values.map { scenarioValue ->
            val scenario = scenarioValue as JsonObject
            if (scenario.members["scenario"] != JsonString("document")) return@map scenarioValue
            val scenarioMembers = LinkedHashMap(scenario.members)
            val rowValues = (scenario.members["rows"] as JsonArray).values.map { rowValue ->
                val row = rowValue as JsonObject
                val rowMembers = LinkedHashMap(row.members)
                val body = row.members["body"] as JsonObject
                rowMembers["body"] = JsonObject(LinkedHashMap(body.members).apply {
                    remove("content")
                    remove("summary")
                    remove("toc")
                    remove("docTypeLabel")
                    this["docKind"] = JsonString("unknown")
                    this["fileName"] = JsonString("unknown-format.bin")
                })
                JsonObject(rowMembers)
            }
            scenarioMembers["rows"] = JsonArray(rowValues)
            JsonObject(scenarioMembers)
        }
        return JsonObject(LinkedHashMap(fixtures.members).apply { this["exported"] = JsonArray(rows) })
    }

    private fun show(
        harness: Harness,
        onDrawer: () -> Unit = {},
        onInfo: () -> Unit = {},
        onConnectDevice: () -> Unit = {},
        onOpenSettings: () -> Unit = {},
    ) {
        val model = harness.model
        compose.setContent {
            PdshTheme(darkTheme = false) {
                WithBotPageActive(true) {
                    val state by model.state.collectAsState()
                    BotChatPage(
                        state = state,
                        fish = fish,
                        onDraftChange = model::setDraft,
                        onSend = model::send,
                        onStop = model::stop,
                        onAnswer = model::answer,
                        onDismiss = model::dismiss,
                        onApproval = model::decide,
                        onChecklistProgress = model::noteChecklistProgress,
                        onChecklistSend = model::sendChecklist,
                        onLoadHistory = model::loadHistory,
                        onTick = { model.tick() },
                        onInteraction = model::noteInteraction,
                        onOpenInfo = onInfo,
                        onConnectDevice = onConnectDevice,
                        onOpenSettings = onOpenSettings,
                        onAttach = {},
                        onRemoveAttachment = model::removeDraftAttachment,
                        onDismissAttachmentNotice = model::dismissAttachmentNotice,
                        onOpenDrawer = onDrawer,
                        onOpenDocument = { harness.documents.add(it) },
                        onOpenPath = { harness.paths.add(it) },
                        onOpenUrl = { harness.urls.add(it) },
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `question card renders and an answer emits cardAnswer`() {
        val harness = harness("question")
        show(harness)
        compose.onNodeWithText("要把这份整理好的内容保存到哪里？").assertIsDisplayed()
        compose.onNodeWithText("建议").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.choiceOption("library")).performClick()
        compose.waitForIdle()
        val action = harness.driver.performed.single()
        assertEquals(BotUserActionKind.CARD_ANSWER, action.kind)
        assertEquals("library", action.optionID)
        compose.onNodeWithTag(BotChatTags.CARD_SETTLED).assertIsDisplayed()
        compose.onAllNodes(hasTestTag(BotChatTags.choiceOption("library"))).assertCountEquals(0)
    }

    @Test
    fun `steps card has no dismiss control`() {
        val harness = harness("steps")
        show(harness)
        compose.onNodeWithText("查看验收结果").assertIsDisplayed()
        compose.onAllNodes(hasTestTag(BotChatTags.CHOICE_DISMISS)).assertCountEquals(0)
        compose.onNodeWithTag(BotChatTags.choiceOption("pr")).performClick()
        compose.waitForIdle()
        assertEquals("pr", harness.driver.performed.single().optionID)
    }

    @Test
    fun `a suggested next step is laid out on one line with an ellipsis`() {
        show(harness("steps"))
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("查看验收结果").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult,
        ) { it(layouts) }
        val input = layouts.single().layoutInput
        assertEquals(1, input.maxLines)
        assertEquals(androidx.compose.ui.text.style.TextOverflow.Ellipsis, input.overflow)
    }

    @Test
    fun `question dismiss emits cardDismiss`() {
        val harness = harness("question")
        show(harness)
        compose.onNodeWithTag(BotChatTags.CHOICE_DISMISS).performClick()
        compose.waitForIdle()
        assertEquals(BotUserActionKind.CARD_DISMISS, harness.driver.performed.single().kind)
        compose.onNodeWithTag(BotChatTags.CARD_SETTLED).assertIsDisplayed()
        compose.onNodeWithText("已关闭", substring = true).assertExists()
    }

    @Test
    fun `task card renders its running tag and folds its steps`() {
        val harness = harness("task")
        show(harness)
        compose.onNodeWithText("整理并验证发布材料").assertIsDisplayed()
        compose.onNodeWithText("进行中").assertIsDisplayed()
        compose.onAllNodes(hasTestTag(BotChatTags.TASK_VERIFICATION)).assertCountEquals(0)
        compose.onNodeWithTag(BotChatTags.TASK_TOGGLE).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.TASK_STEPS).assertIsDisplayed()
        compose.onNodeWithText("运行验证").assertIsDisplayed()
    }

    @Test
    fun `attachment card opens its path`() {
        val harness = harness("attachment")
        show(harness)
        compose.onNodeWithText("phone-dsh-report.pdf").assertIsDisplayed()
        compose.onNodeWithText("暂无内容预览").assertIsDisplayed()
        compose.onNodeWithText("PDF").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.ATTACHMENT_OPEN).performClick()
        compose.waitForIdle()
        assertEquals(listOf("/tmp/phone-dsh-report.pdf"), harness.paths)
    }

    @Test
    fun `document card opens the row and lists its contents`() {
        val harness = harness("document")
        show(harness)
        compose.onNodeWithText("phoneDSH Bot 验收报告").assertIsDisplayed()
        compose.onNodeWithText("Markdown").assertIsDisplayed()
        compose.onNodeWithText("18 kB").assertIsDisplayed()
        compose.onNodeWithText("Steering", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.DOCUMENT_OPEN).performClick()
        compose.waitForIdle()
        assertEquals(listOf("card-document"), harness.documents.map { it.id })
    }

    @Test
    fun `document fallback uses truthful missing content and unknown type labels`() {
        val driver = FixtureBotChatDriver.fromJson(fixturesWithDocumentFallback(), scenario = "document")
        val model = BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { now },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        )
        model.start()
        val harness = Harness(model, driver, mutableListOf(), mutableListOf(), mutableListOf())
        show(harness)
        compose.onNodeWithText("暂无内容预览").assertIsDisplayed()
        compose.onNodeWithText("unknown-format.bin").assertIsDisplayed()
        compose.onNodeWithText("文档").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.DOCUMENT_OPEN).performClick()
        compose.waitForIdle()
        assertEquals(listOf("card-document"), harness.documents.map { it.id })
    }

    @Test
    fun `progress card shows its percent and expands past four steps`() {
        val harness = harness("progress")
        show(harness)
        compose.onNodeWithText("42%").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.PROGRESS_MORE).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("创建 PR").assertIsDisplayed()
    }

    @Test
    fun `checklist toggles and sends its result as a chat action`() {
        val harness = harness("checklist")
        show(harness)
        compose.onNodeWithTag(BotChatTags.checklistItem("c2")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.CHECKLIST_SEND).performClick()
        compose.waitForIdle()
        val action = harness.driver.performed.single()
        assertEquals(BotUserActionKind.CHAT, action.kind)
        assertTrue(action.text.orEmpty().contains("发布前检查"))
        compose.onNodeWithTag(BotChatTags.CARD_SETTLED).assertIsDisplayed()
    }

    @Test
    fun `link card opens only the link's url`() {
        val harness = harness("link")
        show(harness)
        compose.onNodeWithTag(BotChatTags.linkOpen("docs")).performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://example.test/docs/cards"), harness.urls)
    }

    @Test
    fun `approval card emits allow once with the digest`() {
        val harness = harness("approval")
        show(harness)
        compose.onNodeWithText("rm -f /tmp/phone-dsh-old-report.pdf").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.APPROVAL_ONCE).performClick()
        compose.waitForIdle()
        val action = harness.driver.performed.single()
        assertEquals(BotUserActionKind.APPROVAL, action.kind)
        assertEquals("approval-fixture", action.approvalID)
        assertEquals("sha256:fixture", action.digest)
    }

    @Test
    fun `session approval labels its scope and emits the existing always decision`() {
        val harness = harness("approval", approvalScope = "session")
        show(harness)
        compose.onNodeWithText("始终允许仅对本次对话有效。").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.APPROVAL_ALWAYS).performClick()
        compose.waitForIdle()
        assertEquals(BotApprovalDecision.ALWAYS, harness.driver.performed.single().decision)
    }

    @Test
    fun `none approval hides continuous authorization and places allow on the right`() {
        val harness = harness("approval", approvalScope = "none")
        show(harness)
        compose.onNodeWithText("此操作不支持持续授权，仅可允许一次或拒绝。").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.APPROVAL_ALWAYS).assertDoesNotExist()
        val denyBounds = compose.onNodeWithTag(BotChatTags.APPROVAL_DENY).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val allowBounds = compose.onNodeWithTag(BotChatTags.APPROVAL_ONCE).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "once-only allow button must appear to the right of deny (deny=${denyBounds.left}, allow=${allowBounds.left})",
            allowBounds.left > denyBounds.left,
        )
        compose.onNodeWithTag(BotChatTags.APPROVAL_ONCE).performClick()
        compose.waitForIdle()
        assertEquals(BotApprovalDecision.ALLOW_ONCE, harness.driver.performed.single().decision)
    }

    private fun assertOnceOnlyFallback(scope: String?) {
        val driver = FixtureBotChatDriver.fromJson(
            fixtures = fixturesWithApprovalScope(scope),
            scenario = "approval",
        )
        val model = BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { now },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        )
        model.start()
        show(Harness(model, driver, mutableListOf(), mutableListOf(), mutableListOf()))
        compose.onNodeWithText("此操作不支持持续授权，仅可允许一次或拒绝。").assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.APPROVAL_ALWAYS).assertDoesNotExist()
        val denyBounds = compose.onNodeWithTag(BotChatTags.APPROVAL_DENY).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val allowBounds = compose.onNodeWithTag(BotChatTags.APPROVAL_ONCE).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(allowBounds.left > denyBounds.left)
    }

    @Test
    fun `missing alwaysScope falls back to once-only two-button layout`() {
        assertOnceOnlyFallback(null)
    }

    @Test
    fun `empty alwaysScope falls back to once-only two-button layout`() {
        assertOnceOnlyFallback("")
    }

    @Test
    fun `unrecognized alwaysScope falls back to once-only two-button layout`() {
        assertOnceOnlyFallback("unknown-future-scope")
    }

    @Test
    fun `automation routine run card renders its schedule and result`() {
        val harness = harness("automation")
        show(harness)
        compose.onNodeWithTag(BotChatTags.CARD_AUTOMATION).assertIsDisplayed()
        compose.onNodeWithText("晨间简报").assertIsDisplayed()
        compose.onNodeWithText("已完成").assertIsDisplayed()
        compose.onNodeWithText("上海时间（UTC+8）", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已整理 3 项需要你处理的工作。").assertIsDisplayed()
    }

    @Test
    fun `error and denial notices never enter the transcript`() {
        val error = harness("error")
        show(error)
        compose.onNodeWithTag(BotChatTags.EMPTY).assertIsDisplayed()
        compose.onAllNodes(hasTestTag(BotChatTags.CARD_NOTICE)).assertCountEquals(0)
    }

    @Test
    fun `empty state names the Bot and draws the fish`() {
        val harness = harness("empty")
        show(harness)
        compose.onNodeWithTag(BotChatTags.EMPTY).assertIsDisplayed()
        compose.onNodeWithText("嗨，我是 主 Bot").assertIsDisplayed()
        compose.onAllNodesWithTag("test.fish.crowned", useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun `a pending approval holds the header on waiting for you`() {
        val harness = harness("approval")
        show(harness)
        compose.onNodeWithTag(BotChatTags.ACTIVITY_LINE)
            .assertIsDisplayed()
            .assertContentDescriptionEquals("等你确认")
    }

    @Test
    fun `activity line exposes a long label exactly once`() {
        val label = "正在读取一个很长的真实文件名称并继续处理相关内容.txt"
        compose.setContent {
            PdshTheme {
                BotActivityLine(text = label, quiet = true, problem = false, pageActive = true)
            }
        }
        compose.onNodeWithTag(BotChatTags.ACTIVITY_LINE).assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.ACTIVITY_LINE).assertContentDescriptionEquals(label)
        compose.onAllNodes(hasContentDescription(label), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun `a problem and then a running turn drive the activity line`() {
        val harness = harness("chat")
        show(harness)
        compose.onAllNodes(hasTestTag(BotChatTags.ACTIVITY_LINE)).assertCountEquals(0)
        harness.model.beginTurn("turn-1")
        compose.waitForIdle()
        // Generic thinking placeholder is suppressed cleanly: no bubble, no bottom fish.
        compose.onAllNodes(hasTestTag(BotChatTags.ACTIVITY_LINE)).assertCountEquals(0)
        compose.onAllNodesWithTag(BotChatTags.ACTIVITY_BUBBLE, useUnmergedTree = true).assertCountEquals(0)
        harness.model.showProblem("实时更新失败：断线")
        harness.model.tick(now + com.phonedsh.ui.bot.state.BotTimers.ACTIVITY_MIN_VISIBLE)
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.ACTIVITY_LINE)
            .assertContentDescriptionEquals("实时更新失败：断线")
        compose.onAllNodesWithTag(BotChatTags.ACTIVITY_BUBBLE, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun `activity line renders clean bubble without bottom fish when concrete phrase is present`() {
        compose.setContent {
            PdshTheme {
                BotActivityLine(
                    text = "查东京天气",
                    quiet = true,
                    problem = false,
                    pageActive = true,
                    category = com.phonedsh.ui.bot.state.BotActivityCategory.SEARCHING,
                )
            }
        }
        val bubbleBounds = compose.onNodeWithTag(BotChatTags.ACTIVITY_BUBBLE, useUnmergedTree = true).getBoundsInRoot()
        assertEquals(0f, bubbleBounds.left.value, 1.0f)
        assertEquals(BotChatMetrics.ACTIVITY_BUBBLE_HEIGHT_PT, (bubbleBounds.bottom - bubbleBounds.top).value, 1.0f)
        compose.onNodeWithTag(BotChatTags.ACTIVITY_LINE).assertContentDescriptionEquals("查东京天气")
    }

    @Test
    fun `generic thinking and replying placeholders suppress bubble completely`() {
        val placeholders = listOf(
            "等待响应" to com.phonedsh.ui.bot.state.BotActivityCategory.THINKING,
            "思考中" to com.phonedsh.ui.bot.state.BotActivityCategory.THINKING,
            "正在思考…" to com.phonedsh.ui.bot.state.BotActivityCategory.THINKING,
            "整理思绪…" to com.phonedsh.ui.bot.state.BotActivityCategory.THINKING,
            "准备下一步…" to com.phonedsh.ui.bot.state.BotActivityCategory.THINKING,
            "正在回复" to com.phonedsh.ui.bot.state.BotActivityCategory.REPLYING,
            "正在回复…" to com.phonedsh.ui.bot.state.BotActivityCategory.REPLYING,
            "组织语言…" to com.phonedsh.ui.bot.state.BotActivityCategory.REPLYING,
            "写回复中…" to com.phonedsh.ui.bot.state.BotActivityCategory.REPLYING,
            "正在输入…" to com.phonedsh.ui.bot.state.BotActivityCategory.REPLYING,
        )
        for ((text, category) in placeholders) {
            assertEquals(
                "expected placeholder '$text' to be suppressed",
                "",
                botActivityDisplayText(text = text, category = category, problem = false),
            )
            assertEquals(
                "expected placeholder '$text' with duration suffix to be suppressed",
                "",
                botActivityDisplayText(text = "$text · 2 分钟", category = category, problem = false),
            )
        }
        assertEquals(
            "等你确认",
            botActivityDisplayText(
                text = "等你确认",
                category = com.phonedsh.ui.bot.state.BotActivityCategory.WAITING,
                problem = false,
            ),
        )
        assertEquals(38f, botActivityBandHeightDp(1.0f), 0.001f)
        assertEquals(49f, botActivityBandHeightDp(1.5f), 0.001f)
        assertEquals(-150f, botActivitySweepStartX(0f, 100f), 0.001f)
        assertEquals(50f, botActivitySweepStartX(1f, 100f), 0.001f)
    }

    @Test
    fun `reserved activity band never shifts composer and keeps header fish unpaused`() {
        val pausedHistory = mutableListOf<Boolean>()
        val trackingFish: BotFishSlot = { _, _, crowned, size, paused, modifier ->
            pausedHistory += paused
            Box(
                modifier
                    .size(size)
                    .testTag(if (crowned) "test.fish.crowned" else "test.fish"),
            )
        }
        val harness = harness("chat")
        compose.setContent {
            PdshTheme(darkTheme = false) {
                WithBotPageActive(true) {
                    val state by harness.model.state.collectAsState()
                    BotChatPage(
                        state = state,
                        fish = trackingFish,
                        onDraftChange = harness.model::setDraft,
                        onSend = harness.model::send,
                        onStop = harness.model::stop,
                        onAnswer = harness.model::answer,
                        onDismiss = harness.model::dismiss,
                        onApproval = harness.model::decide,
                        onChecklistProgress = harness.model::noteChecklistProgress,
                        onChecklistSend = harness.model::sendChecklist,
                        onLoadHistory = harness.model::loadHistory,
                        onTick = { harness.model.tick() },
                        onInteraction = harness.model::noteInteraction,
                        onOpenInfo = {},
                        onConnectDevice = {},
                        onAttach = {},
                        onRemoveAttachment = harness.model::removeDraftAttachment,
                        onDismissAttachmentNotice = harness.model::dismissAttachmentNotice,
                    )
                }
            }
        }
        compose.waitForIdle()
        val idleBandBounds = compose.onNodeWithTag(BotChatTags.ACTIVITY_BAND).getBoundsInRoot()
        val idleComposerBounds = compose.onNodeWithTag(BotChatTags.COMPOSER_INPUT).getBoundsInRoot()
        assertEquals(false, pausedHistory.last())

        harness.model.beginTurn("turn-1")
        compose.waitForIdle()
        val activeBandBounds = compose.onNodeWithTag(BotChatTags.ACTIVITY_BAND).getBoundsInRoot()
        val activeComposerBounds = compose.onNodeWithTag(BotChatTags.COMPOSER_INPUT).getBoundsInRoot()
        assertEquals(false, pausedHistory.last())
        assertEquals(idleBandBounds.top.value, activeBandBounds.top.value, 0.5f)
        assertEquals(idleBandBounds.bottom.value, activeBandBounds.bottom.value, 0.5f)
        assertEquals(idleComposerBounds.top.value, activeComposerBounds.top.value, 0.5f)
    }

    @Test
    fun `composer sends the draft and draws the local echo`() {
        val harness = harness("empty")
        show(harness)
        harness.model.setDraft("你好")
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.COMPOSER_SEND).performClick()
        compose.waitForIdle()
        val action = harness.driver.performed.single()
        assertEquals(BotUserActionKind.CHAT, action.kind)
        assertEquals("你好", action.text)
        compose.onNodeWithText("你好").assertIsDisplayed()
    }

    @Test
    fun `running with an empty draft turns the send key into stop`() {
        val harness = harness("chat")
        show(harness)
        harness.model.beginTurn("turn-1")
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.COMPOSER_STOP).performClick()
        compose.waitForIdle()
        assertEquals(listOf("turn-1"), harness.driver.stopCalls)
    }

    @Test
    fun `user attachments render their compact cards`() {
        val harness = harness("composerAttachments")
        show(harness)
        compose.onAllNodesWithTag(BotChatTags.MESSAGE_ATTACHMENT, useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithText("周报.pdf").assertIsDisplayed()
    }

    @Test
    fun `agent comm rows collapse to one line with the peer identity`() {
        val harness = harness("agentComm")
        show(harness)
        compose.onAllNodesWithTag(BotChatTags.AGENT_COMM_ROW).assertCountEquals(2)
        compose.onNodeWithText("小海 回复").assertIsDisplayed()
        compose.onNodeWithText("已传消息给 小海").assertIsDisplayed()
    }

    @Test
    fun `header controls call the drawer and info callbacks`() {
        var drawer = 0
        var info = 0
        val harness = harness("empty")
        show(harness, onDrawer = { drawer++ }, onInfo = { info++ })
        compose.onNodeWithTag(BotChatTags.DRAWER_OPEN).performClick()
        compose.onNodeWithTag(BotChatTags.INFO_OPEN).performClick()
        compose.runOnIdle {
            assertEquals(1, drawer)
            assertEquals(1, info)
        }
    }

    @Test
    fun `the header trailing gear opens settings directly and leading radio opens discover`() {
        val harness = harness("question")
        var settingsOpens = 0
        var discoverOpens = 0
        show(
            harness,
            onConnectDevice = { discoverOpens += 1 },
            onOpenSettings = { settingsOpens += 1 },
        )
        compose.onNodeWithTag(BotChatTags.CONNECT_DEVICE)
            .assertContentDescriptionEquals("发现")
            .performClick()
        compose.onNodeWithTag(BotChatTags.HEADER_MENU)
            .assertContentDescriptionEquals("设置")
            .performClick()
        compose.runOnIdle {
            assertEquals(1, discoverOpens)
            assertEquals(1, settingsOpens)
        }
        compose.onNodeWithText("跟进中 0 · 需要你处理 1").assertDoesNotExist()
    }

    @Test
    fun `model provider prompt banner renders above composer and routes to settings or dismisses`() {
        var prompt: com.phonedsh.ui.bot.driver.BotModelProviderPrompt? =
            com.phonedsh.ui.bot.driver.BotModelProviderPrompt.MISSING_PROVIDER
        var configuredTaps = 0
        val driver = FixtureBotChatDriver.fromJson(fixtures, "empty")
        val model = BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { now },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
            modelProviderPromptProvider = { prompt },
        )
        model.start()
        compose.setContent {
            PdshTheme(darkTheme = false) {
                WithBotPageActive(true) {
                    val state by model.state.collectAsState()
                    BotChatPage(
                        state = state,
                        fish = fish,
                        onDraftChange = model::setDraft,
                        onSend = model::send,
                        onStop = model::stop,
                        onAnswer = model::answer,
                        onDismiss = model::dismiss,
                        onApproval = model::decide,
                        onChecklistProgress = model::noteChecklistProgress,
                        onChecklistSend = model::sendChecklist,
                        onLoadHistory = model::loadHistory,
                        onTick = { model.tick() },
                        onInteraction = model::noteInteraction,
                        onOpenInfo = {},
                        onConnectDevice = {},
                        onAttach = {},
                        onRemoveAttachment = model::removeDraftAttachment,
                        onDismissAttachmentNotice = model::dismissAttachmentNotice,
                        onConfigureModelProvider = { configuredTaps += 1 },
                        onDismissModelProviderPrompt = model::dismissModelProviderPrompt,
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag(BotChatTags.PROVIDER_PROMPT).assertCountEquals(0)

        model.setDraft("你好大肥鱼")
        model.send()
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.PROVIDER_PROMPT).assertIsDisplayed()
        compose.onNodeWithText("还差一步：配好模型服务").assertIsDisplayed()
        assertEquals("你好大肥鱼", model.state.value.draft)
        assertTrue(driver.performed.isEmpty())

        compose.onNodeWithTag(BotChatTags.PROVIDER_DISMISS).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag(BotChatTags.PROVIDER_PROMPT).assertCountEquals(0)

        model.send()
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.PROVIDER_CONFIGURE).performClick()
        compose.waitForIdle()
        assertEquals(1, configuredTaps)
        compose.onAllNodesWithTag(BotChatTags.PROVIDER_PROMPT).assertCountEquals(0)

        prompt = null
        model.send()
        compose.waitForIdle()
        assertEquals(1, driver.performed.size)
        model.close()
    }

    @Test
    fun `user bubbles and bot cards respect single HomeMetrics contentInset without sticking to screen edge`() {
        val harness = harness("question")
        show(harness)

        val transcriptBounds = compose.onNodeWithTag(BotChatTags.TRANSCRIPT).getBoundsInRoot()
        val cardTitleBounds =
            compose.onNodeWithText("要把这份整理好的内容保存到哪里？", useUnmergedTree = true).getBoundsInRoot()
        val expectedCardLeftMargin =
            com.phonedsh.ui.HomeMetrics.CONTENT_INSET_PT + BotChatMetrics.CARD_PADDING_PT
        val actualCardLeftMargin = (cardTitleBounds.left - transcriptBounds.left).value
        assertEquals(
            "bot card must keep single HomeMetrics.contentInset leading margin (not 0dp or doubled)",
            expectedCardLeftMargin,
            actualCardLeftMargin,
            2.0f,
        )

        harness.model.setDraft("你好")
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.COMPOSER_SEND).performClick()
        compose.waitForIdle()

        val userTextBounds = compose.onNodeWithText("你好", useUnmergedTree = true).getBoundsInRoot()
        val expectedUserRightMargin =
            com.phonedsh.ui.HomeMetrics.CONTENT_INSET_PT + BotChatMetrics.BUBBLE_PAD_H_PT
        val actualUserRightMargin = (transcriptBounds.right - userTextBounds.right).value
        assertEquals(
            "user bubble must keep single HomeMetrics.contentInset trailing margin (not 0dp or doubled)",
            expectedUserRightMargin,
            actualUserRightMargin,
            2.0f,
        )
    }

    @Test
    fun `top-right leading header action opens Discover with Discover content description`() {
        val harness = harness("empty")
        show(harness)
        compose.onNodeWithTag(BotChatTags.CONNECT_DEVICE)
            .assertIsDisplayed()
            .assertContentDescriptionEquals("发现")
    }

    @Test
    fun `device connect card renders online dot and wires interactive actions without llm turn`() {
        val cardRow = com.phonedsh.bot.rows.BotRow(
            id = "card-dev-ui-1",
            botID = "device-hub",
            seq = 1L,
            updatedSeq = 1L,
            kind = com.phonedsh.bot.rows.BotRowKind.SEND_MESSAGE,
            role = "assistant",
            body = com.phonedsh.bot.rows.BotRowBody(
                type = com.phonedsh.bot.rows.BotRowBodyType.WIDGET,
                cardType = com.phonedsh.bot.rows.BotWidgetCardType.DEVICE_CONNECT,
                cardKey = "card-dev-ui-1",
                additionalProperties = mapOf(
                    "title" to JsonString("发现附近设备"),
                    "fallbackText" to JsonString("已连接 客厅电视；发现附近设备：卧室电视、Metalio E-Ink 4 Plus。"),
                    "connected" to JsonArray(listOf(
                        com.phonedsh.bot.BotJson.objectOf(
                            "id" to JsonString("adb:192.168.1.10:5555"),
                            "name" to JsonString("客厅电视"),
                            "category" to JsonString("tv"),
                            "transport" to JsonString("adb"),
                            "botId" to JsonString("bot-tv-living"),
                            "online" to com.phonedsh.agentcore.JsonBool(true),
                            "endpoint" to JsonString("192.168.1.10:5555"),
                        ),
                    )),
                    "candidates" to JsonArray(listOf(
                        com.phonedsh.bot.BotJson.objectOf(
                            "id" to JsonString("tv:192.168.1.22:5555"),
                            "name" to JsonString("卧室电视"),
                            "category" to JsonString("tv"),
                            "transport" to JsonString("adb"),
                            "address" to JsonString("192.168.1.22"),
                            "port" to com.phonedsh.agentcore.JsonNumber("5555"),
                            "connectable" to com.phonedsh.agentcore.JsonBool(true),
                        ),
                        com.phonedsh.bot.BotJson.objectOf(
                            "id" to JsonString("lan:metalio-01"),
                            "name" to JsonString("Metalio E-Ink 4 Plus"),
                            "category" to JsonString("metalio"),
                            "transport" to JsonString("open_device"),
                            "address" to JsonString("metalio-000001.example.test"),
                            "port" to com.phonedsh.agentcore.JsonNumber("8443"),
                            "connectable" to com.phonedsh.agentcore.JsonBool(true),
                        ),
                    )),
                    "troubleshooting" to JsonArray(listOf(
                        com.phonedsh.bot.BotJson.objectOf(
                            "code" to JsonString("permission_required"),
                            "label" to JsonString("需要开启蓝牙扫描权限"),
                            "action" to JsonString("open_ble_settings"),
                        ),
                        com.phonedsh.bot.BotJson.objectOf(
                            "code" to JsonString("manual_ip"),
                            "label" to JsonString("手动输入 IP 连接"),
                            "action" to JsonString("open_manual_adb"),
                        ),
                    )),
                ),
            ),
            provenance = com.phonedsh.bot.rows.BotRowProvenance(
                eventIDs = listOf("ev-card-1"),
                trust = "model",
                tainted = false,
            ),
            streaming = false,
            createdAt = now,
        )
        val companionFallback = com.phonedsh.bot.rows.BotRow(
            id = "fallback-card-dev-ui-1",
            botID = "device-hub",
            seq = 2L,
            updatedSeq = 2L,
            kind = com.phonedsh.bot.rows.BotRowKind.SEND_MESSAGE,
            role = "assistant",
            body = com.phonedsh.bot.rows.BotRowBody(
                type = com.phonedsh.bot.rows.BotRowBodyType.TEXT,
                additionalProperties = mapOf(
                    "text" to JsonString("已连接 客厅电视；发现附近设备：卧室电视、Metalio E-Ink 4 Plus。"),
                    "fallbackForCardID" to JsonString("card-dev-ui-1"),
                ),
            ),
            provenance = com.phonedsh.bot.rows.BotRowProvenance(
                eventIDs = listOf("ev-fb-1"),
                trust = "model",
                tainted = false,
            ),
            streaming = false,
            createdAt = now + 1,
        )
        val suppressedTrailing = com.phonedsh.bot.rows.BotRow(
            id = "d-trailing-1",
            botID = "device-hub",
            seq = 3L,
            updatedSeq = 3L,
            kind = com.phonedsh.bot.rows.BotRowKind.MESSAGE,
            role = "assistant",
            body = com.phonedsh.bot.rows.BotRowBody(
                type = com.phonedsh.bot.rows.BotRowBodyType.TEXT,
                additionalProperties = mapOf(
                    "text" to JsonString("已为您展示设备卡片"),
                    "suppressedByCardType" to JsonString("device_connect"),
                ),
            ),
            provenance = com.phonedsh.bot.rows.BotRowProvenance(
                eventIDs = listOf("ev-trail-1"),
                trust = "model",
                tainted = false,
            ),
            streaming = false,
            createdAt = now + 2,
        )

        // Verify render-only suppression: hidden when device_connect card is present, shown when absent (rollback).
        val visibleWithCard = com.phonedsh.ui.bot.state.BotUIRendering.visibleRows(
            listOf(cardRow, companionFallback, suppressedTrailing),
        )
        assertEquals(listOf("card-dev-ui-1"), visibleWithCard.map { it.id })
        val visibleWithoutCard = com.phonedsh.ui.bot.state.BotUIRendering.visibleRows(
            listOf(companionFallback, suppressedTrailing),
        )
        assertEquals(listOf("fallback-card-dev-ui-1", "d-trailing-1"), visibleWithoutCard.map { it.id })

        val syntheticFixtures = com.phonedsh.bot.BotJson.objectOf(
            "schemaVersion" to com.phonedsh.agentcore.JsonNumber("1"),
            "pinnedNow" to com.phonedsh.agentcore.JsonNumber(now.toString()),
            "exported" to JsonArray(listOf(
                com.phonedsh.bot.BotJson.objectOf(
                    "scenario" to JsonString("deviceConnect"),
                    "rows" to JsonArray(listOf(
                        cardRow.toJson(),
                        companionFallback.toJson(),
                        suppressedTrailing.toJson(),
                    )),
                ),
            )),
        )
        val driver = FixtureBotChatDriver.fromJson(
            fixtures = syntheticFixtures,
            scenario = "deviceConnect",
        )
        val model = BotChatModel(
            context = BotUiContext(botID = "device-hub", botName = "我的设备"),
            driver = driver,
            clock = { now },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = false,
        )
        model.start()

        val selectedBots = mutableListOf<String>()
        val connectedCandidates = mutableListOf<String>()
        val rescannedRowIds = mutableListOf<String>()
        var manualIpClicks = 0

        compose.setContent {
            PdshTheme(darkTheme = false) {
                WithBotPageActive(true) {
                    val state by model.state.collectAsState()
                    BotChatPage(
                        state = state,
                        fish = fish,
                        onDraftChange = model::setDraft,
                        onSend = model::send,
                        onStop = model::stop,
                        onAnswer = model::answer,
                        onDismiss = model::dismiss,
                        onApproval = model::decide,
                        onChecklistProgress = model::noteChecklistProgress,
                        onChecklistSend = model::sendChecklist,
                        onLoadHistory = model::loadHistory,
                        onTick = { model.tick() },
                        onInteraction = model::noteInteraction,
                        onOpenInfo = {},
                        onConnectDevice = {},
                        onAttach = {},
                        onRemoveAttachment = model::removeDraftAttachment,
                        onDismissAttachmentNotice = model::dismissAttachmentNotice,
                        onSelectBot = { selectedBots += it },
                        deviceCardActions = com.phonedsh.ui.bot.page.chat.BotDeviceCardActions(
                            onOpenBot = { selectedBots += it },
                            onOpenManualAdb = { manualIpClicks++ },
                            onOpenDiscover = {},
                            onConnectCandidate = { _, candidate -> connectedCandidates += candidate.id },
                            onRescan = { rowId, _, _ -> rescannedRowIds += rowId },
                        ),
                    )
                }
            }
        }
        compose.waitForIdle()

        // Companion fallback and suppressed trailing text are hidden while device_connect renders.
        compose.onAllNodes(hasTestTag(BotChatTags.row("fallback-card-dev-ui-1"))).assertCountEquals(0)
        compose.onAllNodes(hasTestTag(BotChatTags.row("d-trailing-1"))).assertCountEquals(0)

        // Tap 去对话 -> selects the bound bot.
        compose.onNodeWithTag("bot.card.device_connect.chat.bot-tv-living").performClick()
        // Tap 连接 on the TV candidate -> dispatches the native connect callback.
        compose.onNodeWithTag("bot.card.device_connect.connect.tv:192.168.1.22:5555").performClick()
        // Tap 重新扫描 -> runs the host-native rescan WITHOUT burning an LLM turn.
        compose.onNodeWithTag("bot.card.device_connect.rescan").performClick()
        compose.waitForIdle()

        assertEquals(listOf("bot-tv-living"), selectedBots)
        assertEquals(listOf("tv:192.168.1.22:5555"), connectedCandidates)
        assertEquals(listOf("card-dev-ui-1"), rescannedRowIds)
        assertEquals(0, manualIpClicks)
        assertTrue("Client-local actions must NEVER send an LLM chat turn", driver.performed.isEmpty())
    }

    @Test
    fun `a long Bot name keeps the composer placeholder on one line with a tail ellipsis`() {
        val longName = "Metalio 墨水屏-Metalio E-Ink 4 Plus 客厅书桌上的那一台"
        show(harness("question", botName = longName))

        val node = compose.onNodeWithTag(BotChatTags.COMPOSER_PLACEHOLDER, useUnmergedTree = true)
            .fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.single()

        // Robolectric's stand-in fonts do not measure real glyph widths, so the
        // ellipsis itself is a device check; this pins the layout contract that
        // produces it: one line, tail ellipsis, inside a bounded field width.
        assertEquals("the placeholder never wraps", 1, layout.lineCount)
        assertEquals(1, layout.layoutInput.maxLines)
        assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
        assertTrue("the field bounds the width", layout.layoutInput.constraints.hasBoundedWidth)
    }

    @Test
    fun `a Metalio hardware Bot empty state shows hardware welcome copy and quick prompts`() {
        val h = harness("empty", botName = "Metalio 墨水屏")
        val quickPrompts = mutableListOf<String>()
        val metalioSpec = com.phonedsh.ui.icon.HardwareAvatarSpec.forBot(
            botName = "Metalio 墨水屏",
            deviceKey = "metalio:192.168.1.40",
        )
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver provides { _, _ -> metalioSpec },
            ) {
                PdshTheme {
                    val state by h.model.state.collectAsState()
                    BotChatPage(
                        state = state,
                        fish = fish,
                        onDraftChange = h.model::setDraft,
                        onSend = h.model::send,
                        onStop = h.model::stop,
                        onAnswer = h.model::answer,
                        onDismiss = h.model::dismiss,
                        onApproval = h.model::decide,
                        onChecklistProgress = h.model::noteChecklistProgress,
                        onChecklistSend = h.model::sendChecklist,
                        onLoadHistory = h.model::loadHistory,
                        onTick = h.model::tick,
                        onInteraction = h.model::noteInteraction,
                        onOpenInfo = {},
                        onConnectDevice = {},
                        onAttach = {},
                        onRemoveAttachment = h.model::removeDraftAttachment,
                        onDismissAttachmentNotice = h.model::dismissAttachmentNotice,
                        onQuickPrompt = { quickPrompts += it },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("pdsh.bot.empty.prompt.0").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(listOf("看看墨水屏里装了哪些应用"), quickPrompts)
    }

    @Test
    fun `unconfigured empty Bot shows onboarding setup bubble and routes sign-in and api key`() {
        val h = harness("empty", botName = "小智 Bot")
        var signInClicks = 0
        var keyClicks = 0
        var needsSetup by mutableStateOf(true)
        compose.setContent {
            PdshTheme {
                val state by h.model.state.collectAsState()
                BotChatPage(
                    state = state,
                    fish = fish,
                    onDraftChange = h.model::setDraft,
                    onSend = h.model::send,
                    onStop = h.model::stop,
                    onAnswer = h.model::answer,
                    onDismiss = h.model::dismiss,
                    onApproval = h.model::decide,
                    onChecklistProgress = h.model::noteChecklistProgress,
                    onChecklistSend = h.model::sendChecklist,
                    onLoadHistory = h.model::loadHistory,
                    onTick = h.model::tick,
                    onInteraction = h.model::noteInteraction,
                    onOpenInfo = {},
                    onConnectDevice = {},
                    onAttach = {},
                    onRemoveAttachment = h.model::removeDraftAttachment,
                    onDismissAttachmentNotice = h.model::dismissAttachmentNotice,
                    onConfigureModelProvider = { keyClicks++ },
                    needsModelSetup = needsSetup,
                    onOpenSignIn = { signInClicks++ },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(BotChatTags.ONBOARDING_SETUP_BUBBLE).assertIsDisplayed()
        compose.onNodeWithTag(BotChatTags.ONBOARDING_SETUP_LOGIN).performClick()
        compose.onNodeWithTag(BotChatTags.ONBOARDING_SETUP_APIKEY).performClick()
        assertEquals(1, signInClicks)
        assertEquals(1, keyClicks)

        needsSetup = false
        compose.waitForIdle()
        compose.onAllNodes(hasTestTag(BotChatTags.ONBOARDING_SETUP_BUBBLE)).assertCountEquals(0)
    }
}
