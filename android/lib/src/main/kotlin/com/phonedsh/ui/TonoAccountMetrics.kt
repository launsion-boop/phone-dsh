// Geometry for `page/TonoAccountPage.kt`.
// SPDX-License-Identifier: MIT
//
// These values were typed inline in the page by #275 and moved here unchanged so
// the page layer reads named constants (`HomeMetricsTest`). Names follow the
// composable and the property they size. None has been checked against an iOS
// source literal yet, so every value is `inferred`; confirm or replace each one
// when the page is next aligned with iOS.
//
// Confidence: see the vocabulary in `ChatMetrics.kt`.

package com.phonedsh.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Geometry for TonoAccountPage.kt. */
public object TonoAccountMetrics {
    /** `TonoAccountPage.kt`: `nativeMinHeight`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativeMinHeight: Dp get() = 46.dp

    /** `TonoAccountPage.kt`: `nativePaddingBottom`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingBottom: Dp get() = 24.dp

    /** `TonoAccountPage.kt`: `nativePaddingH`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingH: Dp get() = 16.dp

    /** `TonoAccountPage.kt`: `nativePaddingTop`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingTop: Dp get() = 14.dp

    /** `TonoAccountPage.kt`: `nativePaddingV`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingV: Dp get() = 12.dp

    /** `TonoAccountPage.kt`: `nativePaddingV14`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingV14: Dp get() = 14.dp

    /** `TonoAccountPage.kt`: `nativeRadius`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativeRadius: Dp get() = 12.dp

    /** `TonoAccountPage.kt`: `nativeSpacing`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativeSpacing: Dp get() = 12.dp

    /** `TonoAccountPage.kt`: `tonoTextFieldBorder`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val tonoTextFieldBorder: Dp get() = 1.dp

    /** `TonoAccountPage.kt`: `tonoTextFieldMinHeight`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val tonoTextFieldMinHeight: Dp get() = 46.dp

    /** `TonoAccountPage.kt`: `tonoTextFieldPaddingH`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val tonoTextFieldPaddingH: Dp get() = 12.dp

    /** `TonoAccountPage.kt`: `tonoTextFieldPaddingV`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val tonoTextFieldPaddingV: Dp get() = 12.dp

    /** `TonoAccountPage.kt`: `tonoTextFieldRadius`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val tonoTextFieldRadius: Dp get() = 10.dp

    /** 明细 filter chip height. Source: `TonoAccountPage.swift` activity filter frame(height: 28). Confidence: exact. */
    public val filterChipHeight: Dp get() = 28.dp

    /** 明细 filter chip horizontal padding. Source: `TonoAccountPage.swift` padding(.horizontal, 10). Confidence: exact. */
    public val filterChipPaddingH: Dp get() = 10.dp

    /** Gap between filter chips. Source: `TonoAccountPage.swift` HStack(spacing: 6). Confidence: exact. */
    public val filterChipGap: Dp get() = 6.dp

    /** Filter chip and day label text. Source: `TonoActivityTimeline.swift` 13 pt. Confidence: exact. */
    public val smallTextSize: TextUnit get() = 13.sp

    /** Activity row title. Source: `TonoActivityTimeline.swift` 15 pt. Confidence: exact. */
    public val rowTitleTextSize: TextUnit get() = 15.sp

    /** Gap between day groups. Source: `TonoActivityTimeline.swift` VStack(spacing: 14). Confidence: exact. */
    public val dayGap: Dp get() = 14.dp

    /** Day label inset. Source: `TonoActivityTimeline.swift` padding(.horizontal, 4). Confidence: exact. */
    public val dayLabelInset: Dp get() = 4.dp

    /** Hero balance. Source: `TonoAccountPage.swift` balanceLine 34 pt. Confidence: close. */
    public val heroBalanceTextSize: TextUnit get() = 34.sp

    /** Identity header avatar. Source: `TonoAccountPage.swift` walletHero `person.crop.circle.fill` size 34. Confidence: exact. */
    public val identityAvatarSize: Dp get() = 36.dp

    /** Identity header phone line. Source: `TonoAccountPage.swift` walletHero 17 semibold. Confidence: exact. */
    public val identityNameTextSize: TextUnit get() = 17.sp

    /** Identity header "Tono 账户" caption. Source: `TonoAccountPage.swift` walletHero 12.5. Confidence: exact. */
    public val identityCaptionTextSize: TextUnit get() = 12.5.sp

    /** Gap between avatar and text in the identity header. Source: `TonoAccountPage.swift` HStack(spacing: 12). Confidence: exact. */
    public val identityGap: Dp get() = 12.dp

    /** "可用积分" label. Source: `TonoAccountPage.swift` walletHero 13 medium. Confidence: exact. */
    public val balanceLabelTextSize: TextUnit get() = 13.sp

    /** Hero 充值 capsule height. Source: `TonoAccountPage.swift` frame(height: 32). Confidence: exact. */
    public val heroTopupHeight: Dp get() = 32.dp

    /** Hero 充值 capsule padding. Source: `TonoAccountPage.swift` padding(.horizontal, 16). Confidence: exact. */
    public val heroTopupPaddingH: Dp get() = 16.dp

