// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TvAdbAppsTab(
    state: TvAdbRemoteUiState,
    languageId: String?,
    onRefresh: () -> Unit,
    onAction: (TvAdbAction, String, String?) -> Unit,
    onOpenPlayOnTvHome: () -> Unit,
    onOpenPlayOnTvUrl: (String, () -> Unit) -> Unit,
    onOpenPlayOnTvApp: (TvPlayOnTvApp) -> Unit,
    onDeletePlayOnTvApp: (TvPlayOnTvApp) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    var webUrl by remember { mutableStateOf("") }
    var pendingDeleteApp by remember { mutableStateOf<TvPlayOnTvApp?>(null) }
    val enabled = state.host.isNotBlank()
    val filtered = remember(state.installedApps, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) state.installedApps
        else state.installedApps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    pendingDeleteApp?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteApp = null },
            containerColor = TvMotionPalette.Surface,
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.82f),
            title = { Text(TvMotionStrings.deleteAppDialogTitle(languageId)) },
            text = { Text(TvMotionStrings.deleteAppDialogMessage(languageId, target.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteApp = null
                        onDeletePlayOnTvApp(target)
                    },
                ) {
                    Text(
                        text = TvMotionStrings.delete(languageId),
                        color = TvMotionPalette.DangerText,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteApp = null }) {
                    Text(
                        text = TvMotionStrings.cancel(languageId),
                        color = Color.White.copy(alpha = 0.78f),
                    )
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // PlayOnTV dynamic web container card (clean matte dark)
        item(key = "playontv_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(TvMotionPalette.Surface)
                    .border(1.dp, TvMotionPalette.Border, RoundedCornerShape(16.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = TvMotionStrings.playOnTvDynamicApps(languageId),
                        style = TextStyle(color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF408FF5))
                            .alpha(if (enabled) 1f else 0.45f)
                            .clickable(enabled = enabled, onClick = onOpenPlayOnTvHome)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        BasicText(
                            text = TvMotionStrings.openLobby(languageId),
                            style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicTextField(
                        value = webUrl,
                        onValueChange = { webUrl = it },
                        singleLine = true,
                        enabled = enabled,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(
                            onGo = {
                                if (webUrl.isNotBlank()) onOpenPlayOnTvUrl(webUrl) { webUrl = "" }
                            },
                        ),
                        textStyle = TextStyle(color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                        cursorBrush = SolidColor(Color(0xFF408FF5)),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color(0xFF22293A))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        decorationBox = { inner ->
                            if (webUrl.isEmpty()) {
                                BasicText(
                                    text = TvMotionStrings.webUrlPlaceholder(languageId),
                                    style = TextStyle(color = Color.White.copy(alpha = 0.38f), fontSize = 12.5.sp),
                                )
                            }
                            inner()
                        },
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (enabled && webUrl.isNotBlank()) Color(0xFF2B6BD6) else Color(0xFF283044))
                            .clickable(enabled = enabled && webUrl.isNotBlank()) {
                                onOpenPlayOnTvUrl(webUrl) { webUrl = "" }
                            }
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                    ) {
                        BasicText(
                            text = TvMotionStrings.open(languageId),
                            style = TextStyle(color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }

                if (state.playOnTvApps.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.playOnTvApps.forEach { pApp ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF22293A))
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    BasicText(
                                        text = pApp.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    BasicText(
                                        text = if (pApp.type == "app") {
                                            TvMotionStrings.appKindApp(languageId)
                                        } else {
                                            TvMotionStrings.appKindGame(languageId)
                                        },
                                        style = TextStyle(color = Color.White.copy(alpha = 0.5f), fontSize = 12.sp),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(Color(0xFF33415C))
                                        .clickable(enabled = enabled) { onOpenPlayOnTvApp(pApp) }
                                        .padding(horizontal = 9.dp, vertical = 6.dp),
                                ) {
                                    BasicText(
                                        text = TvMotionStrings.launch(languageId),
                                        style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(Color(0x26E5484D))
                                        .clickable(enabled = enabled) { pendingDeleteApp = pApp }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                ) {
                                    BasicText(
                                        text = TvMotionStrings.delete(languageId),
                                        style = TextStyle(color = TvMotionPalette.DangerText, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Search + Refresh bar (directly below PlayOnTV dynamic apps)
        item(key = "search_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicTextField(
                    value = search,
                    onValueChange = { search = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                    cursorBrush = SolidColor(Color(0xFF408FF5)),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color(0xFF191E2B))
                        .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(11.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    decorationBox = { inner ->
                        if (search.isEmpty()) {
                            BasicText(
                                text = TvMotionStrings.searchInstalledApps(languageId),
                                style = TextStyle(color = Color.White.copy(alpha = 0.4f), fontSize = 13.sp),
                            )
                        }
                        inner()
                    },
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color(0xFF22293A))
                        .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(11.dp))
                        .clickable(enabled = enabled && !state.appsLoading) { onRefresh() }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    BasicText(
                        text = if (state.appsLoading) {
                            TvMotionStrings.loading(languageId)
                        } else {
                            TvMotionStrings.refresh(languageId)
                        },
                        style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    )
                }
            }
        }

        // Installed apps list (clean single-line: app name + Open)
        when {
            state.appsLoading && state.installedApps.isEmpty() -> {
                item(key = "apps_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(100.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF171C28))
                            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = TvMotionStrings.loadingApps(languageId),
                            style = TextStyle(color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp),
                        )
                    }
                }
            }
            filtered.isEmpty() -> {
                item(key = "apps_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(100.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF171C28))
                            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = if (state.appsLoaded) {
                                TvMotionStrings.noMatchingApps(languageId)
                            } else {
                                TvMotionStrings.tapRefreshToLoadApps(languageId)
                            },
                            style = TextStyle(color = Color.White.copy(alpha = 0.55f), fontSize = 13.sp),
                        )
                    }
                }
            }
            else -> {
                items(filtered, key = { it.packageName }) { app ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF171C28))
                            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(12.dp))
                            .clickable(enabled = enabled) {
                                onAction(
                                    TvAdbAction.LAUNCH,
                                    app.packageName,
                                    TvMotionStrings.launchedAppToast(languageId, app.label),
                                )
                            }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = app.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF28344B))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            BasicText(
                                text = TvMotionStrings.open(languageId),
                                style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                }
            }
        }

        // 2x2 quick system entries placed at the bottom
        item(key = "quick_system") {
            Column(
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteKeyButton(TvMotionStrings.systemSettings(languageId), enabled, filled = false, compact = true, modifier = Modifier.weight(1f)) {
                        onAction(TvAdbAction.OPEN_SETTINGS, "", TvMotionStrings.openedSettingsToast(languageId))
                    }
                    RemoteKeyButton(TvMotionStrings.wifiSettings(languageId), enabled, filled = false, compact = true, modifier = Modifier.weight(1f)) {
                        onAction(TvAdbAction.OPEN_WIFI, "", TvMotionStrings.openedWifiToast(languageId))
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteKeyButton(TvMotionStrings.wakeScreen(languageId), enabled, filled = false, compact = true, modifier = Modifier.weight(1f)) {
                        onAction(TvAdbAction.WAKEUP, "", TvMotionStrings.wokenUpToast(languageId))
                    }
                    RemoteKeyButton(TvMotionStrings.sleepStandby(languageId), enabled, filled = false, compact = true, modifier = Modifier.weight(1f)) {
                        onAction(TvAdbAction.SLEEP, "", TvMotionStrings.sleepToast(languageId))
                    }
                }
            }
        }
    }
}
