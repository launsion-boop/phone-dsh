// JVM unit tests for unified command bus, Android platform trimming, and HostUiStateCoordinator (BUG-AND-714).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.ui.nav.PdshActionOutcome
import com.phonedsh.ui.nav.PdshUiHostCommand
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.PhoneCapability
import com.phonedsh.ui.page.PhoneCapabilityStatus
import com.phonedsh.ui.page.PhonePermissionsFacts
import com.phonedsh.ui.page.PhonePermissionsScreenState
import com.phonedsh.ui.page.ProviderDraft
import com.phonedsh.ui.page.SettingsFacts
import com.phonedsh.ui.page.SettingsScreenState
import com.phonedsh.ui.state.StateRequestId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostUnifiedBusAndCoordinatorTest {

    private class InMemoryTogglePersistence(initial: Set<String> = emptySet()) : PhoneCapabilityTogglePersistence {
        var stored: Set<String> = initial
        override fun load(): Set<String> = stored
        override fun save(ids: Set<String>) {
            stored = ids
        }
    }

    @Test
    fun `phone capability toggle store persists authorized toggles and ignores iOS-only items`() {
        val persistence = InMemoryTogglePersistence()
        val store = PhoneCapabilityToggleStore(persistence)

        store.setEnabled(PhoneCapability.CAMERA, true)
        store.setEnabled(PhoneCapability.HOMEKIT, true)
        store.setEnabled(PhoneCapability.DEVICE, true)

        assertEquals(setOf(PhoneCapability.CAMERA), store.enabled.value)
        assertEquals(setOf(PhoneCapability.CAMERA.id), persistence.stored)

        val reloaded = PhoneCapabilityToggleStore(persistence)
        assertEquals(setOf(PhoneCapability.CAMERA), reloaded.enabled.value)

        reloaded.setEnabled(PhoneCapability.CAMERA, false)
        assertTrue(reloaded.enabled.value.isEmpty())
    }

    @Test
    fun `Android hidden capabilities are filtered from PhonePermissionsScreenState`() {
        val facts = PhonePermissionsFacts(
            statuses = mapOf(
                PhoneCapability.CAMERA to PhoneCapabilityStatus.Authorized,
                PhoneCapability.HOMEKIT to PhoneCapabilityStatus.Unavailable,
                PhoneCapability.LIVE_ACTIVITY to PhoneCapabilityStatus.Unavailable,
                PhoneCapability.REMINDERS to PhoneCapabilityStatus.Unavailable,
                PhoneCapability.SHORTCUTS to PhoneCapabilityStatus.Unavailable,
            ),
            enabled = setOf(PhoneCapability.CAMERA),
            hiddenCapabilities = ANDROID_HIDDEN_CAPABILITIES,
        )
        val screen = PhonePermissionsScreenState.from(facts)
        val visible = screen.groups.flatMap { it.rows }.map { it.capability }.toSet()

        assertTrue(PhoneCapability.CAMERA in visible)
        ANDROID_HIDDEN_CAPABILITIES.forEach { hidden ->
            assertFalse("iOS-only $hidden must be hidden on Android", hidden in visible)
        }
        val cameraRow = screen.groups.flatMap { it.rows }.first { it.capability == PhoneCapability.CAMERA }
        assertTrue(cameraRow.enabled)
    }

    @Test
    fun `SettingsFacts showShortcuts flag hides hollow shortcuts entry on Android while keeping lib default true`() {
        val defaultState = SettingsScreenState.from(SettingsFacts())
        assertTrue(defaultState.showShortcuts)

        val androidState = SettingsScreenState.from(SettingsFacts(showShortcuts = false))
        assertFalse(androidState.showShortcuts)
    }

    @Test
    fun `coordinator unifies workspace folder CRUD and projects writable WorkspaceFoldersSnapshot`() = runBlocking {
        val chatStore = ChatSessionStore(MemoryDomainStore())
        val persistence = InMemoryTogglePersistence()
        val toggleStore = PhoneCapabilityToggleStore(persistence)
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val mcp = HostMcpController(
                callRpc = { _, _ -> JsonObject(emptyMap()) },
                isEngineReady = { false },
                scope = scope,
            )
            val coordinator = HostUiStateCoordinator(
                scope = scope,
                chatStore = chatStore,
                mcpController = mcp,
                capabilityToggleStore = toggleStore,
                onRuntimeConfigReload = {},
                isPendingConfigRestart = { false },
            )

            chatStore.ensureDefaultWorkspaceGroup(StateRequestId("init-default"))
            val created = coordinator.executeWorkspaceCommand(
                PdshUiHostCommand.WorkspaceFolderCreate("研发项目", StateRequestId("req-create-1")),
            )
            assertEquals(PdshActionOutcome.SUCCEEDED, created?.outcome)

            // Wait for the IO refresh to land (real store is in-memory so instant).
            var attempts = 0
            while (coordinator.state.value.drawerFolders.orEmpty().none { it.name == "研发项目" } && attempts < 50) {
                Thread.sleep(10)
                attempts++
            }
            val folders = coordinator.state.value.drawerFolders.orEmpty()
            val added = folders.firstOrNull { it.name == "研发项目" }
            assertNotNull("created workspace folder must appear in reactive StateFlow", added)

            assertTrue(coordinator.switchWorkspaceFolder(added!!.id))
            val snapshot = coordinator.state.value.workspaceFoldersSnapshot()
            assertEquals(FactState.YES, snapshot.writable)
            assertEquals(added.id, snapshot.selectedID)
            assertTrue(snapshot.folders.orEmpty().any { it.name == "研发项目" })

            val deleted = coordinator.executeWorkspaceCommand(
                PdshUiHostCommand.WorkspaceFolderDelete(added.id, StateRequestId("req-del-1")),
            )
            assertEquals(PdshActionOutcome.SUCCEEDED, deleted?.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `coordinator single provider save and toggle updates StateFlow and triggers runtime reload`() = runBlocking {
        val chatStore = ChatSessionStore(MemoryDomainStore())
        val persistence = InMemoryTogglePersistence()
        val toggleStore = PhoneCapabilityToggleStore(persistence)
        var reloadCount = 0
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val mcp = HostMcpController(
                callRpc = { _, _ -> JsonObject(emptyMap()) },
                isEngineReady = { false },
                scope = scope,
            )
            val coordinator = HostUiStateCoordinator(
                scope = scope,
                chatStore = chatStore,
                mcpController = mcp,
                capabilityToggleStore = toggleStore,
                onRuntimeConfigReload = { reloadCount++ },
                isPendingConfigRestart = { false },
                saveProviderAction = { draft, reqId ->
                    HostProviderSaveResult(
                        recordWritten = true,
                        succeeded = true,
                        message = "saved",
                        requestId = reqId,
                        profileId = draft.id.ifBlank { "p-new" },
                        isNew = draft.isNew,
                    )
                },
                testProviderAction = { draft, reqId ->
                    HostProviderTestResult(
                        requestId = reqId,
                        profileId = draft.id.takeIf(String::isNotBlank),
                        result = ProviderConnectionTestResult.Success("ok"),
                    )
                },
            )

            val revBefore = coordinator.state.value.settingsRevision
            val draft = ProviderDraft(id = "p-1", name = "Anthropic", model = "claude-sonnet", endpoint = "https://api.example.com")
            coordinator.saveProvider(draft, requestId = "save-1")
            assertEquals(1, reloadCount)
            assertEquals(revBefore + 1, coordinator.state.value.settingsRevision)
            assertEquals(true, coordinator.state.value.providerSave?.succeeded)

            coordinator.testProvider(draft, requestId = "test-1")
            assertEquals(true, coordinator.state.value.providerConnectionTest?.succeeded)

            coordinator.setPhoneCapabilityEnabled(PhoneCapability.NOTIFICATIONS, true)
            assertTrue(PhoneCapability.NOTIFICATIONS in coordinator.state.value.phoneCapabilityEnabled)
        } finally {
            scope.cancel()
        }
    }
}
