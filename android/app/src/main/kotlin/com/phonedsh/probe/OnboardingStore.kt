// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import android.content.SharedPreferences
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle

internal enum class OnboardingAuthMode(val wire: String) {
    SIGN_IN("signIn"),
    API_KEY("apiKey"),
    ;

    companion object {
        fun fromWire(value: String?): OnboardingAuthMode =
            entries.firstOrNull { it.wire == value } ?: SIGN_IN
    }
}

internal data class OnboardingResumeSnapshot(
    val step: Int = 0,
    val authMode: OnboardingAuthMode = OnboardingAuthMode.SIGN_IN,
    val botName: String = com.phonedsh.probe.bot.AppBotRoster.DEFAULT_BOT_NAME,
    val appearance: BotFishAppearance = BotFishAppearance.CLASSIC,
    val isDark: Boolean = true,
)

/**
 * Process-local onboarding completion & resume persistence on Android
 * (mirrors iOS `OnboardingResumeStore` in `OnboardingTestFlowView.swift`).
 *
 * - `completed`: set once the user finishes or skips first-run onboarding (or
 *   automatically when an existing upgraded install already has a signed-in
 *   Tono account or a configured model API key).
 * - `resume_*`: preserves in-progress step & customization across trips to
 *   Android system Settings (e.g. granting notification/mic/camera permissions).
 */
internal object OnboardingStore {
    private const val PREFS = "phone-dsh.onboarding"
    private const val KEY_COMPLETED = "completed"
    private const val KEY_ACTIVE = "resume_active"
    private const val KEY_STEP = "resume_step"
    private const val KEY_AUTH_MODE = "resume_auth_mode"
    private const val KEY_BOT_NAME = "resume_bot_name"
    private const val KEY_FISH_COLOR = "resume_fish_color"
    private const val KEY_FISH_HAIR = "resume_fish_hair"
    private const val KEY_IS_DARK = "resume_is_dark"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_COMPLETED, false)

    fun shouldResume(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_ACTIVE, false)) return false
        val step = p.getInt(KEY_STEP, -1)
        return step in 0..4
    }

    /**
     * Pure startup decision: determines whether onboarding should auto-open on launch.
     * - Automated / probe / web-face launches never open onboarding.
     * - An in-progress onboarding interrupted by system Settings always resumes.
     * - Upgraded installs that already have credentials (`alreadyConfigured == true`)
     *   do not open onboarding; the caller marks onboarding completed.
     * - Brand-new installs (`!completed && !alreadyConfigured`) open onboarding by default.
     */
    fun shouldLaunchOnStartup(
        completed: Boolean,
        resumeActive: Boolean,
        alreadyConfigured: Boolean,
        skipFlag: Boolean,
    ): Boolean {
        if (skipFlag) return false
        if (resumeActive) return true
        if (completed) return false
        return !alreadyConfigured
    }

    fun snapshot(context: Context): OnboardingResumeSnapshot {
        val p = prefs(context)
        val step = p.getInt(KEY_STEP, 0).coerceIn(0, 4)
        val authMode = OnboardingAuthMode.fromWire(p.getString(KEY_AUTH_MODE, null))
        val botName = p.getString(KEY_BOT_NAME, null)?.takeIf { it.isNotBlank() } ?: com.phonedsh.probe.bot.AppBotRoster.DEFAULT_BOT_NAME
        val color = p.getString(KEY_FISH_COLOR, null)?.let { BotFishColor.fromWire(it) } ?: BotFishAppearance.CLASSIC.color
        val hair = p.getString(KEY_FISH_HAIR, null)?.let { BotFishHairstyle.fromWire(it) } ?: BotFishHairstyle.LONG
        val isDark = if (p.contains(KEY_IS_DARK)) p.getBoolean(KEY_IS_DARK, true) else true
        return OnboardingResumeSnapshot(
            step = step,
            authMode = authMode,
            botName = botName,
            appearance = BotFishAppearance(color = color, hairstyle = hair, autoColor = false, autoHairstyle = false),
            isDark = isDark,
        )
    }

    fun saveResume(
        context: Context,
        step: Int,
        authMode: OnboardingAuthMode,
        botName: String,
        appearance: BotFishAppearance,
        isDark: Boolean,
        commitNow: Boolean = false,
    ) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putInt(KEY_STEP, step.coerceIn(0, 4))
            .putString(KEY_AUTH_MODE, authMode.wire)
            .putString(KEY_BOT_NAME, botName)
            .putString(KEY_FISH_COLOR, appearance.color.wire)
            .putString(KEY_FISH_HAIR, appearance.hairstyle.wire)
            .putBoolean(KEY_IS_DARK, isDark)
        if (commitNow) editor.commit() else editor.apply()
    }

    fun markCompleted(context: Context, commitNow: Boolean = false) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_COMPLETED, true)
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_STEP)
            .remove(KEY_AUTH_MODE)
            .remove(KEY_BOT_NAME)
            .remove(KEY_FISH_COLOR)
            .remove(KEY_FISH_HAIR)
            .remove(KEY_IS_DARK)
        if (commitNow) editor.commit() else editor.apply()
    }

    fun clearResume(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_STEP)
            .remove(KEY_AUTH_MODE)
            .remove(KEY_BOT_NAME)
            .remove(KEY_FISH_COLOR)
            .remove(KEY_FISH_HAIR)
            .remove(KEY_IS_DARK)
            .apply()
    }
}
