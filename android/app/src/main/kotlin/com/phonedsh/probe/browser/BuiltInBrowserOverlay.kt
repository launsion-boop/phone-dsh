// SPDX-License-Identifier: MIT
package com.phonedsh.probe.browser

import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.phonedsh.browser.BrowserSearchEngine
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.SyncDialogWindowSystemBars

private data class ViaQuickDial(val label: String, val icon: PdshIcon, val url: String)

private fun t(languageId: String?, zh: String, en: String): String =
    UiStrings.settingsNativeText(languageId, zh, en)

/**
 * Framed AutoGLM 2.0 / Manus-style sandbox browser window hosted in a dedicated
 * hardware-accelerated [Dialog] so underlying chat/BotFish animations never cause
 * overdraw or steal frame budget from Chromium WebView scrolling.
 */
@Composable
internal fun BuiltInBrowserOverlay(
    host: AndroidBrowserHost,
    languageId: String? = null,
) {
    Dialog(
        onDismissRequest = { host.hideBrowserUi() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        SyncDialogWindowSystemBars()
        val view = LocalView.current
        val darkTheme = LocalUiDarkTheme.current
        val pageBgArgb = LocalUiTokens.current.colors.page.toArgb()
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR,
            )
            window.setBackgroundDrawable(ColorDrawable(pageBgArgb))
            window.setGravity(android.view.Gravity.FILL)
            window.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )
            window.attributes = window.attributes.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setDimAmount(0f)
            @Suppress("DEPRECATION")
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
            androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)
        }
        BuiltInBrowserContent(host = host, languageId = languageId)
    }
}

