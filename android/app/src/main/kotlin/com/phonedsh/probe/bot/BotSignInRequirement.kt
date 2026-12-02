// Whether the Bot chat must ask the user to sign in to Tono before a message can go out.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/Bot/BotSignInRequirement.swift`
// and `spec/ui/v1/pages/bot-chat.md` (「需要登录」提示). Pure rule so JVM unit
// tests can judge every account/profile combination without Android Keystore.
package com.phonedsh.probe.bot

import com.phonedsh.account.TonoAccountNotice
import com.phonedsh.account.TonoAccountState
import com.phonedsh.ui.bot.page.BotSignInBannerReason
import com.phonedsh.ui.bot.page.BotSignInBannerState
import com.phonedsh.voice.CloudVoiceCredential

/** Pure sign-in requirement rule for the Bot chat cloud model path. */
sealed interface BotSignInRequirement {
    /** The selected profile can send: signed in, has a stored key, or is not the cloud origin. */
    data object None : BotSignInRequirement

    /** The cloud profile has neither a Tono session nor a stored key. */
    data class SignIn(val notice: TonoAccountNotice?) : BotSignInRequirement

    val title: String
        get() = when (this) {
            None -> ""
            is SignIn -> when (notice) {
                TonoAccountNotice.REVERIFY_REQUIRED -> "Tono 账号需要重新验证，消息暂时发不出去"
                TonoAccountNotice.SESSION_ENDED -> "Tono 账号已退出，消息暂时发不出去"
                null -> "还没登录 Tono 账号，消息发不出去"
            }
        }

    val detail: String
        get() = when (this) {
            None -> ""
            is SignIn -> when (notice) {
                TonoAccountNotice.REVERIFY_REQUIRED -> "登录满 180 天需要用短信验证码再登录一次。"
                TonoAccountNotice.SESSION_ENDED, null ->
                    "云端模型要用你的 Tono 账号。用手机号和短信验证码登录后就能继续聊。"
            }
        }

    /** Projects into the `:lib` pure UI banner state, or `null` when no banner is needed. */
    fun toBannerState(): BotSignInBannerState? = when (this) {
        None -> null
        is SignIn -> BotSignInBannerState(
            reason = when (notice) {
                TonoAccountNotice.REVERIFY_REQUIRED -> BotSignInBannerReason.REVERIFY_REQUIRED
                TonoAccountNotice.SESSION_ENDED -> BotSignInBannerReason.SESSION_ENDED
                null -> BotSignInBannerReason.NOT_SIGNED_IN
            },
            title = title,
            detail = detail,
        )
    }

    companion object {
        /**
         * spec/v1/tono-account.md §4: on the cloud origin a signed-in session's
         * token is used, else the profile's stored key. A signed-in session
         * whose refresh fails is not detected here, so it is never reported as
         * signed out.
         */
        fun resolve(
            account: TonoAccountState,
            profileBaseUrl: String?,
            hasStoredKey: Boolean,
        ): BotSignInRequirement = when (account) {
            is TonoAccountState.SignedIn -> resolve(
                signedIn = true,
                notice = null,
                profileBaseUrl = profileBaseUrl,
                hasStoredKey = hasStoredKey,
            )
            is TonoAccountState.SignedOut -> resolve(
                signedIn = false,
                notice = account.notice,
                profileBaseUrl = profileBaseUrl,
                hasStoredKey = hasStoredKey,
            )
        }

        fun resolve(
            signedIn: Boolean,
            notice: TonoAccountNotice?,
            profileBaseUrl: String?,
            hasStoredKey: Boolean,
        ): BotSignInRequirement {
            if (profileBaseUrl == null || !CloudVoiceCredential.isCloudOrigin(profileBaseUrl)) {
                return None
            }
            if (signedIn || hasStoredKey) return None
            return SignIn(notice)
        }
    }
}
