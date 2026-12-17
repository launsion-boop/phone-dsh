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

    /** Button corner radius. Source: `TonoWalletChrome.swift:17` `buttonRadius = 12`. Confidence: exact. */
    public val buttonRadius: Dp get() = 12.dp

    /** Balance text size on 我的. Source: `MeAccountCard.swift` `balanceSize = 30`. Confidence: exact. */
    public val balanceTextSize: TextUnit get() = 30.sp

    /** Caption text size (subtitle, labels). Source: `MeAccountCard.swift` `.font(.system(size: 13))`. Confidence: exact. */
    public val captionTextSize: TextUnit get() = 13.sp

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

    /** Account title size. Source: `MeAccountCard.swift` `MeAccountCardSpec.titleSize = 20`. Confidence: exact. */
    public val cardTitleTextSize: TextUnit get() = 20.sp

    /** 我的 balance. Source: `MeAccountCard.swift` `MeAccountCardSpec.balanceSize = 32`. Confidence: exact. */
    public val meBalanceTextSize: TextUnit get() = 32.sp

}
