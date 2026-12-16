// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.page.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.bot.attachments.BotAttachment
import com.phonedsh.bot.rows.BotApprovalDecision
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.ui.ChatMetrics
import com.phonedsh.ui.ds.DsSize
import com.phonedsh.ui.ds.DsSpace
import com.phonedsh.ui.ds.PdshAvatar
import com.phonedsh.ui.ds.PdshAvatarContent
import com.phonedsh.ui.ds.PdshAvatarSize
import com.phonedsh.ui.ds.PdshChip
import com.phonedsh.ui.ds.PdshChipVariant
import com.phonedsh.ui.ds.PdshDs
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.lib.R
import com.phonedsh.ui.i18n.PdshStrings
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.i18n.pdshString
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.bot.driver.BotChatSnapshot
import com.phonedsh.ui.bot.driver.BotDraftAttachment
import com.phonedsh.ui.bot.driver.BotModelProviderPrompt
import com.phonedsh.ui.bot.page.BotFishSlot
import com.phonedsh.ui.bot.driver.BotLiveSegment
import com.phonedsh.ui.bot.state.BotHeaderPhase
import com.phonedsh.ui.bot.state.BotUICardContent
import com.phonedsh.ui.bot.state.BotUIRendering
import com.phonedsh.ui.bot.state.BotFailedTurn
import com.phonedsh.ui.bot.state.BotFailedTurns
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.menu.ContextMenuRowState
import com.phonedsh.ui.menu.PdshContextMenu
import com.phonedsh.ui.surface.PdshChatScaffold
import com.phonedsh.ui.surface.PdshFloatingSurfaceButton
import com.phonedsh.ui.surface.PdshHeaderActionPill
import com.phonedsh.ui.surface.PdshIconButton
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.PdshAlertDialog
import kotlinx.coroutines.delay

/**
 * The Bot chat page, ported from `BotChatPage.swift:9-1096`.
 *
 * A stateless composable: every value is in [state], every gesture is a
 * callback. The model owns history, actions, settlement, counts, header
 * presence and the activity clock; this file draws them.
 *
 * @param fish the BotFish renderer slot (`BotFishSlot`); the page never imports
 *   the renderer directly.
 * @param onOpenDrawer opens the Bot drawer (lane K5b); `null` draws no leading
 *   control, matching the reference's optional `openDrawer`.
 * @param onOpenInfo opens the Bot info page (lane K5b). The header menu's four
 *   rows all route to it: K5a freezes only the two documented callbacks.
 */
