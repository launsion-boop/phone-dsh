// SPDX-License-Identifier: MIT
// Robolectric Compose tests for MetalioConnectPage (PR #253 §3.3, §3.5, §3.6).
package com.phonedsh.ui.page

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class MetalioConnectPageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun render(
        facts: MetalioConnectFacts,
        languageId: String? = "zh",
        onRescan: () -> Unit = {},
        onOpenChat: (MetalioBoundDeviceItem) -> Unit = {},
        onStartPairing: (String, String, Int) -> Unit = { _, _, _ -> },
        validateManualAddress: (String) -> Pair<String, Int>? = { raw ->
            if (raw.trim().endsWith(".local")) raw.trim().lowercase() to 443 else null
        },
    ) {
        compose.setContent {
            PdshTheme {
                MetalioConnectPage(
                    facts = facts,
                    languageId = languageId,
                    onBack = {},
                    onRescan = onRescan,
                    onOpenChat = onOpenChat,
                    onConnectBound = {},
                    onDisconnect = {},
                    onForgetDevice = {},
                    onStartPairing = onStartPairing,
                    onCancelPairing = {},
                    onDismissPairing = {},
                    validateManualAddress = validateManualAddress,
                )
            }
        }
    }

    @Test
    fun `renders bound and nearby devices with accessible controls and rescan action`() {
        var rescanCount = 0
        val opened = mutableListOf<String>()
        val paired = mutableListOf<Triple<String, String, Int>>()
        val bound = MetalioBoundDeviceItem(
            url = "https://metalio-000001.local:8443/mcp",
            host = "metalio-000001.local",
            port = 8443,
            name = "Desk Metalio",
            isOnline = true,
            isStock = false,
        )
        val nearby = MetalioNearbyDeviceItem(
            name = "Studio Metalio",
            host = "metalio-a1b2c3.local",
            port = 8443,
        )
        render(
            facts = MetalioConnectFacts(
                boundDevices = listOf(bound),
                nearbyDevices = listOf(nearby),
                discovering = false,
            ),
            languageId = "zh",
            onRescan = { rescanCount += 1 },
            onOpenChat = { opened += it.host },
            onStartPairing = { n, h, p -> paired += Triple(n, h, p) },
        )

        compose.onNodeWithText("Metalio 墨水屏").assertIsDisplayed()
        compose.onNodeWithText("我的墨水屏").assertIsDisplayed()
        compose.onNodeWithText("附近的设备").assertIsDisplayed()
        compose.onNodeWithTag("metalio-connect-more").assertContentDescriptionEquals("更多")
        compose.onNodeWithTag("metalio-connect-rescan")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertEquals(1, rescanCount)

        compose.onNodeWithTag("metalio-bound-primary-metalio-000001.local").performClick()
        assertEquals(listOf("metalio-000001.local"), opened)

        compose.onNodeWithTag("metalio-nearby-pair-metalio-a1b2c3.local").performClick()
        assertEquals(listOf(Triple("Studio Metalio", "metalio-a1b2c3.local", 8443)), paired)
    }

    @Test
    fun `shows the on-device approval sheet and surfaces pageError when open chat fails`() {
        render(
            facts = MetalioConnectFacts(
                pairingTarget = MetalioPairingTarget("Desk Metalio", "metalio-000001.local", 8443),
                pairingPhase = MetalioPairingPhase.Waiting,
                pageError = "Couldn't open the device chat. Please try again.",
            ),
            languageId = "en",
        )

        compose.onNodeWithTag("metalio-pairing-waiting").assertExists()
        compose.onNodeWithText("Metalio shows this phone's name and source IP").assertExists()
        compose.onNodeWithTag("metalio-connect-error").assertExists()
        compose.onNodeWithTag("metalio-connect-more").assertContentDescriptionEquals("More")
    }

    @Test
    fun `manual address sheet rejects invalid hostnames with synthetic placeholder example`() {
        var started = false
        render(
            facts = MetalioConnectFacts(lastHost = ""),
            languageId = "en",
            onStartPairing = { _, _, _ -> started = true },
        )

        compose.onNodeWithTag("metalio-connect-more").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Enter LAN address").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("metalio-manual-address-input").performTextInput("192.168.1.50")
        compose.onNodeWithTag("metalio-manual-submit").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()

        compose.onNodeWithTag("metalio-manual-address-error").assertExists()
        compose.onNodeWithText("Enter a valid LAN hostname (e.g. metalio-000001.local)").assertExists()
        assertTrue(!started)
    }
}
