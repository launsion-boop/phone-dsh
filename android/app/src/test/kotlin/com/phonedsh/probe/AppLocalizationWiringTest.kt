// App-side localization wiring & static-state removal regression tests (BUG-AND-711).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.probe.connectors.GmailConnectorHost
import com.phonedsh.probe.pc.PcRoster
import com.phonedsh.probe.pc.PcSessionRow
import com.phonedsh.probe.pc.PcWorkspaceState
import com.phonedsh.probe.pc.toPcDrawerUiState
import com.phonedsh.ui.i18n.PdshStrings
import com.phonedsh.ui.page.SettingsLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class AppLocalizationWiringTest {
    @Test
    fun `GmailConnectorHost no longer exposes mutable static companion languageId`() {
        val companionFields = GmailConnectorHost.Companion::class.java.declaredMethods
            .map { it.name }
        assertFalse(
            "GmailConnectorHost.Companion must not keep mutable static languageId",
            companionFields.any { it.contains("LanguageId", ignoreCase = true) },
        )
    }

    @Test
    fun `PcWorkspaceState drawer relative time respects languageId`() {
        val now = 1_700_000_000_000L
        val state = PcWorkspaceState(
            roster = PcRoster(
                sessions = listOf(
                    PcSessionRow(
                        id = "pc-1",
                        title = "Demo",
                        updatedAtMilliseconds = (now - 12 * 60_000L).toDouble(),
                        running = false,
                        blank = false,
                        cwd = null,
                        parentSessionId = null,
                        searchSnippet = null,
                    ),
                ),
            ),
        )
        val enDrawer = state.toPcDrawerUiState(nowMilliseconds = now, zone = ZoneId.of("UTC"), languageId = SettingsLanguage.EN.id)
        val zhDrawer = state.toPcDrawerUiState(nowMilliseconds = now, zone = ZoneId.of("UTC"), languageId = SettingsLanguage.ZH.id)
        assertEquals("12 min ago", enDrawer.sessions.single().relativeTime)
        assertEquals("12 分钟前", zhDrawer.sessions.single().relativeTime)
    }

    @Test
    fun `connected computer value translates unpaired and offline in English and preserves custom PC name`() {
        assertEquals("Unpaired", PdshStrings.connectedComputerValue("未配对", isEnglish = true))
        assertEquals("Offline", PdshStrings.connectedComputerValue("离线", isEnglish = true))
        assertEquals("MacBook-Pro", PdshStrings.connectedComputerValue("MacBook-Pro", isEnglish = true))
        assertEquals("未配对", PdshStrings.connectedComputerValue("未配对", isEnglish = false))
    }

    @Test
    fun `hot apply provider save message localizes cleanly in English`() {
        val pending = PdshStrings.localize(hotApplyProviderSaveMessage(pendingTurn = true), isEnglish = true)
        val immediate = PdshStrings.localize(hotApplyProviderSaveMessage(pendingTurn = false), isEnglish = true)
        assertTrue(pending.contains("Model provider saved"))
        assertTrue(immediate.contains("Model provider saved"))
    }
}
