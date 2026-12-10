// Bot chat Tono sign-in requirement unit tests (parity with iOS BotSignInRequirementTests).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.account.TonoAccountNotice
import com.phonedsh.account.TonoAccountState
import com.phonedsh.gateway.TonoCloudResponsePolicy
import com.phonedsh.ui.bot.page.BotSignInBannerReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The production cloud host, derived from the shipped origin so the fixtures track it. */
private val cloudHost: String = requireNotNull(java.net.URI(TonoCloudResponsePolicy.CLOUD_ORIGIN).host)

class BotSignInRequirementTest {
    private val cloud = TonoCloudResponsePolicy.CLOUD_ORIGIN + "/v1/llm/anthropic"

    @Test
    fun `signed-out cloud profile without stored key asks to sign in`() {
        assertEquals(
            BotSignInRequirement.SignIn(null),
            BotSignInRequirement.resolve(TonoAccountState.SignedOut(null), cloud, hasStoredKey = false),
        )
        assertEquals(
            BotSignInRequirement.SignIn(TonoAccountNotice.SESSION_ENDED),
            BotSignInRequirement.resolve(
                TonoAccountState.SignedOut(TonoAccountNotice.SESSION_ENDED),
                cloud,
                hasStoredKey = false,
            ),
        )
        assertEquals(
            BotSignInRequirement.SignIn(TonoAccountNotice.REVERIFY_REQUIRED),
            BotSignInRequirement.resolve(
                TonoAccountState.SignedOut(TonoAccountNotice.REVERIFY_REQUIRED),
                "https://$cloudHost:443/v1/llm/anthropic",
                hasStoredKey = false,
            ),
        )
    }

    @Test
    fun `signed-in session or stored API key hides the sign-in banner`() {
        val signedIn = TonoAccountState.SignedIn(phoneHint = "1234", signedInAtMs = 1L, reverifyAtMs = 2L)
        assertEquals(
            BotSignInRequirement.None,
            BotSignInRequirement.resolve(signedIn, cloud, hasStoredKey = false),
        )
        assertEquals(
            BotSignInRequirement.None,
            BotSignInRequirement.resolve(TonoAccountState.SignedOut(null), cloud, hasStoredKey = true),
        )
        assertNull(BotSignInRequirement.None.toBannerState())
    }

    @Test
    fun `non-cloud or invalid endpoints never ask for Tono sign-in`() {
        val nonCloud = listOf(
            "https://api.deepseek.com/anthropic",
            "http://$cloudHost/v1/llm/anthropic",
            "https://$cloudHost:8443/v1/llm/anthropic",
            "https://user@$cloudHost/v1/llm/anthropic",
            "not a url",
            null,
        )
        for (url in nonCloud) {
            assertEquals(
                "must not ask Tono sign-in for $url",
                BotSignInRequirement.None,
                BotSignInRequirement.resolve(TonoAccountState.SignedOut(null), url, hasStoredKey = false),
            )
        }
    }

    @Test
    fun `every sign-in state carries user-facing copy and maps cleanly to lib banner state`() {
        val expected = listOf(
            null to BotSignInBannerReason.NOT_SIGNED_IN,
            TonoAccountNotice.SESSION_ENDED to BotSignInBannerReason.SESSION_ENDED,
            TonoAccountNotice.REVERIFY_REQUIRED to BotSignInBannerReason.REVERIFY_REQUIRED,
        )
        for ((notice, reason) in expected) {
            val req = BotSignInRequirement.SignIn(notice)
            assertTrue(req.title.isNotEmpty())
            assertTrue(req.detail.isNotEmpty())
            assertFalse(req.title.contains("credential", ignoreCase = true))

            val banner = req.toBannerState()
            assertNotNull(banner)
            assertEquals(reason, banner!!.reason)
            assertEquals(req.title, banner.title)
            assertEquals(req.detail, banner.detail)
            assertEquals("去登录", banner.actionLabel)
        }
        assertTrue(BotSignInRequirement.SignIn(TonoAccountNotice.REVERIFY_REQUIRED).detail.contains("180"))
    }
}
