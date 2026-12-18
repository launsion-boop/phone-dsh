// Tono 账号 page: the 云端任务 section (spec/v1/cloud-tasks.md §7).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.mutableStateOf
import com.phonedsh.ui.components.PdshDsTags
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class TonoAccountPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val footer = "开启后，你在其他已登录设备上留给这台手机的任务，会加密保存在云端，直到这台手机取走。" +
        "任务在这台手机上运行，需要权限时仍会照常询问你。"

    private fun show(
        facts: TonoAccountFacts,
        onSetCloudTasks: (Boolean) -> Unit = {},
        languageId: String? = "zh",
    ) {
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = facts,
                    onBack = {},
                    onRequestCode = {},
                    onSignIn = {},
                    onSignOut = {},
                    onSetCloudTasks = onSetCloudTasks,
                    languageId = languageId,
                )
            }
        }
    }

    private fun scrollTo(text: String) {
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_LIST).performScrollToNode(hasText(text))
    }

    @Test
    fun `the cloud task switch is off by default and its status defaults to localized off`() {
        val defaults = TonoAccountFacts()
        assertEquals(false, defaults.cloudTasksEnabled)
        assertEquals(null, defaults.cloudTasksStatus)
        assertEquals(null, defaults.cloudTasksStatusKind)
    }

    @Test
    fun `signed out the section shows only the switch and a tap asks the host to turn it on`() {
        val asked = ArrayList<Boolean>()
        show(TonoAccountFacts(available = true), onSetCloudTasks = { asked += it })

        scrollTo("云端任务")
        compose.onNodeWithText("手机号登录").assertExists()
        compose.onNodeWithText("云端任务").assertExists()
        // The switch says on or off; no status line and no footnote.
        compose.onNodeWithText("状态").assertDoesNotExist()
        compose.onNodeWithText("未开启").assertDoesNotExist()
        compose.onNodeWithText(footer).assertDoesNotExist()
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE).assertIsOff().performClick()

        assertEquals("the page reports the tap; the host owns the value", listOf(true), asked)
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE).assertIsOff()
    }

    @Test
    fun `signed in the same section shows the host's status and a tap asks to turn it off`() {
        val asked = ArrayList<Boolean>()
        show(
            TonoAccountFacts(
                available = true, signedIn = true, phoneHint = "1234",
                cloudTasksEnabled = true, cloudTasksStatusKind = TonoCloudTasksStatus.ON,
            ),
            onSetCloudTasks = { asked += it },
        )

        // The hero card, 已用用量 donut and 充值记录 head the list; 云端任务 is a plain switch.
        compose.onNodeWithText("Tono 账户").assertExists()
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_IDENTITY_PHONE).assertTextEquals("+86 •••• 1234")
        compose.onNodeWithText("已用用量").assertExists()
        compose.onNodeWithText("明细").assertDoesNotExist()
        compose.onNodeWithTag(TonoUsageTags.ORDERS_ROW).assertExists()
        scrollTo("云端任务")
        compose.onNodeWithText("已开启").assertDoesNotExist()
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE).assertIsOn().performClick()

        assertEquals(listOf(false), asked)
    }

    @Test
    fun `while a change is being applied the switch takes no tap`() {
        val asked = ArrayList<Boolean>()
        show(TonoAccountFacts(available = true, cloudTasksBusy = true), onSetCloudTasks = { asked += it })

        scrollTo("云端任务")
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE).performClick()

        assertEquals(emptyList<Boolean>(), asked)
    }

    @Test
    fun `english mode renders localized CTA buttons and default cloud tasks status when signed out`() {
        show(TonoAccountFacts(available = true, codeSent = true), languageId = "en")
        compose.onNodeWithText("Account & usage").assertExists()
        compose.onNodeWithText("Phone Sign-In").assertExists()
        compose.onNodeWithText("Get Code").assertExists()
        compose.onNodeWithText("Sign In").assertExists()
        scrollTo("Cloud Tasks")
        compose.onNodeWithText("Cloud Tasks").assertExists()
        compose.onNodeWithText("Status").assertDoesNotExist()
        compose.onNodeWithText("未开启").assertDoesNotExist()
    }

    @Test
    fun `english mode renders localized claim credits and sign out when signed in`() {
        show(
            TonoAccountFacts(
                available = true,
                signedIn = true,
                phoneHint = "1234",
                creditsShown = true,
                creditsAvailable = "10.00",
                creditsClaimable = true,
            ),
            languageId = "en",
        )
        compose.onNodeWithText("Tono account").assertExists()
        compose.onNodeWithText("Usage").assertExists()
        compose.onNodeWithText("Top-up history").assertExists()
        compose.onNodeWithText("Claim Credits").assertExists()
        scrollTo("Sign Out")
        compose.onNodeWithText("Sign Out").assertExists()
    }

    @Test
    fun `usage breakdown filters today, 7d and 30d windows and classifies routes`() {
        val today = LocalDate.of(2026, 12, 14)
        val items = listOf(
            TonoActivityItem(
                id = "usage:today",
                day = "2026-12-14",
                usage = true,
                microCredits = "3000000",
                routes = listOf(
                    TonoActivityRoute("llm.anthropic", "2000000"),
                    TonoActivityRoute("tts.cloud", "1000000"),
                ),
            ),
            TonoActivityItem(
                id = "usage:d5",
                day = "2026-12-10",
                usage = true,
                microCredits = "5000000",
                routes = listOf(
                    TonoActivityRoute("chat", "3000000"),
                    TonoActivityRoute("web_search", "2000000"),
                ),
            ),
            TonoActivityItem(
                id = "usage:d20",
                day = "2026-11-24",
                usage = true,
                microCredits = "4000000",
                routes = listOf(
                    TonoActivityRoute("call.pstn", "4000000"),
                ),
            ),
            TonoActivityItem(
                id = "usage:d40",
                day = "2026-11-01",
                usage = true,
                microCredits = "9000000",
                routes = listOf(
                    TonoActivityRoute("llm.openai", "9000000"),
                ),
            ),
            TonoActivityItem(
                id = "ledger:topup",
                day = "2026-12-14",
                usage = false,
                title = "充值",
                microCredits = "+30000000",
            ),
        )

        // Empty usage still shows all four standard legend rows with 0 / 0%.
        val emptyRes = TonoUsageBreakdown.compute(emptyList(), TonoUsageSpan.TODAY, today)
        assertTrue(emptyRes.isEmpty)
        assertEquals(
            listOf(TonoUsageCategory.CHAT, TonoUsageCategory.VOICE, TonoUsageCategory.SEARCH, TonoUsageCategory.CALL),
            emptyRes.slices.map { it.category },
        )
        assertTrue(emptyRes.slices.all { it.microCredits == BigInteger.ZERO && it.percent == 0 })

        val todayRes = TonoUsageBreakdown.compute(items, TonoUsageSpan.TODAY, today)
        assertEquals(BigInteger.valueOf(3_000_000L), todayRes.totalMicroCredits)
        assertEquals(4, todayRes.slices.size)
        assertEquals(BigInteger.valueOf(2_000_000L), todayRes.slices.first { it.category == TonoUsageCategory.CHAT }.microCredits)
        assertEquals(BigInteger.valueOf(1_000_000L), todayRes.slices.first { it.category == TonoUsageCategory.VOICE }.microCredits)
        assertEquals(BigInteger.ZERO, todayRes.slices.first { it.category == TonoUsageCategory.SEARCH }.microCredits)

        val weekRes = TonoUsageBreakdown.compute(items, TonoUsageSpan.SEVEN_DAYS, today)
        assertEquals(BigInteger.valueOf(8_000_000L), weekRes.totalMicroCredits)
        assertEquals(BigInteger.valueOf(5_000_000L), weekRes.slices.first { it.category == TonoUsageCategory.CHAT }.microCredits)
        assertEquals(BigInteger.valueOf(2_000_000L), weekRes.slices.first { it.category == TonoUsageCategory.SEARCH }.microCredits)

        val monthRes = TonoUsageBreakdown.compute(items, TonoUsageSpan.THIRTY_DAYS, today)
        assertEquals(BigInteger.valueOf(12_000_000L), monthRes.totalMicroCredits)
        assertEquals(4, monthRes.slices.size)
        assertTrue(monthRes.slices.all { it.percent in 1..100 })
    }

    @Test
    fun `donut card switches spans, focuses a category slice and opens top-up history sheet`() {
        val today = TonoUsageBreakdown.today()
        val older = today.minusDays(12)
        val activity = TonoActivityFacts(
            loaded = true,
            items = listOf(
                TonoActivityItem(
                    id = "u1",
                    day = today.toString(),
                    usage = true,
                    microCredits = "2000000",
                    routes = listOf(TonoActivityRoute("llm.anthropic", "2000000")),
                ),
                TonoActivityItem(
                    id = "u2",
                    day = older.toString(),
                    usage = true,
                    microCredits = "6000000",
                    routes = listOf(TonoActivityRoute("tts", "6000000")),
                ),
                TonoActivityItem(
                    id = "l1",
                    day = today.toString(),
                    usage = false,
                    title = "充值",
                    microCredits = "+30000000",
                ),
            ),
        )
        show(
            TonoAccountFacts(
                available = true,
                signedIn = true,
                phoneHint = "3912",
                creditsShown = true,
                creditsAvailable = "1,284.5",
                activity = activity,
            ),
        )

        // Default span is 30d -> total 8 credits (6 voice + 2 chat).
        compose.onNodeWithTag(TonoUsageTags.TOTAL, useUnmergedTree = true).assertTextEquals("8")
        // Tapping a legend row focuses that category in the center; tapping again clears it.
        compose.onNodeWithTag(TonoUsageTags.CATEGORY_PREFIX + "chat").performClick()
        compose.onNodeWithTag(TonoUsageTags.TOTAL, useUnmergedTree = true).assertTextEquals("2")
        compose.onNodeWithTag(TonoUsageTags.CATEGORY_PREFIX + "chat").performClick()
        compose.onNodeWithTag(TonoUsageTags.TOTAL, useUnmergedTree = true).assertTextEquals("8")

        // Switching to 今天 narrows to today's 2 credits only.
        compose.onNodeWithTag(TonoUsageTags.SPAN_PREFIX + "today").performClick()
        compose.onNodeWithTag(TonoUsageTags.TOTAL, useUnmergedTree = true).assertTextEquals("2")

        // Tapping 充值记录 opens the history sheet with the ledger record.
        compose.onNodeWithTag(TonoUsageTags.ORDERS_ROW).performClick()
        compose.onNodeWithTag(TonoUsageTags.ORDERS_SHEET).assertExists()
        compose.onNodeWithText("+30").assertExists()
    }

    @Test
    fun `english mode renders structured cloud tasks status enum without matching Chinese strings`() {
        show(
            TonoAccountFacts(
                available = true,
                signedIn = true,
                phoneHint = "1234",
                cloudTasksEnabled = true,
                cloudTasksStatus = "已开启",
                cloudTasksStatusKind = TonoCloudTasksStatus.ON,
            ),
            languageId = "en",
        )
        scrollTo("Cloud Tasks")
        compose.onNodeWithText("Status").assertDoesNotExist()
        compose.onNodeWithText("已开启").assertDoesNotExist()
    }

    @Test
    fun `english mode renders structured failed cloud tasks status`() {
        show(
            TonoAccountFacts(
                available = true,
                signedIn = true,
                phoneHint = "1234",
                cloudTasksEnabled = true,
                cloudTasksStatusKind = TonoCloudTasksStatus.FAILED,
            ),
            languageId = "en",
        )
        scrollTo("Cannot reach the cloud right now; will retry when returning to foreground")
        compose.onNodeWithText("Cannot reach the cloud right now; will retry when returning to foreground").assertExists()
    }

    // The inline action follows its input.

    private fun phoneInput() = compose.onNode(
        hasTestTag(PdshDsTags.FIELD_INPUT) and
            androidx.compose.ui.test.hasAnyAncestor(hasTestTag(UiPageTags.TONO_ACCOUNT_PHONE)),
    )

    private fun codeInput() = compose.onNode(
        hasTestTag(PdshDsTags.FIELD_INPUT) and
            androidx.compose.ui.test.hasAnyAncestor(hasTestTag(UiPageTags.TONO_ACCOUNT_CODE)),
    )

    @Test
    fun `get code is disabled until a number is typed and sends the trimmed number`() {
        val asked = ArrayList<String>()
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = TonoAccountFacts(available = true),
                    onBack = {}, onRequestCode = { asked += it }, onSignIn = {}, onSignOut = {},
                    languageId = "zh",
                )
            }
        }
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE).assertIsNotEnabled()
        phoneInput().performTextInput(" 13800000000 ")
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE).assertIsEnabled().performClick()
        assertEquals(listOf("13800000000"), asked)
        // No code field before a code was sent.
        compose.onAllNodesWithTag(UiPageTags.TONO_ACCOUNT_CODE).assertCountEquals(0)
    }

    @Test
    fun `sign in appears after the code is sent and only the pending action shows progress`() {
        val facts = mutableStateOf(TonoAccountFacts(available = true, codeSent = true))
        val signIns = ArrayList<String>()
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = facts.value,
                    onBack = {}, onRequestCode = {}, onSignIn = { signIns += it }, onSignOut = {},
                    languageId = "zh",
                )
            }
        }
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_SIGN_IN).assertIsNotEnabled()
        codeInput().performTextInput("123456")
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_SIGN_IN).assertIsEnabled().performClick()
        assertEquals(listOf("123456"), signIns)

        facts.value = facts.value.copy(busy = true)
        compose.waitForIdle()
        val signInSpinners = compose.onAllNodes(
            hasTestTag(PdshDsTags.BUTTON_SPINNER) and
                androidx.compose.ui.test.hasAnyAncestor(hasTestTag(UiPageTags.TONO_ACCOUNT_SIGN_IN)),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().size
        val codeSpinners = compose.onAllNodes(
            hasTestTag(PdshDsTags.BUTTON_SPINNER) and
                androidx.compose.ui.test.hasAnyAncestor(hasTestTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE)),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().size
        assertEquals("登录 spins while its request runs", 1, signInSpinners)
        assertEquals("获取验证码 does not", 0, codeSpinners)
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE).assertIsNotEnabled()
    }

    @Test
    fun `a failure is shown as the field error and a notice as the footnote`() {
        val facts = mutableStateOf(TonoAccountFacts(available = true, status = TonoAccountStatusLine(TonoAccountMessage.CODE_SENT, "1234"), codeSent = true))
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = facts.value,
                    onBack = {}, onRequestCode = {}, onSignIn = {}, onSignOut = {}, languageId = "zh",
                )
            }
        }
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_STATUS).assertExists()
        compose.onAllNodesWithTag(PdshDsTags.FIELD_ERROR, useUnmergedTree = true).assertCountEquals(0)

        facts.value = facts.value.copy(status = TonoAccountStatusLine(TonoAccountMessage.WRONG_CODE), failed = true)
        compose.waitForIdle()
        compose.onAllNodesWithTag(UiPageTags.TONO_ACCOUNT_STATUS).assertCountEquals(0)
        compose.onNode(
            hasTestTag(PdshDsTags.FIELD_ERROR) and
                androidx.compose.ui.test.hasAnyAncestor(hasTestTag(UiPageTags.TONO_ACCOUNT_CODE)),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithText("验证码错误或已过期，请重新获取。", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `sign out asks first and only a confirmed tap signs out`() {
        var signOuts = 0
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = TonoAccountFacts(available = true, signedIn = true, phoneHint = "1234", creditsShown = false),
                    onBack = {}, onRequestCode = {}, onSignIn = {}, onSignOut = { signOuts++ }, languageId = "zh",
                )
            }
        }
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_LIST).performScrollToNode(hasTestTag(UiPageTags.TONO_ACCOUNT_SIGN_OUT))
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_SIGN_OUT).performClick()
        assertEquals("the first tap only asks", 0, signOuts)
        compose.onNodeWithText("退出登录？").assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("退出登录？").assertDoesNotExist()
        assertEquals(0, signOuts)

        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_SIGN_OUT).performClick()
        compose.onNode(hasTestTag(PdshDsTags.DIALOG_CONFIRM)).performClick()
        assertEquals(1, signOuts)
    }

    @Test
    fun `environment card stays hidden in release and confirms switch in debug`() {
        val switched = mutableListOf<Boolean>()
        val facts = mutableStateOf(
            TonoAccountFacts(
                available = true,
                environmentSwitchAvailable = false,
                isDevEnvironment = false,
            ),
        )
        compose.setContent {
            PdshTheme {
                TonoAccountPage(
                    facts = facts.value,
                    onBack = {},
                    onRequestCode = {},
                    onSignIn = {},
                    onSignOut = {},
                    onSwitchEnvironment = { switched += it },
                    languageId = "zh",
                )
            }
        }
        compose.onAllNodesWithTag(UiPageTags.TONO_ACCOUNT_ENV_CARD).assertCountEquals(0)

        facts.value = facts.value.copy(environmentSwitchAvailable = true)
        compose.waitForIdle()
        scrollTo("环境")
        compose.onNodeWithTag(UiPageTags.TONO_ACCOUNT_ENV_CARD).assertExists()
        compose.onNodeWithText("测试联调").performClick()
        assertEquals("tapping segment asks before switching", emptyList<Boolean>(), switched)
        compose.onNodeWithText("切换到测试联调？").assertExists()
        compose.onNode(hasTestTag(PdshDsTags.DIALOG_CONFIRM)).performClick()
        assertEquals(listOf(true), switched)

        facts.value = facts.value.copy(isDevEnvironment = true)
        compose.waitForIdle()
        scrollTo("联调测试环境：仅账号/钱包/内购可用，模型与语音请切回生产")
        compose.onNodeWithText("联调测试环境：仅账号/钱包/内购可用，模型与语音请切回生产").assertExists()
    }
}
