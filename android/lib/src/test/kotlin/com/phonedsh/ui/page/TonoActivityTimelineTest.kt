// SPDX-License-Identifier: MIT
// 账户与用量 › 已用用量 card and 充值记录 sheet on the shared components: the loading/empty/error states and signed rows.
package com.phonedsh.ui.page

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class TonoActivityTimelineTest {
    @get:Rule
    val compose = createComposeRule()

    private val zh: (String, String) -> String = { c, _ -> c }

    @Test
    fun `a failed usage read is one compact row with retry`() {
        var retries = 0
        compose.setContent {
            PdshTheme { TonoUsedUsageCard(TonoActivityFacts(loaded = true, failed = true), { retries++ }, zh) }
        }
        compose.onNodeWithText("暂时无法读取用量").assertExists()
        compose.onNodeWithTag(TonoUsageTags.RETRY).performClick()
        assertEquals(1, retries)
    }

    @Test
    fun `while loading the usage card offers no retry`() {
        compose.setContent {
            PdshTheme { TonoUsedUsageCard(TonoActivityFacts(loading = true), {}, zh) }
        }
        compose.onNodeWithText("正在加载…").assertExists()
        compose.onNodeWithTag(TonoUsageTags.RETRY).assertDoesNotExist()
    }

    @Test
    fun `the top-up sheet lists only wallet changes with signed amounts and an empty state`() {
        val usage = TonoActivityItem(
            id = "u1", day = "2026-01-02", usage = true, microCredits = "1500000",
            routes = listOf(TonoActivityRoute("tts", "1500000")),
        )
        val claim = TonoActivityItem(id = "c1", day = "2026-01-01", usage = false, title = "领取", microCredits = "10000000")
        compose.setContent { PdshTheme { TonoTopupHistorySheetContent(listOf(claim, usage), zh) } }
        compose.onNodeWithTag(TonoUsageTags.ORDERS_SHEET).assertExists()
        compose.onNodeWithText("领取").assertExists()
        compose.onNodeWithText("+10").assertExists()
        compose.onNodeWithText("-1.5").assertDoesNotExist()
    }

    @Test
    fun `an empty top-up history says so`() {
        compose.setContent { PdshTheme { TonoTopupHistorySheetContent(emptyList(), zh) } }
        compose.onNodeWithText("暂无充值记录").assertExists()
    }
}
