// SPDX-License-Identifier: MIT
// Bot information: the avatar/name header, the name editor, the appearance
// entry, the device section and the four data destinations, plus the local
// navigation into each sub-page.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/Bot/BotInfoPage.swift` and
// `spec/ui/v1/pages/bot-info.md`. The load states and every value are K3's
// (`BotInfoModelState`); this page only draws them and reports `BotInfoIntent`.
// Sub-pages are pushed inside this page's own route state, exactly where iOS
// uses `NavigationStack`/`navigationDestination`; no global `PdshRoute` is
// added (the nav files belong to lane K5a).
package com.phonedsh.ui.bot.page.info

import androidx.compose.foundation.Image
import com.phonedsh.ui.i18n.localizedDescription
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.page.appearance.BotAppearancePicker
import com.phonedsh.ui.bot.state.BotAppearanceIntent
import com.phonedsh.ui.bot.state.BotInfoIntent
import com.phonedsh.ui.bot.state.BotInfoLoadState
import com.phonedsh.ui.bot.state.BotInfoModelState
import com.phonedsh.ui.bot.state.BotInfoSection
import com.phonedsh.ui.bot.state.BotNameValidation
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.page.PageFrame
import com.phonedsh.ui.page.SessionSectionLabel
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.PdshDialog

/** The info flow's local route; the global nav files are lane K5a's. */
internal enum class BotInfoRoute { ROOT, MEMORY, ROUTINES, APPROVALS, GRANTS }

/**
 * True in Debug builds: shows developer-only sections on Bot 信息 (the 小智 Link
 * console), as iOS does under `#if DEBUG`. The app provides it from BuildConfig.
 */
public val LocalBotInfoDebugTools: androidx.compose.runtime.ProvidableCompositionLocal<Boolean> =
    androidx.compose.runtime.staticCompositionLocalOf { false }

/**
 * Single-device hardware connection summary rendered inside a hardware-bound Bot's
 * Info page (1 Bot <-> 1 hardware unit; the offline CTA is always "重新连接", no scanning copy).
 */
@androidx.compose.runtime.Immutable
public data class BotHardwareConnectionInfo(
    public val hardwareLabel: String,
    public val deviceKey: String,
    public val online: Boolean,
    public val reconnecting: Boolean = false,
    public val errorMessage: String? = null,
    public val detailSummary: String = "",
    public val onReconnect: (() -> Unit)? = null,
)

/**
 * Bot 信息.
 *
 * @param state the one load result plus the three independent section states.
 * @param appearance the Bot's current appearance (the header fish and the picker
 *   both read it; selecting saves through [onAppearanceIntent]).
 * @param isMainBot draws the crown on the header fish.
 * @param onIntent one info write (`BotInfoDriver` vocabulary).
 * @param fish the host fish renderer.
 * @param onAppearanceIntent one appearance write; kept separate because the
 *   picker's frozen vocabulary is `BotAppearanceIntent`, not `BotInfoIntent`.
 * @param botDescription the profile description; empty renders the baseline
 *   default line.
 * @param initialSection pushes one data section immediately (a Bot-page menu
 *   entry or a routine deep link).
 * @param highlightRoutineID marks and scrolls to one routine row.
 * @param onBack the root back action; a null value keeps the page a root.
 * @param onDelete the full deletion cascade; null hides the 危险操作 section.
 * @param now the explicit clock for every date rendering.
 */
@Composable
public fun BotInfoPage(
    state: BotInfoModelState,
    appearance: BotFishAppearance,
    isMainBot: Boolean,
    onIntent: (BotInfoIntent) -> Unit,
    fish: BotFishSlot,
    modifier: Modifier = Modifier,
    onAppearanceIntent: (BotAppearanceIntent) -> Unit = {},
    botDescription: String = "",
    initialSection: BotInfoSection? = null,
    highlightRoutineID: String? = null,
    onBack: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    now: Long = System.currentTimeMillis(),
    profileName: String = "",
    botId: String = "",
    backLevel: com.phonedsh.ui.nav.PdshBackLevel? = null,
    /** Hardware connection card for a hardware-bound Bot (1 Bot <-> 1 device). */
    hardwareConnection: BotHardwareConnectionInfo? = null,
    /** Opens the TV motion remote for a bound Android TV Bot. */
    onOpenTvMotionController: (() -> Unit)? = null,
) {
    var route by remember(initialSection) {
        mutableStateOf(initialSection?.toRoute() ?: BotInfoRoute.ROOT)
    }
    com.phonedsh.ui.nav.RouteBackLevel(backLevel, enabled = route != BotInfoRoute.ROOT) { route = BotInfoRoute.ROOT }
    // Every presentation re-reads the host (spec bot-info); there is no 刷新 control.
    androidx.compose.runtime.LaunchedEffect(profileName) { onIntent(BotInfoIntent.Load) }

    when (route) {
        BotInfoRoute.ROOT -> BotInfoRoot(
            state = state,
            appearance = appearance,
            isMainBot = isMainBot,
            botDescription = botDescription,
            profileName = profileName,
            botId = botId,
            onIntent = onIntent,
            onAppearanceIntent = onAppearanceIntent,
            fish = fish,
            onBack = onBack,
            onDelete = onDelete,
            now = now,
            onOpen = { route = it },
            modifier = modifier,
            hardwareConnection = hardwareConnection,
            onOpenTvMotionController = onOpenTvMotionController,
        )

        BotInfoRoute.MEMORY -> BotInfoMemoryPage(
            state = state,
            onIntent = onIntent,
            onBack = { route = BotInfoRoute.ROOT },
            modifier = modifier,
            now = now,
        )

        BotInfoRoute.ROUTINES -> BotInfoRoutinesPage(
            state = state,
            onIntent = onIntent,
            onBack = { route = BotInfoRoute.ROOT },
            highlightRoutineID = highlightRoutineID,
            modifier = modifier,
            now = now,
        )

        BotInfoRoute.APPROVALS -> BotInfoApprovalsPage(
            state = state,
            onIntent = onIntent,
            onBack = { route = BotInfoRoute.ROOT },
            modifier = modifier,
            now = now,
        )

        BotInfoRoute.GRANTS -> BotInfoGrantsPage(
            state = state,
            onIntent = onIntent,
            onBack = { route = BotInfoRoute.ROOT },
            modifier = modifier,
            now = now,
        )
    }
}

