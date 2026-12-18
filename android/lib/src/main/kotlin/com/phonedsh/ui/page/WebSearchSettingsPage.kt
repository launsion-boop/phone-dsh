// Web search: which search the page follows, the address, the key, and when a change applies.
// SPDX-License-Identifier: MIT
//
// Spec: `spec/ui/v1/README.md` §1 row WebSearchSettingsPage (网页搜索) and §3.1
// (the ScreenState layer). P5 `must`. Structure: the contract
// `spec/ui/v1/pages/web-search-settings.json`, regenerated from the iOS HEAD
// `86a39aac` (PR #13): 用哪一份搜索 / 地址 / 密钥状态 / the untitled delete group /
// 什么时候生效 / 需要处理 / 还要知道.
//
// The page is deliberately honest about what it knows:
//   * the mode comes from a fact, so 未知 is its own state, never "follow the
//     model";
//   * the host supplies a confirmed non-secret base; the key is always a draft.
//     Address commits happen on Done, blur and departure, while a key save is
//     explicit and bound to the last confirmed base;
//   * the 保存 button is the page's own button composable: the contract models
//     that button without a label (`action-215`), so its visible text is copy,
//     not a contract action label.
//
// ScreenState: `WebSearchScreenState.from(facts, local)` is pure. The only local
// event is the 还要知道 fold; the mode, the commit and the engine are host
// actions that come back as new facts.
//
// Geometry: page-level tokens only (`geometry.pageOuterMarginH`,
// `geometry.pageRowMinHeight`); the list gap is the shared `pageListGap`.
package com.phonedsh.ui.page

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.surface.SecretVisualTransformation
import com.phonedsh.ui.surface.SettingsBodyRow
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSectionHeader
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.secretInputSemantics
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.materialDialogColors
import com.phonedsh.ui.theme.generated.UiTokenNames
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// Facts
// ---------------------------------------------------------------------------

/** Which search the local engine uses. The baseline's two-option group. */
public enum class WebSearchMode {
    /** Use whatever search the selected model service carries. */
    FOLLOW_MODEL,

    /** A search service configured on this page, with its own address and key. */
    SEARCH_API,
}

/** Why the page could not read the search configuration; wording is page-owned. */
public enum class WebSearchFailureReason {
    /** The web-search document could not be read. */
    CONFIG_UNREADABLE,

    /** The stored credential could not be read. */
    KEY_UNREADABLE,

    /** The host reported a failure without a category the page can name. */
    UNKNOWN,
}

/**
 * The page's read-only input.
 *
 * @param mode which search the host says the engine uses.
 * @param hasCredential whether a search-service key is stored. `UNKNOWN` is not
 *   "no": the page says 未知 rather than claiming the key is missing.
 * @param keyTail the trailing characters of the stored key, if the host offers
 *   them. Never the key itself — the page shows at most these four characters.
 * @param engineStarted whether the local engine runs, i.e. whether a committed
 *   change is already in effect.
 * @param launchWarning the sentence the engine reported about the search
 *   launcher, or `null`. Its section only renders when there is something to
 *   handle.
 * @param modelSearchSupported whether the selected model service carries search
 *   (`FOLLOW_MODEL`'s support line).
 * @param noModelProfile true when no model service is configured at all.
 * @param writable `NO` disables the controls and prints
 *   [UiStrings.HOST_READ_ONLY_HINT]; `UNKNOWN` is not `NO`.
 * @param readOnlyReason the host's own sentence for why this page cannot be
 *   written, or `null` when it offers no reason. It is the host's copy, not the
 *   page's: only the host knows which command is missing, and a generic
 *   "只读" would hide the difference between "this device must not" and "this
 *   build cannot". It renders only when [writable] is `NO`, so a writable host
 *   can never leave a stale reason on screen.
 */
@Immutable
public data class WebSearchFacts(
    public val mode: WebSearchMode = WebSearchMode.FOLLOW_MODEL,
    public val hasCredential: FactState = FactState.UNKNOWN,
    public val keyTail: String? = null,
    public val engineStarted: FactState = FactState.UNKNOWN,
    public val launchWarning: String? = null,
    public val modelSearchSupported: FactState = FactState.UNKNOWN,
    public val noModelProfile: Boolean = false,
    public val failure: WebSearchFailureReason? = null,
    public val writable: FactState = FactState.UNKNOWN,
    public val readOnlyReason: String? = null,
)

// ---------------------------------------------------------------------------
// ScreenState
// ---------------------------------------------------------------------------

