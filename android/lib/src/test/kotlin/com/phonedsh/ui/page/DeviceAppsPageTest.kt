// DeviceAppsPage tests: disconnected zero-send, connected read-only refresh, and delete confirmation.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.bot.deviceapp.DeviceAppsPageModel
import com.phonedsh.bot.deviceapp.DeviceAppsRow
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class DeviceAppsPageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `disconnected sends nothing and connected delete requires confirmation`() {
        var refreshCalls = 0
        val opened = ArrayList<String>()
        val stopped = ArrayList<String>()
        val deleteRequested = ArrayList<String>()
        var confirmCalls = 0
        var cancelCalls = 0

        val runningApp = DeviceAppsRow(id = "clock", title = "时钟", running = true)
        val idleApp = DeviceAppsRow(id = "dice", title = "骰子", running = false)

        val state = mutableStateOf(
            DeviceAppsPageFacts(
                deviceName = "AI Passport",
                connected = false,
                phase = DeviceAppsPageModel.Phase.NotConnected,
            ),
        )

        compose.setContent {
            PdshTheme(languageId = "zh") {
                DeviceAppsPage(
                    facts = state.value,
                    onBack = {},
                    onRefresh = { refreshCalls++ },
                    onOpen = { opened.add(it.id) },
                    onStop = { stopped.add(it.id) },
                    onRequestDelete = {
                        deleteRequested.add(it.id)
                        state.value = state.value.copy(pendingDelete = it)
                    },
                    onCancelDelete = {
                        cancelCalls++
                        state.value = state.value.copy(pendingDelete = null)
                    },
                    onConfirmDelete = {
                        confirmCalls++
                        state.value = state.value.copy(pendingDelete = null)
                    },
                )
            }
        }
        compose.waitForIdle()
        assertEquals("disconnected page must not call app.info", 0, refreshCalls)
        compose.onNodeWithTag(DeviceAppsPageTags.NOT_CONNECTED).assertIsDisplayed()
        compose.onNodeWithTag(DeviceAppsPageTags.REFRESH).assertIsNotEnabled()

        // Connected + Loading triggers read-only refresh once.
        state.value = state.value.copy(connected = true, phase = DeviceAppsPageModel.Phase.Loading)
        compose.waitForIdle()
        assertEquals(1, refreshCalls)

        // Ready with one running app + one idle app.
        state.value = state.value.copy(
            phase = DeviceAppsPageModel.Phase.Ready,
            rows = listOf(runningApp, idleApp),
            freeSpace = "设备剩余空间约 4.5 MB",
        )
        compose.waitForIdle()
        compose.onNodeWithTag(DeviceAppsPageTags.RUNNING_CARD).assertIsDisplayed()
        compose.onNodeWithTag(DeviceAppsPageTags.FREE_SPACE).assertIsDisplayed()

        compose.onNodeWithTag(DeviceAppsPageTags.stopButton("clock")).performClick()
        compose.onNodeWithTag(DeviceAppsPageTags.openButton("dice")).performClick()
        assertEquals(listOf("clock"), stopped)
        assertEquals(listOf("dice"), opened)

        // Delete opens confirmation card first; confirmCalls stays 0 until user taps confirm.
        compose.onNodeWithTag(DeviceAppsPageTags.deleteButton("dice")).performClick()
        compose.waitForIdle()
        assertEquals(listOf("dice"), deleteRequested)
        assertEquals(0, confirmCalls)
        compose.onNodeWithTag(DeviceAppsPageTags.DELETE_CONFIRM_CARD).assertIsDisplayed()

        compose.onNodeWithTag(DeviceAppsPageTags.DELETE_CONFIRM_CANCEL).performClick()
        compose.waitForIdle()
        assertEquals(1, cancelCalls)
        assertEquals(0, confirmCalls)

        compose.onNodeWithTag(DeviceAppsPageTags.deleteButton("dice")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(DeviceAppsPageTags.DELETE_CONFIRM_OK).performClick()
        compose.waitForIdle()
        assertEquals(1, confirmCalls)
    }
}