@Composable
public fun BotChatPage(
    state: BotChatSnapshot,
    fish: BotFishSlot,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onAnswer: (rowID: String, optionID: String) -> Unit,
    onDismiss: (rowID: String) -> Unit,
    onApproval: (rowID: String, decision: BotApprovalDecision) -> Unit,
    onChecklistProgress: (rowID: String, done: Int, total: Int) -> Unit,
    onChecklistSend: (rowID: String, done: Int, total: Int, message: String) -> Unit,
    onLoadHistory: () -> Unit,
    onTick: () -> Unit,
    onInteraction: () -> Unit,
    onOpenInfo: () -> Unit,
    onConnectDevice: () -> Unit,
    onAttach: () -> Unit,
    onPicked: ((List<BotDraftAttachment>, List<String>) -> Unit)? = null,
    onRemoveAttachment: (Int) -> Unit,
    onDismissAttachmentNotice: () -> Unit,
    onOpenDrawer: (() -> Unit)? = null,
    onOpenDocument: ((BotRow) -> Unit)? = null,
    onOpenPath: (String) -> Unit = {},
    onOpenUrl: (String) -> Unit = {},
    onSelectBot: (String) -> Unit = {},
    deviceCardActions: BotDeviceCardActions = BotDeviceCardActions(
        onOpenBot = onSelectBot,
        onOpenDiscover = onConnectDevice,
    ),
    peerAppearance: (String) -> com.phonedsh.bot.profile.BotFishAppearance? = { null },
    peerIsMainBot: (String) -> Boolean = { false },
    peerReaction: (String) -> com.phonedsh.ui.bot.state.BotFishReaction? = { null },
    hasOnlineDevices: Boolean = false,
    onConfigureModelProvider: (() -> Unit)? = null,
    onDismissModelProviderPrompt: () -> Unit = {},
    onOpenSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Opens the meeting transcript from the live caption dock; null hides the pill. */
    onOpenTranscript: (() -> Unit)? = null,
    languageId: String? = null,
    /** Direct prompt submission for hardware welcome chips and welcome-card chat connect. */
    onQuickPrompt: ((String) -> Unit)? = null,
    /** Enables the initial device welcome card for unbound main Bot / device-hub sessions. */
    showDeviceWelcomeCard: Boolean = false,
    isDeviceBot: Boolean = false,
    boundDeviceCount: Int = 0,
) {
    val pageActive = LocalBotPageActive.current
    val tokens = LocalUiTokens.current
    var sourceRow by remember { mutableStateOf<BotRow?>(null) }
    var documentRow by remember { mutableStateOf<BotRow?>(null) }
    var welcomeDeviceCardDismissed by remember(state.context.botID) { mutableStateOf(false) }
    val submitQuickPrompt: (String) -> Unit = { prompt ->
        onInteraction()
        if (onQuickPrompt != null) {
            onQuickPrompt(prompt)
        } else {
            onDraftChange(prompt)
            onSend()
        }
    }
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    val shouldShowDeviceWelcomeCard = showDeviceWelcomeCard &&
        !welcomeDeviceCardDismissed &&
        state.runningTurnID == null &&
        state.rows.none { it.role == "user" } && (
            state.context.botID == com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_PRESET_ID ||
                (state.isMainBot && !isDeviceBot && boundDeviceCount == 0)
            )
    val transcriptState = rememberLazyListState()
    val liveSplit = state.liveInsertIndex.coerceIn(0, state.rows.size)
    val beforeLiveRows = remember(state.rows, liveSplit) { state.rows.take(liveSplit) }
    val afterLiveRows = remember(state.rows, liveSplit) { state.rows.drop(liveSplit) }

    val visibleRows = remember(state.rows) { BotUIRendering.visibleRows(state.rows) }
    val visibleRowIds = remember(visibleRows) { visibleRows.mapTo(HashSet()) { it.id } }
    val visibleLiveSplit = remember(state.rows, state.liveInsertIndex, visibleRowIds) {
        val rawSplit = state.liveInsertIndex.coerceIn(0, state.rows.size)
        state.rows.take(rawSplit).count { it.id in visibleRowIds }
    }

    // One row slot shared by the two sides of the live text. Keeping the row
    // composable and its key identical across the split is what keeps a
    // closing card's state (tap pending, expanded detail) while the live turn
    // hands over to its durable answer.
    val failedTurns = remember(state.rows) { BotFailedTurns.derive(state.rows) }
    val regeneration = remember(state.rows) { BotFailedTurns.regeneration(state.rows) }
    val turnIdle = state.runningTurnID == null && !state.awaitingTurn && state.live == null
    val liveHasContent = state.live?.let { live ->
        botAnswerHasContent(live.buffer) ||
            live.segments.any { it is BotLiveSegment.Text && botAnswerHasContent(it.text) }
    } == true
    val streamingHasContent = state.streamingText?.let { botAnswerHasContent(it) } == true
    val gaps = remember(visibleRows, failedTurns, visibleLiveSplit, liveHasContent, streamingHasContent) {
        botTranscriptGaps(
            senders = visibleRows.map { row ->
                when {
                    failedTurns[row.id] != null -> BotRowSender.STATUS
                    row.role == "user" -> BotRowSender.USER
                    BotAgentCommRendering.presentation(row) != null -> BotRowSender.PEER
                    else -> BotRowSender.BOT
                }
            },
            liveSplit = visibleLiveSplit,
            liveContent = liveHasContent,
            streamingContent = streamingHasContent,
        )
    }
    val rowIndexById = remember(visibleRows) { visibleRows.withIndex().associate { it.value.id to it.index } }
    val transcriptRow: @Composable (BotRow) -> Unit = { row ->
        val regen = regeneration?.takeIf { turnIdle && it.answerRowID == row.id }
        BotTranscriptRow(
            onRegenerate = regen?.let { target -> { submitQuickPrompt(target.userText) } },
            gapBefore = rowIndexById[row.id]?.let { gaps.rows.getOrNull(it) } ?: DsSpace.s0,
            failedTurn = failedTurns[row.id],
            onRetryTurn = submitQuickPrompt,
            onFailedSettings = onConfigureModelProvider,
            row = row,
            state = state,
            fish = fish,
            pageActive = pageActive,
            onAnswer = onAnswer,
            onDismiss = onDismiss,
            onApproval = onApproval,
            onChecklistProgress = onChecklistProgress,
            onChecklistSend = onChecklistSend,
            onOpenDocument = { target ->
                if (onOpenDocument != null) onOpenDocument(target) else documentRow = target
            },
            onOpenPath = onOpenPath,
            onOpenUrl = onOpenUrl,
            onSelectBot = onSelectBot,
            deviceCardActions = deviceCardActions,
            peerAppearance = peerAppearance,
            peerIsMainBot = peerIsMainBot,
            peerReaction = peerReaction,
            onInteraction = onInteraction,
            onViewSource = { sourceRow = it },
        )
    }

    // The activity-line clock parks at the model's next deadline instead of
    // polling: one wake per rotation, pending swap or minute boundary.
    LaunchedEffect(state.activityLine.nextDeadline) {
        val deadline = state.activityLine.nextDeadline ?: return@LaunchedEffect
        val wait = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        delay(wait)
        onTick()
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Read `nearBottomState.value` only inside effects so scroll-offset ticks
    // never trigger outer `BotChatPage` recompositions at 120Hz (BUG-AND-751).
    val nearBottomState = remember(transcriptState) {
        derivedStateOf {
            val info = transcriptState.layoutInfo
            if (info.totalItemsCount == 0) return@derivedStateOf true
            val tail = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            tail.index >= info.totalItemsCount - 2
        }
    }
    // Auto-scroll follows new content only while the reader was at the tail when
    // their last scroll ended; a sent user message always follows. The jump
    // button (not a forced scroll) is how a reader who scrolled up gets back.
    val stickToBottom = remember(transcriptState) { mutableStateOf(true) }
    LaunchedEffect(transcriptState) {
        snapshotFlow { transcriptState.isScrollInProgress }.collect { inProgress ->
            if (!inProgress) stickToBottom.value = nearBottomState.value
        }
    }
    // The live turn can be inserted before the closing card, so the last row
    // is no longer necessarily at `rows.lastIndex` in the LazyColumn. Count
    // the optional history/empty items and the live items explicitly.
    val leadingItems = (if (state.hasMoreHistory) 1 else 0) +
        (if (state.isEmpty) 1 else 0)
    val liveItems = (if (state.live != null) 1 else 0) +
        (if (state.streamingText?.isNotBlank() == true) 1 else 0)
    LaunchedEffect(
        visibleRows.size,
        visibleRows.lastOrNull()?.id,
        state.live?.segments?.size,
        state.live?.buffer,
        state.streamingText,
        state.settlements.keys,
        visibleLiveSplit,
        state.hasMoreHistory,
        state.isEmpty,
    ) {
        if (visibleRows.isNotEmpty() &&
            (stickToBottom.value || visibleRows.last().role == "user")
        ) {
            val liveSplit = visibleLiveSplit.coerceIn(0, visibleRows.size)
            val lastRowIndex = leadingItems +
                (if (liveSplit < visibleRows.size) liveItems else 0) +
                visibleRows.lastIndex
            transcriptState.scrollToItem(lastRowIndex)
        }
    }

    PdshChatScaffold(
        modifier = modifier,
        pageColor = tokens.colors.page,
        topChrome = {
            BotHeader(
                state = state,
                fish = fish,
                pageActive = pageActive,
                hasOnlineDevices = hasOnlineDevices,
                onOpenDrawer = onOpenDrawer,
                onOpenInfo = onOpenInfo,
                onConnectDevice = onConnectDevice,
                onOpenSettings = onOpenSettings,
                onInteraction = onInteraction,
            )
        },
        bottomChrome = {
            Column(modifier = Modifier.fillMaxWidth()) {
                state.modelProviderPrompt?.let { prompt ->
                    BotModelProviderPromptBanner(
                        prompt = prompt,
                        onConfigure = {
                            onDismissModelProviderPrompt()
                            onConfigureModelProvider?.invoke()
                        },
                        onDismiss = onDismissModelProviderPrompt,
                    )
                }
                // #250: the fixed-height band stays mounted so starting/settling a
                // turn never shifts the transcript or the composer.
                BotActivityBubbleBand(
                    visible = state.presence.line != null,
                    text = pdshLocalize(state.activityLine.text),
                    category = state.presence.line?.category,
                    quiet = state.presence.lineIsQuiet,
                    problem = state.presence.lineIsProblem,
                    pageActive = pageActive,
                    activity = state.presence.line,
                    turnActive = state.presence.phase == BotHeaderPhase.WORKING,
                )
                com.phonedsh.ui.surface.LiveVoiceCaptionDock(
                    streamingOutputText = state.streamingText.orEmpty(),
                    modifier = Modifier.padding(horizontal = DsSpace.s12),
                    onOpenTranscript = onOpenTranscript,
                    languageId = languageId,
                )
                BotComposer(
                    state = state,
                    onDraftChange = onDraftChange,
                    onSend = onSend,
                    onStop = onStop,
                    onAttach = onAttach,
                    onPicked = onPicked,
                    onRemoveAttachment = onRemoveAttachment,
                    onDismissAttachmentNotice = onDismissAttachmentNotice,
                    onInteraction = onInteraction,
                )
            }
        },
    ) { chromePadding ->
        val bottomInset = chromePadding.calculateBottomPadding()
        LaunchedEffect(bottomInset) {
            if (state.rows.isNotEmpty() && nearBottomState.value && !transcriptState.isScrollInProgress) {
                val lastRowIndex = leadingItems +
                    (if (liveSplit < state.rows.size) liveItems else 0) +
                    state.rows.lastIndex
                transcriptState.scrollToItem(lastRowIndex)
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(focus, keyboard) {
                    detectTapGestures(onTap = { focus.clearFocus(); keyboard?.hide() })
                },
        ) {
            LazyColumn(
                state = transcriptState,
                modifier = Modifier.fillMaxSize().testTag(BotChatTags.TRANSCRIPT),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    top = chromePadding.calculateTopPadding() + HomeMetrics.BLOCK_GAP_PT.dp,
                    bottom = bottomInset + BotChatMetrics.TRANSCRIPT_BOTTOM_PAD_PT.dp,
                ),
            ) {
                if (state.hasMoreHistory) {
                    item(key = "history-loader", contentType = "history-loader") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = BotChatMetrics.ROW_MIN_HEIGHT_PT.dp)
                                .clickable(
                                    enabled = !state.loadingHistory,
                                    role = Role.Button,
                                    onClick = onLoadHistory,
                                )
                                .testTag(BotChatTags.HISTORY_LOADER),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = pdshString(
                                    if (state.loadingHistory) R.string.pdsh_bot_loading_history
                                    else R.string.pdsh_bot_load_history,
                                ),
                                style = LocalUiType.current.caption.copy(
                                    color = tokens.colors.textTertiary),
                            )
                        }
                    }
                }
                if (state.isEmpty) {
                    item(key = "empty", contentType = "empty") {
                        Box(
                            modifier = Modifier
                                .fillParentMaxHeight(0.90f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            BotEmptyState(
                                state = state,
                                fish = fish,
                                pageActive = pageActive,
                                isEnglish = isEnglish,
                                showDeviceWelcomeCard = shouldShowDeviceWelcomeCard,
                                onQuickPrompt = submitQuickPrompt,
                                onConnectDevice = onConnectDevice,
                                onDismissWelcomeCard = { welcomeDeviceCardDismissed = true },
                            )
                        }
                    }
                }
                val liveSplit = visibleLiveSplit.coerceIn(0, visibleRows.size)
                items(visibleRows.take(liveSplit), key = { it.id }, contentType = ::botRowContentType) { row ->
                    transcriptRow(row)
                }
                state.live?.let { live ->
                    item(key = "live-turn", contentType = "live-turn") {
                        BotLiveTurnView(live, gapBefore = gaps.live)
                    }
                }
                state.streamingText?.takeIf { botAnswerHasContent(it) }?.let { streaming ->
                    item(key = "live-stream", contentType = "live-stream") {
                        BotAnswerBubble(
                            text = streaming,
                            streaming = true,
                            modifier = Modifier
                                .padding(horizontal = HomeMetrics.contentInset)
                                .padding(top = gaps.streaming)
                                .testTag(BotChatTags.STREAMING_TEXT),
                        )
                    }
                }
                items(visibleRows.drop(liveSplit), key = { it.id }, contentType = ::botRowContentType) { row ->
                    transcriptRow(row)
                }
                if (!state.isEmpty && shouldShowDeviceWelcomeCard) {
                    item(key = "welcome-device-card", contentType = "welcome-device-card") {
                        BotDeviceWelcomeCard(
                            onScanNearby = onConnectDevice,
                            onChatConnect = {
                                submitQuickPrompt(
                                    if (isEnglish) "Scan nearby devices I can connect" else "帮我扫描附近可以连接的设备",
                                )
                            },
                            onDismiss = { welcomeDeviceCardDismissed = true },
                            modifier = Modifier
                                .padding(horizontal = HomeMetrics.contentInset)
                                .padding(top = DsSpace.gapRelated),
                        )
                    }
                }
                item(key = "transcript-bottom", contentType = "transcript-bottom") {
                    Spacer(Modifier.height(BotChatMetrics.GAP_1_PT.dp))
                }
            }
            BotJumpToLatest(
                state = transcriptState,
                rowCount = visibleRows.size,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = DsSpace.s8, bottom = bottomInset + DsSpace.gapRelated),
            )
        }
    }

    sourceRow?.let { row ->
        BotSourceDialog(row = row, onDismiss = { sourceRow = null })
    }
    documentRow?.let { row ->
        BotDocumentPreview(row = row, onDismiss = { documentRow = null })
    }
}

