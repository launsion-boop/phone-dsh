// DEBUG-only Xiaozhi OTA relay and firmware inspection surface, mirroring `XiaozhiFirmwarePage.swift`.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsRowFrame
import com.phonedsh.ui.surface.SettingsRowLabel
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.surface.SettingsSwitch
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

@Immutable
public data class XiaozhiCheckedInDevice(
    public val mac: String,
    public val board: String? = null,
    public val version: String? = null,
    public val elfSha256: String? = null,
    public val decision: String = "—",
    public val trusted: Boolean = false,
)

@Immutable
public data class XiaozhiFirmwareFacts(
    public val relayOn: Boolean = false,
    public val otaUrl: String? = null,
    public val devices: List<XiaozhiCheckedInDevice> = emptyList(),
    public val trustNote: String = "",
    public val buildStatusSummary: String? = null,
)

public object XiaozhiFirmwarePageTags {
    public const val ROOT: String = "pdsh.xiaozhi.firmware.root"
    public const val RELAY_TOGGLE: String = "pdsh.xiaozhi.firmware.relay"
    public const val BUILDER_LINK: String = "pdsh.xiaozhi.firmware.builder"
}

@Composable
public fun XiaozhiFirmwarePage(
    facts: XiaozhiFirmwareFacts = XiaozhiFirmwareFacts(),
    onToggleRelay: (Boolean) -> Unit = {},
    onTrustDevice: (String) -> Unit = {},
    onOpenFirmwareBuilder: (() -> Unit)? = null,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier,
    languageId: String? = null,
) {
    fun native(chinese: String, english: String): String =
        UiStrings.settingsNativeText(languageId, chinese, english)
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current

    SettingsSubPageFrame(
        backGlyph = BACK_GLYPH,
        title = native("小智固件", "Xiaozhi firmware"),
        onBack = onBack,
        rootTag = XiaozhiFirmwarePageTags.ROOT,
        modifier = modifier,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Top,
        ) {
            item(key = "intro") {
                SettingsFootnoteRow(
                    text = native(
                        "把使用小智固件（78/xiaozhi-esp32）的板子的 OTA 地址指向这台手机。板子检查更新时先经过手机，手机转发给官方服务器；之后 Bot 可以导出并修改源码、在这台手机上编译，经你批准后通过 Wi-Fi 刷入。仅 DEBUG 构建。",
                        "Point the OTA URL of a board running the xiaozhi firmware (78/xiaozhi-esp32) at this phone. The board's update check goes through the phone, which forwards it to the official server. A Bot can then export and edit the sources, build on this phone, and flash over Wi-Fi after you approve. DEBUG builds only.",
                    ),
                )
            }

            item(key = "relay.header") {
                SettingsSectionLabel(native("OTA 中继", "OTA relay"))
            }
            item(key = "relay.card") {
                SettingsGroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(XiaozhiFirmwarePageTags.RELAY_TOGGLE)
                            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.iconText),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = native("开启 OTA 中继（端口 8781）", "OTA relay on (port 8781)"),
                            style = type.body.copy(color = tokens.colors.textPrimary),
                            modifier = Modifier.weight(1f),
                        )
                        androidx.compose.material3.Switch(
                            checked = facts.relayOn,
                            onCheckedChange = onToggleRelay,
                        )
                    }
                    val url = facts.otaUrl
                    if (url != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.iconText),
                            verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
                        ) {
                            BasicText(
                                text = native("在板子上填写的 OTA 地址", "OTA URL to type into the board"),
                                style = type.caption.copy(color = tokens.colors.textSecondary),
                            )
                            BasicText(
                                text = url,
                                style = type.body.copy(fontFamily = FontFamily.Monospace, color = tokens.colors.textPrimary),
                            )
                        }
                    } else {
                        SettingsFootnoteRow(
                            text = native("没有 Wi-Fi IPv4 地址，连上 Wi-Fi 后再来。", "No Wi-Fi IPv4 address; join a Wi-Fi network first."),
                        )
                    }
                }
            }

            item(key = "devices.header") {
                SettingsSectionLabel(native("已检查更新的设备", "Devices that checked in"))
            }
            item(key = "devices.card") {
                SettingsGroupCard {
                    if (facts.devices.isEmpty()) {
                        SettingsFootnoteRow(
                            text = native("还没有设备来检查更新。", "No device has checked in yet."),
                        )
                    } else {
                        facts.devices.forEachIndexed { index, device ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = tokens.spacing.jsonChevronGap),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetV),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = device.mac,
                                        style = type.body.copy(fontFamily = FontFamily.Monospace, color = tokens.colors.textPrimary),
                                        modifier = Modifier.weight(1f),
                                    )
                                    BasicText(
                                        text = device.version ?: "—",
                                        style = type.caption.copy(color = tokens.colors.textSecondary),
                                    )
                                }
                                if (!device.trusted) {
                                    InfoRow(
                                        title = native("信任并创建 Bot", "Trust and create Bot"),
                                        value = null,
                                        onClick = { onTrustDevice(device.mac) },
                                    )
                                }
                            }
                            if (index != facts.devices.lastIndex) SettingsHairline()
                        }
                    }
                }
            }

            item(key = "pack.header") {
                SettingsSectionLabel(native("固件源码与构建", "Sources and build"))
            }
            item(key = "pack.card") {
                SettingsGroupCard {
                    facts.buildStatusSummary?.let { summary ->
                        SettingsFootnoteRow(text = summary)
                        SettingsHairline()
                    }
                    InfoRow(
                        title = native("固件构建页", "Firmware builder page"),
                        value = null,
                        enabled = onOpenFirmwareBuilder != null,
                        modifier = Modifier.testTag(XiaozhiFirmwarePageTags.BUILDER_LINK),
                        onClick = { onOpenFirmwareBuilder?.invoke() },
                    )
                }
            }

            if (facts.trustNote.isNotEmpty()) {
                item(key = "trustNote") {
                    SettingsFootnoteRow(text = facts.trustNote)
                }
            }
        }
    }
}