/**
 * The complete web-search screen state.
 *
 * @param phase the data phase; a failed read keeps its red line above the list.
 * @param mode which search the page follows.
 * @param followHint the support line under the mode group (only meaningful for
 *   [WebSearchMode.FOLLOW_MODEL]).
 * @param keyStatusLabel 存好了 / 还没存 / 未知.
 * @param keyTailLabel 尾号 xxxx, or `null` when the host offers no tail.
 * @param restartHint the 什么时候生效 sentence, chosen from [engineStarted].
 * @param notesExpanded whether the 还要知道 group is open.
 * @param canWrite false when the host reported the page is not writable.
 * @param readOnlyReason the host's sentence for why this page cannot be written;
 *   `null` when it reported none. Rendered only while [canWrite] is false.
 * @param failure the page-owned failure copy, or `null`.
 */
@Immutable
public data class WebSearchScreenState(
    public val phase: SettingsDataPhase,
    public val mode: WebSearchMode,
    public val followHint: String,
    public val keyStatusLabel: String,
    public val credential: FactState,
    public val keyTailLabel: String?,
    public val restartHint: String,
    public val engineStarted: FactState,
    public val launchWarning: String?,
    public val notesExpanded: Boolean = true,
    public val canWrite: Boolean = true,
    public val readOnlyReason: String? = null,
    public val failure: String? = null,
) {
    /** The last read failed; [failure] explains it. */
    public val isFailed: Boolean get() = phase == SettingsDataPhase.FAILED

    /** The address + key + delete groups only exist for the page's own service. */
    public val isSearchApi: Boolean get() = mode == WebSearchMode.SEARCH_API

    /** The stop action is offered only when the host said the engine runs. */
    public val canStopEngine: Boolean get() = engineStarted == FactState.YES

    /** Otherwise the start action is offered; `UNKNOWN` keeps it rather than hiding it. */
    public val canStartEngine: Boolean get() = engineStarted != FactState.YES

    /** The key is stored: 清除密钥 exists only then. */
    public val hasCredential: Boolean get() = credential == FactState.YES

    public companion object {
        /** Fold id of the 还要知道 group. */
        public const val NOTES_SECTION_ID: String = "websearch.notes"

        /**
         * Projects (facts, fold script) into the screen state.
         *
         * Pure: no clock, no I/O, no engine. The same facts and the same script
         * always yield the same state sequence (§3.1).
         */
        public fun from(
            facts: WebSearchFacts,
            local: WebSearchLocalState = WebSearchLocalState(),
        ): WebSearchScreenState {
            val phase = when {
                facts.failure != null -> SettingsDataPhase.FAILED
                else -> SettingsDataPhase.READY
            }
            return WebSearchScreenState(
                phase = phase,
                mode = facts.mode,
                followHint = facts.followHint(),
                keyStatusLabel = when (facts.hasCredential) {
                    FactState.YES -> UiStrings.WEB_SEARCH_KEY_STORED
                    FactState.NO -> UiStrings.WEB_SEARCH_KEY_NOT_STORED
                    FactState.UNKNOWN -> UiStrings.UNKNOWN
                },
                credential = facts.hasCredential,
                keyTailLabel = facts.keyTail?.trim()?.takeIf { it.isNotEmpty() }
                    ?.takeLast(KEY_TAIL_LENGTH)
                    ?.let { UiStrings.WEB_SEARCH_KEY_TAIL.format(it) },
                restartHint = if (facts.engineStarted == FactState.YES) {
                    UiStrings.WEB_SEARCH_RESTART_HINT_RUNNING
                } else {
                    UiStrings.WEB_SEARCH_RESTART_HINT_IDLE
                },
                engineStarted = facts.engineStarted,
                launchWarning = facts.launchWarning,
                notesExpanded = local.fold.isExpanded(NOTES_SECTION_ID),
                canWrite = facts.writable != FactState.NO,
                readOnlyReason = facts.readOnlyReason?.trim()?.takeIf { it.isNotEmpty() },
                failure = facts.failure?.text(),
            )
        }

        private fun WebSearchFacts.followHint(): String = when {
            noModelProfile -> UiStrings.WEB_SEARCH_FOLLOW_NO_PROFILE
            modelSearchSupported == FactState.YES -> UiStrings.WEB_SEARCH_FOLLOW_SUPPORTED
            modelSearchSupported == FactState.NO -> UiStrings.WEB_SEARCH_FOLLOW_UNSUPPORTED
            // 未知 is not 不带搜索: the support line says the page cannot tell.
            else -> UiStrings.WEB_SEARCH_FOLLOW_UNKNOWN
        }

        private fun WebSearchFailureReason.text(): String = when (this) {
            WebSearchFailureReason.CONFIG_UNREADABLE -> UiStrings.WEB_SEARCH_FAILURE_CONFIG
            WebSearchFailureReason.KEY_UNREADABLE -> UiStrings.WEB_SEARCH_FAILURE_KEY
            WebSearchFailureReason.UNKNOWN -> UiStrings.WEB_SEARCH_FAILURE_UNKNOWN
        }
    }
}

