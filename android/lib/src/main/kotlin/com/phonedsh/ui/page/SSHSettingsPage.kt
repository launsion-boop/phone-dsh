// SSH hosts: the saved connections the native `ssh` / `scp` accelerators may use.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/SSHSettingsPage.swift`.
// Contract: `spec/ui/v1/pages/ssh-settings.json`; behaviour: docs/native-ssh.md.
//
// The page is projection only. The host owns the profiles, the Android Keystore
// credentials and the host-key inspection; this layer never sees a stored
// password or private key (the editor in SSHConnectionEditor.kt only sends a
// freshly typed one), and the Worker never sees any of them.
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshDivider
import com.phonedsh.ui.components.PdshListRow
import com.phonedsh.ui.components.PdshSection
import com.phonedsh.ui.i18n.BasicText
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** One saved connection as the page shows it; no credential is part of it. */
@Immutable
public data class SSHConnectionFact(
    public val id: String,
    public val alias: String,
    public val host: String,
    public val port: Int,
    public val username: String,
    public val usePrivateKey: Boolean,
    /** The pinned OpenSSH public-key line; a public value, never a secret. */
    public val trustedHostKey: String,
    /** `SHA256:…` of [trustedHostKey], computed by the host. */
    public val fingerprint: String,
)

/** The answer to one 读取并核对指纹 request, matched by [requestId]. */
@Immutable
public data class SSHInspectionFact(
    public val requestId: String,
    public val host: String,
    public val port: Int,
    /** The observed key line, or empty when [error] is set. */
    public val key: String = "",
    public val fingerprint: String = "",
    public val error: String = "",
)

/** The answer to one 保存 / 删除 request, matched by [requestId]. */
@Immutable
public data class SSHSaveResultFact(
    public val requestId: String,
    public val ok: Boolean,
    public val message: String = "",
)

/** The page's whole input, owned by the host. */
@Immutable
public data class SSHFacts(
    /** False when the host has no SSH implementation wired (the page stays read-only). */
    public val available: Boolean = false,
    public val connections: List<SSHConnectionFact> = emptyList(),
    public val inspection: SSHInspectionFact? = null,
    public val saveResult: SSHSaveResultFact? = null,
    /** A list-level failure (for example an unreadable store). */
    public val error: String = "",
)

/**
 * What the editor sends to the host. The secret members are only what the
 * person typed in this editor session; blank means "keep the stored value" for
 * an existing connection with the same authentication mode.
 */
public class SSHConnectionDraft(
    public val id: String?,
    public val alias: String,
    public val host: String,
    public val port: Int,
    public val username: String,
    public val usePrivateKey: Boolean,
    public val trustedHostKey: String,
    public val password: String,
    public val privateKey: String,
    public val passphrase: String,
) {
    override fun toString(): String = "SSHConnectionDraft(redacted)"
}

private const val SSH_ROOT_TAG = "pdsh.ssh.root"
private const val SSH_LIST_TAG = "pdsh.ssh.list"
private const val SSH_ADD_TAG = "pdsh.ssh.add"
private const val SSH_ROW_TAG = "pdsh.ssh.row."

@Composable
public fun SSHSettingsPage(
    facts: SSHFacts,
    onBack: () -> Unit,
    onOpenEditor: (id: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    SettingsSubPageFrame(
        title = pdshText("SSH 主机", "SSH hosts"),
        backGlyph = PAGE_BACK_GLYPH,
        pageFill = true,
        onBack = onBack,
        rootTag = SSH_ROOT_TAG,
        modifier = modifier,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(SSH_LIST_TAG),
            contentPadding = PaddingValues(
                top = tokens.spacing.cardInset,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + com.phonedsh.ui.HomeMetrics.chromeInset,
            ),
            verticalArrangement = Arrangement.spacedBy(com.phonedsh.ui.HomeMetrics.chromeInset),
        ) {
            if (facts.connections.isNotEmpty()) {
                item(key = "saved") {
                    PdshSection(title = pdshText("已保存的主机", "Saved hosts")) {
                        facts.connections.forEachIndexed { index, connection ->
                            if (index > 0) PdshDivider(inset = DsSpace.s16)
                            PdshListRow(
                                title = connection.alias,
                                subtitle = "${connection.username}@${connection.host}:${connection.port}",
                                modifier = Modifier.testTag(SSH_ROW_TAG + connection.id),
                                onClick = { onOpenEditor(connection.id) },
                            )
                        }
                    }
                }
            }
            item(key = "add") {
                PdshSection(title = pdshText("添加设备", "Add device")) {
                    PdshListRow(
                        title = pdshText("添加 SSH 主机", "Add SSH host"),
                        isEnabled = facts.available,
                        modifier = Modifier.testTag(SSH_ADD_TAG),
                        onClick = { onOpenEditor(null) },
                    )
                }
            }
            if (!facts.available) {
                item(key = "unavailable") {
                    PdshSection {
                        BasicText(
                            text = pdshText("本宿主未接入 SSH，无法添加或使用连接。", "SSH is unavailable on this host."),
                            style = type.secondary.copy(color = tokens.colors.textSecondary),
                            modifier = Modifier.padding(horizontal = DsSpace.s16, vertical = com.phonedsh.ui.HomeMetrics.paragraphGap),
                        )
                    }
                }
            }
            if (facts.error.isNotEmpty()) {
                item(key = "error") {
                    PdshSection {
                        BasicText(
                            text = facts.error,
                            style = type.secondary.copy(color = tokens.colors.pageDanger),
                            modifier = Modifier.padding(horizontal = DsSpace.s16, vertical = com.phonedsh.ui.HomeMetrics.paragraphGap),
                        )
                    }
                }
            }
            item(key = "guide") {
                PdshSection(title = pdshText("接入指引", "Setup guide")) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DsSpace.s16, vertical = com.phonedsh.ui.HomeMetrics.paragraphGap),
                        verticalArrangement = Arrangement.spacedBy(com.phonedsh.ui.HomeMetrics.paragraphGap),
                    ) {
                        SshGuideStepRow(
                            number = "1",
                            text = pdshText("准备远程主机凭据", "Prepare your remote host credentials"),
                        )
                        SshGuideStepRow(
                            number = "2",
                            text = pdshText("添加主机并测试连通", "Add the host and test the connection"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SshGuideStepRow(number: String, text: String) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(com.phonedsh.ui.HomeMetrics.paragraphGap),
    ) {
        Box(
            modifier = Modifier
                .size(com.phonedsh.ui.HomeMetrics.navIcon)
                .clip(CircleShape)
                .background(tokens.colors.textSecondary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = number,
                style = type.caption.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textSecondary,
                ),
            )
        }
        BasicText(
            text = text,
            style = type.listItem.copy(color = tokens.colors.textPrimary),
        )
    }
}
