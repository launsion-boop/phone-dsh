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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.lib.R
import com.phonedsh.ui.i18n.PdshText
import com.phonedsh.ui.i18n.resolve
import com.phonedsh.ui.TonoAccountMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.components.PdshButtonSize
import com.phonedsh.ui.components.PdshButtonVariant
import com.phonedsh.ui.components.PdshDialog
import com.phonedsh.ui.components.PdshDs
import com.phonedsh.ui.components.PdshKeyboard
import com.phonedsh.ui.components.PdshListRow
import com.phonedsh.ui.components.PdshListRowVariant
import com.phonedsh.ui.components.PdshSection
import com.phonedsh.ui.components.PdshTextField
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSubPageFrame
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

/**
 * The account footer messages the host can report. The host sends the message kind (and its one
 * argument) instead of a sentence; [TonoAccountStatusLine.toText] picks the string resource and the
 * page resolves it in the active language (i18n v1, D3).
 */
public enum class TonoAccountMessage {
    ACTION_FAILED,
    REVERIFY_REQUIRED,
    SESSION_ENDED,
    CODE_SENT,
    SIGNED_OUT_HINT,
    INVALID_PHONE,
    INVALID_CODE,
    WRONG_CODE,
    REJECTED,
    RATE_LIMITED,
    RATE_LIMITED_AFTER,
    PROTOCOL_ERROR,
    TEMPORARILY_UNAVAILABLE,
    CREDITS_REJECTED,
    CREDITS_READ_FAILED,
    CLAIM_FAILED,
    CLAIM_UNAVAILABLE,
    CLAIM_NEEDS_TONO_LOGIN,
    CLAIM_SESSION_EXPIRED,
}

