// The Bot roster drawer: ordering, live status/unread, the shared row context
// menu, create/rename/delete, set-primary and the management list.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/Bot/BotDrawer.swift` and
// `spec/ui/v1/pages/bot-drawer.md`. The roster order and the row status/unread
// rules are K3's (`BotRosterOrdering`, `BotUiStateDerivation.drawerStatus` /
// `unreadBadge`); this file only draws them and reports `BotDrawerIntent`.
// The panel reuses the shell drawer's geometry and gesture rules:
// `spec/ui/v1/tokens.json#interaction.drawer` through `UiTokens.drawer`, and
// `com.phonedsh.ui.nav.DrawerGesture` (the same pure rules `HomeDrawer.kt:475-518`
// and `PdshDrawer.kt:178-191` use).
package com.phonedsh.ui.bot.page.drawer

import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.i18n.localizedDescription
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.pdshLocalizeJoined
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import com.phonedsh.ui.i18n.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import com.phonedsh.ui.components.pdshDrawerRowSelected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.page.appearance.BotAppearancePicker
import com.phonedsh.ui.bot.page.appearance.BotAppearanceTags
import com.phonedsh.ui.bot.state.BotActivityStatus
import com.phonedsh.ui.bot.state.BotAppearanceIntent
import com.phonedsh.ui.bot.state.BotDrawerIntent
import com.phonedsh.ui.bot.state.BotDrawerState
import com.phonedsh.ui.bot.state.BotDrawerStatusColor
import com.phonedsh.ui.nav.PdshSlideDrawerOverlay
import com.phonedsh.ui.sheet.PdshSheet
import com.phonedsh.ui.sheet.SheetChrome
import com.phonedsh.ui.surface.PdshIconButton
import com.phonedsh.ui.theme.PdshDialog
import com.phonedsh.ui.bot.state.BotNameValidation
import com.phonedsh.ui.bot.state.BotRosterEntry
import com.phonedsh.ui.bot.state.BotRosterOrdering
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.bot.state.BotUiStateDerivation
import com.phonedsh.ui.bot.state.BotUiStateInput
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.menu.ContextMenuItem
import com.phonedsh.ui.menu.ContextMenuModel
import com.phonedsh.ui.menu.ContextMenuRowState
import com.phonedsh.ui.menu.PdshContextMenu
import com.phonedsh.ui.nav.DrawerGesture
import com.phonedsh.ui.nav.DrawerRelease
import com.phonedsh.ui.press.pillPressed
import com.phonedsh.ui.press.rowPressed
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.generated.TokenContextMenuWhen
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The Bot tab's roster drawer.
 *
 * Values in, intents out: the host owns the roster, the selected Bot and every
 * write. [entries] is the full roster (hidden Bots included); the drawer shows
 * [BotRosterOrdering.visibleEntries] and the management list shows
 * [BotRosterOrdering.ordered].
 *
 * @param entries the host roster, insertion order.
 * @param selection the currently selected Bot id; `null` when nothing is.
 * @param onIntent one `BotDrawerActions` write (select/create/rename/…).
 * @param fish the host fish renderer, used for every row avatar.
 * @param now the clock for the relative-time status line; the page never reads
 *   the wall clock implicitly.
 * @param isOpen the host's open flag. Enter/exit use `tokens.motion.drawer*`;
 *   the drawer calls [onClose] once when the exit finishes or the scrim is hit.
 * @param error the host's roster/action failure; the row also shows a local
 *   rename validation message.
 * @param persistent true for a wide-screen sidebar: no dialog, no scrim.
 * @param onClose the host's close action; defaults to `BotDrawerIntent.Close`.
 */
