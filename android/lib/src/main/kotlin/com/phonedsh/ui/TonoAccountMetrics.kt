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
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.components.DsSpace

/** Geometry for TonoAccountPage.kt. */
public object TonoAccountMetrics {

    /** `TonoAccountPage.kt`: `nativePaddingBottom`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingBottom: Dp get() = DsSpace.s20 + DsSpace.s4

    /** `TonoAccountPage.kt`: `nativePaddingV`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativePaddingV: Dp get() = DsSpace.s12

    /** `TonoAccountPage.kt`: `nativeSpacing`. Source: Android page as merged in #275; not yet checked against an iOS literal. Confidence: inferred. */
    public val nativeSpacing: Dp get() = DsSpace.s12

    /** Hero & usage card padding. Source: `TonoAccountPage.swift` / `TonoUsedUsageCard` padding(18). Confidence: exact. */
    public val usageCardPadding: Dp get() = DsSpace.s14 + DsSpace.s4

    /** Vertical gap between cards on 账户与用量. Source: `TonoAccountPage.swift` spacing 14. Confidence: exact. */
    public val cardGap: Dp get() = DsSpace.s14

    /** Bottom spacing under 已用用量 card header. Source: `TonoUsedUsageCard` padding(.bottom, 16). Confidence: exact. */
    public val usageHeaderBottomGap: Dp get() = DsSpace.s16

    /** Recessed span segmented track corner radius. Source: `TonoUsedUsageCard` cornerRadius 8. Confidence: exact. */
    public val spanTrackRadius: Dp get() = DsSpace.s8

    /** Recessed span active tab corner radius. Source: `TonoUsedUsageCard` cornerRadius 6. Confidence: exact. */
    public val spanTabRadius: Dp get() = DsSpace.s6

    /** Recessed span track inset padding and inter-tab spacing. Source: `TonoUsedUsageCard` 2 pt. Confidence: exact. */
    public val spanTrackInset: Dp get() = DsSpace.s2

    /** Recessed span tab horizontal padding. Source: `TonoUsedUsageCard` 8 pt. Confidence: exact. */
    public val spanTabPaddingH: Dp get() = DsSpace.s8

    /** Recessed span tab vertical padding. Source: `TonoUsedUsageCard` 4 pt. Confidence: exact. */
    public val spanTabPaddingV: Dp get() = DsSpace.s4

    /** Donut ring outer box size. Source: `TonoUsedUsageCard` 124 pt. Confidence: exact. */
    public val donutSize: Dp get() = 124.dp

    /** Donut ring default stroke width. Source: `TonoUsedUsageCard` 14 pt. Confidence: exact. */
    public val donutStroke: Dp get() = DsSpace.s14

    /** Donut ring highlighted stroke width. Source: `TonoUsedUsageCard` 16 pt. Confidence: exact. */
    public val donutActiveStroke: Dp get() = DsSpace.s16

    /** Horizontal gap between donut and legend. Source: `TonoUsedUsageCard` 18 pt. Confidence: exact. */
    public val donutLegendGap: Dp get() = DsSpace.s14 + DsSpace.s4

    /** Vertical spacing between legend rows. Source: `TonoUsedUsageCard` 10 pt. Confidence: exact. */
    public val legendRowGap: Dp get() = DsSpace.s10

    /** Legend color swatch size. Source: `TonoUsedUsageCard` 8 pt. Confidence: exact. */
    public val legendDotSize: Dp get() = DsSpace.s8

    /** Legend color swatch corner radius. Source: `TonoUsedUsageCard` 2.5 pt. Confidence: exact. */
    public val legendDotRadius: Dp get() = 2.5.dp

    /** Gap between swatch dot and category label. Source: `TonoUsedUsageCard` 7 pt. Confidence: exact. */
    public val legendDotGap: Dp get() = 7.dp

    /** Gap between credits amount and percentage in legend row. Source: `TonoUsedUsageCard` 4 pt. Confidence: exact. */
    public val legendValueGap: Dp get() = DsSpace.s4

    /** Hairline stroke width for recessed controls. Source: `TonoWalletChrome.hairline` 0.5 pt. Confidence: exact. */
    public val hairlineWidth: Dp get() = 0.5.dp

}
