// 手机 | PC segment and the PC list region of the home drawer (P09/P28).
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/HomeDrawer.swift:44-70,716-755`
// and `PCDrawerSection.swift`. The component is a pure function of
// [PcDrawerUiState]: the host owns the persisted selection (`phone-dsh.drawer.backend`,
// P18) and the PC roster; this file never reads or writes a preference.
package com.phonedsh.ui.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.page.PcDrawerBackend
import com.phonedsh.ui.page.PcDrawerGroup
import com.phonedsh.ui.page.PcDrawerListState
import com.phonedsh.ui.page.PcDrawerPhase
import com.phonedsh.ui.page.PcDrawerSession
import com.phonedsh.ui.page.PcDrawerUiState
import com.phonedsh.ui.page.PcLinkText
import com.phonedsh.ui.page.PcLinkPresence
import com.phonedsh.ui.page.SessionActionTone
import com.phonedsh.ui.page.SessionTextAction
import com.phonedsh.ui.press.pillPressed
import com.phonedsh.ui.press.rowPressed
import com.phonedsh.ui.surface.HomePrimaryAction
import com.phonedsh.ui.surface.PdshFloatingSurfaceButton
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Stable test tags for the drawer's backend segment and PC list region. */
public object PcDrawerTags {
    public const val ROOT: String = "home.drawer.pc"
    public const val SEGMENT: String = "home.drawer.pc.segment"
    public const val BACKEND_PREFIX: String = "home.drawer.pc.backend."
    public const val STATE_CARD: String = "home.drawer.pc.state-card"
    public const val PAIR: String = "home.drawer.pc.pair"
    public const val RETRY: String = "home.drawer.pc.retry"
    public const val CACHED_NOTE: String = "home.drawer.pc.cached-note"
    public const val LOADING: String = "home.drawer.pc.loading"
    public const val EMPTY: String = "home.drawer.pc.empty"
    public const val ERROR: String = "home.drawer.pc.error"
    public const val GROUP_PREFIX: String = "home.drawer.pc.group."
    public const val SESSION_PREFIX: String = "home.drawer.pc.session."
    public const val WORKSPACE_PLACEHOLDER: String = "home.pc.workspace.placeholder"
    public const val WORKSPACE_HEADER_DRAWER: String = "home.pc.workspace.drawer"
    public const val WORKSPACE_HEADER_SETTINGS: String = "home.pc.workspace.settings"
    public const val WORKSPACE_SWITCH_PHONE: String = "home.pc.workspace.switch-phone"
    public const val WORKSPACE_CREATE_SESSION: String = "home.pc.workspace.create-session"
    public const val WORKSPACE_BROWSE_SESSIONS: String = "home.pc.workspace.browse-sessions"
    public const val WORKSPACE_CONNECTED_COMPUTER: String = "home.pc.workspace.connected-computer"
}

/**
 * 手机 | PC and the PC region below 新会话 (`HomeDrawer.swift:44-48`).
 *
 * The selection is reported through [onSelectBackend]; it is never written here
 * (P18 keeps the preference in the host). Selecting PC while unpaired opens the
 * pairing entry but never falls back to 手机 (`HomeDrawer.swift:716-723`).
 *
 * @param state the host's selection, presence and PC-scope roster.
 * @param onSelectBackend 手机 or PC was tapped.
 * @param onPair 连接电脑 from the unpaired card (`PCDrawerSection.swift:26`).
 * @param onRetry 重试 from the offline card (`PCDrawerSection.swift:48`).
 * @param onOpenSession a PC session row was tapped.
 * @param onOpenConnectedComputer optional entry to 我的 › 已连接的电脑 from the card.
 * @param segment the segment body. The default draws the two contract labels;
 *   a host that composes its own segment keeps the same [PcSegmentButton] so the
 *   labels and pressed tokens do not fork.
 */
@Composable
public fun PcDrawer(
    state: PcDrawerUiState,
    onSelectBackend: (PcDrawerBackend) -> Unit,
    onPair: () -> Unit = {},
    onRetry: () -> Unit = {},
    onOpenSession: ((String) -> Unit)? = null,
    onOpenConnectedComputer: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    segment: @Composable RowScope.() -> Unit = {
        PcSegmentButton(
            label = pdshLocalize(UiStrings.PC_BACKEND_PHONE),
            selected = state.selected == PcDrawerBackend.PHONE,
            onClick = { onSelectBackend(PcDrawerBackend.PHONE) },
            modifier = Modifier.weight(1f),
            tagKey = UiStrings.PC_BACKEND_PHONE,
        )
        PcSegmentButton(
            label = UiStrings.PC_BACKEND_PC,
            selected = state.selected == PcDrawerBackend.PC,
            onClick = { onSelectBackend(PcDrawerBackend.PC) },
            modifier = Modifier.weight(1f),
            tagKey = UiStrings.PC_BACKEND_PC,
        )
    },
) {
    Column(modifier.fillMaxWidth().testTag(PcDrawerTags.ROOT)) {
        PcDrawerSegment(modifier = Modifier.padding(horizontal = 16.dp), content = segment)
        if (state.selected != PcDrawerBackend.PC) return@Column
        Spacer(Modifier.height(10.dp))
        if (state.showsStateCard) {
            PcDrawerStateCard(
                state = state,
                onPair = onPair,
                onRetry = onRetry,
                onOpenConnectedComputer = onOpenConnectedComputer,
            )
        } else {
            if (state.cachedListNote != null) {
                PcCachedListNote(pdshLocalize(state.cachedListNote))
            }
            when (state.resolvedListState) {
                PcDrawerListState.LOADING -> BasicText(
                    text = pdshLocalize(PcLinkText.LOADING_PC_SESSIONS),
                    style = LocalUiType.current.secondary.copy(color = LocalUiTokens.current.colors.textPlaceholder),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                        .testTag(PcDrawerTags.LOADING),
                )

                PcDrawerListState.ERROR -> Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)
                        .testTag(PcDrawerTags.ERROR),
                ) {
                    BasicText(
                        text = pdshLocalize(state.error.orEmpty()),
                        style = LocalUiType.current.secondary.copy(color = LocalUiTokens.current.colors.pageDanger),
                    )
                    SessionTextAction(
                        label = UiStrings.PC_PAIRING_RETRY,
                        onClick = onRetry,
                        tone = SessionActionTone.ACCENT,
                        modifier = Modifier.testTag(PcDrawerTags.RETRY),
                    )
                }

                PcDrawerListState.EMPTY -> BasicText(
                    text = pdshLocalize(PcLinkText.NO_PC_SESSIONS),
                    style = LocalUiType.current.secondary.copy(color = LocalUiTokens.current.colors.textPlaceholder),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                        .testTag(PcDrawerTags.EMPTY),
                )

                PcDrawerListState.ROWS -> PcDrawerGroups(
                    groups = state.groups,
                    onOpenSession = onOpenSession,
                )
            }
        }
    }
}

/** The capsule track that holds the two segment buttons (`HomeDrawer.swift:734-752`). */
@Composable
public fun PcDrawerSegment(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val tokens = LocalUiTokens.current
    val groupDesc = pdshLocalize(UiStrings.PC_BACKEND_GROUP)
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(percent = 50))
            .background(tokens.colors.userBubble)
            .padding(2.dp)
            .testTag(PcDrawerTags.SEGMENT)
            .semantics { contentDescription = groupDesc },
        horizontalArrangement = Arrangement.spacedBy(0.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * One segment control. First parameter is the visible `label` so the page
 * structure checker can resolve the 手机 / PC contract actions; the pressed fill
 * is `interaction.md` §6's `drawerPill` table.
 */
@Composable
public fun PcSegmentButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tagKey: String = label,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(percent = 50)
    val selectedStateDesc = if (selected) pdshText("已选择", "Selected") else ""
    val displayLabel = pdshLocalize(label)
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(if (selected) tokens.colors.surface else androidx.compose.ui.graphics.Color.Transparent)
            .border(0.5.dp, if (selected) tokens.colors.borderList else androidx.compose.ui.graphics.Color.Transparent, shape)
            .pillPressed(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .testTag(PcDrawerTags.BACKEND_PREFIX + tagKey)
            .semantics { stateDescription = selectedStateDesc },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = displayLabel,
            style = type.homeBody.copy(
                fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) tokens.colors.textPrimary else tokens.colors.textSecondary,
            ),
        )
    }
}

@Composable
private fun PcDrawerStateCard(
    state: PcDrawerUiState,
    onPair: () -> Unit,
    onRetry: () -> Unit,
    onOpenConnectedComputer: (() -> Unit)?,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val title: String?
    val message: String
    val actionLabel: String?
    val action: (() -> Unit)?
    when (state.phase) {
        PcDrawerPhase.PAIR -> {
            title = null
            message = PcLinkText.PAIR_DESCRIPTION
            actionLabel = UiStrings.PC_CONNECT_COMPUTER
            action = onPair
        }

        PcDrawerPhase.CONNECTING -> {
            title = PcLinkText.CONNECTING_TITLE
            message = PcLinkText.RESUME_CONNECTING
            actionLabel = null
            action = null
        }

        PcDrawerPhase.OFFLINE -> {
            title = PcLinkText.OFFLINE_TITLE
            message = PcLinkText.offlineReason(state.offlineReason)
            actionLabel = UiStrings.PC_PAIRING_RETRY
            action = onRetry
        }

        PcDrawerPhase.READY, PcDrawerPhase.PHONE -> return
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(tokens.colors.surface)
            .border(0.5.dp, tokens.colors.borderList, RoundedCornerShape(18.dp))
            .padding(20.dp)
            .testTag(PcDrawerTags.STATE_CARD),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null) {
            BasicText(
                text = pdshLocalize(title),
                style = type.headline.copy(color = tokens.colors.textPrimary),
            )
        }
        BasicText(
            text = pdshLocalize(message),
            style = type.secondary.copy(color = tokens.colors.textSecondary),
        )
        if (actionLabel != null && action != null) {
            SessionTextAction(
                label = actionLabel,
                onClick = action,
                tone = SessionActionTone.ACCENT,
                modifier = Modifier.testTag(if (state.phase == PcDrawerPhase.PAIR) PcDrawerTags.PAIR else PcDrawerTags.RETRY),
            )
        }
        if (state.phase == PcDrawerPhase.OFFLINE && state.longOffline) {
            BasicText(
                text = pdshLocalize(PcLinkText.LONG_OFFLINE),
                style = type.caption.copy(color = tokens.colors.textSecondary),
            )
            if (onOpenConnectedComputer != null) {
                SessionTextAction(
                    label = PcLinkText.LONG_OFFLINE_RECOVERY,
                    onClick = onOpenConnectedComputer,
                    tone = SessionActionTone.SECONDARY,
                )
            }
        }
    }
}

@Composable
private fun PcCachedListNote(note: String) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = note,
        style = LocalUiType.current.caption.copy(color = tokens.colors.textSecondary),
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(tokens.colors.userBubble)
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .testTag(PcDrawerTags.CACHED_NOTE),
    )
}

@Composable
private fun PcDrawerGroups(
    groups: List<PcDrawerGroup>,
    onOpenSession: ((String) -> Unit)?,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        groups.forEach { group ->
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .padding(horizontal = 16.dp)
                    .testTag(PcDrawerTags.GROUP_PREFIX + group.id),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = pdshLocalize(group.title),
                    style = type.secondary.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (group.sessions.isNotEmpty()) {
                    BasicText(
                        text = group.sessions.size.toString(),
                        style = type.caption.copy(color = tokens.colors.textPlaceholder),
                    )
                }
            }
            group.sessions.forEach { session ->
                PcSessionRow(
                    session = session,
                    onClick = onOpenSession?.let { { it(session.id) } },
                )
            }
        }
    }
}

@Composable
private fun PcSessionRow(session: PcDrawerSession, onClick: (() -> Unit)?) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .then(
                if (onClick != null) {
                    Modifier
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = onClick,
                        )
                        .rowPressed(interaction, shape = RoundedCornerShape(10.dp))
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(PcDrawerTags.SESSION_PREFIX + session.id),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = session.title.ifBlank { PcLinkText.UNKNOWN_VALUE },
            style = type.homeBody.copy(
                color = if (session.running) tokens.colors.primary else tokens.colors.textPrimary,
                fontWeight = if (session.running) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (session.relativeTime != null) {
            BasicText(
                text = pdshLocalize(session.relativeTime),
                style = type.caption.copy(color = tokens.colors.textPlaceholder),
            )
        }
    }
}

/**
 * Main-area PC workspace placeholder shown on the DSH tab when the sidebar is switched to `PC`
 * (`PCDrawerSection.swift:177-235`, `BUG-AND-759`). Keeps identical top floating chrome geometry
 * to `ChatHeader` so switching between 手机 and PC causes zero header shift.
 */
@Composable
public fun PcWorkspaceChatPlaceholder(
    state: PcDrawerUiState,
    peerName: String? = null,
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
    onPair: () -> Unit,
    onRetry: () -> Unit,
    onSwitchToPhone: () -> Unit,
    onCreatePcSession: (() -> Unit)? = null,
    onOpenConnectedComputer: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val resolvedPeer = peerName?.trim()?.takeIf { it.isNotEmpty() }
        ?: state.presence.pcName?.trim()?.takeIf { it.isNotEmpty() }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(PcDrawerTags.WORKSPACE_PLACEHOLDER),
    ) {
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
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PdshFloatingSurfaceButton(
                onClick = onOpenDrawer,
                contentDescription = pdshLocalize(UiStrings.HEADER_DRAWER),
                modifier = Modifier
                    .size(HomeMetrics.navButton)
                    .testTag(PcDrawerTags.WORKSPACE_HEADER_DRAWER),
            ) {
                PdshIconView(
                    icon = PdshIcon.CHAT_DRAWER,
                    size = HomeMetrics.navIcon,
                    tint = tokens.colors.primaryButton,
                    contentDescription = null,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                BasicText(
                    text = pdshText("PC 工作区", "PC Workspace"),
                    style = type.navTitle.copy(color = tokens.colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = resolvedPeer ?: pdshText("未配对", "Unpaired"),
                    style = type.navSubtitle.copy(color = tokens.colors.textSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PdshFloatingSurfaceButton(
                onClick = onOpenSettings,
                contentDescription = pdshText("设置", "Settings"),
                modifier = Modifier
                    .size(HomeMetrics.navButton)
                    .testTag(PcDrawerTags.WORKSPACE_HEADER_SETTINGS),
            ) {
                PdshIconView(
                    icon = PdshIcon.CHAT_MORE,
                    size = 18.dp,
                    tint = tokens.colors.primaryButton,
                    contentDescription = null,
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (state.showsStateCard) {
                    PcDrawerStateCard(
                        state = state,
                        onPair = onPair,
                        onRetry = onRetry,
                        onOpenConnectedComputer = onOpenConnectedComputer,
                    )
                    SessionTextAction(
                        label = pdshText("切回手机工作区", "Switch to Phone Workspace"),
                        onClick = onSwitchToPhone,
                        tone = SessionActionTone.SECONDARY,
                        modifier = Modifier.testTag(PcDrawerTags.WORKSPACE_SWITCH_PHONE),
                    )
                } else {
                    val isOnline = state.presence.presence == PcLinkPresence.ONLINE
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(tokens.colors.surface)
                            .border(0.5.dp, tokens.colors.borderList, RoundedCornerShape(18.dp))
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(tokens.colors.userBubble),
                            contentAlignment = Alignment.Center,
                        ) {
                            PdshIconView(
                                icon = PdshIcon.DESKTOP_COMPUTER,
                                size = 24.dp,
                                tint = tokens.colors.textPrimary,
                                contentDescription = null,
                            )
                        }
                        BasicText(
                            text = resolvedPeer ?: pdshText("已连接的电脑", "Connected Computer"),
                            style = type.headline.copy(
                                color = tokens.colors.textPrimary,
                                textAlign = TextAlign.Center,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text = if (isOnline) {
                                pdshText(
                                    "电脑在线，可直接新建电脑会话或在侧边栏浏览历史会话。",
                                    "Computer is online. Start a new PC session or browse sessions in the sidebar.",
                                )
                            } else {
                                state.cachedListNote?.let { pdshLocalize(it) }
                                    ?: pdshText("当前显示已缓存的电脑会话。", "Showing cached PC sessions.")
                            },
                            style = type.secondary.copy(
                                color = tokens.colors.textSecondary,
                                textAlign = TextAlign.Center,
                            ),
                        )
                        if (isOnline && onCreatePcSession != null) {
                            HomePrimaryAction(
                                label = pdshText("新建电脑会话", "New PC Session"),
                                onClick = onCreatePcSession,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(PcDrawerTags.WORKSPACE_CREATE_SESSION),
                            )
                            SessionTextAction(
                                label = pdshText("浏览电脑会话", "Browse PC Sessions"),
                                onClick = onOpenDrawer,
                                tone = SessionActionTone.ACCENT,
                                modifier = Modifier.testTag(PcDrawerTags.WORKSPACE_BROWSE_SESSIONS),
                            )
                        } else {
                            HomePrimaryAction(
                                label = pdshText("打开电脑会话列表", "Open PC Sessions"),
                                onClick = onOpenDrawer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(PcDrawerTags.WORKSPACE_BROWSE_SESSIONS),
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onOpenConnectedComputer != null) {
                                SessionTextAction(
                                    label = pdshText("已连接的电脑", "Connected Computer"),
                                    onClick = onOpenConnectedComputer,
                                    tone = SessionActionTone.SECONDARY,
                                    modifier = Modifier.testTag(PcDrawerTags.WORKSPACE_CONNECTED_COMPUTER),
                                )
                            }
                            SessionTextAction(
                                label = pdshText("切回手机工作区", "Switch to Phone Workspace"),
                                onClick = onSwitchToPhone,
                                tone = SessionActionTone.SECONDARY,
                                modifier = Modifier.testTag(PcDrawerTags.WORKSPACE_SWITCH_PHONE),
                            )
                        }
                    }
                }
            }
        }
    }
}
