// Material theme bridge & overlay palette contract (BUG-AND-703).
// SPDX-License-Identifier: MIT
//
// `PdshTheme` bridges `MaterialTheme` and `LocalContentColor` directly to the
// single-source `UiTokens` table via [pdshMaterialColorScheme], and shared
// wrappers (`PdshDropdownMenu`, `PdshAlertDialog`, `pdshMenuItemColors`) apply
// the same tokens uniformly. These tests compose the real theme in both dark
// and light modes and assert contrast, surface polarity and slot mapping.
package com.phonedsh.ui.theme

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.max
import kotlin.math.min

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MaterialSurfaceColorsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `dark theme resolves dialog and sheet surfaces to dark tokens`() {
        var darkTokens: UiTokens? = null
        var dialog: MaterialSurfaceColors? = null
        var sheet: MaterialSurfaceColors? = null
        compose.setContent {
            PdshTheme(darkTheme = true) {
                val tokens = LocalUiTokens.current
                darkTokens = tokens
                dialog = materialDialogColors(tokens)
                sheet = materialSheetColors(tokens)
            }
        }
        compose.waitForIdle()

        val tokens = requireNotNull(darkTokens)
        assertTrue(tokens.dark)
        assertEquals(tokens.colors.input, requireNotNull(dialog).container)
        assertEquals(tokens.colors.textPrimary, requireNotNull(dialog).content)
        assertEquals(tokens.colors.page, requireNotNull(sheet).container)
        assertEquals(tokens.colors.textPrimary, requireNotNull(sheet).content)
        assertTrue(
            "the dialog surface must be a dark colour",
            requireNotNull(dialog).container.luminance() < 0.5f,
        )
        assertNotEquals(
            "the dialog must not reuse Material's light fallback",
            UiTokens.resolve(false, 411.dp).colors.input,
            requireNotNull(dialog).container,
        )
    }

    @Test
    fun `light theme keeps the light tokens and no overlay forces dark`() {
        var lightTokens: UiTokens? = null
        var dialog: MaterialSurfaceColors? = null
        compose.setContent {
            PdshTheme(darkTheme = false) {
                val tokens = LocalUiTokens.current
                lightTokens = tokens
                dialog = materialDialogColors(tokens)
            }
        }
        compose.waitForIdle()

        val tokens = requireNotNull(lightTokens)
        assertTrue(!tokens.dark)
        assertEquals(tokens.colors.input, requireNotNull(dialog).container)
        assertNotEquals(
            UiTokens.resolve(true, 411.dp).colors.input,
            requireNotNull(dialog).container,
        )
    }

    @Test
    fun `dark PdshTheme bridges MaterialTheme colorScheme and LocalContentColor with high contrast`() {
        var resolvedTokens: UiTokens? = null
        var resolvedScheme: androidx.compose.material3.ColorScheme? = null
        var resolvedContentColor: Color? = null
        var normalItemText: Color? = null
        var disabledItemText: Color? = null
        var destructiveItemText: Color? = null

        compose.setContent {
            PdshTheme(darkTheme = true) {
                val tokens = LocalUiTokens.current
                resolvedTokens = tokens
                resolvedScheme = MaterialTheme.colorScheme
                resolvedContentColor = LocalContentColor.current
                val normal = pdshMenuItemColors(tokens, destructive = false)
                val destructive = pdshMenuItemColors(tokens, destructive = true)
                normalItemText = normal.textColor
                disabledItemText = normal.disabledTextColor
                destructiveItemText = destructive.textColor
            }
        }
        compose.waitForIdle()

        val tokens = requireNotNull(resolvedTokens)
        val scheme = requireNotNull(resolvedScheme)
        val contentColor = requireNotNull(resolvedContentColor)

        assertEquals(tokens.colors.page, scheme.background)
        assertEquals(tokens.colors.surface, scheme.surface)
        assertEquals(tokens.colors.surface, scheme.surfaceContainer)
        assertEquals(tokens.colors.surface, scheme.surfaceContainerLow)
        assertEquals(tokens.colors.surface, scheme.surfaceContainerHigh)
        assertEquals(tokens.colors.textPrimary, scheme.onSurface)
        assertEquals(tokens.colors.textPrimary, scheme.onBackground)
        assertEquals(tokens.colors.textSecondary, scheme.onSurfaceVariant)
        assertEquals(tokens.colors.accent, scheme.primary)
        assertEquals(tokens.colors.onAccent, scheme.onPrimary)
        assertEquals(tokens.colors.danger, scheme.error)
        assertEquals(tokens.colors.borderList, scheme.outline)
        assertEquals(tokens.colors.borderList, scheme.outlineVariant)
        assertEquals(Color.Transparent, scheme.surfaceTint)
        assertEquals(tokens.colors.textPrimary, contentColor)

        assertEquals(tokens.colors.textPrimary, normalItemText)
        assertEquals(tokens.colors.textTertiary, disabledItemText)
        assertEquals(tokens.colors.danger, destructiveItemText)

        assertTrue(
            "dark menu/dialog surfaceContainer must be dark (not Material #FEF7FF)",
            scheme.surfaceContainer.luminance() < 0.2f,
        )
        assertTrue(
            "dark LocalContentColor must be light ink (never black-on-dark)",
            contentColor.luminance() > 0.7f,
        )
        assertTrue(
            "dark textPrimary on surfaceContainer must exceed 10:1 contrast",
            contrastRatio(contentColor, scheme.surfaceContainer) >= 10.0,
        )
        assertTrue(
            "dark textPrimary on surfaceContainerHigh must exceed 10:1 contrast",
            contrastRatio(scheme.onSurface, scheme.surfaceContainerHigh) >= 10.0,
        )
    }

    @Test
    fun `light PdshTheme bridges MaterialTheme colorScheme and LocalContentColor with high contrast`() {
        var resolvedTokens: UiTokens? = null
        var resolvedScheme: androidx.compose.material3.ColorScheme? = null
        var resolvedContentColor: Color? = null

        compose.setContent {
            PdshTheme(darkTheme = false) {
                resolvedTokens = LocalUiTokens.current
                resolvedScheme = MaterialTheme.colorScheme
                resolvedContentColor = LocalContentColor.current
            }
        }
        compose.waitForIdle()

        val tokens = requireNotNull(resolvedTokens)
        val scheme = requireNotNull(resolvedScheme)
        val contentColor = requireNotNull(resolvedContentColor)

        assertEquals(tokens.colors.page, scheme.background)
        assertEquals(tokens.colors.surface, scheme.surfaceContainer)
        assertEquals(tokens.colors.surface, scheme.surfaceContainerHigh)
        assertEquals(tokens.colors.textPrimary, scheme.onSurface)
        assertEquals(tokens.colors.textPrimary, contentColor)
        assertTrue(
            "light surfaceContainer must be light",
            scheme.surfaceContainer.luminance() > 0.9f,
        )
        assertTrue(
            "light textPrimary on surfaceContainer must exceed 10:1 contrast",
            contrastRatio(contentColor, scheme.surfaceContainer) >= 10.0,
        )
    }

    @Test
    fun `PdshDropdownMenu and PdshAlertDialog propagate dark tokens inside PdshTheme`() {
        var darkTokens: UiTokens? = null
        var menuContentInk: Color? = null
        var dialogSurfaceColor: Color? = null
        var dialogOnSurfaceColor: Color? = null

        compose.setContent {
            PdshTheme(darkTheme = true) {
                val tokens = LocalUiTokens.current
                darkTokens = tokens
                PdshDropdownMenu(
                    expanded = true,
                    onDismissRequest = {},
                ) {
                    menuContentInk = LocalContentColor.current
                    DropdownMenuItem(
                        text = { Text("暗色菜单项") },
                        colors = pdshMenuItemColors(tokens),
                        onClick = {},
                    )
                    PdshMenuDivider()
                }
                PdshAlertDialog(
                    onDismissRequest = {},
                    title = { Text("暗色弹窗标题") },
                    text = {
                        dialogSurfaceColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        dialogOnSurfaceColor = MaterialTheme.colorScheme.onSurface
                        Text("暗色弹窗正文")
                    },
                    confirmButton = {
                        TextButton(onClick = {}) { Text("好") }
                    },
                )
            }
        }
        compose.waitForIdle()

        val tokens = requireNotNull(darkTokens)
        compose.onNodeWithText("暗色菜单项").assertIsDisplayed()
        compose.onNodeWithText("暗色弹窗标题").assertIsDisplayed()
        compose.onNodeWithText("暗色弹窗正文").assertIsDisplayed()
        assertEquals(tokens.colors.textPrimary, menuContentInk)
        assertEquals(tokens.colors.surface, dialogSurfaceColor)
        assertEquals(tokens.colors.textPrimary, dialogOnSurfaceColor)
        assertTrue(
            "menu text ink must contrast cleanly against dark surface",
            contrastRatio(requireNotNull(menuContentInk), tokens.colors.surface) >= 10.0,
        )
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = foreground.luminance().toDouble()
        val l2 = background.luminance().toDouble()
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
