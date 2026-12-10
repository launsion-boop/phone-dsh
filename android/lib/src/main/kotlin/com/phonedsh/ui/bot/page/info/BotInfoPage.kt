// SPDX-License-Identifier: MIT
// Bot information: the avatar/name header, the name editor, the appearance
// entry, presence, disturbance and the four data destinations, plus the local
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
    readPresence: (suspend () -> com.phonedsh.ui.bot.state.RoutinePresence?)? = null,
    /** Hardware connection card for a hardware-bound Bot (1 Bot <-> 1 device). */
    hardwareConnection: BotHardwareConnectionInfo? = null,
    /** Opens the TV motion remote for a bound Android TV Bot. */
    onOpenTvMotionController: (() -> Unit)? = null,
) {
    var route by remember(initialSection) {
        mutableStateOf(initialSection?.toRoute() ?: BotInfoRoute.ROOT)
    }
    com.phonedsh.ui.nav.RouteBackLevel(backLevel, enabled = route != BotInfoRoute.ROOT) { route = BotInfoRoute.ROOT }
    // The 刷新 control re-asks the driver; the local route is untouched.
    var refreshCount by remember { mutableStateOf(0) }
    var presence by remember(profileName) { mutableStateOf<com.phonedsh.ui.bot.state.RoutinePresence?>(null) }
    androidx.compose.runtime.LaunchedEffect(profileName, refreshCount) {
        presence = try { readPresence?.invoke() } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
    }
    androidx.compose.runtime.LaunchedEffect(profileName) { onIntent(BotInfoIntent.Load) }
    val refresh = { refreshCount++; onIntent(BotInfoIntent.Load) }

    when (route) {
        BotInfoRoute.ROOT -> BotInfoRoot(
            state = state,
            appearance = appearance,
            isMainBot = isMainBot,
            botDescription = botDescription,
            profileName = profileName,
            botId = botId,
            presence = presence,
            onIntent = onIntent,
            onAppearanceIntent = onAppearanceIntent,
            fish = fish,
            onBack = onBack,
            onDelete = onDelete,
            now = now,
            onRefresh = refresh,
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
    presence: com.phonedsh.ui.bot.state.RoutinePresence?,
    onIntent: (BotInfoIntent) -> Unit,
    onAppearanceIntent: (BotAppearanceIntent) -> Unit,
    fish: BotFishSlot,
    onBack: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    now: Long,
    onRefresh: () -> Unit,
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
    var confirmDelete by remember { mutableStateOf(false) }
    val trimmedDraft = BotNameValidation.trimmed(draftName)
    val nameChanged = trimmedDraft.isNotEmpty() && trimmedDraft != botName
    val hardwareAvatar = if (botId.isNotEmpty()) {
        com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver.current(botId, botName)
    } else {
        null
    }
    val isHardwareBot = hardwareAvatar != null

    Column(modifier.fillMaxSize().background(tokens.colors.page).testTag(BotInfoTags.ROOT)) {
        com.phonedsh.ui.surface.SettingsNavBar(
            title = BotInfoCopy.TITLE,
            leading = {
                Box(
                    Modifier.size(BotInfoMetrics.ACTION)
                        .clip(CircleShape)
                        .background(tokens.colors.surface, CircleShape)
                        .border(0.5.dp, tokens.colors.borderList, CircleShape)
                        .clickable(role = Role.Button, onClick = onRefresh)
                        .semantics { contentDescription = BotInfoCopy.REFRESH },
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(PdshIcon.REFRESH, BotInfoMetrics.ENTRY_ICON_SIZE, tokens.colors.textPrimary, null)
                }
            },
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
                    description = botDescription,
                    appearance = appearance,
                    isMainBot = isMainBot,
                    fish = fish,
                )
            }
            item(key = "name") {
                BotInfoNameSection(
                    value = draftName,
                    onValueChange = {
                        renameError = null
                        draftName = BotNameValidation.capped(it)
                    },
                    showSave = nameChanged,
                    error = renameError,
                    onSave = {
                        val problem = BotNameValidation.problem(draftName)
                        if (problem != null) {
                            renameError = problem
                        } else {
                            renameError = null
                            onIntent(BotInfoIntent.Rename(BotNameValidation.trimmed(draftName)))
                        }
                    },
                )
            }
            if (!isHardwareBot) {
                item(key = "appearance") {
                    SessionSectionLabel(BotInfoCopy.APPEARANCE_SECTION)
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
                            showsPreview = false,
                        )
                    }
                }
            }
            if (hardwareConnection != null) {
                item(key = "hardwareConnection") {
                    BotInfoHardwareConnectionSection(info = hardwareConnection)
                }
            }
            if (onOpenTvMotionController != null) {
                item(key = "tvMotionController") {
                    SessionSectionLabel(com.phonedsh.ui.i18n.pdshText("电视控制", "TV controls"))
                    SettingsGroupCard {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button, onClick = onOpenTvMotionController)
                                .padding(horizontal = tokens.geometry.pageOuterMarginH)
                                .testTag("bot.info.tvMotionController"),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            BasicText(
                                text = com.phonedsh.ui.i18n.pdshText("电视遥控", "TV Remote"),
                                style = type.homeBody.copy(color = tokens.colors.textPrimary),
                            )
                        }
                    }
                }
            }
            if (isHardwareBot && hardwareAvatar?.brand == com.phonedsh.ui.icon.HardwareAvatarBrand.XIAOZHI_LINK) {
                item(key = "xiaozhiLinkConsole") {
                    BotInfoXiaoZhiLinkConsoleSection(botId = botId)
                }
            }
            item(key = "presence") {
                BotInfoPresenceSection(presence ?: state.snapshot?.presence)
            }
            item(key = "disruption") {
                BotInfoDisruptionSection(state = state, onIntent = onIntent)
            }
            item(key = "data") {
                BotInfoDataSection(state = state, onOpen = onOpen)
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
                    SessionSectionLabel(BotInfoCopy.DANGER_SECTION)
                    SettingsGroupCard {
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(role = Role.Button, onClick = { confirmDelete = true })
                                    .padding(horizontal = tokens.geometry.pageOuterMarginH)
                                    .testTag(BotInfoTags.DELETE),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                BasicText(
                                    text = BotInfoCopy.DELETE_BOT,
                                    style = type.homeBody.copy(color = tokens.colors.danger),
                                )
                            }
                        }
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
    description: String,
    appearance: BotFishAppearance,
    isMainBot: Boolean,
    fish: BotFishSlot,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val displayDescription = description.trim().ifEmpty { BotInfoCopy.DEFAULT_DESCRIPTION }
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
        BasicText(
            text = botName,
            style = type.headline.copy(
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = tokens.colors.textPrimary,
            ),
            modifier = Modifier.semantics { heading() },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = displayDescription,
            style = type.secondary.copy(
                fontSize = BotInfoMetrics.HEADER_DESCRIPTION_SIZE,
                color = tokens.colors.textPlaceholder,
            ),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BotInfoNameSection(
    value: String,
    onValueChange: (String) -> Unit,
    showSave: Boolean,
    error: String?,
    onSave: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    SessionSectionLabel(BotInfoCopy.NAME_SECTION)
    SettingsGroupCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = type.homeBody.copy(color = tokens.colors.textPrimary),
                cursorBrush = SolidColor(tokens.colors.primaryButton),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = 12.dp)
                    .semantics { contentDescription = BotInfoCopy.NAME_PLACEHOLDER }
                    .testTag(BotInfoTags.NAME),
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty()) {
                            BasicText(
                                text = BotInfoCopy.NAME_PLACEHOLDER,
                                style = type.homeBody.copy(color = tokens.colors.textPlaceholder),
                            )
                        }
                        inner()
                    }
                },
            )
            if (showSave) {
                BasicText(
                    text = BotInfoCopy.SAVE_NAME,
                    style = type.secondary.copy(
                        color = tokens.colors.primaryButton,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onSave)
                        .semantics { contentDescription = BotInfoCopy.SAVE_NAME }
                        .testTag(BotInfoTags.RENAME)
                        .padding(
                            horizontal = tokens.geometry.pageOuterMarginH,
                            vertical = tokens.spacing.iconText,
                        ),
                )
            }
            if (error != null) {
                BasicText(
                    text = error,
                    style = type.caption.copy(color = tokens.colors.danger),
                    modifier = Modifier
                        .padding(
                            start = tokens.geometry.pageOuterMarginH,
                            end = tokens.geometry.pageOuterMarginH,
                            bottom = 8.dp,
                        )
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag(BotInfoTags.RENAME_ERROR),
                )
            }
        }
    }
}

