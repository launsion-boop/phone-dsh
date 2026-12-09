// Single reactive StateFlow coordinator replacing HostShell's dual bus & 35-key remember (BUG-AND-714).
// SPDX-License-Identifier: MIT
//
// Owns the host's asynchronous UI operation state (provider save/test/models, workspace
// folders, MCP registry, diagnostics export, shell run, phone capability toggles) in one
// immutable StateFlow snapshot, and provides ONE canonical handler per command so
// `PdshActionAvailabilities` and `PdshHostAction` never diverge or duplicate business logic.
package com.phonedsh.probe

import com.phonedsh.ui.nav.PdshActionOutcome
import com.phonedsh.ui.nav.PdshActionReceipt
import com.phonedsh.ui.nav.PdshProviderOperation
import com.phonedsh.ui.nav.PdshProviderOperationFact
import com.phonedsh.ui.nav.PdshUiHostCommand
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.MCPServerDraft
import com.phonedsh.ui.page.PhoneCapability
import com.phonedsh.ui.page.ProviderCatalogFact
import com.phonedsh.ui.page.ProviderConnectionTestFact
import com.phonedsh.ui.page.ProviderDraft
import com.phonedsh.ui.page.ProviderSaveFact
import com.phonedsh.ui.page.ShellRun
import com.phonedsh.ui.page.WorkspaceFolder
import com.phonedsh.ui.page.WorkspaceFoldersSnapshot
import com.phonedsh.ui.state.StateRequestId
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single immutable reactive UI-coordinator state emitted to `HostShell`.
 *
 * Replaces 12+ scattered `remember { mutableStateOf(...) }` variables and manual
 * `settingsRevision` bumps in `HostShell.kt`.
 */
internal data class HostUiCoordinatorState(
    val settingsRevision: Int = 0,
    val providerConnectionTest: ProviderConnectionTestFact? = null,
    val providerSave: ProviderSaveFact? = null,
    val providerModels: PdshProviderOperationFact? = null,
    val providerCatalog: ProviderCatalogFact? = null,
    val drawerRecords: List<ChatRecord>? = null,
    val drawerFolders: List<ChatWorkspaceGroup>? = null,
    val drawerSnapshotFailure: String? = null,
    val activeWorkspaceFolderId: String = ChatSessionStore.DEFAULT_WORKSPACE_GROUP_ID,
    val mcp: HostMcpState = HostMcpState(),
    val export: HostExportState = HostExportState(),
    val phoneCapabilityEnabled: Set<PhoneCapability> = emptySet(),
    val shellRun: ShellRun = ShellRun(),
) {
    /** Projects real durable chat workspace groups into [WorkspaceFoldersSnapshot]. */
    fun workspaceFoldersSnapshot(): WorkspaceFoldersSnapshot {
        val failure = drawerSnapshotFailure
        val folders = drawerFolders
        if (failure != null && folders == null) {
            return WorkspaceFoldersSnapshot(
                folders = null,
                failure = failure,
                writable = FactState.YES,
            )
        }
        if (folders == null) {
            return WorkspaceFoldersSnapshot(
                folders = null,
                writable = FactState.YES,
            )
        }
        val countsByFolder = drawerRecords
            ?.filterNot { it.archived }
            ?.groupingBy { it.workspaceGroupId ?: ChatSessionStore.DEFAULT_WORKSPACE_GROUP_ID }
            ?.eachCount()
        val resolvedActiveId = activeWorkspaceFolderId.takeIf { id -> folders.any { it.id == id } }
            ?: folders.firstOrNull { it.id == ChatSessionStore.DEFAULT_WORKSPACE_GROUP_ID }?.id
            ?: folders.firstOrNull()?.id
        return WorkspaceFoldersSnapshot(
            folders = folders.map { group ->
                WorkspaceFolder(
                    id = group.id,
                    name = group.name,
                    sessionCount = countsByFolder?.let { (it[group.id] ?: 0).toLong() },
                )
            },
            selectedID = resolvedActiveId,
            writable = FactState.YES,
        )
    }
}

