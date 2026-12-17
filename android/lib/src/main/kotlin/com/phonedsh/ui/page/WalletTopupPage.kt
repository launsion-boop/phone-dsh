// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值 on Android: price tiles, the 支付宝 channel and 立即支付.
//
// UI only. spec/v1/tono-account.md §12.5 has no Android purchase path yet and the
// server does not answer `channel=alipay_app`, so 立即支付 never starts a payment:
// it shows 「正在连接服务器…」 and then says the payment service is not reachable
// yet. When the channel lands (PC record + server), the tiles come from
// `GET /v1/topup/products?channel=alipay_app` and 立即支付 creates the order and
// calls the Alipay SDK's `PayTask.payV2` off the main thread.
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.AccountCardMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import kotlinx.coroutines.delay

/** Test tags of the 充值 page. */
public object WalletTopupTags {
    public const val ROOT: String = "pdsh.wallet.topup.root"
    public const val TILE_PREFIX: String = "pdsh.wallet.topup.tile."
    public const val CHANNEL_ALIPAY: String = "pdsh.wallet.topup.channel.alipay"
    public const val PAY: String = "pdsh.wallet.topup.pay"
    public const val NOTICE: String = "pdsh.wallet.topup.notice"
    public const val SECTION: String = "pdsh.wallet.topup.section"
}

/** One price tile. Preview values until the products endpoint serves `alipay_app`. */
public data class WalletTopupTier(val id: String, val priceYuan: Int)

/** Where the 立即支付 press stands. */
public enum class WalletTopupPayState { IDLE, CONNECTING, UNREACHABLE }

/**
 * Preview tiles, the same ¥6 floor iOS shows (`TonoAccountPage.swift` 「¥6 起」).
 * Replace with the server's product list when `alipay_app` is served.
 */
public val WalletTopupPreviewTiers: List<WalletTopupTier> = listOf(
    WalletTopupTier("c6", 6),
    WalletTopupTier("c30", 30),
    WalletTopupTier("c68", 68),
    WalletTopupTier("c128", 128),
    WalletTopupTier("c328", 328),
    WalletTopupTier("c648", 648),
)

/** How long 「正在连接服务器…」 shows before the page says the service is not reachable. */
internal const val WALLET_TOPUP_CONNECT_MILLIS: Long = 3_000

@Composable
public fun WalletTopupPage(
    facts: TonoAccountFacts,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    tiers: List<WalletTopupTier> = WalletTopupPreviewTiers,
    languageId: String? = null,
) {
    fun native(chinese: String, english: String): String =
        UiStrings.settingsNativeText(languageId, chinese, english)
    val state = rememberWalletTopupState(tiers)
    SettingsSubPageFrame(
        title = native("充值", "Top up"),
        onBack = onBack,
        rootTag = WalletTopupTags.ROOT,
        modifier = modifier,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = AccountCardMetrics.padding),
        ) {
            item(key = "topup") { WalletTopupSection(facts, state, tiers, ::native, showBalance = true) }
        }
    }
}

/** Selection and pay state of the top-up section, shared by 充值 and 账户与用量. */
@Stable
public class WalletTopupState(initial: String?) {
    public var selected: String? by mutableStateOf(initial)
    public var payState: WalletTopupPayState by mutableStateOf(WalletTopupPayState.IDLE)
    internal var attempt: Int by mutableIntStateOf(0)
}

@Composable
public fun rememberWalletTopupState(tiers: List<WalletTopupTier> = WalletTopupPreviewTiers): WalletTopupState {
    val state = remember { WalletTopupState(tiers.firstOrNull()?.id) }
    LaunchedEffect(state.attempt) {
        if (state.attempt == 0) return@LaunchedEffect
        state.payState = WalletTopupPayState.CONNECTING
        delay(WALLET_TOPUP_CONNECT_MILLIS)
        state.payState = WalletTopupPayState.UNREACHABLE
    }
    return state
}

