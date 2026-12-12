// The 发现 tab's device guide, nearby scan, bound hardware and inline ADB geometry.
// SPDX-License-Identifier: MIT
//
// These values were typed inline in `page/ConnectorsPage.kt` by #293 and moved
// here unchanged so the page layer reads named constants (`HomeMetricsTest`).
// None of these is verified against the iOS source element by element yet, so
// every value is `inferred`. Where iOS `ConnectorsPage.swift`
// (`DiscoverDeviceGuidePage`, `:876`–`:2441`) states the same number, the KDoc
// lists those lines as the place to check. The inline and manual ADB flows are
// Android-only.
//
// Confidence: see the vocabulary in `ChatMetrics.kt`.

package com.phonedsh.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Discover device guide, nearby scan, bound hardware and inline ADB geometry. */
public object DiscoverMetrics {
    /** Vertical padding of a Discover guide, scanning or action row. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val rowPaddingV: Dp get() = 14.dp

    /** Gap between a row's leading icon or spinner and its text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:970,:1141,:1251` (element match not verified line by line). Confidence: inferred. */
    public val rowGap: Dp get() = 12.dp

    /** Gap between stacked items inside a guide, scanning or tips block. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1088,:1824` (element match not verified line by line). Confidence: inferred. */
    public val itemGap: Dp get() = 10.dp

    /** Vertical spacing of the manual ADB dialog's stack. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val dialogSpacing: Dp get() = 12.dp

    /** Gap between the manual ADB dialog's buttons. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val dialogButtonGap: Dp get() = 10.dp

    /** Inline scanning spinner diameter. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1253,:1353,:1447` (element match not verified line by line). Confidence: inferred. */
    public val spinnerSize: Dp get() = 16.dp

    /** Inline scanning spinner stroke width. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val spinnerStroke: Dp get() = 2.dp

    /** Section header and caption text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1294,:1317,:1378` (element match not verified line by line). Confidence: inferred. */
    public val captionTextSize: TextUnit get() = 13.sp

    /** Detail and status-line text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1854,:1871,:1892` (element match not verified line by line). Confidence: inferred. */
    public val detailTextSize: TextUnit get() = 13.5.sp

    /** Pill, status and hint text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1333,:1479,:1484` (element match not verified line by line). Confidence: inferred. */
    public val smallTextSize: TextUnit get() = 12.5.sp

    /** Address, phase and error meta text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1187,:1195,:1264` (element match not verified line by line). Confidence: inferred. */
    public val metaTextSize: TextUnit get() = 12.sp

    /** Row and secondary-action title text. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val rowTitleTextSize: TextUnit get() = 14.5.sp

    /** Body, field and button text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:937,:978,:990` (element match not verified line by line). Confidence: inferred. */
    public val bodyTextSize: TextUnit get() = 15.sp

    /** Guide card title text. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1253,:1353,:1447` (element match not verified line by line). Confidence: inferred. */
    public val cardTitleTextSize: TextUnit get() = 16.sp

    /** Manual ADB dialog title text. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val dialogTitleTextSize: TextUnit get() = 17.sp

    /** Manual ADB dialog tertiary button text. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val tertiaryButtonTextSize: TextUnit get() = 14.sp

    /** Line height for small and meta text. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val smallLineHeight: TextUnit get() = 17.sp

    /** Line height for detail and caption paragraphs. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val detailLineHeight: TextUnit get() = 19.sp

    /** Status chip corner radius. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val chipRadius: Dp get() = 8.dp

    /** Status chip horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val chipPaddingH: Dp get() = 8.dp

    /** Status chip vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1158,:1328,:1420` (element match not verified line by line). Confidence: inferred. */
    public val chipPaddingV: Dp get() = 4.dp

    /** Bound-device status chip vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val statusChipPaddingV: Dp get() = 5.dp

    /** Minimum tappable row height. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val minTouchTarget: Dp get() = 44.dp

    /** Section header vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1158,:1328,:1420` (element match not verified line by line). Confidence: inferred. */
    public val sectionHeaderPaddingV: Dp get() = 4.dp

    /** Nearby list vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1158,:1328,:1420` (element match not verified line by line). Confidence: inferred. */
    public val listPaddingV: Dp get() = 4.dp

    /** Card and row button corner radius. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1256,:1356,:1450` (element match not verified line by line). Confidence: inferred. */
    public val buttonRadius: Dp get() = 10.dp

    /** Card and row button horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1296,:1319,:1380` (element match not verified line by line). Confidence: inferred. */
    public val buttonPaddingH: Dp get() = 14.dp

    /** Card and row button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val buttonPaddingV: Dp get() = 9.dp

    /** Inline ADB candidate button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val smallButtonPaddingV: Dp get() = 7.dp

    /** Nearby filter pill horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val pillPaddingH: Dp get() = 10.dp

    /** Nearby filter pill vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:975,:1503,:1545` (element match not verified line by line). Confidence: inferred. */
    public val pillPaddingV: Dp get() = 6.dp

