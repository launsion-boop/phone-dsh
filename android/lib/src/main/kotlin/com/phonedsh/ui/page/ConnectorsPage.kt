// SPDX-License-Identifier: MIT
//
// ConnectorsPage: the 发现 tab (`examples/probe-app/PhoneDSHProbe/ConnectorsPage.swift`).
//
// A first-level page listing the outside connections DSH has today — devices, web
// search and custom MCP servers — plus the Gmail and GitHub account connectors
// (PC-20261119-android-connectors). Phone data (calendar, contacts…) is a permission, not a
// connector, and lives in 我的 › 手机权限. Picking a connector opens its detail
// sheet; the sheet's one action pushes the setup page once the sheet has gone, so
// the dismissal and the push never run over each other (`:94-108`).
//
// Structure mirrored from the baseline:
//   Section 连接器 { one row per DiscoverConnector }        (`:74-81`)
//   Section 更多   { 插件与工具 → NativeConfigurationPage }  (`:83-89`)
//   .sheet(item: selected) { ConnectorDetailSheet }        (`:94-108`)
//
// The page reads nothing from the engine: every row is a fixed entry whose
// destination is an existing route, so the host only supplies [onOpen].
package com.phonedsh.ui.page

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.lib.R
import com.phonedsh.ui.ConnectorsMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.sheet.PdshSheet
import com.phonedsh.ui.sheet.SheetBackHost
import com.phonedsh.ui.sheet.SheetChrome
import com.phonedsh.ui.surface.HomePrimaryAction
import com.phonedsh.ui.surface.SettingsCardGap
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** One entry of the 连接器 group (`DiscoverConnector`, `ConnectorsPage.swift:12`). */
public enum class DiscoverConnector {
    GMAIL,
    QQ_MAIL,
    NETEASE_MAIL,
    GITHUB,
    TENCENT_DOCS,
    DEVICES,
    WEB_SEARCH,
    MCP,
    ;

    /** Theme-aware glyph tint so dark monochrome marks stay legible in dark mode (BUG-AND-726). */
    internal fun resolvedTint(darkTheme: Boolean, fallback: Color): Color = when {
        tint == Color.Unspecified -> fallback
        this == GITHUB && darkTheme -> fallback
        else -> tint
    }