/** The local UI events of the web-search page: only the 还要知道 fold. */
public sealed interface WebSearchUiEvent {
    /**
     * Collapse or expand the 还要知道 group. The name predates the contract
     * refresh (the fold used to hide the backend list); the host already wires
     * this event, so it keeps its name.
     */
    public data object ToggleBackends : WebSearchUiEvent
}

/** The fold script; [apply] is pure, so a test drives it like a reducer. */
@Immutable
public data class WebSearchLocalState(public val fold: FoldState = FoldState()) {
    /** Applies one local event. */
    public fun apply(event: WebSearchUiEvent): WebSearchLocalState = when (event) {
        WebSearchUiEvent.ToggleBackends ->
            copy(fold = fold.toggle(WebSearchScreenState.NOTES_SECTION_ID))
    }
}

// ---------------------------------------------------------------------------
// Page
// ---------------------------------------------------------------------------

/**
 * The web-search settings screen.
 *
 * @param state the pure screen state ([WebSearchScreenState.from]).
 * @param onToggle retained for the host's older switch wiring; this contract's
 *   page has no on/off switch (the mode group is the choice).
 * @param onSelectBackend retained for the host's older backend wiring; the
 *   contract's page commits an address instead (`onCommitAddress`).
 * @param onToggleBackends the 还要知道 fold; the host applies
 *   `WebSearchUiEvent.ToggleBackends` and re-projects.
 * @param onBack leave the page.
 * @param onRetry retry a failed read (the failure line's leading glyph; the
 *   contract declares no retry label for this page).
 * @param onModeChange the user picked which search to follow; `null` disables the
 *   mode group (the host declared it writable but handed no write).
 * @param onCommitAddress the user committed the address (回车 / 保存 / leaving).
 *   The page passes the trimmed text; it never reads a stored URL back.
 * @param onCommitKey the user pressed 保存 with a pasted key; the page passes the
 *   trimmed text, not the stored one.
 * @param onClearKey 清除密钥 was confirmed.
 * @param onRemoveConfiguration 删除这个搜索服务 was confirmed.
 * @param onStartEngine 启动本地引擎 was tapped.
 * @param onStopEngine 停止本地引擎 was tapped.
 */
