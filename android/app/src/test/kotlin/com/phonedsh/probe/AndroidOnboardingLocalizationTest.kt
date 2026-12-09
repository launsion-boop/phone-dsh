// English-mode regression for the onboarding copy, status colours and key help link.
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.probe.bot.AppBotRoster
import com.phonedsh.ui.i18n.LocalAppLocale
import com.phonedsh.ui.i18n.resolvePdshAppLocale
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Composes the real [OnboardingCopy] functions (the ones `AndroidOnboardingScreen` renders)
 * under the `LocalAppLocale` that `PdshTheme` provides, in English and Chinese.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidOnboardingLocalizationTest {

    @Test
    fun `English mode renders onboarding copy in English`() {
        val en = composeCopy(languageId = "en")
        assertEquals("Paste API key", en.apiKeyPlaceholder)
        assertEquals("Where do I find it?", en.whereToFind)
        assertEquals("Show key", en.showKey)
        assertEquals("Hide key", en.hideKey)
        assertEquals("Connect AI Service", en.connectTitle)
        assertEquals("Meet Your\nPersonal Bot", en.welcomeTitle)
        assertEquals("Connect Capabilities", en.capabilitiesTitle)
        assertEquals("Back", en.back)
        assertEquals("Skip onboarding", en.close)
        assertEquals("Light Mode", en.themeToggleDark)
        assertEquals("Hi, I'm Fin", en.greeting)
        assertEquals("DeepSeek · deepseek-flash Ready", en.readyApiKey)
        assertEquals("Braid", en.braid)
        assertEquals(5, en.pokeHints.size)
        assertEquals(AppBotRoster.DEFAULT_BOT_NAME, en.namePresets.first())
        // English mode must not leak any Chinese copy (the default Bot name is a proper noun).
        val cjk = Regex("[\\u4e00-\\u9fff]")
        en.all().filterNot { it == AppBotRoster.DEFAULT_BOT_NAME }.forEach { text ->
            assertFalse("English onboarding copy still contains Chinese: $text", cjk.containsMatchIn(text))
        }
    }

    @Test
    fun `Chinese mode keeps the Chinese copy and the placeholder never mentions sk-`() {
        val zh = composeCopy(languageId = "zh")
        assertEquals("粘贴 API 密钥", zh.apiKeyPlaceholder)
        assertEquals("去哪里获取？", zh.whereToFind)
        assertEquals("连接模型服务", zh.connectTitle)
        assertEquals("返回", zh.back)
        val en = composeCopy(languageId = "en")
        listOf(zh.apiKeyPlaceholder, en.apiKeyPlaceholder).forEach {
            assertFalse("placeholder exposes provider key prefix: $it", it.contains("sk-"))
        }
    }

    @Test
    fun `key help link only targets an https page and is hidden when none is known`() {
        // No provider console host is allow-listed yet, so the link must stay hidden rather
        // than open a guessed or non-https page.
        listOf("deepseek-flash", "deepseek-v4-pro", "unknown-model").forEach { model ->
            val url = onboardingProviderKeyPageUrl(model)
            if (url != null) assertTrue("key page must be https: $url", url.startsWith("https://"))
        }
        assertNull(onboardingProviderKeyPageUrl("unknown-model"))
    }

    @Test
    fun `light-mode status colours meet WCAG contrast on the onboarding ground`() {
        val lightGround = Color(0xFFF7F8FA)
        val light = OnboardingStatusColors.resolve(dark = false)
        assertTrue("warning text", contrast(light.warning, lightGround) >= 4.5)
        assertTrue("danger text", contrast(light.danger, lightGround) >= 4.5)
        assertTrue("success glyph", contrast(light.success, lightGround) >= 3.0)
        val dark = OnboardingStatusColors.resolve(dark = true)
        assertEquals(Color(0xFF33D499), dark.success)
        val darkGround = Color(0xFF090A0C)
        assertTrue("dark warning text", contrast(dark.warning, darkGround) >= 4.5)
        assertTrue("dark danger text", contrast(dark.danger, darkGround) >= 4.5)
    }

    private data class Copy(
        val apiKeyPlaceholder: String,
        val whereToFind: String,
        val showKey: String,
        val hideKey: String,
        val connectTitle: String,
        val welcomeTitle: String,
        val capabilitiesTitle: String,
        val back: String,
        val close: String,
        val themeToggleDark: String,
        val greeting: String,
        val readyApiKey: String,
        val braid: String,
        val pokeHints: List<String>,
        val namePresets: List<String>,
        val rest: List<String>,
    ) {
        fun all(): List<String> = listOf(
            apiKeyPlaceholder, whereToFind, showKey, hideKey, connectTitle, welcomeTitle,
            capabilitiesTitle, back, close, themeToggleDark, greeting, readyApiKey, braid,
        ) + pokeHints + namePresets + rest
    }

    private fun composeCopy(languageId: String): Copy = composeValue(languageId) {
        Copy(
            apiKeyPlaceholder = OnboardingCopy.apiKeyPlaceholder(),
            whereToFind = OnboardingCopy.whereToFindKey(),
            showKey = OnboardingCopy.showKey(),
            hideKey = OnboardingCopy.hideKey(),
            connectTitle = OnboardingCopy.connectTitle(),
            welcomeTitle = OnboardingCopy.welcomeTitle(),
            capabilitiesTitle = OnboardingCopy.capabilitiesTitle(),
            back = OnboardingCopy.back(),
            close = OnboardingCopy.skipOnboarding(),
            themeToggleDark = OnboardingCopy.themeToggle(isDark = true),
            greeting = OnboardingCopy.greeting("Fin"),
            readyApiKey = OnboardingCopy.readyApiKey("deepseek-flash"),
            braid = OnboardingCopy.hairstyle(BotFishHairstyle.SIDE_BRAID),
            pokeHints = OnboardingCopy.pokeHints(),
            namePresets = OnboardingCopy.namePresets(),
            rest = listOf(
                OnboardingCopy.themeToggle(isDark = false),
                OnboardingCopy.skip(),
                OnboardingCopy.welcomeSubtitle(),
                OnboardingCopy.welcomeCta(),
                OnboardingCopy.connectSubtitleSignIn(),
                OnboardingCopy.connectSubtitleApiKey(),
                OnboardingCopy.tabSignIn(),
                OnboardingCopy.tabApiKey(),
                OnboardingCopy.signedInTitle(),
                OnboardingCopy.phoneEnding("1234"),
                OnboardingCopy.signedInFallback(),
                OnboardingCopy.switchAccount(),
                OnboardingCopy.phonePlaceholder(),
                OnboardingCopy.getCode(),
                OnboardingCopy.resendCode(),
                OnboardingCopy.smsPlaceholder(),
                OnboardingCopy.signIn(),
                OnboardingCopy.pasteKey(),
                OnboardingCopy.repasteKey(),
                OnboardingCopy.showShort(),
                OnboardingCopy.hideShort(),
                OnboardingCopy.clipboardEmpty(),
                OnboardingCopy.continueCta(),
                OnboardingCopy.namePlaceholder(),
                OnboardingCopy.nextCta(),
                OnboardingCopy.capabilitiesSubtitle(),
                OnboardingCopy.notifications(),
                OnboardingCopy.voiceChat(),
                OnboardingCopy.cameraVision(),
                OnboardingCopy.capabilityGranted(),
                OnboardingCopy.capabilityOpenSettings(),
                OnboardingCopy.capabilityTapToAllow(),
                OnboardingCopy.completeCta(),
                OnboardingCopy.readySignedIn(),
                OnboardingCopy.readyNotConnected(),
                OnboardingCopy.readySubtitle(),
                OnboardingCopy.startChatCta(),
                OnboardingCopy.replay(),
            ) + BotFishHairstyle.entries.map { OnboardingCopy.hairstyle(it) },
        )
    }

    /** Runs one initial composition (synchronous) with the app locale `PdshTheme` would provide. */
    private fun <T> composeValue(languageId: String, block: @Composable () -> T): T {
        var result: Any? = UNSET
        val recomposer = Recomposer(Dispatchers.Unconfined)
        val composition = Composition(NoOpApplier(), recomposer)
        try {
            composition.setContent {
                CompositionLocalProvider(LocalAppLocale provides resolvePdshAppLocale(languageId)) {
                    result = block()
                }
            }
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
        check(result !== UNSET) { "composition did not run" }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private companion object {
        val UNSET = Any()
    }
}
