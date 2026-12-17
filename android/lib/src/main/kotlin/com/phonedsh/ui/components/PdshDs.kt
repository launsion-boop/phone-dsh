// Shared UI roles (colour, type, spacing, radius, motion) the components read.
// SPDX-License-Identifier: MIT
//
// A role is only a *name* for a token that already exists in
// `spec/ui/v1/tokens.json`; nothing here types a hex value or a size. Values
// are read through the generated `UiTokenData`.
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.SettingsMetrics
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.UiColors
import com.phonedsh.ui.theme.UiTokens
import com.phonedsh.ui.theme.UiType
import com.phonedsh.ui.theme.generated.HomeSpecData
import com.phonedsh.ui.theme.generated.UiTokenData

/** colour roles, light/dark resolved by the active theme. */
@Immutable
public data class DsColors(
    public val bgPage: Color,
    public val bgRecessed: Color,
    public val surfaceCard: Color,
    public val surfaceRecessedCard: Color,
    public val surfaceElevated: Color,
    public val surfaceMuted: Color,
    public val fillPrimary: Color,
    public val inkOnPrimary: Color,
    public val textPrimary: Color,
    public val textSecondary: Color,
    public val textTertiary: Color,
    public val textPlaceholder: Color,
    public val iconMuted: Color,
    public val borderDefault: Color,
    public val statusSuccess: Color,
    public val statusDanger: Color,
    public val statusWarning: Color,
    public val overlayDim: Color,
) {
    public companion object {
        /** The role -> token table, in one place. */
        public fun from(c: UiColors): DsColors = DsColors(
            bgPage = c.page,
            bgRecessed = c.recessedPage,
            surfaceCard = c.surface,
            surfaceRecessedCard = c.recessedCard,
            surfaceElevated = c.elevatedChat,
            surfaceMuted = c.userBubble,
            fillPrimary = c.primaryButton,
            inkOnPrimary = c.primaryButtonInk,
            textPrimary = c.textPrimary,
            textSecondary = c.textSecondary,
            textTertiary = c.textTertiary,
            textPlaceholder = c.inputPlaceholder,
            iconMuted = c.iconMuted,
            borderDefault = c.borderList,
            statusSuccess = c.homeSuccess,
            statusDanger = c.pageDanger,
            statusWarning = c.pageWarning,
            overlayDim = c.underLayerVeil,
        )
    }
}

/** type roles. `secondary` is the 13/18 caption-height variant. */
@Immutable
public data class DsType(
    public val largeTitle: TextStyle,
    public val navTitle: TextStyle,
    public val headline: TextStyle,
    public val body: TextStyle,
    public val callout: TextStyle,
    public val listItem: TextStyle,
    public val secondary: TextStyle,
    public val caption: TextStyle,
    public val tag: TextStyle,
    public val micro: TextStyle,
    public val code: TextStyle,
) {
    public companion object {
        public fun from(t: UiType): DsType = DsType(
            largeTitle = t.largeTitle,
            navTitle = t.navTitle,
            headline = t.buttonLabel,
            body = t.homeBody,
            callout = t.processBody,
            listItem = t.listItem,
            secondary = t.secondaryCompact,
            caption = t.caption,
            tag = t.tagLabel,
            micro = t.micro,
            code = t.code,
        )
    }
}

/**
 * the spacing scale (only the steps that have a token) and
 * the semantic insets/gaps. Values are token-backed, so a token edit moves
 * every component; [PdshDsFoundationsTest] pins each step to the written scale.
 */
@Immutable
public object DsSpace {
    public val s0: Dp = 0.dp
    public val s2: Dp get() = UiTokenData.spacingCodeBlockOuterInsetV.value.dp
    public val s4: Dp get() = UiTokenData.spacingJsonChevronGap.value.dp
    public val s6: Dp get() = UiTokenData.spacingIconText.value.dp
    public val s8: Dp get() = UiTokenData.spacingDisclosureGap.value.dp
    public val s10: Dp get() = UiTokenData.spacingBadgeInsetH.value.dp
    public val s12: Dp get() = UiTokenData.spacingCardInset.value.dp
    public val s14: Dp get() = UiTokenData.geometryCardPadding.value.dp
    public val s16: Dp get() = UiTokenData.spacingParagraphGap.value.dp
    public val s20: Dp get() = UiTokenData.spacingBlockGap.value.dp

    /** `inset.page`: page left/right margin (`contentInset`). */
    public val insetPage: Dp get() = UiTokenData.geometryContentInset.value.dp
    /** `inset.chrome`: top/bottom bar margin (`chromeInset`). */
    public val insetChrome: Dp get() = UiTokenData.geometryChromeInset.value.dp

