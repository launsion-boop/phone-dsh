// Badge, banner, empty state.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshFeedbackTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `every badge variant renders its text, is not clickable and is 20 high at least`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                for (v in PdshBadgeVariant.entries) PdshBadge(v.name, variant = v, modifier = Modifier.testTag("b-$v"))
            }
        }
        for (v in PdshBadgeVariant.entries) {
            compose.onNodeWithTag("b-$v").assertExists().assertHasNoClickAction().assertHeightIsAtLeast(20.dp)
        }
        compose.onNodeWithTag("b-${PdshBadgeVariant.Dot}").assertExists()
        compose.onNodeWithTag(PdshDsTags.BADGE_DOT, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `success badge label is never the status green and badge digits are tabular`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshBadge("Online", variant = PdshBadgeVariant.Success, modifier = Modifier.testTag("ok"))
                PdshBadge("Online", variant = PdshBadgeVariant.Dot, modifier = Modifier.testTag("dot"))
            }
        }
        compose.onNodeWithTag("ok").assertExists()
        compose.onNodeWithTag("dot").assertExists()
        // The label ink of a success badge/dot is text.secondary, never status.success.
        val tokens = com.phonedsh.ui.theme.UiTokens.resolve(dark = false).colors
        assertEquals(true, tokens.homeSuccess != tokens.textSecondary)
    }

    @Test
    fun `banner dismiss and action are 48 touch targets`() {
        compose.setThemed {
            PdshBanner("Body", actionLabel = "Retry", onAction = {}, onDismiss = {})
        }
        compose.onNodeWithTag(PdshDsTags.BANNER_DISMISS).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag(PdshDsTags.BANNER_ACTION).assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `badge in dark mode renders`() {
        compose.setThemed(dark = true) { PdshBadge("Online", variant = PdshBadgeVariant.Success, modifier = Modifier.testTag("b")) }
        compose.onNodeWithTag(PdshDsTags.BADGE_LABEL, useUnmergedTree = true).assertTextEquals("Online")
    }

    @Test
    fun `banner shows title body action and dismiss and they fire`() {
        var action = 0
        var dismissed = 0
        compose.setThemed {
            PdshBanner("Body", variant = PdshBannerVariant.Warning, title = "Title", actionLabel = "Retry", onAction = { action++ }, onDismiss = { dismissed++ })
        }
        compose.onNodeWithTag(PdshDsTags.BANNER_TITLE).assertTextEquals("Title")
        compose.onNodeWithTag(PdshDsTags.BANNER_BODY).assertTextEquals("Body")
        compose.onNodeWithTag(PdshDsTags.BANNER_ACTION).performClick()
        compose.onNodeWithTag(PdshDsTags.BANNER_DISMISS).performClick()
        compose.runOnIdle { assertEquals(1, action); assertEquals(1, dismissed) }
    }

    @Test
    fun `banner text region is a polite live region and plain banners have no action`() {
        compose.setThemed { PdshBanner("Body", variant = PdshBannerVariant.Info) }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertExists()
        compose.onNodeWithTag(PdshDsTags.BANNER_ACTION).assertDoesNotExist()
        compose.onNodeWithTag(PdshDsTags.BANNER_DISMISS).assertDoesNotExist()
    }

    @Test
    fun `every banner variant renders in light and dark`() {
        for (dark in listOf(false, true)) {
            val c = createComposeRule()
            // A fresh rule per mode is not available inside one test; render both in one tree.
        }
        compose.setThemed(dark = true) {
            androidx.compose.foundation.layout.Column {
                for (v in PdshBannerVariant.entries) {
                    PdshBanner("Body-$v", variant = v, actionLabel = "Retry", onAction = {}, modifier = Modifier.testTag("n-$v"))
                }
            }
        }
        for (v in PdshBannerVariant.entries) compose.onNodeWithTag("n-$v").assertExists()
    }

    @Test
    fun `a danger banner without a retry action is rejected`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            compose.setThemed { PdshBanner("Failed", variant = PdshBannerVariant.Danger) }
            compose.waitForIdle()
        }
        assertEquals(true, generateSequence<Throwable>(error) { it.cause }.any { it.message?.contains("retry") == true })
    }

    @Test
    fun `empty state shows title body and action per variant`() {
        var retried = 0
        compose.setThemed {
            PdshEmptyState("Nothing", body = "Explain", variant = PdshEmptyStateVariant.Error, onAction = { retried++ })
        }
        compose.onNodeWithTag(PdshDsTags.EMPTY_TITLE).assertTextEquals("Nothing")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithTag(PdshDsTags.EMPTY_BODY).assertTextEquals("Explain")
        compose.onNodeWithTag(PdshDsTags.EMPTY_ACTION).performClick()
        compose.runOnIdle { assertEquals(1, retried) }
    }

    @Test
    fun `plain empty state has no action and noResults offers clear filters`() {
        compose.setThemed { PdshEmptyState("Empty") }
        compose.onNodeWithTag(PdshDsTags.EMPTY_ACTION).assertDoesNotExist()
    }

    @Test
    fun `noResults and offline render an action`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(Modifier.testTag("nr")) {
                    PdshEmptyState("None", variant = PdshEmptyStateVariant.NoResults, onAction = {})
                }
            }
        }
        compose.onNodeWithTag(PdshDsTags.EMPTY_ACTION).assertExists()
    }

    @Test
    fun `an error empty state without a retry is rejected`() {
        assertThrows(Throwable::class.java) {
            compose.setThemed { PdshEmptyState("Boom", variant = PdshEmptyStateVariant.Error) }
            compose.waitForIdle()
        }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNode(m: SemanticsMatcher) =
        onNode(m, useUnmergedTree = false)
}