@Composable
private fun BotInfoPresenceSection(presence: com.phonedsh.ui.bot.state.RoutinePresence?) {
    val tokens = LocalUiTokens.current
    SessionSectionLabel(BotInfoCopy.PRESENCE_SECTION)
    SettingsGroupCard {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = 6.dp)
                .testTag(BotInfoTags.PRESENCE),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
        ) {
            if (presence == null) {
                BasicText(
                    text = BotUiStrings.INFO_READFAILED,
                    style = LocalUiType.current.secondary.copy(color = tokens.colors.danger),
                    modifier = Modifier.padding(vertical = 6.dp).testTag(BotInfoTags.PRESENCE_LEVEL),
                )
                return@Column
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 42.dp)
                    .padding(vertical = 4.dp)
                    // One accessibility node, like iOS `.accessibilityElement(children: .combine)`:
                    // the status dot is decorative and the level text beside it is its label,
                    // so colour is never the only signal.
                    .semantics(mergeDescendants = true) {}
                    .testTag(BotInfoTags.PRESENCE_LEVEL),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = BotInfoCopy.PRESENCE_LEVEL,
                    style = LocalUiType.current.homeBody.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        // Light mode uses a darker green so the dot keeps >= 3:1 (non-text) on white.
                        .background(if (LocalUiDarkTheme.current) Color(0xFF34C759) else Color(0xFF15803D)),
                )
                BasicText(
                    text = when (presence.level) {
                        com.phonedsh.ui.bot.state.RoutinePresenceLevel.FOREGROUND ->
                            BotInfoCopy.PRESENCE_LEVEL_FOREGROUND
                        com.phonedsh.ui.bot.state.RoutinePresenceLevel.BACKGROUND_KEEP_ALIVE ->
                            BotInfoCopy.PRESENCE_LEVEL_BACKGROUND
                        com.phonedsh.ui.bot.state.RoutinePresenceLevel.SCHEDULED_NOTIFICATION ->
                            BotInfoCopy.PRESENCE_LEVEL_SCHEDULED
                    },
                    style = LocalUiType.current.homeBody.copy(color = tokens.colors.textSecondary),
                )
            }
            BotInfoValueRow(
                label = BotInfoCopy.PRESENCE_NOTIFICATIONS,
                value = if (presence.scheduledNotificationCount == 0) "暂无" else "${presence.scheduledNotificationCount} 条",
                tag = BotInfoTags.PRESENCE_NOTIFICATIONS,
            )
            if (presence.deferred.isNotEmpty()) {
                presence.deferred.forEach { deferred ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .testTag(BotInfoTags.presenceDeferred(deferred.routineId)),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        BasicText(
                            text = deferred.title,
                            style = LocalUiType.current.secondary.copy(
                                color = tokens.colors.textPrimary,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        BasicText(
                            text = BotInfoCopy.format(
                                BotInfoCopy.PRESENCE_DEFERRED_FROM,
                                "from" to BotInfoFormat.dateTime(deferred.scheduledFor),
                                "until" to BotInfoFormat.dateTime(deferred.deferredUntil),
                            ),
                            style = LocalUiType.current.caption.copy(color = tokens.colors.textSecondary),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BotInfoDisruptionSection(
    state: BotInfoModelState,
    onIntent: (BotInfoIntent) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val settings = state.snapshot?.proactiveSettings
        ?: com.phonedsh.ui.bot.state.ProactiveSettings.productionDefault()
    var editingQuietStart by remember { mutableStateOf(false) }
    var editingQuietEnd by remember { mutableStateOf(false) }
    SessionSectionLabel(BotInfoCopy.DISRUPTION_SECTION)
    SettingsGroupCard {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = BotInfoCopy.DND,
                    style = type.homeBody.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Switch(
                    checked = settings.dnd,
                    onCheckedChange = {
                        onIntent(BotInfoIntent.SaveProactiveSettings(settings.copy(dnd = it)))
                    },
                    modifier = Modifier.testTag(BotInfoTags.DND),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = "安静时段",
                    style = type.homeBody.copy(color = tokens.colors.textPrimary),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(tokens.colors.userBubble)
                        .clickable(role = Role.Button) { editingQuietStart = true }
                        .semantics(mergeDescendants = true) {
                            contentDescription = "${BotInfoCopy.QUIET_START} ${settings.quietStart}"
                            role = Role.Button
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag(BotInfoTags.QUIET_START),
                ) {
                    BasicText(
                        text = settings.quietStart,
                        style = type.homeBody.copy(color = tokens.colors.textPrimary),
                    )
                }
                BasicText(
                    text = "–",
                    style = type.homeBody.copy(color = tokens.colors.textSecondary),
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(tokens.colors.userBubble)
                        .clickable(role = Role.Button) { editingQuietEnd = true }
                        .semantics(mergeDescendants = true) {
                            contentDescription = "${BotInfoCopy.QUIET_END} ${settings.quietEnd}"
                            role = Role.Button
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag(BotInfoTags.QUIET_END),
                ) {
                    BasicText(
                        text = settings.quietEnd,
                        style = type.homeBody.copy(color = tokens.colors.textPrimary),
                    )
                }
            }
        }
    }
    if (editingQuietStart) {
        BotInfoTimePickerDialog(
            title = BotInfoCopy.QUIET_START,
            initial = settings.quietStart,
            onDismiss = { editingQuietStart = false },
            onConfirm = { value ->
                editingQuietStart = false
                onIntent(
                    BotInfoIntent.SaveProactiveSettings(settings.copy(quietStart = value)),
                )
            },
        )
    }
    if (editingQuietEnd) {
        BotInfoTimePickerDialog(
            title = BotInfoCopy.QUIET_END,
            initial = settings.quietEnd,
            onDismiss = { editingQuietEnd = false },
            onConfirm = { value ->
                editingQuietEnd = false
                onIntent(BotInfoIntent.SaveProactiveSettings(settings.copy(quietEnd = value)))
            },
        )
    }
}

@Composable
private fun BotInfoTimeRow(
    label: String,
    value: String,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = "$label $value"
                role = Role.Button
            }
            .padding(vertical = tokens.spacing.iconText)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = type.homeBody.copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = value,
            style = type.homeBody.copy(color = tokens.colors.textSecondary),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BotInfoTimePickerDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val pieces = initial.split(':')
    val hour = pieces.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 23
    val minute = pieces.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
    val picker = rememberTimePickerState(initialHour = hour, initialMinute = minute, is24Hour = true)
    PdshDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .background(
                    tokens.colors.surface,
                    RoundedCornerShape(tokens.radius.card),
                )
                .padding(BotInfoMetrics.RECONCILIATION_PADDING),
            verticalArrangement = Arrangement.spacedBy(BotInfoMetrics.RECONCILIATION_PADDING),
        ) {
            BasicText(
                text = title,
                style = type.headline.copy(color = tokens.colors.textPrimary),
                modifier = Modifier.semantics { heading() },
            )
            TimePicker(state = picker)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text(UiStrings.CANCEL) }
                TextButton(onClick = {
                    onConfirm("%02d:%02d".format(picker.hour, picker.minute))
                }) {
                    Text(BotInfoCopy.TIME_CONFIRM)
                }
            }
        }
    }
}