// --------------------------------------------------------------------- header

@Composable
private fun BotHeader(
    state: BotChatSnapshot,
    fish: BotFishSlot,
    pageActive: Boolean,
    hasOnlineDevices: Boolean,
    onOpenDrawer: (() -> Unit)?,
    onOpenInfo: () -> Unit,
    onConnectDevice: () -> Unit,
    onOpenSettings: (() -> Unit)?,
    onInteraction: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(
                top = HomeMetrics.navTop,
                start = HomeMetrics.chromeInset,
                end = HomeMetrics.chromeInset,
            )
            .height(HomeMetrics.navButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onOpenDrawer != null) {
            PdshFloatingSurfaceButton(
                onClick = {
                    onInteraction()
                    onOpenDrawer()
                },
                contentDescription = pdshString(R.string.pdsh_bot_drawer_open),
                modifier = Modifier
                    .size(HomeMetrics.navButton)
                    .testTag(BotChatTags.DRAWER_OPEN),
            ) {
                PdshIconView(
                    icon = PdshIcon.CHAT_DRAWER,
                    size = HomeMetrics.navIcon,
                    tint = tokens.colors.primaryButton,
                    contentDescription = null,
                )
            }
            Spacer(
                Modifier.width(
                    HomeMetrics.navPillWidth - HomeMetrics.navButton,
                ),
            )
        } else {
            Spacer(Modifier.width(HomeMetrics.navPillWidth))
        }
        // Grok-style: one centered Bot capsule (bot-chat.md §6); the leading
        // spacer mirrors the trailing pill so it sits on the screen center.
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            PdshFloatingSurfaceButton(
                onClick = {
                    onInteraction()
                    onOpenInfo()
                },
                shape = RoundedCornerShape(percent = 50),
                contentDescription = pdshString(R.string.pdsh_bot_info_open),
                modifier = Modifier
                    .height(HomeMetrics.navButton)
                    .testTag(BotChatTags.INFO_OPEN),
            ) {
                Row(
                    modifier = Modifier.padding(
                        start = BotChatMetrics.HEADER_NAME_PAD_LEADING_PT.dp,
                        end = BotChatMetrics.HEADER_NAME_PAD_TRAILING_PT.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp),
                ) {
                    val headerHardwareAvatar = com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(
                        state.context.botID,
                        state.botName,
                    )
                    if (headerHardwareAvatar != null) {
                        com.phonedsh.ui.icon.HardwareAvatar(
                            spec = headerHardwareAvatar,
                            size = BotChatMetrics.HEADER_AVATAR_PT.dp,
                            circular = true,
                        )
                    } else {
                        fish(
                            state.presence.fishState,
                            state.appearance,
                            state.isMainBot,
                            BotChatMetrics.HEADER_AVATAR_PT.dp,
                            !pageActive,
                            // Grok-style avatar disc: the circle, not the
                            // cut-out figure, is what lines up in the capsule.
                            Modifier
                                .size(BotChatMetrics.HEADER_AVATAR_PT.dp)
                                .background(
                                    botHeaderAvatarDisc(state.appearance.color),
                                    androidx.compose.foundation.shape.CircleShape,
                                ),
                        )
                    }
                    BasicText(
                        text = if (headerHardwareAvatar != null) botHeaderShortName(state.botName) else state.botName,
                        style = LocalUiType.current.body.copy(
                            fontSize = BotChatMetrics.HEADER_NAME_SIZE_PT.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        PdshHeaderActionPill(
            hasOnlineDevices = hasOnlineDevices,
            onDeviceClick = {
                onInteraction()
                onConnectDevice()
            },
            onMenuClick = {
                onInteraction()
                onOpenSettings?.invoke()
            },
            deviceTestTag = BotChatTags.CONNECT_DEVICE,
            menuTestTag = BotChatTags.HEADER_MENU,
            leadingIcon = PdshIcon.DEVICE_RADIO,
            trailingIcon = PdshIcon.CHAT_MORE,
            leadingContentDescription = pdshString(R.string.pdsh_tab_discover),
            menuContentDescription = pdshString(R.string.pdsh_settings_title),
            showOnlineDot = hasOnlineDevices,
            deviceIconSize = BotChatMetrics.HEADER_PILL_ICON_PT.dp,
            menuIconSize = BotChatMetrics.HEADER_MENU_ICON_PT.dp,
            deviceDotSize = BotChatMetrics.HEADER_DEVICE_DOT_PT.dp,
            deviceDotInset = ChatMetrics.CHAT_DEVICE_STATUS_INSET_PT.dp,
            deviceDotBorder = BotChatMetrics.HEADER_DEVICE_DOT_BORDER_PT.dp,
        )
    }
}

/**
 * Header-capsule name for a hardware Bot (bot-chat.md §6): the stored name is
 * kept everywhere else; the capsule drops the model/serial suffix after the
 * first separator. Mirrors `BotHeaderName.short` on iOS.
 */
/**
 * The header avatar's disc: a light tint of the Bot's own colour (16%); a
 * white Bot gets a neutral 5% grey so the disc still shows on the white
 * capsule. Mirrors iOS `BotChatPage.headerAvatarDisc`.
 */
internal fun botHeaderAvatarDisc(color: com.phonedsh.bot.profile.BotFishColor): androidx.compose.ui.graphics.Color =
    if (color == com.phonedsh.bot.profile.BotFishColor.WHITE) {
        androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.05f)
    } else {
        com.phonedsh.ui.bot.page.appearance.swatchColor(color).copy(alpha = 0.16f)
    }

internal fun botHeaderShortName(name: String): String {
    val separators = charArrayOf('-', '(', '（', '·', '_', '/')
    val head = name.split(*separators).firstOrNull { it.isNotBlank() } ?: name
    return head.trim().ifEmpty { name }
}

// --------------------------------------------------------------- empty state

@Composable
private fun BotEmptyState(
    state: BotChatSnapshot,
    fish: BotFishSlot,
    pageActive: Boolean,
    isEnglish: Boolean = false,
    showDeviceWelcomeCard: Boolean = false,
    onQuickPrompt: (String) -> Unit = {},
    onConnectDevice: () -> Unit = {},
    onDismissWelcomeCard: () -> Unit = {},
) {
    val tokens = LocalUiTokens.current
    val emptyHardwareAvatar = com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(
        state.context.botID,
        state.botName,
    )
    val hardwareWelcome = emptyHardwareAvatar?.let { hardwareBotWelcomeContent(it, isEnglish) }
    val deviceHubDesc = if (state.context.botID == com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_PRESET_ID) {
        if (isEnglish) {
            "Discover, pair, and manage your nearby smart hardware."
        } else {
            com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_DESCRIPTION
        }
    } else {
        null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HomeMetrics.contentInset)
            .padding(vertical = BotChatMetrics.EMPTY_VERTICAL_PAD_PT.dp)
            .testTag(BotChatTags.EMPTY),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (emptyHardwareAvatar != null) {
            PdshAvatar(
                content = PdshAvatarContent.Hardware(emptyHardwareAvatar),
                size = PdshAvatarSize.Hero,
                circular = true,
            )
        } else {
            fish(
                state.fishState,
                state.appearance,
                state.isMainBot,
                BotChatMetrics.EMPTY_AVATAR_PT.dp,
                !pageActive,
                Modifier.size(BotChatMetrics.EMPTY_AVATAR_PT.dp),
            )
        }
        Spacer(Modifier.height(DsSpace.gapRelated))
        BasicText(
            text = pdshString(R.string.pdsh_bot_empty_title, state.botName),
            style = PdshDs.type.headline.copy(
                color = PdshDs.colors.textPrimary,
                textAlign = TextAlign.Center,
            ),
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(DsSpace.gapRelated))
        BasicText(
            text = hardwareWelcome?.description ?: deviceHubDesc ?: pdshString(R.string.pdsh_bot_empty_body),
            style = PdshDs.type.secondary.copy(
                color = PdshDs.colors.textSecondary,
                textAlign = TextAlign.Center,
            ),
            modifier = Modifier.widthIn(max = DsSize.emptyStateMaxWidth),
        )
        if (hardwareWelcome != null && hardwareWelcome.prompts.isNotEmpty()) {
            Spacer(Modifier.height(DsSpace.s14))
            Column(
                modifier = Modifier.widthIn(max = DsSize.emptyStateMaxWidth),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                var chipIndex = 0
                hardwareWelcome.prompts.chunked(2).forEach { rowPrompts ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(DsSpace.gapRelated, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        rowPrompts.forEach { prompt ->
                            val idx = chipIndex++
                            PdshChip(
                                label = prompt,
                                onClick = { onQuickPrompt(prompt) },
                                variant = PdshChipVariant.Action,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .testTag("pdsh.bot.empty.prompt.$idx"),
                            )
                        }
                    }
                }
            }
        } else if (showDeviceWelcomeCard) {
            Spacer(Modifier.height(DsSpace.s14))
            BotDeviceWelcomeCard(
                onScanNearby = onConnectDevice,
                onChatConnect = {
                    onQuickPrompt(
                        if (isEnglish) "Scan nearby devices I can connect" else "帮我扫描附近可以连接的设备",
                    )
                },
                onDismiss = onDismissWelcomeCard,
            )
        }
    }
}

private data class HardwareBotWelcomeContent(
    val description: String,
    val prompts: List<String>,
)

private fun hardwareBotWelcomeContent(
    spec: com.phonedsh.ui.icon.HardwareAvatarSpec,
    english: Boolean,
): HardwareBotWelcomeContent {
    val isMetalio = spec.seedKey.contains("metalio", ignoreCase = true) ||
        spec.label.contains("metalio", ignoreCase = true) ||
        spec.brand == com.phonedsh.ui.icon.HardwareAvatarBrand.ESPRESSIF
    return when {
        isMetalio -> HardwareBotWelcomeContent(
            description = if (english) {
                "Connected to your Metalio E-Ink 4 Plus. Tell me what e-ink app you'd like — I'll write C, compile an ESP32 ELF offline, and install it wirelessly."
            } else {
                "已连上你的 Metalio 墨水屏。直接告诉我你想做的墨水屏应用，我来写 C 代码、离线编译成 ELF 并无线安装到设备。"
            },
            prompts = if (english) {
                listOf("List installed Metalio apps", "Build a Pomodoro e-ink app", "Make a wooden fish counter app", "Check Metalio storage")
            } else {
                listOf("看看墨水屏里装了哪些应用", "帮我写个墨水屏番茄钟应用", "做一个墨水屏电子木鱼", "查看墨水屏剩余存储")
            },
        )
        spec.brand == com.phonedsh.ui.icon.HardwareAvatarBrand.XIAOZHI_LINK -> HardwareBotWelcomeContent(
            description = if (english) {
                "Connected to your XiaoZhi Link. Wake me by voice or ask me to control lighting, inspect status, and assist on your phone."
            } else {
                "已连上你的小智Link 硬件。你可以直接语音唤醒我，或在对话里控制灯效、查看板子状态与联动手机。"
            },
            prompts = if (english) {
                listOf("Turn on breathing LED", "Check connection status", "List board tools", "Run a voice prompt test")
            } else {
                listOf("打开呼吸灯效", "查一下当前连接状态", "看看板子支持哪些工具", "测试一次语音播报")
            },
        )
        spec.brand == com.phonedsh.ui.icon.HardwareAvatarBrand.ANDROID_TV -> HardwareBotWelcomeContent(
            description = if (english) {
                "Connected to your Android TV. Ask me to open apps, change volume, or drive it with motion remote."
            } else {
                "已连上你的 Android 电视。可以直接让我打开应用、调整音量，或用体感遥控操作电视。"
            },
            prompts = if (english) {
                listOf("Open Netflix", "Turn the volume up", "List installed TV apps", "Open motion remote")
            } else {
                listOf("打开 Netflix", "把音量调大一点", "看看电视上装了哪些应用", "打开体感遥控")
            },
        )
        else -> HardwareBotWelcomeContent(
            description = if (english) {
                "I'm your dedicated hardware assistant. Ask me to check status, control your device, or run tasks on your phone."
            } else {
                "我是你的专属硬件助手，可以直接帮你查看设备状态、控制外设并联动手机任务。"
            },
            prompts = if (english) {
                listOf("Check device status", "Reconnect the device", "What can this device do", "Manage bound devices")
            } else {
                listOf("查看当前设备状态", "重新连接一次", "这台设备能做什么", "帮我管理已绑定设备")
            },
        )
    }
}

// ---------------------------------------------------------------- transcript

private fun botRowContentType(row: BotRow): String = when {
    BotAgentCommRendering.presentation(row) != null -> "comm"
    row.body.type == BotRowBodyType.TEXT -> if (row.role == "user") "text-user" else "text-bot"
    else -> "card:${row.body.type.name}"
}

@Composable
private fun BotTranscriptRow(
    gapBefore: androidx.compose.ui.unit.Dp,
    failedTurn: BotFailedTurn?,
    onRetryTurn: (String) -> Unit,
    onFailedSettings: (() -> Unit)?,
    row: BotRow,
    state: BotChatSnapshot,
    fish: BotFishSlot,
    pageActive: Boolean,
    onAnswer: (String, String) -> Unit,
    onDismiss: (String) -> Unit,
    onChecklistProgress: (String, Int, Int) -> Unit,
    onChecklistSend: (String, Int, Int, String) -> Unit,
    onApproval: (String, BotApprovalDecision) -> Unit,
    onOpenDocument: (BotRow) -> Unit,
    onOpenPath: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onSelectBot: (String) -> Unit,
    deviceCardActions: BotDeviceCardActions,
    peerAppearance: (String) -> com.phonedsh.bot.profile.BotFishAppearance?,
    peerIsMainBot: (String) -> Boolean,
    peerReaction: (String) -> com.phonedsh.ui.bot.state.BotFishReaction?,
    onInteraction: () -> Unit,
    onViewSource: (BotRow) -> Unit,
    onRegenerate: (() -> Unit)? = null,
) {
    val comm = remember(row) { BotAgentCommRendering.presentation(row) }
    when {
        failedTurn != null -> {
            BotTurnFailedRow(
                turn = failedTurn,
                onRetry = onRetryTurn,
                onSettings = onFailedSettings,
                modifier = Modifier
                    .padding(horizontal = HomeMetrics.contentInset)
                    .padding(top = gapBefore),
            )
        }
        comm != null -> {
            BotAgentCommRow(
                presentation = comm,
                appearance = comm.peerID?.let(peerAppearance),
                crowned = comm.peerID?.let(peerIsMainBot) == true,
                reaction = comm.peerID?.let(peerReaction),
                fish = fish,
                onSelectBot = onSelectBot,
                modifier = Modifier
                    .padding(horizontal = HomeMetrics.contentInset)
                    .padding(top = gapBefore),
            )
        }
        row.body.type == BotRowBodyType.TEXT -> {
            BotMessageContextMenu(row = row, onViewSource = onViewSource, onRegenerate = onRegenerate) {
                BotTextRow(
                    row = row,
                    modifier = Modifier
                        .padding(horizontal = HomeMetrics.contentInset)
                        .padding(top = gapBefore),
                )
            }
        }
        else -> {
            val card = remember(row) { BotUICardContent.parse(row) } ?: return
            BotCardView(
                row = row,
                card = card,
                state = state,
                onAnswer = onAnswer,
                onDismiss = onDismiss,
                onChecklistProgress = onChecklistProgress,
                onChecklistSend = onChecklistSend,
                onApproval = onApproval,
                onOpenDocument = onOpenDocument,
                onOpenPath = onOpenPath,
                onOpenUrl = onOpenUrl,
                onInteraction = onInteraction,
                deviceCardActions = deviceCardActions,
                modifier = Modifier
                    .padding(horizontal = HomeMetrics.contentInset)
                    .padding(top = gapBefore),
            )
        }
    }
}

@Composable
private fun BotTextRow(
    row: BotRow,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val isUser = row.role == "user"
    val text = (row.body["text"] as? com.phonedsh.agentcore.JsonString)?.value ?: ""
    val attachments = remember(row, isUser) {
        if (isUser) {
            com.phonedsh.ui.bot.state.BotUIAttachmentParser.parseList(row.body["attachments"])
        } else {
            emptyList()
        }
    }
    if (isUser) {
        BotContentWidth(
            ratio = BotChatMetrics.USER_BUBBLE_RATIO,
            trailing = true,
            modifier = modifier,
        ) {
            Column(
                modifier = Modifier
                    .background(
                        tokens.colors.userBubble,
                        RoundedCornerShape(
                            topStart = HomeMetrics.bubbleRadius,
                            topEnd = 0.dp,
                            bottomEnd = HomeMetrics.bubbleRadius,
                            bottomStart = HomeMetrics.bubbleRadius,
                        ),
                    )
                    .padding(
                        horizontal = BotChatMetrics.BUBBLE_PAD_H_PT.dp,
                        vertical = BotChatMetrics.BUBBLE_PAD_V_PT.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp),
            ) {
                if (text.isNotEmpty()) {
                    BasicText(
                        text = text,
                        style = LocalUiType.current.body.copy(
                            fontSize = HomeMetrics.BODY_SIZE_PT.sp,
                            lineHeight = HomeMetrics.BODY_LINE_PT.sp,
                            color = tokens.colors.textPrimary,
                        ),
                    )
                }
                attachments.forEach { attachment ->
                    BotUserAttachmentCard(attachment)
                }
            }
        }
    } else {
        BotAnswerBubble(text = text, streaming = false, modifier = modifier)
    }
}

/** The user row's attached-file card (`BotChatPage.swift:917-947`). */
@Composable
private fun BotUserAttachmentCard(attachment: BotAttachment) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.colors.surface, RoundedCornerShape(BotChatMetrics.GAP_10_PT.dp))
            .border(BotChatMetrics.HAIRLINE_PT.dp, tokens.colors.borderList, RoundedCornerShape(BotChatMetrics.GAP_10_PT.dp))
            .padding(BotChatMetrics.ATTACHMENT_CARD_PAD_PT.dp)
            .testTag(BotChatTags.MESSAGE_ATTACHMENT),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp),
    ) {
        Box(
            modifier = Modifier
                .size(BotChatMetrics.ATTACHMENT_ICON_BOX_PT.dp)
                .background(
                    tokens.colors.surface,
                    RoundedCornerShape(BotChatMetrics.ATTACHMENT_ICON_RADIUS_PT.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(
                BotCardFileIcon.icon(attachment.name, attachment.mimeType),
                BotChatMetrics.ICON_15_PT.dp,
                tokens.colors.textPrimary,
                null,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_1_PT.dp)) {
            BasicText(
                text = attachment.name,
                style = LocalUiType.current.body.copy(
                    fontSize = BotChatMetrics.ATTACHMENT_NAME_SIZE_PT.sp,
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = "${sizeLabel(attachment.size)} · ${pdshLocalize(kindLabel(attachment.kind))}",
                style = LocalUiType.current.caption.copy(
                    fontSize = BotChatMetrics.ATTACHMENT_META_SIZE_PT.sp,
                    color = tokens.colors.textSecondary,
                ),
            )
        }
    }
}

private fun sizeLabel(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0) "${value.toInt()} ${units[unit]}"
    else String.format("%.1f %s", value, units[unit])
}

private fun kindLabel(kind: String): String = when (kind) {
    "image" -> "图片"
    "audio" -> "音频"
    "video" -> "视频"
    "pdf" -> "PDF"
    "markdown" -> "Markdown"
    "table" -> "表格"
    "json" -> "JSON"
    "document" -> "文档"
    "archive" -> "压缩包"
    else -> "文件"
}

/** The Bot's own words (`BotChatPage.swift:952-975`). */
@Composable
internal fun BotAnswerBubble(
    text: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    BotContentWidth(modifier = modifier) {
        Box(
            modifier = Modifier
                .background(
                    tokens.colors.surface,
                    RoundedCornerShape(
                        topStart = HomeMetrics.bubbleRadius,
                        topEnd = HomeMetrics.bubbleRadius,
                        bottomEnd = HomeMetrics.bubbleRadius,
                        bottomStart = 0.dp,
                    ),
                )
                .border(
                    BotChatMetrics.HAIRLINE_PT.dp,
                    tokens.colors.borderList,
                    RoundedCornerShape(
                        topStart = HomeMetrics.bubbleRadius,
                        topEnd = HomeMetrics.bubbleRadius,
                        bottomEnd = HomeMetrics.bubbleRadius,
                        bottomStart = 0.dp,
                    ),
                )
                .padding(
                    horizontal = BotChatMetrics.BUBBLE_PAD_H_PT.dp,
                    vertical = BotChatMetrics.BUBBLE_PAD_V_PT.dp,
                ),
        ) {
            BasicText(
                text = text,
                style = LocalUiType.current.body.copy(
                    fontSize = HomeMetrics.BODY_SIZE_PT.sp,
                    lineHeight = HomeMetrics.BODY_LINE_PT.sp,
                    color = tokens.colors.textPrimary,
                ),
            )
        }
    }
}

/** True for a non-blank answer chunk (`BotChatPage.swift:958-960`). */
internal fun botAnswerHasContent(text: String): Boolean = text.trim().isNotEmpty()

// ------------------------------------------------------------------ composer

@Composable
private fun BotComposer(
    state: BotChatSnapshot,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onAttach: () -> Unit,
    onPicked: ((List<BotDraftAttachment>, List<String>) -> Unit)? = null,
    onRemoveAttachment: (Int) -> Unit,
    onDismissAttachmentNotice: () -> Unit,
    onInteraction: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var picking by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    val isExpanded = inputFocused || state.draft.isNotEmpty() || state.draftAttachments.isNotEmpty()
    val canSend = !state.importingAttachments && (state.draft.trim().isNotEmpty() || state.draftAttachments.isNotEmpty())
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = HomeMetrics.chromeInset,
                end = HomeMetrics.chromeInset,
                top = BotChatMetrics.COMPOSER_TOP_PAD_PT.dp,
                bottom = BotChatMetrics.COMPOSER_BOTTOM_PAD_PT.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp),
    ) {
        if (state.draftAttachments.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().height(BotChatMetrics.CHIP_TRAY_HEIGHT_PT.dp),
                horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp),
            ) {
                itemsIndexed(
                    items = state.draftAttachments,
                    key = { _, item -> item.id },
                    contentType = { _, _ -> "attachment-chip" },
                ) { index, item ->
                    BotAttachmentChip(
                        item = item,
                        index = index,
                        onRemove = { onRemoveAttachment(index) },
                    )
                }
            }
        }
        if (state.attachmentNotice != null) {
            Row(
                modifier = Modifier.fillMaxWidth().testTag(BotChatTags.COMPOSER_ATTACHMENT_NOTICE),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_6_PT.dp),
            ) {
                PdshIconView(PdshIcon.WARNING, BotChatMetrics.GAP_12_PT.dp, tokens.colors.pageDanger, null)
                BasicText(
                    text = pdshLocalize(state.attachmentNotice),
                    style = LocalUiType.current.caption.copy(color = tokens.colors.pageDanger),
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                )
                PdshIconButton(
                    onClick = onDismissAttachmentNotice,
                    size = BotChatMetrics.SETTLEMENT_MIN_HEIGHT_PT.dp,
                    contentDescription = pdshLocalize(BotChatCopy.DISMISS_ATTACHMENT_NOTICE),
                ) {
                    PdshIconView(PdshIcon.CLOSE, BotChatMetrics.GAP_10_PT.dp, tokens.colors.pageDanger, null)
                }
            }
        }
        val composerShape = RoundedCornerShape(BotChatMetrics.COMPOSER_RADIUS_PT.dp)
        val attachDesc = pdshString(R.string.pdsh_bot_attach)
        val placeholderText = pdshString(R.string.pdsh_bot_input_placeholder, state.botName)
        val stopDesc = pdshString(R.string.pdsh_bot_stop)
        val steerDesc = pdshString(R.string.pdsh_bot_steer)
        val sendDesc = pdshString(R.string.pdsh_bot_send)
        BotComposerLayout(
            expanded = isExpanded,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = tween(durationMillis = 180))
                .shadow(
                    elevation = tokens.shadow.composerRadius,
                    shape = composerShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = tokens.shadow.composerOpacity),
                    spotColor = Color.Black.copy(alpha = tokens.shadow.composerOpacity),
                )
                .clip(composerShape)
                .background(tokens.colors.surface)
                .border(
                    BotChatMetrics.HAIRLINE_PT.dp,
                    tokens.colors.borderList,
                    composerShape,
                ),
        ) {
            Box(
                modifier = Modifier
                    .size(BotChatMetrics.COMPOSER_CONTROL_PT.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) {
                        onInteraction()
                        if (onPicked == null) onAttach() else picking = true
                    }
                    .semantics { contentDescription = attachDesc }
                    .testTag(BotChatTags.COMPOSER_ATTACH),
                contentAlignment = Alignment.Center,
            ) {
                if (onPicked != null) {
                    androidx.compose.runtime.key(state.context.botID) {
                        BotAttachmentMenu(picking, { picking = false },
                            com.phonedsh.bot.attachments.BotAttachmentPolicy.MAX_COUNT - state.draftAttachments.size, onPicked)
                    }
                }
                PdshIconView(
                    PdshIcon.PLUS,
                    BotChatMetrics.COMPOSER_ATTACH_GLYPH_PT.dp,
                    tokens.colors.textPrimary,
                    null,
                )
            }
            BasicTextField(
                value = state.draft,
                onValueChange = { value ->
                    onDraftChange(value)
                    onInteraction()
                },
                modifier = Modifier
                    .onFocusChanged { inputFocused = it.isFocused }
                    .padding(vertical = DsSpace.s12)
                    .testTag(BotChatTags.COMPOSER_INPUT),
                textStyle = LocalUiType.current.body.copy(
                    fontSize = HomeMetrics.BODY_SIZE_PT.sp,
                    color = tokens.colors.textPrimary,
                ),
                cursorBrush = SolidColor(tokens.colors.textPrimary),
                maxLines = BotChatMetrics.COMPOSER_MAX_LINES,
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (state.draft.isEmpty()) {
                            // bot-chat.md 输入区: the placeholder stays on one line and
                            // a long Bot name is cut at the tail, never wrapping.
                            BasicText(
                                text = placeholderText,
                                style = LocalUiType.current.body.copy(
                                    fontSize = HomeMetrics.BODY_SIZE_PT.sp,
                                    color = tokens.colors.inputPlaceholder,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag(BotChatTags.COMPOSER_PLACEHOLDER),
                            )
                        }
                        inner()
                    }
                },
            )
            Box(
                modifier = Modifier
                    .size(BotChatMetrics.COMPOSER_CONTROL_PT.dp)
                    .clip(CircleShape)
                    .background(
                        if (canSend || state.runningTurnID != null) {
                            tokens.colors.primaryButton
                        } else {
                            tokens.colors.userBubble
                        },
                    )
                    .clickable(
                        enabled = if (state.runningTurnID != null && !canSend) true else canSend,
                        role = Role.Button,
                    ) {
                        if (state.runningTurnID != null && !canSend) onStop() else {
                            // Commit/close the IME composition before the draft is cleared by the
                            // send, so a live Chinese IME cannot re-populate the composer with the
                            // already-sent text (mirrors BotChatPage.swift `composerResetID`).
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onSend()
                        }
                    }
                    .semantics {
                        contentDescription = when {
                            state.runningTurnID != null && !canSend -> stopDesc
                            state.runningTurnID != null -> steerDesc
                            else -> sendDesc
                        }
                    }
                    .testTag(
                        if (state.runningTurnID != null && !canSend) {
                            BotChatTags.COMPOSER_STOP
                        } else {
                            BotChatTags.COMPOSER_SEND
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                val ink = if (canSend || state.runningTurnID != null) {
                    tokens.colors.primaryButtonInk
                } else {
                    tokens.colors.iconMuted
                }
                if (state.runningTurnID != null && !canSend) {
                    Box(
                        Modifier
                            .size(BotChatMetrics.ICON_11_PT.dp)
                            .background(ink, RoundedCornerShape(BotChatMetrics.GAP_2_PT.dp)),
                    )
                } else {
                    PdshIconView(
                        PdshIcon.SEND,
                        BotChatMetrics.COMPOSER_SEND_GLYPH_PT.dp,
                        ink,
                        null,
                    )
                }
            }
        }
    }
}

