// DevicePanelPage safety & interaction tests: zero auto-invocation, draft independence, required gating.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.domain.device.panel.DevicePanelEditor
import com.phonedsh.domain.device.panel.DevicePanelJsonValue
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class DevicePanelPageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `opening recomposing and switching devices never auto invokes any tool`() {
        val calls = ArrayList<Pair<String, DevicePanelJsonValue.Obj>>()
        val state = mutableStateOf(
            DevicePanelPageFacts(
                deviceId = "dev-1",
                deviceName = "书房灯",
                connected = true,
                controls = listOf(
                    DevicePanelControlState(
                        id = "c-preset",
                        tool = "light.set",
                        label = "开灯",
                        group = "灯光",
                        preset = DevicePanelJsonValue.Obj(mapOf("on" to DevicePanelJsonValue.Bool(true))),
                    ),
                    DevicePanelControlState(
                        id = "c-form",
                        tool = "light.dim",
                        label = "调光",
                        editors = listOf(
                            DevicePanelEditor.Toggle(arg = "on", required = true),
                            DevicePanelEditor.Picker(arg = "mode", required = false, options = listOf("warm", "cool")),
                        ),
                        titles = mapOf("on" to "开关", "mode" to "色温"),
                    ),
                ),
            ),
        )

        compose.setContent {
            PdshTheme(languageId = "zh") {
                DevicePanelPage(
                    facts = state.value,
                    onBack = {},
                    onInvokeTool = { tool, args -> calls.add(tool to args) },
                )
            }
        }
        compose.waitForIdle()
        assertEquals("opening DevicePanelPage must NEVER auto-call tools", 0, calls.size)
        compose.onNodeWithTag(DevicePanelPageTags.DRAFT_DISCLAIMER).assertIsDisplayed()

        // Required editor unset -> submit button MUST stay disabled.
        compose.onNodeWithTag(DevicePanelPageTags.submitButton("c-form")).assertIsNotEnabled()

        // Selecting required toggle enables submit; unset optional picker is omitted from args.
        compose.onNodeWithTag(DevicePanelPageTags.toggleOption("c-form", "on", true)).performClick()
        compose.waitForIdle()
        assertEquals("selecting a form draft must not auto-send", 0, calls.size)
        compose.onNodeWithTag(DevicePanelPageTags.submitButton("c-form")).assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(1, calls.size)
        assertEquals("light.dim", calls[0].first)
        assertEquals(mapOf("on" to DevicePanelJsonValue.Bool(true)), calls[0].second.members)

        // Switching device resets drafts and sends zero automatic requests.
        state.value = state.value.copy(deviceId = "dev-2", deviceName = "客厅灯")
        compose.waitForIdle()
        assertEquals("switching device must not auto-call tools", 1, calls.size)
        compose.onNodeWithTag(DevicePanelPageTags.submitButton("c-form")).assertIsNotEnabled()

        // Explicit preset click invokes exact preset payload.
        compose.onNodeWithTag(DevicePanelPageTags.presetButton("c-preset")).assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(2, calls.size)
        assertEquals("light.set", calls[1].first)
        assertEquals(mapOf("on" to DevicePanelJsonValue.Bool(true)), calls[1].second.members)

        // Disconnected disables preset button.
        state.value = state.value.copy(connected = false)
        compose.waitForIdle()
        compose.onNodeWithTag(DevicePanelPageTags.presetButton("c-preset")).assertIsNotEnabled()
    }

    @Test
    fun `buildDevicePanelSubmission enforces required fields and omits unset optional fields`() {
        val editors = listOf(
            DevicePanelEditor.Toggle("on", required = true),
            DevicePanelEditor.Picker("mode", required = false, options = listOf("warm", "cool")),
        )
        assertNull(buildDevicePanelSubmission(editors, emptyMap()))
        assertNull(buildDevicePanelSubmission(editors, mapOf("mode" to DevicePanelJsonValue.Str("warm"))))
        assertEquals(
            DevicePanelJsonValue.Obj(mapOf("on" to DevicePanelJsonValue.Bool(false))),
            buildDevicePanelSubmission(editors, mapOf("on" to DevicePanelJsonValue.Bool(false))),
        )
    }
}
