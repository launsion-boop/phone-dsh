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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.lib.R
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.i18n.PdshText
import com.phonedsh.ui.i18n.resolve
import com.phonedsh.ui.TonoAccountMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.components.DsSize
import com.phonedsh.ui.components.DsSpace
import com.phonedsh.ui.components.PdshBadge
import com.phonedsh.ui.components.PdshBadgeVariant
import com.phonedsh.ui.components.PdshButton
import com.phonedsh.ui.components.PdshButtonSize
import com.phonedsh.ui.components.PdshDialog
import com.phonedsh.ui.components.PdshDs
import com.phonedsh.ui.components.PdshDsTags
import com.phonedsh.ui.components.PdshListRow
import com.phonedsh.ui.components.PdshListRowVariant
import com.phonedsh.ui.components.PdshSection
import com.phonedsh.ui.components.PdshSegment
import com.phonedsh.ui.components.PdshSegmentedControl
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.BACK_GLYPH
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
    /** §12 DEBUG-only deployment switcher: true when running against dev staging. */
    public val isDevEnvironment: Boolean = false,
    /** §12.5: true only in DEBUG builds; Release hides the environment card completely. */
    public val environmentSwitchAvailable: Boolean = false,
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
    /** §12 DEBUG-only environment switcher: `dev = false` production, `dev = true` dev staging. */
    onSwitchEnvironment: (dev: Boolean) -> Unit = {},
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
    var pendingEnvDev by remember { mutableStateOf<Boolean?>(null) }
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
        backGlyph = BACK_GLYPH,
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
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(DsSpace.s8),
                                    ) {
                                        BasicText(
                                            text = native("Tono 账户", "Tono account"),
                                            style = PdshDs.type.headline.copy(
                                                fontWeight = FontWeight.Bold,
                                                color = tokens.colors.textPrimary,
                                            ),
                                            maxLines = 1,
                                        )
                                        if (facts.isDevEnvironment) {
                                            PdshBadge(
                                                text = native("测试环境", "Dev"),
                                                variant = PdshBadgeVariant.Warning,
                                                modifier = Modifier.testTag(UiPageTags.TONO_ACCOUNT_DEV_BADGE),
                                            )
                                        }
                                    }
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
                // iOS two-row white card style (`TonoAccountPage.swift:261-326`):
                // borderless right-aligned phone input + hairline + inline 获取验证码 row,
                // then 验证码 + 登录 rows once a code was sent.
                item(key = "login.card") {
                    val statusLine = facts.status?.toText()?.resolve()?.takeIf { it.isNotEmpty() }
                    val failedLine = statusLine.takeIf { facts.failed }
                    PdshSection(
                        modifier = Modifier.padding(top = DsSpace.gapParagraph),
                        title = native("手机号登录", "Phone Sign-In"),
                        footnote = statusLine.takeIf { !facts.failed },
                        footnoteIcon = PdshIcon.INFO,
                        footnoteTag = UiPageTags.TONO_ACCOUNT_STATUS,
                    ) {
                        TonoInlineFieldRow(
                            label = native("手机号", "Phone number"),
                            value = phone,
                            onValueChange = { phone = it },
                            placeholder = native("11 位手机号", "11-digit phone number"),
                            keyboardType = KeyboardType.Phone,
                            enabled = facts.available,
                            error = failedLine.takeIf { !facts.codeSent },
                            rowTag = UiPageTags.TONO_ACCOUNT_PHONE,
                        )
                        SettingsHairline(Modifier.padding(start = DsSpace.s16))
                        TonoInlineActionRow(
                            label = native("获取验证码", "Get Code"),
                            icon = PdshIcon.CHAT_BUBBLE,
                            emphasized = false,
                            enabled = !busy && phone.isNotBlank(),
                            loading = facts.busy && pending == TonoPending.CODE,
                            onClick = { pending = TonoPending.CODE; onRequestCode(phone.trim()) },
                            tag = UiPageTags.TONO_ACCOUNT_REQUEST_CODE,
                        )
                        if (facts.codeSent) {
                            SettingsHairline(Modifier.padding(start = DsSpace.s16))
                            TonoInlineFieldRow(
                                label = native("验证码", "Verification code"),
                                value = code,
                                onValueChange = { code = it },
                                placeholder = native("短信验证码", "Code from SMS"),
                                keyboardType = KeyboardType.Number,
                                enabled = facts.available,
                                error = failedLine,
                                rowTag = UiPageTags.TONO_ACCOUNT_CODE,
                            )
                            SettingsHairline(Modifier.padding(start = DsSpace.s16))
                            TonoInlineActionRow(
                                label = native("登录", "Sign In"),
                                icon = null,
                                emphasized = true,
                                enabled = !busy && code.isNotBlank(),
                                loading = facts.busy && pending == TonoPending.SIGN_IN,
                                onClick = { pending = TonoPending.SIGN_IN; onSignIn(code.trim()) },
                                tag = UiPageTags.TONO_ACCOUNT_SIGN_IN,
                            )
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
            if (facts.environmentSwitchAvailable) {
                // §12 DEBUG-only deployment switcher (hidden completely in Release builds).
                item(key = "environment.card") {
                    val envSegments = remember(languageId) {
                        listOf(
                            PdshSegment(native("生产环境", "Production")),
                            PdshSegment(native("测试联调", "Dev staging")),
                        )
                    }
                    PdshSection(
                        modifier = Modifier
                            .padding(top = DsSpace.gapParagraph)
                            .testTag(UiPageTags.TONO_ACCOUNT_ENV_CARD),
                        title = native("环境", "Environment"),
                        footnote = if (facts.isDevEnvironment) {
                            "联调测试环境：仅账号/钱包/内购可用，模型与语音请切回生产"
                        } else {
                            null
                        },
                        footnoteIcon = if (facts.isDevEnvironment) PdshIcon.WARNING else null,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DsSpace.s16, vertical = DsSpace.s12)
                                .testTag(UiPageTags.TONO_ACCOUNT_ENV_PICKER),
                        ) {
                            PdshSegmentedControl(
                                segments = envSegments,
                                selectedIndex = if (facts.isDevEnvironment) 1 else 0,
                                onSelect = { index ->
                                    val targetDev = index == 1
                                    if (targetDev != facts.isDevEnvironment) {
                                        pendingEnvDev = targetDev
                                    }
                                },
                            )
                        }
                    }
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
    if (pendingEnvDev != null) {
        val targetDev = pendingEnvDev!!
        val targetTitle = if (targetDev) native("测试联调", "Dev staging") else native("生产环境", "Production")
        PdshDialog(
            title = native("切换到$targetTitle？", "Switch to $targetTitle?"),
            message = native(
                "切换后将使用对应环境的独立账号登录态，测试环境暂不支持模型对话与语音，是否切换？",
                "Each environment uses its own account session. The dev environment does not support model chat or voice. Switch?",
            ),
            confirmLabel = native("切换环境", "Switch"),
            onConfirm = {
                pendingEnvDev = null
                onSwitchEnvironment(targetDev)
            },
            dismissLabel = native("取消", "Cancel"),
            onDismiss = { pendingEnvDev = null },
        )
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

@Composable
private fun TonoInlineFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    enabled: Boolean,
    error: String?,
    rowTag: String,
) {
    val tokens = LocalUiTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(rowTag)
            .padding(horizontal = DsSpace.s16, vertical = DsSpace.s12),
        verticalArrangement = Arrangement.spacedBy(DsSpace.s4),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = DsSize.touchTarget - DsSpace.s16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DsSpace.s12),
        ) {
            BasicText(
                text = label,
                style = PdshDs.type.body.copy(
                    color = if (enabled) tokens.colors.textPrimary else tokens.colors.tertiary,
                ),
            )
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = keyboardType,
                    autoCorrectEnabled = false,
                ),
                textStyle = PdshDs.type.body.copy(
                    color = if (enabled) tokens.colors.textPrimary else tokens.colors.tertiary,
                    textAlign = TextAlign.End,
                ),
                cursorBrush = SolidColor(tokens.colors.textPrimary),
                decorationBox = { inner ->
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (value.isEmpty()) {
                            BasicText(
                                text = placeholder,
                                style = PdshDs.type.body.copy(
                                    color = tokens.colors.textPlaceholder,
                                    textAlign = TextAlign.End,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag(PdshDsTags.FIELD_INPUT),
            )
        }
        if (error != null) {
            BasicText(
                text = error,
                style = PdshDs.type.caption.copy(color = tokens.colors.danger),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(PdshDsTags.FIELD_ERROR),
            )
        }
    }
}

@Composable
private fun TonoInlineActionRow(
    label: String,
    icon: PdshIcon?,
    emphasized: Boolean,
    enabled: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
    tag: String,
) {
    val tokens = LocalUiTokens.current
    val active = enabled && !loading
    val ink = if (active || loading) tokens.colors.textPrimary else tokens.colors.textPlaceholder
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = DsSize.touchTarget)
            .clickable(enabled = active, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                if (!active) disabled()
            }
            .testTag(tag)
            .padding(horizontal = DsSpace.s16, vertical = DsSpace.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DsSpace.s8),
    ) {
        if (icon != null) {
            PdshIconView(
                icon = icon,
                size = HomeMetrics.processIcon,
                tint = ink,
                contentDescription = null,
            )
        }
        BasicText(
            text = label,
            style = PdshDs.type.body.copy(
                fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
                color = ink,
            ),
        )
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(DsSize.iconSmall)
                    .testTag(PdshDsTags.BUTTON_SPINNER),
                color = tokens.colors.textSecondary,
                strokeWidth = PdshDs.size.hairline + PdshDs.size.hairline,
            )
        }
    }
}

/** Which form action the host's `busy` belongs to, so only that button spins. */
private enum class TonoPending { CODE, SIGN_IN }