    internal fun title(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "设备", "Devices")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "网页搜索", "Web search")
        MCP -> UiStrings.settingsNativeText(languageId, "自定义 MCP 服务", "Custom MCP server")
        GMAIL -> "Gmail"
        GITHUB -> "GitHub"
        QQ_MAIL -> UiStrings.settingsNativeText(languageId, "QQ 邮箱", "QQ Mail")
        NETEASE_MAIL -> UiStrings.settingsNativeText(languageId, "网易邮箱", "NetEase Mail")
        TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "腾讯文档", "Tencent Docs")
    }

    /** The mail provider id behind a mailbox row (`MailProvider.id`), else `null`. */
    public val mailProviderId: String?
        get() = when (this) {
            QQ_MAIL -> "qq"
            NETEASE_MAIL -> "netease"
            else -> null
        }

    internal fun subtitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "通过蓝牙连接外设", "Peripherals over Bluetooth")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "让 DSH 搜索和读取网页", "Let DSH search and read the web")
        MCP -> UiStrings.settingsNativeText(languageId, "添加你自己的服务地址", "Add your own server")
        GMAIL -> UiStrings.settingsNativeText(languageId, "连接账号、搜索和阅读邮件", "Connect an account, search and read mail")
        GITHUB -> UiStrings.settingsNativeText(languageId, "浏览已授权的仓库", "Browse authorized repositories")
        QQ_MAIL -> UiStrings.settingsNativeText(languageId, "用授权码登录，在对话里收发邮件", "Sign in with an authorization code to read and send mail in chat")
        NETEASE_MAIL -> UiStrings.settingsNativeText(languageId, "163、126、yeah.net，在对话里收发邮件", "163, 126 and yeah.net mail in chat")
        TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "在对话里查找、阅读和编辑文档", "Find, read and edit documents in chat")
    }

    /** The gray pill on the row, naming what the sheet's action does (`:52-58`). */
    internal fun pillTitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "连接", "Connect")
        GMAIL, GITHUB -> UiStrings.settingsNativeText(languageId, "打开", "Open")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "设置", "Set up")
        MCP -> UiStrings.settingsNativeText(languageId, "添加", "Add")
        QQ_MAIL, NETEASE_MAIL, TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "连接", "Connect")
    }

    /** The sheet's primary action (`actionTitle`, `:243-251`). */
    internal fun actionTitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "连接设备", "Connect a device")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "设置网页搜索", "Set up web search")
        MCP -> UiStrings.settingsNativeText(languageId, "添加服务", "Add a server")
        GMAIL -> UiStrings.settingsNativeText(languageId, "打开 Gmail", "Open Gmail")
        GITHUB -> UiStrings.settingsNativeText(languageId, "打开 GitHub", "Open GitHub")
        QQ_MAIL -> UiStrings.settingsNativeText(languageId, "连接 QQ 邮箱", "Connect QQ Mail")
        NETEASE_MAIL -> UiStrings.settingsNativeText(languageId, "连接网易邮箱", "Connect NetEase Mail")
        TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "连接腾讯文档", "Connect Tencent Docs")
    }

    internal fun summary(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(
            languageId,
            "连接附近的蓝牙外设，读取标准数据或控制提醒。局域网设备在「自定义 MCP 服务」中添加。",
            "Connect nearby Bluetooth peripherals to read standard data or control alerts. LAN devices are added under Custom MCP server.",
        )
        WEB_SEARCH -> UiStrings.settingsNativeText(
            languageId,
            "让 DSH 在对话里搜索网页、打开链接并读取内容，回答时附上来源。",
            "Let DSH search the web, open links and read pages, citing its sources.",
        )
        MCP -> UiStrings.settingsNativeText(
            languageId,
            "填入 MCP 服务的地址和密钥，DSH 就能调用这个服务提供的工具。",
            "Enter an MCP server's address and key so DSH can use the tools it offers.",
        )
        GMAIL -> UiStrings.settingsNativeText(
            languageId,
            "连接 Google 账号后，可以在手机上搜索和阅读 Gmail 邮件。",
            "Connect a Google account to search and read Gmail on this phone.",
        )
        GITHUB -> UiStrings.settingsNativeText(
            languageId,
            "连接 GitHub 账号后，可以在手机上查看你选择的仓库。",
            "Connect a GitHub account to browse the repositories you choose on this phone.",
        )
        QQ_MAIL, NETEASE_MAIL -> UiStrings.settingsNativeText(
            languageId,
            "用邮箱地址和客户端授权码登录后，DSH 可以在对话里搜索、阅读邮件，并在你确认后代你发信。",
            "Sign in with your address and client authorization code so DSH can search and read mail in chat, and send mail after you confirm.",
        )
        TENCENT_DOCS -> UiStrings.settingsNativeText(
            languageId,
            "连接腾讯文档账号后，DSH 可以在对话里查找、阅读、创建和编辑你的文档。",
            "Connect a Tencent Docs account so DSH can find, read, create and edit your documents in chat.",
        )
    }

    /**
     * 关于此连接器 (`aboutRows`, `:268-312`). The keys line is the one platform
     * fact that differs: iOS keeps secrets in the device keychain, this app in the
     * Android Keystore-backed store.
     */
    internal fun aboutRows(languageId: String?): List<ConnectorAboutRow> {
        fun t(zh: String, en: String) = UiStrings.settingsNativeText(languageId, zh, en)
        return when (this) {
            DEVICES -> listOf(
                ConnectorAboutRow(
                    PdshIcon.DEVICE_RADIO,
                    t("蓝牙设备", "Bluetooth devices"),
                    t("只在蓝牙设备页主动扫描，连接后才会发现可用能力。",
                        "Scan is explicit on the Bluetooth devices page; capabilities appear only after connecting."),
                ),
                ConnectorAboutRow(
                    PdshIcon.LOCK_SHIELD,
                    t("每次连接单独授权", "Authorized per connection"),
                    t("每次建立新连接后，需重新授权读取或提醒控制。",
                        "Each new connection needs read or alert permission again."),
                ),
            )
            WEB_SEARCH -> listOf(
                ConnectorAboutRow(
                    PdshIcon.SEARCH,
                    t("跟随模型或自定义来源", "Model or custom source"),
                    t("默认使用模型自带的搜索，也可以填入自己的搜索服务。",
                        "Uses the model's own search by default, or a search service you add."),
                ),
                ConnectorAboutRow(
                    PdshIcon.KEY,
                    t("密钥只存在本机", "Keys stay on this phone"),
                    t("搜索服务的密钥保存在本机的 Android 密钥库里。",
                        "Search service keys are kept in this phone's Android Keystore."),
                ),
            )
            MCP -> listOf(
                ConnectorAboutRow(
                    PdshIcon.NETWORK,
                    t("标准 MCP 协议", "Standard MCP"),
                    t("支持通过 HTTP 访问的 MCP 服务，可以添加多个。",
                        "Works with MCP servers reachable over HTTP; add as many as you need."),
                ),
                ConnectorAboutRow(
                    PdshIcon.KEY,
                    t("密钥只存在本机", "Keys stay on this phone"),
                    t("认证信息只写入本机的 Android 密钥库，不会上传。",
                        "Credentials are written to this phone's Android Keystore only."),
                ),
            )
            GMAIL -> listOf(
                ConnectorAboutRow(
                    PdshIcon.TRAY,
                    t("读取和搜索邮件", "Read and search mail"),
                    t("按发件人、主题或时间查找邮件，点开查看正文。",
                        "Find mail by sender, subject or date and open the message to read it."),
                ),
                ConnectorAboutRow(
                    PdshIcon.LOCK_SHIELD,
                    t("只读授权", "Read-only access"),
                    t("你可以随时断开 Google 账号。", "You can disconnect your Google account at any time."),
                ),
            )
            GITHUB -> listOf(
                ConnectorAboutRow(
                    PdshIcon.BOOK,
                    t("只读仓库元数据", "Read-only repository metadata"),
                    t("只读取你选择的仓库名称和链接，不下载仓库内容。",
                        "Reads only the names and links of repositories you choose; no repository content is downloaded."),
                ),
                ConnectorAboutRow(
                    PdshIcon.LOCK_SHIELD,
                    t("GitHub 授权", "GitHub authorization"),
                    t("在 GitHub 授权。你可以随时断开连接，或到 GitHub 管理授权。",
                        "Authorize on GitHub. You can disconnect here or manage access on GitHub."),
                ),
            )
            QQ_MAIL, NETEASE_MAIL -> listOf(
                t("读取和搜索邮件", "Read and search mail") to
                    t("按主题或收发件人查找最近的邮件并阅读正文；阅读不会把邮件标为已读。",
                        "Find recent mail by subject or address and read it; reading does not mark it as read."),
                t("发信前确认", "Confirm before sending") to
                    t("每次发信都会在手机上显示收件人、主题和正文，由你确认后才发出。",
                        "Each send shows the recipients, subject and text on this phone and waits for your confirmation."),
                t("授权码只存在本机", "Code stays on this phone") to
                    t("授权码保存在本机的 Android 密钥库里，不是邮箱登录密码，可以随时在邮箱设置里停用。",
                        "The code is kept in this phone's Android Keystore. It is not your login password and can be revoked in the mailbox settings."),
            )
            TENCENT_DOCS -> listOf(
                t("读写文档", "Read and write documents") to
                    t("授权范围是读取和编辑文档，不包含管理权限。", "The grant covers reading and editing documents, not management."),
                t("令牌只存在本机", "Token stays on this phone") to
                    t("访问令牌保存在本机的 Android 密钥库里，由本机代为调用，你可以随时断开。",
                        "The access token is kept in this phone's Android Keystore and the app makes the calls; disconnect at any time."),
            )
        }
    }
}

