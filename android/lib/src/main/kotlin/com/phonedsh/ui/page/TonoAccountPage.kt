// Tono 账号: SMS sign-in for the phoneDSH cloud service, and sign-out.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/TonoAccountPage.swift`.
// Contract: `spec/ui/v1/pages/tono-account.json`; behaviour:
// `spec/v1/tono-account.md` §3 (observable states).
//
// The host (`:app` TonoAccountHost) owns the session, the Keystore-wrapped
// refresh token and every request; this page only edits the phone and code
// drafts and sends 获取验证码 / 登录 / 退出登录. It never receives a token: the
// signed-in facts are a four-digit phone hint and the re-verification date.
//
// 积分 (spec/v1/tono-account.md §10) is shown while signed in once the cloud
// offers a wallet: 剩余积分 and, while the wallet says `claimable`, 领取积分.
// The host reads and claims; the page only reports the tap.
//
// 云端任务 (spec/v1/cloud-tasks.md §7) is shown signed in or out: one switch,
// off by default, and the host's plain-language status line. The host owns the
// preference, the registration and every pull; the page only reports the tap.
package com.phonedsh.ui.page

import com.phonedsh.ui.TonoAccountMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Structured status for the 云端任务 → 状态 row so the page localizes without matching raw strings. */
public enum class TonoCloudTasksStatus {
    OFF,
    ON,
    ON_NOT_CHECKED,
    SIGNED_OUT,
    UNAVAILABLE,
    DEVICE_LIMIT,
    STORE_UNAVAILABLE,
    FAILED,
    TURNED_OFF_PENDING,
}

/** What the host says about the session; never a token or a full phone number. */
@Immutable
public data class TonoAccountFacts(
    /** False when this host has no account session wired; every control is then disabled. */
    public val available: Boolean = false,
    public val signedIn: Boolean = false,
    /** Last four digits of the signed-in number, or `null`. */
    public val phoneHint: String? = null,
    /** 需重新验证: the formatted re-verification date. */
    public val reverifyAt: String = "",
    /** A code was sent; the code field and 登录 appear (iOS `challenge != nil`). */
    public val codeSent: Boolean = false,
    public val busy: Boolean = false,
    /** The footer line: a notice, an error or the hint. */
    public val status: String = "",
    public val failed: Boolean = false,
    /** Bumped when the drafts must be cleared (after a sign-in). */
    public val revision: Int = 0,
    /** 云端任务 → 接收其他设备的任务: the stored switch; absent = off. */
    public val cloudTasksEnabled: Boolean = false,
    /** 云端任务 → 状态, in plain words (custom fallback when [cloudTasksStatusKind] is null). */
    public val cloudTasksStatus: String? = null,
    /** Structured status for the 云端任务 → 状态 row; preferred over raw [cloudTasksStatus] matching. */
    public val cloudTasksStatusKind: TonoCloudTasksStatus? = null,
    /** A switch change is being applied; the switch is disabled meanwhile. */
    public val cloudTasksBusy: Boolean = false,
    /** 积分 (spec/v1/tono-account.md §10): false hides the section (no wallet yet, 404). */
    public val creditsShown: Boolean = true,
    /** 剩余积分, already formatted (credits, two decimals); "—" before the first read. */
    public val creditsAvailable: String = "—",
    /** The wallet says `claimable`: 领取积分 appears. */
    public val creditsClaimable: Boolean = false,
    public val creditsClaiming: Boolean = false,
    /** A failed read or claim, or `null` for the standard footer. */
    public val creditsError: String? = null,
    /** The §11 notice after a cloud 402: `claim`, `exhausted`, `unknown`, or `null`. */
    public val creditsNotice: String? = null,
    /** 明细: wallet changes and daily usage (iOS `TonoActivityTimeline`). */
    public val activity: TonoActivityFacts = TonoActivityFacts(),
) {
    override fun toString(): String = "TonoAccountFacts(available=$available, signedIn=$signedIn, busy=$busy)"
}

