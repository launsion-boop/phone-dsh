// SPDX-License-Identifier: MIT
package com.phonedsh.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Geometry of the 我的 account card, the Bot drawer account card and the
 * 充值 page (`page/MeAccountCard.kt`, `page/WalletTopupPage.kt`).
 *
 * iOS states the same values in `MeAccountCardSpec` (`MeAccountCard.swift`) and
 * `TonoWalletChrome` (`TonoWalletChrome.swift:15-19`).
 */
public object AccountCardMetrics {
    /** Avatar side on 我的. Source: `MeAccountCard.swift` `MeAccountCardSpec.avatar = 52`. Confidence: exact. */
    public val avatar: Dp get() = 52.dp

    /** Avatar side in the drawer. Source: `MeAccountCard.swift` `MeAccountCardSpec.compactAvatar = 36`. Confidence: exact. */
    public val compactAvatar: Dp get() = 36.dp

    /** Card inner padding on 我的. Source: `MeAccountCard.swift` `MeAccountCardSpec.padding = 20`. Confidence: exact. */
    public val padding: Dp get() = 20.dp

    /** Card inner padding in the drawer. Source: `MeAccountCard.swift` `MeAccountCardSpec.compactPadding = 14`. Confidence: exact. */
    public val compactPadding: Dp get() = 14.dp

    /** Gap between the card's header, balance and buttons. Source: `MeAccountCard.swift` `MeAccountCardSpec.spacing = 16`. Confidence: exact. */
    public val spacing: Dp get() = 16.dp

    /** Gap between the card's three buttons. Source: `MeAccountCard.swift` `HStack(spacing: 8)`. Confidence: exact. */
    public val buttonGap: Dp get() = 8.dp

    /** Gap between avatar and title. Source: `MeAccountCard.swift` `HStack(spacing: 12)`. Confidence: exact. */
    public val headerGap: Dp get() = 12.dp

    /** Card corner radius. Source: `TonoWalletChrome.swift:16` `heroRadius = 18`. Confidence: exact. */
    public val radius: Dp get() = 18.dp

    /** Button corner radius. Source: `TonoWalletChrome.swift:17` `buttonRadius = 12`. Confidence: exact. */
    public val buttonRadius: Dp get() = 12.dp

    /** Button minimum height. Source: Android touch-target floor (48 dp), no iOS literal. Confidence: inferred. */
    public val buttonMinHeight: Dp get() = 44.dp

    /** Balance text size on 我的. Source: `MeAccountCard.swift` `balanceSize = 30`. Confidence: exact. */
    public val balanceTextSize: TextUnit get() = 30.sp

    /** Balance text size in the drawer. Source: `MeAccountCard.swift` `compactBalanceSize = 20`. Confidence: exact. */
    public val compactBalanceTextSize: TextUnit get() = 20.sp

    /** Title text size on 我的. Source: `MeAccountCard.swift` `.font(.system(size: compact ? 15 : 18))`. Confidence: exact. */
    public val titleTextSize: TextUnit get() = 18.sp

    /** Title text size in the drawer. Source: `MeAccountCard.swift` `.font(.system(size: compact ? 15 : 18))`. Confidence: exact. */
    public val compactTitleTextSize: TextUnit get() = 15.sp

    /** Caption text size (subtitle, labels). Source: `MeAccountCard.swift` `.font(.system(size: 13))`. Confidence: exact. */
    public val captionTextSize: TextUnit get() = 13.sp

    /** Button label text size. Source: `TonoWalletChrome.swift` `TonoActionButtonStyle` (15 pt). Confidence: inferred. */
    public val buttonTextSize: TextUnit get() = 15.sp

    /** Page side margin of the 充值 page. Source: `TonoWalletChrome.swift:19` `horizontalPadding = 16`. Confidence: exact. */
    public val pagePadding: Dp get() = 16.dp

    /** Gap between the 充值 page's price tiles. Source: `TonoTopupPage.swift` grid spacing. Confidence: inferred. */
    public val tileGap: Dp get() = 10.dp

    /** Price tile height. Source: `TonoTopupPage.swift` product tile. Confidence: inferred. */
    public val tileHeight: Dp get() = 76.dp

    /** Price text size in a tile. Source: `TonoTopupPage.swift` product price. Confidence: inferred. */
    public val tilePriceTextSize: TextUnit get() = 22.sp

    /** Selected tile border width. Source: none on iOS (the iOS tile fills instead). Confidence: inferred. */
    public val selectedBorder: Dp get() = 1.5.dp

    /** Hairline border. Source: `TonoWalletChrome.swift:18` `hairline = 0.5`. Confidence: exact. */
    public val hairline: Dp get() = 0.5.dp

    /** Alipay badge side. Source: none on iOS (Android-only channel). Confidence: inferred. */
    public val channelBadge: Dp get() = 28.dp

    /** Progress spinner side in the connecting notice. Source: none on iOS. Confidence: inferred. */
    public val spinner: Dp get() = 16.dp

    /** Progress spinner stroke. Source: none on iOS. Confidence: inferred. */
    public val spinnerStroke: Dp get() = 2.dp


    /** Account row side inset. Source: `MeAccountCard.swift` `MeAccountCardSpec.inset = 16`. Confidence: exact. */
    public val rowInset: Dp get() = 16.dp

    /** Account row top/bottom padding. Source: `MeAccountCard.swift` `MeAccountCardSpec.verticalPadding = 14`. Confidence: exact. */
    public val rowVerticalPadding: Dp get() = 14.dp

    /** Gap between the account line and the actions. Source: `MeAccountCard.swift` `VStack(spacing: 12)`. Confidence: exact. */
    public val rowGap: Dp get() = 12.dp

    /** Account title size. Source: `MeAccountCard.swift` `MeAccountCardSpec.titleSize = 20`. Confidence: exact. */
    public val cardTitleTextSize: TextUnit get() = 20.sp

    /** Balance size on the account line. Source: `MeAccountCard.swift` `MeAccountCardSpec.balanceSize = 22`. Confidence: exact. */
    public val rowBalanceTextSize: TextUnit get() = 22.sp

    /** Action pill height. Source: `MeAccountCard.swift` `MeAccountCardSpec.actionHeight = 34`. Confidence: exact. */
    public val actionHeight: Dp get() = 34.dp

    /** Action label size. Source: `MeAccountCard.swift` `.font(.system(size: 14, weight: .semibold))`. Confidence: exact. */
    public val actionTextSize: TextUnit get() = 14.sp

    /** Action icon side. Source: `MeAccountCard.swift` `.font(.system(size: 12, weight: .semibold))`. Confidence: inferred (SF Symbol point size to box). */
    public val actionIcon: Dp get() = 13.dp

    /** Gap between action icon and label. Source: `MeAccountCard.swift` `HStack(spacing: 5)`. Confidence: exact. */
    public val actionIconGap: Dp get() = 5.dp

    /** 我的 balance. Source: `MeAccountCard.swift` `MeAccountCardSpec.balanceSize = 32`. Confidence: exact. */
    public val meBalanceTextSize: TextUnit get() = 32.sp

    /** 我的 header text (Tono 账户 / 用量明细). Source: `MeAccountCard.swift` 15 / 14 pt. Confidence: exact. */
    public val meHeaderTextSize: TextUnit get() = 15.sp
    public val meDetailsTextSize: TextUnit get() = 14.sp

    /** Small 充值 pill padding. Source: `MeAccountCard.swift` horizontal 16. Confidence: exact. */
    public val smallActionPadding: Dp get() = 16.dp
}