internal data class ConnectorAboutRow(
    val icon: PdshIcon,
    val title: String,
    val detail: String,
)

/** Test tags of the 发现 page. */
public object ConnectorsPageTags {
    public const val ROOT: String = "pdsh.connectors.root"
    public const val LIST: String = "pdsh.connectors.list"
    public const val ROW_PREFIX: String = "pdsh.connectors.row."
    public const val PLUGINS_TOOLS: String = "pdsh.connectors.pluginsTools"
    public const val SHEET: String = "pdsh.connectors.sheet"
    public const val SHEET_ACTION: String = "pdsh.connectors.sheet.action"
}

/**
 * The 发现 tab.
 *
 * @param onOpen a connector's sheet action was taken; the host pushes that
 *   connector's setup page (设备 → 蓝牙设备, 网页搜索 → 网页搜索设置,
 *   自定义 MCP 服务 → MCP, Gmail → Gmail, GitHub → GitHub).
 * @param onOpenPluginsTools 更多 › 插件与工具 (`NativeConfigurationPage`).
 * @param languageId the stored language preference, for the bilingual copy.
 */
@Composable
public fun ConnectorsPage(
    onOpen: (DiscoverConnector) -> Unit,
    onOpenPluginsTools: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
    /** Connectors with a saved account; their pill reads 已连接. */
    connected: Set<DiscoverConnector> = emptySet(),
) {
    val tokens = LocalUiTokens.current
    var selected by rememberSaveable { mutableStateOf<DiscoverConnector?>(null) }
    // The sheet's one action pushes only after the platform hide has finished
    // (`pendingPush` + `onDismiss`, `ConnectorsPage.swift:94-100`).
    var pendingPush by remember { mutableStateOf<DiscoverConnector?>(null) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(ConnectorsPageTags.ROOT),
    ) {
        SettingsNavBar(title = UiStrings.settingsNativeText(languageId, "发现", "Discover"))
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(ConnectorsPageTags.LIST),
            contentPadding = PaddingValues(top = 16.dp, bottom = ConnectorsMetrics.listBottom),
            verticalArrangement = Arrangement.spacedBy(SettingsCardGap),
        ) {
            item(key = "connectors") {
                Column {
                    SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "连接器", "Connectors"))
                    SettingsGroupCard {
                        DiscoverConnector.entries.forEachIndexed { index, connector ->
                            ConnectorRow(
                                connector = connector,
                                languageId = languageId,
                                connected = connector in connected,
                                dividerBelow = index != DiscoverConnector.entries.lastIndex,
                                onSelect = { selected = connector },
                            )
                        }
                    }
                }
            }
            item(key = "more") {
                Column {
                    SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "更多", "More"))
                    SettingsGroupCard {
                        ConnectorLinkRow(
                            label = UiStrings.settingsNativeText(languageId, "插件与工具", "Plugins and tools"),
                            icon = PdshIcon.PUZZLE,
                            onClick = onOpenPluginsTools,
                            modifier = Modifier.testTag(ConnectorsPageTags.PLUGINS_TOOLS),
                        )
                    }
                }
            }
        }
    }
    val connector = selected
    if (connector != null) {
        // The shared sheet's own back host drives the action's dismissal through
        // the same platform hide the scrim, drag and system back use.
        val sheetBackHost = remember(connector) { SheetBackHost() }
        PdshSheet(
            pageId = "connectors",
            chrome = SheetChrome.Connectors,
            backHost = sheetBackHost,
            // Tapping outside or swiping it away closes it, so it has no close
            // button (`:192-194`).
            onDismissRequest = {
                selected = null
                val next = pendingPush
                pendingPush = null
                if (next != null) onOpen(next)
            },
            modifier = Modifier.testTag(ConnectorsPageTags.SHEET),
        ) {
            ConnectorDetailSheet(
                connector = connector,
                languageId = languageId,
                // The push waits for the sheet to finish leaving (`pendingPush` +
                // `onDismiss`, `:94-100`), so the two never animate over each other.
                onOpen = {
                    pendingPush = connector
                    sheetBackHost.dispatch()
                },
            )
        }
    }
}

