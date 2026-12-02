// Regression tests for BUG-AND-607: BotInfo data icons, BotDrawer avatar status
// badges, and BotWorkCard checklist/link icon parity with iOS.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotRowBody
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotRowKind
import com.phonedsh.bot.rows.BotRowProvenance
import com.phonedsh.bot.rows.BotWidgetCardType
import com.phonedsh.ui.SpecFixtures
import com.phonedsh.ui.bot.driver.BotChatModel
import com.phonedsh.ui.bot.driver.FixtureBotChatDriver
import com.phonedsh.ui.bot.page.chat.BotLinkIconKind
import com.phonedsh.ui.bot.page.chat.BotWorkCardView
import com.phonedsh.ui.bot.page.chat.botLinkIconVector
import com.phonedsh.ui.bot.page.chat.linkIconKind
import com.phonedsh.ui.bot.page.drawer.BotDrawer
import com.phonedsh.ui.bot.page.drawer.BotListBadge
import com.phonedsh.ui.bot.page.drawer.BotPageFixtures
import com.phonedsh.ui.bot.page.drawer.botDrawerBadgeTag
import com.phonedsh.ui.bot.page.drawer.botListBadgeVector
import com.phonedsh.ui.bot.page.info.BotInfoEntryIcon
import com.phonedsh.ui.bot.page.info.botInfoEntryIconVector
import com.phonedsh.ui.bot.state.BotActivity
import com.phonedsh.ui.bot.state.BotActivityStatus
import com.phonedsh.ui.bot.state.BotRosterRuntimeState
import com.phonedsh.ui.bot.state.BotUICardContent
import com.phonedsh.ui.bot.state.BotUICardKind
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.theme.PdshTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class BotIconParityTest {
    @get:Rule
    val compose = createComposeRule()

    private val fish: BotFishSlot = { _, _, _, size, _, modifier ->
        Box(modifier.size(size).testTag("test.avatar.fish"))
    }

    @Test
    fun `BotInfo data section icons match iOS symbols and parse cleanly`() {
        assertEquals("brain", BotInfoEntryIcon.BRAIN.sfSymbol)
        assertEquals("repeat", BotInfoEntryIcon.REPEAT.sfSymbol)
        assertEquals("checkmark.shield", BotInfoEntryIcon.CHECKMARK_SHIELD.sfSymbol)
        assertEquals("key", BotInfoEntryIcon.KEY.sfSymbol)

        BotInfoEntryIcon.entries.forEach { icon ->
            val vector = botInfoEntryIconVector(icon, Color.Black)
            assertTrue("vector ${icon.name} should have path nodes", vector.root.size > 0)
        }
    }

    @Test
    fun `BotListBadge maps every runtime state and renders corner badges in BotDrawer`() {
        val base = BotPageFixtures.rosterEntry().copy(
            unreadCount = 0,
            runtime = BotRosterRuntimeState(),
        )
        assertNull(BotListBadge.from(base))
        assertEquals(
            BotListBadge.WAITING,
            BotListBadge.from(base.copy(runtime = BotRosterRuntimeState(pendingApprovalCount = 1))),
        )
        assertEquals(
            BotListBadge.WAITING,
            BotListBadge.from(base.copy(runtime = BotRosterRuntimeState(fishState = BotFishLifecycle.ALERTING))),
        )
        assertEquals(
            BotListBadge.WORKING,
            BotListBadge.from(
                base.copy(
                    runtime = BotRosterRuntimeState(
                        isRunning = true,
                        activity = BotActivity(status = BotActivityStatus.TOOL_RUNNING),
                    ),
                ),
            ),
        )
        assertEquals(
            BotListBadge.STREAMING,
            BotListBadge.from(
                base.copy(
                    runtime = BotRosterRuntimeState(
                        isRunning = true,
                        activity = BotActivity(status = BotActivityStatus.STREAMING),
                    ),
                ),
            ),
        )
        assertEquals(
            BotListBadge.THINKING,
            BotListBadge.from(base.copy(runtime = BotRosterRuntimeState(isRunning = true))),
        )
        assertEquals(
            BotListBadge.DONE,
            BotListBadge.from(base.copy(runtime = BotRosterRuntimeState(fishState = BotFishLifecycle.DONE))),
        )
        assertEquals(
            BotListBadge.UNREAD,
            BotListBadge.from(base.copy(unreadCount = 3)),
        )
        assertEquals(
            BotListBadge.SLEEPING,
            BotListBadge.from(base.copy(runtime = BotRosterRuntimeState(fishState = BotFishLifecycle.SLEEPING))),
        )

        BotListBadge.entries.forEach { badge ->
            val vector = botListBadgeVector(badge, Color.White)
            assertTrue("badge ${badge.name} should have path nodes", vector.root.size > 0)
        }

        val waiting = base.copy(
            id = "bot-waiting",
            name = "待审批 Bot",
            isMainBot = true,
            runtime = BotRosterRuntimeState(pendingApprovalCount = 1),
        )
        val sleeping = base.copy(
            id = "bot-sleeping",
            name = "休息 Bot",
            isMainBot = false,
            runtime = BotRosterRuntimeState(fishState = BotFishLifecycle.SLEEPING),
        )
        val idle = base.copy(
            id = "bot-idle",
            name = "空闲 Bot",
            isMainBot = false,
            runtime = BotRosterRuntimeState(fishState = BotFishLifecycle.IDLE),
        )
        compose.setContent {
            PdshTheme {
                BotDrawer(
                    entries = listOf(waiting, sleeping, idle),
                    selection = waiting.id,
                    onIntent = {},
                    fish = fish,
                    now = BotPageFixtures.pinnedNow,
                )
            }
        }
        compose.onNodeWithTag(botDrawerBadgeTag(waiting.id), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(botDrawerBadgeTag(sleeping.id), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(botDrawerBadgeTag(idle.id), useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `BotWorkCardView link icons and checklist checkboxes match iOS semantics`() {
        assertEquals(BotLinkIconKind.DOC, linkIconKind("doc"))
        assertEquals(BotLinkIconKind.REPO, linkIconKind("repo"))
        assertEquals(BotLinkIconKind.ARTICLE, linkIconKind("article"))
        assertEquals(BotLinkIconKind.VIDEO, linkIconKind("video"))
        assertEquals(BotLinkIconKind.TOOL, linkIconKind("tool"))
        assertEquals(BotLinkIconKind.WEB, linkIconKind("other"))

        listOf(BotLinkIconKind.REPO, BotLinkIconKind.VIDEO, BotLinkIconKind.TOOL).forEach { kind ->
            val vector = botLinkIconVector(kind, Color.Black)
            assertTrue("link icon ${kind.name} should have path nodes", vector.root.size > 0)
        }

        val provenance = BotRowProvenance(
            eventIDs = listOf("e1"),
            trust = BotRowProvenance.MODEL,
            tainted = false,
        )
        val linkBody = BotRowBody(
            type = BotRowBodyType.WIDGET,
            cardType = BotWidgetCardType.LINK,
            additionalProperties = mapOf(
                "title" to JsonString("参考资料"),
                "links" to JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "id" to JsonString("v1"),
                                "kind" to JsonString("video"),
                                "title" to JsonString("演示视频"),
                                "url" to JsonString("https://example.com/video"),
                            ),
                        ),
                        JsonObject(
                            mapOf(
                                "id" to JsonString("r1"),
                                "kind" to JsonString("repo"),
                                "title" to JsonString("代码仓"),
                                "url" to JsonString("https://example.com/repo"),
                            ),
                        ),
                        JsonObject(
                            mapOf(
                                "id" to JsonString("t1"),
                                "kind" to JsonString("tool"),
                                "title" to JsonString("调试工具"),
                                "url" to JsonString("https://example.com/tool"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val linkRow = BotRow(
            id = "row-link",
            botID = "main",
            seq = 1L,
            updatedSeq = 1L,
            kind = BotRowKind.MESSAGE,
            role = "assistant",
            body = linkBody,
            provenance = provenance,
            streaming = false,
            createdAt = 1L,
        )
        val checklistBody = BotRowBody(
            type = BotRowBodyType.WIDGET,
            cardType = BotWidgetCardType.CHECKLIST,
            additionalProperties = mapOf(
                "title" to JsonString("发布清单"),
                "items" to JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "id" to JsonString("c1"),
                                "text" to JsonString("已完成项"),
                                "done" to JsonBool(true),
                            ),
                        ),
                        JsonObject(
                            mapOf(
                                "id" to JsonString("c2"),
                                "text" to JsonString("未完成项"),
                                "done" to JsonBool(false),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val checklistRow = BotRow(
            id = "row-check",
            botID = "main",
            seq = 2L,
            updatedSeq = 2L,
            kind = BotRowKind.MESSAGE,
            role = "assistant",
            body = checklistBody,
            provenance = provenance,
            streaming = false,
            createdAt = 2L,
        )
        val driver = FixtureBotChatDriver.fromJson(
            fixtures = SpecFixtures.repoJson("spec/ui/v1/bot/golden/fixtures.json"),
            scenario = "link",
        )
        val snapshot = BotChatModel(
            context = BotUiContext(botID = "main", botName = "主 Bot"),
            driver = driver,
            clock = { 1L },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isMainBot = true,
        ).state.value
        compose.setContent {
            PdshTheme {
                Column {
                    BotWorkCardView(
                        row = linkRow,
                        card = BotUICardContent(kind = BotUICardKind.LINK, body = linkRow.body),
                        state = snapshot,
                        onChecklistProgress = { _, _, _ -> },
                        onChecklistSend = { _, _, _, _ -> },
                        onApproval = { _, _ -> },
                        onOpenUrl = {},
                        onInteraction = {},
                    )
                    BotWorkCardView(
                        row = checklistRow,
                        card = BotUICardContent(kind = BotUICardKind.CHECKLIST, body = checklistRow.body),
                        state = snapshot,
                        onChecklistProgress = { _, _, _ -> },
                        onChecklistSend = { _, _, _, _ -> },
                        onApproval = { _, _ -> },
                        onOpenUrl = {},
                        onInteraction = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("bot.link.open.v1").assertIsDisplayed()
        compose.onNodeWithTag("bot.link.open.r1").assertIsDisplayed()
        compose.onNodeWithTag("bot.link.open.t1").assertIsDisplayed()
        compose.onNodeWithTag("bot.checklist.item.c1").assertIsDisplayed()
        compose.onNodeWithTag("bot.checklist.item.c2").assertIsDisplayed()
    }
}