/** Packages, the Alipay channel and 立即支付, as one block (the account page embeds it). */
@Composable
internal fun WalletTopupSection(
    facts: TonoAccountFacts,
    state: WalletTopupState,
    tiers: List<WalletTopupTier>,
    native: (String, String) -> String,
    showBalance: Boolean,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val selectedTier = tiers.firstOrNull { it.id == state.selected }
    Column(
        modifier = Modifier.fillMaxWidth().testTag(WalletTopupTags.SECTION),
        verticalArrangement = Arrangement.spacedBy(AccountCardMetrics.spacing),
    ) {
        if (showBalance) {
            Column(Modifier.padding(start = AccountCardMetrics.pagePadding, end = AccountCardMetrics.pagePadding, top = AccountCardMetrics.spacing)) {
                BasicText(
                    text = native("当前积分", "Current credits"),
                    style = type.body.copy(fontSize = AccountCardMetrics.captionTextSize, color = tokens.colors.textSecondary),
                )
                BasicText(
                    text = if (facts.signedIn && facts.creditsShown) facts.creditsAvailable else "—",
                    style = type.body.copy(
                        fontSize = AccountCardMetrics.balanceTextSize,
                        fontWeight = FontWeight.Bold,
                        color = tokens.colors.textPrimary,
                    ),
                )
            }
        }
        SettingsSectionLabel(native("充值积分", "Top up credits"))
        Column(
            modifier = Modifier.padding(horizontal = AccountCardMetrics.pagePadding),
            verticalArrangement = Arrangement.spacedBy(AccountCardMetrics.tileGap),
        ) {
            tiers.chunked(3).forEach { chunk ->
                Row(horizontalArrangement = Arrangement.spacedBy(AccountCardMetrics.tileGap)) {
                    chunk.forEach { tier ->
                        PriceTile(tier = tier, selected = tier.id == state.selected, modifier = Modifier.weight(1f)) {
                            state.selected = tier.id
                            state.payState = WalletTopupPayState.IDLE
                        }
                    }
                    repeat(3 - chunk.size) { Box(Modifier.weight(1f)) }
                }
            }
        }
        SettingsGroupCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AccountCardMetrics.compactPadding)
                    .testTag(WalletTopupTags.CHANNEL_ALIPAY),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AccountCardMetrics.headerGap),
            ) {
                val badge = RoundedCornerShape(AccountCardMetrics.buttonGap)
                Box(
                    modifier = Modifier.size(AccountCardMetrics.channelBadge).clip(badge).background(AlipayBlue, badge),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(text = "支", style = type.body.copy(fontWeight = FontWeight.Bold, color = Color.White))
                }
                BasicText(
                    text = native("支付宝", "Alipay"),
                    style = type.body.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier.weight(1f),
                )
                PdshIconView(PdshIcon.CHECK, AccountCardMetrics.spinner, AlipayBlue, native("已选择", "Selected"))
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = AccountCardMetrics.pagePadding),
            verticalArrangement = Arrangement.spacedBy(AccountCardMetrics.spacing),
        ) {
            PdshButton(
                title = when {
                    state.payState == WalletTopupPayState.CONNECTING -> native("正在连接服务器…", "Connecting to server…")
                    selectedTier != null -> native("立即支付 ¥${selectedTier.priceYuan}", "Pay ¥${selectedTier.priceYuan}")
                    else -> native("立即支付", "Pay now")
                },
                onClick = { state.attempt += 1 },
                isEnabled = selectedTier != null && facts.signedIn && state.payState != WalletTopupPayState.CONNECTING,
                isLoading = state.payState == WalletTopupPayState.CONNECTING,
                modifier = Modifier.testTag(WalletTopupTags.PAY),
            )
            if (state.payState != WalletTopupPayState.IDLE) ConnectingNotice(state.payState, native)
        }
        SettingsFootnoteRow(
            text = if (facts.signedIn) {
                native("支付完成后积分自动到账。到账积分以服务器订单为准。", "Credits arrive after payment. The server's order decides the amount credited.")
            } else {
                native("请先登录 Tono 账号再充值。", "Sign in to your Tono account to top up.")
            },
        )
    }
}

@Composable
private fun PriceTile(tier: WalletTopupTier, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val shape = RoundedCornerShape(AccountCardMetrics.buttonRadius)
    Box(
        modifier = modifier
            .height(AccountCardMetrics.tileHeight)
            .clip(shape)
            .background(if (selected) tokens.colors.primaryButton.copy(alpha = 0.06f) else tokens.colors.surface, shape)
            .border(
                if (selected) AccountCardMetrics.selectedBorder else AccountCardMetrics.hairline,
                if (selected) tokens.colors.primaryButton else tokens.colors.borderList,
                shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .testTag(WalletTopupTags.TILE_PREFIX + tier.id),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = "¥${tier.priceYuan}",
            style = type.body.copy(
                fontSize = AccountCardMetrics.tilePriceTextSize,
                fontWeight = FontWeight.SemiBold,
                color = tokens.colors.textPrimary,
            ),
        )
    }
}

@Composable
private fun ConnectingNotice(state: WalletTopupPayState, native: (String, String) -> String) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val shape = RoundedCornerShape(AccountCardMetrics.buttonRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(tokens.colors.code, shape)
            .padding(AccountCardMetrics.compactPadding)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(WalletTopupTags.NOTICE),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AccountCardMetrics.headerGap),
    ) {
        if (state == WalletTopupPayState.CONNECTING) {
            CircularProgressIndicator(
                modifier = Modifier.size(AccountCardMetrics.spinner),
                strokeWidth = AccountCardMetrics.spinnerStroke,
                color = tokens.colors.textSecondary,
            )
        } else {
            PdshIconView(PdshIcon.INFO, AccountCardMetrics.spinner, tokens.colors.textSecondary, null)
        }
        BasicText(
            text = if (state == WalletTopupPayState.CONNECTING) {
                native("正在连接支付服务器，请稍候…", "Connecting to the payment server…")
            } else {
                native("支付服务器正在接入中，暂时无法完成支付，请稍后再试。", "The payment server is being connected. Payment isn't available yet; please try again later.")
            },
            style = type.body.copy(fontSize = AccountCardMetrics.captionTextSize, color = tokens.colors.textSecondary),
            modifier = Modifier.weight(1f),
        )
    }
}

/** Alipay's brand blue for the channel badge (#1677FF). */
private val AlipayBlue: Color = Color(0xFF1677FF)
