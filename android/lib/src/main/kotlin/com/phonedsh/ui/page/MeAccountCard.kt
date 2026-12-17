// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the account card at the top of 我的
// (iOS `MeAccountCard.swift`; spec/v1/tono-account.md §12.6).
//
// One card: avatar and phone tail, the balance, and 充值 / 账户与用量. Every
// action opens an existing page; the card reads only [TonoAccountFacts].
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.AccountCardMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.components.PdshButtonSize
import com.phonedsh.ui.components.PdshButtonVariant
import com.phonedsh.ui.components.PdshDs
import com.phonedsh.ui.surface.SettingsChevron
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
        .padding(horizontal = DsSpace.insetPage, vertical = DsSpace.s14)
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
            SettingsChevron(tint = LocalUiTokens.current.colors.textPlaceholder)
        } }
        return
    }
    Column(modifier = outer, verticalArrangement = Arrangement.spacedBy(DsSpace.s8)) {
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
                style = PdshDs.type.callout.copy(fontWeight = FontWeight.Medium, color = PdshDs.colors.textPrimary),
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
                    style = PdshDs.type.listItem.copy(color = PdshDs.colors.textSecondary),
                    maxLines = 1,
                )
                SettingsChevron(tint = LocalUiTokens.current.colors.textPlaceholder)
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
            PdshButton(
                title = native("充值", "Top up"),
                onClick = { onOpen(MeAccountDestination.TOPUP) },
                variant = PdshButtonVariant.Secondary,
                size = PdshButtonSize.Compact,
                fullWidth = false,
                modifier = Modifier.testTag(MeAccountCardTags.TOPUP),
            )
        }
    }
}