/**
 * Process/ViewModel-owned coordinator for host UI mutations and async operation state.
 *
 * Injectable dependencies allow full JVM unit testing of command unification, workspace
 * CRUD, provider operations, MCP round-trips, export generation, and capability toggles.
 */
internal class HostUiStateCoordinator(
    private val scope: CoroutineScope,
    private val chatStore: ChatSessionStore,
    private val mcpController: HostMcpController,
    private val capabilityToggleStore: PhoneCapabilityToggleStore,
    private val onRuntimeConfigReload: (forceReload: Boolean) -> Unit,
    private val isPendingConfigRestart: () -> Boolean,
    private val testProviderAction: suspend (ProviderDraft, String) -> HostProviderTestResult = { draft, reqId ->
        testProviderConnectionBound(draft, reqId)
    },
    private val getProviderModelsAction: suspend (ProviderDraft, String) -> HostProviderModelsResult = { draft, reqId ->
        getProviderModels(draft, reqId)
    },
    private val saveProviderAction: suspend (ProviderDraft, String) -> HostProviderSaveResult = { draft, reqId ->
        saveProviderDraft(draft, reqId)
    },
    private val selectProviderAction: suspend (String) -> ProviderWriteOutcome? = { id ->
        ProviderConfigStore.active()?.select(id)
    },
    private val deleteProviderAction: (String, () -> Unit) -> String? = ::deleteProvider,
) {
    private val _state = MutableStateFlow(
        HostUiCoordinatorState(
            mcp = mcpController.state.value,
            phoneCapabilityEnabled = capabilityToggleStore.enabled.value,
        ),
    )
    val state: StateFlow<HostUiCoordinatorState> = _state.asStateFlow()

    @Volatile
    private var activeProviderTestRequest: String? = null

    @Volatile
    private var activeProviderSaveRequest: String? = null

    init {
        scope.launch {
            mcpController.state.collect { mcpState ->
                _state.update { it.copy(mcp = mcpState) }
            }
        }
        scope.launch {
            capabilityToggleStore.enabled.collect { enabled ->
                _state.update { it.copy(phoneCapabilityEnabled = enabled) }
            }
        }
    }

    /** Bumps [HostUiCoordinatorState.settingsRevision] after a confirmed durable write. */
    fun bumpSettingsRevision() {
        _state.update { it.copy(settingsRevision = it.settingsRevision + 1) }
    }

    fun updateShellRun(transform: (ShellRun) -> ShellRun) {
        _state.update { it.copy(shellRun = transform(it.shellRun)) }
    }

    fun setDrawerFailure(message: String?) {
        _state.update { it.copy(drawerSnapshotFailure = message) }
    }

    /** Loads durable chat records and workspace folders from [chatStore] off the main thread. */
    fun refreshWorkspaces(onComplete: (String?) -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            val loaded = runCatching {
                val groups = chatStore.loadWorkspaceGroups()
                if (groups.isEmpty()) {
                    val receipt = chatStore.ensureDefaultWorkspaceGroup(
                        StateRequestId("default-folder:${UUID.randomUUID()}"),
                    )
                    check(receipt.outcome is ChatWriteOutcome.Persisted)
                }
                chatStore.loadAll() to chatStore.loadWorkspaceGroups()
            }
            loaded.onSuccess { (records, folders) ->
                _state.update { current ->
                    current.copy(
                        drawerRecords = records,
                        drawerFolders = folders,
                        drawerSnapshotFailure = null,
                    )
                }
                onComplete(null)
            }.onFailure { failure ->
                val message = failure.message?.substringBefore('\n')?.take(180)
                    ?: "会话和文件夹列表读取失败，请重试"
                _state.update { it.copy(drawerSnapshotFailure = message) }
                onComplete(message)
            }
        }
    }

    /** Executes one workspace folder command (create / rename / delete) and refreshes state. */
    suspend fun executeWorkspaceCommand(command: PdshUiHostCommand): PdshActionReceipt? {
        val receipt = withContext(Dispatchers.IO) {
            applyHostWorkspaceCommand(chatStore, command)
        }
        if (receipt?.outcome == PdshActionOutcome.SUCCEEDED) {
            _state.update { it.copy(settingsRevision = it.settingsRevision + 1, drawerSnapshotFailure = null) }
            refreshWorkspaces()
        }
        return receipt
    }

    /** Switches the active workspace folder selection (used by WorkspaceFoldersPage). */
    fun switchWorkspaceFolder(folderId: String): Boolean {
        val folders = _state.value.drawerFolders.orEmpty()
        if (folders.none { it.id == folderId }) return false
        _state.update { it.copy(activeWorkspaceFolderId = folderId) }
        return true
    }

    /** Single canonical implementation for fetching a provider's model catalog. */
    fun fetchProviderModels(draft: ProviderDraft, requestId: String = UUID.randomUUID().toString()) {
        val normalizedId = requestId.ifBlank { UUID.randomUUID().toString() }
        val profileId = draft.id.takeIf(String::isNotBlank)
        _state.update {
            it.copy(
                providerModels = PdshProviderOperationFact(
                    operation = PdshProviderOperation.GET_MODELS,
                    requestId = StateRequestId(normalizedId),
                    profileId = profileId,
                    receipt = null,
                ),
                providerCatalog = ProviderCatalogFact(
                    requestId = normalizedId,
                    profileId = profileId,
                    isNew = draft.isNew,
                    isLoading = true,
                ),
            )
        }
        scope.launch {
            val result = try {
                getProviderModelsAction(draft, normalizedId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HostProviderModelsResult(
                    requestId = normalizedId,
                    profileId = profileId,
                    models = null,
                    message = failure.message?.substringBefore('\n')?.take(140) ?: "读取模型列表失败",
                )
            }
            _state.update { current ->
                val nextModels = current.providerModels?.let { existing ->
                    if (existing.requestId.value == result.requestId && existing.profileId == result.profileId) {
                        existing.copy(models = result.models, message = result.message)
                    } else {
                        existing
                    }
                }
                val nextCatalog = current.providerCatalog?.let { existing ->
                    if (existing.requestId == result.requestId &&
                        existing.profileId == result.profileId &&
                        existing.isNew == draft.isNew
                    ) {
                        existing.copy(isLoading = false, models = result.models, message = result.message)
                    } else {
                        existing
                    }
                }
                current.copy(providerModels = nextModels, providerCatalog = nextCatalog)
            }
        }
    }

    /** Single canonical implementation for testing a provider draft's connection. */
    fun testProvider(draft: ProviderDraft, requestId: String = UUID.randomUUID().toString()) {
        if (_state.value.providerConnectionTest?.isTesting == true) return
        val normalizedId = requestId.ifBlank { UUID.randomUUID().toString() }
        activeProviderTestRequest = normalizedId
        _state.update {
            it.copy(
                providerConnectionTest = ProviderConnectionTestFact(
                    profileId = draft.id,
                    isNew = draft.isNew,
                    isTesting = true,
                    succeeded = null,
                    message = null,
                ),
            )
        }
        scope.launch {
            val result = try {
                testProviderAction(draft, normalizedId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HostProviderTestResult(
                    requestId = normalizedId,
                    profileId = draft.id.takeIf(String::isNotBlank),
                    result = ProviderConnectionTestResult.Failure(
                        failure.message?.substringBefore('\n')?.take(140) ?: "连接测试失败",
                    ),
                )
            }
            if (activeProviderTestRequest != result.requestId ||
                result.profileId != draft.id.takeIf(String::isNotBlank)
            ) return@launch
            _state.update {
                it.copy(
                    providerConnectionTest = ProviderConnectionTestFact(
                        profileId = draft.id,
                        isNew = draft.isNew,
                        isTesting = false,
                        succeeded = result.result is ProviderConnectionTestResult.Success,
                        message = result.result.message,
                    ),
                )
            }
        }
    }

    /** Single canonical implementation for saving a provider draft and triggering hot-reload. */
    fun saveProvider(draft: ProviderDraft, requestId: String = UUID.randomUUID().toString()) {
        if (_state.value.providerSave?.isSaving == true) return
        val normalizedId = requestId.ifBlank { UUID.randomUUID().toString() }
        activeProviderSaveRequest = normalizedId
        _state.update {
            it.copy(
                providerSave = ProviderSaveFact(
                    requestId = normalizedId,
                    profileId = draft.id,
                    isNew = draft.isNew,
                    isSaving = true,
                ),
            )
        }
        scope.launch {
            val result = try {
                saveProviderAction(draft, normalizedId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HostProviderSaveResult(
                    recordWritten = false,
                    succeeded = false,
                    message = failure.message?.substringBefore('\n')?.take(140) ?: "保存失败",
                    requestId = normalizedId,
                    profileId = draft.id.takeIf(String::isNotBlank),
                    isNew = draft.isNew,
                )
            }
            if (activeProviderSaveRequest != result.requestId ||
                !providerSaveResultMatchesDraft(result, draft)
            ) return@launch
            if (result.recordWritten) {
                onRuntimeConfigReload(true)
            }
            _state.update { current ->
                current.copy(
                    settingsRevision = if (result.recordWritten) current.settingsRevision + 1 else current.settingsRevision,
                    providerSave = ProviderSaveFact(
                        requestId = result.requestId,
                        profileId = result.profileId ?: draft.id,
                        isNew = draft.isNew,
                        isSaving = false,
                        succeeded = result.succeeded,
                        message = if (result.succeeded) {
                            hotApplyProviderSaveMessage(isPendingConfigRestart())
                        } else {
                            result.message
                        },
                    ),
                )
            }
        }
    }

    /** Selects the active model provider and triggers dynamic runtime hot-reload. */
    fun selectProvider(id: String, onNotice: (String) -> Unit) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { selectProviderAction(id) }
            val message = when (outcome) {
                null -> "本宿主没有安装模型服务存储"
                ProviderWriteOutcome.Saved -> {
                    onRuntimeConfigReload(true)
                    bumpSettingsRevision()
                    if (isPendingConfigRestart()) {
                        "已切换默认模型服务，将在当前回合结束后自动生效"
                    } else {
                        "已切换默认模型服务，正在自动应用"
                    }
                }
                is ProviderWriteOutcome.Rejected -> outcome.reason
                else -> "本机存储不可写，本次未选择"
            }
            onNotice(message)
        }
    }

    /** Deletes a saved model provider and triggers dynamic runtime hot-reload. */
    fun deleteProviderProfile(id: String): String? =
        deleteProviderAction(id) {
            onRuntimeConfigReload(true)
            bumpSettingsRevision()
        }

    fun refreshMcp(onComplete: (String?) -> Unit = {}) {
        mcpController.refresh(onComplete)
    }

    fun saveMcpServer(draft: MCPServerDraft, onNotice: (String) -> Unit) {
        scope.launch {
            val result = mcpController.save(draft)
            if (result.succeeded) bumpSettingsRevision()
            onNotice(result.message)
        }
    }

    fun deleteMcpServer(serverId: String, onNotice: (String) -> Unit) {
        scope.launch {
            val result = mcpController.remove(serverId)
            if (result.succeeded) bumpSettingsRevision()
            onNotice(result.message)
        }
    }

    /** Generates and writes a real token-free diagnostics report to cache storage. */
    fun writeDiagnostics(cacheDir: File, input: HostDiagnosticsInput, onNotice: (String?) -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            val result = writeDiagnosticsReport(cacheDir, input)
            _state.update { it.copy(export = result) }
            val err = result.facts.snapshot?.writeError
            onNotice(err ?: "已生成诊断报告：${result.facts.snapshot?.fileName.orEmpty()}")
        }
    }

    /** Persists a phone capability app-level toggle and notifies listeners reactively. */
    fun setPhoneCapabilityEnabled(capability: PhoneCapability, enabled: Boolean) {
        capabilityToggleStore.setEnabled(capability, enabled)
    }
}