/**
 * Kimi-style adaptive composer layout (`BUG-AND-741` / `BUG-IOS-327`):
 * - Collapsed (`!expanded`): compact 52dp single-line capsule (`+` | input | `↑`).
 * - Expanded (`expanded`, on focus / non-empty draft / attachments): two-row card
 *   with full-width input on Row 1 and trailing transparent `+` + circular `↑` on Row 2,
 *   keeping the same 3 children mounted so the keyboard never flickers on focus.
 */
@Composable
private fun BotComposerLayout(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = modifier,
    ) { measurables, constraints ->
        require(measurables.size == 3) { "BotComposerLayout expects attach, input, and action" }
        val insetPx = BotChatMetrics.COMPOSER_INSET_PT.dp.roundToPx()
        val controlPx = BotChatMetrics.COMPOSER_CONTROL_PT.dp.roundToPx()
        val gapPx = BotChatMetrics.COMPOSER_INPUT_GAP_PT.dp.roundToPx()
        val minHeightPx = BotChatMetrics.COMPOSER_MIN_HEIGHT_PT.dp.roundToPx()
        val expandedPadHPx = DsSpace.s16.roundToPx()
        val rowGapPx = 2.dp.roundToPx()
        val actionGapPx = 6.dp.roundToPx()

        val width = constraints.maxWidth
        val controlConstraints = Constraints.fixed(controlPx, controlPx)
        val attachPlaceable = measurables[0].measure(controlConstraints)
        val sendPlaceable = measurables[2].measure(controlConstraints)

        if (expanded) {
            val inputWidth = (width - expandedPadHPx * 2).coerceAtLeast(0)
            val inputPlaceable = measurables[1].measure(
                Constraints(
                    minWidth = inputWidth,
                    maxWidth = inputWidth,
                    minHeight = 0,
                    maxHeight = constraints.maxHeight,
                ),
            )
            val actionY = inputPlaceable.height + rowGapPx
            val height = actionY + controlPx + insetPx
            layout(width, height) {
                inputPlaceable.placeRelative(expandedPadHPx, 0)
                attachPlaceable.placeRelative(insetPx, actionY)
                sendPlaceable.placeRelative(width - insetPx - controlPx, actionY)
            }
        } else {
            val inputWidth = (width - insetPx * 2 - controlPx * 2 - gapPx * 2).coerceAtLeast(0)
            val inputPlaceable = measurables[1].measure(
                Constraints(
                    minWidth = inputWidth,
                    maxWidth = inputWidth,
                    minHeight = 0,
                    maxHeight = constraints.maxHeight,
                ),
            )
            val height = maxOf(minHeightPx, inputPlaceable.height)
            val singleLine = inputPlaceable.height <= minHeightPx
            val controlY = if (singleLine) {
                (height - controlPx) / 2
            } else {
                height - controlPx - insetPx
            }
            val inputY = ((height - inputPlaceable.height) / 2).coerceAtLeast(0)
            layout(width, height) {
                attachPlaceable.placeRelative(insetPx, controlY)
                inputPlaceable.placeRelative(insetPx + controlPx + gapPx, inputY)
                sendPlaceable.placeRelative(width - insetPx - controlPx, controlY)
            }
        }
    }
}