@Composable
public fun WebSearchSettingsPage(
    state: WebSearchScreenState,
    onToggle: (Boolean) -> Unit,
    onSelectBackend: (String) -> Unit,
    onToggleBackends: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onModeChange: ((WebSearchMode) -> Unit)? = null,
    onCommitAddress: ((String) -> Unit)? = null,
    onCommitKey: ((String) -> Unit)? = null,
    onClearKey: (() -> Unit)? = null,
    onRemoveConfiguration: (() -> Unit)? = null,
    onStartEngine: () -> Unit = {},
    onStopEngine: () -> Unit = {},
) {
    // A write control is armed only when the host reports writable and supplies
    // its callback; absent host wiring must not appear as a successful write.
    val tokens = LocalUiTokens.current
    val dialogPalette = materialDialogColors(tokens)
    val savedBase = LocalWebSearchSavedBase.current
    val writable = state.canWrite
    val modeWritable = writable && onModeChange != null
    val addressWritable = writable && onCommitAddress != null && savedBase != null
    val keyWritable = writable && onCommitKey != null && savedBase != null
    val clearWritable = writable && onClearKey != null
    val removeWritable = writable && onRemoveConfiguration != null
    var address by remember { mutableStateOf(savedBase.orEmpty()) }
    var addressDirty by remember { mutableStateOf(false) }
    var suppressAddressCommit by remember { mutableStateOf(false) }
    var apiKey by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackForKey by remember { mutableStateOf(false) }
    var keyCommitPending by remember { mutableStateOf(false) }
    // `hasCredential` is level-triggered: an already-configured host reports YES
    // both before and after the save, so it cannot prove that *this* commit
    // landed. Remember the host facts at the moment 保存 was pressed and only
    // accept a change as the acknowledgement — no-key -> configured, or a new
    // key tail. Reading the pre-commit YES would drop a replacement the host
    // never stored.
    var keyCommitBaselineConfigured by remember { mutableStateOf(false) }
    var keyCommitBaselineTail by remember { mutableStateOf<String?>(null) }
    var pendingClearKey by remember { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf(false) }

    LaunchedEffect(savedBase) {
        val confirmed = savedBase ?: return@LaunchedEffect
        if (!addressDirty || normalizeWebSearchDraft(address) == confirmed) {
            val justSaved = addressDirty && confirmed.isNotEmpty()
            address = confirmed
            addressDirty = false
            if (justSaved) {
                feedbackForKey = false
                feedback = "存好了"
                delay(2_000)
                if (feedback == "存好了") feedback = null
            }
        }
    }
    LaunchedEffect(state.mode) {
        if (state.isSearchApi) suppressAddressCommit = false
    }
    fun commitAddress() {
        if (!addressWritable || !state.isSearchApi || savedBase == null || !addressDirty || suppressAddressCommit) return
        val candidate = normalizeWebSearchDraft(address)
        if (candidate.isEmpty()) return
        address = candidate
        onCommitAddress?.invoke(candidate)
    }
    val currentCommitAddress by rememberUpdatedState(newValue = { commitAddress() })
    DisposableEffect(Unit) { onDispose { currentCommitAddress() } }

    // The key draft is dropped only after the host confirms it was stored. A
    // pasted credential the host never acknowledged must stay on screen: losing
    // it silently is worse than showing it. The address draft is not touched.
    LaunchedEffect(keyCommitPending, state.hasCredential, state.keyTailLabel, keyWritable) {
        if (keyCommitPending && keyWritable) {
            val acknowledged = state.hasCredential &&
                (!keyCommitBaselineConfigured || state.keyTailLabel != keyCommitBaselineTail)
            if (acknowledged) {
                apiKey = ""
                keyCommitPending = false
                feedback = null
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(
                androidx.compose.foundation.layout.WindowInsets.safeDrawing.only(
                    androidx.compose.foundation.layout.WindowInsetsSides.Horizontal +
                        androidx.compose.foundation.layout.WindowInsetsSides.Bottom,
                ),
            )
            .testTag(UiPageTags.WEB_SEARCH_ROOT),
    ) {
        ProductNavigationBar(
            title = UiStrings.WEB_SEARCH_TITLE,
            onBack = onBack,
            leadingInset = com.phonedsh.ui.HomeMetrics.BUBBLE_TOP_TRAILING_RADIUS_PT.dp,
            topOffset = tokens.spacing.cardInset,
        )
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.failure != null) {
                SessionFailureLine(
                    message = state.failure,
                    tag = UiPageTags.WEB_SEARCH_FAILURE,
                    retryLabel = if (onRetry != null) RETRY_GLYPH else null,
                    onRetry = onRetry,
                )
            }
            LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        // The address/key fields are rows near the bottom of this
                        // list; the IME must shrink it so they can scroll clear of
                        // the keyboard (spec §5 row `insets`).
                        .imePadding()
                        .testTag(UiPageTags.WEB_SEARCH_LIST),
                    verticalArrangement = Arrangement.Top,
                ) {
                    modeGroup(
                        state = state,
                        enabled = modeWritable,
                        onModeChange = { mode ->
                            if (mode != WebSearchMode.SEARCH_API) {
                                suppressAddressCommit = true
                                address = savedBase.orEmpty()
                                addressDirty = false
                                apiKey = ""
                            }
                            onModeChange?.invoke(mode)
                        },
                    )
                    // The host's own reason, right under the controls it disabled:
                    // "why can this page not be written" is a host fact, and a
                    // bare 只读 would leave the person unable to tell a product
                    // limit from a missing command. It renders only while the
                    // controls are disabled, so a writable host never shows it.
                    if (!state.canWrite && state.readOnlyReason != null) {
                        item(key = "mode.readonly.reason") {
                            SettingsFootnoteRow(text = state.readOnlyReason)
                        }
                    }
                    if (state.isSearchApi) {
                        if (savedBase == null) {
                            item(key = "address.unavailable") {
                                SettingsFootnoteRow(text = "无法读取已保存的搜索地址，暂不能修改地址或保存密钥。")
                            }
                        }
                        addressGroup(
                            address = address,
                            enabled = addressWritable,
                            feedback = feedback.takeUnless { feedbackForKey },
                            onAddressChange = {
                                address = it
                                addressDirty = true
                                feedback = null
                            },
                            onCommit = { commitAddress() },
                        )
                        keyGroup(
                            state = state,
                            enabled = keyWritable,
                            apiKey = apiKey,
                            feedback = feedback.takeIf { feedbackForKey },
                            onKeyChange = {
                                apiKey = it
                                keyCommitPending = false
                                feedback = null
                            },
                            onCommit = {
                                val confirmed = savedBase
                                if (confirmed.isNullOrEmpty() || normalizeWebSearchDraft(address).removeSuffix("/") != confirmed) {
                                    feedbackForKey = true
                                    feedback = "请先保存有效地址，再保存密钥。"
                                } else {
                                    feedback = null
                                    keyCommitBaselineConfigured = state.hasCredential
                                    keyCommitBaselineTail = state.keyTailLabel
                                    keyCommitPending = true
                                    onCommitKey?.invoke(apiKey.trim())
                                }
                            },
                            onClear = { if (clearWritable) pendingClearKey = true },
                        )
                        deleteGroup(
                            enabled = removeWritable,
                            onDelete = { if (removeWritable) pendingRemove = true },
                        )
                    }
                    applyGroup(state = state, onStart = onStartEngine, onStop = onStopEngine)
                    if (state.launchWarning != null) {
                        warningGroup(warning = state.launchWarning.orEmpty())
                    }
            }
        }
        // The two confirmations are written out rather than shared: the contract
        // compares the alert's destructive label (清除 / 删除), and a shared helper
        // would pass it as a parameter, where it is a template instead of copy.
        if (pendingClearKey) {
            AlertDialog(
                onDismissRequest = { pendingClearKey = false },
                title = { Text(UiStrings.WEB_SEARCH_CLEAR_TITLE) },
                text = { Text(UiStrings.WEB_SEARCH_CLEAR_TEXT) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingClearKey = false
                            onClearKey?.invoke()
                        },
                    ) {
                        Text(UiStrings.WEB_SEARCH_CLEAR)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingClearKey = false }) {
                        Text(UiStrings.CANCEL)
                    }
                },
                containerColor = dialogPalette.container,
                textContentColor = dialogPalette.content,
            )
        }
        if (pendingRemove) {
            AlertDialog(
                onDismissRequest = { pendingRemove = false },
                title = { Text(UiStrings.WEB_SEARCH_DELETE_TITLE) },
                text = { Text(UiStrings.WEB_SEARCH_DELETE_TEXT) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingRemove = false
                            onRemoveConfiguration?.invoke()
                        },
                    ) {
                        Text(UiStrings.WEB_SEARCH_DELETE)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRemove = false }) {
                        Text(UiStrings.CANCEL)
                    }
                },
                containerColor = dialogPalette.container,
                textContentColor = dialogPalette.content,
            )
        }
    }
}