/** One footer line: a [TonoAccountMessage] plus the value its text names (phone tail or seconds). */
@Immutable
public data class TonoAccountStatusLine(
    public val message: TonoAccountMessage,
    public val argument: String? = null,
) {
    public fun toText(): PdshText {
        val id = when (message) {
            TonoAccountMessage.ACTION_FAILED -> R.string.pdsh_tono_status_action_failed
            TonoAccountMessage.REVERIFY_REQUIRED -> R.string.pdsh_tono_status_reverify_required
            TonoAccountMessage.SESSION_ENDED -> R.string.pdsh_tono_status_session_ended
            TonoAccountMessage.CODE_SENT -> R.string.pdsh_tono_status_code_sent
            TonoAccountMessage.SIGNED_OUT_HINT -> R.string.pdsh_tono_status_signed_out_hint
            TonoAccountMessage.INVALID_PHONE -> R.string.pdsh_tono_status_invalid_phone
            TonoAccountMessage.INVALID_CODE -> R.string.pdsh_tono_status_invalid_code
            TonoAccountMessage.WRONG_CODE -> R.string.pdsh_tono_status_wrong_code
            TonoAccountMessage.REJECTED -> R.string.pdsh_tono_status_rejected
            TonoAccountMessage.RATE_LIMITED -> R.string.pdsh_tono_status_rate_limited
            TonoAccountMessage.RATE_LIMITED_AFTER -> R.string.pdsh_tono_status_rate_limited_after
            TonoAccountMessage.PROTOCOL_ERROR -> R.string.pdsh_tono_status_protocol_error
            TonoAccountMessage.TEMPORARILY_UNAVAILABLE -> R.string.pdsh_tono_status_unavailable
            TonoAccountMessage.CREDITS_REJECTED -> R.string.pdsh_tono_credits_rejected
            TonoAccountMessage.CREDITS_READ_FAILED -> R.string.pdsh_tono_credits_read_failed
            TonoAccountMessage.CLAIM_FAILED -> R.string.pdsh_tono_claim_failed
            TonoAccountMessage.CLAIM_UNAVAILABLE -> R.string.pdsh_tono_claim_unavailable
            TonoAccountMessage.CLAIM_NEEDS_TONO_LOGIN -> R.string.pdsh_tono_claim_needs_tono_login
            TonoAccountMessage.CLAIM_SESSION_EXPIRED -> R.string.pdsh_tono_claim_session_expired
        }
        return if (argument == null) PdshText.Res(id) else PdshText.Res(id, listOf(argument))
    }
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
    /** The footer line: a notice, an error or the hint; `null` for none. Resolved at render. */
    public val status: TonoAccountStatusLine? = null,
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
    public val creditsError: TonoAccountStatusLine? = null,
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
    var pending by remember { mutableStateOf<TonoPending?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }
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
                                        style = PdshDs.type.headline.copy(
                                            fontWeight = FontWeight.Bold,
                                            color = tokens.colors.textPrimary,
                                        ),
                                        maxLines = 1,
                                    )
                                    BasicText(
                                        text = facts.phoneHint?.let { "+86 •••• $it" } ?: native("已登录", "Signed in"),
                                        modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_IDENTITY_PHONE),
                                        style = PdshDs.type.secondary.copy(
                                            color = tokens.colors.textSecondary,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                                if (facts.creditsShown) {
                                    SettingsHairline()
                                    BasicText(
                                        text = native("可用积分", "Available credits"),
                                        style = PdshDs.type.secondary.copy(
                                            fontWeight = FontWeight.Medium,
                                            color = tokens.colors.textSecondary,
                                        ),
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        BasicText(
                                            text = facts.creditsAvailable,
                                            modifier = Modifier.weight(1f).testTag(UiPageTags.TONO_ACCOUNT_CREDITS_AVAILABLE),
                                            style = PdshDs.type.largeTitle.copy(
                                                fontWeight = FontWeight.Bold,
                                                color = tokens.colors.textPrimary,
                                            ),
                                            maxLines = 1,
                                        )
                                        if (showTopup) {
                                            PdshButton(
                                                title = native("充值", "Top up"),
                                                onClick = { topupOpen = true },
                                                size = PdshButtonSize.Compact,
                                                fullWidth = false,
                                                modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_TOPUP_OPEN),
                                            )
                                        }
                                    }
                                    if (facts.creditsClaimable) {
                                        PdshButton(
                                            title = native("领取积分", "Claim Credits"),
                                            onClick = onClaimCredits,
                                            isEnabled = !busy,
                                            isLoading = facts.creditsClaiming,
                                            modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_CREDITS_CLAIM),
                                        )
                                    }
                                    facts.creditsError?.let { SettingsFootnoteRow(text = it.toText().resolve()) }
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
                        TonoOrdersEntry(onOpen = { ordersOpen = true }, native = ::native)
                    }
                }
            } else {
                // The action sits in the field it acts on; the code
                // field and 登录 appear once a code was sent (iOS `challenge != nil`).
                item(key = "login.card") {
                    val statusLine = facts.status?.toText()?.resolve()?.takeIf { it.isNotEmpty() }
                    val failedLine = statusLine.takeIf { facts.failed }
                    PdshSection(
                        modifier = Modifier.padding(top = DsSpace.gapParagraph),
                        title = native("手机号登录", "Phone Sign-In"),
                        footnote = statusLine.takeIf { !facts.failed },
                        footnoteTag = UiPageTags.TONO_ACCOUNT_STATUS,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(DsSpace.insetCard),
                            verticalArrangement = Arrangement.spacedBy(DsSpace.s12),
                        ) {
                            PdshTextField(
                                text = phone,
                                onTextChange = { phone = it },
                                label = native("手机号", "Phone number"),
                                placeholder = native("11 位手机号", "11-digit phone number"),
                                keyboard = PdshKeyboard.Phone,
                                isEnabled = facts.available,
                                error = failedLine.takeIf { !facts.codeSent },
                                modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_PHONE),
                                trailingAction = {
                                    PdshButton(
                                        title = native("获取验证码", "Get Code"),
                                        onClick = { pending = TonoPending.CODE; onRequestCode(phone.trim()) },
                                        variant = PdshButtonVariant.Secondary,
                                        size = PdshButtonSize.Inline,
                                        isEnabled = !busy && phone.isNotBlank(),
                                        isLoading = facts.busy && pending == TonoPending.CODE,
                                        modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_REQUEST_CODE),
                                    )
                                },
                            )
                            if (facts.codeSent) {
                                PdshTextField(
                                    text = code,
                                    onTextChange = { code = it },
                                    label = native("验证码", "Verification code"),
                                    placeholder = native("短信验证码", "Code from SMS"),
                                    keyboard = PdshKeyboard.Number,
                                    isEnabled = facts.available,
                                    error = failedLine,
                                    modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_CODE),
                                )
                                PdshButton(
                                    title = native("登录", "Sign In"),
                                    onClick = { pending = TonoPending.SIGN_IN; onSignIn(code.trim()) },
                                    isEnabled = !busy && code.isNotBlank(),
                                    isLoading = facts.busy && pending == TonoPending.SIGN_IN,
                                    modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_SIGN_IN),
                                )
                            }
                        }
                    }
                }
            }
            // 云端任务: the same section signed in or out, as on iOS.
            item(key = "cloudtasks.card") {
                val enabled = facts.available && !facts.cloudTasksBusy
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
                // Only a problem gets a line (已开启 / 未开启 is what the switch
                // shows); it is a footnote so a full sentence wraps, never ellipsised.
                PdshSection(
                        modifier = Modifier.padding(top = DsSpace.gapParagraph),
                    title = native("云端任务", "Cloud Tasks"),
                    footnote = cloudTasksStatusText,
                    footnoteTag = UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_STATUS,
                ) {
                    PdshListRow(
                        title = native("接收其他设备的任务", "Receive tasks from other devices"),
                        variant = PdshListRowVariant.Toggle,
                        checked = facts.cloudTasksEnabled,
                        onCheckedChange = if (enabled) onSetCloudTasks else null,
                        isEnabled = enabled,
                        modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_CLOUD_TASKS_TOGGLE),
                    )
                }
            }
            if (facts.signedIn) {
                item(key = "account.signOut") {
                    PdshSection(modifier = Modifier.padding(top = DsSpace.gapParagraph)) {
                        PdshListRow(
                            title = native("退出登录", "Sign Out"),
                            variant = PdshListRowVariant.Action,
                            isDestructive = true,
                            isEnabled = !busy,
                            onClick = { confirmSignOut = true },
                            modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_SIGN_OUT),
                        )
                    }
                }
            }
        }
    }
    if (confirmSignOut) {
        // iOS `confirmSignOut` alert: the consequence is said before the account goes.
        PdshDialog(
            title = native("退出登录？", "Sign out?"),
            message = native(
                "退出后，云端模型和网页搜索改用你在「模型服务」和「网页搜索」里粘贴的密钥。",
                "After signing out, cloud models and web search use the keys you pasted in Model services and Web search.",
            ),
            confirmLabel = native("退出登录", "Sign Out"),
            onConfirm = { confirmSignOut = false; onSignOut() },
            dismissLabel = native("取消", "Cancel"),
            onDismiss = { confirmSignOut = false },
            isDestructive = true,
        )
    }
}

/** Which form action the host's `busy` belongs to, so only that button spins. */
private enum class TonoPending { CODE, SIGN_IN }