@Composable
private fun BotAttachmentChip(
    item: BotDraftAttachment,
    index: Int,
    onRemove: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .height(BotChatMetrics.CHIP_HEIGHT_PT.dp)
            .background(tokens.colors.surface, RoundedCornerShape(percent = 50))
            .border(BotChatMetrics.HAIRLINE_PT.dp, tokens.colors.borderList, RoundedCornerShape(percent = 50))
            .padding(start = BotChatMetrics.GAP_10_PT.dp, end = BotChatMetrics.GAP_2_PT.dp)
            .testTag(BotChatTags.attachmentChip(index)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_6_PT.dp),
    ) {
        PdshIconView(
            BotCardFileIcon.icon(item.attachment.name, item.attachment.mimeType),
            BotChatMetrics.ICON_13_PT.dp,
            tokens.colors.textSecondary,
            null,
        )
        Column(
            modifier = Modifier.widthIn(max = BotChatMetrics.CHIP_MAX_NAME_WIDTH_PT.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            BasicText(
                text = item.attachment.name,
                style = LocalUiType.current.body.copy(
                    fontSize = BotChatMetrics.COMMAND_SIZE_PT.sp,
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = "${sizeLabel(item.attachment.size)} · ${pdshLocalize(kindLabel(item.attachment.kind))}",
                style = LocalUiType.current.caption.copy(
                    fontSize = BotChatMetrics.ATTACHMENT_META_SIZE_PT.sp,
                    color = tokens.colors.textTertiary,
                ),
            )
        }
        PdshIconButton(
            onClick = onRemove,
            size = BotChatMetrics.CHIP_REMOVE_TARGET_PT.dp,
            contentDescription = if (pdshIsEnglish()) "Remove attachment ${item.attachment.name}"
                else BotChatCopy.REMOVE_ATTACHMENT.replace("{name}", item.attachment.name),
        ) {
            PdshIconView(PdshIcon.CLOSE, BotChatMetrics.GAP_10_PT.dp, tokens.colors.textSecondary, null)
        }
    }
}

// ------------------------------------------------------------------- dialogs

@Composable
private fun BotSourceDialog(row: BotRow, onDismiss: () -> Unit) {
    val tokens = LocalUiTokens.current
    PdshAlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(pdshString(R.string.pdsh_common_ok), color = tokens.colors.textPrimary)
            }
        },
        title = { Text(pdshString(R.string.pdsh_bot_source_title), color = tokens.colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_4_PT.dp)) {
                SourceLine("rowID", row.id)
                SourceLine("botID", row.botID)
                SourceLine(pdshText("表面", "Surface"), BotUIRendering.surface(row))
                SourceLine(pdshText("序号", "Sequence"), "${row.seq} / ${row.updatedSeq}")
                SourceLine(pdshText("信任", "Trust"), row.provenance.trust)
                SourceLine(
                    pdshText("外部内容", "External content"),
                    if (row.provenance.tainted) pdshString(R.string.pdsh_common_yes) else pdshString(R.string.pdsh_common_no),
                )
                row.provenance.eventIDs.forEach { eventID ->
                    BasicText(
                        text = eventID,
                        style = LocalUiType.current.code.copy(color = tokens.colors.textSecondary),
                    )
                }
            }
        },
    )
}