/** 用哪一份搜索: the two modes, each with its own one-line explanation. */
private fun LazyListScope.modeGroup(
    state: WebSearchScreenState,
    enabled: Boolean,
    onModeChange: (WebSearchMode) -> Unit,
) {
    item(key = "mode.header") { WebSearchSectionHeader(title = UiStrings.WEB_SEARCH_SECTION_MODE) }
    item(key = "mode.card") {
        SettingsGroupCard {
            WebSearchModeChoice(UiStrings.WEB_SEARCH_MODE_FOLLOW, UiStrings.WEB_SEARCH_MODE_FOLLOW_HINT,
                selected = state.mode == WebSearchMode.FOLLOW_MODEL, enabled = enabled, minHeight = com.phonedsh.ui.HomeMetrics.composerOpenMinHeight * 4 / 5,
                onClick = { onModeChange(WebSearchMode.FOLLOW_MODEL) })
            SettingsHairline(Modifier.padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset))
            WebSearchModeChoice(UiStrings.WEB_SEARCH_MODE_API, UiStrings.WEB_SEARCH_MODE_API_HINT,
                selected = state.mode == WebSearchMode.SEARCH_API, enabled = enabled,
                onClick = { onModeChange(WebSearchMode.SEARCH_API) })
        }
    }
    if (state.mode == WebSearchMode.FOLLOW_MODEL) {
        item(key = "mode.follow.hint") {
            SettingsFootnoteRow(
                text = state.followHint,
                leadingIcon = if (state.followHint == UiStrings.WEB_SEARCH_FOLLOW_SUPPORTED) {
                    com.phonedsh.ui.icon.PdshIcon.CHECK
                } else {
                    com.phonedsh.ui.icon.PdshIcon.WARNING
                },
            )
        }
    }
}

