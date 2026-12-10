// Native device-apps management page aligned with spec/device/v1/device-app.md §13.
// SPDX-License-Identifier: MIT
//
// Read-only `app.info` refreshes only when the device is connected (zero sends while
// disconnected); deleting an app always goes through an explicit confirmation step.
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.bot.deviceapp.DeviceAppCustomerText
import com.phonedsh.bot.deviceapp.DeviceAppsPageModel
import com.phonedsh.bot.deviceapp.DeviceAppsRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.theme.LocalUiTokens

public object DeviceAppsPageTags {
    public const val ROOT: String = "pdsh.device_apps.root"
    public const val REFRESH: String = "pdsh.device_apps.refresh"
    public const val BANNER: String = "pdsh.device_apps.banner"
    public const val FREE_SPACE: String = "pdsh.device_apps.free_space"
    public const val RUNNING_CARD: String = "pdsh.device_apps.running_card"
    public const val EMPTY: String = "pdsh.device_apps.empty"
    public const val NOT_CONNECTED: String = "pdsh.device_apps.not_connected"
    public const val DELETE_CONFIRM_CARD: String = "pdsh.device_apps.delete_confirm"
    public const val DELETE_CONFIRM_OK: String = "pdsh.device_apps.delete_confirm.ok"
    public const val DELETE_CONFIRM_CANCEL: String = "pdsh.device_apps.delete_confirm.cancel"

    public fun openButton(appId: String): String = "pdsh.device_apps.open.$appId"
    public fun stopButton(appId: String): String = "pdsh.device_apps.stop.$appId"
    public fun deleteButton(appId: String): String = "pdsh.device_apps.delete.$appId"
}

/** Snapshot input for [DeviceAppsPage]; projects [DeviceAppsPageModel] state. */
@Immutable
public data class DeviceAppsPageFacts(
    public val deviceName: String,
    public val connected: Boolean,
    public val phase: DeviceAppsPageModel.Phase = DeviceAppsPageModel.Phase.Loading,
    public val rows: List<DeviceAppsRow> = emptyList(),
    public val freeSpace: String? = null,
    public val banner: DeviceAppsPageModel.Banner? = null,
    public val busy: Boolean = false,
    public val busyRowId: String? = null,
    public val pendingDelete: DeviceAppsRow? = null,
) {
    public val runningRow: DeviceAppsRow?
        get() = rows.firstOrNull { it.running }

    public val listRows: List<DeviceAppsRow>
        get() {
            val running = runningRow ?: return rows
            return rows.filter { it.id != running.id }
        }
}

