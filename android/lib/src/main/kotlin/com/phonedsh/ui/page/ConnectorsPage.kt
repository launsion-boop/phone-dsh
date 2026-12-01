// SPDX-License-Identifier: MIT
//
// ConnectorsPage: the 发现 tab (`examples/probe-app/PhoneDSHProbe/ConnectorsPage.swift`).
//
// A first-level page listing the outside connections DSH has today — mail,
// GitHub, Tencent Docs, devices, web search and custom MCP servers. Phone data
// (calendar, contacts…) is a permission, not a connector, and lives in
// 我的 › 手机权限. Picking a connector navigates directly to its setup page via
// [onOpen] with no intermediate modal detail sheet (BUG-AND-732, matching iOS
// `ConnectorsPage.swift`).
//
// Structure mirrored from the baseline:
//   Section 连接器 { one row per DiscoverConnector -> direct onOpen }
//   Section 更多   { 插件与工具 -> NativeConfigurationPage }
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
public enum class DiscoverConnector(
    /** The tile's glyph ink, the baseline's per-connector tint. */
    internal val tint: Color,
) {
    GMAIL(Color(0xFFEB4236)),
    QQ_MAIL(Color(0xFF1287F2)),
    NETEASE_MAIL(Color(0xFFD9292E)),
    GITHUB(Color(0xFF21262E)),
    TENCENT_DOCS(Color(0xFF1E6FFF)),
    DEVICES(Color(0xFF30B0C7)),
    WEB_SEARCH(Color(0xFF33C759)),
    MCP(Color.Unspecified),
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

    /** The gray pill on the row, naming what opening the connector does (`:57-64`). */
    internal fun pillTitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "连接", "Connect")
        GMAIL, GITHUB -> UiStrings.settingsNativeText(languageId, "打开", "Open")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "设置", "Set up")
        MCP -> UiStrings.settingsNativeText(languageId, "添加", "Add")
        QQ_MAIL, NETEASE_MAIL, TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "连接", "Connect")
    }
}

/** Test tags of the 发现 page. */
public object ConnectorsPageTags {
    public const val ROOT: String = "pdsh.connectors.root"
    public const val BACK: String = "pdsh.connectors.back"
    public const val LIST: String = "pdsh.connectors.list"
    public const val ROW_PREFIX: String = "pdsh.connectors.row."
    public const val PLUGINS_TOOLS: String = "pdsh.connectors.pluginsTools"
    public const val SHEET: String = "pdsh.connectors.sheet"
    public const val SHEET_ACTION: String = "pdsh.connectors.sheet.action"
}

/**
 * The 发现 tab.
 *
 * @param onOpen a connector row was tapped; the host pushes that connector's
 *   setup page directly.
 * @param onOpenPluginsTools 更多 › 插件与工具 (`NativeConfigurationPage`).
 * @param languageId the stored language preference, for the bilingual copy.
 * @param connected Connectors with a saved account; their pill reads 已连接.
 */
@Composable
public fun ConnectorsPage(
    onOpen: (DiscoverConnector) -> Unit,
    onOpenPluginsTools: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
    connected: Set<DiscoverConnector> = emptySet(),
    onBack: (() -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(ConnectorsPageTags.ROOT),
    ) {
        SettingsNavBar(
            title = UiStrings.settingsNativeText(languageId, "发现", "Discover"),
            onBack = onBack,
            backTag = ConnectorsPageTags.BACK,
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(ConnectorsPageTags.LIST),
            contentPadding = PaddingValues(
                top = 16.dp,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                    ConnectorsMetrics.listBottom.coerceAtLeast(24.dp),
            ),
            verticalArrangement = Arrangement.spacedBy(SettingsCardGap),
        ) {
            item(key = "connectors") {
                Column {
                    SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "连接器", "Connectors"))
                    SettingsGroupCard {
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            DiscoverConnector.entries.forEach { connector ->
                                ConnectorRow(
                                    connector = connector,
                                    languageId = languageId,
                                    connected = connector in connected,
                                    dividerBelow = false,
                                    onSelect = { onOpen(connector) },
                                )
                            }
                        }
                    }
                }
            }
            item(key = "more") {
                Column {
                    SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "更多", "More"))
                    SettingsGroupCard {
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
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
    }
}

/** Connector artwork on a transparent tile matching the decluttered Discover layout. */
@Composable
private fun ConnectorTile(
    connector: DiscoverConnector,
    size: Dp,
) {
    val tokens = LocalUiTokens.current
    val darkTheme = LocalUiDarkTheme.current
    val iconSize = size * ConnectorsMetrics.TILE_GLYPH_RATIO
    Box(
        modifier = Modifier.size(size),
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
                colorFilter = ColorFilter.tint(connector.resolvedTint(darkTheme, tokens.colors.textPrimary)),
            )
            DiscoverConnector.GITHUB -> PdshIconView(
                PdshIcon.GITHUB_MARK,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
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
            DiscoverConnector.DEVICES -> PdshIconView(
                PdshIcon.DEVICE_RADIO,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
            DiscoverConnector.WEB_SEARCH -> PdshIconView(
                PdshIcon.GLOBE,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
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
            Column(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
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
            modifier = Modifier.weight(1f).padding(start = tokens.spacing.iconText, end = 12.dp),
        )
        SettingsChevron(tint = tokens.colors.textPlaceholder)
    }
}