/** 地址: the one text field whose commit the user controls. */
private fun LazyListScope.addressGroup(
    address: String,
    enabled: Boolean,
    feedback: String?,
    onAddressChange: (String) -> Unit,
    onCommit: () -> Unit,
) {
    item(key = "address.header") {
        WebSearchSectionHeader(title = UiStrings.WEB_SEARCH_SECTION_ADDRESS, top = com.phonedsh.ui.surface.SettingsCardGap)
    }
    item(key = "address.field") {
        SettingsGroupCard {
            Column(Modifier.fillMaxWidth().padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset)) {
            WebSearchTextField(
                value = address,
                enabled = enabled,
                placeholder = UiStrings.WEB_SEARCH_ADDRESS_PLACEHOLDER,
                onValueChange = onAddressChange,
                onDone = onCommit,
                onBlur = onCommit,
                tag = UiPageTags.WEB_SEARCH_ADDRESS_FIELD,
            )
            feedback?.let { line -> WebSearchFeedbackLine(text = line) }
            }
        }
    }
    item(key = "address.footer") {
        WebSearchSectionFooter(text = pdshLocalize(UiStrings.WEB_SEARCH_ADDRESS_FOOTER), secondary = true)
    }
}

/** 密钥状态: the stored-key state, the paste field, 保存 and 清除密钥. */
private fun LazyListScope.keyGroup(
    state: WebSearchScreenState,
    enabled: Boolean,
    apiKey: String,
    feedback: String?,
    onKeyChange: (String) -> Unit,
    onCommit: () -> Unit,
    onClear: () -> Unit,
) {
    item(key = "key.header") {
        WebSearchSectionHeader(title = UiStrings.WEB_SEARCH_SECTION_KEY, top = com.phonedsh.ui.HomeMetrics.navTop / 2)
    }
    item(key = "key.card") {
        SettingsGroupCard {
            KeyStateRow(state = state)
            SettingsHairline(Modifier.padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset))
            Column(Modifier.fillMaxWidth().padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset)) {
                Box(Modifier.fillMaxWidth().heightIn(min = com.phonedsh.ui.HomeMetrics.sendButton * 2), contentAlignment = Alignment.CenterStart) {
                    WebSearchTextField(
                        value = apiKey,
                        enabled = enabled,
                        placeholder = UiStrings.WEB_SEARCH_KEY_PLACEHOLDER,
                        onValueChange = onKeyChange,
                        tag = UiPageTags.WEB_SEARCH_KEY_FIELD,
                        secure = true,
                    )
                }
                feedback?.let { line -> WebSearchFeedbackLine(text = line) }
            }
        }
    }
    item(key = "key.commit") {
        WebSearchSaveKeyButton(
            text = pdshLocalize(UiStrings.WEB_SEARCH_SAVE_KEY),
            enabled = enabled && apiKey.isNotBlank(),
            onClick = onCommit,
        )
    }
    if (state.hasCredential) {
        item(key = "key.clear") {
            SessionTextAction(
                label = UiStrings.WEB_SEARCH_CLEAR_KEY,
                onClick = onClear,
                tone = SessionActionTone.ACCENT,
                enabled = enabled,
                modifier = Modifier.padding(
                    horizontal = LocalUiTokens.current.geometry.pageOuterMarginH,
                ),
            )
        }
    }
    item(key = "key.footer") {
        WebSearchSectionFooter(text = pdshLocalize(UiStrings.WEB_SEARCH_KEY_FOOTER))
    }
}

/** The contract's untitled group: the one destructive row, no header. */
private fun LazyListScope.deleteGroup(
    enabled: Boolean,
    onDelete: () -> Unit,
) {
    item(key = "delete.row") {
        SettingsGroupCard {
            WebSearchRowAction(
                label = UiStrings.WEB_SEARCH_DELETE_SERVICE,
                onClick = onDelete,
                enabled = enabled,
            )
        }
    }
    item(key = "delete.footer") {
        WebSearchSectionFooter(text = pdshLocalize(UiStrings.WEB_SEARCH_DELETE_FOOTER))
    }
}

/** 什么时候生效: the hint plus the one engine action that applies. */
private fun LazyListScope.applyGroup(
    state: WebSearchScreenState,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    item(key = "apply.header") {
        WebSearchSectionHeader(
            title = UiStrings.WEB_SEARCH_SECTION_APPLY,
            top = com.phonedsh.ui.HomeMetrics.navTop / 2,
        )
    }
    item(key = "apply.card") {
        SettingsGroupCard {
            SettingsFootnoteRow(
                text = state.restartHint,
                leadingIcon = com.phonedsh.ui.icon.PdshIcon.REFRESH,
            )
            if (state.canStopEngine) {
                SettingsHairline(Modifier.padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset))
                SessionTextAction(
                    label = UiStrings.WEB_SEARCH_STOP_ENGINE,
                    onClick = onStop,
                    tone = SessionActionTone.DANGER,
                )
            }
            if (state.canStartEngine) {
                SettingsHairline(Modifier.padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset))
                SessionTextAction(
                    label = UiStrings.WEB_SEARCH_START_ENGINE,
                    onClick = onStart,
                    tone = SessionActionTone.ACCENT,
                )
            }
        }
    }
}

