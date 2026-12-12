// Unit & Compose tests for HardwareAvatar brand matching, monogram extraction, and rendering.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.icon

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.ui.bot.page.info.BotInfoPage
import com.phonedsh.ui.bot.page.info.BotInfoTags
import com.phonedsh.ui.bot.state.BotInfoModelState
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class HardwareAvatarTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `brand matching resolves official company and hardware logos accurately`() {
        assertEquals(
            HardwareAvatarBrand.XIAOZHI_LINK,
            HardwareAvatarSpec.forDevice("PhoneAgent-A1B2", "tonolink:PhoneAgent-A1B2").brand,
        )
        assertEquals(
            HardwareAvatarBrand.ANDROID_TV,
            HardwareAvatarSpec.forDevice("客厅电视", "adb:192.168.1.50").brand,
        )
        assertEquals(
            HardwareAvatarBrand.TONO,
            HardwareAvatarSpec.forDevice("TonoCard-411d").brand,
        )
        assertEquals(
            HardwareAvatarBrand.TONO,
            HardwareAvatarSpec.forDevice("TonoBand A2").brand,
        )
        assertEquals(
            HardwareAvatarBrand.ESPRESSIF,
            HardwareAvatarSpec.forDevice("Mosaico Feeder").brand,
        )
        assertEquals(
            HardwareAvatarBrand.ESPRESSIF,
            HardwareAvatarSpec.forDevice("ESP32-S3 DevKit").brand,
        )
        assertEquals(HardwareAvatarBrand.MONOGRAM, HardwareAvatarSpec.forDevice("Metalio E-Ink").brand)
        assertEquals("M", HardwareAvatarSpec.forDevice("Metalio E-Ink").monogram)
        assertEquals(
            HardwareAvatarBrand.DEFAULT_DEVICE,
            HardwareAvatarSpec.forDevice("").brand,
        )
    }

    @Test
    fun `unknown third-party hardware falls back to fixed default device mark`() {
        val keychron = HardwareAvatarSpec.forDevice("Keychron K2")
        assertEquals(HardwareAvatarBrand.DEFAULT_DEVICE, keychron.brand)

        val lamp = HardwareAvatarSpec.forDevice("SmartLamp")
        assertEquals(HardwareAvatarBrand.DEFAULT_DEVICE, lamp.brand)

        val sensor = HardwareAvatarSpec.forDevice("客厅温湿度计")
        assertEquals(HardwareAvatarBrand.DEFAULT_DEVICE, sensor.brand)
    }

    @Test
    fun `forBot returns null for non-hardware bots and resolves hardware bots cleanly`() {
        assertNull(HardwareAvatarSpec.forBot("DSH Bot", deviceKey = null))
        assertNull(HardwareAvatarSpec.forBot("DSH Bot", deviceKey = "   "))

        val xiaozhi = HardwareAvatarSpec.forBot("小智Link", deviceKey = "tonolink:PhoneAgent-A1B2")
        assertNotNull(xiaozhi)
        assertEquals(HardwareAvatarBrand.XIAOZHI_LINK, xiaozhi?.brand)
    }

    @Test
    fun `all hardware brand variants render without error`() {
        val specs = listOf(
            HardwareAvatarSpec.forDevice("PhoneAgent-A1B2", "tonolink:PhoneAgent-A1B2"),
            HardwareAvatarSpec.forDevice("客厅电视", "adb:192.168.1.50"),
            HardwareAvatarSpec(HardwareAvatarBrand.BLUETOOTH, "Bluetooth", "BT", "discover:bluetooth"),
            HardwareAvatarSpec(HardwareAvatarBrand.COMPUTER, "Computer", "PC", "discover:computer"),
            HardwareAvatarSpec(HardwareAvatarBrand.SSH_HOST, "SSH", ">_", "discover:ssh"),
            HardwareAvatarSpec.forDevice("TonoCard-411d"),
            HardwareAvatarSpec.forDevice("Mosaico Feeder"),
            HardwareAvatarSpec.forDevice("Keychron K2"),
        )
        compose.setContent {
            PdshTheme {
                Row {
                    specs.forEach { spec ->
                        HardwareAvatar(spec = spec, size = 36.dp, circular = false)
                    }
                }
            }
        }
        compose.onNodeWithTag("pdsh.hardware.avatar.xiaozhi_link").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.android_tv").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.bluetooth").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.computer").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.ssh_host").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.tono").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.espressif").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.hardware.avatar.default_device").assertIsDisplayed()
    }

    @Test
    fun `BotInfoPage hides fish appearance picker for hardware bots`() {
        compose.setContent {
            CompositionLocalProvider(
                LocalBotHardwareAvatarResolver provides { id, name ->
                    if (id == "bot-xiaozhi") HardwareAvatarSpec.forBot(name, "tonolink:PhoneAgent-A1B2") else null
                },
            ) {
                PdshTheme {
                    BotInfoPage(
                        state = BotInfoModelState(),
                        appearance = BotFishAppearance(
                            color = BotFishColor.entries.first(),
                            hairstyle = BotFishHairstyle.entries.first(),
                        ),
                        isMainBot = false,
                        onIntent = {},
                        fish = { _, _, _, _, _, _ -> },
                        profileName = "小智Link",
                        botId = "bot-xiaozhi",
                    )
                }
            }
        }
        compose.onNodeWithTag(BotInfoTags.HEADER_FISH).assertIsDisplayed()
        compose.onNodeWithTag(BotInfoTags.APPEARANCE).assertDoesNotExist()
    }
}