@Composable
private fun BotInfoRoot(
    state: BotInfoModelState,
    appearance: BotFishAppearance,
    isMainBot: Boolean,
    botDescription: String,
    profileName: String,
    botId: String,
    onIntent: (BotInfoIntent) -> Unit,
    onAppearanceIntent: (BotAppearanceIntent) -> Unit,
    fish: BotFishSlot,
    onBack: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    now: Long,
    onOpen: (BotInfoRoute) -> Unit,
    modifier: Modifier,
    hardwareConnection: BotHardwareConnectionInfo? = null,
    onOpenTvMotionController: (() -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val botName = state.snapshot?.botName ?: profileName
    var draftName by remember(botName) { mutableStateOf(botName) }
    var renameError by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val trimmedDraft = BotNameValidation.trimmed(draftName)
    val nameChanged = trimmedDraft.isNotEmpty() && trimmedDraft != botName
    val hardwareAvatar = if (botId.isNotEmpty()) {
        com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(botId, botName)
    } else {
        null
    }
    val isHardwareBot = hardwareAvatar != null
    // Return or ✓ saves; an unchanged name just closes the field (iOS #305).
    val saveName = {
        if (!nameChanged) {
            renameError = null
            draftName = botName
            editingName = false
        } else {
            val problem = BotNameValidation.problem(draftName)
            if (problem != null) {
                renameError = problem
            } else {
                renameError = null
                editingName = false
                onIntent(BotInfoIntent.Rename(BotNameValidation.trimmed(draftName)))
            }
        }
    }
    // Leaving the page (完成, back, a sub-route) keeps a valid name that is
    // still being edited instead of silently dropping it (iOS twin).
    val commitPendingName by rememberUpdatedState {
        if (editingName && nameChanged && BotNameValidation.problem(draftName) == null) {
            onIntent(BotInfoIntent.Rename(BotNameValidation.trimmed(draftName)))
        }
    }
    DisposableEffect(Unit) { onDispose { commitPendingName() } }
    val showDebugTools = LocalBotInfoDebugTools.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    Column(modifier.fillMaxSize().background(tokens.colors.page).testTag(BotInfoTags.ROOT)) {
        com.phonedsh.ui.surface.SettingsNavBar(
            title = BotInfoCopy.TITLE,
            trailing = {
                if (onBack != null) com.phonedsh.ui.surface.SettingsNavAction(text = BotInfoCopy.DONE, onClick = onBack)
            },
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(BotInfoTags.LIST),
            contentPadding = PaddingValues(
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.HEADER_GAP),
        ) {
            item(key = "header") {
                BotInfoHeader(
                    botId = botId,
                    botName = botName,
                    appearance = appearance,
                    isMainBot = isMainBot,
                    fish = fish,
                    editing = editingName,
                    draft = draftName,
                    onDraftChange = {
                        renameError = null
                        draftName = BotNameValidation.capped(it)
                    },
                    onStartEdit = {
                        draftName = botName
                        renameError = null
                        editingName = true
                    },
                    onSave = saveName,
                    renameError = renameError,
                )
            }
            if (!isHardwareBot) {
                item(key = "appearance") {
                    com.phonedsh.ui.surface.SettingsGroupCard(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = BotInfoMetrics.APPEARANCE_PADDING_V)
                            .testTag(BotInfoTags.APPEARANCE),
                    ) {
                        BotAppearancePicker(
                            appearance = appearance,
                            onIntent = onAppearanceIntent,
                            fish = fish,
                            isMainBot = isMainBot,
                            showsPreview = false,
                        )
                    }
                }
            }
            // 设备: the one shared device row (spec bot-info §设备区); the TV remote
            // is a long-press action, never a second card.
            if (hardwareConnection != null || onOpenTvMotionController != null) {
                item(key = "device") {
                    BotInfoDeviceSection(
                        info = hardwareConnection,
                        avatar = hardwareAvatar,
                        onOpenTvMotionController = onOpenTvMotionController,
                    )
                }
            }
            // Developer console: Debug builds only, as on iOS.
            if (showDebugTools && isHardwareBot &&
                hardwareAvatar?.brand == com.phonedsh.ui.icon.HardwareAvatarBrand.XIAOZHI_LINK
            ) {
                item(key = "xiaozhiLinkConsole") {
                    BotInfoXiaoZhiLinkConsoleSection(botId = botId)
                }
            }
            // Records appear only when they hold something (or failed to read).
            if (botInfoHasRecords(state)) {
                item(key = "data") {
                    BotInfoRecordsSection(state = state, onIntent = onIntent, onOpen = onOpen, now = now)
                }
            }
            state.actionError?.let { message ->
                item(key = "error") {
                    SessionSectionLabel(BotInfoCopy.DANGER_SECTION)
                    BasicText(
                        text = message,
                        style = type.secondary.copy(color = tokens.colors.danger),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = tokens.geometry.pageOuterMarginH)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                            .testTag(BotInfoTags.ERROR),
                    )
                }
            }
            if (onDelete != null) {
                item(key = "delete") {
                    // The last row: centered red text, no card (spec bot-info §删除 Bot).
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button, onClick = { confirmDelete = true })
                            .testTag(BotInfoTags.DELETE),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = BotInfoCopy.DELETE_BOT,
                            style = type.homeBody.copy(color = tokens.colors.danger, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete && onDelete != null) {
        BotInfoConfirmDialog(
            title = BotInfoCopy.DELETE_TITLE,
            message = BotUiStrings.DRAWER_DELETE_CONFIRM,
            confirmLabel = BotInfoCopy.DELETE_CONFIRM,
            confirmTag = BotInfoTags.DELETE_CONFIRM,
            cancelTag = BotInfoTags.DELETE_CANCEL,
            messageTag = BotInfoTags.DELETE_MESSAGE,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
        )
    }
}

@Composable
private fun BotInfoHeader(
    botId: String,
    botName: String,
    appearance: BotFishAppearance,
    isMainBot: Boolean,
    fish: BotFishSlot,
    editing: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onSave: () -> Unit,
    renameError: String?,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    val hardwareAvatar = if (botId.isNotEmpty()) {
        com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(botId, botName)
    } else {
        null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = BotInfoMetrics.HEADER_PADDING_V * 4, bottom = BotInfoMetrics.HEADER_PADDING_V * 2)
            .testTag(BotInfoTags.HEADER),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.HEADER_GAP),
    ) {
        if (hardwareAvatar != null) {
            com.phonedsh.ui.icon.HardwareAvatar(
                spec = hardwareAvatar,
                size = 80.dp,
                circular = true,
                modifier = Modifier.testTag(BotInfoTags.HEADER_FISH),
            )
        } else {
            fish(
                BotFishLifecycle.IDLE,
                appearance,
                isMainBot,
                80.dp,
                true,
                Modifier.testTag(BotInfoTags.HEADER_FISH),
            )
        }
        if (editing) {
            val focus = remember { androidx.compose.ui.focus.FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = BotInfoMetrics.NAME_EDIT_PADDING_H),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.NAME_EDIT_GAP),
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    singleLine = true,
                    textStyle = type.homeBody.copy(
                        fontSize = BotInfoMetrics.NAME_EDIT_SIZE,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.colors.textPrimary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    ),
                    cursorBrush = SolidColor(tokens.colors.primaryButton),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onSave() }),
                    modifier = Modifier
                        .weight(1f)
                        .height(BotInfoMetrics.NAME_EDIT_HEIGHT)
                        .clip(RoundedCornerShape(BotInfoMetrics.NAME_EDIT_RADIUS))
                        .background(tokens.colors.surface)
                        .focusRequester(focus)
                        .localizedDescription(BotInfoCopy.NAME_PLACEHOLDER)
                        .testTag(BotInfoTags.NAME),
                    decorationBox = { inner ->
                        Box(
                            Modifier.fillMaxSize().padding(horizontal = BotInfoMetrics.NAME_EDIT_INNER_H),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (draft.isEmpty()) {
                                BasicText(
                                    text = BotInfoCopy.NAME_PLACEHOLDER,
                                    style = type.homeBody.copy(
                                        fontSize = BotInfoMetrics.NAME_EDIT_SIZE,
                                        color = tokens.colors.textPlaceholder,
                                    ),
                                )
                            }
                            inner()
                        }
                    },
                )
                Box(
                    Modifier
                        .size(BotInfoMetrics.NAME_SAVE_SIZE)
                        .clip(CircleShape)
                        .background(tokens.colors.primaryButton, CircleShape)
                        .clickable(role = Role.Button, onClick = onSave)
                        .localizedDescription(BotInfoCopy.SAVE_NAME)
                        .testTag(BotInfoTags.RENAME),
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(PdshIcon.CHECK, BotInfoMetrics.NAME_ICON_SIZE, tokens.colors.primaryButtonInk, null)
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.NAME_PENCIL_GAP),
            ) {
                BasicText(
                    text = botName,
                    style = type.headline.copy(
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = tokens.colors.textPrimary,
                    ),
                    modifier = Modifier.widthIn(max = BotInfoMetrics.NAME_MAX_WIDTH).semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isMainBot) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(tokens.colors.userBubble)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = if (isEnglish) "Main Bot" else "主 Bot",
                            style = type.caption.copy(
                                fontWeight = FontWeight.Medium,
                                color = tokens.colors.textSecondary,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    Modifier
                        .size(BotInfoMetrics.NAME_PENCIL_TARGET)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onStartEdit)
                        .semantics { contentDescription = if (isEnglish) "Rename" else "修改名称" }
                        .testTag(BotInfoTags.NAME_EDIT),
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(PdshIcon.PENCIL, BotInfoMetrics.NAME_ICON_SIZE, tokens.colors.textSecondary, null)
                }
            }
        }
        if (renameError != null) {
            BasicText(
                text = renameError,
                style = type.caption.copy(color = tokens.colors.danger),
                modifier = Modifier
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(BotInfoTags.RENAME_ERROR),
            )
        }
    }
}