@Composable
private fun SourceLine(label: String, value: String) {
    val tokens = LocalUiTokens.current
    Row(horizontalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_8_PT.dp)) {
        BasicText(
            text = label,
            style = LocalUiType.current.caption.copy(color = tokens.colors.textPlaceholder),
        )
        BasicText(
            text = value,
            style = LocalUiType.current.caption.copy(color = tokens.colors.textPrimary),
        )
    }
}

@Composable
private fun BotDocumentPreview(row: BotRow, onDismiss: () -> Unit) {
    val tokens = LocalUiTokens.current
    val title = firstString(row.body, "title", "name", "fileName") ?: pdshLocalize(BotChatCopy.DOCUMENT_TITLE_FALLBACK)
    val content = firstString(row.body, "content", "markdown")
    val summary = firstString(row.body, "summary", "description")
    val path = firstString(row.body, "path", "url")
    PdshAlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(pdshString(R.string.pdsh_common_done), color = tokens.colors.textPrimary)
            }
        },
        title = { Text(title, color = tokens.colors.textPrimary) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = BotChatMetrics.DIALOG_MAX_HEIGHT_PT.dp),
                verticalArrangement = Arrangement.spacedBy(BotChatMetrics.GAP_12_PT.dp),
            ) {
                if (content != null) {
                    BasicText(
                        text = content,
                        style = LocalUiType.current.body.copy(color = tokens.colors.textPrimary),
                    )
                } else {
                    if (summary != null) {
                        BasicText(
                            text = summary,
                            style = LocalUiType.current.body.copy(
                                color = tokens.colors.textSecondary),
                        )
                    }
                    BotFailureRow(pdshLocalize(BotChatCopy.DOCUMENT_NO_BODY))
                }
                if (path != null) {
                    BasicText(
                        text = path,
                        style = LocalUiType.current.caption.copy(
                            color = tokens.colors.textTertiary),
                    )
                }
            }
        },
    )
}