@Composable
public fun DeviceAppsPage(
    facts: DeviceAppsPageFacts,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (DeviceAppsRow) -> Unit,
    onStop: (DeviceAppsRow) -> Unit,
    onRequestDelete: (DeviceAppsRow) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissBanner: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current

    // Only triggers read-only `app.info` while connected and in initial Loading state;
    // disconnected devices send zero requests.
    LaunchedEffect(facts.connected, facts.phase) {
        if (facts.connected && facts.phase is DeviceAppsPageModel.Phase.Loading) {
            onRefresh()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(DeviceAppsPageTags.ROOT),
    ) {
        SettingsNavBar(
            title = "设备应用",
            onBack = onBack,
            trailing = {
                val refreshEnabled = facts.connected && !facts.busy
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(
                            if (refreshEnabled) tokens.colors.userBubble
                            else tokens.colors.userBubble.copy(alpha = 0.5f),
                        )
                        .clickable(enabled = refreshEnabled, role = Role.Button, onClick = onRefresh)
                        .testTag(DeviceAppsPageTags.REFRESH)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = if (facts.busy && facts.busyRowId == null) "刷新中" else "刷新",
                        style = settingsLabelStyle().copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (refreshEnabled) tokens.colors.textPrimary else tokens.colors.tertiary,
                        ),
                        maxLines = 1,
                    )
                }
            },
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "apps.device_header") {
                BasicText(
                    text = DeviceAppsPageModel.deviceName(facts.deviceName),
                    style = settingsFootnoteStyle().copy(
                        fontSize = 13.sp,
                        color = tokens.colors.textSecondary,
                    ),
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

            val banner = facts.banner
            if (banner != null) {
                item(key = "apps.banner") {
                    SettingsGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button, onClick = onDismissBanner)
                                .testTag(DeviceAppsPageTags.BANNER)
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = banner.text,
                                style = settingsFootnoteStyle().copy(
                                    fontSize = 14.sp,
                                    color = if (banner.isError) tokens.colors.pageWarning else tokens.colors.textPrimary,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            val deleteTarget = facts.pendingDelete
            if (deleteTarget != null) {
                item(key = "apps.delete_confirm") {
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(DeviceAppsPageTags.DELETE_CONFIRM_CARD)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            BasicText(
                                text = "确认删除「${deleteTarget.title}」？",
                                style = settingsLabelStyle().copy(
                                    fontWeight = FontWeight.SemiBold,
                                    color = tokens.colors.textPrimary,
                                ),
                            )
                            BasicText(
                                text = DeviceAppCustomerText.DELETE_CONFIRMATION,
                                style = settingsFootnoteStyle().copy(
                                    fontSize = 13.sp,
                                    color = tokens.colors.textSecondary,
                                ),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            ) {
                                DeviceAppActionPill(
                                    text = "取消",
                                    destructive = false,
                                    enabled = !facts.busy,
                                    tag = DeviceAppsPageTags.DELETE_CONFIRM_CANCEL,
                                    onClick = onCancelDelete,
                                )
                                DeviceAppActionPill(
                                    text = "确认删除",
                                    destructive = true,
                                    enabled = !facts.busy,
                                    tag = DeviceAppsPageTags.DELETE_CONFIRM_OK,
                                    onClick = onConfirmDelete,
                                )
                            }
                        }
                    }
                }
            }

            when (val phase = facts.phase) {
                is DeviceAppsPageModel.Phase.NotConnected -> {
                    item(key = "apps.not_connected") {
                        SettingsGroupCard {
                            BasicText(
                                text = DeviceAppCustomerText.PAGE_NOT_CONNECTED,
                                style = settingsFootnoteStyle().copy(
                                    fontSize = 14.sp,
                                    color = tokens.colors.pageWarning,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(DeviceAppsPageTags.NOT_CONNECTED)
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                            )
                        }
                    }
                }
                is DeviceAppsPageModel.Phase.Loading -> {
                    item(key = "apps.loading") {
                        SettingsGroupCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = tokens.colors.textSecondary,
                                )
                                BasicText(
                                    text = "正在读取设备应用…",
                                    style = settingsFootnoteStyle().copy(
                                        fontSize = 14.sp,
                                        color = tokens.colors.textSecondary,
                                    ),
                                )
                            }
                        }
                    }
                }
                is DeviceAppsPageModel.Phase.Failed -> {
                    item(key = "apps.failed") {
                        SettingsGroupCard {
                            BasicText(
                                text = phase.message,
                                style = settingsFootnoteStyle().copy(
                                    fontSize = 14.sp,
                                    color = tokens.colors.pageWarning,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                            )
                        }
                    }
                }
                is DeviceAppsPageModel.Phase.Ready -> {
                    val running = facts.runningRow
                    if (running != null) {
                        item(key = "apps.running") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                SettingsSectionLabel(title = "正在运行", indent = 20.dp)
                                SettingsGroupCard {
                                    DeviceAppRowItem(
                                        row = running,
                                        busy = facts.busy,
                                        isThisBusy = facts.busyRowId == running.id,
                                        cardTag = DeviceAppsPageTags.RUNNING_CARD,
                                        onPrimary = { onStop(running) },
                                        primaryLabel = "停止",
                                        primaryTag = DeviceAppsPageTags.stopButton(running.id),
                                        onDelete = { onRequestDelete(running) },
                                    )
                                }
                            }
                        }
                    }

                    if (facts.rows.isEmpty()) {
                        item(key = "apps.empty") {
                            SettingsGroupCard {
                                BasicText(
                                    text = DeviceAppCustomerText.EMPTY_DEVICE,
                                    style = settingsFootnoteStyle().copy(
                                        fontSize = 14.sp,
                                        color = tokens.colors.textSecondary,
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(DeviceAppsPageTags.EMPTY)
                                        .padding(horizontal = 16.dp, vertical = 18.dp),
                                )
                            }
                        }
                    } else if (facts.listRows.isNotEmpty()) {
                        item(key = "apps.list") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                SettingsSectionLabel(title = "设备上的应用", indent = 20.dp)
                                SettingsGroupCard {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp),
                                    ) {
                                        for (row in facts.listRows) {
                                            DeviceAppRowItem(
                                                row = row,
                                                busy = facts.busy,
                                                isThisBusy = facts.busyRowId == row.id,
                                                cardTag = "pdsh.device_apps.row.${row.id}",
                                                onPrimary = { onOpen(row) },
                                                primaryLabel = "打开",
                                                primaryTag = DeviceAppsPageTags.openButton(row.id),
                                                onDelete = { onRequestDelete(row) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (!facts.freeSpace.isNullOrBlank()) {
                        item(key = "apps.free_space") {
                            BasicText(
                                text = facts.freeSpace,
                                style = settingsFootnoteStyle().copy(
                                    fontSize = 12.sp,
                                    color = tokens.colors.textSecondary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(DeviceAppsPageTags.FREE_SPACE)
                                    .padding(horizontal = 20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceAppRowItem(
    row: DeviceAppsRow,
    busy: Boolean,
    isThisBusy: Boolean,
    cardTag: String,
    onPrimary: () -> Unit,
    primaryLabel: String,
    primaryTag: String,
    onDelete: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val paletteIndex = DeviceAppsPageModel.iconTint(row.id, DeviceAppsPageModel.ICON_PALETTE.size)
    val badgeColor = Color(0xFF000000L or DeviceAppsPageModel.ICON_PALETTE[paletteIndex])
    val glyph = DeviceAppsPageModel.iconGlyph(row.title)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .testTag(cardTag)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(badgeColor),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = glyph,
                style = settingsLabelStyle().copy(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = tokens.colors.page,
                ),
                maxLines = 1,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = row.title,
                style = settingsLabelStyle().copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!row.detail.isNullOrBlank()) {
                BasicText(
                    text = row.detail.orEmpty(),
                    style = settingsFootnoteStyle().copy(
                        fontSize = 12.sp,
                        color = tokens.colors.textSecondary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DeviceAppActionPill(
            text = if (isThisBusy) "处理中" else primaryLabel,
            destructive = false,
            enabled = !busy,
            tag = primaryTag,
            onClick = onPrimary,
        )
        DeviceAppActionPill(
            text = "删除",
            destructive = true,
            enabled = !busy,
            tag = DeviceAppsPageTags.deleteButton(row.id),
            onClick = onDelete,
        )
    }
}

@Composable
private fun DeviceAppActionPill(
    text: String,
    destructive: Boolean,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val bg = when {
        !enabled -> tokens.colors.userBubble.copy(alpha = 0.5f)
        destructive -> tokens.colors.pageWarning.copy(alpha = 0.14f)
        else -> tokens.colors.userBubble
    }
    val fg = when {
        !enabled -> tokens.colors.tertiary
        destructive -> tokens.colors.pageWarning
        else -> tokens.colors.textPrimary
    }
    Box(
        modifier = Modifier
            .height(32.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = settingsLabelStyle().copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
            ),
            maxLines = 1,
        )
    }
}