/** The top-up block's position in the signed-in list (see the items above it). */
internal const val TOPUP_ITEM_INDEX: Int = 4

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
public fun TonoAccountPage(
    facts: TonoAccountFacts,
    onBack: () -> Unit,
    onRequestCode: (String) -> Unit,
    onSignIn: (String) -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    onSetCloudTasks: (Boolean) -> Unit = {},
    onClaimCredits: () -> Unit = {},
    languageId: String? = null,
    onOpenTopup: (() -> Unit)? = null,
    /** Draw the top-up packages on this page (账户与用量 is one page, like iOS). */
    showTopup: Boolean = true,
    /** Open with the top-up sheet up (the account card's 充值). */
    focusTopup: Boolean = false,
    /** Read 明细 again (`more` = older records). */
    onLoadActivity: (more: Boolean) -> Unit = {},
    /** 明细 › 配置模型: open 模型服务 on this tab. */
    onConfigureModel: (ModelServiceKind) -> Unit = {},
) {
    fun native(chinese: String, english: String): String =
        UiStrings.settingsNativeText(languageId, chinese, english)

    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    LaunchedEffect(facts.revision) {
        phone = ""
        code = ""
    }
    val busy = facts.busy || !facts.available
    val tokens = LocalUiTokens.current
    val ctaShape = RoundedCornerShape(TonoAccountMetrics.nativeRadius)
    val ctaColors = ButtonDefaults.buttonColors(
        containerColor = tokens.colors.primaryButton,
        contentColor = tokens.colors.primaryButtonInk,
        disabledContainerColor = tokens.colors.borderList,
        disabledContentColor = tokens.colors.textTertiary,
    )
    val topupState = rememberWalletTopupState()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var topupOpen by remember { mutableStateOf(false) }
    var ordersOpen by remember { mutableStateOf(false) }
    LaunchedEffect(focusTopup, facts.signedIn, facts.creditsShown) {
        if (focusTopup && facts.signedIn && facts.creditsShown && showTopup) topupOpen = true
    }
    LaunchedEffect(facts.signedIn) {
        if (facts.signedIn) onLoadActivity(false)
    }
    if (topupOpen && showTopup) {
        androidx.compose.material3.ModalBottomSheet(
            onDismissRequest = { topupOpen = false },
            containerColor = tokens.colors.surface,
        ) {
            Box(Modifier.padding(bottom = TonoAccountMetrics.nativePaddingBottom).testTag(UiPageTags.TONO_ACCOUNT_TOPUP)) {
                WalletTopupSection(facts, topupState, WalletTopupPreviewTiers, ::native, showBalance = false)
            }
        }
    }
    if (ordersOpen) {
        androidx.compose.material3.ModalBottomSheet(
            onDismissRequest = { ordersOpen = false },
            containerColor = tokens.colors.surface,
        ) {
            TonoTopupHistorySheetContent(facts.activity.items, ::native)
        }
    }
    SettingsSubPageFrame(
        title = native("账户与用量", "Account & usage"),
        onBack = onBack,
        rootTag = UiPageTags.TONO_ACCOUNT_ROOT,
        modifier = modifier,
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag(UiPageTags.TONO_ACCOUNT_LIST),
            contentPadding = PaddingValues(bottom = TonoAccountMetrics.nativePaddingBottom),
            verticalArrangement = Arrangement.Top,
        ) {
            if (facts.signedIn) {
                // One hero card on top (iOS walletHero): bold Tono 账户 on left, phone on right, balance + 充值 below.
                item(key = "account.hero") {
                    val type = LocalUiType.current
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = TonoAccountMetrics.nativePaddingV),
                    ) {
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(TonoAccountMetrics.usageCardPadding),
                                verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.nativeSpacing),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    BasicText(
                                        text = native("Tono 账户", "Tono account"),
                                        style = type.body.copy(
                                            fontSize = TonoAccountMetrics.accountHeaderTitleSize,
                                            fontWeight = FontWeight.Bold,
                                            color = tokens.colors.textPrimary,
                                        ),
                                        maxLines = 1,
                                    )
                                    BasicText(
                                        text = facts.phoneHint?.let { "+86 •••• $it" } ?: native("已登录", "Signed in"),
                                        modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_IDENTITY_PHONE),
                                        style = type.body.copy(
                                            fontSize = TonoAccountMetrics.accountHeaderPhoneSize,
                                            color = tokens.colors.textSecondary,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                                if (facts.creditsShown) {
                                    SettingsHairline()
                                    BasicText(
                                        text = native("可用积分", "Available credits"),
                                        style = type.caption.copy(
                                            fontSize = TonoAccountMetrics.balanceLabelTextSize,
                                            fontWeight = FontWeight.Medium,
                                            color = tokens.colors.textSecondary,
                                        ),
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        BasicText(
                                            text = facts.creditsAvailable,
                                            modifier = Modifier.weight(1f).testTag(UiPageTags.TONO_ACCOUNT_CREDITS_AVAILABLE),
                                            style = type.body.copy(
                                                fontSize = TonoAccountMetrics.heroBalanceTextSize,
                                                fontWeight = FontWeight.Bold,
                                                color = tokens.colors.textPrimary,
                                            ),
                                            maxLines = 1,
                                        )
                                        if (showTopup) {
                                            val pill = RoundedCornerShape(percent = 50)
                                            Box(
                                                modifier = Modifier
                                                    .heightIn(min = TonoAccountMetrics.heroTopupHeight)
                                                    .clip(pill)
                                                    .background(tokens.colors.primaryButton, pill)
                                                    .clickable(role = Role.Button) { topupOpen = true }
                                                    .padding(horizontal = TonoAccountMetrics.heroTopupPaddingH)
                                                    .testTag(UiPageTags.TONO_ACCOUNT_TOPUP_OPEN),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                BasicText(
                                                    text = native("充值", "Top up"),
                                                    style = type.body.copy(
                                                        fontSize = TonoAccountMetrics.smallTextSize,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = tokens.colors.primaryButtonInk,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                    if (facts.creditsClaimable) {
                                        Button(
                                            onClick = onClaimCredits,
                                            enabled = !busy && !facts.creditsClaiming,
                                            shape = ctaShape,
                                            colors = ctaColors,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = TonoAccountMetrics.nativeMinHeight)
                                                .testTag(UiPageTags.TONO_ACCOUNT_CREDITS_CLAIM),
                                        ) {
                                            Text(text = native("领取积分", "Claim Credits"), fontWeight = FontWeight.Medium)
                                        }
                                    }
                                    facts.creditsError?.let { SettingsFootnoteRow(text = it) }
                                }
                            }
                        }
                    }
                }
                if (facts.creditsShown) {
                    item(key = "usage.card") {
                        TonoUsedUsageCard(
                            facts = facts.activity,
                            onRetry = { onLoadActivity(false) },
                            native = ::native,
                            modifier = Modifier.padding(top = TonoAccountMetrics.cardGap),
                        )
                    }
                    item(key = "orders.entry") {
                        val type = LocalUiType.current
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = TonoAccountMetrics.cardGap),
                        ) {
                            SettingsGroupCard {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = TonoAccountMetrics.nativeMinHeight)
                                        .clickable(role = Role.Button) { ordersOpen = true }
                                        .padding(horizontal = TonoAccountMetrics.nativePaddingH)
                                        .testTag(TonoUsageTags.ORDERS_ROW),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    BasicText(
                                        text = native("充值记录", "Top-up history"),
                                        style = type.body.copy(
                                            fontSize = TonoAccountMetrics.rowTitleTextSize,
                                            color = tokens.colors.textPrimary,
                                        ),
                                    )
                                    PdshIconView(
                                        icon = PdshIcon.CHEVRON_RIGHT,
                                        size = TonoAccountMetrics.chevronSize,
                                        tint = tokens.colors.textPlaceholder,
                                        contentDescription = null,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                item(key = "login.header") { SettingsSectionLabel(native("手机号登录", "Phone Sign-In")) }
                item(key = "login.card") {
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = TonoAccountMetrics.nativePaddingH, vertical = TonoAccountMetrics.nativePaddingV14),
                            verticalArrangement = Arrangement.spacedBy(TonoAccountMetrics.nativeSpacing),
                        ) {
                            TonoTextField(phone, native("手机号", "Phone number"), KeyboardType.Phone, UiPageTags.TONO_ACCOUNT_PHONE) { phone = it }
                            Button(
                                onClick = { onRequestCode(phone) },
                                enabled = !busy,
                                shape = ctaShape,
                                colors = ctaColors,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = TonoAccountMetrics.nativeMinHeight)
                                    .testTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE),
                            ) {
                                Text(
                                    text = native("获取验证码", "Get Code"),
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            if (facts.codeSent) {
                                TonoTextField(code, native("验证码", "Verification code"), KeyboardType.NumberPassword, UiPageTags.TONO_ACCOUNT_CODE) { code = it }
                                Button(
                                    onClick = { onSignIn(code) },
                                    enabled = !busy,
                                    shape = ctaShape,
                                    colors = ctaColors,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = TonoAccountMetrics.nativeMinHeight)
                                        .testTag(UiPageTags.TONO_ACCOUNT_SIGN_IN),
                                ) {
                                    Text(
                                        text = native("登录", "Sign In"),
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "login.status") {
                    BasicText(
                        text = facts.status,
                        style = settingsValueStyle().copy(
                            color = if (facts.failed) tokens.colors.danger else tokens.colors.secondary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(UiPageTags.TONO_ACCOUNT_STATUS)
                            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = tokens.spacing.iconText),
                    )
                }
            }
            // 云端任务: the same section signed in or out, as on iOS.
            item(key = "cloudtasks.header") { SettingsSectionLabel(native("云端任务", "Cloud Tasks")) }
            item(key = "cloudtasks.card") {
                SettingsGroupCard {
                    // The switch and its caption are written here, not in a helper, so the
                    // row's label stays a literal beside the control it names.
                    val type = LocalUiType.current
                    val enabled = facts.available && !facts.cloudTasksBusy
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE)
                            .then(
                                if (enabled) {
                                    Modifier.toggleable(
                                        value = facts.cloudTasksEnabled,
                                        role = Role.Switch,
                                        onValueChange = onSetCloudTasks,
                                    )
                                } else {
                                    Modifier.semantics(mergeDescendants = true) { disabled() }
                                },
                            )
                            .heightIn(min = tokens.geometry.pageRowMinHeight)
                            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = tokens.spacing.iconText),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = native("接收其他设备的任务", "Receive tasks from other devices"),
                            modifier = Modifier.weight(1f),
                            style = type.body.copy(color = if (enabled) tokens.colors.primary else tokens.colors.tertiary),
                        )
                        Switch(checked = facts.cloudTasksEnabled, onCheckedChange = null, enabled = enabled)
                    }
                    val cloudTasksStatusText = when (facts.cloudTasksStatusKind) {
                        TonoCloudTasksStatus.OFF -> null
                        TonoCloudTasksStatus.ON -> null
                        TonoCloudTasksStatus.ON_NOT_CHECKED -> native(
                            "已开启，回到前台时检查新任务",
                            "On, checks for new tasks when returning to foreground",
                        )
                        TonoCloudTasksStatus.SIGNED_OUT -> native(
                            "未登录：登录 Tono 账号后才会接收任务",
                            "Signed out: sign in to your Tono account to receive tasks",
                        )
                        TonoCloudTasksStatus.UNAVAILABLE -> native(
                            "暂不可用：云端还没有开放这项服务",
                            "Unavailable: this service is not yet enabled in the cloud",
                        )
                        TonoCloudTasksStatus.DEVICE_LIMIT -> native(
                            "设备数已满：这个账号已登记 8 台设备，请先在其他设备上关闭",
                            "Device limit reached: 8 devices are registered on this account; turn one off first",
                        )
                        TonoCloudTasksStatus.STORE_UNAVAILABLE -> native(
                            "暂不可用：手机解锁后再试",
                            "Unavailable: unlock this phone and try again",
                        )
                        TonoCloudTasksStatus.FAILED -> native(
                            "暂时连不上云端，下次回到前台时重试",
                            "Cannot reach the cloud right now; will retry when returning to foreground",
                        )
                        TonoCloudTasksStatus.TURNED_OFF_PENDING -> native(
                            "已关闭；云端的登记会在下次联网时删除",
                            "Turned off; cloud registration will be removed when back online",
                        )
                        null -> facts.cloudTasksStatus?.takeIf { it.isNotEmpty() }
                    }
                    // Only a problem gets a line; 已开启 / 未开启 is what the switch shows.
                    if (cloudTasksStatusText != null) {
                        SettingsHairline(Modifier.padding(horizontal = TonoAccountMetrics.nativePaddingH))
                        InfoRow(
                            title = native("状态", "Status"),
                            value = cloudTasksStatusText,
                            modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_STATUS),
                        )
                    }
                }
            }
            if (facts.signedIn) {
                item(key = "account.signOut") {
                    Box(modifier = Modifier.padding(top = TonoAccountMetrics.nativePaddingTop)) {
                        SettingsGroupCard {
                            InfoRow(
                                title = native("退出登录", "Sign Out"),
                                value = null,
                                tone = PageTone.DEGRADED,
                                enabled = !busy,
                                modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_SIGN_OUT),
                                onClick = onSignOut,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** One bordered input field inside a grouped card; not an action for the structure gate. */
@Composable
private fun TonoTextField(
    value: String,
    placeholder: String,
    keyboard: KeyboardType,
    tag: String,
    onValueChange: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val shape = RoundedCornerShape(TonoAccountMetrics.tonoTextFieldRadius)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        textStyle = settingsValueStyle().copy(color = tokens.colors.primary),
        cursorBrush = SolidColor(tokens.colors.accent),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .clip(shape)
            .background(tokens.colors.page)
            .border(TonoAccountMetrics.tonoTextFieldBorder, tokens.colors.borderList, shape)
            .heightIn(min = TonoAccountMetrics.tonoTextFieldMinHeight)
            .padding(horizontal = TonoAccountMetrics.tonoTextFieldPaddingH, vertical = TonoAccountMetrics.tonoTextFieldPaddingV),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    BasicText(text = placeholder, style = settingsValueStyle().copy(color = tokens.colors.tertiary))
                }
                inner()
            }
        },
    )
}
