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

    /** Hero 充值 capsule height. Source: `TonoAccountPage.swift` frame(height: 32). Confidence: exact. */
    public val heroTopupHeight: Dp get() = 32.dp

    /** Hero 充值 capsule padding. Source: `TonoAccountPage.swift` padding(.horizontal, 16). Confidence: exact. */
    public val heroTopupPaddingH: Dp get() = 16.dp
}