@Composable
public fun BotDrawer(
    entries: List<BotRosterEntry>,
    selection: String?,
    onIntent: (BotDrawerIntent) -> Unit,
    fish: BotFishSlot,
    modifier: Modifier = Modifier,
    now: Long = System.currentTimeMillis(),
    isOpen: Boolean = true,
    error: String? = null,
    persistent: Boolean = false,
    recessed: Boolean = false,
    handleBack: Boolean = true,
    onClose: () -> Unit = { onIntent(BotDrawerIntent.Close) },
    footer: (@Composable () -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val drawer = tokens.drawer
    val lastBot = entries.size <= 1
    val managedEntries = remember(entries) { BotRosterOrdering.ordered(entries) }

    var showingAdd by remember { mutableStateOf(false) }
    var renameEntry by remember { mutableStateOf<BotRosterEntry?>(null) }
    var deleteEntry by remember { mutableStateOf<BotRosterEntry?>(null) }
    var showingManage by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    fun choose(entry: BotRosterEntry, item: ContextMenuItem) {
        when (botRowMenuAction(item)) {
            BotRowMenuAction.Rename -> { actionError = null; renameEntry = entry }
            BotRowMenuAction.Appearance -> onIntent(BotDrawerIntent.Appearance(entry.id))
            BotRowMenuAction.SetMain -> onIntent(BotDrawerIntent.SetMain(entry.id))
            BotRowMenuAction.Hide -> onIntent(BotDrawerIntent.SetHidden(entry.id, !entry.isHidden))
            BotRowMenuAction.Delete -> {
                // The last-Bot guard is both the token table's info row and this
                // defensive handler (`ui-state.md` §3.2, `BotDrawer.swift:492-496`).
                if (lastBot) {
                    actionError = BotUiStrings.DRAWER_MENU_LASTBOT
                } else {
                    deleteEntry = entry
                }
            }
            null -> Unit
        }
    }

    val renderDialogs: @Composable () -> Unit = {
        BotDrawerDialogs(
            showingAdd = showingAdd,
            renameEntry = renameEntry,
            deleteEntry = deleteEntry,
            showingManage = showingManage,
            managedEntries = managedEntries,
            lastBot = lastBot,
            fish = fish,
            onDismissAdd = { showingAdd = false },
            onCreate = { name, color, hairstyle ->
                showingAdd = false
                actionError = null
                onIntent(BotDrawerIntent.Create(name, color, hairstyle))
            },
            onDismissRename = { renameEntry = null },
            onSaveRename = { entry, name ->
                val problem = BotNameValidation.problem(name)
                if (problem != null) {
                    actionError = problem
                } else {
                    renameEntry = null
                    actionError = null
                    onIntent(BotDrawerIntent.Rename(entry.id, BotNameValidation.trimmed(name)))
                }
            },
            onDismissDelete = { deleteEntry = null },
            onConfirmDelete = { entry ->
                deleteEntry = null
                actionError = null
                onIntent(BotDrawerIntent.Delete(entry.id))
            },
            onDismissManage = { showingManage = false },
            onManageMenuAction = ::choose,
            onManageAppearance = { entry ->
                showingManage = false
                onIntent(BotDrawerIntent.Appearance(entry.id))
            },
        )
    }

    if (recessed) {
        Box(modifier = modifier.fillMaxSize()) {
            BotDrawerPanel(
                entries = entries,
                selection = selection,
                now = now,
                error = error,
                actionError = actionError,
                fish = fish,
                onIntent = onIntent,
                onClose = onClose,
                recessed = true,
                onOpenAdd = {
                    actionError = null
                    showingAdd = true
                },
                onClearActionError = { actionError = null },
                onMenuAction = ::choose,
                footer = footer,
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(0.dp),
            )
            com.phonedsh.ui.nav.PdshModalOverlaySlot(
                visible = showingAdd || renameEntry != null || deleteEntry != null || showingManage,
            ) {
                renderDialogs()
            }
        }
        return
    }

    if (persistent) {
        Box(modifier = modifier.fillMaxHeight().width(drawer.width)) {
            BotDrawerPanel(
                entries = entries,
                selection = selection,
                now = now,
                error = error,
                actionError = actionError,
                fish = fish,
                onIntent = onIntent,
                onClose = {},
                recessed = false,
                onOpenAdd = {
                    actionError = null
                    showingAdd = true
                },
                onClearActionError = { actionError = null },
                onMenuAction = ::choose,
                footer = footer,
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(0.dp),
            )
            com.phonedsh.ui.nav.PdshModalOverlaySlot(
                visible = showingAdd || renameEntry != null || deleteEntry != null || showingManage,
            ) {
                renderDialogs()
            }
        }
        return
    }

    // Mount modal dialogs in PdshSlideDrawerOverlay's full-screen `overlayContent`
    // rather than inside the 81%-wide sliding panel so `BotAddDialog` /
    // `BotRenameDialog` center across the whole window without left shift (BUG-AND-725).
    PdshSlideDrawerOverlay(
        isOpen = isOpen,
        onClose = onClose,
        paneTitle = BotDrawerCopy.PANEL_LABEL,
        scrimTag = BotDrawerTags.SCRIM,
        modifier = modifier,
        minPageStrip = BotDrawerMetrics.MIN_PAGE_STRIP,
        handleBack = handleBack,
        startClosed = true,
        overlayContent = { renderDialogs() },
    ) { panelModifier, panelShape, requestClose ->
        BotDrawerPanel(
            entries = entries,
            selection = selection,
            now = now,
            error = error,
            actionError = actionError,
            fish = fish,
            onIntent = onIntent,
            onClose = requestClose,
            recessed = false,
            onOpenAdd = {
                actionError = null
                showingAdd = true
            },
            onClearActionError = { actionError = null },
            onMenuAction = ::choose,
            footer = footer,
            modifier = panelModifier,
            shape = panelShape,
        )
    }
}

@Composable
private fun BotDrawerDialogs(
    showingAdd: Boolean,
    renameEntry: BotRosterEntry?,
    deleteEntry: BotRosterEntry?,
    showingManage: Boolean,
    managedEntries: List<BotRosterEntry>,
    lastBot: Boolean,
    fish: BotFishSlot,
    onDismissAdd: () -> Unit,
    onCreate: (String, BotFishColor, BotFishHairstyle) -> Unit,
    onDismissRename: () -> Unit,
    onSaveRename: (BotRosterEntry, String) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: (BotRosterEntry) -> Unit,
    onDismissManage: () -> Unit,
    onManageMenuAction: (BotRosterEntry, ContextMenuItem) -> Unit,
    onManageAppearance: (BotRosterEntry) -> Unit,
) {
    if (showingAdd) {
        BotAddDialog(
            fish = fish,
            onDismiss = onDismissAdd,
            onCreate = onCreate,
        )
    }

    renameEntry?.let { entry ->
        BotRenameDialog(
            entry = entry,
            onDismiss = onDismissRename,
            onSave = { name -> onSaveRename(entry, name) },
        )
    }

    deleteEntry?.let { entry ->
        BotDeleteDialog(
            entry = entry,
            onDismiss = onDismissDelete,
            onConfirm = { onConfirmDelete(entry) },
        )
    }

    if (showingManage) {
        BotManageList(
            entries = managedEntries,
            lastBot = lastBot,
            fish = fish,
            onDismiss = onDismissManage,
            onMenuAction = onManageMenuAction,
            onAppearance = onManageAppearance,
        )
    }
}

/**
 * The panel body, shared by the phone drawer and the persistent sidebar.
 *
 * The local state is only presentation: which dialog is open and the local
 * validation message. Every mutation is reported through [onIntent].
 */
@Composable
private fun BotDrawerPanel(
    entries: List<BotRosterEntry>,
    selection: String?,
    now: Long,
    error: String?,
    actionError: String?,
    fish: BotFishSlot,
    onIntent: (BotDrawerIntent) -> Unit,
    onClose: () -> Unit,
    recessed: Boolean,
    onOpenAdd: () -> Unit,
    onClearActionError: () -> Unit,
    onMenuAction: (BotRosterEntry, ContextMenuItem) -> Unit,
    modifier: Modifier,
    shape: androidx.compose.ui.graphics.Shape,
    footer: (@Composable () -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    val lastBot = entries.size <= 1
    val visibleEntries = remember(entries) { BotRosterOrdering.visibleEntries(entries) }
    val hiddenEntries = remember(entries) { BotRosterOrdering.ordered(entries).filter { it.isHidden } }
    var hiddenExpanded by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .background(tokens.colors.page, shape)
            .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
            .focusGroup()
            .customBotDrawerActions(onClose)
            .semantics {
                if (recessed) {
                    paneTitle = BotDrawerCopy.PANEL_LABEL
                }
                isTraversalGroup = true
            }
            .testTag(BotDrawerTags.PANEL),
    ) {
        // Recessed left-aligned header: `Bot` on left, elevated circular `+` on right,
        // no `<` back button (dshbot-nav-prototype.html `.sub-nav`, BUG-AND-736).
        // Header geometry matches HomeDrawer pixel-for-pixel so Bot | DSH switching has 0px jump (BUG-AND-752).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = DsSpace.s16, end = DsSpace.s16, top = DsSpace.s12, bottom = DsSpace.s12)
                .heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = pdshLocalize(BotUiStrings.DRAWER_TITLE),
                style = type.body.copy(
                    fontSize = 21.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.surface, CircleShape)
                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                PdshIconButton(
                    onClick = onOpenAdd,
                    size = 36.dp,
                    contentDescription = pdshLocalize(BotUiStrings.DRAWER_ADD),
                    modifier = Modifier.testTag(BotDrawerTags.ADD),
                ) {
                    PdshIconView(
                        PdshIcon.PLUS,
                        18.dp,
                        tokens.colors.textPrimary,
                        null,
                    )
                }
            }
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(
                    top = DsSpace.s4,
                    bottom = if (footer != null) BotDrawerMetrics.ROW_GAP else drawerNavigationBarInset() + 24.dp,
                ),
        ) {

            val message = error ?: actionError
            if (message != null) {
                BotDrawerErrorRow(
                    message = message,
                    onRetry = {
                        onClearActionError()
                        onIntent(BotDrawerIntent.Retry)
                    },
                )
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BotDrawerMetrics.ROW_LIST_INSET)
                    .padding(top = BotDrawerMetrics.ROWS_TOP_GAP),
                verticalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_GAP),
            ) {
                visibleEntries.forEach { entry ->
                    key(entry.id) {
                        BotDrawerRow(
                            entry = entry,
                            selected = selection == entry.id,
                            lastBot = lastBot,
                            now = now,
                            fish = fish,
                            onClick = {
                                onIntent(BotDrawerIntent.Select(entry.id))
                                onClose()
                            },
                            onMenuAction = { onMenuAction(entry, it) },
                        )
                    }
                }
            }

            if (visibleEntries.isEmpty()) {
                BasicText(
                    text = pdshLocalize(BotUiStrings.DRAWER_EMPTY),
                    style = type.caption.copy(
                        fontSize = BotDrawerMetrics.CAPTION_SIZE,
                        color = tokens.colors.textPlaceholder,
                    ),
                    modifier = Modifier
                        .padding(horizontal = BotDrawerMetrics.CHROME_INSET)
                        .padding(top = BotDrawerMetrics.CHROME_INSET)
                        .testTag(BotDrawerTags.EMPTY),
                )
            }

            if (hiddenEntries.isNotEmpty()) {
                val hiddenLabel = if (isEnglish) {
                    "Hidden (${hiddenEntries.size})"
                } else {
                    "已隐藏（${hiddenEntries.size}）"
                }
                val toggleShape = RoundedCornerShape(BotDrawerMetrics.ROW_RADIUS)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = BotDrawerMetrics.ROW_LIST_INSET,
                            end = BotDrawerMetrics.ROW_LIST_INSET,
                            top = BotDrawerMetrics.CHROME_INSET,
                        )
                        .height(40.dp)
                        .clip(toggleShape)
                        .clickable(role = Role.Button) { hiddenExpanded = !hiddenExpanded }
                        .padding(horizontal = BotDrawerMetrics.ROW_INNER_INSET)
                        .testTag(BotDrawerTags.HIDDEN_TOGGLE),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = hiddenLabel,
                        style = type.caption.copy(
                            fontSize = BotDrawerMetrics.CAPTION_SIZE,
                            fontWeight = FontWeight.Medium,
                            color = tokens.colors.textSecondary,
                        ),
                    )
                    Spacer(Modifier.weight(1f))
                    PdshIconView(
                        icon = if (hiddenExpanded) PdshIcon.CHEVRON_UP else PdshIcon.CHEVRON_DOWN,
                        size = 13.dp,
                        tint = tokens.colors.textPlaceholder,
                        contentDescription = null,
                    )
                }
                if (hiddenExpanded) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = BotDrawerMetrics.ROW_LIST_INSET)
                            .padding(top = BotDrawerMetrics.ROW_GAP),
                        verticalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_GAP),
                    ) {
                        hiddenEntries.forEach { entry ->
                            key(entry.id) {
                                BotDrawerRow(
                                    entry = entry,
                                    selected = selection == entry.id,
                                    lastBot = lastBot,
                                    now = now,
                                    fish = fish,
                                    onClick = {
                                        onIntent(BotDrawerIntent.Select(entry.id))
                                        onClose()
                                    },
                                    onMenuAction = { onMenuAction(entry, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (footer != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BotDrawerMetrics.ROW_LIST_INSET)
                    .padding(bottom = drawerNavigationBarInset() + BotDrawerMetrics.ROW_GAP),
            ) { footer() }
        }
    }
}

@Composable
private fun BotAddPill(onClick: () -> Unit) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(BotDrawerMetrics.ADD_PILL_RADIUS)
    val addLabel = pdshLocalize(BotUiStrings.DRAWER_ADD)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = BotDrawerMetrics.CHROME_INSET)
            .padding(top = BotDrawerMetrics.ADD_PILL_TOP_GAP)
            .height(BotDrawerMetrics.ADD_PILL_HEIGHT)
            .clip(shape)
            .background(tokens.colors.surface, shape)
            .border(BotDrawerMetrics.HAIRLINE, tokens.colors.borderList, shape)
            .pillPressed(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = addLabel }
            .testTag(BotDrawerTags.ADD),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_SPACING),
        ) {
            PdshIconView(
                PdshIcon.PLUS,
                BotDrawerMetrics.ADD_ICON,
                tokens.colors.textPrimary,
                null,
            )
            BasicText(
                text = addLabel,
                style = type.body.copy(
                    fontSize = BotDrawerMetrics.ADD_LABEL_SIZE,
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
            )
        }
    }
}