private fun BotInfoLoadState.showsRecords(count: Int): Boolean = when (this) {
    BotInfoLoadState.Loaded -> count > 0
    is BotInfoLoadState.Failed -> true
    BotInfoLoadState.Loading -> false
}

private fun BotInfoModelState.standingGrants() = snapshot?.grants.orEmpty().filter { it.scope != "once" }

private fun botInfoHasRecords(state: BotInfoModelState): Boolean {
    val snapshot = state.snapshot
    return state.memoryState.showsRecords(snapshot?.memories?.size ?: 0) ||
        state.routinesState.showsRecords(snapshot?.routines?.size ?: 0) ||
        state.approvalsState.showsRecords(snapshot?.approvals?.size ?: 0) ||
        // iOS reads grants under the approvals load state as well.
        state.approvalsState.showsRecords(state.standingGrants().size)
}

/**
 * 记忆 keeps its own page (documents with versions); 例行任务, 审批记录 and 常设授权
 * open in place (iOS #305). The full sub-pages stay for deep links and for a
 * routine that needs a decision.
 */
@Composable
private fun BotInfoRecordsSection(
    state: BotInfoModelState,
    onIntent: (BotInfoIntent) -> Unit,
    onOpen: (BotInfoRoute) -> Unit,
    now: Long,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    val memories = state.snapshot?.memories.orEmpty()
    val routines = state.snapshot?.routines.orEmpty()
    val approvals = state.snapshot?.approvals.orEmpty()
    val grants = state.standingGrants()
    var routinesOpen by remember { mutableStateOf(false) }
    var approvalsOpen by remember { mutableStateOf(false) }
    var grantsOpen by remember { mutableStateOf(false) }
    var showAllApprovals by remember { mutableStateOf(false) }
    val rowPadding = Modifier.padding(
        start = tokens.geometry.pageOuterMarginH + BotInfoMetrics.ENTRY_ICON + BotInfoMetrics.ENTRY_GAP,
        end = tokens.geometry.pageOuterMarginH,
        top = BotInfoMetrics.INLINE_ROW_PADDING_V,
        bottom = BotInfoMetrics.INLINE_ROW_PADDING_V,
    )
    val titleStyle = type.homeBody.copy(
        fontSize = BotInfoMetrics.INLINE_TITLE_SIZE,
        fontWeight = FontWeight.Medium,
        color = tokens.colors.textPrimary,
    )
    val detailStyle = type.caption.copy(fontSize = BotInfoMetrics.CAPTION_SIZE, color = tokens.colors.textTertiary)
    SettingsGroupCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            if (state.memoryState.showsRecords(memories.size)) {
                BotInfoEntryRow(
                    title = BotInfoCopy.DATA_MEMORY,
                    icon = BotInfoEntryIcon.BRAIN,
                    section = "memory",
                    loadState = state.memoryState,
                    count = memories.size,
                    tag = BotInfoTags.DATA_MEMORY,
                    onClick = { onOpen(BotInfoRoute.MEMORY) },
                )
            }
            if (state.routinesState.showsRecords(routines.size)) {
                BotInfoEntryRow(
                    title = BotInfoCopy.DATA_ROUTINES,
                    icon = BotInfoEntryIcon.REPEAT,
                    section = "routines",
                    loadState = state.routinesState,
                    count = routines.size,
                    tag = BotInfoTags.DATA_ROUTINES,
                    expanded = routinesOpen,
                    onClick = { routinesOpen = !routinesOpen },
                )
                if (routinesOpen && state.routinesState == BotInfoLoadState.Loaded) {
                    routines.forEach { routine ->
                        Row(
                            rowPadding.fillMaxWidth().testTag(BotInfoTags.inlineRoutine(routine.id)),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.ENTRY_GAP),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.INLINE_LINE_GAP)) {
                                BasicText(routine.title, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                BasicText(
                                    text = routine.nextDue?.let {
                                        "${routine.schedule} · " + (if (isEnglish) "next " else "下次 ") + BotInfoFormat.dateTime(it, now)
                                    } ?: routine.schedule,
                                    style = detailStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (routine.runStatus == "needs-reconciliation") {
                                BasicText(
                                    text = if (isEnglish) "Needs action" else "需要处理",
                                    style = type.secondary.copy(fontWeight = FontWeight.SemiBold, color = BotInfoMetrics.OFFLINE_DOT),
                                    modifier = Modifier
                                        .clickable(role = Role.Button) { onOpen(BotInfoRoute.ROUTINES) }
                                        .testTag(BotInfoTags.inlineRoutineResolve(routine.id)),
                                )
                            } else {
                                Switch(
                                    checked = routine.enabled,
                                    onCheckedChange = { onIntent(BotInfoIntent.SetRoutineEnabled(routine.id, it)) },
                                    modifier = Modifier
                                        .semantics { contentDescription = routine.title }
                                        .testTag(BotInfoTags.inlineRoutineToggle(routine.id)),
                                )
                            }
                        }
                    }
                }
            }
            if (state.approvalsState.showsRecords(approvals.size)) {
                BotInfoEntryRow(
                    title = BotInfoCopy.DATA_APPROVALS,
                    icon = BotInfoEntryIcon.CHECKMARK_SHIELD,
                    section = "approvals",
                    loadState = state.approvalsState,
                    count = approvals.size,
                    tag = BotInfoTags.DATA_APPROVALS,
                    expanded = approvalsOpen,
                    onClick = { approvalsOpen = !approvalsOpen },
                )
                if (approvalsOpen && state.approvalsState == BotInfoLoadState.Loaded) {
                    val shown = if (showAllApprovals) approvals else approvals.take(BotInfoMetrics.INLINE_APPROVALS)
                    shown.forEach { record ->
                        Column(
                            rowPadding.fillMaxWidth().testTag(BotInfoTags.inlineApproval(record.id)),
                            verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.INLINE_LINE_GAP),
                        ) {
                            BasicText(
                                record.parameterSummary,
                                style = titleStyle.copy(fontWeight = FontWeight.Normal),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            BasicText(
                                "${BotInfoFormat.approvalDecision(record.decision)} · ${BotInfoFormat.dateTime(record.decidedAt, now)}",
                                style = detailStyle,
                            )
                        }
                    }
                    if (approvals.size > BotInfoMetrics.INLINE_APPROVALS && !showAllApprovals) {
                        BasicText(
                            text = if (isEnglish) "Show all ${approvals.size}" else "显示全部 ${approvals.size} 条",
                            style = type.secondary.copy(fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                            modifier = rowPadding
                                .clickable(role = Role.Button) { showAllApprovals = true }
                                .testTag(BotInfoTags.INLINE_APPROVALS_ALL),
                        )
                    }
                }
            }
            if (state.approvalsState.showsRecords(grants.size)) {
                BotInfoEntryRow(
                    title = BotInfoCopy.DATA_GRANTS,
                    icon = BotInfoEntryIcon.KEY,
                    section = "grants",
                    loadState = state.approvalsState,
                    count = grants.size,
                    tag = BotInfoTags.DATA_GRANTS,
                    expanded = grantsOpen,
                    onClick = { grantsOpen = !grantsOpen },
                )
                if (grantsOpen && state.approvalsState == BotInfoLoadState.Loaded) {
                    grants.forEach { grant ->
                        Row(
                            rowPadding.fillMaxWidth().testTag(BotInfoTags.inlineGrant(grant.id)),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.ENTRY_GAP),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.INLINE_LINE_GAP)) {
                                BasicText(BotInfoFormat.grantOperationTitle(grant.operation), style = titleStyle)
                                BasicText(
                                    "${BotInfoFormat.grantScope(grant.scope)} · " +
                                        BotInfoFormat.grantResourceSummary(grant.resource, grant.operation),
                                    style = detailStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicText(
                                text = BotInfoCopy.GRANT_REVOKE,
                                style = type.secondary.copy(fontWeight = FontWeight.SemiBold, color = tokens.colors.danger),
                                modifier = Modifier
                                    .clickable(role = Role.Button) { onIntent(BotInfoIntent.RevokeGrant(grant.id)) }
                                    .testTag(BotInfoTags.inlineGrantRevoke(grant.id)),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The four data-section icons matching iOS `BotInfoPage.swift:704-719`
 * (`brain`, `repeat`, `checkmark.shield`, `key`).
 */
internal enum class BotInfoEntryIcon(val sfSymbol: String) {
    BRAIN("brain"),
    REPEAT("repeat"),
    CHECKMARK_SHIELD("checkmark.shield"),
    KEY("key"),
}

internal fun botInfoEntryIconVector(icon: BotInfoEntryIcon, tint: Color): ImageVector {
    val paths = when (icon) {
        BotInfoEntryIcon.BRAIN -> listOf(
            "M9.5 4.5C7.6 4.5 6.2 5.8 6 7.5C4.5 8 3.5 9.4 3.5 11C3.5 12.2 4 13.2 4.8 13.9C4.3 14.7 4.2 15.8 4.7 16.8C5.3 18.1 6.7 19 8.3 19C9.8 19 11 18 11.4 16.6V6.4C11.1 5.3 10.4 4.5 9.5 4.5Z",
            "M14.5 4.5C16.4 4.5 17.8 5.8 18 7.5C19.5 8 20.5 9.4 20.5 11C20.5 12.2 20 13.2 19.2 13.9C19.7 14.7 19.8 15.8 19.3 16.8C18.7 18.1 17.3 19 15.7 19C14.2 19 13 18 12.6 16.6V6.4C12.9 5.3 13.6 4.5 14.5 4.5Z",
            "M8.5 9.5C7.7 9.5 7 10.1 7 10.9",
            "M15.5 9.5C16.3 9.5 17 10.1 17 10.9",
            "M8.8 14C8 14 7.4 14.6 7.4 15.3",
            "M15.2 14C16 14 16.6 14.6 16.6 15.3",
        )
        BotInfoEntryIcon.REPEAT -> listOf(
            "M17 4L20 7L17 10",
            "M4 11V9C4 7.9 4.9 7 6 7H20",
            "M7 20L4 17L7 14",
            "M20 13V15C20 16.1 19.1 17 18 17H4",
        )
        BotInfoEntryIcon.CHECKMARK_SHIELD -> listOf(
            "M12 2.8L19.5 6V11.5C19.5 16.2 16.4 19.5 12 21.2C7.6 19.5 4.5 16.2 4.5 11.5V6L12 2.8Z",
            "M8.5 12.2L10.8 14.5L15.8 9.5",
        )
        BotInfoEntryIcon.KEY -> listOf(
            "M8.5 15.5C10.99 15.5 13 13.49 13 11C13 8.51 10.99 6.5 8.5 6.5C6.01 6.5 4 8.51 4 11C4 13.49 6.01 15.5 8.5 15.5Z",
            "M13 11H20.5",
            "M18 11V14.5",
            "M15.5 11V13.5",
        )
    }
    val builder = ImageVector.Builder(
        name = "BotInfoEntry.${icon.name}",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    )
    paths.forEach { data ->
        builder.addPath(
            pathData = PathParser().parsePathString(data).toNodes(),
            fill = null,
            stroke = SolidColor(tint),
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
    return builder.build()
}

@Composable
private fun BotInfoEntryRow(
    title: String,
    icon: BotInfoEntryIcon,
    section: String,
    loadState: BotInfoLoadState,
    count: Int,
    tag: String,
    /** null: opens a page (chevron right); otherwise expands in place. */
    expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val statusText = when (loadState) {
        BotInfoLoadState.Loading -> "正在读取"
        is BotInfoLoadState.Failed -> BotUiStrings.INFO_READFAILED
        BotInfoLoadState.Loaded -> "$count 个"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = "$title，$statusText"
                if (expanded != null) stateDescription = if (expanded) "已展开" else "已收起"
            }
            .padding(
                horizontal = tokens.geometry.pageOuterMarginH,
                vertical = tokens.spacing.iconText,
            )
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.ENTRY_GAP),
    ) {
        val iconVector = remember(icon, tokens.colors.textPrimary) {
            botInfoEntryIconVector(icon, tokens.colors.textPrimary)
        }
        Box(
            modifier = Modifier.size(BotInfoMetrics.ENTRY_ICON),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                imageVector = iconVector,
                contentDescription = null,
                modifier = Modifier.size(BotInfoMetrics.ENTRY_ICON_SIZE),
            )
        }
        BasicText(
            text = title,
            style = type.homeBody.copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        when (loadState) {
            BotInfoLoadState.Loading -> CircularProgressIndicator(
                modifier = Modifier
                    .size(BotInfoMetrics.ENTRY_PROGRESS)
                    .testTag(BotInfoTags.entryState(section, "loading")),
                strokeWidth = BotInfoMetrics.ENTRY_PROGRESS_STROKE,
                color = tokens.colors.textSecondary,
            )
            is BotInfoLoadState.Failed -> BasicText(
                text = pdshLocalize(BotUiStrings.INFO_READFAILED),
                style = type.homeBody.copy(
                    fontSize = BotInfoMetrics.ENTRY_STATUS_SIZE,
                    color = tokens.colors.danger,
                ),
                modifier = Modifier.testTag(BotInfoTags.entryState(section, "failed")),
            )
            BotInfoLoadState.Loaded -> BasicText(
                text = count.toString(),
                style = type.homeBody.copy(
                    fontSize = BotInfoMetrics.ENTRY_STATUS_SIZE,
                    color = tokens.colors.textPlaceholder,
                ),
                modifier = Modifier.testTag(BotInfoTags.entryState(section, "count")),
            )
        }
        SettingsChevron(
            modifier = if (expanded == true) Modifier.rotate(90f) else Modifier,
            tint = tokens.colors.textPlaceholder,
        )
    }
}

@Composable
internal fun BotInfoValueRow(label: String, value: String, tag: String) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$label $value" }
            .padding(vertical = 4.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = type.homeBody.copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        BasicText(
            text = value,
            style = type.homeBody.copy(color = tokens.colors.textSecondary),
        )
    }
}

/** The one confirmation dialog shared by the info page's destructive actions. */
@Composable
internal fun BotInfoConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    confirmTag: String,
    cancelTag: String,
    messageTag: String? = null,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    PdshDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .widthIn(max = BotInfoMetrics.CONFIRM_MAX_WIDTH)
                .background(tokens.colors.surface, RoundedCornerShape(tokens.radius.card))
                .padding(BotInfoMetrics.RECONCILIATION_PADDING),
            verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.RECONCILIATION_PADDING),
        ) {
            BasicText(
                text = title,
                style = type.headline.copy(color = tokens.colors.textPrimary),
                modifier = Modifier.semantics { heading() },
            )
            BasicText(
                text = message,
                style = type.secondary.copy(color = tokens.colors.textSecondary),
                modifier = if (messageTag != null) {
                    Modifier.testTag(messageTag)
                } else {
                    Modifier
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                BasicText(
                    text = pdshLocalize(UiStrings.CANCEL),
                    style = type.secondary.copy(color = tokens.colors.textSecondary),
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .testTag(cancelTag)
                        .padding(horizontal = BotInfoMetrics.RECONCILIATION_PADDING),
                )
                BasicText(
                    text = confirmLabel,
                    style = type.secondary.copy(color = tokens.colors.danger),
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onConfirm)
                        .testTag(confirmTag)
                        .padding(horizontal = BotInfoMetrics.RECONCILIATION_PADDING),
                )
            }
        }
    }
}

private fun BotInfoSection.toRoute(): BotInfoRoute = when (this) {
    BotInfoSection.MEMORY -> BotInfoRoute.MEMORY
    BotInfoSection.ROUTINES -> BotInfoRoute.ROUTINES
    BotInfoSection.APPROVALS -> BotInfoRoute.APPROVALS
    BotInfoSection.GRANTS -> BotInfoRoute.GRANTS
}

private data class BotInfoXiaoZhiLinkExtensionItem(
    val key: String,
    val icon: PdshIcon,
    val tint: Color,
    val title: String,
    val subtitle: String,
    val checked: Boolean,
    val onToggle: (Boolean) -> Unit,
)

/**
 * 设备 (spec bot-info §设备区): the same row as the 发现 device pages — brand
 * icon, name, `● 已连接` / `● 已离线` (or the error in red), and at most one
 * button: 连接 while offline (a spinner in place of the label while it runs).
 * No address is shown. The TV remote is in the long-press menu.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BotInfoDeviceSection(
    info: BotHardwareConnectionInfo?,
    avatar: com.phonedsh.ui.icon.HardwareAvatarSpec?,
    onOpenTvMotionController: (() -> Unit)?,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    var menuOpen by remember { mutableStateOf(false) }
    val title = info?.hardwareLabel?.ifBlank { null }
        ?: if (isEnglish) "TV" else "电视"
    SessionSectionLabel(if (isEnglish) "Device" else "设备")
    SettingsGroupCard(modifier = Modifier.fillMaxWidth().testTag(BotInfoTags.HARDWARE_CARD)) {
        Box {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = BotInfoMetrics.DEVICE_ROW_MIN_HEIGHT)
                    .combinedClickable(
                        enabled = onOpenTvMotionController != null,
                        onClick = {},
                        onLongClick = { menuOpen = true },
                    )
                    .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = BotInfoMetrics.DEVICE_ROW_PADDING_V)
                    .testTag(BotInfoTags.HARDWARE_ROW),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.ENTRY_GAP),
            ) {
                if (avatar != null) {
                    com.phonedsh.ui.icon.HardwareAvatar(spec = avatar, size = 34.dp, circular = false)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.INLINE_LINE_GAP)) {
                    BasicText(
                        text = title,
                        style = type.homeBody.copy(color = tokens.colors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val error = info?.errorMessage?.takeIf { it.isNotBlank() }
                    if (error != null) {
                        BasicText(
                            text = error,
                            style = type.caption.copy(fontSize = BotInfoMetrics.CAPTION_SIZE, color = tokens.colors.danger),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag(BotInfoTags.HARDWARE_ERROR),
                        )
                    } else if (info != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(BotInfoMetrics.STATUS_DOT_GAP),
                            modifier = Modifier.testTag(BotInfoTags.DEVICE_STATUS),
                        ) {
                            Box(
                                Modifier
                                    .size(BotInfoMetrics.STATUS_DOT)
                                    .clip(CircleShape)
                                    .background(if (info.online) tokens.colors.success else BotInfoMetrics.OFFLINE_DOT),
                            )
                            BasicText(
                                text = when {
                                    info.online -> if (isEnglish) "Connected" else "已连接"
                                    else -> if (isEnglish) "Offline" else "已离线"
                                },
                                style = type.caption.copy(fontSize = BotInfoMetrics.CAPTION_SIZE, color = tokens.colors.textSecondary),
                            )
                        }
                    }
                }
                if (info != null && !info.online && info.onReconnect != null) {
                    BotInfoDeviceRowButton(
                        title = if (isEnglish) "Connect" else "连接",
                        busy = info.reconnecting,
                        prominent = true,
                        tag = BotInfoTags.HARDWARE_RECONNECT,
                        onClick = { if (!info.reconnecting) info.onReconnect.invoke() },
                    )
                }
            }
            if (onOpenTvMotionController != null) {
                androidx.compose.material3.DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(if (isEnglish) "Remote" else "遥控器") },
                        onClick = {
                            menuOpen = false
                            onOpenTvMotionController()
                        },
                        modifier = Modifier.testTag(BotInfoTags.TV_REMOTE),
                    )
                }
            }
        }
    }
}

/** The row's one button. While [busy], a spinner replaces the label and the width stays. */
@Composable
private fun BotInfoDeviceRowButton(
    title: String,
    tag: String,
    busy: Boolean = false,
    prominent: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val ink = if (prominent) tokens.colors.primaryButtonInk else tokens.colors.textPrimary
    Box(
        Modifier
            .height(BotInfoMetrics.DEVICE_BUTTON_HEIGHT)
            .clip(CircleShape)
            .background(
                if (prominent) tokens.colors.primaryButton
                else tokens.colors.textPrimary.copy(alpha = BotInfoMetrics.DEVICE_BUTTON_FILL_ALPHA),
            )
            .clickable(enabled = !busy, role = Role.Button, onClick = onClick)
            .padding(horizontal = BotInfoMetrics.DEVICE_BUTTON_PADDING_H)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = title,
            style = type.secondary.copy(
                fontSize = BotInfoMetrics.DEVICE_BUTTON_TEXT_SIZE,
                fontWeight = FontWeight.SemiBold,
                color = if (busy) ink.copy(alpha = 0f) else ink,
            ),
            maxLines = 1,
        )
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(BotInfoMetrics.ENTRY_PROGRESS),
                strokeWidth = BotInfoMetrics.ENTRY_PROGRESS_STROKE,
                color = ink,
            )
        }
    }
}

