// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TvMotionLocalizationTest {
    @Test
    fun englishModeResolvesKeyTvRemoteLabels() {
        val en = "en"
        assertEquals("TV Remote", TvMotionStrings.tvRemoteTitle(en))
        assertEquals("Close", TvMotionStrings.close(en))
        assertEquals("Settings", TvMotionStrings.settings(en))
        assertEquals("Done", TvMotionStrings.done(en))
        assertEquals("Power", TvMotionStrings.power(en))
        assertEquals("Remote", TvRemoteTab.REMOTE.label(en))
        assertEquals("Apps", TvRemoteTab.APPS.label(en))
        assertEquals("Motion", TvRemoteTab.MOTION.label(en))

        assertEquals("D-Pad", TvMotionStrings.dpadMode(en))
        assertEquals("Touchpad", TvMotionStrings.touchpadMode(en))
        assertEquals("Up", TvMotionStrings.dpadUp(en))
        assertEquals("Down", TvMotionStrings.dpadDown(en))
        assertEquals("Left", TvMotionStrings.dpadLeft(en))
        assertEquals("Right", TvMotionStrings.dpadRight(en))
        assertEquals("OK", TvMotionStrings.dpadOk(en))

        assertEquals("Launch", TvMotionStrings.launch(en))
        assertEquals("Delete", TvMotionStrings.delete(en))
        assertEquals("Cancel", TvMotionStrings.cancel(en))
        assertEquals("Delete Dynamic App", TvMotionStrings.deleteAppDialogTitle(en))
        assertEquals("Delete \"Chess\" from the TV?", TvMotionStrings.deleteAppDialogMessage(en, "Chess"))
        assertEquals("Loading apps…", TvMotionStrings.loadingApps(en))
        assertEquals("Search installed apps", TvMotionStrings.searchInstalledApps(en))
        assertEquals("No matching apps", TvMotionStrings.noMatchingApps(en))
        assertEquals("Tap Refresh to load TV apps", TvMotionStrings.tapRefreshToLoadApps(en))

        assertEquals("Primary", TvMotionStrings.primaryButton(en))
        assertEquals("Secondary", TvMotionStrings.secondaryButton(en))
        assertEquals("6-Axis", TvMotionStrings.sixAxisBadge(en))

        val disconnected = TvAdbRemoteUiState(connectionState = TvAdbConnectionState.DISCONNECTED)
        val connecting = TvAdbRemoteUiState(connectionState = TvAdbConnectionState.CONNECTING)
        val awaiting = TvAdbRemoteUiState(connectionState = TvAdbConnectionState.AWAITING_AUTH)
        val connected = TvAdbRemoteUiState(connectionState = TvAdbConnectionState.CONNECTED)
        assertEquals("ADB Disconnected", disconnected.stateLabel(en))
        assertEquals("Connecting…", connecting.stateLabel(en))
        assertEquals("Allow on TV", awaiting.stateLabel(en))
        assertEquals("Connected", connected.stateLabel(en))

        val cjkRegex = Regex("[\\u4E00-\\u9FFF]")
        listOf(
            TvMotionStrings.launch(en),
            TvMotionStrings.delete(en),
            TvMotionStrings.loadingApps(en),
            TvMotionStrings.disconnectedBanner(en, "", "5555"),
            TvMotionStrings.deleteAppDialogMessage(en, "Demo"),
        ).forEach { value ->
            assertFalse("Expected no CJK characters in English string: $value", cjkRegex.containsMatchIn(value))
        }
    }

    @Test
    fun chineseModeResolvesKeyTvRemoteLabels() {
        val zh = "zh"
        assertEquals("电视遥控", TvMotionStrings.tvRemoteTitle(zh))
        assertEquals("启动", TvMotionStrings.launch(zh))
        assertEquals("删除", TvMotionStrings.delete(zh))
        assertEquals("读取应用中…", TvMotionStrings.loadingApps(zh))
        assertEquals("向上", TvMotionStrings.dpadUp(zh))
        assertEquals("确认", TvMotionStrings.dpadOk(zh))
        assertEquals("删除动态应用", TvMotionStrings.deleteAppDialogTitle(zh))
    }
}