@Composable
private fun BotDrawerErrorRow(message: String, onRetry: () -> Unit) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val retryLabel = pdshLocalize(UiStrings.RETRY)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BotDrawerMetrics.CHROME_INSET)
            .padding(top = BotDrawerMetrics.ROW_VERTICAL_PADDING)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(BotDrawerTags.ERROR),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_SPACING),
    ) {
        BasicText(
            text = pdshLocalize(message),
            style = type.caption.copy(
                fontSize = BotDrawerMetrics.CAPTION_SIZE,
                color = tokens.colors.danger,
            ),
            modifier = Modifier.weight(1f),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = retryLabel,
            style = type.secondary.copy(color = tokens.colors.textPrimary),
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onRetry)
                .semantics { contentDescription = retryLabel }
                .testTag(BotDrawerTags.RETRY)
                .padding(vertical = BotDrawerMetrics.ROW_VERTICAL_PADDING),
        )
    }
}

@Composable
private fun BotDrawerRow(
    entry: BotRosterEntry,
    selected: Boolean,
    lastBot: Boolean,
    now: Long,
    fish: BotFishSlot,
    onClick: () -> Unit,
    onMenuAction: (ContextMenuItem) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val status = remember(entry, now) { botDrawerStatus(entry, now) }
    val badge = remember(entry.unreadCount) {
        BotUiStateDerivation.unreadBadge(entry.unreadCount)
    }
    val menuState = remember(entry, lastBot) {
        ContextMenuRowState.of(
            TokenContextMenuWhen.ALWAYS to true,
            TokenContextMenuWhen.NOT_MAIN_BOT to !entry.isMainBot,
            TokenContextMenuWhen.NOT_LAST_BOT to !lastBot,
            TokenContextMenuWhen.LAST_BOT to lastBot,
            botHidden = entry.isHidden,
        )
    }
    val interaction = remember(entry.id) { MutableInteractionSource() }
    val rowShape = com.phonedsh.ui.components.DsDrawerRow.shape
    val isEnglish = pdshIsEnglish()
    val separator = if (isEnglish) ", " else "，"
    val description = buildString {
        append(entry.name)
        if (entry.isMainBot) append(separator).append(pdshLocalize(BotDrawerCopy.MAIN_BOT))
        append(separator).append(pdshLocalizeJoined(status.text))
        if (badge.shown) append(separator).append(pdshLocalize(badge.accessibility))
    }

    PdshContextMenu(
        surfaceId = BOT_ROW_SURFACE,
        state = menuState,
        onAction = onMenuAction,
        interactionSource = interaction,
        modifier = Modifier.fillMaxWidth().testTag(BotDrawerTags.row(entry.id)),
        onClick = onClick,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(BotDrawerMetrics.ROW_HEIGHT)
                .then(
                    if (selected) {
                        Modifier
                            .shadow(
                                elevation = 3.dp,
                                shape = rowShape,
                                ambientColor = Color.Black.copy(alpha = 0.08f),
                                spotColor = Color.Black.copy(alpha = 0.08f),
                            )
                            .background(tokens.colors.recessedCard, rowShape)
                    } else {
                        Modifier
                    },
                )
                .clip(rowShape)
                .rowPressed(interaction, shape = rowShape)
                .padding(horizontal = BotDrawerMetrics.ROW_INNER_INSET)
                .semantics {
                    contentDescription = description
                    this.selected = selected
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_SPACING),
        ) {
            // The fish and its corner status badge are decorative: the row description
            // already names the Bot, its status and its unread count (`BotDrawer.swift:462-483`).
            BotListAvatar(
                entry = entry,
                size = BotDrawerMetrics.ROW_FISH,
                animate = false,
                fish = fish,
            )
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_TEXT_GAP),
            ) {
                BasicText(
                    text = com.phonedsh.ui.bot.state.localizedBotDisplayName(
                        botId = entry.id,
                        rawName = entry.name,
                        isEnglish = false,
                    ),
                    style = type.body.copy(
                        fontSize = BotDrawerMetrics.NAME_SIZE,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.colors.textPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = pdshLocalizeJoined(status.text),
                    style = type.caption.copy(
                        fontSize = BotDrawerMetrics.STATUS_SIZE,
                        color = if (status.color == BotDrawerStatusColor.WARNING) {
                            tokens.colors.warning
                        } else {
                            tokens.colors.textSecondary
                        },
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (badge.shown) {
                Box(
                    Modifier
                        .height(BotDrawerMetrics.UNREAD_MIN_SIZE)
                        .widthIn(min = BotDrawerMetrics.UNREAD_MIN_SIZE)
                        .clip(CircleShape)
                        .background(tokens.colors.danger)
                        .padding(horizontal = BotDrawerMetrics.UNREAD_PADDING_H)
                        .localizedDescription(badge.accessibility)
                        .testTag(BotDrawerTags.unread(entry.id)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badge.text,
                        style = type.caption.copy(
                            fontSize = BotDrawerMetrics.UNREAD_SIZE,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.primaryButtonInk,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun BotManageList(
    entries: List<BotRosterEntry>,
    lastBot: Boolean,
    fish: BotFishSlot,
    onDismiss: () -> Unit,
    onMenuAction: (BotRosterEntry, ContextMenuItem) -> Unit,
    onAppearance: (BotRosterEntry) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    PdshSheet(
        pageId = "botInfo",
        chrome = SheetChrome.HomeSheet,
        onDismissRequest = onDismiss,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(bottom = BotDrawerMetrics.DIALOG_PADDING)
                .testTag(BotDrawerTags.MANAGE_PANEL),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = BotDrawerMetrics.DIALOG_PADDING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = BotDrawerCopy.MANAGE_TITLE,
                    style = type.headline.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                BasicText(
                    text = BotDrawerCopy.MANAGE_DONE,
                    style = type.secondary.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = BotDrawerCopy.MANAGE_DONE }
                        .testTag(BotDrawerTags.MANAGE_DONE)
                        .padding(horizontal = BotDrawerMetrics.ROW_VERTICAL_PADDING),
                )
            }
            BasicText(
                text = BotDrawerCopy.MANAGE_SECTION,
                style = type.secondary.copy(color = tokens.colors.textSecondary),
                modifier = Modifier
                    .padding(horizontal = BotDrawerMetrics.DIALOG_PADDING)
                    .padding(top = BotDrawerMetrics.CHROME_INSET)
                    .semantics { heading() },
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = BotDrawerMetrics.ROW_LIST_INSET),
            ) {
                entries.forEach { entry ->
                    BotManageRow(
                        entry = entry,
                        lastBot = lastBot,
                        fish = fish,
                        onMenuAction = { onMenuAction(entry, it) },
                        onAppearance = { onAppearance(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BotManageRow(
    entry: BotRosterEntry,
    lastBot: Boolean,
    fish: BotFishSlot,
    onMenuAction: (ContextMenuItem) -> Unit,
    onAppearance: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val menuState = remember(entry, lastBot) {
        ContextMenuRowState.of(
            TokenContextMenuWhen.ALWAYS to true,
            TokenContextMenuWhen.NOT_MAIN_BOT to !entry.isMainBot,
            TokenContextMenuWhen.NOT_LAST_BOT to !lastBot,
            TokenContextMenuWhen.LAST_BOT to lastBot,
            botHidden = entry.isHidden,
        )
    }
    val interaction = remember(entry.id) { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BotDrawerMetrics.MANAGE_ROW_INSET)
            .padding(vertical = BotDrawerMetrics.ROW_VERTICAL_PADDING)
            .testTag(BotDrawerTags.manageRow(entry.id)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_SPACING),
    ) {
        BotListAvatar(
            entry = entry,
            size = BotDrawerMetrics.MANAGE_FISH,
            animate = true,
            fish = fish,
        )
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BotDrawerMetrics.ROW_TEXT_GAP),
            ) {
                BasicText(
                    text = com.phonedsh.ui.bot.state.localizedBotDisplayName(
                        botId = entry.id,
                        rawName = entry.name,
                        isEnglish = false,
                    ),
                    style = type.body.copy(
                        fontSize = BotDrawerMetrics.NAME_SIZE,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.colors.textPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (entry.isMainBot) {
                    BasicText(
                        text = BotDrawerCopy.MAIN_BOT,
                        style = type.caption.copy(
                            fontSize = BotDrawerMetrics.UNREAD_SIZE,
                            color = tokens.colors.warning,
                        ),
                    )
                }
                if (entry.isHidden) {
                    Box(
                        Modifier
                            .height(BotDrawerMetrics.HIDDEN_CHIP_HEIGHT)
                            .clip(CircleShape)
                            .background(tokens.colors.userBubble)
                            .padding(horizontal = BotDrawerMetrics.HIDDEN_CHIP_PADDING_H),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = BotDrawerCopy.HIDDEN,
                            style = type.caption.copy(
                                fontSize = BotDrawerMetrics.UNREAD_SIZE,
                                color = tokens.colors.textSecondary,
                            ),
                        )
                    }
                }
            }
            BasicText(
                text = com.phonedsh.ui.bot.state.localizedBotDescription(
                    botId = entry.id,
                    rawDescription = entry.description,
                    isEnglish = false,
                ).ifBlank { BotDrawerCopy.NO_DESCRIPTION },
                style = type.caption.copy(
                    fontSize = BotDrawerMetrics.MANAGE_DESCRIPTION_SIZE,
                    color = tokens.colors.textSecondary,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PdshContextMenu(
            surfaceId = BOT_ROW_SURFACE,
            state = menuState,
            onAction = { item ->
                // The appearance row also closes the management list, matching
                // `BotDrawer.swift:625-628`; every other row is the shared action.
                if (botRowMenuAction(item) == BotRowMenuAction.Appearance) {
                    onAppearance()
                } else {
                    onMenuAction(item)
                }
            },
            interactionSource = interaction,
            modifier = Modifier.testTag(BotDrawerTags.manageMenu(entry.id)),
            onClick = null,
        ) {
            Box(
                Modifier
                    .size(BotDrawerMetrics.HEADER_ACTION)
                    .rowPressed(interaction, shape = CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    PdshIcon.MORE,
                    BotDrawerMetrics.MANAGE_ICON,
                    tokens.colors.textSecondary,
                    null,
                )
            }
        }
    }
}

@Composable
private fun BotAddDialog(
    fish: BotFishSlot,
    onDismiss: () -> Unit,
    onCreate: (String, BotFishColor, BotFishHairstyle) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    var name by remember { mutableStateOf("") }
    var color by remember { mutableStateOf(BotFishAppearance.CLASSIC.color) }
    var hairstyle by remember { mutableStateOf(BotFishAppearance.CLASSIC.hairstyle) }
    var error by remember { mutableStateOf<String?>(null) }
    val appearance = BotFishAppearance(color, hairstyle, autoColor = false, autoHairstyle = false)
    val valid = BotNameValidation.isValid(name)
    val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.42f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .widthIn(max = 480.dp)
                .clip(sheetShape)
                .background(tokens.colors.page, sheetShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag(BotDrawerTags.ADD_PANEL),
            verticalArrangement = Arrangement.spacedBy(DsSpace.s16),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.textPlaceholder.copy(alpha = 0.5f)),
            )
            Box(Modifier.fillMaxWidth()) {
                com.phonedsh.ui.surface.SettingsNavAction(
                    text = pdshLocalize(UiStrings.CANCEL),
                    onClick = onDismiss,
                    tag = BotDrawerTags.ADD_CANCEL,
                    description = UiStrings.CANCEL,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                BasicText(
                    text = BotDrawerCopy.ADD_TITLE,
                    style = type.headline.copy(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.colors.textPrimary,
                    ),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .semantics { heading() },
                )
                com.phonedsh.ui.surface.SettingsNavAction(
                    text = pdshLocalize(UiStrings.SAVE),
                    onClick = {
                        val problem = BotNameValidation.problem(name)
                        if (problem != null) {
                            error = problem
                            return@SettingsNavAction
                        }
                        onCreate(BotNameValidation.trimmed(name), color, hairstyle)
                    },
                    tag = BotDrawerTags.ADD_CREATE,
                    description = BotUiStrings.DRAWER_CREATE,
                    enabled = valid,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = DsSpace.s8)
                        .testTag(BotDrawerTags.ADD_PREVIEW),
                    contentAlignment = Alignment.Center,
                ) {
                    fish(BotFishLifecycle.IDLE, appearance, false, 104.dp, true, Modifier)
                }
                BasicText(
                    text = BotDrawerCopy.NAME_SECTION,
                    style = type.secondary.copy(color = tokens.colors.textSecondary),
                )
                BotNameField(
                    value = name,
                    onValueChange = { name = BotNameValidation.capped(it) },
                    placeholder = BotDrawerCopy.NAME_PLACEHOLDER,
                    tag = BotDrawerTags.ADD_NAME,
                    clearTag = BotDrawerTags.ADD_NAME_CLEAR,
                    clearLabel = BotDrawerCopy.CLEAR_NAME,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(com.phonedsh.ui.surface.SettingsCardRadius))
                        .background(tokens.colors.surface),
                ) {
                    BotAppearancePicker(
                        appearance = appearance,
                        onIntent = { intent ->
                            when (intent) {
                                is BotAppearanceIntent.SelectColor -> color = intent.color
                                is BotAppearanceIntent.SelectHairstyle -> hairstyle = intent.hairstyle
                                is BotAppearanceIntent.Rename -> Unit
                            }
                        },
                        fish = fish,
                        identifierPrefix = BotAppearanceTags.ADD_PREFIX,
                        showsPreview = false,
                    )
                }
                if (error != null) {
                    BasicText(
                        text = error.orEmpty(),
                        style = type.caption.copy(color = tokens.colors.danger),
                        modifier = Modifier
                            .semantics { liveRegion = LiveRegionMode.Polite }
                            .testTag(BotDrawerTags.ADD_ERROR),
                    )
                }
            }
        }
    }
}

@Composable
private fun BotRenameDialog(
    entry: BotRosterEntry,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    var name by remember(entry.id) {
        mutableStateOf(BotNameValidation.capped(entry.name))
    }
    var error by remember(entry.id) { mutableStateOf<String?>(null) }

    BotDialogOverlay(
        tag = BotDrawerTags.RENAME_PANEL,
        title = BotDrawerCopy.RENAME_TITLE,
        onDismiss = onDismiss,
    ) {
        BotNameField(
            value = name,
            onValueChange = {
                error = null
                name = BotNameValidation.capped(it)
            },
            placeholder = BotDrawerCopy.NAME_LABEL,
            tag = BotDrawerTags.RENAME_FIELD,
            clearTag = null,
            clearLabel = null,
        )
        if (error != null) {
            BasicText(
                text = error.orEmpty(),
                style = type.caption.copy(color = tokens.colors.danger),
                modifier = Modifier
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(BotDrawerTags.RENAME_ERROR),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            BasicText(
                text = pdshLocalize(UiStrings.CANCEL),
                style = type.secondary.copy(color = tokens.colors.textSecondary),
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .testTag(BotDrawerTags.RENAME_CANCEL)
                    .padding(BotDrawerMetrics.ROW_VERTICAL_PADDING),
            )
            BasicText(
                text = BotDrawerCopy.SAVE,
                style = type.secondary.copy(color = tokens.colors.primaryButton),
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = {
                        val problem = BotNameValidation.problem(name)
                        if (problem != null) {
                            error = problem
                        } else {
                            onSave(name)
                        }
                    })
                    .testTag(BotDrawerTags.RENAME_SAVE)
                    .padding(BotDrawerMetrics.ROW_VERTICAL_PADDING),
            )
        }
    }
}

@Composable
private fun BotDeleteDialog(
    entry: BotRosterEntry,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    BotDialogCard(
        tag = BotDrawerTags.DELETE_PANEL,
        title = BotDrawerCopy.format(BotDrawerCopy.DELETE_TITLE, "name" to entry.name),
        onDismiss = onDismiss,
    ) {
        BasicText(
            text = pdshLocalize(BotUiStrings.DRAWER_DELETE_CONFIRM),
            style = type.secondary.copy(color = tokens.colors.textSecondary),
            modifier = Modifier.testTag(BotDrawerTags.DELETE_MESSAGE),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            BasicText(
                text = pdshLocalize(UiStrings.CANCEL),
                style = type.secondary.copy(color = tokens.colors.textSecondary),
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .testTag(BotDrawerTags.DELETE_CANCEL)
                    .padding(BotDrawerMetrics.ROW_VERTICAL_PADDING),
            )
            BasicText(
                text = BotDrawerCopy.DELETE_ACTION,
                style = type.secondary.copy(color = tokens.colors.danger),
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = onConfirm)
                    .testTag(BotDrawerTags.DELETE_CONFIRM)
                    .padding(BotDrawerMetrics.ROW_VERTICAL_PADDING),
            )
        }
    }
}

/**
 * A modal card drawn in the drawer's own window.
 *
 * Unlike [BotDialogCard] it is not a platform `Dialog`: a `Dialog` that holds an
 * editable `BasicTextField` keeps the test harness from ever reaching idle under
 * Robolectric (window focus drives the cursor animation). The card covers the
 * panel, dismisses on a scrim tap/back, and keeps the same title/content shape.
 */
@Composable
private fun BotDialogOverlay(
    tag: String,
    title: String,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val scrimInteraction = remember { MutableInteractionSource() }
    BackHandler { onDismiss() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.4f))
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                role = Role.Button,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(horizontal = tokens.geometry.pageOuterMarginH)
                .widthIn(max = 360.dp)
                .fillMaxWidth()
                .background(
                    tokens.colors.surface,
                    RoundedCornerShape(BotDrawerMetrics.DIALOG_RADIUS),
                )
                // Consume taps on the card so they do not reach the scrim.
                .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                .testTag(tag)
                .padding(BotDrawerMetrics.DIALOG_PADDING),
            verticalArrangement = Arrangement.spacedBy(BotDrawerMetrics.DIALOG_BODY_GAP),
        ) {
            BasicText(
                text = title,
                style = type.headline.copy(color = tokens.colors.textPrimary),
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun BotDialogCard(
    tag: String,
    title: String,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    PdshDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .widthIn(max = BotDrawerMetrics.DIALOG_MAX_WIDTH)
                .background(
                    tokens.colors.surface,
                    RoundedCornerShape(BotDrawerMetrics.DIALOG_RADIUS),
                )
                .padding(BotDrawerMetrics.DIALOG_PADDING)
                .testTag(tag),
            verticalArrangement = Arrangement.spacedBy(BotDrawerMetrics.DIALOG_BODY_GAP),
        ) {
            BasicText(
                text = title,
                style = type.headline.copy(color = tokens.colors.textPrimary),
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun BotNameField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    tag: String,
    clearTag: String?,
    clearLabel: String?,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val shape = RoundedCornerShape(BotDrawerMetrics.NAME_FIELD_RADIUS)
    Box(Modifier.fillMaxWidth()) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = type.body.copy(color = tokens.colors.textPrimary),
            cursorBrush = SolidColor(tokens.colors.primaryButton),
            modifier = Modifier
                .fillMaxWidth()
                .height(BotDrawerMetrics.NAME_FIELD_HEIGHT)
                .background(tokens.colors.surface, shape)
                .border(BotDrawerMetrics.HAIRLINE, tokens.colors.borderList, shape)
                .padding(start = BotDrawerMetrics.ROW_VERTICAL_PADDING)
                .padding(end = BotDrawerMetrics.NAME_FIELD_TRAILING)
                .semantics { contentDescription = placeholder }
                .testTag(tag),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        BasicText(
                            text = placeholder,
                            style = type.body.copy(color = tokens.colors.textPlaceholder),
                        )
                    }
                    inner()
                }
            },
        )
        if (value.isNotEmpty() && clearTag != null) {
            PdshIconButton(
                onClick = { onValueChange("") },
                size = BotDrawerMetrics.CLEAR_BUTTON,
                contentDescription = clearLabel ?: BotDrawerCopy.CLEAR_NAME,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .testTag(clearTag),
            ) {
                PdshIconView(
                    PdshIcon.CLOSE,
                    BotDrawerMetrics.MANAGE_ICON,
                    tokens.colors.textTertiary,
                    null,
                )
            }
        }
    }
}

/** The action a visible `botRow` menu item maps to; order comes from the token table. */
private enum class BotRowMenuAction { Rename, Appearance, SetMain, Hide, Delete }

private fun botRowMenuAction(item: ContextMenuItem): BotRowMenuAction? = when (item.order) {
    // `interaction.contextMenu.surfaces[botRow]` fixes this order:
    // 重命名, 修改外观, 设为主 Bot, 隐藏/取消隐藏, 删除 Bot, 最后一个 Bot 的说明行.
    0 -> BotRowMenuAction.Rename
    1 -> BotRowMenuAction.Appearance
    2 -> BotRowMenuAction.SetMain
    3 -> BotRowMenuAction.Hide
    4 -> BotRowMenuAction.Delete
    else -> null
}

/** The row status is K3's rule, fed with this roster row only. */
private fun botDrawerStatus(entry: BotRosterEntry, now: Long) =
    BotUiStateDerivation.drawerStatus(
        BotUiStateInput(
            context = BotUiContext(botID = entry.id, botName = entry.name),
            rows = emptyList(),
            now = now,
            drawer = BotDrawerState(
                isRunning = entry.isRunning,
                lastMessageAt = entry.lastMessageAt,
                unreadCount = entry.unreadCount,
                activity = entry.activity,
                fishState = entry.fishState,
            ),
        ),
        pendingApprovals = entry.pendingApprovalCount,
    )

/**
 * One system back while the drawer is open. `Dialog` installs its own callback;
 * this custom action is the panel's accessibility escape and named close
 * (`BotDrawer.swift:109-110`).
 */
private fun Modifier.customBotDrawerActions(onClose: () -> Unit): Modifier =
    this.semantics {
        customActions = listOf(
            CustomAccessibilityAction(BotDrawerCopy.CLOSE_LABEL) {
                onClose()
                true
            },
        )
    }

/** The panel clears the navigation bar, as the shell drawer does (`PdshDrawer.kt:190`). */
@Composable
private fun drawerNavigationBarInset(): androidx.compose.ui.unit.Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

private const val BOT_ROW_SURFACE: String = "botRow"

/**
 * Corner status badge projected from the Bot's existing roster snapshot
 * (`BotDrawer.swift:405-457`).
 */
internal enum class BotListBadge(
    val sfSymbol: String,
    val label: String,
) {
    THINKING("ellipsis", "思考中"),
    WORKING("wrench.fill", "执行工具中"),
    STREAMING("waveform", "回复中"),
    WAITING("exclamationmark", "等待确认"),
    SLEEPING("moon.zzz.fill", "休息中"),
    DONE("checkmark", "已完成"),
    UNREAD("circle.fill", "有未读消息"),
    ;

    companion object {
        fun from(entry: BotRosterEntry): BotListBadge? = when {
            entry.pendingApprovalCount > 0 || entry.fishState == BotFishLifecycle.ALERTING -> WAITING
            entry.isRunning -> when (entry.activity?.status) {
                BotActivityStatus.TOOL_RUNNING -> WORKING
                BotActivityStatus.STREAMING -> STREAMING
                BotActivityStatus.THINKING -> THINKING
                null -> when (entry.fishState) {
                    BotFishLifecycle.WORKING -> WORKING
                    BotFishLifecycle.SPEAKING, BotFishLifecycle.STREAMING -> STREAMING
                    else -> THINKING
                }
            }
            entry.fishState == BotFishLifecycle.DONE -> DONE
            entry.unreadCount > 0 -> UNREAD
            entry.fishState == BotFishLifecycle.SLEEPING -> SLEEPING
            else -> null
        }
    }
}

internal fun botDrawerBadgeTag(botID: String): String = "bot.drawer.badge.$botID"

/**
 * Shared by the drawer and management list (`BotDrawer.swift:462-483`): overlays the
 * 15dp circular status badge with a 1.5dp page-colored ring at the bottom-end corner.
 */
@Composable
private fun BotListAvatar(
    entry: BotRosterEntry,
    size: Dp,
    animate: Boolean,
    fish: BotFishSlot,
) {
    val tokens = LocalUiTokens.current
    val badge = remember(entry) { BotListBadge.from(entry) }
    val badgeFill = if (badge == BotListBadge.WAITING) {
        tokens.colors.warning
    } else {
        botAvatarAccentColor(entry.appearance, tokens.dark)
    }
    val badgeInk = if (tokens.dark) Color.Black else Color.White

    val hardwareAvatar = com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(entry.id, entry.name)
    Box(modifier = Modifier.size(size)) {
        if (hardwareAvatar != null) {
            com.phonedsh.ui.icon.HardwareAvatar(
                spec = hardwareAvatar,
                size = size,
                circular = true,
            )
        } else {
            fish(
                entry.fishState,
                entry.appearance,
                entry.isMainBot,
                size,
                animate,
                Modifier,
            )
        }
        if (badge != null) {
            val iconVector = remember(badge, badgeInk) { botListBadgeVector(badge, badgeInk) }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 2.dp, y = 2.dp)
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(badgeFill, CircleShape)
                    .border(1.5.dp, tokens.colors.page, CircleShape)
                    .testTag(botDrawerBadgeTag(entry.id)),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    imageVector = iconVector,
                    contentDescription = null,
                    modifier = Modifier.size(DsSpace.s8),
                )
            }
        }
    }
}

private data class BotBadgeVectorPath(val data: String, val filled: Boolean = false, val width: Float = 2.4f)

internal fun botListBadgeVector(badge: BotListBadge, tint: Color): ImageVector {
    val parts = when (badge) {
        BotListBadge.THINKING -> listOf(
            BotBadgeVectorPath("M5 9.8A2.2 2.2 0 1 0 5 14.2A2.2 2.2 0 1 0 5 9.8Z", filled = true),
            BotBadgeVectorPath("M12 9.8A2.2 2.2 0 1 0 12 14.2A2.2 2.2 0 1 0 12 9.8Z", filled = true),
            BotBadgeVectorPath("M19 9.8A2.2 2.2 0 1 0 19 14.2A2.2 2.2 0 1 0 19 9.8Z", filled = true),
        )
        BotListBadge.WORKING -> listOf(
            BotBadgeVectorPath(
                "M14.7 6.3C12.5 5.6 10.1 6.7 9.3 8.9C8.9 9.9 9.0 11.0 9.4 11.9L4.4 16.9C3.7 17.6 3.7 18.8 4.4 19.5C5.1 20.2 6.3 20.2 7.0 19.5L12.0 14.5C12.9 14.9 14.0 15.0 15.0 14.6C17.2 13.8 18.3 11.4 17.6 9.2L14.9 11.9L12.1 9.1L14.7 6.3Z",
                filled = true,
            ),
        )
        BotListBadge.STREAMING -> listOf(
            BotBadgeVectorPath("M4 10V14", width = 2.4f),
            BotBadgeVectorPath("M8 7V17", width = 2.4f),
            BotBadgeVectorPath("M12 4V20", width = 2.4f),
            BotBadgeVectorPath("M16 7V17", width = 2.4f),
            BotBadgeVectorPath("M20 10V14", width = 2.4f),
        )
        BotListBadge.WAITING -> listOf(
            BotBadgeVectorPath("M12 4.5V14.5", width = 2.8f),
            BotBadgeVectorPath("M12 17.6A1.6 1.6 0 1 0 12 20.8A1.6 1.6 0 1 0 12 17.6Z", filled = true),
        )
        BotListBadge.SLEEPING -> listOf(
            BotBadgeVectorPath(
                "M14.5 16.5C10.6 16.5 7.5 13.4 7.5 9.5C7.5 7.5 8.3 5.7 9.6 4.4C6.1 5.0 3.5 8.0 3.5 11.7C3.5 15.8 6.8 19.1 10.9 19.1C14.1 19.1 16.9 17.0 17.9 14.1C16.9 15.6 15.8 16.5 14.5 16.5Z",
                filled = true,
            ),
            BotBadgeVectorPath("M14.5 5H19.5L14.5 10H19.5", width = 2.0f),
        )
        BotListBadge.DONE -> listOf(
            BotBadgeVectorPath("M5 12.5L9.8 17.3L19 7.5", width = 2.8f),
        )
        BotListBadge.UNREAD -> listOf(
            BotBadgeVectorPath("M12 7A5 5 0 1 0 12 17A5 5 0 1 0 12 7Z", filled = true),
        )
    }
    val builder = ImageVector.Builder(
        name = "BotListBadge.${badge.name}",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    )
    parts.forEach { part ->
        builder.addPath(
            pathData = PathParser().parsePathString(part.data).toNodes(),
            fill = if (part.filled) SolidColor(tint) else null,
            stroke = if (part.filled) null else SolidColor(tint),
            strokeLineWidth = part.width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
    return builder.build()
}

/**
 * Mirrors `BotCardTheme.accent` (`BotCardKit.swift:31-68`): adjusts the Bot's coat
 * colour until it reaches >= 4.5:1 contrast against the page surface so white (light mode)
 * or black (dark mode) badge glyphs remain legible for every coat colour.
 */
internal fun botAvatarAccentColor(appearance: BotFishAppearance, dark: Boolean): Color {
    val raw = appearance.color.hex.removePrefix("#")
    val rgb = raw.toLongOrNull(16) ?: 0x1680F3L
    val r = ((rgb shr 16) and 0xFF).toFloat() / 255f
    val g = ((rgb shr 8) and 0xFF).toFloat() / 255f
    val b = (rgb and 0xFF).toFloat() / 255f
    val bgLum = if (dark) relativeLuminance(0x1C / 255f, 0x1C / 255f, 0x1E / 255f) else 1f
    if (contrastRatio(relativeLuminance(r, g, b), bgLum) >= 4.5f) {
        return Color(r, g, b, 1f)
    }
    val target = if (dark) 1f else 0f
    var lo = 0f
    var hi = 1f
    repeat(12) {
        val mid = (lo + hi) * 0.5f
        val mr = r + (target - r) * mid
        val mg = g + (target - g) * mid
        val mb = b + (target - b) * mid
        if (contrastRatio(relativeLuminance(mr, mg, mb), bgLum) >= 4.5f) {
            hi = mid
        } else {
            lo = mid
        }
    }
    return Color(
        red = (r + (target - r) * hi).coerceIn(0f, 1f),
        green = (g + (target - g) * hi).coerceIn(0f, 1f),
        blue = (b + (target - b) * hi).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

private fun relativeLuminance(r: Float, g: Float, b: Float): Float {
    fun linear(c: Float): Float =
        if (c <= 0.03928f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    return 0.2126f * linear(r) + 0.7152f * linear(g) + 0.0722f * linear(b)
}

private fun contrastRatio(l1: Float, l2: Float): Float =
    (max(l1, l2) + 0.05f) / (min(l1, l2) + 0.05f)