/** Artwork shared by the Discover row and the connector detail sheet. */
@Composable
private fun ConnectorTile(
    connector: DiscoverConnector,
    size: Dp,
    elevated: Boolean = false,
) {
    val tokens = LocalUiTokens.current
    val iconSize = size * ConnectorsMetrics.TILE_GLYPH_RATIO
    val shape = RoundedCornerShape(size * ConnectorsMetrics.TILE_RADIUS_RATIO)
    Box(
        modifier = Modifier
            .size(size)
            .then(
                if (elevated) {
                    Modifier.shadow(
                        elevation = 10.dp,
                        shape = shape,
                        ambientColor = Color.Black.copy(alpha = 0.08f),
                        spotColor = Color.Black.copy(alpha = 0.08f),
                    )
                } else {
                    Modifier
                },
            )
            .background(tokens.colors.userBubble, shape),
        contentAlignment = Alignment.Center,
    ) {
        when (connector) {
            DiscoverConnector.GMAIL -> Image(
                painter = painterResource(R.drawable.connector_gmail),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
            )
            DiscoverConnector.MCP -> Image(
                painter = painterResource(R.drawable.connector_mcp),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                colorFilter = ColorFilter.tint(tokens.colors.textPrimary),
            )
            DiscoverConnector.GITHUB -> PdshIconView(PdshIcon.GITHUB_MARK, iconSize, tokens.colors.textPrimary, null)
            // The published QQ Mail and Tencent Docs artwork are full app icons; show them as one.
            DiscoverConnector.QQ_MAIL -> Image(
                painter = painterResource(R.drawable.connector_qq_mail),
                contentDescription = null,
                modifier = Modifier.size(size * 0.62f).clip(RoundedCornerShape(size * 0.62f * 0.225f)),
            )
            DiscoverConnector.TENCENT_DOCS -> Image(
                painter = painterResource(R.drawable.connector_tencent_docs),
                contentDescription = null,
                modifier = Modifier.size(size * 0.62f).clip(RoundedCornerShape(size * 0.62f * 0.225f)),
            )
            DiscoverConnector.NETEASE_MAIL -> Image(
                painter = painterResource(R.drawable.connector_netease_mail),
                contentDescription = null,
                modifier = Modifier.size(size * 0.56f),
            )
            DiscoverConnector.DEVICES -> PdshIconView(PdshIcon.DEVICE_RADIO, iconSize, Color(0xFF30B0C7), null)
            DiscoverConnector.WEB_SEARCH -> PdshIconView(PdshIcon.GLOBE, iconSize, Color(0xFF33C759), null)
        }
    }
}