    /** Nearby candidate row vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val candidateRowPaddingV: Dp get() = 10.dp

    /** Nearby candidate row inner spacing. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1350,:2238,:2269` (element match not verified line by line). Confidence: inferred. */
    public val candidateRowSpacing: Dp get() = 4.dp

    /** Nearby candidate device icon side. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val candidateIconSize: Dp get() = 36.dp

    /** Gap between a row title and its subtitle. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1258,:1357` (element match not verified line by line). Confidence: inferred. */
    public val titleSubtitleGap: Dp get() = 2.dp

    /** Gap between stacked text lines in a candidate or step row. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1827,:2370` (element match not verified line by line). Confidence: inferred. */
    public val textLineGap: Dp get() = 3.dp

    /** Nearby candidate connect button height. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1297,:1320,:1381` (element match not verified line by line). Confidence: inferred. */
    public val connectButtonHeight: Dp get() = 32.dp

    /** Bound-device and ADB candidate row vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val compactRowPaddingV: Dp get() = 12.dp

    /** Bound-device row inner spacing. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1491,:1845` (element match not verified line by line). Confidence: inferred. */
    public val boundRowSpacing: Dp get() = 8.dp

    /** Bound-device icon side. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1255,:1355,:1449` (element match not verified line by line). Confidence: inferred. */
    public val boundIconSize: Dp get() = 34.dp

    /** Gap between the bound-device status dot and its label. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1832,:2243,:2274` (element match not verified line by line). Confidence: inferred. */
    public val statusDotGap: Dp get() = 6.dp

    /** Bound-device status dot diameter. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val boundStatusDotSize: Dp get() = 6.dp

    /** Bound-device action button minimum height. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val compactButtonMinHeight: Dp get() = 34.dp

    /** Bound-device action button horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1872` (element match not verified line by line). Confidence: inferred. */
    public val compactButtonPaddingH: Dp get() = 12.dp

    /** Bound-device primary action button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1856,:1873,:1895` (element match not verified line by line). Confidence: inferred. */
    public val compactButtonPaddingV: Dp get() = 8.dp

    /** Gap between bound-device action buttons. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1491,:1845` (element match not verified line by line). Confidence: inferred. */
    public val buttonGap: Dp get() = 8.dp

    /** Manual ADB dialog top corner radius. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val sheetRadius: Dp get() = 20.dp

    /** Manual ADB dialog horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val dialogPaddingH: Dp get() = 20.dp

    /** Manual ADB dialog vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val dialogPaddingV: Dp get() = 18.dp

    /** Manual ADB dialog close button horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val closeButtonPaddingH: Dp get() = 6.dp

    /** Manual ADB dialog close button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val closeButtonPaddingV: Dp get() = 4.dp

    /** Manual ADB dialog text field corner radius. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val fieldRadius: Dp get() = 10.dp

    /** Manual ADB dialog text field horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val fieldPaddingH: Dp get() = 14.dp

    /** Manual ADB dialog text field vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val fieldPaddingV: Dp get() = 12.dp

    /** Dialog and secondary-action button corner radius. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val largeButtonRadius: Dp get() = 12.dp

    /** Manual ADB dialog primary button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val largeButtonPaddingV: Dp get() = 12.dp

    /** Manual ADB dialog tertiary button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293 (manual/inline ADB flow, no iOS counterpart). Confidence: inferred. */
    public val tertiaryButtonPaddingV: Dp get() = 11.dp

    /** Secondary action button minimum height. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val secondaryActionMinHeight: Dp get() = 42.dp

    /** Secondary action button horizontal padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val secondaryActionPaddingH: Dp get() = 16.dp

    /** Secondary action button vertical padding. Source: Android `ConnectorsPage.kt` as merged in #293; no matching literal in iOS `DiscoverDeviceGuidePage`. Confidence: inferred. */
    public val secondaryActionPaddingV: Dp get() = 10.dp

    /** Spacing between setup steps. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:2235` (element match not verified line by line). Confidence: inferred. */
    public val stepsSpacing: Dp get() = 14.dp

    /** 接入指引 step gap, titles only. Source: `ConnectorsPage.swift` guide VStack(spacing: 12). Confidence: exact. */
    public val guideStepGap: Dp get() = 12.dp

    /** Setup step number badge side. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:2366` (element match not verified line by line). Confidence: inferred. */
    public val stepBadgeSize: Dp get() = 24.dp

    /** Tip bullet icon side. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:1253,:1353,:1447` (element match not verified line by line). Confidence: inferred. */
    public val tipIconSize: Dp get() = 16.dp

    /** Tip bullet icon top offset. Source: Android `ConnectorsPage.kt` as merged in #293; iOS `ConnectorsPage.swift` states the same value at `:945,:1092,:1098` (element match not verified line by line). Confidence: inferred. */
    public val tipIconTop: Dp get() = 2.dp
}
