// Full-height chat scaffold, 5-stop edge fades & IME/navBar union contract (BUG-AND-704).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.surface

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshDropdownMenu
import com.phonedsh.ui.theme.PdshTheme
import com.phonedsh.ui.theme.UiTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class ChatScaffoldTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `edge fade stops match iOS HomeChromeEdgeFade 5-stop curve in light and dark modes`() {
        listOf(false, true).forEach { dark ->
            val page = UiTokens.resolve(dark, 411.dp).colors.page
            val top = pdshChromeEdgeFadeStops(page, PdshChromeFadeEdge.TOP)
            val bottom = pdshChromeEdgeFadeStops(page, PdshChromeFadeEdge.BOTTOM)

            assertEquals(5, top.size)
            assertEquals(5, bottom.size)

            assertEquals(listOf(0.00f, 0.62f, 0.78f, 0.90f, 1.00f), top.map { it.first })
            val expectedTopAlphas = listOf(1.00f, 0.98f, 0.86f, 0.42f, 0.00f)
            expectedTopAlphas.zip(top.map { it.second.alpha }).forEach { (expected, actual) ->
                assertEquals(expected, actual, 0.01f)
            }
            assertTrue("status bar & header backing must prevent text bleed", top[0].second.alpha >= 0.99f && top[1].second.alpha >= 0.95f)

            assertEquals(listOf(0.00f, 0.14f, 0.30f, 0.50f, 1.00f), bottom.map { it.first })
            val expectedBottomAlphas = listOf(0.00f, 0.38f, 0.84f, 0.98f, 1.00f)
            expectedBottomAlphas.zip(bottom.map { it.second.alpha }).forEach { (expected, actual) ->
                assertEquals(expected, actual, 0.01f)
            }
            assertTrue("bottom composer/tab seam must be fully opaque", bottom[3].second.alpha >= 0.95f && bottom[4].second.alpha >= 0.99f)

            top.forEach { (_, color) ->
                assertEquals(page.red, color.red, 0.001f)
                assertEquals(page.green, color.green, 0.001f)
                assertEquals(page.blue, color.blue, 0.001f)
            }
            bottom.forEach { (_, color) ->
                assertEquals(page.red, color.red, 0.001f)
                assertEquals(page.green, color.green, 0.001f)
                assertEquals(page.blue, color.blue, 0.001f)
            }
        }
    }

    @Test
    fun `PdshChatScaffold renders full-height content, measures chromePadding and keeps fades non-blocking`() {
        var measuredPadding: PaddingValues? = null
        var contentClicks = 0

        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshChatScaffold(
                    topChrome = {
                        Box(Modifier.fillMaxWidth().height(56.dp)) { Text("Header") }
                    },
                    bottomChrome = {
                        Box(Modifier.fillMaxWidth().height(72.dp)) { Text("Composer") }
                    },
                ) { padding ->
                    measuredPadding = padding
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("scaffold.content")
                            .clickable { contentClicks++ },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Transcript")
                    }
                }
            }
        }
        compose.waitForIdle()

        val padding = requireNotNull(measuredPadding)
        assertEquals(56f, padding.calculateTopPadding().value, 0.5f)
        assertEquals(72f, padding.calculateBottomPadding().value, 0.5f)

        val contentBounds = compose.onNodeWithTag("scaffold.content").getBoundsInRoot()
        val topFadeBounds = compose.onNodeWithTag(PdshChatScaffoldTags.TOP_FADE).getBoundsInRoot()
        val bottomFadeBounds = compose.onNodeWithTag(PdshChatScaffoldTags.BOTTOM_FADE).getBoundsInRoot()

        assertEquals("transcript must start at top of root (full height)", 0f, contentBounds.top.value, 0.5f)
        assertTrue(
            "top fade extends beyond top chrome by TOP_FADE_EXTENSION",
            (topFadeBounds.bottom - topFadeBounds.top).value >= 56f + PdshChatScaffoldMetrics.TOP_FADE_EXTENSION.value - 0.5f,
        )
        assertTrue(
            "bottom fade extends above bottom chrome by BOTTOM_FADE_EXTENSION",
            (bottomFadeBounds.bottom - bottomFadeBounds.top).value >= 72f + PdshChatScaffoldMetrics.BOTTOM_FADE_EXTENSION.value - 0.5f,
        )
        compose.onNodeWithTag(PdshChatScaffoldTags.TOP_FADE).assertIsDisplayed()
        compose.onNodeWithTag(PdshChatScaffoldTags.BOTTOM_FADE).assertIsDisplayed()

        compose.onNodeWithTag("scaffold.content").performClick()
        compose.waitForIdle()
        assertEquals("fades must not intercept touches destined for content", 1, contentClicks)
    }

    @Test
    fun `PdshChatScaffold keeps topChrome PdshHeaderActionPill clickable over full-height pointerInput content`() {
        var deviceClicks = 0
        var backgroundTaps = 0

        compose.setContent {
            PdshTheme(darkTheme = false) {
                var menuOpen by remember { mutableStateOf(false) }
                PdshChatScaffold(
                    topChrome = {
                        Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.weight(1f))
                            PdshHeaderActionPill(
                                hasOnlineDevices = true,
                                onDeviceClick = { deviceClicks++ },
                                onMenuClick = { menuOpen = true },
                                deviceTestTag = "scaffold.pill.device",
                                menuTestTag = "scaffold.pill.menu",
                                menuContent = {
                                    PdshDropdownMenu(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("顶栏菜单项") },
                                            onClick = { menuOpen = false },
                                        )
                                    }
                                },
                            )
                        }
                    },
                    bottomChrome = {
                        Box(Modifier.fillMaxWidth().height(64.dp))
                    },
                ) { _ ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures(onTap = { backgroundTaps++ })
                            },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("scaffold.pill.device").performClick()
        compose.waitForIdle()
        assertEquals("device half click must not be stolen by full-height transcript pointerInput", 1, deviceClicks)
        assertEquals(0, backgroundTaps)

        compose.onNodeWithTag("scaffold.pill.menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("顶栏菜单项").assertIsDisplayed()
        assertEquals(0, backgroundTaps)
    }

    @Test
    fun `PdshChatScaffold delivers exact chromePadding synchronously on first composition without 1-frame lag`() {
        val observedBottomPaddings = mutableListOf<Float>()
        var bottomHeight by mutableStateOf(72.dp)

        compose.setContent {
            PdshTheme(darkTheme = false) {
                PdshChatScaffold(
                    topChrome = { Box(Modifier.fillMaxWidth().height(52.dp)) },
                    bottomChrome = { Box(Modifier.fillMaxWidth().height(bottomHeight)) },
                ) { padding ->
                    observedBottomPaddings += padding.calculateBottomPadding().value
                    Box(Modifier.fillMaxSize())
                }
            }
        }
        compose.waitForIdle()

        assertTrue("first observed chromePadding must already match 72dp (not 0dp)", observedBottomPaddings.isNotEmpty())
        assertEquals(72f, observedBottomPaddings.first(), 0.5f)

        bottomHeight = 148.dp
        compose.waitForIdle()
        assertEquals(148f, observedBottomPaddings.last(), 0.5f)
        val bottomFadeBounds = compose.onNodeWithTag(PdshChatScaffoldTags.BOTTOM_FADE).getBoundsInRoot()
        assertEquals(
            148f + PdshChatScaffoldMetrics.BOTTOM_FADE_EXTENSION.value,
            (bottomFadeBounds.bottom - bottomFadeBounds.top).value,
            0.5f,
        )
    }
}