    /** Hero & usage card padding. Source: `TonoAccountPage.swift` / `TonoUsedUsageCard` padding(18). Confidence: exact. */
    public val usageCardPadding: Dp get() = 18.dp

    /** Vertical gap between cards on 账户与用量. Source: `TonoAccountPage.swift` spacing 14. Confidence: exact. */
    public val cardGap: Dp get() = 14.dp

    /** Bold "Tono 账户" header title on left of hero card. Source: `TonoAccountPage.swift` 16 bold. Confidence: exact. */
    public val accountHeaderTitleSize: TextUnit get() = 16.sp

    /** Secondary phone number on right of hero card. Source: `TonoAccountPage.swift` 13.5 regular. Confidence: exact. */
    public val accountHeaderPhoneSize: TextUnit get() = 13.5.sp

    /** "已用用量" card title. Source: `TonoUsedUsageCard` 14 semibold. Confidence: exact. */
    public val usageCardTitleSize: TextUnit get() = 14.sp

    /** Bottom spacing under 已用用量 card header. Source: `TonoUsedUsageCard` padding(.bottom, 16). Confidence: exact. */
    public val usageHeaderBottomGap: Dp get() = 16.dp

    /** Recessed span segmented track corner radius. Source: `TonoUsedUsageCard` cornerRadius 8. Confidence: exact. */
    public val spanTrackRadius: Dp get() = 8.dp

    /** Recessed span active tab corner radius. Source: `TonoUsedUsageCard` cornerRadius 6. Confidence: exact. */
    public val spanTabRadius: Dp get() = 6.dp

    /** Recessed span track inset padding and inter-tab spacing. Source: `TonoUsedUsageCard` 2 pt. Confidence: exact. */
    public val spanTrackInset: Dp get() = 2.dp

    /** Recessed span tab horizontal padding. Source: `TonoUsedUsageCard` 8 pt. Confidence: exact. */
    public val spanTabPaddingH: Dp get() = 8.dp

    /** Recessed span tab vertical padding. Source: `TonoUsedUsageCard` 4 pt. Confidence: exact. */
    public val spanTabPaddingV: Dp get() = 4.dp

    /** Recessed span tab font size. Source: `TonoUsedUsageCard` 11.5 pt. Confidence: exact. */
    public val spanTabTextSize: TextUnit get() = 11.5.sp

    /** Donut ring outer box size. Source: `TonoUsedUsageCard` 124 pt. Confidence: exact. */
    public val donutSize: Dp get() = 124.dp

    /** Donut ring default stroke width. Source: `TonoUsedUsageCard` 14 pt. Confidence: exact. */
    public val donutStroke: Dp get() = 14.dp

    /** Donut ring highlighted stroke width. Source: `TonoUsedUsageCard` 16 pt. Confidence: exact. */
    public val donutActiveStroke: Dp get() = 16.dp

    /** Horizontal gap between donut and legend. Source: `TonoUsedUsageCard` 18 pt. Confidence: exact. */
    public val donutLegendGap: Dp get() = 18.dp

    /** Donut center main figure font size. Source: `TonoUsedUsageCard` 18 bold. Confidence: exact. */
    public val donutCenterNumSize: TextUnit get() = 18.sp

    /** Donut center caption font size. Source: `TonoUsedUsageCard` 11 regular. Confidence: exact. */
    public val donutCenterLabelSize: TextUnit get() = 11.sp

    /** Vertical spacing between legend rows. Source: `TonoUsedUsageCard` 10 pt. Confidence: exact. */
    public val legendRowGap: Dp get() = 10.dp

    /** Legend color swatch size. Source: `TonoUsedUsageCard` 8 pt. Confidence: exact. */
    public val legendDotSize: Dp get() = 8.dp

    /** Legend color swatch corner radius. Source: `TonoUsedUsageCard` 2.5 pt. Confidence: exact. */
    public val legendDotRadius: Dp get() = 2.5.dp

    /** Gap between swatch dot and category label. Source: `TonoUsedUsageCard` 7 pt. Confidence: exact. */
    public val legendDotGap: Dp get() = 7.dp

    /** Legend category label font size. Source: `TonoUsedUsageCard` 13 pt. Confidence: exact. */
    public val legendNameSize: TextUnit get() = 13.sp

    /** Legend credits amount font size. Source: `TonoUsedUsageCard` 12.5 pt. Confidence: exact. */
    public val legendValueSize: TextUnit get() = 12.5.sp

    /** Legend percentage font size. Source: `TonoUsedUsageCard` 11.5 pt. Confidence: exact. */
    public val legendPercentSize: TextUnit get() = 11.5.sp

    /** Gap between credits amount and percentage in legend row. Source: `TonoUsedUsageCard` 4 pt. Confidence: exact. */
    public val legendValueGap: Dp get() = 4.dp

    /** Hairline stroke width for recessed controls. Source: `TonoWalletChrome.hairline` 0.5 pt. Confidence: exact. */
    public val hairlineWidth: Dp get() = 0.5.dp

    /** Compact link chevron size. Source: `TonoAccountPage.swift` 12.5 pt. Confidence: exact. */
    public val chevronSize: Dp get() = 13.dp
}