/**
 * Floating card above the Bot composer when sending is blocked by a missing or
 * unreadable model provider (aligned with iOS `BUG-IOS-210`).
 */
@Composable
private fun BotModelProviderPromptBanner(
    prompt: BotModelProviderPrompt,
    onConfigure: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val localizedPrompt = PdshStrings.localizeBotPrompt(prompt, pdshIsEnglish())
    val dismissDesc = pdshString(R.string.pdsh_bot_dismiss_prompt)
    val cardShape = RoundedCornerShape(BotChatMetrics.CARD_RADIUS_PT.dp)
    val pillShape = RoundedCornerShape(percent = 50)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HomeMetrics.contentInset)
            .padding(top = 6.dp, bottom = 6.dp)
            .clip(cardShape)
            .background(tokens.colors.surface, cardShape)
            .border(0.5.dp, tokens.colors.borderList, cardShape)
            .padding(start = 14.dp, end = DsSpace.s8, top = 10.dp, bottom = 10.dp)
            .testTag(BotChatTags.PROVIDER_PROMPT),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PdshIconView(
            icon = PdshIcon.CPU,
            size = 18.dp,
            tint = tokens.colors.pageWarning,
            contentDescription = null,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = localizedPrompt.title,
                style = type.body.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                ),
            )
            BasicText(
                text = localizedPrompt.detail,
                style = type.caption.copy(color = tokens.colors.textSecondary),
            )
        }
        Box(
            modifier = Modifier
                .clip(pillShape)
                .background(tokens.colors.textPrimary, pillShape)
                .clickable(role = Role.Button, onClick = onConfigure)
                .padding(horizontal = 14.dp, vertical = 7.dp)
                .testTag(BotChatTags.PROVIDER_CONFIGURE),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = localizedPrompt.actionTitle,
                style = type.caption.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.page,
                ),
            )
        }
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = dismissDesc }
                .testTag(BotChatTags.PROVIDER_DISMISS),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(
                icon = PdshIcon.CLOSE,
                size = DsSpace.s12,
                tint = tokens.colors.textSecondary,
                contentDescription = null,
            )
        }
    }
}

/** Convenience for previews/tests: the page's page-active local provider. */
@Composable
internal fun WithBotPageActive(active: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalBotPageActive provides active) { content() }
}
