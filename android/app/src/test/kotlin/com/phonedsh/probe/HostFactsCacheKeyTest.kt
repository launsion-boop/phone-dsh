// Regression guard for HostShell's remembered PdshNavFacts cache key.
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.ui.state.ChatEmpty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HostFactsCacheKeyTest {
    @Test
    fun `chat running state transition invalidates host nav facts cache key`() {
        val idle = hostNavFactsRememberKey(
            chatId = "chat-1",
            chatWorkerSessionId = "worker-1",
            chatRunning = false,
        )
        val running = hostNavFactsRememberKey(
            chatId = "chat-1",
            chatWorkerSessionId = "worker-1",
            chatRunning = true,
        )

        assertNotEquals(
            "toggling chatUi.running on retry or turn completion must invalidate facts",
            idle,
            running,
        )
        assertEquals(
            "identical inputs keep the remembered facts snapshot",
            running,
            hostNavFactsRememberKey(
                chatId = "chat-1",
                chatWorkerSessionId = "worker-1",
                chatRunning = true,
            ),
        )
    }

    @Test
    fun `chat empty state and screen session id invalidate host nav facts cache key`() {
        val ready = hostNavFactsRememberKey(
            chatScreenEmpty = ChatEmpty.READY,
            chatScreenSessionId = "chat-1",
        )
        val setup = hostNavFactsRememberKey(
            chatScreenEmpty = ChatEmpty.PROVIDER_SETUP,
            chatScreenSessionId = "chat-1",
        )
        val otherSession = hostNavFactsRememberKey(
            chatScreenEmpty = ChatEmpty.READY,
            chatScreenSessionId = "chat-2",
        )

        assertNotEquals(ready, setup)
        assertNotEquals(ready, otherSession)
    }
}