    /**
     * Section title and footnote indent: lined up with the row content inside the
     * card (iOS grouped list), the measured settings label indent (33).
     */
    public val insetSectionLabel: Dp get() = com.phonedsh.ui.surface.SettingsSectionLabelIndent
    /** `inset.card`: card padding (`cardPadding`). */
    public val insetCard: Dp get() = s14
    /** `inset.compact`: compact card / badge-group padding (`cardInset`). */
    public val insetCompact: Dp get() = s12
    /** `gap.block`: between blocks. */
    public val gapBlock: Dp get() = s20
    /** `gap.paragraph`: between paragraphs / groups. */
    public val gapParagraph: Dp get() = s16
    /** `gap.related`: related elements in one group (`disclosureGap`). */
    public val gapRelated: Dp get() = s8
    /** `gap.iconText`: icon and its text. */
    public val gapIconText: Dp get() = s6

    /**
     * `gap.transcriptSameSender`: between consecutive rows of one sender in a
     * conversation transcript, and between a message and its attached status line
     * ("Reply failed"). List-level (applied from the previous row), never per-row padding.
     */
    public val transcriptSameSender: Dp get() = s4
    /**
     * `gap.transcriptTurn`: at a sender change and after a status row. One fixed value
     * so the transcript keeps a single rhythm.
     */
    public val transcriptTurnGap: Dp get() = s16
}

/** radius roles. */
@Immutable
public object DsRadius {
    /** `radius.chip` 8: small tags, badges. */
    public val chip: Dp get() = UiTokenData.radiusChip.value.dp
    /** `radius.control` 12 (`radius.card` token): inputs, non-pill buttons. */
    public val control: Dp get() = UiTokenData.radiusCard.value.dp
    /** `radius.card` 16 (`radius.cardLarge` token): ordinary cards. */
    public val card: Dp get() = UiTokenData.radiusCardLarge.value.dp
    /** `radius.listCard` 18: grouped list card. */
    public val listCard: Dp get() = UiTokenData.radiusListCard.value.dp
    /** `radius.bubble` 24. */
    public val bubble: Dp get() = UiTokenData.radiusBubble.value.dp
    /** `radius.pill`: fully rounded; use with `RoundedCornerShape(percent = 50)`. */
    public const val PILL_PERCENT: Int = 50
}

/** Component sizes that come from geometry tokens. */
@Immutable
public object DsSize {
    public val buttonLarge: Dp get() = UiTokenData.geometryHomePrimaryButtonHeight.value.dp
    public val buttonMedium: Dp get() = UiTokenData.geometrySecondaryButtonHeight.value.dp
    public val buttonSmall: Dp get() = UiTokenData.geometryDsButtonSmallHeight.value.dp
    public val buttonInline: Dp get() = UiTokenData.geometryDsButtonInlineHeight.value.dp
    public val textField: Dp get() = UiTokenData.geometryDsTextFieldHeight.value.dp
    public val listRowMin: Dp get() = UiTokenData.geometryDefaultMinListRowHeight.value.dp
    public val listRowCompactMin: Dp get() = UiTokenData.geometryPageRowMinHeight.value.dp
    public val badgeHeight: Dp get() = UiTokenData.geometryStatPillMinHeight.value.dp
    /**
     * Minimum interactive area. Android >= 48 x 48 dp (iOS is 44 pt).
     * There is no dedicated token (it is an Android accessibility rule with no iOS
     * owner line), so this reads the 48 that `defaultMinListRowHeight` already
     * carries; [PdshDsFoundationsTest] pins the value. See the task report's
     * CONTRACT CHANGE REQUEST on a `touchTarget` token.
     */
    public val touchTarget: Dp get() = UiTokenData.geometryDefaultMinListRowHeight.value.dp
    public val iconButtonSmall: Dp get() = UiTokenData.geometrySendButton.value.dp
    public val iconButtonLarge: Dp get() = UiTokenData.geometryNavButton.value.dp
    public val iconSmall: Dp get() = UiTokenData.geometryProcessIcon.value.dp
    public val iconLarge: Dp get() = UiTokenData.geometryNavIcon.value.dp
    public val statusDot: Dp get() = UiTokenData.geometryStatusDotDiameter.value.dp
    public val emptyStateMaxWidth: Dp get() = UiTokenData.geometryDsEmptyStateMaxWidth.value.dp
    public val emptyStateIcon: Dp get() = UiTokenData.geometryDsEmptyStateIcon.value.dp
    public val hairline: Dp get() = UiTokenData.strokeHairline.value.dp
    /** `PdshAvatar` sizes (iOS `BotFishView` call sites; tokens `geometry.dsAvatar*`). */
    public val avatarSmall: Dp get() = UiTokenData.geometryDsAvatarSmall.value.dp
    public val avatarMedium: Dp get() = UiTokenData.geometryDsAvatarMedium.value.dp
    public val avatarLarge: Dp get() = UiTokenData.geometryDsAvatarLarge.value.dp
    public val avatarHero: Dp get() = UiTokenData.geometryDsAvatarHero.value.dp
    /**
     * Visual (not tappable) height of a segmented control's segment. It reads the
     * page-local measured `SettingsMetrics` value the legacy Discover tab bar
     * already used; the tappable box around it is [touchTarget].
     */
    public val segmentedHeight: Dp get() = SettingsMetrics.segmentedHeight
}

