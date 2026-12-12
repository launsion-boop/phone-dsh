// SPDX-License-Identifier: MIT
// The Android 充值 page: tiles, the 支付宝 channel, and 立即支付 saying the
// server connection is in progress (UI only until `alipay_app` is served).
package com.phonedsh.ui.page

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class WalletTopupPageTest {
    @get:Rule val compose = createComposeRule()

    private fun show(facts: TonoAccountFacts) {
        compose.setContent {
            PdshTheme(languageId = "zh") {
                WalletTopupPage(facts = facts, onBack = {}, languageId = "zh")
            }
        }
    }

    @Test
    fun `pay says the server is connecting, then that payment is not available yet`() {
        compose.mainClock.autoAdvance = false
        show(TonoAccountFacts(available = true, signedIn = true, creditsAvailable = "12.00"))
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithTag(WalletTopupTags.CHANNEL_ALIPAY).assertIsDisplayed()
        compose.onNodeWithTag(WalletTopupTags.TILE_PREFIX + "c30").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("立即支付 ¥30").assertIsDisplayed()

        compose.onNodeWithTag(WalletTopupTags.PAY).performClick()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText("正在连接服务器…").assertIsDisplayed()
        compose.onNodeWithText("正在连接支付服务器，请稍候…").assertIsDisplayed()
        compose.onNodeWithTag(WalletTopupTags.PAY).assertIsNotEnabled()

        compose.mainClock.advanceTimeBy(WALLET_TOPUP_CONNECT_MILLIS + 100)
        compose.onNodeWithText("支付服务器正在接入中，暂时无法完成支付，请稍后再试。").assertIsDisplayed()
        compose.onNodeWithTag(WalletTopupTags.PAY).assertIsEnabled()
    }

    @Test
    fun `signed out cannot pay`() {
        show(TonoAccountFacts(available = true, signedIn = false))
        compose.onNodeWithTag(WalletTopupTags.PAY).assertIsNotEnabled()
        compose.onNodeWithText("请先登录 Tono 账号再充值。").assertIsDisplayed()
    }
}
