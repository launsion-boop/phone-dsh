// The 发现 tab's iOS-written geometry (`ConnectorsPage.swift`).
// SPDX-License-Identifier: MIT
//
// Every value is a literal the baseline source writes; the line is cited on each.
// The page is a `.homeGroupedList()` (`:91`), so its card margins, radius and row
// pitch are the settings family's (`SettingsMetrics`), not repeated here.
//
// Confidence: see the vocabulary in `ChatMetrics.kt`. "exact" = the literal in the
// Swift source; nothing here was measured from a screenshot.

package com.phonedsh.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.theme.generated.UiTokenData

/** 发现 page and connector sheet geometry. */
public object ConnectorsMetrics {
    /** Row tile side. Source: `ConnectorsPage.swift:134` (`ConnectorTile(…, size: 44)`). Page-local. Confidence: exact. */
    public val rowTile: Dp get() = 44.dp

    /** Sheet tile side. Source: `:198` (`size: 96`). Page-local. Confidence: exact. */
    public val sheetTile: Dp get() = 96.dp

    /** Tile corner radius as a share of its side. Source: `:167` (`cornerRadius: size * 0.27`). Page-local ratio. Confidence: exact. */
    public const val TILE_RADIUS_RATIO: Float = 0.27f

    /** Tile glyph as a share of its side. Source: `:163` (`size * 0.46`). Page-local ratio. Confidence: exact. */
    public const val TILE_GLYPH_RATIO: Float = 0.46f

    /** Row spacing between tile, text and pill. Source: `:133` (`HStack(spacing: 14)`). Page-local. Confidence: exact. */
    public val rowSpacing: Dp get() = 14.dp

    /** Row vertical padding. Source: `:147` (`.padding(.vertical, 4)`) plus native list insets. The combined 19pt inset gives an 82pt row with the 44pt tile. */
    public val rowPaddingV: Dp get() = 19.dp

    /** Row separator leading inset. Source: `:151` (`listRowSeparatorLeading … 58`) plus the 16 pt card inset. Page-local. Confidence: approximate. */
    public val rowSeparatorInset: Dp get() = 74.dp

    /** Subtitle under the connector name; resolves `typography.secondary` (13). Source: `:140` (`.font(.system(size: 13))`). */
    public val subtitleSize: TextUnit get() = UiTokenData.typeSecondary.baseSize.sp

    /** Pill label. Source: `:178` (`.font(.system(size: 15, weight: .semibold))`). Page-local. Confidence: exact. */
    public val pillTextSize: TextUnit get() = 15.sp

    /** Pill horizontal padding. Source: `:180` (`.padding(.horizontal, 16)`). Page-local. Confidence: exact. */
    public val pillPaddingH: Dp get() = 16.dp

    /** Pill height. Source: `:181` (`.frame(height: 32)`). Page-local. Confidence: exact. */
    public val pillHeight: Dp get() = 32.dp

    /** Material reserves the grabber area above the tile. Avoid a second top inset. */
    public val sheetTileTop: Dp get() = 0.dp

    /** Sheet title size. Source: `:202` (`.font(.system(size: 24, weight: .bold))`). Page-local. Confidence: exact. */
    public val sheetTitleSize: TextUnit get() = 24.sp

    /** Compact gap beneath the tile inside the platform medium sheet. */
    public val sheetTitleTop: Dp get() = 6.dp

    /** Gap above the primary action inside the platform medium sheet. */
    public val sheetActionTop: Dp get() = 8.dp

    /** Sheet action max width. Source: `:207` (`.frame(maxWidth: 260)`). Page-local. Confidence: exact. */
    public val sheetActionMaxWidth: Dp get() = 260.dp

    /** Sheet body top. Source: `:222` (`.padding(.top, 28)`). Page-local. Confidence: exact. */
    public val sheetBodyTop: Dp get() = 28.dp

    /** Sheet body bottom. Source: `:223` (`.padding(.bottom, 32)`). Page-local. Confidence: exact. */
    public val sheetBodyBottom: Dp get() = 32.dp

    /** Sheet body spacing. Source: `:210` (`VStack(alignment: .leading, spacing: 14)`). Page-local. Confidence: exact. */
    public val sheetBodySpacing: Dp get() = 14.dp

    /** Sheet summary and 关于此连接器 header size; resolves `typography.process` (15). Source: `:212`, `:216` (`size: 15`). */
    public val sheetBodyTextSize: TextUnit get() = UiTokenData.typeProcess.baseSize.sp

    /** 关于此连接器 header top. Source: `:218` (`.padding(.top, 10)`). Page-local. Confidence: exact. */
    public val aboutHeaderTop: Dp get() = 10.dp

    /** About card radius. Source: `:317` (`RoundedRectangle(cornerRadius: 20)`). Page-local. Confidence: exact. */
    public val aboutCardRadius: Dp get() = 20.dp

    /** About row padding. Source: `:338` (`.padding(16)`). Page-local. Confidence: exact. */
    public val aboutRowPadding: Dp get() = 16.dp

    /** About detail line under the row title. Source: `:327` (`VStack(… spacing: 4)`). Page-local. Confidence: exact. */
    public val aboutRowSpacing: Dp get() = 4.dp

    /** Active status dot diameter in Discover rows and hero badge (`ConnectorsPage.swift:622,760`: `width: 7, height: 7`). */
    public val statusDotSize: Dp get() = 7.dp

    /** List bottom clearance above the bottom menu. Approximate: the grouped list's own bottom inset. Page-local. */
    public val listBottom: Dp get() = 24.dp
}