@Composable
private fun BuiltInBrowserContent(
    host: AndroidBrowserHost,
    languageId: String?,
) {
    val state by host.state.collectAsState()
    val tokens = LocalUiTokens.current
    val activeTab = state.activeTab
    val isBlank = activeTab == null || activeTab.url.isBlank() || activeTab.url == "about:blank"

    var editingAddress by remember { mutableStateOf(false) }
    var addressDraft by remember { mutableStateOf("") }
    var showTabsGrid by remember { mutableStateOf(false) }
    var showMenuDrawer by remember { mutableStateOf(false) }
    val omnibarFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    val backLabel = t(languageId, "返回", "Back")
    val titleLabel = t(languageId, "Agent 浏览器", "Agent Browser")
    val blankPageLabel = t(languageId, "空白页", "Blank page")
    val newTabLabel = t(languageId, "新标签页", "New Tab")
    val createTabLabel = t(languageId, "新建标签页", "New Tab")
    val closeTabLabel = t(languageId, "关闭标签页", "Close Tab")
    val doneLabel = t(languageId, "完成", "Done")
    val cancelLabel = t(languageId, "取消", "Cancel")
    val clearLabel = t(languageId, "清除地址栏", "Clear address")
    val urlOrSearchPlaceholder = t(languageId, "输入网址或搜索", "URL or search")
    val navBackLabel = t(languageId, "后退", "Back")
    val navForwardLabel = t(languageId, "前进", "Forward")
    val reloadLabel = t(languageId, "重新加载", "Reload")
    val stopLoadingLabel = t(languageId, "停止加载", "Stop loading")
    val menuLabel = t(languageId, "菜单", "Menu")
    val tabsCountLabel = t(languageId, "标签页（${state.tabs.size}）", "Tabs (${state.tabs.size})")
    val agentUsingBannerText = t(languageId, "智能体正在操作此标签页", "Agent is using this tab")
    val takeOverLabel = t(languageId, "接管", "Take over")

    LaunchedEffect(editingAddress) {
        if (editingAddress) {
            omnibarFocusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    BackHandler(enabled = true) {
        when {
            showMenuDrawer -> showMenuDrawer = false
            showTabsGrid -> showTabsGrid = false
            editingAddress -> editingAddress = false
            activeTab?.canGoBack == true -> host.goBackUi()
            else -> host.hideBrowserUi()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar outside the sandbox browser frame
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .padding(horizontal = 8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 6.dp)
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(tokens.colors.surface, CircleShape)
                        .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                        .semantics {
                            contentDescription = backLabel
                            role = Role.Button
                        }
                        .clickable {
                            if (showTabsGrid) showTabsGrid = false else host.hideBrowserUi()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(
                        icon = PdshIcon.CHEVRON_LEFT,
                        size = 18.dp,
                        tint = tokens.colors.primary,
                        contentDescription = null,
                    )
                }

                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PdshIconView(
                        icon = PdshIcon.COMPASS,
                        size = 16.dp,
                        tint = tokens.colors.primary,
                        contentDescription = null,
                    )
                    BasicText(
                        text = titleLabel,
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.primary,
                        ),
                    )
                }
            }

            // Framed sandbox browser window card
            val frameShape = RoundedCornerShape(20.dp)
            Surface(
                shape = frameShape,
                color = tokens.colors.surface,
                shadowElevation = 2.dp,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(
                        start = 14.dp,
                        end = 14.dp,
                        top = 4.dp,
                        bottom = if (state.activeHandoff == null) 12.dp else 4.dp,
                    )
                    .border(0.75.dp, tokens.colors.borderList, frameShape),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (!showTabsGrid && state.isAgentOperating) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.colors.accent.copy(alpha = 0.12f))
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PdshIconView(
                                icon = PdshIcon.COMPASS,
                                size = 14.dp,
                                tint = tokens.colors.accent,
                                contentDescription = null,
                            )
                            BasicText(
                                text = agentUsingBannerText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.primary,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(CircleShape)
                                    .semantics {
                                        contentDescription = takeOverLabel
                                        role = Role.Button
                                    }
                                    .clickable { host.takeOverFromAgent() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(tokens.colors.accent)
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    BasicText(
                                        text = takeOverLabel,
                                        style = TextStyle(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    if (!showTabsGrid && !state.lastNotice.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0x1AF59E0B))
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PdshIconView(
                                icon = PdshIcon.WARNING,
                                size = 14.dp,
                                tint = Color(0xFFD97706),
                                contentDescription = null,
                            )
                            BasicText(
                                text = state.lastNotice.orEmpty(),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(fontSize = 12.sp, color = tokens.colors.primary),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    // Isolated 2dp determinate progress hairline
                    if (!showTabsGrid) {
                        BrowserProgressHairline(host = host, loading = activeTab?.isLoading == true)
                    }

                    // Main Viewport: native FrameLayout visibility toggle (NEVER Compose Modifier.alpha on WebView!)
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        var containerRef by remember { mutableStateOf<FrameLayout?>(null) }
                        DisposableEffect(Unit) {
                            onDispose {
                                containerRef?.let { host.detachFromContainer(it) }
                            }
                        }
                        AndroidView(
                            factory = { ctx ->
                                FrameLayout(ctx).also { frame ->
                                    containerRef = frame
                                    host.attachActiveWebView(frame, visible = !isBlank && !showTabsGrid)
                                }
                            },
                            update = { frame ->
                                containerRef = frame
                                host.attachActiveWebView(frame, visible = !isBlank && !showTabsGrid)
                            },
                            modifier = Modifier.fillMaxSize(),
                        )

                        if (isBlank && !showTabsGrid) {
                            ViaHomeCanvas(
                                languageId = languageId,
                                searchEngine = state.searchEngine,
                                onOpenUrl = { url ->
                                    keyboardController?.hide()
                                    editingAddress = false
                                    host.navigateFromOmnibar(url)
                                },
                            )
                        }

                        if (showTabsGrid) {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                contentPadding = PaddingValues(14.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(tokens.colors.page),
                            ) {
                                items(state.tabs, key = { it.id }) { tab ->
                                    val isActive = tab.id == state.activeTabId
                                    val isTabBlank = tab.url.isBlank() || tab.url == "about:blank"
                                    val hostLabel = if (isTabBlank) {
                                        blankPageLabel
                                    } else {
                                        runCatching { Uri.parse(tab.url).host }.getOrNull()
                                            ?.takeIf { it.isNotBlank() } ?: tab.url
                                    }
                                    val tabTitleLabel = tab.title.ifBlank {
                                        if (isTabBlank) newTabLabel else hostLabel
                                    }
                                    val cardShape = RoundedCornerShape(14.dp)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(cardShape)
                                            .background(tokens.colors.surface)
                                            .border(
                                                if (isActive) 1.8.dp else 0.75.dp,
                                                if (isActive) tokens.colors.accent else tokens.colors.borderList,
                                                cardShape,
                                            )
                                            .clickable {
                                                host.selectTabUi(tab.id)
                                                showTabsGrid = false
                                            },
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(tokens.colors.page.copy(alpha = 0.7f))
                                                .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            PdshIconView(
                                                icon = if (isTabBlank) PdshIcon.COMPASS else PdshIcon.GLOBE,
                                                size = 13.dp,
                                                tint = if (isActive) tokens.colors.accent else tokens.colors.textSecondary,
                                                contentDescription = null,
                                            )
                                            BasicText(
                                                text = tabTitleLabel,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = TextStyle(
                                                    fontSize = 12.5.sp,
                                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = tokens.colors.primary,
                                                ),
                                                modifier = Modifier.weight(1f),
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .minimumInteractiveComponentSize()
                                                    .clip(CircleShape)
                                                    .semantics {
                                                        contentDescription = closeTabLabel
                                                        role = Role.Button
                                                    }
                                                    .clickable { host.closeTabUi(tab.id) },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                PdshIconView(
                                                    icon = PdshIcon.CLOSE,
                                                    size = 12.dp,
                                                    tint = tokens.colors.textSecondary,
                                                    contentDescription = null,
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(0.5.dp)
                                                .background(tokens.colors.borderList),
                                        )
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(112.dp)
                                                .padding(horizontal = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center,
                                        ) {
                                            PdshIconView(
                                                icon = if (isTabBlank) PdshIcon.COMPASS else PdshIcon.GLOBE,
                                                size = 24.dp,
                                                tint = if (isActive) tokens.colors.accent.copy(alpha = 0.85f) else tokens.colors.textPlaceholder,
                                                contentDescription = null,
                                            )
                                            Spacer(modifier = Modifier.height(8.dp))
                                            BasicText(
                                                text = hostLabel,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                style = TextStyle(
                                                    fontSize = 11.5.sp,
                                                    color = tokens.colors.textSecondary,
                                                    textAlign = TextAlign.Center,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(tokens.colors.borderList))

                    // Bottom bar: either in-card tabs grid toolbar or Via single-hand bottom bar
                    if (showTabsGrid) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.colors.surface)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(CircleShape)
                                    .semantics {
                                        contentDescription = createTabLabel
                                        role = Role.Button
                                    }
                                    .clickable {
                                        host.newTabUi()
                                        showTabsGrid = false
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                PdshIconView(
                                    icon = PdshIcon.PLUS,
                                    size = 18.dp,
                                    tint = tokens.colors.primary,
                                    contentDescription = null,
                                )
                            }
                            BasicText(
                                text = tabsCountLabel,
                                style = TextStyle(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = tokens.colors.textSecondary,
                                    textAlign = TextAlign.Center,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(CircleShape)
                                    .clickable { showTabsGrid = false }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = doneLabel,
                                    style = TextStyle(
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tokens.colors.primary,
                                    ),
                                )
                            }
                        }
                    } else if (editingAddress) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.colors.surface)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(tokens.colors.page)
                                    .padding(start = 12.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PdshIconView(
                                    icon = PdshIcon.GLOBE,
                                    size = 14.dp,
                                    tint = tokens.colors.textSecondary,
                                    contentDescription = null,
                                )
                                BasicTextField(
                                    value = addressDraft,
                                    onValueChange = { addressDraft = it },
                                    singleLine = true,
                                    textStyle = TextStyle(fontSize = 14.sp, color = tokens.colors.primary),
                                    cursorBrush = SolidColor(tokens.colors.accent),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                                    keyboardActions = KeyboardActions(
                                        onGo = {
                                            val q = addressDraft
                                            editingAddress = false
                                            keyboardController?.hide()
                                            host.navigateFromOmnibar(q)
                                        },
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .focusRequester(omnibarFocusRequester),
                                    decorationBox = { inner ->
                                        if (addressDraft.isEmpty()) {
                                            BasicText(
                                                text = urlOrSearchPlaceholder,
                                                style = TextStyle(fontSize = 14.sp, color = tokens.colors.textPlaceholder),
                                            )
                                        }
                                        inner()
                                    },
                                )
                                if (addressDraft.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .clip(CircleShape)
                                            .semantics {
                                                contentDescription = clearLabel
                                                role = Role.Button
                                            }
                                            .clickable { addressDraft = "" },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        PdshIconView(
                                            icon = PdshIcon.CLOSE,
                                            size = 13.dp,
                                            tint = tokens.colors.textSecondary,
                                            contentDescription = null,
                                        )
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clickable { editingAddress = false }
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = cancelLabel,
                                    style = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.colors.surface),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .padding(horizontal = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(0.dp),
                            ) {
                                val backEnabled = activeTab?.canGoBack == true
                                val fwdEnabled = activeTab?.canGoForward == true

                                ViaBarIconButton(
                                    icon = PdshIcon.CHEVRON_LEFT,
                                    contentDescription = navBackLabel,
                                    enabled = backEnabled,
                                    onClick = { host.goBackUi() },
                                )
                                ViaBarIconButton(
                                    icon = PdshIcon.CHEVRON_RIGHT,
                                    contentDescription = navForwardLabel,
                                    enabled = fwdEnabled,
                                    onClick = { host.goForwardUi() },
                                )

                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                        .clip(CircleShape)
                                        .background(tokens.colors.page)
                                        .clickable {
                                            val raw = activeTab?.url.orEmpty()
                                            addressDraft = if (raw == "about:blank") "" else raw
                                            editingAddress = true
                                        }
                                        .padding(start = 10.dp, end = if (isBlank) 10.dp else 0.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (activeTab?.url?.startsWith("https://") == true) {
                                        PdshIconView(
                                            icon = PdshIcon.LOCK_SHIELD,
                                            size = 12.dp,
                                            tint = tokens.colors.textSecondary,
                                            contentDescription = null,
                                        )
                                    }
                                    val displayTitle = when {
                                        isBlank -> urlOrSearchPlaceholder
                                        !activeTab?.title.isNullOrBlank() -> activeTab!!.title
                                        else -> runCatching { Uri.parse(activeTab?.url).host }.getOrNull() ?: activeTab?.url.orEmpty()
                                    }
                                    BasicText(
                                        text = displayTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (isBlank) tokens.colors.textSecondary else tokens.colors.primary,
                                        ),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!isBlank) {
                                        val actionDesc = if (activeTab?.isLoading == true) stopLoadingLabel else reloadLabel
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clip(CircleShape)
                                                .semantics {
                                                    contentDescription = actionDesc
                                                    role = Role.Button
                                                }
                                                .clickable { host.reloadOrStopUi() },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            PdshIconView(
                                                icon = if (activeTab?.isLoading == true) PdshIcon.CLOSE else PdshIcon.REFRESH,
                                                size = 13.dp,
                                                tint = tokens.colors.textSecondary,
                                                contentDescription = null,
                                            )
                                        }
                                    }
                                }

                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clip(CircleShape)
                                        .semantics {
                                            contentDescription = tabsCountLabel
                                            role = Role.Button
                                        }
                                        .clickable {
                                            editingAddress = false
                                            showTabsGrid = true
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .border(1.5.dp, tokens.colors.primary.copy(alpha = 0.72f), RoundedCornerShape(5.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = state.tabs.size.coerceAtMost(99).toString(),
                                            style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tokens.colors.primary),
                                        )
                                    }
                                }

                                ViaBarIconButton(
                                    icon = PdshIcon.MENU,
                                    contentDescription = menuLabel,
                                    enabled = true,
                                    onClick = { showMenuDrawer = true },
                                )
                            }
                            BrowserProgressHairline(host = host, loading = activeTab?.isLoading == true)
                        }
                    }
                }
            }

            // Bottom footer below the framed sandbox card (AutoGLM 2.0 style takeover / caption bar)
            val handoff = state.activeHandoff
            if (handoff != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicText(
                        text = handoff.reason,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontSize = 12.5.sp,
                            color = tokens.colors.textSecondary,
                            textAlign = TextAlign.Center,
                        ),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(tokens.colors.surface)
                                .border(0.75.dp, tokens.colors.borderList, RoundedCornerShape(14.dp))
                                .clickable { host.cancelHandoff() }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PdshIconView(
                                icon = PdshIcon.CLOSE,
                                size = 14.dp,
                                tint = tokens.colors.textSecondary,
                                contentDescription = null,
                            )
                            BasicText(
                                text = cancelLabel,
                                style = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(tokens.colors.accent)
                                .clickable { host.completeHandoff() }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PdshIconView(
                                icon = PdshIcon.CHECK,
                                size = 14.dp,
                                tint = Color.White,
                                contentDescription = null,
                            )
                            BasicText(
                                text = t(languageId, "完成并返回", "Done"),
                                style = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White),
                            )
                        }
                    }
                }
            }
        }

        if (showMenuDrawer) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x55000000))
                    .clickable { showMenuDrawer = false },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                    color = tokens.colors.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = false) {},
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                        ViaMenuRow(
                            icon = if (activeTab?.desktopMode == true) PdshIcon.DEVICE else PdshIcon.DESKTOP_COMPUTER,
                            title = if (activeTab?.desktopMode == true) {
                                t(languageId, "切换回移动版网页", "Switch to Mobile Site")
                            } else {
                                t(languageId, "切换为桌面版网页", "Request Desktop Site")
                            },
                            onClick = {
                                host.toggleDesktopModeUi()
                                showMenuDrawer = false
                            },
                        )
                        ViaMenuRow(
                            icon = PdshIcon.REFRESH,
                            title = t(languageId, "刷新页面", "Reload"),
                            onClick = {
                                host.reloadOrStopUi()
                                showMenuDrawer = false
                            },
                        )
                        val nextEngine = if (state.searchEngine == BrowserSearchEngine.DuckDuckGo) {
                            BrowserSearchEngine.Wikipedia
                        } else {
                            BrowserSearchEngine.DuckDuckGo
                        }
                        val currentEngineName = when (state.searchEngine) {
                            BrowserSearchEngine.DuckDuckGo -> "DuckDuckGo"
                            BrowserSearchEngine.Wikipedia -> t(languageId, "维基百科", "Wikipedia")
                            is BrowserSearchEngine.Custom -> t(languageId, "自定义", "Custom")
                        }
                        ViaMenuRow(
                            icon = PdshIcon.SEARCH,
                            title = t(
                                languageId,
                                "搜索引擎：$currentEngineName",
                                "Search Engine: $currentEngineName",
                            ),
                            onClick = {
                                host.setSearchEngine(nextEngine)
                                showMenuDrawer = false
                            },
                        )
                        ViaMenuRow(
                            icon = PdshIcon.TRASH,
                            title = t(languageId, "清除浏览数据与 Cookie", "Clear Browsing Data & Cookies"),
                            destructive = true,
                            onClick = {
                                host.clearDataUi("all")
                                showMenuDrawer = false
                            },
                        )
                        ViaMenuRow(
                            icon = PdshIcon.CLOSE,
                            title = t(languageId, "隐藏浏览器（保持后台运行）", "Hide Browser (Keep Running)"),
                            onClick = {
                                showMenuDrawer = false
                                host.hideBrowserUi()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserProgressHairline(host: AndroidBrowserHost, loading: Boolean) {
    if (!loading) return
    val tokens = LocalUiTokens.current
    val frac by host.progress.collectAsState()
    if (frac >= 0.99f) return
    Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth(frac.coerceIn(0.08f, 1f))
                .height(2.dp)
                .background(tokens.colors.accent),
        )
    }
}

