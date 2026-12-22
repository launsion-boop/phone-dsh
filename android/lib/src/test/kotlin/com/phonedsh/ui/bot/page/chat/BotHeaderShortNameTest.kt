// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** bot-chat.md §6: hardware Bot capsule shows the short name only. */
class BotHeaderShortNameTest {
    @Test fun dropsSerialSuffix() = assertEquals("小智Link", botHeaderShortName("小智Link-A1B2"))
    @Test fun dropsBracketedModel() = assertEquals("Metalio", botHeaderShortName("Metalio (ESP32-C3)"))
    @Test fun dropsFullWidthBracket() = assertEquals("小智音箱", botHeaderShortName("小智音箱（XZ-01）"))
    @Test fun dropsDotSuffix() = assertEquals("Desk Lamp", botHeaderShortName("Desk Lamp · BLE"))
    @Test fun keepsPlainName() = assertEquals("Mi Band 8", botHeaderShortName("Mi Band 8"))
    @Test fun leadingSeparatorUsesFirstNonBlankPart() = assertEquals("abc", botHeaderShortName("-abc"))
    @Test fun allSeparatorsFallsBackToFullName() = assertEquals("--", botHeaderShortName("--"))
}