/** One motion role: duration plus the spec's curve resolved to a Compose easing. */
@Immutable
public class DsMotionSpec internal constructor(
    public val durationMs: Int,
    public val curve: String,
    public val easing: Easing,
) {
    public fun <T> tween(): TweenSpec<T> = tween(durationMillis = durationMs, easing = easing)
}

/** Motion roles. */
@Immutable
public object DsMotion {
    private val table = UiTokens.resolve(dark = false).motion
    public val press: DsMotionSpec = DsMotionSpec(table.pressedMs, table.pressedCurve, table.pressedEasing)
    public val quick: DsMotionSpec = DsMotionSpec(table.disclosureMs, table.disclosureCurve, table.disclosureEasing)
    public val standard: DsMotionSpec = DsMotionSpec(table.standardMs, table.standardCurve, table.standardEasing)
}

/** Opacity behaviours that already exist as HomeSpec component metrics. */
@Immutable
public object DsOpacity {
    /** `HomePrimaryButtonStyle` disabled (0.25). */
    public val disabled: Float get() = HomeSpecData.HOME_PRIMARY_BUTTON_DISABLED_OPACITY
    /** Pressed content opacity (0.8) is applied by `Modifier.primaryPressed`. */
    public val pressed: Float get() = HomeSpecData.HOME_PRIMARY_BUTTON_PRESSED_OPACITY

    /**
     * Badge tint. iOS anchor:
     * `OnboardingTestFlowView.swift:1667` `statusDotColor.opacity(0.12)`. No token
     * exists and `componentMetrics` only accepts HomeSpec.swift sources, so this
     * is an interim ds-package constant (CONTRACT CHANGE REQUEST in the task report).
     */
    internal const val BADGE_TINT: Float = 0.12f

    /**
     * Focused field border. iOS
     * anchor: `OnboardingTestFlowView.swift:1247` `accentColor.opacity(0.6)`.
     * Same interim status as [BADGE_TINT].
     */
    internal const val FOCUS_BORDER: Float = 0.6f
}

/**
 * Entry point of the role layer: `PdshDs.colors.textSecondary`,
 * `PdshDs.type.caption`, `PdshDs.space.s12`, `PdshDs.radius.card`,
 * `PdshDs.motion.standard`.
 *
 * `colors` and `type` follow the active theme (light/dark, user type
 * preferences); the other tables are theme-independent token reads.
 */
public object PdshDs {
    public val colors: DsColors
        @Composable get() {
            val c = LocalUiTokens.current.colors
            return remember(c) { DsColors.from(c) }
        }

    public val type: DsType
        @Composable get() {
            val t = LocalUiType.current
            return remember(t) { DsType.from(t) }
        }

    public val space: DsSpace get() = DsSpace
    public val radius: DsRadius get() = DsRadius
    public val size: DsSize get() = DsSize
    public val motion: DsMotion get() = DsMotion
    public val opacity: DsOpacity get() = DsOpacity
}

/**
 * Drawer list rows (Bot list, DSH sessions): one selected-row role. The selected row
 * is the `HomeSpec.userBubble` fill at [DsRadius.control] (bot-drawer.md; the
 * sessions list already did this), never a bordered card. Rows in both lists are
 * separated by [DsSpace.s4].
 */
public object DsDrawerRow {
    public val shape: androidx.compose.ui.graphics.Shape
        get() = androidx.compose.foundation.shape.RoundedCornerShape(DsRadius.control)
    public val rowGap: Dp get() = DsSpace.s4
}

/** The selected-row surface shared by drawer lists; unselected rows have no surface. */
@androidx.compose.runtime.Composable
public fun androidx.compose.ui.Modifier.pdshDrawerRowSelected(selected: Boolean): androidx.compose.ui.Modifier =
    if (selected) this.background(PdshDs.colors.surfaceMuted, DsDrawerRow.shape) else this