/** 需要处理: the launcher's warning, only when there is something to handle. */
private fun LazyListScope.warningGroup(warning: String) {
    item(key = "warning.header") {
        SettingsSectionLabel(UiStrings.WEB_SEARCH_SECTION_WARNING)
    }
    item(key = "warning.line") {
        SettingsFootnoteRow(
            text = warning,
            leadingIcon = com.phonedsh.ui.icon.PdshIcon.WARNING,
        )
    }
    item(key = "warning.tail") {
        SettingsFootnoteRow(text = pdshLocalize(UiStrings.WEB_SEARCH_WARNING_TAIL))
    }
}

/** 密钥 / 存好了 / 尾号 xxxx. */
@Composable
private fun KeyStateRow(state: WebSearchScreenState) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = com.phonedsh.ui.HomeMetrics.defaultMinListRowHeight)
            .padding(horizontal = tokens.geometry.pageOuterMarginH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        BasicText(
            text = pdshLocalize(UiStrings.WEB_SEARCH_KEY_LABEL),
            style = settingsLabelStyle().copy(color = tokens.colors.primary),
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = state.keyStatusLabel,
            style = settingsFootnoteStyle().copy(color = if (state.credential == FactState.NO) tokens.colors.warning else tokens.colors.secondary),
        )
        state.keyTailLabel?.let { tail ->
            BasicText(
                text = tail,
                style = settingsFootnoteStyle().copy(color = tokens.colors.secondary),
            )
        }
    }
}

/**
 * One text field of the page: the placeholder is copy, the value is a draft.
 *
 * [secure] marks a credential draft that must never be drawn or announced in
 * plaintext; it applies the shared secret-input transformation and password
 * semantics. The address field stays readable.
 *
 * A `BasicTextField` is not one of the gate's action idioms unless it declares a
 * search IME action, which this field does not; the field is an input, not a
 * button.
 */
@Composable
private fun WebSearchTextField(
    value: String,
    enabled: Boolean,
    placeholder: String,
    onValueChange: (String) -> Unit,
    tag: String,
    onDone: (() -> Unit)? = null,
    onBlur: (() -> Unit)? = null,
    secure: Boolean = false,
) {
    val tokens = LocalUiTokens.current
    var hadFocus by remember { mutableStateOf(false) }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secure) KeyboardType.Password else KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        visualTransformation = if (secure) {
            SecretVisualTransformation
        } else {
            VisualTransformation.None
        },
        textStyle = settingsValueStyle().copy(
            color = if (enabled) tokens.colors.primary else tokens.colors.tertiary,
        ),
        cursorBrush = SolidColor(tokens.colors.accent),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .onFocusChanged { focus ->
                if (hadFocus && !focus.isFocused) onBlur?.invoke()
                hadFocus = focus.isFocused
            }
            .then(if (secure) Modifier.secretInputSemantics() else Modifier)
            .heightIn(min = tokens.geometry.pageRowMinHeight),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = com.phonedsh.ui.HomeMetrics.homePrimaryButtonHeight), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    BasicText(
                        text = placeholder,
                        style = settingsValueStyle().copy(color = tokens.colors.tertiary),
                    )
                }
                inner()
            }
        },
    )
}

/** The one red line under a field; page-owned, cleared as soon as the text changes. */
@Composable
private fun WebSearchFeedbackLine(text: String) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = text,
        style = settingsFootnoteStyle().copy(color = tokens.colors.danger),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = tokens.spacing.badgeInsetV),
    )
}

/**
 * 保存 — the page's only button.
 *
 * The contract models this button without a label, so the visible copy is passed
 * to a private composable whose first parameter is not the gate's `label`:
 * nothing here claims a contract action.
 */
@Composable
private fun WebSearchSaveKeyButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset * 2)
            .defaultMinSize(minHeight = com.phonedsh.ui.HomeMetrics.homePrimaryButtonHeight),
    ) {
        Text(text = text)
    }
}

/**
 * A settings row that is a page action (`删除这个搜索服务`).
 *
 * The whole row is the tap target and [label] is its visible text, so this is
 * the page's own button wrapper: the call site passes a fixed `UiStrings` label.
 */
