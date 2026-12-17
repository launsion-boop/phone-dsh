// PR22 home drawer overlay. The host mounts this over ChatPage and owns all writes.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import com.phonedsh.ui.components.pdshDrawerRowSelected
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.window.PopupProperties
import com.phonedsh.ui.i18n.Text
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.SessionsMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.LocalAppLocale
import com.phonedsh.ui.i18n.PdshStrings
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.resolvePdshAppLocale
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
    recessed: Boolean = false,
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

    val renderOverlayContent: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {
        if (toast) {
            LaunchedEffect(toast, operationEpoch) {
                val epoch = operationEpoch
                delay(2200)
                if (isOpen && !dismissedLocally && epoch == operationEpoch) toast = false
            }
            Text(
                pdshText("已归档，可在 我的 › 已归档会话 里找回", "Archived. Find it in Me › Archived sessions"),
                Modifier.align(Alignment.TopCenter)
                    .padding(top = DsSpace.s16).background(tokens.colors.surface, CircleShape).padding(horizontal = DsSpace.s12, vertical = 6.dp),
                style = type.caption.copy(color = tokens.colors.textSecondary),
            )
        }
        if (dialog != null) {
            val editorTitle = when (dialog) {
                "create-folder" -> pdshText("新建文件夹", "New folder")
                "rename-folder" -> pdshText("重命名文件夹", "Rename folder")
                "delete-folder" -> pdshText("删除文件夹？", "Delete folder?")
                else -> pdshText("编辑名称", "Rename")
            }
            val dialogCardShape = RoundedCornerShape(20.dp)
            val dialogBody: @Composable () -> Unit = {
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
                        verticalArrangement = Arrangement.spacedBy(DsSpace.s16),
                    ) {
                        Text(editorTitle, style = type.headline.copy(color = tokens.colors.textPrimary))
                        if (dialog == "delete-folder") {
                            Text(
                                pdshText("里面的会话会留着，只是不再放在这个文件夹里。", "Sessions inside will be kept and moved out of this folder."),
                                style = type.secondary.copy(color = tokens.colors.textSecondary),
                            )
                        } else {
                            TextField(value = draft, onValueChange = { draft = it }, singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag(HomeDrawerTags.EDITOR),
                                label = {
                                    Text(
                                        if (dialog == "rename-session") {
                                            pdshText("会话名称", "Session name")
                                        } else {
                                            pdshText("文件夹名称", "Folder name")
                                        },
                                    )
                                })
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { dialog = null }) { Text(pdshText("取消", "Cancel")) }
                            val confirmEnabled = onMutation != null && (dialog == "delete-folder" || draft.trim().isNotEmpty())
                            val onConfirmDialog: () -> Unit = {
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
                            }
                            when (dialog) {
                                "create-folder" -> TextButton(onClick = onConfirmDialog, enabled = confirmEnabled) { Text(pdshText("创建", "Create")) }
                                "delete-folder" -> TextButton(onClick = onConfirmDialog, enabled = confirmEnabled) { Text(pdshText("删除", "Delete")) }
                                else -> TextButton(onClick = onConfirmDialog, enabled = confirmEnabled) { Text(pdshText("保存", "Save")) }
                            }
                        }
                    }
                }
            }
            if (recessed) {
                com.phonedsh.ui.theme.PdshDialog(onDismissRequest = { dialog = null }) {
                    dialogBody()
                }
            } else {
                dialogBody()
            }
        }
    }

    val renderPanel: @Composable (Modifier, () -> Unit) -> Unit = { panelModifier, dismissDrawer ->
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
            // Left-aligned title (`会话` / `Sessions`), no `<` back button (dshbot-nav-prototype.html, BUG-AND-736).
            // Header geometry (16dp H, 12dp V, 36dp minHeight, 21sp/26sp Bold BasicText, 36dp circle + 18dp icon)
            // matches BotDrawer pixel-for-pixel so Bot | DSH switching produces 0px jump (BUG-AND-752).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = DsSpace.s16, end = DsSpace.s16, top = DsSpace.s12, bottom = DsSpace.s12)
                    .heightIn(min = 36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = pdshText("会话", "Sessions"),
                    style = type.body.copy(
                        fontSize = 21.sp,
                        lineHeight = 26.sp,
                        fontWeight = FontWeight.Bold,
                        color = tokens.colors.textPrimary,
                    ),
                    maxLines = 1,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                val headerBlockedReason = if (pcDrawer.selected == PcDrawerBackend.PC) {
                    pcDrawer.newSessionBlockedReason?.let { PdshStrings.localize(it, isEnglish) }
                } else {
                    drawerNewSessionBlockedReason(effectiveLanguageId, facts.newSessionBlockedReason)
                }
                val headerNewEnabled = onCreateSession != null && headerBlockedReason == null
                val headerNewLabel = drawerNativeText(effectiveLanguageId, UiStrings.NEW_SESSION, UiStrings.DRAWER_NEW_SESSION_EN)
                val headerNewInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .focusRequester(initialFocus)
                        .testTag(HomeDrawerTags.NEW_SESSION)
                        .semantics { contentDescription = headerNewLabel }
                        .clip(CircleShape)
                        .background(
                            if (headerNewEnabled) tokens.colors.surface
                            else tokens.colors.surface.copy(alpha = 0.55f),
                            CircleShape,
                        )
                        .border(0.5.dp, tokens.colors.borderList, CircleShape)
                        .pillPressed(headerNewInteraction, headerNewEnabled)
                        .clickable(
                            interactionSource = headerNewInteraction,
                            indication = null,
                            enabled = headerNewEnabled,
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
                    PdshIconView(
                        PdshIcon.PLUS,
                        18.dp,
                        if (headerNewEnabled) tokens.colors.textPrimary else tokens.colors.textPlaceholder,
                        null,
                    )
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(state.scrollState)
                    .testTag(HomeDrawerTags.SCROLL)
                    .padding(
                        top = DsSpace.s4,
                        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 24.dp,
                    ),
            ) {
                val blockedReason = if (pcDrawer.selected == PcDrawerBackend.PC) {
                    pcDrawer.newSessionBlockedReason?.let { PdshStrings.localize(it, isEnglish) }
                } else {
                    drawerNewSessionBlockedReason(effectiveLanguageId, facts.newSessionBlockedReason)
                }
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = DsSpace.s16).height(DRAWER_NEW_SESSION_REASON_HEIGHT),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    NewSessionReasonLine(
                        reason = blockedReason,
                        style = type.caption.copy(fontSize = 13.sp, color = tokens.colors.textSecondary),
                    )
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
                        val segmentShape = RoundedCornerShape(percent = 50)
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(34.dp)) {
                            val halfWidth = maxWidth / 2
                            val indicatorOffsetState = animateDpAsState(
                                targetValue = if (pcDrawer.selected == PcDrawerBackend.PHONE) 0.dp else halfWidth,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = 700f,
                                ),
                                label = "homeDrawerPcSegmentIndicator",
                            )
                            Box(
                                modifier = Modifier
                                    .width(halfWidth)
                                    .fillMaxHeight()
                                    .graphicsLayer {
                                        translationX = indicatorOffsetState.value.toPx()
                                    }
                                    .clip(segmentShape)
                                    .background(tokens.colors.surface, segmentShape)
                                    .border(0.5.dp, tokens.colors.borderList, segmentShape),
                            )
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val phoneSelected = pcDrawer.selected == PcDrawerBackend.PHONE
                                val pcSelected = pcDrawer.selected == PcDrawerBackend.PC
                                val phoneInteraction = remember { MutableInteractionSource() }
                                val pcInteraction = remember { MutableInteractionSource() }
                                val selectedDesc = pdshText("已选择", "Selected")
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(segmentShape)
                                        .pillPressed(phoneInteraction)
                                        .clickable(
                                            interactionSource = phoneInteraction,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = { onSelectPcBackend(PcDrawerBackend.PHONE) },
                                        )
                                        .testTag(PcDrawerTags.BACKEND_PREFIX + UiStrings.PC_BACKEND_PHONE)
                                        .semantics { stateDescription = if (phoneSelected) selectedDesc else "" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = UiStrings.settingsNativeText(effectiveLanguageId, UiStrings.PC_BACKEND_PHONE, "Phone"),
                                        style = type.homeBody.copy(
                                            fontSize = 15.sp,
                                            fontWeight = if (phoneSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (phoneSelected) tokens.colors.textPrimary else tokens.colors.textSecondary,
                                        ),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(segmentShape)
                                        .pillPressed(pcInteraction)
                                        .clickable(
                                            interactionSource = pcInteraction,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = { onSelectPcBackend(PcDrawerBackend.PC) },
                                        )
                                        .testTag(PcDrawerTags.BACKEND_PREFIX + UiStrings.PC_BACKEND_PC)
                                        .semantics { stateDescription = if (pcSelected) selectedDesc else "" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = pdshLocalize(UiStrings.PC_BACKEND_PC),
                                        style = type.homeBody.copy(
                                            fontSize = 15.sp,
                                            fontWeight = if (pcSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (pcSelected) tokens.colors.textPrimary else tokens.colors.textSecondary,
                                        ),
                                    )
                                }
                            }
                        }
                    },
                )
                Spacer(Modifier.height(DsSpace.s16))
                if (DRAWER_FOLDERS_ENABLED) Row(Modifier.fillMaxWidth().height(36.dp).padding(start = HomeMetrics.CONTENT_INSET_PT.dp, end = DsSpace.s12), verticalAlignment = Alignment.CenterVertically) {
                    Text(pdshText("文件夹", "Folders"), style = type.secondary.copy(color = tokens.colors.textSecondary))
                    Spacer(Modifier.weight(1f))
                    Box {
                        var addMenu by remember { mutableStateOf(false) }
                        IconAction(UiStrings.settingsNativeText(effectiveLanguageId, "新建文件夹", "New folder"), PdshIcon.PLUS, enabled = onMutation != null,
                            modifier = Modifier.size(SessionsMetrics.WORKSPACE_MENU_WIDTH_PT.dp).testTag(HomeDrawerTags.CREATE_FOLDER)) { addMenu = true }
                        PdshDropdownMenu(addMenu, { addMenu = false },
                            modifier = Modifier.widthIn(max = 240.dp), properties = PopupProperties(focusable = true, clippingEnabled = true)) {
                            DropdownMenuItem(text = { Text(UiStrings.settingsNativeText(effectiveLanguageId, "新建文件夹", "New folder")) }, colors = pdshMenuItemColors(tokens), enabled = onMutation != null,
                                onClick = { addMenu = false; targetId = ""; draft = ""; dialog = "create-folder" })
                        }
                    }
                }
                val drawerFailure = operationFailure ?: facts.failure
                if (drawerFailure != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = SessionsMetrics.rowInset, vertical = DsSpace.s8)
                            .testTag(HomeDrawerTags.FAILURE),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(PdshStrings.localize(drawerFailure, isEnglish), Modifier.weight(1f), style = type.caption.copy(color = tokens.colors.danger))
                        TextButton(
                            onClick = { operationFailure = null; archiveFailureById = emptyMap(); onRetry?.invoke() },
                            enabled = onRetry != null,
                            modifier = Modifier.testTag(HomeDrawerTags.RETRY),
                        ) { Text(UiStrings.settingsNativeText(effectiveLanguageId, "重试", "Retry")) }
                    }
                }
                Column(Modifier.padding(horizontal = SessionsMetrics.rowInset), verticalArrangement = Arrangement.spacedBy(com.phonedsh.ui.components.DsDrawerRow.rowGap)) {
                    val folders = stableFolders
                    if (folders == null) {
                        Text(pdshText("文件夹列表未知", "Folder list unknown"), Modifier.padding(horizontal = HomeMetrics.CONTENT_INSET_PT.dp, vertical = DsSpace.s8), style = type.secondary.copy(color = tokens.colors.textSecondary))
                    } else if (DRAWER_FOLDERS_ENABLED && folders.isEmpty() && stableLoose.isNullOrEmpty()) {
                        Text(pdshText("还没有文件夹。点右上角的 + 新建一个，文件夹用于整理会话；文件仍使用工作区。", "No folders yet."), Modifier.padding(horizontal = HomeMetrics.CONTENT_INSET_PT.dp, vertical = DsSpace.s8), style = type.secondary.copy(color = tokens.colors.textSubtle))
                    }
                    val defaultFolder = folders?.firstOrNull { it.isDefault }
                    val loose = stableLoose
                    val looseTitle = drawerDefaultFolderTitle(effectiveLanguageId)
                    val emptySessionsLabel = pdshText("还没有会话", "No sessions yet")
                    val fallbackFolderTitle = pdshText("文件夹", "Folder")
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
                        key(folder.id) {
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
                                folder.title.ifBlank { fallbackFolderTitle }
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

    val currentAppLocale = LocalAppLocale.current
    val drawerLocale = remember(facts.languageId, currentAppLocale) {
        if (facts.languageId != null) resolvePdshAppLocale(facts.languageId) else currentAppLocale
    }
    CompositionLocalProvider(LocalUiTokens provides tokens, LocalAppLocale provides drawerLocale) {
        if (recessed) {
            LaunchedEffect(isOpen) {
                if (isOpen) {
                    operationEpoch++
                    dismissedLocally = false
                    keyboardController?.hide()
                }
            }
            Box(modifier = modifier.fillMaxSize()) {
                renderPanel(Modifier.fillMaxSize(), onClose)
                PdshModalOverlaySlot(visible = dialog != null || toast) {
                    renderOverlayContent()
                }
            }
        } else {
            PdshSlideDrawerOverlay(
                isOpen = isOpen,
                onClose = onClose,
                paneTitle = pdshText("会话抽屉", "Session drawer"),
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
                overlayContent = { _ -> renderOverlayContent() },
            ) { panelModifier, _, dismissDrawer ->
                renderPanel(panelModifier, dismissDrawer)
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
    public const val CLOSE = "home.drawer.close"
    public const val ME_FOOTER = "home.drawer.me.footer"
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
                        Modifier.fillMaxSize().padding(horizontal = DsSpace.s12),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PdshChevron(
                            expanded = expanded,
                            size = DsSpace.s12,
                            tint = tokens.colors.textPlaceholder,
                            tag = PdshDisclosureTags.chevron(rowTag),
                        )
                        Spacer(Modifier.width(DsSpace.s8))
                        PdshIconView(PdshIcon.FOLDER, 20.dp, tokens.colors.textSecondary, null)
                        Spacer(Modifier.width(DsSpace.s8))
                        Text(title, style = type.body.copy(color = tokens.colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(DsSpace.s8))
                        if (sessions.isNotEmpty()) Text(sessions.size.toString(), style = type.caption.copy(color = tokens.colors.textPlaceholder))
                    }
                }
            },
            body = {
                // The outer list spaces every row 4dp apart; the disclosure
                // body is one unit, so that spacing lives here instead.
                Column(
                    Modifier.fillMaxWidth().padding(top = DsSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(com.phonedsh.ui.components.DsDrawerRow.rowGap),
                ) {
                    if (sessions.isEmpty()) {
                        Text(
                            emptyMessage,
                            Modifier.padding(start = 50.dp).height(36.dp).wrapContentHeight(Alignment.CenterVertically),
                            style = type.secondary.copy(color = tokens.colors.textSubtle),
                        )
                    }
                    sessions.forEach { session ->
                        key(session.id) {
                            val pendingArchive = session.id in pendingArchiveIds
                            val sessionInteraction = remember(session.id) { MutableInteractionSource() }
                            val sessionTag = HomeDrawerTags.SESSION_PREFIX + session.id
                            val sessionShape = com.phonedsh.ui.components.DsDrawerRow.shape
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
                                    .pdshDrawerRowSelected(session.id == activeSessionId)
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
                                    Modifier.fillMaxSize().padding(start = 42.dp, end = DsSpace.s12),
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
                                Text(PdshStrings.localize(reason, isEnglish), Modifier.padding(start = 42.dp, end = DsSpace.s12, bottom = DsSpace.s4)
                                    .testTag(HomeDrawerTags.ARCHIVE_FAILURE_PREFIX + session.id),
                                    style = type.caption.copy(color = tokens.colors.danger))
                            }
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
