// The role layer resolves to the expected token values.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.theme.UiTokens
import com.phonedsh.ui.theme.UiType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PdshDsFoundationsTest {
    @Test
    fun `spacing scale equals foundations section 3`() {
        assertEquals(
            listOf(0f, 2f, 4f, 6f, 8f, 10f, 12f, 14f, 16f, 20f),
            listOf(DsSpace.s0, DsSpace.s2, DsSpace.s4, DsSpace.s6, DsSpace.s8, DsSpace.s10, DsSpace.s12, DsSpace.s14, DsSpace.s16, DsSpace.s20).map { it.value },
        )
        assertEquals(20.dp, DsSpace.insetPage)
        assertEquals(16.dp, DsSpace.insetChrome)
        assertEquals(14.dp, DsSpace.insetCard)
        assertEquals(12.dp, DsSpace.insetCompact)
        assertEquals(20.dp, DsSpace.gapBlock)
        assertEquals(16.dp, DsSpace.gapParagraph)
        assertEquals(8.dp, DsSpace.gapRelated)
        assertEquals(6.dp, DsSpace.gapIconText)
    }

    @Test
    fun `radius roles equal foundations section 4`() {
        assertEquals(8.dp, DsRadius.chip)
        assertEquals(12.dp, DsRadius.control)
        assertEquals(16.dp, DsRadius.card)
        assertEquals(18.dp, DsRadius.listCard)
        assertEquals(24.dp, DsRadius.bubble)
    }

    @Test
    fun `component sizes come from tokens and match the expected sizes`() {
        assertEquals(50.dp, DsSize.buttonLarge)
        assertEquals(44.dp, DsSize.buttonMedium)
        assertEquals(32.dp, DsSize.buttonSmall)
        assertEquals(38.dp, DsSize.buttonInline)
        assertEquals(52.dp, DsSize.textField)
        assertEquals(48.dp, DsSize.listRowMin)
        assertEquals(44.dp, DsSize.listRowCompactMin)
        assertEquals(20.dp, DsSize.badgeHeight)
        assertEquals(48.dp, DsSize.touchTarget)
        assertEquals(36.dp, DsSize.iconButtonSmall)
        assertEquals(18.dp, DsSize.iconSmall)
        assertEquals(22.dp, DsSize.iconLarge)
        assertEquals(296.dp, DsSize.emptyStateMaxWidth)
        assertEquals(0.5f, DsSize.hairline.value, 0f)
    }

    @Test
    fun `no type role is below 11sp`() {
        val type = DsType.from(UiType.fromSpec())
        for ((name, style) in mapOf(
            "largeTitle" to type.largeTitle, "navTitle" to type.navTitle, "headline" to type.headline,
            "body" to type.body, "callout" to type.callout, "listItem" to type.listItem,
            "secondary" to type.secondary, "caption" to type.caption, "tag" to type.tag,
            "micro" to type.micro, "code" to type.code,
        )) {
            org.junit.Assert.assertTrue("$name ${style.fontSize}", style.fontSize.value >= 11f)
        }
    }

    @Test
    fun `motion roles carry the spec durations and curves`() {
        assertEquals(120, DsMotion.press.durationMs)
        assertEquals(160, DsMotion.quick.durationMs)
        assertEquals(220, DsMotion.standard.durationMs)
        assertEquals("easeOut", DsMotion.standard.curve)
    }

    @Test
    fun `type roles carry the spec sizes weights and line boxes`() {
        val type = DsType.from(UiType.fromSpec())
        assertEquals(13f, type.secondary.fontSize.value, 0f)
        assertEquals(18f, type.secondary.lineHeight.value, 0f)
        assertEquals(11f, type.micro.fontSize.value, 0f)
        assertEquals(14f, type.micro.lineHeight.value, 0f)
        assertEquals(FontWeight(500), type.micro.fontWeight)
        assertEquals(12f, type.caption.fontSize.value, 0f)
        assertEquals(14f, type.listItem.fontSize.value, 0f)
        assertEquals(16f, type.headline.fontSize.value, 0f)
        assertEquals(FontWeight(600), type.headline.fontWeight)
        // `secondary` the token keeps its 24 line; the DS role is the 18 variant.
        assertEquals(24f, UiType.fromSpec().secondary.lineHeight.value, 0f)
    }

    @Test
    fun `colour roles resolve per mode without literals`() {
        val light = DsColors.from(UiTokens.resolve(dark = false).colors)
        val dark = DsColors.from(UiTokens.resolve(dark = true).colors)
        assertNotEquals(light.bgPage, dark.bgPage)
        assertNotEquals(light.textPrimary, dark.textPrimary)
        assertEquals(UiTokens.resolve(false).colors.userBubble, light.surfaceMuted)
        assertEquals(UiTokens.resolve(true).colors.pageDanger, dark.statusDanger)
    }

    @Test
    fun `the new token groups are reachable from the theme tables`() {
        val tokens = UiTokens.resolve(dark = false)
        assertEquals(220, tokens.motion.standardMs)
        assertEquals(8.dp, tokens.radius.chip)
        assertEquals(16.dp, tokens.radius.cardLarge)
        assertEquals(18.dp, tokens.radius.listCard)
    }
}