/** One 连接器 row: tile, name and subtitle, the gray pill (`row(_:)`, `:126`). */
@Composable
private fun ConnectorRow(
    connector: DiscoverConnector,
    languageId: String?,
    connected: Boolean,
    dividerBelow: Boolean,
    onSelect: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onSelect)
                .testTag(ConnectorsPageTags.ROW_PREFIX + connector.name.lowercase())
                .semantics(mergeDescendants = true) {}
                .padding(horizontal = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp, vertical = ConnectorsMetrics.rowPaddingV),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectorsMetrics.rowSpacing),
        ) {
            ConnectorTile(connector, ConnectorsMetrics.rowTile)
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    text = connector.title(languageId),
                    style = type.body.copy(color = tokens.colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = connector.subtitle(languageId),
                    style = type.caption.copy(color = tokens.colors.textPlaceholder, fontSize = ConnectorsMetrics.subtitleSize),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicText(
                text = if (connected) UiStrings.settingsNativeText(languageId, "已连接", "Connected") else connector.pillTitle(languageId),
                style = type.body.copy(
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = ConnectorsMetrics.pillTextSize,
                ),
                modifier = Modifier
                    .background(tokens.colors.userBubble, CircleShape)
                    .heightIn(min = ConnectorsMetrics.pillHeight)
                    .padding(horizontal = ConnectorsMetrics.pillPaddingH)
                    .wrapContentHeight(),
            )
        }
        if (dividerBelow) {
            SettingsHairline(Modifier.align(Alignment.BottomCenter).padding(start = ConnectorsMetrics.rowSeparatorInset))
        }
    }
}

