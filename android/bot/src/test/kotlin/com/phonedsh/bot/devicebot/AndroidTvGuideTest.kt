// SPDX-License-Identifier: MIT
package com.phonedsh.bot.devicebot

import com.phonedsh.bot.mcp.BotMCPPrincipalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidTvGuideTest {

    @Test
    fun guideFitsBudgetAndIncludesPlayOnTvContract() {
        assertEquals(4, AndroidTvGuide.VERSION)
        val guide = AndroidTvGuide.text("192.0.2.25:5555")
        val scalars = guide.codePointCount(0, guide.length)
        assertTrue("guide scalars ($scalars) must fit MAX_SCALARS (${AndroidTvGuide.MAX_SCALARS})", scalars <= AndroidTvGuide.MAX_SCALARS)
        assertTrue(guide.contains("192.0.2.25:5555"))
        assertTrue(guide.contains("com.voicestick.tv"))
        assertTrue(guide.contains("com.tonoteam.playontv"))
        assertTrue(guide.contains("/sdcard/Android/data/com.tonoteam.playontv/files/apps/<app-id>/"))
        assertTrue(guide.contains("「帮我在电视上安装 PlayOnTV」"))
        assertTrue(guide.contains("「帮我关掉电视上的广告」"))
        assertTrue(guide.contains("api.github.com/repos/TonoTeam/PlayOnTV/releases/latest"))
        assertTrue(guide.contains("pm disable-user --user 0"))
        assertTrue(guide.contains("com.mitv.tvhome"))
        assertTrue(guide.contains("0=默认启用"))
        assertTrue(guide.contains("playontv://open/<app-id>"))
        assertTrue(guide.contains("playontv://url?src="))
        assertTrue(guide.contains("playontv://home"))
        assertTrue(guide.contains("playontv://dsu?host="))
        assertTrue(guide.contains("26760"))
        assertTrue(guide.contains("/sdk/w3c-bridge.js"))
        assertTrue(guide.contains("navigator.getGamepads()"))
        assertTrue(guide.contains("deviceorientation"))
        assertTrue(guide.contains("/sdk/motion.js"))
        assertTrue(guide.contains("/tv-vendor-three.js"))
        assertTrue(guide.contains("Chromium 66"))
        assertTrue(guide.contains("电视遥控"))
    }

    @Test
    fun decorateAppliesOnlyToAndroidTvBots() {
        val decorated = AndroidTvGuide.decorate(
            persona = { _, _, _ -> "base persona" },
            isAndroidTvBot = { it == "tv-bot" },
            endpoint = { "192.0.2.25:5555" },
        )
        assertEquals("base persona", decorated("other-bot", "s1", BotMCPPrincipalKind.CHAT))
        val tvPersona = decorated("tv-bot", "s1", BotMCPPrincipalKind.CHAT)
        assertTrue(tvPersona.startsWith("base persona\n\n"))
        assertTrue(tvPersona.contains("playontv://open/<app-id>"))
    }

    @Test
    fun normalizeDeviceIdAndBotNameMatchIosRules() {
        assertEquals("192.0.2.25-5555", AndroidTvGuide.normalizeDeviceId("192.0.2.25:5555"))
        assertNull(AndroidTvGuide.normalizeDeviceId("   "))
        assertEquals("Android 电视", AndroidTvGuide.botName(null))
        assertEquals("Android 电视", AndroidTvGuide.botName("Android 电视"))
        assertEquals("Android 电视-MiTV-ASTP0", AndroidTvGuide.botName("MiTV-ASTP0"))
    }
}
