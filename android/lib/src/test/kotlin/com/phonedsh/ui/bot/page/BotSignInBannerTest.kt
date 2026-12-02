// Bot sign-in banner token discipline & contract tests (:lib).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page

import com.phonedsh.ui.SpecFixtures
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BotSignInBannerTest {
    @Test
    fun `BotSignInBanner source obeys zero bare length and colour literal discipline`() {
        val path = SpecFixtures.repoRoot.resolve(
            "android/lib/src/main/kotlin/com/phonedsh/ui/bot/page/BotSignInBanner.kt",
        )
        val lines = Files.readAllLines(path)
        assertEquals("// SPDX-License-Identifier: MIT", lines[1])

        val source = String(Files.readAllBytes(path), Charsets.UTF_8)
        val lengths = LENGTH_LITERAL.findAll(source).map { it.value }.toList()
        assertTrue("BotSignInBanner.kt must not contain bare .dp/.sp literals: $lengths", lengths.isEmpty())

        val colours = COLOUR_LITERAL.findAll(source).map { it.value }.toList()
        assertTrue("BotSignInBanner.kt must not contain bare Color literals: $colours", colours.isEmpty())

        assertTrue("must not reach into generated HomeSpecData", !source.contains("HomeSpecData"))
        assertTrue("must consume LocalUiTokens", source.contains("LocalUiTokens.current"))
        assertTrue("must consume LocalUiType", source.contains("LocalUiType.current"))
    }

    @Test
    fun `banner tags and state contract match iOS accessibility identifiers`() {
        assertEquals("bot.signin.banner", BotSignInBannerTags.BANNER)
        assertEquals("bot.signin.open", BotSignInBannerTags.OPEN_BUTTON)
        val state = BotSignInBannerState(
            reason = BotSignInBannerReason.REVERIFY_REQUIRED,
            title = "需要重新验证",
            detail = "登录满 180 天需要用短信验证码再登录一次。",
        )
        assertEquals("去登录", state.actionLabel)
        assertEquals(BotSignInBannerReason.REVERIFY_REQUIRED, state.reason)
    }

    private companion object {
        val LENGTH_LITERAL: Regex = Regex("""\b\d+(?:\.\d+)?\.(?:dp|sp)\b""")
        val COLOUR_LITERAL: Regex = Regex("""\bColor\s*\(|Color\.(White|Black|Red|Gray|Blue|Green|Yellow|Cyan|Magenta|Transparent|Unspecified)\b""")
    }
}