@Composable
private fun WebSearchRowAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
            .padding(
                horizontal = tokens.geometry.pageOuterMarginH,
                vertical = tokens.spacing.badgeInsetV,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(
                color = when {
                    !enabled -> tokens.colors.tertiary
                    else -> tokens.colors.textPrimary
                },
            ),
        )
    }
}

/** The selected-option checkmark (a glyph, never a label). */
@Composable
private fun CheckmarkGlyph() {
    val tokens = LocalUiTokens.current
    BasicText(
        text = CHECKMARK,
        style = settingsValueStyle().copy(color = tokens.colors.accent),
    )
}

/** Four is the only tail the page ever shows. */
private const val KEY_TAIL_LENGTH: Int = 4

/** The retry affordance the failure line draws (a glyph, not a contract label). */
private const val RETRY_GLYPH: String = "↻"

/** The baseline's selected-option checkmark. */
private const val CHECKMARK: String = "✓"

/**
 * The token inventory of this page.
 *
 * `PageTokenReferenceTest`'s page map is owned by the session-pages lane; this
 * declaration is the entry that table has for this file. The equality there is
 * "declared == what the source reads", so every value token this file names is
 * listed here.
 */
internal object WebSearchSettingsPageTokens {
    val refs: List<String> = listOf(
        UiTokenNames.COLORS_ACCENT,
        UiTokenNames.COLORS_DANGER,
        UiTokenNames.COLORS_PAGE,
        UiTokenNames.COLORS_PRIMARY,
        UiTokenNames.COLORS_SECONDARY,
        UiTokenNames.COLORS_TERTIARY,
        UiTokenNames.COLORS_TEXT_PRIMARY,
        UiTokenNames.COLORS_TEXT_SECONDARY,
        UiTokenNames.COLORS_TEXT_TERTIARY,
        UiTokenNames.COLORS_WARNING,
        UiTokenNames.SPACING_BADGE_INSET_V,
        UiTokenNames.SPACING_CARD_INSET,
        UiTokenNames.SPACING_ICON_TEXT,
        UiTokenNames.GEOMETRY_PAGE_OUTER_MARGIN_H,
        UiTokenNames.GEOMETRY_PAGE_ROW_MIN_HEIGHT,
    )
}

/** UI preparation only; the host's P05 validator remains authoritative. */
private fun normalizeWebSearchDraft(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.isNotEmpty() && !trimmed.contains("://")) "https://$trimmed" else trimmed
}


@Composable
private fun WebSearchSectionHeader(title: String, top: Dp = com.phonedsh.ui.HomeMetrics.contentInset) {
    BasicText(title, style = LocalUiType.current.homeBody.copy(color = LocalUiTokens.current.colors.textPrimary),
        modifier = Modifier.fillMaxWidth().padding(
            start = com.phonedsh.ui.HomeMetrics.chromeInset * 2,
            end = com.phonedsh.ui.HomeMetrics.chromeInset * 2,
            top = top,
            bottom = com.phonedsh.ui.HomeMetrics.navTop,
        )
            .semantics { heading() })
}

@Composable
private fun WebSearchModeChoice(title: String, subtitle: String, selected: Boolean, enabled: Boolean, minHeight: Dp = com.phonedsh.ui.HomeMetrics.composerOpenMinHeight * 4 / 5, onClick: () -> Unit) {
    val tokens = LocalUiTokens.current
    Row(Modifier.fillMaxWidth().heightIn(min = minHeight)
        .clickable(enabled = enabled, role = Role.Button) { if (!selected) onClick() }
        .padding(horizontal = com.phonedsh.ui.HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BasicText(title, style = LocalUiType.current.homeBody.copy(color = if (enabled) tokens.colors.textPrimary else tokens.colors.textTertiary))
            Spacer(Modifier.height(com.phonedsh.ui.HomeMetrics.navTop / 2))
            BasicText(subtitle, style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                modifier = Modifier.alpha(if (selected) 1f else 0f))
        }
        if (selected) CheckmarkGlyph()
    }
}


@Composable
private fun WebSearchSectionFooter(text: String, secondary: Boolean = false) {
    val tokens = LocalUiTokens.current
    BasicText(text, style = LocalUiType.current.homeBody.copy(color = if (secondary) tokens.colors.textSecondary else tokens.colors.textPrimary),
        modifier = Modifier.fillMaxWidth().padding(
            start = com.phonedsh.ui.HomeMetrics.chromeInset * 2,
            end = com.phonedsh.ui.HomeMetrics.chromeInset * 2,
            top = com.phonedsh.ui.HomeMetrics.navTop,
            bottom = com.phonedsh.ui.HomeMetrics.navTop,
        ))
}