@Composable
private fun ViaHomeCanvas(
    languageId: String?,
    searchEngine: BrowserSearchEngine,
    onOpenUrl: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    var query by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val clearLabel = t(languageId, "清除搜索词", "Clear search")
    val quickDials = remember(languageId, searchEngine) {
        listOf(
            ViaQuickDial("GitHub", PdshIcon.GITHUB_MARK, "https://github.com"),
            ViaQuickDial(t(languageId, "搜索", "Search"), PdshIcon.SEARCH, searchEngine.homeUrl),
            ViaQuickDial(t(languageId, "维基百科", "Wikipedia"), PdshIcon.GLOBE, "https://en.wikipedia.org"),
            ViaQuickDial("DeepSeek", PdshIcon.CHAT_BUBBLE, "https://chat.deepseek.com"),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.surface)
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        PdshIconView(
            icon = PdshIcon.COMPASS,
            size = 36.dp,
            tint = tokens.colors.primary.copy(alpha = 0.85f),
            contentDescription = null,
        )
        Spacer(modifier = Modifier.height(10.dp))
        BasicText(
            text = t(languageId, "Agent 浏览器", "Agent Browser"),
            style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = tokens.colors.primary),
        )
        Spacer(modifier = Modifier.height(5.dp))
        BasicText(
            text = t(languageId, "轻量隔离环境 · 登录态与 Agent 共享", "Lightweight isolated browser · Shared login state"),
            style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
        )
        Spacer(modifier = Modifier.height(22.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(CircleShape)
                .background(tokens.colors.page)
                .border(0.75.dp, tokens.colors.borderList, CircleShape)
                .clickable {
                    searchFocusRequester.requestFocus()
                    keyboardController?.show()
                }
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PdshIconView(
                icon = PdshIcon.SEARCH,
                size = 15.dp,
                tint = tokens.colors.textSecondary,
                contentDescription = null,
            )
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(fontSize = 14.5.sp, color = tokens.colors.primary),
                cursorBrush = SolidColor(tokens.colors.accent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        val trimmed = query.trim()
                        if (trimmed.isNotEmpty()) {
                            query = ""
                            onOpenUrl(trimmed)
                        }
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(searchFocusRequester),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            BasicText(
                                text = t(languageId, "输入网址或搜索内容", "Search or enter URL"),
                                style = TextStyle(fontSize = 14.sp, color = tokens.colors.textSecondary),
                            )
                        }
                        inner()
                    }
                },
            )
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .semantics {
                            contentDescription = clearLabel
                            role = Role.Button
                        }
                        .clickable { query = "" },
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(
                        icon = PdshIcon.CLOSE,
                        size = 13.dp,
                        tint = tokens.colors.textSecondary,
                        contentDescription = null,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            quickDials.forEach { item ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable { onOpenUrl(item.url) },
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(tokens.colors.page),
                        contentAlignment = Alignment.Center,
                    ) {
                        PdshIconView(
                            icon = item.icon,
                            size = 20.dp,
                            tint = tokens.colors.primary,
                            contentDescription = item.label,
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    BasicText(
                        text = item.label,
                        style = TextStyle(fontSize = 12.sp, color = tokens.colors.textSecondary),
                    )
                }
            }
        }
    }
}

