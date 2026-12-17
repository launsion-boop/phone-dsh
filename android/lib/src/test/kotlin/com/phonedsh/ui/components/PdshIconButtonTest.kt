// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.icon.PdshIcon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshIconButtonTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `all variants render with their description and are clickable`() {
        var clicks = 0
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                for (v in PdshIconButtonVariant.entries) {
                    PdshIconButton(PdshIcon.PLUS, "add-${v.name}", { clicks++ }, variant = v)
                }
            }
        }
        for (v in PdshIconButtonVariant.entries) {
            compose.onNodeWithContentDescription("add-${v.name}").assertHasClickAction().performClick()
        }
        compose.runOnIdle { assertEquals(PdshIconButtonVariant.entries.size, clicks) }
    }

    @Test
    fun `small is a 36 visual and large a 44 visual, both inside a 48 touch box`() {
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshIconButton(PdshIcon.PLUS, "s", {}, size = PdshIconButtonSize.Small, modifier = Modifier.testTag("s"))
                PdshIconButton(PdshIcon.PLUS, "l", {}, size = PdshIconButtonSize.Large, modifier = Modifier.testTag("l"))
            }
        }
        compose.onNodeWithTag("s").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("l").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        assertEquals(36.dp, PdshIconButtonSize.Small.diameter)
        assertEquals(44.dp, PdshIconButtonSize.Large.diameter)
    }

    @Test
    fun `disabled and loading do not click`() {
        compose.mainClock.autoAdvance = false
        var clicks = 0
        compose.setThemed {
            androidx.compose.foundation.layout.Column {
                PdshIconButton(PdshIcon.PLUS, "off", { clicks++ }, isEnabled = false)
                PdshIconButton(PdshIcon.PLUS, "busy", { clicks++ }, isLoading = true)
            }
        }
        compose.onNodeWithContentDescription("off").assertIsNotEnabled().performClick()
        compose.onNodeWithContentDescription("busy").assertIsNotEnabled().performClick()
        compose.onNodeWithTag(PdshDsTags.ICON_BUTTON_SPINNER, useUnmergedTree = true).assertExists()
        compose.runOnIdle { assertEquals(0, clicks) }
    }

    @Test
    fun `slot overload keeps the required description`() {
        compose.setThemed {
            PdshIconButton(contentDescription = "custom", onClick = {}) {}
        }
        compose.onNodeWithContentDescription("custom").assertContentDescriptionEquals("custom")
    }

    @Test
    fun `legacy surface icon button is the shared frame`() {
        var clicks = 0
        compose.setThemed {
            com.phonedsh.ui.surface.PdshIconButton(onClick = { clicks++ }, contentDescription = "legacy") {}
        }
        compose.onNodeWithContentDescription("legacy").assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }
}
