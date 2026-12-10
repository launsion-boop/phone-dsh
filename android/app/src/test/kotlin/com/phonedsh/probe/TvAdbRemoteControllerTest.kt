// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.bot.devicebot.AndroidTvGuide
import com.phonedsh.bot.mcp.BotMCPPrincipalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvAdbRemoteControllerTest {

    @Test
    fun keyEventAcceptsAllowedCodesAndRejectsUnknown() {
        assertEquals("input keyevent 19", TvAdbRemoteCommands.keyEventCommand(19))
        assertEquals("input keyevent 23", TvAdbRemoteCommands.keyEventCommand(23))
        assertEquals("input keyevent 26", TvAdbRemoteCommands.keyEventCommand(26))
        assertEquals("input keyevent 164", TvAdbRemoteCommands.keyEventCommand(164))
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.keyEventCommand(999)
        }
    }

    @Test
    fun tapAndSwipeClampCoordinatesAndDuration() {
        assertEquals("input tap 960 540", TvAdbRemoteCommands.tapCommand(0.5, 0.5, 1920, 1080))
        assertEquals("input tap 0 1079", TvAdbRemoteCommands.tapCommand(-0.2, 1.5, 1920, 1080))
        assertEquals(
            "input swipe 192 540 1536 540 320",
            TvAdbRemoteCommands.swipeCommand(0.1, 0.5, 0.8, 0.5, 320, 1920, 1080),
        )
        assertEquals(
            "input swipe 0 0 1919 1079 120",
            TvAdbRemoteCommands.swipeCommand(-1.0, 0.0, 2.0, 1.0, 10, 1920, 1080),
        )
    }

    @Test
    fun inputTextEncodesAsciiAndRejectsUnsupportedInput() {
        assertEquals(
            "input text 'hello%sworld'",
            TvAdbRemoteCommands.inputTextCommand("hello world", submit = false),
        )
        assertEquals(
            "input text 'it'\\''s%sok' && input keyevent 66",
            TvAdbRemoteCommands.inputTextCommand("it's ok", submit = true),
        )
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.inputTextCommand("   ", submit = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.inputTextCommand("你好电视", submit = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.inputTextCommand("a%sb", submit = false)
        }
    }

    @Test
    fun actionCommandsValidatePackagesAndProtectSystemCore() {
        assertEquals("am start -a android.settings.SETTINGS", TvAdbRemoteCommands.actionCommand(TvAdbAction.OPEN_SETTINGS))
        assertEquals("am start -a android.settings.WIFI_SETTINGS", TvAdbRemoteCommands.actionCommand(TvAdbAction.OPEN_WIFI))
        assertEquals("input keyevent 223", TvAdbRemoteCommands.actionCommand(TvAdbAction.SLEEP))
        assertEquals("input keyevent 224", TvAdbRemoteCommands.actionCommand(TvAdbAction.WAKEUP))
        assertEquals(
            "monkey -p com.example.tvapp -c android.intent.category.LAUNCHER 1",
            TvAdbRemoteCommands.actionCommand(TvAdbAction.LAUNCH, "com.example.tvapp"),
        )
        assertEquals(
            "am force-stop com.example.tvapp",
            TvAdbRemoteCommands.actionCommand(TvAdbAction.FORCE_STOP, "com.example.tvapp"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.actionCommand(TvAdbAction.FORCE_STOP, "com.android.systemui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.actionCommand(TvAdbAction.LAUNCH, "bad; rm -rf /")
        }
    }

    @Test
    fun parsersExtractScreenSizeForegroundAndPackages() {
        assertEquals(
            1920 to 1080,
            TvAdbRemoteCommands.parseScreenSize("Physical size: 1920x1080\n"),
        )
        assertEquals(
            1280 to 720,
            TvAdbRemoteCommands.parseScreenSize("Physical size: 1920x1080\nOverride size: 1280x720"),
        )
        assertNull(TvAdbRemoteCommands.parseScreenSize("no dimensions"))

        assertEquals(
            "com.bilibili.tv",
            TvAdbRemoteCommands.parseForegroundPackage(
                "  mCurrentFocus=Window{abc123 u0 com.bilibili.tv/com.bilibili.tv.ui.main.MainActivity}",
            ),
        )

        val apps = TvAdbRemoteCommands.parsePackageList(
            """
            package:com.xiaomi.mitv.tvplayer
            package:com.bilibili.tv
            package:com.bilibili.tv
            not-a-package
            """.trimIndent(),
        )
        assertEquals(2, apps.size)
        assertEquals("com.bilibili.tv", apps[0].packageName)
        assertEquals("Bilibili", apps[0].label)
        assertEquals("com.xiaomi.mitv.tvplayer", apps[1].packageName)
        assertEquals("Tvplayer", apps[1].label)
    }

    @Test
    fun playOnTvCommandsValidateAndEncodeSafely() {
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'playontv://home'",
            TvAdbRemoteCommands.playOnTvHomeCommand(),
        )
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'playontv://open/neon-swing'",
            TvAdbRemoteCommands.playOnTvOpenAppCommand("neon-swing"),
        )
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'playontv://url?src=https%3A%2F%2Fapp.example.com%2Fgame%3Fa%3D1'",
            TvAdbRemoteCommands.playOnTvOpenUrlCommand("https://app.example.com/game?a=1"),
        )
        assertEquals(
            "rm -rf -- '/sdcard/Android/data/com.voicestick.tv/files/apps/neon-swing' && am start -a android.intent.action.VIEW -d 'playontv://home'",
            TvAdbRemoteCommands.playOnTvDeleteAppCommand("neon-swing"),
        )
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'playontv://dsu?host=192.0.2.88&port=26760'",
            TvAdbRemoteCommands.playOnTvDsuSubscribeCommand("192.0.2.88", 26760),
        )
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.playOnTvDsuSubscribeCommand("192.0.2.88; rm -rf /")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.playOnTvOpenAppCommand("../etc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.playOnTvDeleteAppCommand("bad; rm -rf /")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvAdbRemoteCommands.playOnTvOpenUrlCommand("javascript:alert(1)")
        }
    }

    @Test
    fun parsePlayOnTvAppsHandlesManifestAndBareFolders() {
        val raw = """
            __PDSH_APP__:neon-swing
            {"id":"neon-swing","name":"霓虹挥拍打靶","entry":"index.html","type":"game"}
            __PDSH_APP_END__
            __PDSH_APP__:clock-board
            {"type":"app"}
            __PDSH_APP_END__
            __PDSH_APP__:legacy-manifest
            {}
            __PDSH_APP_END__
            __PDSH_APP__:../evil
            {"name":"bad"}
            __PDSH_APP_END__
        """.trimIndent()
        val parsed = TvAdbRemoteCommands.parsePlayOnTvApps(raw)
        assertEquals(3, parsed.size)
        assertEquals(TvPlayOnTvApp("neon-swing", "霓虹挥拍打靶", "game"), parsed[0])
        assertEquals(TvPlayOnTvApp("clock-board", "clock-board", "app"), parsed[1])
        assertEquals(TvPlayOnTvApp("legacy-manifest", "legacy-manifest", "game"), parsed[2])
        assertTrue(TvAdbRemoteCommands.playOnTvListAppsCommand().contains("{\"type\":\"app\"}"))
    }

    @Test
    fun androidTvGuideIncludesPlayOnTvContractAndFitsBudget() {
        val guide = AndroidTvGuide.text("192.0.2.25:5555")
        val scalars = guide.codePointCount(0, guide.length)
        assertTrue("guide scalars ($scalars) <= ${AndroidTvGuide.MAX_SCALARS}", scalars <= AndroidTvGuide.MAX_SCALARS)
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

        val decorated = AndroidTvGuide.decorate(
            persona = { _, _, _ -> "base" },
            isAndroidTvBot = { it == "tv" },
            endpoint = { "192.0.2.25:5555" },
        )
        assertEquals("base", decorated("other", "s1", BotMCPPrincipalKind.CHAT))
        assertTrue(decorated("tv", "s1", BotMCPPrincipalKind.CHAT).contains("playontv://open/<app-id>"))
    }
}