@Composable
private fun BotInfoXiaoZhiLinkConsoleSection(botId: String = "") {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    fun t(zh: String, en: String): String = if (isEnglish) en else zh

    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) {
        runCatching { context.getSharedPreferences("pdsh_xiaozhi_link_ext", android.content.Context.MODE_PRIVATE) }.getOrNull()
    }
    val keyPrefix = if (botId.isNotBlank()) "${botId}_" else ""
    fun readBool(key: String, defaultValue: Boolean): Boolean {
        val p = prefs ?: return defaultValue
        val scoped = keyPrefix + key
        return when {
            keyPrefix.isNotEmpty() && p.contains(scoped) -> p.getBoolean(scoped, defaultValue)
            p.contains(key) -> p.getBoolean(key, defaultValue)
            else -> defaultValue
        }
    }
    var aiCallEnabled by remember(prefs, keyPrefix) { mutableStateOf(readBool("ai_call", false)) }
    var callSummaryEnabled by remember(prefs, keyPrefix) { mutableStateOf(readBool("call_summary", false)) }
    var voiceWakeEnabled by remember(prefs, keyPrefix) { mutableStateOf(readBool("voice_wake", true)) }
    var phoneControlEnabled by remember(prefs, keyPrefix) { mutableStateOf(readBool("phone_control", true)) }

    fun persist(key: String, value: Boolean) {
        runCatching { prefs?.edit()?.putBoolean(keyPrefix + key, value)?.apply() }
    }

    val rows = listOf(
        BotInfoXiaoZhiLinkExtensionItem(
            key = "ai_call",
            icon = PdshIcon.DEVICE,
            tint = Color(0xFF29AD6B),
            title = t("AI 打电话", "AI Calling"),
            subtitle = t(
                "允许小智Link 帮你接管通话、外呼订座或查问并实时总结",
                "Let XiaoZhi Link handle or place calls with live voice & summary",
            ),
            checked = aiCallEnabled,
            onToggle = { next ->
                aiCallEnabled = next
                persist("ai_call", next)
            },
        ),
        BotInfoXiaoZhiLinkExtensionItem(
            key = "call_summary",
            icon = PdshIcon.AUDIO_WAVEFORM,
            tint = Color(0xFFE67D2E),
            title = t("通话转写与摘要", "Call transcript & summary"),
            subtitle = t(
                "通过小智Link 硬件拾音自动整理通话要点并存入记忆",
                "Transcribe call audio via Link hardware and save key notes",
            ),
            checked = callSummaryEnabled,
            onToggle = { next ->
                callSummaryEnabled = next
                persist("call_summary", next)
            },
        ),
        BotInfoXiaoZhiLinkExtensionItem(
            key = "voice_wake",
            icon = PdshIcon.SPEAKER,
            tint = Color(0xFF297AF5),
            title = t("「你好小智」语音唤醒", "\"Hi XiaoZhi\" voice wake"),
            subtitle = t(
                "保持后台蓝牙语音监听，喊一声直接开启对话",
                "Keep background BLE wake-word listening active",
            ),
            checked = voiceWakeEnabled,
            onToggle = { next ->
                voiceWakeEnabled = next
                persist("voice_wake", next)
            },
        ),
        BotInfoXiaoZhiLinkExtensionItem(
            key = "phone_control",
            icon = PdshIcon.DEVICE,
            tint = Color(0xFF735CE0),
            title = t("屏幕镜像与手机操控", "Screen mirror & phone control"),
            subtitle = t(
                "插入手机插口并开启操控后，允许小智识别屏幕并代为点按",
                "Allow on-screen viewing and touch actions while plugged in",
            ),
            checked = phoneControlEnabled,
            onToggle = { next ->
                phoneControlEnabled = next
                persist("phone_control", next)
            },
        ),
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        SessionSectionLabel(t("Link 控制台 · 扩展能力", "Link Console · Extensions"))
        SettingsGroupCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                rows.forEachIndexed { index, item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Switch) { item.onToggle(!item.checked) }
                            .testTag("bot.info.xiaozhiLink.ext.${item.key}")
                            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(item.tint.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            PdshIconView(
                                icon = item.icon,
                                size = 16.dp,
                                tint = item.tint,
                                contentDescription = null,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            BasicText(
                                text = item.title,
                                style = type.body.copy(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.textPrimary,
                                ),
                            )
                            BasicText(
                                text = item.subtitle,
                                style = type.caption.copy(
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    color = tokens.colors.textSecondary,
                                ),
                            )
                        }
                        com.phonedsh.ui.surface.SettingsSwitch(checked = item.checked)
                    }
                    if (index < rows.lastIndex) {
                        com.phonedsh.ui.surface.SettingsHairline(
                            modifier = Modifier.padding(
                                start = tokens.geometry.pageOuterMarginH + 42.dp,
                                end = tokens.geometry.pageOuterMarginH,
                            ),
                        )
                    }
                }
            }
        }
    }
}
