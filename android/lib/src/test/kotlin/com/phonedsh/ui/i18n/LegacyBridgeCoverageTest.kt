// G2: every legacy UI constant must have an English entry in PdshStrings (i18n v1, README sections 3.1 D5 and 6).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.page.PcLinkText
import com.phonedsh.ui.bot.page.chat.BotChatCopy
import com.phonedsh.ui.bot.page.drawer.BotDrawerCopy
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Reflects over the public `const val ...: String` of the legacy catalogs (UiStrings, BotUiStrings, PcLinkText) and the Bot drawer and chat copy objects.
 *
 * A constant is covered when `PdshStrings.localize(value, true) != value`. A value without any
 * CJK ideograph is not a Chinese sentence waiting for an English twin (an `_EN` constant, a tag,
 * a format of symbols, a URL, a number) and needs no entry. Anything else must be covered or
 * listed in [EXEMPT] with a reason. The missing count may only go down: lower [BASELINE_MISSING]
 * when phase B adds English entries; never raise it.
 */
class LegacyBridgeCoverageTest {
    private data class Constant(val owner: String, val name: String, val value: String) {
        override fun toString(): String = "$owner.$name=$value"
    }

    private val catalogs: List<Class<*>> = listOf(
        UiStrings::class.java,
        BotUiStrings::class.java,
        PcLinkText::class.java,
        BotDrawerCopy::class.java,
        BotChatCopy::class.java,
    )

    private fun hasIdeograph(text: String): Boolean = text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }

    private fun constants(): List<Constant> = catalogs.flatMap { cls ->
        cls.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) && it.type == String::class.java }
            .filter { Modifier.isFinal(it.modifiers) }
            .map { Constant(cls.simpleName, it.name, it.get(null) as String) }
    }

    private fun covered(value: String): Boolean = PdshStrings.localize(value, isEnglish = true) != value

    /**
     * Constants that contain CJK ideographs but are not user-visible words, as `Owner.NAME to reason`.
     * Entries must be uncovered (otherwise delete the entry) and must not be words.
     */
    private val EXEMPT: Map<String, String> = emptyMap()

    @Test
    fun `reflection sees all three catalogs`() {
        val all = constants()
        assertTrue("UiStrings has ~1.9k constants, saw ${all.size}", all.count { it.owner == "UiStrings" } > 1500)
        assertTrue(all.count { it.owner == "BotUiStrings" } > 100)
        assertTrue(all.count { it.owner == "PcLinkText" } > 5)
    }

    @Test
    fun `missing English entries never grow beyond the recorded baseline`() {
        val missing = constants().filter { hasIdeograph(it.value) && !covered(it.value) && "${it.owner}.${it.name}" !in EXEMPT }
        System.err.println("G2 missing=${missing.size} baseline=$BASELINE_MISSING")
        missing.forEach { System.err.println("G2-MISSING ${it.owner}.${it.name}=${it.value}") }
        assertTrue(
            "legacy constants without an English entry: ${missing.size} > baseline $BASELINE_MISSING " +
                "(add the English text to PdshStrings; do not raise the baseline)",
            missing.size <= BASELINE_MISSING,
        )
        if (missing.size < BASELINE_MISSING) {
            System.err.println("G2 note: lower BASELINE_MISSING to ${missing.size}")
        }
    }

    @Test
    fun `exemptions are honest`() {
        val byName = constants().associateBy { "${it.owner}.${it.name}" }
        for ((name, reason) in EXEMPT) {
            val constant = byName[name]
            assertTrue("exempt $name does not exist", constant != null)
            assertTrue("exempt $name needs a reason", reason.isNotBlank())
            assertTrue("exempt $name is actually covered; remove it", !covered(constant!!.value))
            assertTrue("exempt $name contains CJK words (${constant.value}); translate it instead", !hasIdeograph(constant.value))
        }
    }

    private companion object {
        /** Today's exact count of CJK-bearing legacy constants with no English entry. Only goes down. */
        const val BASELINE_MISSING: Int = 0
    }
}
