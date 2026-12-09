// Bot chat sign-in banner when the cloud model service requires a Tono account.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/Bot/BotSignInBanner.swift` and
// `spec/ui/v1/pages/bot-chat.md` (「需要登录」提示). Pure UI composable in `:lib`;
// every colour, spacing, radius and typography value comes strictly from
// `LocalUiTokens`, `LocalUiType` and `HomeMetrics`.
package com.phonedsh.ui.bot.page

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Why the Bot chat is asking the user to sign in to Tono before sending. */
public enum class BotSignInBannerReason {
    NOT_SIGNED_IN,
    REVERIFY_REQUIRED,
    SESSION_ENDED,
}

/** Pure UI state for [BotSignInBanner]; host maps account notices into this model. */
@Immutable
public data class BotSignInBannerState(
    public val reason: BotSignInBannerReason,
    public val title: String,
    public val detail: String,
    public val actionLabel: String = "去登录",
)

/** Stable UI test tags matching iOS `BotSignInBanner.swift`. */
public object BotSignInBannerTags {
    public const val BANNER: String = "bot.signin.banner"
    public const val OPEN_BUTTON: String = "bot.signin.open"
}

/**
 * Inline sign-in notice banner shown in the Bot chat when the selected cloud
 * model service has neither a Tono session nor a stored API key.
 */
@Composable
public fun BotSignInBanner(
    state: BotSignInBannerState,
    onSignIn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val cardShape = RoundedCornerShape(HomeMetrics.listCardRadius)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = HomeMetrics.contentInset)
            .padding(top = tokens.geometry.bannerGap)
            .clip(cardShape)
            .background(tokens.colors.surface, cardShape)
            .border(tokens.stroke.hairline, tokens.colors.borderList, cardShape)
            .padding(
                horizontal = tokens.geometry.bannerInsetH,
                vertical = tokens.geometry.bannerInsetV,
            )
            .testTag(BotSignInBannerTags.BANNER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        PdshIconView(
            icon = PdshIcon.PERSON_CIRCLE,
            size = HomeMetrics.navIcon,
            tint = tokens.colors.pageWarning,
            contentDescription = null,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetV),
        ) {
            BasicText(
                text = state.title,
                style = type.body.copy(
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
            BasicText(
                text = state.detail,
                style = type.caption.copy(
                    color = tokens.colors.textSecondary,
                ),
            )
        }
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(tokens.colors.primaryButton, CircleShape)
                .clickable(role = Role.Button, onClick = onSignIn)
                .padding(
                    horizontal = tokens.spacing.cardInset,
                    vertical = tokens.spacing.badgeInsetV,
                )
                .testTag(BotSignInBannerTags.OPEN_BUTTON),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = state.actionLabel,
                style = type.caption.copy(
                    color = tokens.colors.primaryButtonInk,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
        }
    }
}
