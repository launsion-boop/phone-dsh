// PR22 home drawer overlay. The host mounts this over ChatPage and owns all writes.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.window.PopupProperties
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.SessionsMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.LocalAppLocale
import com.phonedsh.ui.i18n.PdshStrings
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.disclosure.PdshChevron
import com.phonedsh.ui.disclosure.PdshDisclosureTags
import com.phonedsh.ui.disclosure.PdshFolderGroup
import com.phonedsh.ui.menu.ContextMenuItem
import com.phonedsh.ui.menu.ContextMenuModel
import com.phonedsh.ui.menu.ContextMenuRowState
import com.phonedsh.ui.menu.PdshContextMenu
import com.phonedsh.ui.page.workspaceTitle
import com.phonedsh.ui.page.PcDrawerBackend
import com.phonedsh.ui.page.PcDrawerUiState
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.press.pillPressed
import com.phonedsh.ui.press.rowPressed
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.PdshDropdownMenu
import com.phonedsh.ui.theme.UiTokens
import com.phonedsh.ui.theme.pdshMenuItemColors
import com.phonedsh.ui.theme.generated.TokenContextMenuWhen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.phonedsh.ui.state.StateRequestId
import java.util.UUID

/** Caller-owned view state survives closing/reopening while the host keeps it remembered. */
@Stable
public class HomeDrawerUiState internal constructor(
    public val scrollState: ScrollState,
    collapsed: Set<String>,
    private val onCollapsedFoldersChanged: suspend (Set<String>) -> Boolean,
) {
    internal var collapsedFolderIds by mutableStateOf(collapsed)
    internal suspend fun setCollapsedFolderIds(value: Set<String>) {
        val copy = value.toSet()
        if (copy == collapsedFolderIds) return
        if (onCollapsedFoldersChanged(copy)) collapsedFolderIds = copy
    }
}

/**
 * The drawer's token table is the app's own.
 *
 * This tiny projection is the regression seam for device issue "dark drawer":
 * the previous code resolved `UiTokens.resolve(false, width)` whenever the app
 * theme was dark, so the panel stayed light. Keeping the decision in one pure
 * function makes that inversion testable without a rendered drawer.
 */
internal fun homeDrawerTokens(inherited: UiTokens): UiTokens = inherited

@Composable
public fun rememberHomeDrawerUiState(
    collapsedFolderIds: Set<String> = emptySet(),
    onCollapsedFolderIdsChanged: suspend (Set<String>) -> Boolean = { true },
): HomeDrawerUiState {
    val scroll = rememberScrollState()
    val latestChange by rememberUpdatedState(onCollapsedFolderIdsChanged)
    return remember(scroll) { HomeDrawerUiState(scroll, collapsedFolderIds, { ids -> latestChange(ids) }) }
}

/**
 * Full-screen PR22 drawer overlay. All business actions are optional host callbacks;
 * absent capabilities are disabled and identified as unavailable.
 */