@Composable
private fun ViaBarIconButton(
    icon: PdshIcon,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .semantics {
                this.contentDescription = contentDescription
                role = Role.Button
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = icon,
            size = 17.dp,
            tint = if (enabled) tokens.colors.primary else tokens.colors.textPlaceholder,
            contentDescription = null,
        )
    }
}

@Composable
private fun ViaMenuRow(
    icon: PdshIcon,
    title: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val ink = if (destructive) tokens.colors.danger else tokens.colors.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PdshIconView(
            icon = icon,
            size = 18.dp,
            tint = if (destructive) tokens.colors.danger else tokens.colors.textSecondary,
            contentDescription = null,
        )
        BasicText(
            text = title,
            style = TextStyle(
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = ink,
            ),
        )
    }
}

/**
 * Floating interactive handoff card shown above active chat whenever the harness
 * calls `browser_handoff` and the built-in browser is currently hidden.
 */
@Composable
internal fun BrowserHandoffChatCard(
    handoff: AndroidBrowserHandoffUi,
    onOpenBrowser: () -> Unit,
    onComplete: () -> Unit,
    onCancel: () -> Unit,
    languageId: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val browserFallbackTitle = t(languageId, "Agent 浏览器", "Agent Browser")
    val domain = remember(handoff.url, browserFallbackTitle) {
        runCatching { Uri.parse(handoff.url).host }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: if (handoff.url == "about:blank") browserFallbackTitle else handoff.url
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = tokens.colors.surface,
        shadowElevation = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .border(0.75.dp, tokens.colors.borderList, RoundedCornerShape(16.dp)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(tokens.colors.accent.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(
                        icon = PdshIcon.COMPASS,
                        size = 19.dp,
                        tint = tokens.colors.accent,
                        contentDescription = null,
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    BasicText(
                        text = t(languageId, "需要你在浏览器中操作", "Action needed in browser"),
                        style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = tokens.colors.primary),
                    )
                    BasicText(
                        text = handoff.reason,
                        style = TextStyle(fontSize = 13.sp, color = tokens.colors.textSecondary),
                    )
                    BasicText(
                        text = domain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(fontSize = 11.5.sp, color = tokens.colors.textPlaceholder),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(tokens.colors.accent)
                        .clickable(onClick = onOpenBrowser)
                        .padding(vertical = 9.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PdshIconView(
                        icon = PdshIcon.GLOBE,
                        size = 14.dp,
                        tint = Color.White,
                        contentDescription = null,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    BasicText(
                        text = t(languageId, "打开浏览器", "Open Browser"),
                        style = TextStyle(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White),
                    )
                }
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(tokens.colors.page)
                        .clickable(onClick = onComplete)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = t(languageId, "已完成", "Done"),
                        style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tokens.colors.primary),
                    )
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = t(languageId, "取消", "Cancel"),
                        style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tokens.colors.textSecondary),
                    )
                }
            }
        }
    }
}
