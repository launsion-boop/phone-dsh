// PdshText: the carrier non-Compose code uses instead of sentences (i18n v1, README section 3.2).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import android.content.Context
import android.content.res.Resources
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.lib.R
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PdshTextTest {
    @get:Rule
    val compose = createComposeRule()

    private fun resources(locale: Locale): Resources {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val config = android.content.res.Configuration(base.resources.configuration).apply { setLocale(locale) }
        return base.createConfigurationContext(config).resources
    }

    private val zh get() = resources(Locale.SIMPLIFIED_CHINESE)
    private val en get() = resources(Locale.ENGLISH)

    @Test
    fun `Res resolves per locale and with arguments`() {
        val plain = PdshText.Res(R.string.pdsh_i18n_selftest_plain)
        assertEquals("普通", plain.resolve(zh, isEnglish = false))
        assertEquals("Plain", plain.resolve(en, isEnglish = true))
        val hello = PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf("Ada"))
        assertEquals("你好，Ada", hello.resolve(zh, isEnglish = false))
        assertEquals("Hello, Ada", hello.resolve(en, isEnglish = true))
    }

    @Test
    fun `Plural picks one and other in English and other in Chinese`() {
        fun plural(n: Int) = PdshText.Plural(R.plurals.pdsh_i18n_selftest_sessions, n, listOf(n))
        assertEquals("1 session", plural(1).resolve(en, true))
        assertEquals("0 sessions", plural(0).resolve(en, true))
        assertEquals("3 sessions", plural(3).resolve(en, true))
        assertEquals("1 个会话", plural(1).resolve(zh, false))
        assertEquals("3 个会话", plural(3).resolve(zh, false))
    }

    @Test
    fun `arguments that are PdshText resolve recursively in the target locale`() {
        val nested = PdshText.Res(
            R.string.pdsh_i18n_selftest_hello,
            listOf(PdshText.Res(R.string.pdsh_i18n_selftest_plain)),
        )
        assertEquals("你好，普通", nested.resolve(zh, false))
        assertEquals("Hello, Plain", nested.resolve(en, true))
        val deeper = PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf(nested))
        assertEquals("Hello, Hello, Plain", deeper.resolve(en, true))
        val withLegacy = PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf(PdshText.Legacy(UiStrings.JUST_NOW)))
        assertEquals("Hello, Just now", withLegacy.resolve(en, true))
        val withRaw = PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf(PdshText.Raw("日常")))
        assertEquals("Hello, 日常", withRaw.resolve(en, true))
    }

    @Test
    fun `Raw is never translated even when it equals a catalog key`() {
        val raw = PdshText.Raw(UiStrings.JUST_NOW)
        assertEquals(UiStrings.JUST_NOW, raw.resolve(en, true))
        assertEquals(UiStrings.JUST_NOW, raw.resolve(zh, false))
    }

    @Test
    fun `Legacy goes through the PdshStrings table in English only`() {
        val legacy = PdshText.Legacy(UiStrings.JUST_NOW)
        assertEquals("Just now", legacy.resolve(en, true))
        assertEquals(UiStrings.JUST_NOW, legacy.resolve(zh, false))
        val unknown = PdshText.Legacy("没有这条翻译的用户文字")
        assertEquals("没有这条翻译的用户文字", unknown.resolve(en, true))
    }

    @Test
    fun `variants are data classes comparable in state tests`() {
        assertEquals(PdshText.Res(1, listOf("a")), PdshText.Res(1, listOf("a")))
        assertEquals(PdshText.Plural(2, 3, listOf(3)), PdshText.Plural(2, 3, listOf(3)))
        assertEquals(PdshText.Raw("x"), PdshText.Raw("x"))
        assertEquals(PdshText.Legacy("刚刚"), PdshText.Legacy("刚刚"))
    }

    @Test
    fun `composable resolve and pdshPlural follow PdshTheme language`() {
        compose.setContent {
            PdshTheme(languageId = "en") {
                Text(PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf(PdshText.Raw("Ada"))).resolve())
                Text(PdshText.Legacy(UiStrings.JUST_NOW).resolve())
                Text(pdshPlural(R.plurals.pdsh_i18n_selftest_sessions, 1, 1))
                Text(PdshText.Plural(R.plurals.pdsh_i18n_selftest_sessions, 2, listOf(2)).resolve())
            }
        }
        compose.onNodeWithText("Hello, Ada").assertExists()
        compose.onNodeWithText("Just now").assertExists()
        compose.onNodeWithText("1 session").assertExists()
        compose.onNodeWithText("2 sessions").assertExists()
    }

    @Test
    fun `composable resolve in zh theme returns Chinese`() {
        compose.setContent {
            PdshTheme(languageId = "zh") {
                Text(PdshText.Res(R.string.pdsh_i18n_selftest_hello, listOf(PdshText.Res(R.string.pdsh_i18n_selftest_plain))).resolve())
                Text(PdshText.Legacy(UiStrings.JUST_NOW).resolve())
                Text(pdshPlural(R.plurals.pdsh_i18n_selftest_sessions, 4, 4))
            }
        }
        compose.onNodeWithText("你好，普通").assertExists()
        compose.onNodeWithText(UiStrings.JUST_NOW).assertExists()
        compose.onNodeWithText("4 个会话").assertExists()
    }
}
