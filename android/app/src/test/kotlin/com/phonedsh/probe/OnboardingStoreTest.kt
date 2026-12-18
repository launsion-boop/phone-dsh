// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.applicationContext
            .getSharedPreferences("phone-dsh.onboarding", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `shouldLaunchOnStartup opens for fresh unconfigured installs and skips upgraded or completed installs`() {
        // Brand-new install: opens onboarding.
        assertTrue(
            OnboardingStore.shouldLaunchOnStartup(
                completed = false,
                resumeActive = false,
                alreadyConfigured = false,
                skipFlag = false,
            ),
        )
        // Upgraded install with existing provider or Tono account: skips onboarding.
        assertFalse(
            OnboardingStore.shouldLaunchOnStartup(
                completed = false,
                resumeActive = false,
                alreadyConfigured = true,
                skipFlag = false,
            ),
        )
        // Already completed install: skips onboarding.
        assertFalse(
            OnboardingStore.shouldLaunchOnStartup(
                completed = true,
                resumeActive = false,
                alreadyConfigured = false,
                skipFlag = false,
            ),
        )
        // In-progress resume (e.g. returning from Android system Settings): resumes even if completed/configured.
        assertTrue(
            OnboardingStore.shouldLaunchOnStartup(
                completed = true,
                resumeActive = true,
                alreadyConfigured = true,
                skipFlag = false,
            ),
        )
        // Probe / web-face launch flag always suppresses onboarding.
        assertFalse(
            OnboardingStore.shouldLaunchOnStartup(
                completed = false,
                resumeActive = true,
                alreadyConfigured = false,
                skipFlag = true,
            ),
        )
    }

    @Test
    fun `saveResume persists step, authMode, customization and theme and markCompleted clears resume`() {
        assertFalse(OnboardingStore.hasCompleted(context))
        assertFalse(OnboardingStore.shouldResume(context))

        val appearance = BotFishAppearance(
            color = BotFishColor.PEACH,
            hairstyle = BotFishHairstyle.TWIN_TAIL,
            autoColor = false,
            autoHairstyle = false,
        )
        OnboardingStore.saveResume(
            context = context,
            step = 3,
            authMode = OnboardingAuthMode.API_KEY,
            botName = "小鱼仔",
            appearance = appearance,
            isDark = false,
            commitNow = true,
        )

        assertTrue(OnboardingStore.shouldResume(context))
        val restored = OnboardingStore.snapshot(context)
        assertEquals(3, restored.step)
        assertEquals(OnboardingAuthMode.API_KEY, restored.authMode)
        assertEquals("小鱼仔", restored.botName)
        assertEquals(BotFishColor.PEACH, restored.appearance.color)
        assertEquals(BotFishHairstyle.TWIN_TAIL, restored.appearance.hairstyle)
        assertFalse(restored.isDark)

        // Marking completed sets completed=true and clears in-progress resume keys.
        OnboardingStore.markCompleted(context, commitNow = true)
        assertTrue(OnboardingStore.hasCompleted(context))
        assertFalse(OnboardingStore.shouldResume(context))
    }

    @Test
    fun `clearResume drops resume state without clearing completed flag`() {
        OnboardingStore.markCompleted(context, commitNow = true)
        OnboardingStore.saveResume(
            context = context,
            step = 2,
            authMode = OnboardingAuthMode.SIGN_IN,
            botName = "大肥鱼",
            appearance = BotFishAppearance.CLASSIC,
            isDark = true,
            commitNow = true,
        )
        assertTrue(OnboardingStore.shouldResume(context))

        OnboardingStore.clearResume(context)
        assertFalse(OnboardingStore.shouldResume(context))
        assertTrue(OnboardingStore.hasCompleted(context))
    }

    @Test
    fun `saveResume clamps out of range step`() {
        OnboardingStore.saveResume(
            context = context,
            step = 99,
            authMode = OnboardingAuthMode.SIGN_IN,
            botName = "",
            appearance = BotFishAppearance.CLASSIC,
            isDark = true,
            commitNow = true,
        )
        assertTrue(OnboardingStore.shouldResume(context))
        val snap = OnboardingStore.snapshot(context)
        assertEquals(4, snap.step)
        assertEquals(com.phonedsh.bot.profile.BotProfile.DEFAULT_MAIN_NAME, snap.botName)
    }
}