/** A plain navigation row inside a card: icon, label, chevron. */
@Composable
private fun ConnectorLinkRow(
    label: String,
    icon: PdshIcon,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = com.phonedsh.ui.SettingsMetrics.GROUPED_LIST_MIN_ROW_HEIGHT_PT.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = tokens.geometry.pageOuterMarginH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(com.phonedsh.ui.HomeMetrics.composerIcon),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(
                icon = icon,
                size = 19.dp,
                tint = tokens.colors.textPrimary,
                contentDescription = null,
            )
        }
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f).padding(start = tokens.spacing.iconText),
        )
        SettingsChevron(tint = tokens.colors.textPlaceholder)
    }
}

/**
 * One connector's sheet: icon, name, the one action, what it is for, then
 * 关于此连接器 (`ConnectorDetailSheet`, `:191`).
 */
@Composable
private fun ConnectorDetailSheet(
    connector: DiscoverConnector,
    languageId: String?,
    onOpen: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = ConnectorsMetrics.sheetBodyBottom),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.heightIn(min = ConnectorsMetrics.sheetTileTop))
        ConnectorTile(connector, ConnectorsMetrics.sheetTile, elevated = true)
        BasicText(
            text = connector.title(languageId),
            style = type.headline.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = ConnectorsMetrics.sheetTitleSize),
            modifier = Modifier.padding(top = ConnectorsMetrics.sheetTitleTop),
        )
        HomePrimaryAction(
            label = connector.actionTitle(languageId),
            onClick = onOpen,
            modifier = Modifier
                .padding(top = ConnectorsMetrics.sheetActionTop)
                .widthIn(max = ConnectorsMetrics.sheetActionMaxWidth),
            tag = ConnectorsPageTags.SHEET_ACTION,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.geometry.pageOuterMarginH)
                .padding(top = ConnectorsMetrics.sheetBodyTop),
            verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.sheetBodySpacing),
        ) {
            BasicText(
                text = connector.summary(languageId),
                style = type.body.copy(color = tokens.colors.textPlaceholder, fontSize = ConnectorsMetrics.sheetBodyTextSize),
            )
            BasicText(
                text = UiStrings.settingsNativeText(languageId, "关于此连接器", "About this connector"),
                style = type.body.copy(color = tokens.colors.textPlaceholder, fontSize = ConnectorsMetrics.sheetBodyTextSize, fontWeight = FontWeight.Medium),
                modifier = Modifier.padding(top = ConnectorsMetrics.aboutHeaderTop),
            )
            val rows = connector.aboutRows(languageId)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.colors.surface, RoundedCornerShape(ConnectorsMetrics.aboutCardRadius)),
            ) {
                rows.forEachIndexed { index, row ->
                    if (index > 0) SettingsHairline(Modifier.padding(start = 52.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(ConnectorsMetrics.aboutRowPadding),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(22.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            PdshIconView(
                                icon = row.icon,
                                size = 18.dp,
                                tint = tokens.colors.textSecondary,
                                contentDescription = null,
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(
                                text = row.title,
                                style = type.body.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold),
                            )
                            BasicText(
                                text = row.detail,
                                style = type.caption.copy(color = tokens.colors.textPlaceholder),
                                modifier = Modifier.padding(top = ConnectorsMetrics.aboutRowSpacing),
                            )
                        }
                    }
                }
            }
        }
    }
}
