// Root press indication & shared clipped button primitives contract (BUG-AND-702).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.press

import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.SpecFixtures
import com.phonedsh.ui.surface.GlassPill
import com.phonedsh.ui.surface.PdshFloatingSurfaceButton
import com.phonedsh.ui.surface.PdshHeaderActionPill
import com.phonedsh.ui.surface.PdshIconButton
import com.phonedsh.ui.theme.PdshTheme
import com.phonedsh.ui.theme.generated.UiTokenData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshPressIndicationAndControlsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `PdshTheme installs PdshPressIndication in both light and dark modes`() {
        var lightIndication: Indication? = null
        var darkIndication: Indication? = null
        compose.setContent {
            PdshTheme(darkTheme = false) {
                lightIndication = LocalIndication.current
            }
            PdshTheme(darkTheme = true) {
                darkIndication = LocalIndication.current
            }
        }
        compose.waitForIdle()

        assertSame("light theme must install PdshPressIndication", PdshPressIndication, lightIndication)
        assertSame("dark theme must install PdshPressIndication", PdshPressIndication, darkIndication)
        assertEquals(
            "overlay alpha comes from interaction.pressed.pillOverlay (0.06)",
            UiTokenData.pressed.pillOverlay,
            PdshPressIndication.OVERLAY_ALPHA,
            0f,
        )
        assertEquals(0.06f, PdshPressIndication.OVERLAY_ALPHA, 0.0001f)
    }

    @Test
    fun `PdshFloatingSurfaceButton and PdshIconButton handle clicks and respect enabled`() {
        var floatingClicks = 0
        var iconClicks = 0
        var disabledClicks = 0
        compose.setContent {
            PdshTheme(darkTheme = false) {
                Column {
                    PdshFloatingSurfaceButton(
                        onClick = { floatingClicks++ },
                        shape = CircleShape,
                        contentDescription = "打开抽屉",
                        modifier = Modifier.size(HomeMetrics.navButton).testTag("floating.btn"),
                    ) {
                        Text("=")
                    }
                    PdshIconButton(
                        onClick = { iconClicks++ },
                        size = 36.dp,
                        contentDescription = "关闭",
                        modifier = Modifier.testTag("icon.btn"),
                    ) {
                        Text("x")
                    }
                    PdshIconButton(
                        onClick = { disabledClicks++ },
                        size = 36.dp,
                        enabled = false,
                        contentDescription = "禁用",
                        modifier = Modifier.testTag("icon.disabled"),
                    ) {
                        Text("-")
                    }
                }
            }
        }

        compose.onNodeWithTag("floating.btn").performClick()
        compose.onNodeWithTag("icon.btn").performClick()
        compose.onNodeWithTag("icon.disabled").performClick()
        compose.waitForIdle()

        assertEquals(1, floatingClicks)
        assertEquals(1, iconClicks)
        assertEquals(0, disabledClicks)
    }

    @Test
    fun `PdshHeaderActionPill keeps uniform 44dp halves and triggers device and menu clicks`() {
        var deviceClicks = 0
        var menuClicks = 0
        compose.setContent {
            PdshTheme(darkTheme = true) {
                PdshHeaderActionPill(
                    hasOnlineDevices = true,
                    onDeviceClick = { deviceClicks++ },
                    onMenuClick = { menuClicks++ },
                    deviceTestTag = "pill.device",
                    menuTestTag = "pill.menu",
                )
            }
        }
        compose.waitForIdle()

        val deviceBounds = compose.onNodeWithTag("pill.device").getBoundsInRoot()
        val menuBounds = compose.onNodeWithTag("pill.menu").getBoundsInRoot()
        assertEquals(
            "device half height must match HomeMetrics.navButton (44dp), not 50dp",
            HomeMetrics.NAV_BUTTON_PT,
            (deviceBounds.bottom - deviceBounds.top).value,
            0.5f,
        )
        assertEquals(
            "menu half height must match HomeMetrics.navButton (44dp)",
            HomeMetrics.NAV_BUTTON_PT,
            (menuBounds.bottom - menuBounds.top).value,
            0.5f,
        )

        compose.onNodeWithContentDescription("连接设备，有在线设备").performClick()
        compose.onNodeWithContentDescription("更多").performClick()
        compose.waitForIdle()

        assertEquals(1, deviceClicks)
        assertEquals(1, menuClicks)
    }

    @Test
    fun `GlassPill keeps 44dp hit target while routing press feedback into its clipped capsule`() {
        var clicks = 0
        compose.setContent {
            PdshTheme(darkTheme = false) {
                GlassPill(
                    label = "刷新",
                    onClick = { clicks++ },
                    tag = "glass.refresh",
                )
            }
        }
        compose.waitForIdle()

        val bounds = compose.onNodeWithTag("glass.refresh").getBoundsInRoot()
        assertTrue(
            "GlassPill must preserve >= 44dp touch target height",
            (bounds.bottom - bounds.top).value >= 44f - 0.5f,
        )
        compose.onNodeWithTag("glass.refresh").performClick()
        compose.waitForIdle()
        assertEquals(1, clicks)
    }

    @Test
    fun `source guard enforces clipped rounded clickables and root PdshPressIndication`() {
        val uiRoot = SpecFixtures.repoRoot.resolve("android/lib/src/main/kotlin/com/phonedsh/ui")
        val themeSource = String(Files.readAllBytes(uiRoot.resolve("theme/UiTheme.kt")), Charsets.UTF_8)
        assertTrue(
            "PdshTheme must provide LocalIndication provides PdshPressIndication",
            themeSource.contains("LocalIndication provides PdshPressIndication"),
        )

        val auditedFiles = listOf(
            "bot/page/info/BotInfoPage.kt",
            "page/ChatPage.kt",
            "page/ChatRows.kt",
            "page/WorkspaceFoldersPage.kt",
            "surface/ApprovalCard.kt",
            "nav/HomeDrawer.kt",
            "surface/GlassPill.kt",
            "surface/PdshControls.kt",
            "surface/HeaderActionPill.kt",
        )
        val unclippedRoundedClickable = Regex(
            """\.background\([^)]*(?:RoundedCornerShape|CircleShape)[^)]*\)\s*(?://[^\n]*\n\s*)*\.clickable\(""",
        )
        val violations = mutableListOf<String>()
        auditedFiles.forEach { rel ->
            val text = String(Files.readAllBytes(uiRoot.resolve(rel)), Charsets.UTF_8)
            unclippedRoundedClickable.findAll(text).forEach { match ->
                val windowStart = (match.range.first - 140).coerceAtLeast(0)
                val prefix = text.substring(windowStart, match.range.first)
                val hasClip = prefix.contains(".clip(")
                val hasNullIndication = match.value.contains("indication = null") ||
                    text.substring(match.range.first, (match.range.last + 120).coerceAtMost(text.length))
                        .contains("indication = null")
                if (!hasClip && !hasNullIndication) {
                    violations += "$rel: ${match.value.replace('\n', ' ')}"
                }
            }
        }
        assertTrue(
            "Every rounded/circular .background().clickable() must .clip(shape) first: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `floating buttons and pills use hairline borderList stroke and surface-matched dot cutout`() {
        val uiRoot = SpecFixtures.repoRoot.resolve("android/lib/src/main/kotlin/com/phonedsh/ui")
        val controls = String(Files.readAllBytes(uiRoot.resolve("surface/PdshControls.kt")), Charsets.UTF_8)
        assertTrue(
            "PdshFloatingSurfaceButton must draw a hairline borderList rim",
            controls.contains(".border(tokens.stroke.hairline, tokens.colors.borderList, shape)"),
        )
        val pill = String(Files.readAllBytes(uiRoot.resolve("surface/HeaderActionPill.kt")), Charsets.UTF_8)
        assertTrue(
            "PdshHeaderActionPill must draw a hairline borderList rim",
            pill.contains(".border(tokens.stroke.hairline, tokens.colors.borderList, capsuleShape)"),
        )
        assertTrue(
            "PdshHeaderActionPill online dot cutout must match pill surface color, not page background",
            pill.contains(".border(deviceDotBorder, tokens.colors.surface, CircleShape)"),
        )
        val chrome = String(Files.readAllBytes(uiRoot.resolve("surface/SettingsChrome.kt")), Charsets.UTF_8)
        assertTrue(
            "SettingsNavAction text buttons must use cardInset horizontal padding inside CircleShape",
            chrome.contains("if (resolvedIcon != null) 0.dp else tokens.spacing.cardInset"),
        )
        assertTrue(
            "SettingsSegmentedPicker must clip every segment before clickable",
            chrome.contains(".clip(segmentShape)"),
        )
        val bar = String(Files.readAllBytes(uiRoot.resolve("surface/PageBarControls.kt")), Charsets.UTF_8)
        assertTrue(
            "PageBarCapsule must clip and draw a hairline borderList rim",
            bar.contains(".clip(shape)") &&
                bar.contains(".border(tokens.stroke.hairline, tokens.colors.borderList, shape)"),
        )
    }
}
