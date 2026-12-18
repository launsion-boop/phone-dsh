// SPDX-License-Identifier: MIT
//
// 发现 › 托管 MCP 连接器（如腾讯文档）.
// Kotlin end of `MCPConnectorPage.swift`. Connect opens the provider's authorization
// page via the host; disconnect deletes the saved token and removes the Worker grant.
package com.phonedsh.ui.page

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.material3.AlertDialog
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.pdshIsEnglishForLanguage
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsNavIconAction
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

public enum class McpConnectorPhase { DISCONNECTED, CONNECTING, CONNECTED, REAUTH }

@Immutable
public data class McpConnectorFacts(
    public val phase: McpConnectorPhase = McpConnectorPhase.DISCONNECTED,
    public val error: String? = null,
)

public sealed interface McpConnectorAction {
    public data object Connect : McpConnectorAction
    public data object Disconnect : McpConnectorAction
}

public object McpConnectorPageTags {
    public const val ROOT: String = "pdsh.mcpConnector.root"
    public const val CONNECT: String = "pdsh.mcpConnector.connect"
    public const val DISCONNECT: String = "pdsh.mcpConnector.disconnect"
}

@Composable
public fun McpConnectorPage(
    title: String,
    facts: McpConnectorFacts,
    onBack: () -> Unit,
    onAction: (McpConnectorAction) -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
) {
    fun t(zh: String, en: String) = UiStrings.settingsNativeText(languageId, zh, en)
    var confirmDisconnect by rememberSaveable { mutableStateOf(false) }
    val connectLabel = if (facts.phase == McpConnectorPhase.REAUTH) {
        t("授权已失效，重新连接", "Authorization expired — reconnect")
    } else {
        t("连接$title", "Connect $title")
    }
    SettingsSubPageFrame(
        backGlyph = BACK_GLYPH,
        title = title,
        onBack = onBack,
        rootTag = McpConnectorPageTags.ROOT,
        modifier = modifier,
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Top) {
            item(key = "header") {
                SettingsSectionLabel(t(UiStrings.MCP_CONNECTOR_ACCOUNT_SECTION.format(title), "$title account"))
            }
            item(key = "account") {
                SettingsGroupCard {
                    when (facts.phase) {
                        McpConnectorPhase.DISCONNECTED -> InfoRow(
                            title = connectLabel,
                            value = null,
                            leadingIcon = PdshIcon.PERSON_CIRCLE,
                            modifier = Modifier.testTag(McpConnectorPageTags.CONNECT),
                            onClick = { onAction(McpConnectorAction.Connect) },
                        )
                        McpConnectorPhase.CONNECTING -> InfoRow(
                            title = t("正在等待${title}授权…", "Waiting for $title authorization…"),
                            value = null,
                        )
                        McpConnectorPhase.REAUTH -> {
                            InfoRow(
                                title = connectLabel,
                                value = null,
                                tone = PageTone.DEGRADED,
                                leadingIcon = PdshIcon.PERSON_CIRCLE,
                                modifier = Modifier.testTag(McpConnectorPageTags.CONNECT),
                                onClick = { onAction(McpConnectorAction.Connect) },
                            )
                            SettingsHairline()
                            InfoRow(
                                title = t("断开连接", "Disconnect"),
                                value = null,
                                tone = PageTone.DEGRADED,
                                leadingIcon = PdshIcon.CLOSE,
                                modifier = Modifier.testTag(McpConnectorPageTags.DISCONNECT),
                                onClick = { confirmDisconnect = true },
                            )
                        }
                        McpConnectorPhase.CONNECTED -> {
                            InfoRow(
                                title = t("已连接", "Connected"),
                                value = null,
                                leadingIcon = PdshIcon.CHECK,
                            )
                            SettingsHairline()
                            InfoRow(
                                title = t("断开连接", "Disconnect"),
                                value = null,
                                tone = PageTone.DEGRADED,
                                leadingIcon = PdshIcon.CLOSE,
                                modifier = Modifier.testTag(McpConnectorPageTags.DISCONNECT),
                                onClick = { confirmDisconnect = true },
                            )
                        }
                    }
                }
            }
            item(key = "footer") {
                SettingsFootnoteRow(
                    t(
                        "授权在${title}的页面完成。访问令牌只保存在本机的 Android 密钥库里，由本机代为调用，不会进入对话引擎。",
                        "You authorize on $title's own page. The access token stays in this phone's Android Keystore and the app makes the calls; it never enters the chat engine.",
                    ),
                )
            }
            facts.error?.let { error -> item(key = "error") { McpSecondaryLine(error) } }
        }
    }
    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text(t("断开$title？", "Disconnect $title?")) },
            text = {
                Text(
                    t(
                        "将删除本机保存的授权，对话里不再能使用${title}的工具。",
                        "The saved authorization is deleted from this phone and $title tools leave the chat.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDisconnect = false; onAction(McpConnectorAction.Disconnect) }) {
                    Text(t("断开连接", "Disconnect"))
                }
            },
            dismissButton = {
                SettingsNavIconAction(
                    icon = PdshIcon.CLOSE,
                    onClick = { confirmDisconnect = false },
                    a11yLabel = t("取消", "Cancel"),
                )
            },
        )
    }
}

@Composable
private fun McpSecondaryLine(text: String, modifier: Modifier = Modifier) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = text,
        style = LocalUiType.current.body.copy(color = tokens.colors.secondary),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = tokens.geometry.pageRowMinHeight)
            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = tokens.spacing.iconText),
    )
}
