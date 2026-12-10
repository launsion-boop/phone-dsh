// Bot send-time model provider readiness gate tests (BUG-AND-705 / BUG-IOS-210 parity).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.gateway.TonoCloudResponsePolicy
import com.phonedsh.ui.bot.driver.BotModelProviderPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BotModelProviderReadinessTest {
    @Test
    fun `no base URL requires configuring a model provider`() {
        assertEquals(
            BotModelProviderPrompt.MISSING_PROVIDER,
            resolveBotModelProviderPrompt(
                launch = ProbeLaunchConfig(deepseekBaseUrl = null),
                keyState = ApiKeyState.Absent,
                signedIn = false,
            ),
        )
    }

    @Test
    fun `custom provider without API key prompts for API key`() {
        assertEquals(
            BotModelProviderPrompt.MISSING_API_KEY,
            resolveBotModelProviderPrompt(
                launch = ProbeLaunchConfig(deepseekBaseUrl = "https://api.deepseek.com/anthropic"),
                keyState = ApiKeyState.Absent,
                signedIn = false,
            ),
        )
    }

    @Test
    fun `custom provider with unreadable or invalid API key prompts to unlock or re-enter`() {
        val launch = ProbeLaunchConfig(deepseekBaseUrl = "https://api.deepseek.com/anthropic")
        assertEquals(
            BotModelProviderPrompt.UNREADABLE_API_KEY,
            resolveBotModelProviderPrompt(launch, ApiKeyState.Unreadable("keystore-locked"), signedIn = false),
        )
        assertEquals(
            BotModelProviderPrompt.UNREADABLE_API_KEY,
            resolveBotModelProviderPrompt(launch, ApiKeyState.Invalid("blank"), signedIn = false),
        )
    }

    @Test
    fun `cloud origin prompts sign-in when signed out and passes when signed in`() {
        val cloudLaunch = ProbeLaunchConfig(
            deepseekBaseUrl = TonoCloudResponsePolicy.CLOUD_ORIGIN + "/anthropic",
        )
        assertEquals(
            BotModelProviderPrompt.CLOUD_SIGN_IN_OR_PROVIDER,
            resolveBotModelProviderPrompt(cloudLaunch, ApiKeyState.Absent, signedIn = false),
        )
        assertNull(
            resolveBotModelProviderPrompt(cloudLaunch, ApiKeyState.Absent, signedIn = true),
        )
    }

    @Test
    fun `valid API key or direct diagnostic launch passes without prompt`() {
        val launch = ProbeLaunchConfig(deepseekBaseUrl = "https://relay.example.test/v1")
        assertNull(
            resolveBotModelProviderPrompt(launch, ApiKeyState.Valid("sk-test-NOT-A-REAL-KEY-0000"), signedIn = false),
        )
        assertNull(
            resolveBotModelProviderPrompt(launch.copy(modelProxy = false), ApiKeyState.Absent, signedIn = false),
        )
    }
}