@Composable
private fun BotInfoDataSection(
    state: BotInfoModelState,
    onOpen: (BotInfoRoute) -> Unit,
) {
    SessionSectionLabel(BotInfoCopy.DATA_SECTION)
    SettingsGroupCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            BotInfoEntryRow(
                title = BotInfoCopy.DATA_MEMORY,
                icon = BotInfoEntryIcon.BRAIN,
                section = "memory",
                loadState = state.memoryState,
                count = state.snapshot?.memories?.size ?: 0,
                tag = BotInfoTags.DATA_MEMORY,
                onClick = { onOpen(BotInfoRoute.MEMORY) },
            )
            BotInfoEntryRow(
                title = BotInfoCopy.DATA_ROUTINES,
                icon = BotInfoEntryIcon.REPEAT,
                section = "routines",
                loadState = state.routinesState,
                count = state.snapshot?.routines?.size ?: 0,
                tag = BotInfoTags.DATA_ROUTINES,
                onClick = { onOpen(BotInfoRoute.ROUTINES) },
            )
            BotInfoEntryRow(
                title = BotInfoCopy.DATA_APPROVALS,
                icon = BotInfoEntryIcon.CHECKMARK_SHIELD,
                section = "approvals",
                loadState = state.approvalsState,
                count = state.snapshot?.approvals?.size ?: 0,
                tag = BotInfoTags.DATA_APPROVALS,
                onClick = { onOpen(BotInfoRoute.APPROVALS) },
            )
            BotInfoEntryRow(
                title = BotInfoCopy.DATA_GRANTS,
                icon = BotInfoEntryIcon.KEY,
                section = "grants",
                // iOS uses `model.approvalsState` for the grant entry as well
                // (`BotInfoPage.swift:645-649`).
                loadState = state.approvalsState,
                count = state.snapshot?.grants?.count {
                    it.scope != "once"
                } ?: 0,
                tag = BotInfoTags.DATA_GRANTS,
                onClick = { onOpen(BotInfoRoute.GRANTS) },
            )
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
                text = BotUiStrings.INFO_READFAILED,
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
        SettingsChevron(tint = tokens.colors.textPlaceholder)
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
                    text = UiStrings.CANCEL,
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

@Composable
private fun BotInfoHardwareConnectionSection(
    info: BotHardwareConnectionInfo,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val isEnglish = com.phonedsh.ui.i18n.pdshIsEnglish()
    fun t(zh: String, en: String): String = if (isEnglish) en else zh
    val amberInk = Color(0xFFD97706)

    Column(
        modifier = Modifier.fillMaxWidth().testTag(BotInfoTags.HARDWARE_CARD),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SessionSectionLabel(t("硬件连接", "Hardware connection"))
        SettingsGroupCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (info.online) tokens.colors.success else amberInk),
                    )
                    BasicText(
                        text = info.hardwareLabel.ifBlank { info.deviceKey },
                        style = type.homeBody.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = if (info.online) {
                            t("已连接", "Connected")
                        } else if (info.reconnecting) {
                            t("正在重新连接…", "Reconnecting…")
                        } else {
                            t("已离线", "Offline")
                        },
                        style = type.caption.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (info.online) tokens.colors.success else tokens.colors.textSecondary,
                        ),
                    )
                }
                if (info.detailSummary.isNotBlank()) {
                    BasicText(
                        text = info.detailSummary,
                        style = type.caption.copy(
                            fontSize = 13.sp,
                            color = tokens.colors.textSecondary,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!info.online && info.onReconnect != null) {
                    com.phonedsh.ui.surface.HomePrimaryAction(
                        label = if (info.reconnecting) {
                            t("正在重新连接…", "Reconnecting…")
                        } else {
                            t("重新连接", "Reconnect")
                        },
                        onClick = { if (!info.reconnecting) info.onReconnect.invoke() },
                        tag = BotInfoTags.HARDWARE_RECONNECT,
                    )
                }
                val errorText = info.errorMessage?.takeIf { it.isNotBlank() }
                if (errorText != null) {
                    BasicText(
                        text = errorText,
                        style = type.caption.copy(
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = tokens.colors.danger,
                        ),
                        modifier = Modifier.testTag(BotInfoTags.HARDWARE_ERROR),
                    )
                }
            }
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
