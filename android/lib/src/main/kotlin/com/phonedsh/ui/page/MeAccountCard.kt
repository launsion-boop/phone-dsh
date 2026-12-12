// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the account card at the top of 我的
// (iOS `MeAccountCard.swift`; spec/v1/tono-account.md §12.6).
//
// One card: avatar and phone tail, the balance, and 充值 / 账户与用量. Every
// action opens an existing page; the card reads only [TonoAccountFacts].
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.phonedsh.ui.AccountCardMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Where a tap on the account card goes. */
public enum class MeAccountDestination { ACCOUNT, TOPUP }

/** Test tags of the account card. */
public object MeAccountCardTags {
    public const val CARD: String = "pdsh.me.account.card"
    public const val DRAWER_CARD: String = "pdsh.drawer.account.card"
    public const val HEADER: String = "pdsh.me.account.header"
    public const val BALANCE: String = "pdsh.me.account.balance"
    public const val TOPUP: String = "pdsh.me.account.topup"
    public const val DETAILS: String = "pdsh.me.account.details"
    public const val SIGN_IN: String = "pdsh.me.account.signin"
    public const val ACTIVITY: String = "pdsh.me.account.activity"
}

/**
 * The account at the top of 我的, on the page background with no card (iOS
 * `MeAccountCard.swift`): "Tono 账户" with 用量明细 › on the right, then the
 * balance with a small 充值. Signed out it is one 登录 row. Colors come from the theme tokens, so it follows light and dark.
 */
@Composable
public fun MeAccountCard(
    facts: TonoAccountFacts,
    onOpen: (MeAccountDestination) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    languageId: String? = null,
) {
    fun native(chinese: String, english: String): String =
        UiStrings.settingsNativeText(languageId, chinese, english)
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val outer = modifier
        .fillMaxWidth()
        .testTag(MeAccountCardTags.CARD)
        .padding(horizontal = AccountCardMetrics.rowInset, vertical = AccountCardMetrics.rowVerticalPadding)
    if (!facts.signedIn) {
        Box(outer) { Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { onOpen(MeAccountDestination.ACCOUNT) }
                .testTag(MeAccountCardTags.SIGN_IN),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = native("登录 Tono 账号", "Sign in to Tono"),
                style = type.body.copy(fontSize = AccountCardMetrics.cardTitleTextSize, fontWeight = FontWeight.Bold, color = tokens.colors.textPrimary),
                modifier = Modifier.weight(1f),
            )
            PdshIconView(PdshIcon.CHEVRON_RIGHT, AccountCardMetrics.spinner, tokens.colors.textTertiary, null)
        } }
        return
    }
    Column(modifier = outer, verticalArrangement = Arrangement.spacedBy(AccountCardMetrics.buttonGap)) {
        // Row 1: "Tono 账户" on the left, 用量明细 › on the right.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { onOpen(MeAccountDestination.ACCOUNT) }
                .testTag(MeAccountCardTags.HEADER),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = native("Tono 账户", "Tono account"),
                style = type.body.copy(fontSize = AccountCardMetrics.meHeaderTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier
                    .clickable(role = Role.Button) { onOpen(MeAccountDestination.ACCOUNT) }
                    .testTag(MeAccountCardTags.DETAILS),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = native("用量明细", "Usage & activity"),
                    style = type.body.copy(fontSize = AccountCardMetrics.meDetailsTextSize, color = tokens.colors.textSecondary),
                    maxLines = 1,
                )
                PdshIconView(PdshIcon.CHEVRON_RIGHT, AccountCardMetrics.spinner, tokens.colors.textTertiary, null)
            }
        }
        // Row 2: the balance, with a small 充值 on the right.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = if (facts.creditsShown) facts.creditsAvailable else "—",
                style = type.body.copy(fontSize = AccountCardMetrics.meBalanceTextSize, fontWeight = FontWeight.Bold, color = tokens.colors.textPrimary),
                maxLines = 1,
                modifier = Modifier.weight(1f).testTag(MeAccountCardTags.BALANCE),
            )
            val pill = RoundedCornerShape(percent = 50)
            Box(
                modifier = Modifier
                    .heightIn(min = AccountCardMetrics.actionHeight)
                    .clip(pill)
                    .background(tokens.colors.textPrimary.copy(alpha = 0.06f), pill)
                    .clickable(role = Role.Button) { onOpen(MeAccountDestination.TOPUP) }
                    .padding(horizontal = AccountCardMetrics.smallActionPadding)
                    .testTag(MeAccountCardTags.TOPUP),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = native("充值", "Top up"),
                    style = type.body.copy(fontSize = AccountCardMetrics.actionTextSize, fontWeight = FontWeight.SemiBold, color = tokens.colors.textPrimary),
                    maxLines = 1,
                )
            }
        }
    }
}

/** The card's pill button: filled (primary) or tinted, like iOS `TonoActionButtonStyle`. */
@Composable
internal fun AccountCardButton(
    text: String,
    filled: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val shape = RoundedCornerShape(AccountCardMetrics.buttonRadius)
    val fill = when {
        !enabled -> tokens.colors.borderList
        filled -> tokens.colors.primaryButton
        else -> tokens.colors.primaryButton.copy(alpha = 0.08f)
    }
    val ink: Color = when {
        !enabled -> tokens.colors.textTertiary
        filled -> tokens.colors.primaryButtonInk
        else -> tokens.colors.textPrimary
    }
    Box(
        modifier = modifier
            .heightIn(min = AccountCardMetrics.buttonMinHeight)
            .clip(shape)
            .background(fill, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = type.body.copy(
                fontSize = AccountCardMetrics.buttonTextSize,
                fontWeight = FontWeight.Medium,
                color = ink,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
        )
    }
}