@Composable
public fun HomeDrawer(
    facts: HomeDrawerFacts,
    onClose: () -> Unit,
    isOpen: Boolean = true,
    onNavigate: ((PdshRoute) -> Unit)? = null,
    onCreateSession: (suspend () -> Boolean)? = null,
    /** Confirmed host writes for folder and session metadata; missing capabilities stay disabled. */
    onMutation: HomeDrawerMutationAction? = null,
    onArchiveSession: HomeDrawerArchiveAction? = null,
    onCreateSessionInFolder: (suspend (String) -> Boolean)? = null,
    onRetry: (() -> Unit)? = null,
    onOpenSession: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    state: HomeDrawerUiState = rememberHomeDrawerUiState(),
    /**
     * One system back while the drawer is open. The host routes it through its
     * back coordinator so the drawer's `DRAWER` overlay is consumed exactly once
     * and the close motion below still runs; `null` keeps the drawer's own
     * [requestClose] path for a standalone mount.
     */
    onBackPressed: (() -> Unit)? = null,
    /**
     * Installs a local `BackHandler` for standalone mounts. Set `false` when
     * the host's `BackCoordinator` owns `PushOverlay.DRAWER`.
     */
    handleBack: Boolean = onBackPressed == null,
    /**
     * The 手机 | PC selection and the PC list region. P18 owns the persisted
     * value (`phone-dsh.drawer.backend`); this drawer only reports the tap.
     */
    pcDrawer: PcDrawerUiState = PcDrawerUiState(),
    onSelectPcBackend: (PcDrawerBackend) -> Unit = {},
    onOpenPcPairing: () -> Unit = {},
    onRetryPc: () -> Unit = {},
    onOpenPcSession: ((String) -> Unit)? = null,
    onOpenConnectedComputer: (() -> Unit)? = null,
) {
    // The drawer follows the app's theme directly inside the host window
    // (no secondary Dialog window), inheriting edge-to-edge WindowInsets,
    // system-bar glyph polarity, DropdownMenu anchoring and BackCoordinator.
    val inheritedTokens = LocalUiTokens.current
    val tokens = homeDrawerTokens(inheritedTokens)
    val type = LocalUiType.current
    val effectiveLanguageId = facts.languageId ?: LocalAppLocale.current.languageId
    val isEnglish = pdshIsEnglish(effectiveLanguageId)
    val keyboardController = LocalSoftwareKeyboardController.current
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by rememberSaveable { mutableStateOf("") }
    var targetId by rememberSaveable { mutableStateOf("") }
    var toast by rememberSaveable { mutableStateOf(false) }
    var dismissedLocally by remember { mutableStateOf(false) }
    var operationEpoch by remember { mutableIntStateOf(0) }
    var pendingArchiveIds by remember { mutableStateOf(emptySet<String>()) }
    var archiveFailureById by remember { mutableStateOf(emptyMap<String, String>()) }
    var operationFailure by rememberSaveable { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { initialFocus.requestFocus() } }

    // A switch may make the host reorder its refreshed session list (for
    // example by touching the opened session's timestamp). Hold the order the
    // drawer first showed so the row under the finger cannot move; ids that
    // appear later are appended. The state dies with the drawer, so the next
    // open adopts the host's fresh order.
    var heldSessionOrder by remember { mutableStateOf(emptyList<String>()) }
    val currentSessionIds = remember(facts.folders, facts.unassignedSessions) {
        (facts.folders.orEmpty().flatMap { folder -> folder.sessions.map { it.id } } +
            facts.unassignedSessions.orEmpty().map { it.id }).distinct()
    }
    val (stableSessionIds, nextHeldSessionOrder) = remember(heldSessionOrder, currentSessionIds) {
        homeDrawerStableSessionOrder(heldSessionOrder, currentSessionIds)
    }
    SideEffect {
        if (nextHeldSessionOrder != heldSessionOrder) heldSessionOrder = nextHeldSessionOrder
    }
    val sessionRank = remember(stableSessionIds) {
        stableSessionIds.withIndex().associate { (index, id) -> id to index }
    }
    val stableFolders = facts.folders?.map { folder ->
        folder.copy(sessions = homeDrawerSessionsInHeldOrder(folder.sessions, sessionRank))
    }
    val stableLoose = facts.unassignedSessions?.let {
        homeDrawerSessionsInHeldOrder(it, sessionRank)
    }

    fun archiveSession(sessionId: String) {
        val action = onArchiveSession ?: return
        if (!isOpen || dismissedLocally || sessionId in pendingArchiveIds) return
        val request = HomeDrawerArchiveRequest(UUID.randomUUID().toString(), sessionId)
        val epoch = operationEpoch
        pendingArchiveIds = pendingArchiveIds + sessionId
        archiveFailureById = archiveFailureById - sessionId
        coroutineScope.launch {
            try {
                val result = action(request)
                if (!isOpen || dismissedLocally || operationEpoch != epoch) return@launch
                if (result.requestId != request.requestId || result.sessionId != request.sessionId) {
                    val reason = "归档结果与此会话不匹配，归档状态未确认"
                    archiveFailureById = archiveFailureById + (sessionId to reason)
                    operationFailure = reason
                    return@launch
                }
                when (result) {
                    is HomeDrawerArchiveResult.Archived -> { toast = true; operationFailure = null }
                    is HomeDrawerArchiveResult.Failed -> {
                        val reason = result.reason.ifBlank { "归档未完成，会话仍保留，可重试" }
                        archiveFailureById = archiveFailureById + (sessionId to reason)
                        operationFailure = reason
                    }
                    is HomeDrawerArchiveResult.Unavailable -> {
                        val reason = result.reason?.takeIf(String::isNotBlank) ?: "此主机暂不支持归档，会话仍保留"
                        archiveFailureById = archiveFailureById + (sessionId to reason)
                        operationFailure = reason
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isOpen && !dismissedLocally && operationEpoch == epoch) {
                    val explanation = failure.message?.takeIf(String::isNotBlank)
                    val reason = explanation ?: "归档状态未确认，请刷新列表后再试"
                    archiveFailureById = archiveFailureById + (sessionId to reason)
                    operationFailure = reason
                }
            } finally {
                if (operationEpoch == epoch) pendingArchiveIds = pendingArchiveIds - sessionId
            }
        }
    }

    fun mutationRequestId(command: PdshUiHostCommand): StateRequestId? = when (command) {
        is PdshUiHostCommand.WorkspaceFolderCreate -> command.requestId
        is PdshUiHostCommand.WorkspaceFolderRename -> command.requestId
        is PdshUiHostCommand.WorkspaceFolderDelete -> command.requestId
        is PdshUiHostCommand.SessionRename -> command.requestId
        else -> null
    }

    fun submitMutation(command: PdshUiHostCommand) {
        val action = onMutation ?: return
        val requestId = mutationRequestId(command) ?: return
        val expectedSessionId = (command as? PdshUiHostCommand.SessionRename)?.sessionId
        coroutineScope.launch {
            val result = try {
                action(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                operationFailure = failure.message?.takeIf(String::isNotBlank)
                    ?: "会话或文件夹修改失败，请刷新后重试"
                return@launch
            }
            if (result?.confirms(requestId, expectedSessionId, null) != true) {
                operationFailure = "会话或文件夹修改未确认，请刷新列表后重试"
            } else {
                operationFailure = null
            }
        }
    }

    CompositionLocalProvider(LocalUiTokens provides tokens) {
        PdshSlideDrawerOverlay(
            isOpen = isOpen,
            onClose = onClose,
            paneTitle = if (isEnglish) "Session drawer" else "会话抽屉",
            scrimTag = HomeDrawerTags.SCRIM,
            modifier = modifier,
            minPageStrip = HomeMetrics.NAV_BUTTON_PT.dp,
            handleBack = handleBack,
            startClosed = true,
            onOpening = {
                operationEpoch++
                dismissedLocally = false
                keyboardController?.hide()
            },
            onClosing = {
                operationEpoch++
                dismissedLocally = true
                pendingArchiveIds = emptySet()
                toast = false
            },
            overlayContent = { _ ->
                if (toast) {
                    LaunchedEffect(toast, operationEpoch) {
                        val epoch = operationEpoch
                        delay(2200)
                        if (isOpen && !dismissedLocally && epoch == operationEpoch) toast = false
                    }
                    Text(
                        if (isEnglish) "Archived. Find it in Me › Archived sessions" else "已归档，可在 我的 › 已归档会话 里找回",
                        Modifier.align(Alignment.TopCenter)
                            .padding(top = 16.dp).background(tokens.colors.surface, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
                        style = type.caption.copy(color = tokens.colors.textSecondary),
                    )
                }
                if (dialog != null) {
                    val editorTitle = when (dialog) {
                        "create-folder" -> if (isEnglish) "New folder" else "新建文件夹"
                        "rename-folder" -> if (isEnglish) "Rename folder" else "重命名文件夹"
                        "delete-folder" -> if (isEnglish) "Delete folder?" else "删除文件夹？"
                        else -> if (isEnglish) "Rename" else "编辑名称"
                    }
                    val dialogCardShape = RoundedCornerShape(20.dp)
                    Box(
                        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClick = { dialog = null },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            Modifier.widthIn(max = 360.dp).padding(24.dp)
                                .clip(dialogCardShape)
                                .background(tokens.colors.surface, dialogCardShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClick = {},
                                )
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(editorTitle, style = type.headline.copy(color = tokens.colors.textPrimary))
                            if (dialog == "delete-folder") {
                                Text(
                                    if (isEnglish) "Sessions inside will be kept and moved out of this folder." else "里面的会话会留着，只是不再放在这个文件夹里。",
                                    style = type.secondary.copy(color = tokens.colors.textSecondary),
                                )
                            } else {
                                TextField(value = draft, onValueChange = { draft = it }, singleLine = true,
                                    modifier = Modifier.fillMaxWidth().testTag(HomeDrawerTags.EDITOR),
                                    label = {
                                        Text(
                                            if (dialog == "rename-session") {
                                                if (isEnglish) "Session name" else "会话名称"
                                            } else {
                                                if (isEnglish) "Folder name" else "文件夹名称"
                                            },
                                        )
                                    })
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { dialog = null }) { Text(if (isEnglish) "Cancel" else "取消") }
                                TextButton(onClick = {
                                    val value = draft.trim()
                                    val requestId = StateRequestId("ui.drawer.${UUID.randomUUID()}")
                                    val command = when (dialog) {
                                        "create-folder" -> value.takeIf(String::isNotEmpty)?.let { PdshUiHostCommand.WorkspaceFolderCreate(it, requestId) }
                                        "rename-folder" -> value.takeIf(String::isNotEmpty)?.let { PdshUiHostCommand.WorkspaceFolderRename(targetId, it, requestId) }
                                        "delete-folder" -> PdshUiHostCommand.WorkspaceFolderDelete(targetId, requestId)
                                        else -> value.takeIf(String::isNotEmpty)?.let { PdshUiHostCommand.SessionRename(targetId, it, requestId) }
                                    }
                                    dialog = null
                                    command?.let(::submitMutation)
                                }, enabled = onMutation != null && (dialog == "delete-folder" || draft.trim().isNotEmpty())) {
                                    Text(
                                        when (dialog) {
                                            "create-folder" -> if (isEnglish) "Create" else "创建"
                                            "delete-folder" -> if (isEnglish) "Delete" else "删除"
                                            else -> if (isEnglish) "Save" else "保存"
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            },
        ) { panelModifier, _, dismissDrawer ->
            fun createSessionInFolder(folderId: String) {
                val create = onCreateSessionInFolder ?: return
                if (folderId.isBlank() || folderId.startsWith("__")) return
                coroutineScope.launch {
                    try {
                        if (isOpen && !dismissedLocally && create(folderId)) dismissDrawer()
                        else operationFailure = "未能在此文件夹中新建会话，请刷新后重试"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        operationFailure = failure.message?.takeIf(String::isNotBlank)
                            ?: "未能在此文件夹中新建会话，请刷新后重试"
                    }
                }
            }

            Column(
                panelModifier
                    .background(tokens.colors.page)
                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
                    .focusGroup().testTag(HomeDrawerTags.PANEL),
            ) {
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(state.scrollState)
                    .testTag(HomeDrawerTags.SCROLL)
                    // PR #60 removed the pinned 设置 bar (`HomeDrawer.swift:45`): settings
                    // is the 我的 tab now, so the list itself clears the home indicator.
                    .padding(top = HomeMetrics.NAV_TOP_PT.dp,
                        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 24.dp),
            ) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    val blockedReason = if (pcDrawer.selected == PcDrawerBackend.PC) {
                        pcDrawer.newSessionBlockedReason?.let { PdshStrings.localize(it, isEnglish) }
                    } else {
                        drawerNewSessionBlockedReason(effectiveLanguageId, facts.newSessionBlockedReason)
                    }
                    val enabled = onCreateSession != null && blockedReason == null
                    val newSessionLabel = drawerNativeText(effectiveLanguageId, UiStrings.NEW_SESSION, UiStrings.DRAWER_NEW_SESSION_EN)
                    val newSessionInteraction = remember { MutableInteractionSource() }
                    val newSessionShape = RoundedCornerShape(26.dp)
                    Box(
                        Modifier.fillMaxWidth().height(52.dp)
                            .focusRequester(initialFocus)
                            .testTag(HomeDrawerTags.NEW_SESSION)
                            .semantics { contentDescription = newSessionLabel }
                            .clip(newSessionShape)
                            .background(
                                if (enabled) tokens.colors.surface
                                else tokens.colors.surface.copy(alpha = 0.55f),
                                newSessionShape,
                            )
                            .border(0.5.dp, tokens.colors.borderList, newSessionShape)
                            // §6: the pill paints its own 0.06 overlay; Material
                            // Button's ripple and elevation must not run here.
                            .pillPressed(newSessionInteraction, enabled)
                            .clickable(
                                interactionSource = newSessionInteraction,
                                indication = null,
                                enabled = enabled,
                                role = Role.Button,
                                onClick = {
                                    val create = onCreateSession
                                    if (create != null) {
                                        coroutineScope.launch {
                                            if (isOpen && !dismissedLocally && create()) dismissDrawer()
                                        }
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                            PdshIconView(PdshIcon.NEW_CHAT_PLUS, 20.dp,
                                if (enabled) tokens.colors.textPrimary else tokens.colors.textPlaceholder, null)
                            Spacer(Modifier.width(10.dp))
                            Text(newSessionLabel, style = type.body.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium))
                        }
                    }
                    Box(
                        Modifier.fillMaxWidth().padding(top = 6.dp).height(DRAWER_NEW_SESSION_REASON_HEIGHT),
                        contentAlignment = Alignment.Center,
                    ) {
                        NewSessionReasonLine(
                            reason = blockedReason,
                            style = type.caption.copy(fontSize = 13.sp, color = tokens.colors.textSecondary),
                        )
                    }
                }
                // pclink-pacing: 手机 | PC sits below the 新会话 pill
                // (`HomeDrawer.swift:44-48`). The selection is persisted by the
                // host (P18) and never changes back because the PC is down.
                PcDrawer(
                    state = pcDrawer,
                    onSelectBackend = onSelectPcBackend,
                    onPair = onOpenPcPairing,
                    onRetry = onRetryPc,
                    onOpenSession = onOpenPcSession,
                    onOpenConnectedComputer = onOpenConnectedComputer,
                    modifier = Modifier.padding(top = 10.dp, bottom = 10.dp),
                    segment = {
                        PcSegmentButton(
                            label = if (isEnglish) "Phone" else UiStrings.PC_BACKEND_PHONE,
                            selected = pcDrawer.selected == PcDrawerBackend.PHONE,
                            onClick = { onSelectPcBackend(PcDrawerBackend.PHONE) },
                            modifier = Modifier.weight(1f),
                            tagKey = UiStrings.PC_BACKEND_PHONE,
                        )
                        PcSegmentButton(
                            label = UiStrings.PC_BACKEND_PC,
                            selected = pcDrawer.selected == PcDrawerBackend.PC,
                            onClick = { onSelectPcBackend(PcDrawerBackend.PC) },
                            modifier = Modifier.weight(1f),
                            tagKey = UiStrings.PC_BACKEND_PC,
                        )
                    },
                )
                Spacer(Modifier.height(16.dp))
                if (DRAWER_FOLDERS_ENABLED) Row(Modifier.fillMaxWidth().height(36.dp).padding(start = HomeMetrics.CONTENT_INSET_PT.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (isEnglish) "Folders" else "文件夹", style = type.secondary.copy(color = tokens.colors.textSecondary))
                    Spacer(Modifier.weight(1f))
                    Box {
                        var addMenu by remember { mutableStateOf(false) }
                        IconAction(if (isEnglish) "New folder" else "新建文件夹", PdshIcon.PLUS, enabled = onMutation != null,
                            modifier = Modifier.size(SessionsMetrics.WORKSPACE_MENU_WIDTH_PT.dp).testTag(HomeDrawerTags.CREATE_FOLDER)) { addMenu = true }
                        PdshDropdownMenu(addMenu, { addMenu = false },
                            modifier = Modifier.widthIn(max = 240.dp), properties = PopupProperties(focusable = true, clippingEnabled = true)) {
                            DropdownMenuItem(text = { Text(if (isEnglish) "New folder" else "新建文件夹") }, colors = pdshMenuItemColors(tokens), enabled = onMutation != null,
                                onClick = { addMenu = false; targetId = ""; draft = ""; dialog = "create-folder" })
                        }
                    }
                }
                val drawerFailure = operationFailure ?: facts.failure
                if (drawerFailure != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = SessionsMetrics.rowInset, vertical = 8.dp)
                            .testTag(HomeDrawerTags.FAILURE),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(PdshStrings.localize(drawerFailure, isEnglish), Modifier.weight(1f), style = type.caption.copy(color = tokens.colors.danger))
                        TextButton(
                            onClick = { operationFailure = null; archiveFailureById = emptyMap(); onRetry?.invoke() },
                            enabled = onRetry != null,
                            modifier = Modifier.testTag(HomeDrawerTags.RETRY),
                        ) { Text(if (isEnglish) "Retry" else "重试") }
                    }
                }
                Column(Modifier.padding(horizontal = SessionsMetrics.rowInset), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val folders = stableFolders
                    if (folders == null) {
                        Text(if (isEnglish) "Folder list unknown" else "文件夹列表未知", Modifier.padding(horizontal = HomeMetrics.CONTENT_INSET_PT.dp, vertical = 8.dp), style = type.secondary.copy(color = tokens.colors.textSecondary))
                    } else if (DRAWER_FOLDERS_ENABLED && folders.isEmpty() && stableLoose.isNullOrEmpty()) {
                        Text(if (isEnglish) "No folders yet." else "还没有文件夹。点右上角的 + 新建一个，文件夹用于整理会话；文件仍使用工作区。", Modifier.padding(horizontal = HomeMetrics.CONTENT_INSET_PT.dp, vertical = 8.dp), style = type.secondary.copy(color = tokens.colors.textSubtle))
                    }
                    val defaultFolder = folders?.firstOrNull { it.isDefault }
                    val loose = stableLoose
                    val looseTitle = drawerDefaultFolderTitle(effectiveLanguageId)
                    val emptySessionsLabel = if (isEnglish) "No sessions yet" else "还没有会话"
                    if (folders == null && loose != null && loose.isNotEmpty()) {
                        FolderGroup("__unknown_folder__", looseTitle, loose, state,
                            onOpenSession, canRenameSession = onMutation != null, onArchiveSession, pendingArchiveIds,
                            archiveFailureById, ::archiveSession, canRenameFolder = false, canDeleteFolder = false,
                            onNewSessionInFolder = null,
                            emptyMessage = emptySessionsLabel,
                            onRequestRename = { _, _ -> }, onRequestDelete = { _ -> },
                            onRequestRenameSession = { id, name -> targetId = id; draft = name; dialog = "rename-session" },
                            activeSessionId = facts.activeSessionId, isEnglish = isEnglish)
                    }
                    if (folders != null && defaultFolder == null && loose != null && loose.isNotEmpty()) {
                        FolderGroup("__unassigned__", looseTitle, loose, state,
                            onOpenSession, canRenameSession = onMutation != null, onArchiveSession, pendingArchiveIds,
                            archiveFailureById, ::archiveSession, canRenameFolder = false, canDeleteFolder = false,
                            onNewSessionInFolder = null,
                            emptyMessage = emptySessionsLabel,
                            onRequestRename = { _, _ -> }, onRequestDelete = { _ -> },
                            onRequestRenameSession = { id, name -> targetId = id; draft = name; dialog = "rename-session" },
                            activeSessionId = facts.activeSessionId, isEnglish = isEnglish)
                    }
                    folders.orEmpty().forEach { folder ->
                        // The iOS drawer renders unassigned rows inside a known
                        // default folder, but ownership remains unassigned in the
                        // host store and is not rewritten by this presentation.
                        val sessions = homeDrawerSessionsInHeldOrder(
                            if (folder === defaultFolder || folder.id == defaultFolder?.id) {
                                folder.sessions + (loose ?: emptyList())
                            } else folder.sessions,
                            sessionRank,
                        )
                        val folderIndex = (folders.orEmpty().indexOfFirst { it.id == folder.id } + 1).coerceAtLeast(1)
                        val folderTitle = if (folder.isDefault) {
                            workspaceTitle(folder.title, folderIndex, effectiveLanguageId)
                        } else {
                            folder.title.ifBlank { if (isEnglish) "Folder" else "文件夹" }
                        }
                        FolderGroup(folder.id, folderTitle, sessions, state,
                            onOpenSession, canRenameSession = onMutation != null, onArchiveSession, pendingArchiveIds,
                            archiveFailureById, ::archiveSession,
                            canRenameFolder = DRAWER_FOLDERS_ENABLED && onMutation != null,
                            canDeleteFolder = DRAWER_FOLDERS_ENABLED && onMutation != null && !folder.isDefault,
                            onNewSessionInFolder = onCreateSessionInFolder?.let { { folderId -> createSessionInFolder(folderId) } },
                            emptyMessage = emptySessionsLabel,
                            onRequestRename = { id, name -> targetId = id; draft = name; dialog = "rename-folder" },
                            onRequestDelete = { id -> targetId = id; dialog = "delete-folder" },
                            onRequestRenameSession = { id, name -> targetId = id; draft = name; dialog = "rename-session" },
                            activeSessionId = facts.activeSessionId, isEnglish = isEnglish)
                    }
                }
            }
        }
        }
    }
}

/**
 * Folder management (the 文件夹 title, 新建文件夹, the empty-folder hint, folder
 * rename/delete) is not offered yet, matching iOS `HomeDrawer.foldersEnabled`.
 * Session groups such as 手机工作区 still show.
 */
internal const val DRAWER_FOLDERS_ENABLED: Boolean = false

/** One 13sp reason line, laid out even when there is no reason to show. */
private val DRAWER_NEW_SESSION_REASON_HEIGHT = 20.dp
private const val DRAWER_NEW_SESSION_REASON_FADE_MS = 150

public object HomeDrawerTags {
    public const val PANEL = "home.drawer.panel"
    public const val SCRIM = "home.drawer.scrim"
    public const val NEW_SESSION = "home.drawer.new-session"
    public const val NEW_SESSION_REASON = "home.drawer.new-session.reason"
    public const val CREATE_FOLDER = "home.drawer.create-folder"
    public const val EDITOR = "home.drawer.editor"
    public const val SCROLL = "home.drawer.scroll"
    public const val ARCHIVE_PENDING_PREFIX = "home.drawer.archive.pending."
    public const val ARCHIVE_FAILURE_PREFIX = "home.drawer.archive.failure."
    public const val FAILURE = "home.drawer.failure"
    public const val RETRY = "home.drawer.retry"
    public const val FOLDER_PREFIX = "home.drawer.folder."
    public const val SESSION_PREFIX = "home.drawer.session."
}

private const val DRAWER_FOLDER_SURFACE = "drawerFolder"
private const val DRAWER_SESSION_SURFACE = "drawerSession"

/** `interaction.md` §3 rule 2: the closed folder table only has its unconditional row today. */
private val DRAWER_FOLDER_MENU_STATE: ContextMenuRowState = ContextMenuRowState.of(
    TokenContextMenuWhen.FOLDERS_ENABLED to DRAWER_FOLDERS_ENABLED,
)

/** The action a visible `drawerFolder` row maps to; order/role come from the token table. */
private enum class HomeDrawerFolderMenuAction { NewSession, Rename, Delete }

private fun homeDrawerFolderMenuAction(item: ContextMenuItem): HomeDrawerFolderMenuAction? {
    val token = ContextMenuModel.surface(DRAWER_FOLDER_SURFACE).items.getOrNull(item.order) ?: return null
    return when (token.whenCondition) {
        TokenContextMenuWhen.ALWAYS -> HomeDrawerFolderMenuAction.NewSession
        TokenContextMenuWhen.FOLDERS_ENABLED ->
            if (item.isDestructive) HomeDrawerFolderMenuAction.Delete else HomeDrawerFolderMenuAction.Rename
        else -> null
    }
}

/** The two `drawerSession` rows are both `always`; their frozen contract position is the action key. */
private enum class HomeDrawerSessionMenuAction { Rename, Archive }

private fun homeDrawerSessionMenuAction(item: ContextMenuItem): HomeDrawerSessionMenuAction? {
    val visible = ContextMenuModel.items(DRAWER_SESSION_SURFACE, ContextMenuRowState.unconditional)
    return when (visible.indexOfFirst { it.order == item.order }) {
        0 -> HomeDrawerSessionMenuAction.Rename
        1 -> HomeDrawerSessionMenuAction.Archive
        else -> null
    }
}

/** The shared folder body must not inherit the header's Material ripple (interaction.md §6 rule 5). */
private object NoIndication : Indication

@Composable
private fun FolderGroup(id: String, title: String, sessions: List<HomeDrawerSession>, state: HomeDrawerUiState,
                       onOpen: ((String) -> Unit)?, canRenameSession: Boolean,
                       onArchive: HomeDrawerArchiveAction?, pendingArchiveIds: Set<String>,
                       archiveFailureById: Map<String, String>, onArchiveRequest: (String) -> Unit,
                       canRenameFolder: Boolean, canDeleteFolder: Boolean, emptyMessage: String,
                       onNewSessionInFolder: ((String) -> Unit)?,
                       onRequestRename: (String, String) -> Unit, onRequestDelete: (String) -> Unit,
                       onRequestRenameSession: (String, String) -> Unit, activeSessionId: String?,
                       isEnglish: Boolean = false) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val expanded = id !in state.collapsedFolderIds
    val rowTag = HomeDrawerTags.FOLDER_PREFIX + id
    val rowShape = RoundedCornerShape(SessionsMetrics.DRAWER_CARD_RADIUS_PT.dp)
    val folderInteraction = remember(id) { MutableInteractionSource() }
    val scope = rememberCoroutineScope()
    var changingFold by remember(id) { mutableStateOf(false) }
    val toggle: () -> Unit = {
        if (!changingFold) scope.launch {
            changingFold = true
            state.setCollapsedFolderIds(
                if (expanded) state.collapsedFolderIds + id else state.collapsedFolderIds - id,
            )
            changingFold = false
        }
    }
    CompositionLocalProvider(LocalIndication provides NoIndication) {
        PdshFolderGroup(
            expanded = expanded,
            // The shared context menu owns the header's one tap/long-press
            // target; the disclosure's own header gesture stays inert so a tap
            // cannot toggle twice and a long press cannot open a second target.
            onToggle = {},
            modifier = Modifier.fillMaxWidth(),
            tag = rowTag,
            anchorKey = id,
            header = {
                PdshContextMenu(
                    surfaceId = DRAWER_FOLDER_SURFACE,
                    state = DRAWER_FOLDER_MENU_STATE,
                    onAction = { item ->
                        when (homeDrawerFolderMenuAction(item)) {
                            HomeDrawerFolderMenuAction.NewSession -> onNewSessionInFolder?.invoke(id)
                            HomeDrawerFolderMenuAction.Rename -> if (canRenameFolder) onRequestRename(id, title)
                            HomeDrawerFolderMenuAction.Delete -> if (canDeleteFolder) onRequestDelete(id)
                            null -> Unit
                        }
                    },
                    interactionSource = folderInteraction,
                    modifier = Modifier.fillMaxWidth().height(SessionsMetrics.WORKSPACE_ROW_HEIGHT_PT.dp)
                        .rowPressed(folderInteraction, shape = rowShape)
                        .semantics {
                            contentDescription = if (isEnglish) "$title, ${sessions.size} sessions" else "$title，${sessions.size} 个会话"
                            stateDescription = if (expanded) {
                                if (isEnglish) "Expanded" else "已展开"
                            } else {
                                if (isEnglish) "Collapsed" else "已收起"
                            }
                        }
                        .testTag(rowTag),
                    onClick = toggle,
                ) {
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PdshChevron(
                            expanded = expanded,
                            size = 12.dp,
                            tint = tokens.colors.textPlaceholder,
                            tag = PdshDisclosureTags.chevron(rowTag),
                        )
                        Spacer(Modifier.width(8.dp))
                        PdshIconView(PdshIcon.FOLDER, 20.dp, tokens.colors.textSecondary, null)
                        Spacer(Modifier.width(8.dp))
                        Text(title, style = type.body.copy(color = tokens.colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(8.dp))
                        if (sessions.isNotEmpty()) Text(sessions.size.toString(), style = type.caption.copy(color = tokens.colors.textPlaceholder))
                    }
                }
            },
            body = {
                // The outer list spaces every row 4dp apart; the disclosure
                // body is one unit, so that spacing lives here instead.
                Column(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (sessions.isEmpty()) {
                        Text(
                            emptyMessage,
                            Modifier.padding(start = 50.dp).height(36.dp).wrapContentHeight(Alignment.CenterVertically),
                            style = type.secondary.copy(color = tokens.colors.textSubtle),
                        )
                    }
                    sessions.forEach { session ->
                        val pendingArchive = session.id in pendingArchiveIds
                        val sessionInteraction = remember(session.id) { MutableInteractionSource() }
                        val sessionTag = HomeDrawerTags.SESSION_PREFIX + session.id
                        val sessionShape = RoundedCornerShape(SessionsMetrics.DRAWER_CARD_RADIUS_PT.dp)
                        PdshContextMenu(
                            surfaceId = DRAWER_SESSION_SURFACE,
                            state = ContextMenuRowState.unconditional,
                            onAction = { item ->
                                when (homeDrawerSessionMenuAction(item)) {
                                    HomeDrawerSessionMenuAction.Rename ->
                                        if (canRenameSession) onRequestRenameSession(session.id, session.title.orEmpty())
                                    HomeDrawerSessionMenuAction.Archive ->
                                        if (onArchive != null && !pendingArchive) onArchiveRequest(session.id)
                                    null -> Unit
                                }
                            },
                            interactionSource = sessionInteraction,
                            modifier = Modifier.fillMaxWidth().height(SessionsMetrics.SESSION_ROW_HEIGHT_PT.dp)
                                .background(
                                    if (session.id == activeSessionId) tokens.colors.userBubble else Color.Transparent,
                                    sessionShape,
                                )
                                .rowPressed(sessionInteraction, enabled = onOpen != null, shape = sessionShape)
                                .semantics {
                                    contentDescription = session.title?.takeIf { it.isNotBlank() }?.let { PdshStrings.localize(it, isEnglish) }
                                        ?: if (isEnglish) "New Session" else "新会话"
                                    stateDescription = when {
                                        pendingArchive -> if (isEnglish) "Archiving" else "正在归档"
                                        onOpen == null -> if (isEnglish) "Unavailable" else "不可用"
                                        else -> ""
                                    }
                                }
                                .testTag(sessionTag),
                            onClick = onOpen?.let { open -> { open(session.id) } },
                        ) {
                            Row(
                                Modifier.fillMaxSize().padding(start = 42.dp, end = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val displaySessionTitle = session.title?.takeIf { it.isNotBlank() }?.let { PdshStrings.localize(it, isEnglish) }
                                    ?: if (isEnglish) "New Session" else "新会话"
                                Text(displaySessionTitle, Modifier.weight(1f), style = type.body.copy(color = tokens.colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                // A running spinner and a relative time have different widths;
                                // reserving one trailing slot keeps the title from reflowing
                                // when a row starts or finishes a turn.
                                Box(Modifier.width(64.dp), contentAlignment = Alignment.CenterEnd) {
                                    if (pendingArchive) CircularProgressIndicator(Modifier.size(14.dp).testTag(HomeDrawerTags.ARCHIVE_PENDING_PREFIX + session.id), strokeWidth = 1.5.dp)
                                    else if (session.running) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                                    else session.relativeTime?.let { Text(PdshStrings.localize(it, isEnglish), style = type.caption.copy(color = tokens.colors.textPlaceholder), maxLines = 1) }
                                }
                            }
                        }
                        archiveFailureById[session.id]?.let { reason ->
                            Text(PdshStrings.localize(reason, isEnglish), Modifier.padding(start = 42.dp, end = 12.dp, bottom = 4.dp)
                                .testTag(HomeDrawerTags.ARCHIVE_FAILURE_PREFIX + session.id),
                                style = type.caption.copy(color = tokens.colors.danger))
                        }
                    }
                }
            },
        )
    }
}

/** The reason line fades in and out inside a fixed-height slot; no reason = no node. */
@Composable
private fun NewSessionReasonLine(reason: String?, style: TextStyle) {
    AnimatedVisibility(
        visible = reason != null,
        enter = fadeIn(animationSpec = tween(durationMillis = DRAWER_NEW_SESSION_REASON_FADE_MS)),
        exit = fadeOut(animationSpec = tween(durationMillis = DRAWER_NEW_SESSION_REASON_FADE_MS)),
    ) {
        Text(
            reason.orEmpty(),
            modifier = Modifier.fillMaxWidth().testTag(HomeDrawerTags.NEW_SESSION_REASON),
            style = style,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

@Composable
private fun IconAction(label: String, icon: PdshIcon, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val color = LocalUiTokens.current.colors.textSecondary
    Box(modifier.clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label; if (!enabled) stateDescription = "不可用" }, contentAlignment = Alignment.Center) {
        PdshIconView(icon, 18.dp, color, null)
    }
}
