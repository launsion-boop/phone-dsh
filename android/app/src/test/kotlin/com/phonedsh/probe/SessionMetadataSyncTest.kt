// HostShell session commands must reach the engine's session facts, not only the
// durable store. SPDX-License-Identifier: MIT
//
// The device bug was two symptoms of one root cause: renaming the open chat kept
// the old title in `mutableChat` (so the next save wrote it back), and
// archive/restore left `sessionSnapshot.archivedSessions` untouched (so settings
// kept its old count and list). These tests drive the real ChatSessionStore and
// the same `reloadChatMetadataInto` projection the view model calls, then take the
// value through the same `ChatUiState`/`HostSessionSnapshot` reads HostShell uses.
package com.phonedsh.probe

import com.phonedsh.domain.DomainStoreCore
import com.phonedsh.domain.QuotaPolicy
import com.phonedsh.domain.testing.InMemoryConnectionFactory
import com.phonedsh.platform.Clock
import com.phonedsh.ui.nav.PdshActionOutcome
import com.phonedsh.ui.nav.PdshUiHostCommand
import com.phonedsh.ui.state.StateRequestId
import com.phonedsh.ui.state.StateRevision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMetadataSyncTest {

    private fun domainStore(): DomainStoreCore = DomainStoreCore(
        InMemoryConnectionFactory(),
        QuotaPolicy.uniform(4L * 1024 * 1024),
        object : Clock {
            override fun nowMillis() = 1L
            override fun monotonicMillis() = 1L
        },
    )

    @Test
    fun `rename reload updates the open title and the next chat save keeps it`() = runBlocking {
        val domain = domainStore()
        val store = ChatSessionStore(domain)
        store.save(ChatRecord("chat-1", "旧名字", 10L, listOf("worker-1"), emptyList()))
        store.selectCurrentSession("chat-1", StateRequestId("select-before-rename"))

        val sessions = MutableStateFlow(
            HostSessionSnapshot(
                waiting = false,
                sessions = listOf(HostSessionRecord("chat-1", 10L, "旧名字")),
                currentSessionID = "chat-1",
            ),
        )
        val chat = MutableStateFlow(
            ChatUiState(
                chatId = "chat-1",
                title = "旧名字",
                updatedAtMs = 10L,
                workerSessionId = "worker-1",
            ),
        )

        val renamed = requireNotNull(
            applyHostSessionCommand(
                store,
                PdshUiHostCommand.SessionRename("chat-1", "新名字", StateRequestId("rename-open")),
            ),
        )
        assertEquals(PdshActionOutcome.SUCCEEDED, renamed.outcome)

        reloadChatMetadataInto(store, sessions, chat)

        assertEquals("新名字", chat.value.title)
        assertEquals("新名字", sessions.value.sessions.single().title)

        // The next turn's save is exactly persistChat's updateContent call: it
        // reads the live ChatUiState title. If reload had not mirrored the stored
        // title, this write would put 旧名字 back.
        val live = chat.value
        val existing = requireNotNull(store.load("chat-1"))
        val saved = store.updateContent(
            id = live.chatId,
            title = live.title,
            updatedAtMs = live.updatedAtMs,
            workerSessionIds = existing.workerSessionIds + listOfNotNull(live.workerSessionId),
            nodes = live.nodes,
            requestId = StateRequestId("chat-content-after-rename"),
            expectedRevision = StateRevision(existing.revision),
        )
        assertEquals(ChatWriteOutcome.Persisted, saved.outcome)

        // A new store over the same backing database is the cold-start read.
        val cold = ChatSessionStore(domain)
        assertEquals("新名字", cold.load("chat-1")?.title)
        assertEquals("新名字", requireNotNull(cold.load("chat-1")).toUiState().title)
    }

    @Test
    fun `archive reload moves the session to the archived facts and restore brings it back`() = runBlocking {
        val domain = domainStore()
        val store = ChatSessionStore(domain)
        store.save(ChatRecord("chat-archive-me", "归档我", 20L, emptyList(), emptyList()))
        store.save(ChatRecord("chat-keep", "保留", 30L, emptyList(), emptyList()))
        store.selectCurrentSession("chat-keep", StateRequestId("select-keep"))

        val sessions = MutableStateFlow(
            HostSessionSnapshot(
                waiting = false,
                sessions = listOf(
                    HostSessionRecord("chat-keep", 30L, "保留"),
                    HostSessionRecord("chat-archive-me", 20L, "归档我"),
                ),
                currentSessionID = "chat-keep",
            ),
        )
        val chat = MutableStateFlow(ChatUiState(chatId = "chat-keep", title = "保留"))

        val archived = requireNotNull(
            applyHostSessionCommand(
                store,
                PdshUiHostCommand.SessionArchive("chat-archive-me", StateRequestId("archive-row")),
            ),
        )
        assertEquals(PdshActionOutcome.SUCCEEDED, archived.outcome)
        reloadChatMetadataInto(store, sessions, chat)

        assertEquals(listOf("chat-archive-me"), sessions.value.archivedSessions.map { it.id })
        assertEquals(1, sessions.value.archivedSessions.size)
        assertTrue(sessions.value.sessions.none { it.id == "chat-archive-me" })
        assertTrue(sessions.value.sessions.any { it.id == "chat-keep" })
        assertEquals("保留", chat.value.title)

        val restored = requireNotNull(
            applyHostSessionCommand(
                store,
                PdshUiHostCommand.SessionRestore("chat-archive-me", StateRequestId("restore-row")),
            ),
        )
        assertEquals(PdshActionOutcome.SUCCEEDED, restored.outcome)
        reloadChatMetadataInto(store, sessions, chat)

        assertTrue(sessions.value.archivedSessions.isEmpty())
        assertEquals(0, sessions.value.archivedSessions.size)
        assertTrue(sessions.value.sessions.any { it.id == "chat-archive-me" })
        assertTrue(sessions.value.sessions.any { it.id == "chat-keep" })
        assertEquals("保留", chat.value.title)
    }

    @Test
    fun `archiving the active idle session clears persisted selection and switches to newest unarchived session`() = runBlocking {
        val domain = domainStore()
        val store = ChatSessionStore(domain)
        store.save(ChatRecord("chat-older", "旧会话", 10L, listOf("w-older"), emptyList()))
        store.save(ChatRecord("chat-active", "当前会话", 20L, listOf("w-active"), emptyList()))
        store.selectCurrentSession("chat-active", StateRequestId("select-active"))

        val sessions = MutableStateFlow(
            HostSessionSnapshot(
                waiting = false,
                sessions = listOf(
                    HostSessionRecord("chat-active", 20L, "当前会话"),
                    HostSessionRecord("chat-older", 10L, "旧会话"),
                ),
                currentSessionID = "chat-active",
            ),
        )
        val chat = MutableStateFlow(
            ChatUiState(
                chatId = "chat-active",
                title = "当前会话",
                updatedAtMs = 20L,
                workerSessionId = "w-active",
            ),
        )

        val archived = requireNotNull(
            applyHostSessionCommand(
                store,
                PdshUiHostCommand.SessionArchive("chat-active", StateRequestId("archive-active")),
            ),
        )
        assertEquals(PdshActionOutcome.SUCCEEDED, archived.outcome)
        assertEquals(null, store.currentSessionId())

        reloadChatMetadataInto(store, sessions, chat)

        assertEquals("chat-older", chat.value.chatId)
        assertEquals("旧会话", chat.value.title)
        assertEquals("chat-older", sessions.value.currentSessionID)
        assertEquals("chat-older", store.currentSessionId())
        assertEquals(listOf("chat-active"), sessions.value.archivedSessions.map { it.id })
    }

    @Test
    fun `archiving the only active session clears selection and resets chat to empty state`() = runBlocking {
        val domain = domainStore()
        val store = ChatSessionStore(domain)
        store.save(ChatRecord("chat-only", "唯一会话", 20L, listOf("w-only"), emptyList()))
        store.selectCurrentSession("chat-only", StateRequestId("select-only"))

        val sessions = MutableStateFlow(
            HostSessionSnapshot(
                waiting = false,
                sessions = listOf(HostSessionRecord("chat-only", 20L, "唯一会话")),
                currentSessionID = "chat-only",
            ),
        )
        val chat = MutableStateFlow(ChatUiState(chatId = "chat-only", title = "唯一会话", updatedAtMs = 20L))

        val archived = requireNotNull(
            applyHostSessionCommand(
                store,
                PdshUiHostCommand.SessionArchive("chat-only", StateRequestId("archive-only")),
            ),
        )
        assertEquals(PdshActionOutcome.SUCCEEDED, archived.outcome)
        assertEquals(null, store.currentSessionId())

        reloadChatMetadataInto(store, sessions, chat)

        assertEquals("", chat.value.chatId)
        assertEquals("", chat.value.title)
        assertEquals(null, sessions.value.currentSessionID)
        assertEquals(null, store.currentSessionId())
        assertTrue(sessions.value.sessions.isEmpty())
        assertEquals(listOf("chat-only"), sessions.value.archivedSessions.map { it.id })
    }

    @Test
    fun `running active session cannot be archived while idle or other sessions remain archivable`() {
        assertTrue(!canArchiveSession("chat-running", activeChatId = "chat-running", activeChatRunning = true))
        assertTrue(canArchiveSession("chat-other", activeChatId = "chat-running", activeChatRunning = true))
        assertTrue(canArchiveSession("chat-running", activeChatId = "chat-running", activeChatRunning = false))
    }
}
