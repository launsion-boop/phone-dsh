// Model service and key configuration: single-page direct editor aligned with iOS (BUG-IOS-351 / BUG-AND-761).
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/ModelProviderSettingsPage.swift` (BUG-IOS-351).
//   * Single-page direct architecture: no separate provider-list root page and no separate
//     default-model picker page. Opening Model Provider lands directly on the configuration page:
//       - Top horizontal provider pill bar (DeepSeek / OpenAI / Anthropic / OpenRouter +
//         saved custom providers + "+ 自定义"), green dot on the active default provider.
//       - 3-row dividerless Connection card (Name, password API key + inline paste, API URL)
//         + collapsed "连接与密钥" disclosure (key status, delete stored key, test connection).
//       - Models card with Fetch (preserving current model) + "+ 添加" + search/custom-ID
//         auto-capture on Save, inline "设为默认" / "✓ 默认" per model row, and tap-to-open
//         per-model capability sheet (Vision toggle + Reasoning effort + Delete model).
//       - Bottom Start Local Engine CTA (while engine stopped) and Delete Provider action.
//
// unverified geometry: reuses `pageRowMinHeight`, `statusDotDiameter` and `summaryDotDiameter`
// from `tokens.json` while page-local sizes read `HomeMetrics` and `SettingsMetrics`.
//
// Security red line: a key, a token and a complete URL never reach the UI.
//   * [maskKeySuffix] keeps at most the last four characters (and refuses < 8 chars);
//   * [redactEndpointHost] reduces any endpoint to host[:port] only;
//   * failures use the page-owned [ProviderFailureReason] enum.
package com.phonedsh.ui.page

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.SettingsMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.i18n.pdshLocalize
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.menu.ContextMenuRowState
import com.phonedsh.ui.menu.PdshContextMenu
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.nav.RouteBackLevel
import com.phonedsh.ui.sheet.PdshSheet
import com.phonedsh.ui.sheet.SheetChrome
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.HomePrimaryAction
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.surface.SettingsSwitch
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.generated.TokenContextMenuWhen
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.generated.UiTokenNames
import com.phonedsh.ui.theme.materialDialogColors
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID

// ---------------------------------------------------------------------------
// Shared vocabulary of the four P5 settings pages
// ---------------------------------------------------------------------------

/**
 * The data phase of a settings-family page (model provider, web search, MCP
 * list and MCP editor).
 */
public enum class SettingsDataPhase {
    UNKNOWN,
    READY,
    FAILED,
}

/**
 * One settings toggle row shared by web-search and MCP editor pages.
 */
@Composable
internal fun SettingsToggleRow(
    label: String,
    value: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val ink = when {
        !enabled -> tokens.colors.tertiary
        checked -> tokens.colors.success
        else -> tokens.colors.tertiary
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
            .then(
                if (enabled) {
                    Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onToggle)
                } else {
                    Modifier.semantics(mergeDescendants = true) { disabled() }
                },
            )
            .semantics { stateDescription = value }
            .padding(
                horizontal = tokens.geometry.pageOuterMarginH,
                vertical = tokens.spacing.iconText,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        BasicText(
            text = label,
            style = type.body.copy(
                color = if (enabled) tokens.colors.primary else tokens.colors.tertiary,
            ),
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = value,
            style = type.secondary.copy(color = ink),
        )
    }
}

// ---------------------------------------------------------------------------
// Facts
// ---------------------------------------------------------------------------

/** What the host knows about one service's stored key. */
public enum class ProviderKeyStatus {
    NOT_CONFIGURED,
    CONFIGURED,
    INVALID,
    UNKNOWN,
}

/** The host's key fact. */
@Immutable
public data class ProviderKeyFact(
    public val status: ProviderKeyStatus = ProviderKeyStatus.UNKNOWN,
    public val suffix: String? = null,
)

/** One configured model service. */
@Immutable
public data class ProviderProfile(
    public val id: String,
    public val name: String,
    public val model: String? = null,
    public val endpoint: String? = null,
    public val key: ProviderKeyFact = ProviderKeyFact(),
    public val selected: Boolean = false,
    public val reasoningEffort: String? = null,
    public val models: List<ProviderModelDraft> = emptyList(),
    public val credentialRef: String? = null,
    public val active: Boolean? = null,
)

/** Why the page could not read or use the configuration; wording is page-owned. */
public enum class ProviderFailureReason {
    CONFIG_UNREADABLE,
    KEY_UNREADABLE,
    UNKNOWN,
}

/** The page's read-only input. */
@Immutable
public data class ModelProviderFacts(
    public val profiles: List<ProviderProfile>? = null,
    public val failure: ProviderFailureReason? = null,
    public val engineStarted: FactState = FactState.UNKNOWN,
    public val writable: FactState = FactState.UNKNOWN,
    /** Last test for the currently edited profile; contains no endpoint or key. */
    public val connectionTest: ProviderConnectionTestFact? = null,
    public val providerSave: ProviderSaveFact? = null,
    /** Request-bound model catalog result; contains model ids only. */
    public val catalog: ProviderCatalogFact? = null,
)

/** A real /models read, correlated to the editor request and profile that started it. */
@Immutable
public data class ProviderCatalogFact(
    public val requestId: String,
    public val profileId: String?,
    public val isNew: Boolean,
    public val isLoading: Boolean,
    public val models: List<String>? = null,
    public val message: String? = null,
)

/** A connection-test lifecycle/result, correlated by non-secret profile identity. */
@Immutable
public data class ProviderConnectionTestFact(
    public val profileId: String,
    public val isNew: Boolean,
    public val isTesting: Boolean,
    public val succeeded: Boolean? = null,
    public val message: String? = null,
)

/** Save progress/result for a form submission; request ID prevents stale success from clobbering state. */
@Immutable
public data class ProviderSaveFact(
    public val requestId: String,
    public val profileId: String,
    public val isNew: Boolean,
    public val isSaving: Boolean,
    public val succeeded: Boolean? = null,
    public val message: String? = null,
)

// ---------------------------------------------------------------------------
// Secret handling (pure, testable without Compose)
// ---------------------------------------------------------------------------

/** Masks a key down to its last four characters; refuses values shorter than 8 characters. */
public fun maskKeySuffix(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.length < KEY_MASK_MIN_LENGTH) return null
    return text.takeLast(KEY_SUFFIX_LENGTH)
}

/** Reduces an endpoint to host[:port], dropping scheme, credentials, path and query. */
public fun redactEndpointHost(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty() || text.any { it.isWhitespace() }) return null
    val authority = if (text.contains("://")) {
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (uri.port > 0) "$host:${uri.port}" else host
    } else {
        text.substringBefore('/').substringBefore('?').substringBefore('#')
    }
    val host = authority.substringAfterLast('@')
    if (host.isEmpty() || !HOST_PATTERN.matches(host)) return null
    return host
}

// ---------------------------------------------------------------------------
// ScreenState
// ---------------------------------------------------------------------------

/** One visible service row. */
@Immutable
public data class ProviderRowView(
    public val id: String,
    public val name: String,
    public val nameIsFallback: Boolean,
    public val selected: Boolean,
    public val keyStatus: ProviderKeyStatus,
    public val keyValue: String,
    public val keyTone: PageTone,
    public val keyHint: String,
    public val model: String?,
    public val keySuffixLabel: String?,
    public val modelLabel: String?,
    public val endpointLabel: String?,
    public val reasoningEffort: String? = null,
    public val models: List<ProviderModelDraft> = emptyList(),
    public val credentialRef: String? = null,
    public val active: Boolean? = null,
) {
    /** Normalized model list, falling back to the single [model] id when [models] is empty. */
    public val effectiveModels: List<ProviderModelDraft>
        get() = models.ifEmpty {
            model?.takeIf { it.isNotBlank() }?.let { listOf(ProviderModelDraft(id = it)) } ?: emptyList()
        }
}

/** The complete model-provider screen state. */
@Immutable
public data class ModelProviderScreenState(
    public val phase: SettingsDataPhase,
    public val rows: List<ProviderRowView> = emptyList(),
    public val failure: String? = null,
    public val servicesExpanded: Boolean = true,
    public val canWrite: Boolean = true,
    public val engineStarted: FactState = FactState.UNKNOWN,
    public val restartHint: String = PROVIDER_APPLY_HINT_STOPPED,
    public val connectionTest: ProviderConnectionTestFact? = null,
    public val providerSave: ProviderSaveFact? = null,
    public val catalog: ProviderCatalogFact? = null,
) {
    public val isEmpty: Boolean get() = phase == SettingsDataPhase.READY && rows.isEmpty()
    public val isUnknown: Boolean get() = phase == SettingsDataPhase.UNKNOWN
    public val isFailed: Boolean get() = phase == SettingsDataPhase.FAILED
    public val selected: ProviderRowView? get() = rows.firstOrNull { it.selected }
    public val canStartEngine: Boolean get() = engineStarted != FactState.YES

    public companion object {
        public const val SERVICES_SECTION_ID: String = "provider.services"

        public fun from(
            facts: ModelProviderFacts,
            local: ModelProviderLocalState = ModelProviderLocalState(),
        ): ModelProviderScreenState {
            val phase = when {
                facts.failure != null -> SettingsDataPhase.FAILED
                facts.profiles == null -> SettingsDataPhase.UNKNOWN
                else -> SettingsDataPhase.READY
            }
            return ModelProviderScreenState(
                phase = phase,
                rows = facts.profiles.orEmpty().map(::providerRow),
                failure = facts.failure?.text(),
                servicesExpanded = local.fold.isExpanded(SERVICES_SECTION_ID),
                canWrite = facts.writable != FactState.NO,
                engineStarted = facts.engineStarted,
                restartHint = if (facts.engineStarted == FactState.YES) {
                    PROVIDER_APPLY_HINT_RUNNING
                } else {
                    PROVIDER_APPLY_HINT_STOPPED
                },
                connectionTest = facts.connectionTest,
                providerSave = facts.providerSave,
                catalog = facts.catalog,
            )
        }

        private fun providerRow(profile: ProviderProfile): ProviderRowView {
            val status = profile.key.status
            val maskedSuffix = when (status) {
                ProviderKeyStatus.CONFIGURED, ProviderKeyStatus.INVALID ->
                    profile.key.suffix?.let { maskKeySuffix(it) ?: it.takeLast(KEY_SUFFIX_LENGTH) }

                ProviderKeyStatus.NOT_CONFIGURED, ProviderKeyStatus.UNKNOWN -> null
            }
            val unnamed = profile.name.isBlank()
            return ProviderRowView(
                id = profile.id,
                name = if (unnamed) UiStrings.MODEL_PROVIDER_TITLE else profile.name,
                nameIsFallback = unnamed,
                selected = profile.selected,
                keyStatus = status,
                keyValue = status.value(),
                keyTone = status.tone(),
                keyHint = status.hint(),
                model = profile.model?.takeIf { it.isNotBlank() },
                keySuffixLabel = maskedSuffix?.let { UiStrings.PROVIDER_KEY_SUFFIX.format(it) },
                modelLabel = profile.model?.takeIf { it.isNotBlank() }
                    ?.let { UiStrings.PROVIDER_MODEL.format(it) },
                endpointLabel = redactEndpointHost(profile.endpoint)
                    ?.let { UiStrings.PROVIDER_ENDPOINT.format(it) },
                reasoningEffort = profile.reasoningEffort,
                models = profile.models,
                credentialRef = profile.credentialRef,
                active = profile.active,
            )
        }

        private fun ProviderKeyStatus.value(): String = when (this) {
            ProviderKeyStatus.NOT_CONFIGURED -> UiStrings.NOT_CONFIGURED
            ProviderKeyStatus.CONFIGURED -> UiStrings.CONFIGURED
            ProviderKeyStatus.INVALID -> UiStrings.PROVIDER_KEY_INVALID
            ProviderKeyStatus.UNKNOWN -> UiStrings.UNKNOWN
        }

        private fun ProviderKeyStatus.tone(): PageTone = when (this) {
            ProviderKeyStatus.NOT_CONFIGURED -> PageTone.DEGRADED
            ProviderKeyStatus.CONFIGURED -> PageTone.ON
            ProviderKeyStatus.INVALID -> PageTone.DEGRADED
            ProviderKeyStatus.UNKNOWN -> PageTone.UNKNOWN
        }

        private fun ProviderKeyStatus.hint(): String = when (this) {
            ProviderKeyStatus.NOT_CONFIGURED -> UiStrings.PROVIDER_KEY_NOT_CONFIGURED_HINT
            ProviderKeyStatus.CONFIGURED -> UiStrings.PROVIDER_KEY_CONFIGURED_HINT
            ProviderKeyStatus.INVALID -> UiStrings.PROVIDER_KEY_INVALID_HINT
            ProviderKeyStatus.UNKNOWN -> UiStrings.SETTINGS_UNKNOWN_HINT
        }

        private fun ProviderFailureReason.text(): String = when (this) {
            ProviderFailureReason.CONFIG_UNREADABLE -> UiStrings.PROVIDER_FAILURE_CONFIG
            ProviderFailureReason.KEY_UNREADABLE -> UiStrings.PROVIDER_FAILURE_KEY
            ProviderFailureReason.UNKNOWN -> UiStrings.PROVIDER_FAILURE_UNKNOWN
        }
    }
}

// ---------------------------------------------------------------------------
// Editor draft & 2026 official presets
// ---------------------------------------------------------------------------

/** One entry of a provider's model list. */
@Immutable
public data class ProviderModelDraft(
    public val id: String = "",
    public val name: String? = null,
    public val contextWindow: Int? = null,
    public val maxTokens: Int? = null,
    public val textInput: Boolean = true,
    public val imageInput: Boolean = false,
    public val reasoningEffort: String? = null,
)

/** The editor's draft: page-local form state, never facts. */
@Immutable
public data class ProviderDraft(
    public val id: String = "",
    public val name: String = "",
    public val endpoint: String = "",
    public val model: String = "",
    public val reasoningEffort: String? = null,
    public val models: List<ProviderModelDraft> = emptyList(),
    public val apiKey: String = "",
    public val removeStoredKey: Boolean = false,
    public val isNew: Boolean = true,
) {
    public val modelValidationError: String?
        get() = validateModels(models)

    public val canSave: Boolean
        get() = name.isNotBlank() &&
            (endpoint.isNotBlank() || !isNew) &&
            (model.isNotBlank() || models.isNotEmpty()) &&
            modelValidationError == null

    public val protocolHint: String
        get() = if (endpoint.lowercase().contains("/anthropic")) {
            UiStrings.PROVIDER_PROTOCOL_ANTHROPIC
        } else {
            PROVIDER_PROTOCOL_ANTHROPIC_RUNTIME_HINT
        }

    public companion object {
        public fun new(): ProviderDraft = ProviderDraft(
            endpoint = DEFAULT_ENDPOINT,
            model = DEFAULT_MODEL,
            models = listOf(ProviderModelDraft(id = DEFAULT_MODEL, imageInput = true)),
            isNew = true,
        )

        public fun from(row: ProviderRowView): ProviderDraft = ProviderDraft(
            id = row.id,
            name = if (row.nameIsFallback) "" else row.name,
            model = row.model.orEmpty(),
            reasoningEffort = row.reasoningEffort,
            models = row.effectiveModels,
            isNew = false,
        )

        public const val DEFAULT_ENDPOINT: String = "https://api.deepseek.com/anthropic"
        public const val DEFAULT_MODEL: String = "deepseek-flash"
    }
}

private fun validateModels(models: List<ProviderModelDraft>): String? {
    if (models.isEmpty()) return "至少添加一个模型。"
    val ids = models.map { it.id.trim() }
    if (ids.any(String::isEmpty)) return "模型 ID 不能为空。"
    if (ids.distinct().size != ids.size) return "模型 ID 不能重复。"
    if (models.any { !it.textInput && !it.imageInput }) return "每个模型至少保留文本或图片一种输入类型。"
    if (models.any { (it.contextWindow != null && it.contextWindow <= 0) || (it.maxTokens != null && it.maxTokens <= 0) }) {
        return "上下文窗口和最大输出必须是正整数。"
    }
    return null
}

/** Local UI events kept for ScreenState compatibility. */
public sealed interface ModelProviderUiEvent {
    public data class ToggleSection(public val id: String) : ModelProviderUiEvent
}

@Immutable
public data class ModelProviderLocalState(public val fold: FoldState = FoldState()) {
    public fun apply(event: ModelProviderUiEvent): ModelProviderLocalState = when (event) {
        is ModelProviderUiEvent.ToggleSection -> copy(fold = fold.toggle(event.id))
    }
}

internal data class ProviderPreset(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    val displayName: String,
    val baseURL: String,
    val hostHint: String,
    val models: List<String>,
) {
    fun title(english: Boolean): String = if (english) titleEn else titleZh

    companion object {
        val DEEPSEEK: ProviderPreset = ProviderPreset(
            id = "deepseek",
            titleZh = "DeepSeek",
            titleEn = "DeepSeek",
            displayName = "DeepSeek",
            baseURL = "https://api.deepseek.com/anthropic",
            hostHint = "api.deepseek.com",
            models = listOf("deepseek-flash", "deepseek-v4-pro"),
        )

        val BUILTIN: List<ProviderPreset> = listOf(DEEPSEEK)

        val CUSTOM: ProviderPreset = ProviderPreset(
            id = "custom",
            titleZh = "自定义",
            titleEn = "Custom",
            displayName = "",
            baseURL = "",
            hostHint = "",
            models = emptyList(),
        )
    }
}

internal fun defaultImageInputForModel(
    modelId: String,
    baseUrl: String = "",
    providerName: String = "",
): Boolean {
    val id = modelId.trim().lowercase()
    if (id.isEmpty()) return false
    if (id.contains("deepseek-flash")) return true
    if (id.contains("deepseek-v4-pro") ||
        id.contains("deepseek-chat") ||
        id.contains("deepseek-reasoner") ||
        id.contains("deepseek-r1")
    ) {
        return false
    }
    val visionTokens = listOf(
        "gpt-6", "gpt-5", "gpt-4o", "gpt-4.1", "gpt-4-vision", "gpt-4-turbo", "o1", "o3", "o4",
        "claude-5", "claude-4", "claude-3", "claude-sonnet", "claude-opus", "claude-haiku",
        "gemini", "vision", "-vl", "_vl", "vl-", "pixtral", "llava", "glm-4v", "kimi-vl", "minicpm-v",
    )
    if (visionTokens.any { id.contains(it) }) return true
    if ((baseUrl.lowercase().contains("anthropic") || providerName.lowercase().contains("anthropic")) &&
        id.contains("claude")
    ) {
        return true
    }
    return false
}

private fun presetDraft(preset: ProviderPreset): ProviderDraft {
    val defs = preset.models.map { id ->
        ProviderModelDraft(
            id = id,
            imageInput = defaultImageInputForModel(id, preset.baseURL, preset.displayName),
        )
    }
    return ProviderDraft(
        id = "",
        name = preset.displayName,
        endpoint = preset.baseURL,
        model = defs.firstOrNull()?.id.orEmpty(),
        models = defs,
        isNew = true,
    )
}

private fun matchesPreset(row: ProviderRowView, preset: ProviderPreset): Boolean {
    if (row.nameIsFallback) return false
    if (!row.name.trim().equals(preset.displayName, ignoreCase = true)) return false
    val endpoint = row.endpointLabel?.lowercase()
    return endpoint == null || preset.hostHint.isEmpty() || endpoint.contains(preset.hostHint)
}

private fun findMatchedRowForPreset(
    rows: List<ProviderRowView>,
    preset: ProviderPreset,
): ProviderRowView? = rows.firstOrNull { matchesPreset(it, preset) }

private fun findMatchedPresetForRow(
    rows: List<ProviderRowView>,
    row: ProviderRowView,
): ProviderPreset? = ProviderPreset.BUILTIN.firstOrNull { preset ->
    findMatchedRowForPreset(rows, preset)?.id == row.id
}

private fun effectiveModelsWithQuery(
    draft: ProviderDraft,
    pendingQuery: String,
): List<ProviderModelDraft> {
    val q = pendingQuery.trim()
    if (!ProviderModelIds.isValid(q) || draft.models.any { it.id.equals(q, ignoreCase = true) }) {
        return draft.models
    }
    val added = ProviderModelDraft(
        id = q,
        imageInput = defaultImageInputForModel(q, draft.endpoint, draft.name),
    )
    return listOf(added) + draft.models
}

private fun resolveDraftForSave(
    draft: ProviderDraft,
    pendingQuery: String,
): ProviderDraft {
    val resolvedModels = effectiveModelsWithQuery(draft, pendingQuery).map { m ->
        m.copy(id = m.id.trim())
    }
    val trimmedModel = draft.model.trim()
    val finalModel = if (trimmedModel.isNotEmpty() && resolvedModels.any { it.id == trimmedModel }) {
        trimmedModel
    } else {
        resolvedModels.firstOrNull()?.id.orEmpty()
    }
    return draft.copy(
        id = draft.id.trim(),
        name = draft.name.trim(),
        endpoint = draft.endpoint.trim(),
        model = finalModel,
        models = resolvedModels,
    )
}

// ---------------------------------------------------------------------------
// Page: Single-page Direct ModelProviderSettingsPage
// ---------------------------------------------------------------------------

@Suppress("UNUSED_PARAMETER")
@Composable
public fun ModelProviderSettingsPage(
    state: ModelProviderScreenState,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onToggleSection: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    embedded: Boolean = false,
    onSelect: (String) -> Unit = {},
    onStartEngine: () -> Unit = {},
    onSave: (ProviderDraft, String) -> Unit = { _, _ -> },
    onTest: (ProviderDraft) -> Unit = {},
    onDelete: (String) -> Unit = {},
    onGetModels: (ProviderDraft, String) -> Unit = { _, _ -> },
    /** Existing route back chain; the per-model capability sheet consumes one inner back step. */
    backLevel: PdshBackLevel? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val dialogPalette = materialDialogColors(tokens)
    val clipboard = LocalClipboardManager.current
    val english = pdshIsEnglish()

    val initialRow = remember(state.phase) {
        if (state.phase == SettingsDataPhase.READY) {
            state.rows.firstOrNull { it.selected } ?: state.rows.firstOrNull()
        } else {
            null
        }
    }

    var initialized by remember { mutableStateOf(state.phase == SettingsDataPhase.READY) }
    var activePillKey by remember {
        mutableStateOf(
            if (initialRow != null) {
                findMatchedPresetForRow(state.rows, initialRow)?.let { "preset:${it.id}" } ?: "row:${initialRow.id}"
            } else {
                "preset:${ProviderPreset.BUILTIN.first().id}"
            },
        )
    }
    var draft by remember {
        mutableStateOf(
            if (initialRow != null) ProviderDraft.from(initialRow) else presetDraft(ProviderPreset.BUILTIN.first()),
        )
    }
    var showConnectionAdvanced by remember { mutableStateOf(false) }
    var showModelSearch by remember { mutableStateOf(false) }
    var modelQuery by remember { mutableStateOf("") }
    var editingModelIndex by remember { mutableStateOf<Int?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var pendingDeleteProfileId by remember { mutableStateOf<String?>(null) }
    var saveRequestId by remember { mutableStateOf<String?>(null) }
    var handledSaveRequestId by remember { mutableStateOf<String?>(null) }
    var selectAfterSave by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var autoSelectNewOnSave by remember { mutableStateOf(false) }
    var catalogRequestId by remember { mutableStateOf<String?>(null) }
    var appliedCatalogRequestId by remember { mutableStateOf<String?>(null) }

    // One-shot initialization if the page started in UNKNOWN/FAILED and transitions to READY later.
    LaunchedEffect(state.phase) {
        if (!initialized && state.phase == SettingsDataPhase.READY) {
            initialized = true
            val firstRow = state.rows.firstOrNull { it.selected } ?: state.rows.firstOrNull()
            if (firstRow != null) {
                draft = ProviderDraft.from(firstRow)
                activePillKey = findMatchedPresetForRow(state.rows, firstRow)?.let { "preset:${it.id}" }
                    ?: "row:${firstRow.id}"
            } else {
                val firstPreset = ProviderPreset.BUILTIN.first()
                draft = presetDraft(firstPreset)
                activePillKey = "preset:${firstPreset.id}"
            }
        }
    }

    // Correlate catalog fetch result to current request without overwriting existing `draft.model`.
    val editingCatalog = state.catalog?.takeIf {
        it.requestId == catalogRequestId &&
            it.profileId == draft.id.takeIf(String::isNotBlank) &&
            it.isNew == draft.isNew
    }
    LaunchedEffect(editingCatalog?.requestId, editingCatalog?.isLoading, editingCatalog?.models) {
        val fact = editingCatalog ?: return@LaunchedEffect
        val ids = fact.models ?: return@LaunchedEffect
        if (fact.isLoading || fact.requestId == appliedCatalogRequestId) return@LaunchedEffect
        appliedCatalogRequestId = fact.requestId
        val priorById = draft.models.associateBy { it.id }
        val nextModels = ids.map { id ->
            priorById[id] ?: ProviderModelDraft(
                id = id,
                imageInput = defaultImageInputForModel(id, draft.endpoint, draft.name),
            )
        }.toMutableList()
        val currentModel = draft.model.trim()
        val resolvedModel = when {
            currentModel.isNotEmpty() && !ids.contains(currentModel) -> {
                val kept = priorById[currentModel] ?: ProviderModelDraft(
                    id = currentModel,
                    imageInput = defaultImageInputForModel(currentModel, draft.endpoint, draft.name),
                )
                nextModels.add(0, kept)
                currentModel
            }
            currentModel.isNotEmpty() -> currentModel
            else -> ids.firstOrNull().orEmpty()
        }
        draft = draft.copy(models = nextModels, model = resolvedModel)
    }

    // Correlate save result to current submission and transition in-place (never pop away from single page).
    val saveFact = state.providerSave?.takeIf {
        it.requestId == saveRequestId &&
            (it.isNew == draft.isNew || it.profileId == draft.id || it.requestId == handledSaveRequestId)
    }
    LaunchedEffect(
        state.providerSave?.requestId,
        state.providerSave?.isSaving,
        state.providerSave?.succeeded,
        state.providerSave?.profileId,
    ) {
        val fact = state.providerSave ?: return@LaunchedEffect
        if (fact.requestId != saveRequestId || fact.isSaving || fact.requestId == handledSaveRequestId) {
            return@LaunchedEffect
        }
        handledSaveRequestId = fact.requestId
        if (fact.succeeded == true) {
            val savedId = fact.profileId.ifBlank { draft.id }
            if (draft.isNew && savedId.isNotBlank()) {
                draft = draft.copy(
                    id = savedId,
                    isNew = false,
                    apiKey = "",
                    removeStoredKey = false,
                )
                val matchedRow = state.rows.firstOrNull { it.id == savedId }
                val matchedPreset = matchedRow?.let { findMatchedPresetForRow(state.rows, it) }
                    ?: ProviderPreset.BUILTIN.firstOrNull { preset ->
                        draft.name.trim().equals(preset.displayName, ignoreCase = true) &&
                            (draft.endpoint.isBlank() || draft.endpoint.lowercase().contains(preset.hostHint)) &&
                            findMatchedRowForPreset(state.rows, preset) == null
                    }
                activePillKey = matchedPreset?.let { "preset:${it.id}" } ?: "row:$savedId"
            } else {
                draft = draft.copy(apiKey = "", removeStoredKey = false)
            }
            val pending = selectAfterSave
            if (pending != null && pending.first == fact.requestId) {
                selectAfterSave = null
                val targetId = pending.second?.ifBlank { savedId } ?: savedId
                if (targetId.isNotBlank()) {
                    onSelect(targetId)
                }
            }
        } else {
            if (selectAfterSave?.first == fact.requestId) {
                selectAfterSave = null
            }
        }
    }

    RouteBackLevel(
        backLevel,
        enabled = editingModelIndex != null,
        onBack = { editingModelIndex = null },
    )

    val currentSavedRow = if (draft.isNew) null else state.rows.firstOrNull { it.id == draft.id }
    val keyStatus = if (draft.isNew) {
        ProviderKeyStatus.NOT_CONFIGURED
    } else {
        currentSavedRow?.keyStatus ?: ProviderKeyStatus.NOT_CONFIGURED
    }
    val hasStoredKey = keyStatus == ProviderKeyStatus.CONFIGURED
    val currentConnectionTest = state.connectionTest?.takeIf {
        it.isNew == draft.isNew && (draft.isNew || it.profileId == draft.id)
    }

    val saveInProgress = saveFact?.isSaving == true
    val fetching = editingCatalog?.isLoading == true
    val testing = currentConnectionTest?.isTesting == true

    val trimmedQuery = modelQuery.trim()
    val effectiveModels = effectiveModelsWithQuery(draft, modelQuery)
    val validationError = validateModels(effectiveModels)
    val canSave = state.canWrite &&
        !state.isUnknown &&
        draft.name.trim().isNotEmpty() &&
        (draft.endpoint.trim().isNotEmpty() || !draft.isNew) &&
        effectiveModels.isNotEmpty() &&
        validationError == null

    val canAddCustomFromQuery = ProviderModelIds.isValid(trimmedQuery) &&
        draft.models.none { it.id.equals(trimmedQuery, ignoreCase = true) }
    // A typed query that is not a model ID: the add row becomes the format hint.
    val queryIsInvalidModelId = trimmedQuery.isNotEmpty() && !ProviderModelIds.isValid(trimmedQuery)

    val filteredModels = if (trimmedQuery.isEmpty()) {
        draft.models
    } else {
        val qLower = trimmedQuery.lowercase()
        draft.models.filter { m ->
            m.id.lowercase().contains(qLower) || (m.name?.lowercase()?.contains(qLower) == true)
        }
    }

    val selectBuiltInPreset: (ProviderPreset) -> Unit = { preset ->
        activePillKey = "preset:${preset.id}"
        saveRequestId = null
        handledSaveRequestId = null
        selectAfterSave = null
        autoSelectNewOnSave = false
        catalogRequestId = null
        appliedCatalogRequestId = null
        editingModelIndex = null
        showConnectionAdvanced = false
        modelQuery = ""
        val existing = findMatchedRowForPreset(state.rows, preset)
        if (existing != null) {
            draft = ProviderDraft.from(existing)
            showModelSearch = false
            onEdit(existing.id)
        } else {
            draft = presetDraft(preset)
            showModelSearch = preset.models.isEmpty()
            onAdd()
        }
    }

    val selectSavedCustomRow: (ProviderRowView) -> Unit = { row ->
        activePillKey = "row:${row.id}"
        draft = ProviderDraft.from(row)
        saveRequestId = null
        handledSaveRequestId = null
        selectAfterSave = null
        autoSelectNewOnSave = false
        catalogRequestId = null
        appliedCatalogRequestId = null
        editingModelIndex = null
        showConnectionAdvanced = false
        showModelSearch = false
        modelQuery = ""
        onEdit(row.id)
    }

    val selectNewCustom: () -> Unit = {
        activePillKey = "preset:${ProviderPreset.CUSTOM.id}"
        draft = presetDraft(ProviderPreset.CUSTOM)
        saveRequestId = null
        handledSaveRequestId = null
        selectAfterSave = null
        autoSelectNewOnSave = false
        catalogRequestId = null
        appliedCatalogRequestId = null
        editingModelIndex = null
        showConnectionAdvanced = false
        showModelSearch = true
        modelQuery = ""
        onAdd()
    }

    val addCustomModel: (String) -> Unit = { id ->
        val clean = id.trim()
        if (clean.isNotEmpty() && draft.models.none { it.id.equals(clean, ignoreCase = true) }) {
            val created = ProviderModelDraft(
                id = clean,
                imageInput = defaultImageInputForModel(clean, draft.endpoint, draft.name),
            )
            draft = draft.copy(
                models = listOf(created) + draft.models,
                model = draft.model.ifBlank { clean },
            )
            modelQuery = ""
        }
    }

    val triggerSave: () -> Unit = {
        val candidate = resolveDraftForSave(draft, modelQuery)
        val reqId = UUID.randomUUID().toString()
        draft = candidate
        modelQuery = ""
        saveRequestId = reqId
        handledSaveRequestId = null
        if (candidate.isNew && (autoSelectNewOnSave || state.selected == null)) {
            selectAfterSave = reqId to null
            autoSelectNewOnSave = false
        }
        onSave(candidate, reqId)
    }

    val setModelAsDefault: (String) -> Unit = { modelId ->
        val nextDraft = draft.copy(model = modelId)
        draft = nextDraft
        if (draft.isNew) {
            autoSelectNewOnSave = true
        } else {
            val savedRow = currentSavedRow
            val unchangedDraft = savedRow != null &&
                savedRow.model == modelId &&
                nextDraft == ProviderDraft.from(savedRow)
            if (unchangedDraft) {
                if (!savedRow.selected) {
                    onSelect(savedRow.id)
                }
            } else {
                val candidate = resolveDraftForSave(nextDraft, modelQuery)
                val reqId = UUID.randomUUID().toString()
                draft = candidate
                modelQuery = ""
                saveRequestId = reqId
                handledSaveRequestId = null
                if (savedRow?.selected != true) {
                    selectAfterSave = reqId to candidate.id
                }
                onSave(candidate, reqId)
            }
        }
    }

    val primaryBuiltInRowIds = ProviderPreset.BUILTIN.mapNotNull { preset ->
        findMatchedRowForPreset(state.rows, preset)?.id
    }.toSet()
    val extraCustomRows = state.rows.filterNot { it.id in primaryBuiltInRowIds }

    SettingsSubPageFrame(
        title = if (embedded) null else pdshLocalize(UiStrings.MODEL_PROVIDER_TITLE),
        embedded = embedded,
        backGlyph = BACK_GLYPH,
        onBack = onBack,
        rootTag = UiPageTags.PROVIDER_ROOT,
        trailing = {
            if (!state.isUnknown) {
                ProviderCircleIconAction(
                    icon = PdshIcon.CHECK,
                    description = pdshLocalize(UiStrings.SAVE),
                    enabled = canSave && !saveInProgress,
                    emphasized = true,
                    onClick = triggerSave,
                    tag = UiPageTags.PROVIDER_EDITOR_SAVE,
                )
            }
        },
        modifier = modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.failure != null) {
                SessionFailureLine(
                    message = state.failure,
                    tag = UiPageTags.PROVIDER_FAILURE,
                    retryLabel = if (onRetry != null) RETRY_GLYPH else null,
                    onRetry = onRetry,
                )
            }
            if (state.isUnknown) {
                EmptyHint(
                    title = UiStrings.PROVIDER_UNKNOWN_STATE,
                    hint = UiStrings.PROVIDER_UNKNOWN_HINT,
                    tag = UiPageTags.PROVIDER_UNKNOWN,
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(UiPageTags.PROVIDER_EDITOR_ROOT)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .navigationBarsPadding()
                        .padding(bottom = HomeMetrics.navButton),
                ) {
                    if (saveInProgress) {
                        ProviderProgressLine(UiStrings.PROVIDER_SAVING)
                    }

                    // Top horizontal provider pill strip (4 built-in + extra saved custom + "+ Custom")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(
                                horizontal = HomeMetrics.chromeInset,
                                vertical = tokens.spacing.jsonStack,
                            ),
                        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                    ) {
                        ProviderPreset.BUILTIN.forEach { preset ->
                            val matchedRow = findMatchedRowForPreset(state.rows, preset)
                            val active = activePillKey == "preset:${preset.id}"
                            ProviderSwitchPill(
                                label = preset.title(english),
                                active = active,
                                isSelectedDefault = matchedRow?.selected == true,
                                tag = "pdsh.provider.preset.${preset.id}",
                                onClick = { selectBuiltInPreset(preset) },
                                contextMenuSurfaceId = "providerPresetPill",
                                contextMenuState = ContextMenuRowState.of(
                                    TokenContextMenuWhen.HAS_SAVED_PROFILE to (matchedRow != null && state.canWrite),
                                ),
                                onDeleteFromMenu = matchedRow?.takeIf { state.canWrite }?.let { row ->
                                    {
                                        pendingDeleteProfileId = row.id
                                        confirmDelete = true
                                    }
                                },
                            )
                        }
                        extraCustomRows.forEach { row ->
                            val label = if (row.nameIsFallback) {
                                pdshLocalize(UiStrings.MODEL_PROVIDER_TITLE)
                            } else {
                                row.name
                            }
                            ProviderSwitchPill(
                                label = label,
                                active = activePillKey == "row:${row.id}",
                                isSelectedDefault = row.selected,
                                tag = UiPageTags.PROVIDER_ROW_PREFIX + row.id,
                                onClick = { selectSavedCustomRow(row) },
                                contextMenuSurfaceId = "providerCustomPill",
                                contextMenuState = ContextMenuRowState.of(
                                    TokenContextMenuWhen.ALWAYS to state.canWrite,
                                ),
                                onDeleteFromMenu = if (state.canWrite) {
                                    {
                                        pendingDeleteProfileId = row.id
                                        confirmDelete = true
                                    }
                                } else null,
                            )
                        }
                        ProviderSwitchPill(
                            label = pdshText("+ 自定义", "+ Custom"),
                            active = activePillKey == "preset:${ProviderPreset.CUSTOM.id}",
                            isSelectedDefault = false,
                            tag = "pdsh.provider.preset.${ProviderPreset.CUSTOM.id}",
                            onClick = selectNewCustom,
                        )
                    }

                    // Section 1: Connection
                    SettingsSectionLabel(
                        title = pdshText("连接信息", "Connection"),
                        indent = HomeMetrics.contentInset,
                    )
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = tokens.spacing.badgeInsetV),
                        ) {
                            ProviderField(
                                label = pdshText("名称", "Name"),
                                value = draft.name,
                                placeholder = pdshText("例如 DeepSeek", "e.g. DeepSeek"),
                                enabled = state.canWrite,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                                onValueChange = { draft = draft.copy(name = it) },
                                tag = PROVIDER_FIELD_TAG_PREFIX + UiStrings.PROVIDER_FIELD_NAME,
                            )
                            ProviderField(
                                label = pdshText("密钥", "API key"),
                                value = draft.apiKey,
                                placeholder = if (hasStoredKey) {
                                    pdshText("已保存，输入以替换", "Saved, enter to replace")
                                } else {
                                    pdshText("粘贴或输入 API 密钥", "Paste or enter API key")
                                },
                                enabled = state.canWrite,
                                secure = true,
                                onValueChange = { draft = draft.copy(apiKey = it, removeStoredKey = false) },
                                tag = PROVIDER_FIELD_TAG_PREFIX + UiStrings.PROVIDER_KEY_FIELD,
                                trailing = {
                                    val pasteDesc = pdshText("粘贴密钥", "Paste API key")
                                    Box(
                                        modifier = Modifier
                                            .size(HomeMetrics.sendButton)
                                            .clip(CircleShape)
                                            .clickable(enabled = state.canWrite, role = Role.Button) {
                                                clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { pasted ->
                                                    draft = draft.copy(apiKey = pasted, removeStoredKey = false)
                                                }
                                            }
                                            .semantics { contentDescription = pasteDesc }
                                            .testTag(UiPageTags.PROVIDER_EDITOR_PASTE),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        PdshIconView(
                                            icon = PdshIcon.CLIPBOARD,
                                            size = HomeMetrics.processIcon,
                                            tint = tokens.colors.textSecondary,
                                            contentDescription = null,
                                        )
                                    }
                                },
                            )
                            val savedHost = currentSavedRow?.endpointLabel
                                ?.removePrefix(UiStrings.PROVIDER_ENDPOINT.substringBefore("%s"))
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                            val endpointPlaceholder = if (!draft.isNew) {
                                if (savedHost != null) {
                                    if (english) {
                                        "Saved ($savedHost), leave blank to keep"
                                    } else {
                                        "已保存（$savedHost），留空保持"
                                    }
                                } else {
                                    pdshText("留空保持原地址", "Leave blank to keep saved URL")
                                }
                            } else {
                                ProviderDraft.DEFAULT_ENDPOINT
                            }
                            ProviderField(
                                label = pdshText("接口地址", "API URL"),
                                value = draft.endpoint,
                                placeholder = endpointPlaceholder,
                                enabled = state.canWrite,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                ),
                                onValueChange = { draft = draft.copy(endpoint = it) },
                                tag = PROVIDER_FIELD_TAG_PREFIX + UiStrings.PROVIDER_API_URL,
                            )

                            // Collapsible "连接与密钥" disclosure
                            com.phonedsh.ui.disclosure.PdshDisclosure(
                                expanded = showConnectionAdvanced,
                                onToggle = { showConnectionAdvanced = !showConnectionAdvanced },
                                tag = PROVIDER_CONNECTION_ADVANCED_TAG + ".disclosure",
                                header = {
                                    com.phonedsh.ui.surface.SettingsRowFrame(
                                        dividerBelow = false,
                                        onClick = { showConnectionAdvanced = !showConnectionAdvanced },
                                        modifier = Modifier.testTag(PROVIDER_CONNECTION_ADVANCED_TAG),
                                    ) {
                                        com.phonedsh.ui.surface.SettingsRowLabel(
                                            text = pdshText("连接与密钥", "Connection & key"),
                                            modifier = Modifier.weight(1f),
                                        )
                                        PdshIconView(
                                            icon = if (showConnectionAdvanced) PdshIcon.CHEVRON_UP else PdshIcon.CHEVRON_DOWN,
                                            size = HomeMetrics.processIcon,
                                            tint = tokens.colors.textPlaceholder,
                                            contentDescription = null,
                                        )
                                    }
                                },
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = HomeMetrics.chromeInset,
                                            end = HomeMetrics.chromeInset,
                                            bottom = tokens.spacing.cardInset,
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
                                ) {
                                    val statusColor = when (keyStatus) {
                                        ProviderKeyStatus.CONFIGURED -> tokens.colors.success
                                        ProviderKeyStatus.NOT_CONFIGURED -> tokens.colors.pageWarning
                                        ProviderKeyStatus.INVALID, ProviderKeyStatus.UNKNOWN -> tokens.colors.danger
                                    }
                                    val statusIcon = when (keyStatus) {
                                        ProviderKeyStatus.CONFIGURED, ProviderKeyStatus.NOT_CONFIGURED -> PdshIcon.KEY
                                        ProviderKeyStatus.INVALID, ProviderKeyStatus.UNKNOWN -> PdshIcon.WARNING
                                    }
                                    val keySummary = when (keyStatus) {
                                        ProviderKeyStatus.CONFIGURED -> currentSavedRow?.keySuffixLabel?.let { suffix ->
                                            if (english) "Saved ($suffix)" else "已保存（$suffix）"
                                        } ?: pdshLocalize(UiStrings.PROVIDER_KEY_SAVED_LINE)
                                        ProviderKeyStatus.NOT_CONFIGURED -> pdshText("未填密钥", "No key saved")
                                        ProviderKeyStatus.INVALID, ProviderKeyStatus.UNKNOWN ->
                                            pdshText("读不到密钥", "Key unreadable")
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                                        modifier = Modifier.testTag(UiPageTags.PROVIDER_EDITOR_KEY_STATE),
                                    ) {
                                        PdshIconView(
                                            icon = statusIcon,
                                            size = HomeMetrics.processIcon,
                                            tint = statusColor,
                                            contentDescription = null,
                                        )
                                        BasicText(
                                            text = keySummary,
                                            style = type.secondary.copy(color = statusColor),
                                        )
                                    }

                                    if (hasStoredKey) {
                                        com.phonedsh.ui.surface.SettingsRowFrame(
                                            dividerBelow = false,
                                            role = Role.Switch,
                                            enabled = state.canWrite,
                                            onClick = {
                                                val next = !draft.removeStoredKey
                                                draft = draft.copy(
                                                    removeStoredKey = next,
                                                    apiKey = if (next) "" else draft.apiKey,
                                                )
                                            },
                                            modifier = Modifier.testTag(PROVIDER_DELETE_KEY_TOGGLE_TAG),
                                        ) {
                                            com.phonedsh.ui.surface.SettingsRowLabel(
                                                text = pdshLocalize(UiStrings.PROVIDER_DELETE_SAVED_KEY),
                                                enabled = state.canWrite,
                                                modifier = Modifier.weight(1f),
                                            )
                                            SettingsSwitch(checked = draft.removeStoredKey, enabled = state.canWrite)
                                        }
                                    }

                                    if (testing) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                                                .testTag(UiPageTags.PROVIDER_EDITOR_TEST),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
                                        ) {
                                            PdshIconView(
                                                icon = PdshIcon.BOLT,
                                                size = HomeMetrics.processIcon,
                                                tint = tokens.colors.tertiary,
                                                contentDescription = null,
                                            )
                                            BasicText(
                                                text = pdshLocalize(UiStrings.PROVIDER_TESTING),
                                                style = settingsLabelStyle().copy(color = tokens.colors.tertiary),
                                                modifier = Modifier.weight(1f),
                                            )
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(HomeMetrics.processIcon),
                                                color = tokens.colors.textSecondary,
                                                strokeWidth = tokens.stroke.hairline,
                                            )
                                        }
                                    } else {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                                                .clickable(
                                                    enabled = canSave,
                                                    role = Role.Button,
                                                ) {
                                                    onTest(resolveDraftForSave(draft, modelQuery))
                                                }
                                                .testTag(UiPageTags.PROVIDER_EDITOR_TEST),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
                                        ) {
                                            PdshIconView(
                                                icon = PdshIcon.BOLT,
                                                size = HomeMetrics.processIcon,
                                                tint = if (canSave) tokens.colors.textPrimary else tokens.colors.tertiary,
                                                contentDescription = null,
                                            )
                                            BasicText(
                                                text = pdshLocalize(UiStrings.PROVIDER_TEST_CONNECTION),
                                                style = settingsLabelStyle().copy(
                                                    color = if (canSave) tokens.colors.textPrimary else tokens.colors.tertiary,
                                                ),
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }

                                    currentConnectionTest?.message?.let { message ->
                                        BasicText(
                                            text = pdshLocalize(message),
                                            style = settingsFootnoteStyle().copy(
                                                color = if (currentConnectionTest.succeeded == true) {
                                                    tokens.colors.textPlaceholder
                                                } else {
                                                    tokens.colors.danger
                                                },
                                            ),
                                            modifier = Modifier.testTag(PROVIDER_TEST_RESULT_TAG),
                                        )
                                    }

                                    if (!draft.isNew && state.canWrite) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                                                .clickable(role = Role.Button) {
                                        pendingDeleteProfileId = draft.id
                                        confirmDelete = true
                                    }
                                                .testTag(PROVIDER_CONNECTION_DELETE_TAG),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
                                        ) {
                                            BasicText(
                                                text = pdshText("删除此服务", "Delete Provider"),
                                                style = settingsLabelStyle().copy(
                                                    fontWeight = FontWeight.Medium,
                                                    color = tokens.colors.danger,
                                                ),
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Section 2: Models (header with Fetch + Add, inline "设为默认" / "✓ 默认", tap for Sheet)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = HomeMetrics.contentInset,
                                end = HomeMetrics.contentInset,
                                top = HomeMetrics.blockGap,
                                bottom = HomeMetrics.disclosureGap,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModelsSectionHeader(title = pdshText("模型", "Models"))
                        Spacer(modifier = Modifier.weight(1f))
                        val fetchEnabled = state.canWrite && !fetching && !testing &&
                            (draft.endpoint.isNotBlank() || !draft.isNew)
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = fetchEnabled, role = Role.Button) {
                                    val reqId = UUID.randomUUID().toString()
                                    catalogRequestId = reqId
                                    appliedCatalogRequestId = null
                                    onGetModels(draft, reqId)
                                }
                                .testTag(UiPageTags.PROVIDER_EDITOR_FETCH)
                                .padding(
                                    horizontal = tokens.spacing.badgeInsetH,
                                    vertical = tokens.spacing.badgeInsetV,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.copyGap),
                        ) {
                            if (fetching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(tokens.geometry.statusDotDiameter),
                                    color = tokens.colors.textSecondary,
                                    strokeWidth = tokens.stroke.hairline,
                                )
                            } else {
                                PdshIconView(
                                    icon = PdshIcon.REFRESH,
                                    size = HomeMetrics.processIcon,
                                    tint = if (fetchEnabled) tokens.colors.textSecondary else tokens.colors.tertiary,
                                    contentDescription = null,
                                )
                            }
                            BasicText(
                                text = pdshText("拉取", "Fetch"),
                                style = settingsFootnoteStyle().copy(
                                    fontWeight = FontWeight.Medium,
                                    color = if (fetchEnabled) tokens.colors.textSecondary else tokens.colors.tertiary,
                                ),
                            )
                        }
                        Spacer(modifier = Modifier.width(tokens.spacing.iconText))
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = state.canWrite, role = Role.Button) {
                                    showModelSearch = true
                                }
                                .testTag(UiPageTags.PROVIDER_EDITOR_ADD_MODEL)
                                .padding(
                                    horizontal = tokens.spacing.badgeInsetH,
                                    vertical = tokens.spacing.badgeInsetV,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.copyGap),
                        ) {
                            PdshIconView(
                                icon = PdshIcon.PLUS,
                                size = HomeMetrics.processIcon,
                                tint = if (state.canWrite) tokens.colors.textPrimary else tokens.colors.tertiary,
                                contentDescription = null,
                            )
                            BasicText(
                                text = pdshText("添加", "Add"),
                                style = settingsFootnoteStyle().copy(
                                    fontWeight = FontWeight.Medium,
                                    color = if (state.canWrite) tokens.colors.textPrimary else tokens.colors.tertiary,
                                ),
                            )
                        }
                    }

                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = tokens.spacing.badgeInsetV),
                        ) {
                            if (draft.models.size > 5 || showModelSearch) {
                                ProviderSearchFieldRow(
                                    query = modelQuery,
                                    placeholder = pdshText("搜索或输入模型 ID", "Search or enter model ID"),
                                    onQueryChange = { modelQuery = it },
                                    onDone = { if (canAddCustomFromQuery) addCustomModel(trimmedQuery) },
                                    tag = PROVIDER_MODEL_SEARCH_TAG,
                                )
                            }

                            if (canAddCustomFromQuery) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
                                        .clickable(role = Role.Button) { addCustomModel(trimmedQuery) }
                                        .testTag(PROVIDER_MODEL_ADD_CUSTOM_TAG)
                                        .padding(
                                            horizontal = HomeMetrics.chromeInset,
                                            vertical = tokens.spacing.jsonStack,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(HomeMetrics.navIcon)
                                            .clip(CircleShape)
                                            .background(tokens.colors.primaryButton),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        PdshIconView(
                                            icon = PdshIcon.PLUS,
                                            size = HomeMetrics.processIcon,
                                            tint = tokens.colors.primaryButtonInk,
                                            contentDescription = null,
                                        )
                                    }
                                    BasicText(
                                        text = pdshText("添加自定义模型「$trimmedQuery」", "Add custom model “$trimmedQuery”"),
                                        style = settingsLabelStyle().copy(
                                            fontWeight = FontWeight.Medium,
                                            color = tokens.colors.textPrimary,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            if (queryIsInvalidModelId) {
                                BasicText(
                                    text = pdshText(
                                        "模型 ID 只能包含字母、数字和 . _ - : / @ +",
                                        "Model IDs may only contain letters, digits and . _ - : / @ +",
                                    ),
                                    style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(PROVIDER_MODEL_ID_HINT_TAG)
                                        .padding(
                                            horizontal = HomeMetrics.chromeInset,
                                            vertical = tokens.spacing.jsonStack,
                                        ),
                                )
                            }

                            if (filteredModels.isEmpty() && !canAddCustomFromQuery) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            horizontal = HomeMetrics.chromeInset,
                                            vertical = HomeMetrics.blockGap,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = pdshText("还没有模型，点右上角「拉取」或「添加」", "No models yet — tap Fetch or Add"),
                                        style = settingsFootnoteStyle().copy(color = tokens.colors.textPlaceholder),
                                    )
                                }
                            } else {
                                filteredModels.forEach { item ->
                                    val indexInDraft = draft.models.indexOfFirst { it.id == item.id }
                                    val summary = modelCapabilitySummary(item, english)
                                    val isActiveDefault = if (!draft.isNew) {
                                        currentSavedRow?.selected == true && draft.model == item.id
                                    } else {
                                        draft.model == item.id
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                            .padding(
                                                horizontal = HomeMetrics.chromeInset,
                                                vertical = tokens.spacing.jsonStack,
                                            ),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clickable(enabled = state.canWrite, role = Role.Button) {
                                                    if (indexInDraft >= 0) editingModelIndex = indexInDraft
                                                }
                                                .testTag("pdsh.provider.model.row.${item.id}"),
                                            verticalArrangement = Arrangement.spacedBy(tokens.spacing.copyGap),
                                        ) {
                                            BasicText(
                                                text = item.id,
                                                style = settingsLabelStyle().copy(
                                                    fontWeight = if (isActiveDefault) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = tokens.colors.textPrimary,
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (summary.isNotEmpty()) {
                                                BasicText(
                                                    text = summary,
                                                    style = settingsFootnoteStyle().copy(
                                                        color = tokens.colors.textPlaceholder,
                                                    ),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }

                                        if (isActiveDefault) {
                                            Row(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(tokens.colors.userBubble)
                                                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                                                    .testTag("pdsh.provider.model.default.active.${item.id}")
                                                    .padding(
                                                        horizontal = tokens.spacing.jsonStack,
                                                        vertical = tokens.spacing.badgeInsetV,
                                                    ),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(tokens.spacing.copyGap),
                                            ) {
                                                PdshIconView(
                                                    icon = PdshIcon.CHECK,
                                                    size = HomeMetrics.processIcon,
                                                    tint = tokens.colors.success,
                                                    contentDescription = null,
                                                )
                                                BasicText(
                                                    text = pdshText("默认", "Default"),
                                                    style = settingsFootnoteStyle().copy(
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = tokens.colors.textPrimary,
                                                    ),
                                                    maxLines = 1,
                                                )
                                            }
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(tokens.colors.userBubble)
                                                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                                                    .clickable(
                                                        enabled = state.canWrite && !saveInProgress,
                                                        role = Role.Button,
                                                    ) {
                                                        setModelAsDefault(item.id)
                                                    }
                                                    .testTag("pdsh.provider.model.default.${item.id}")
                                                    .padding(
                                                        horizontal = tokens.spacing.jsonStack,
                                                        vertical = tokens.spacing.badgeInsetV,
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                BasicText(
                                                    text = pdshText("设为默认", "Set default"),
                                                    style = settingsFootnoteStyle().copy(
                                                        fontWeight = FontWeight.Medium,
                                                        color = if (state.canWrite && !saveInProgress) {
                                                            tokens.colors.textPrimary
                                                        } else {
                                                            tokens.colors.tertiary
                                                        },
                                                    ),
                                                    maxLines = 1,
                                                )
                                            }
                                        }

                                        SettingsChevron(tint = tokens.colors.iconMuted)
                                    }
                                }
                            }
                        }
                    }

                    editingCatalog?.message?.let { message ->
                        ProviderFooterLine(text = message)
                    }

                    saveFact?.message?.let { message ->
                        BasicText(
                            text = pdshLocalize(message),
                            style = settingsFootnoteStyle().copy(
                                color = if (saveFact.succeeded == true) tokens.colors.secondary else tokens.colors.danger,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(PROVIDER_SAVE_RESULT_TAG)
                                .padding(
                                    horizontal = tokens.geometry.pageOuterMarginH,
                                    vertical = HomeMetrics.disclosureGap,
                                ),
                        )
                    }

                    // Start Local Engine CTA (only while engine is not started)
                    if (state.canStartEngine) {
                        Spacer(modifier = Modifier.height(HomeMetrics.blockGap))
                        HomePrimaryAction(
                            label = pdshLocalize(UiStrings.PROVIDER_START_ENGINE),
                            onClick = onStartEngine,
                            modifier = Modifier.padding(horizontal = tokens.geometry.pageOuterMarginH),
                        )
                    }

                    // Bottom delete provider button (all saved providers, even when key is unreadable)
                    if (!draft.isNew && state.canWrite) {
                        SettingsGroupCard(modifier = Modifier.padding(top = HomeMetrics.blockGap)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                    .clickable(role = Role.Button) {
                                        pendingDeleteProfileId = draft.id
                                        confirmDelete = true
                                    }
                                    .testTag(PROVIDER_EDITOR_DELETE_TAG)
                                    .padding(
                                        horizontal = HomeMetrics.chromeInset,
                                        vertical = tokens.spacing.cardInset,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = pdshText("删除服务", "Delete Provider"),
                                    style = settingsLabelStyle().copy(
                                        fontWeight = FontWeight.Medium,
                                        color = tokens.colors.danger,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Per-model capability editor sheet (Vision toggle + Reasoning effort + Delete model)
    val modelIndex = editingModelIndex
    if (modelIndex != null && modelIndex in draft.models.indices) {
        val currentModel = draft.models[modelIndex]
        val isLegacySingleDeepSeekChat = draft.models.size == 1 &&
            currentModel.id.trim().equals("deepseek-chat", ignoreCase = true) &&
            (activePillKey == "preset:${ProviderPreset.DEEPSEEK.id}" ||
                draft.name.trim().equals(ProviderPreset.DEEPSEEK.displayName, ignoreCase = true))
        ModelDefinitionEditorSheet(
            model = currentModel,
            canDelete = draft.models.size > 1 || isLegacySingleDeepSeekChat,
            onDismiss = { editingModelIndex = null },
            onUpdateModel = { updated ->
                val next = draft.models.toMutableList().also { it[modelIndex] = updated }
                draft = draft.copy(models = next)
            },
            onDeleteModel = {
                val updatedDraft = when {
                    draft.models.size > 1 -> {
                        val remaining = draft.models.filterIndexed { i, _ -> i != modelIndex }
                        val nextSelected = if (draft.model == currentModel.id) {
                            remaining.firstOrNull()?.id.orEmpty()
                        } else {
                            draft.model
                        }
                        draft.copy(models = remaining, model = nextSelected)
                    }
                    isLegacySingleDeepSeekChat -> {
                        val resetModels = ProviderPreset.DEEPSEEK.models.map { id ->
                            ProviderModelDraft(
                                id = id,
                                imageInput = defaultImageInputForModel(
                                    id,
                                    ProviderPreset.DEEPSEEK.baseURL,
                                    ProviderPreset.DEEPSEEK.displayName,
                                ),
                            )
                        }
                        draft.copy(
                            models = resetModels,
                            model = resetModels.first().id,
                        )
                    }
                    else -> null
                }
                if (updatedDraft != null) {
                    draft = updatedDraft
                    editingModelIndex = null
                    if (!updatedDraft.isNew && state.canWrite) {
                        val candidate = resolveDraftForSave(updatedDraft, modelQuery)
                        val reqId = UUID.randomUUID().toString()
                        draft = candidate
                        saveRequestId = reqId
                        handledSaveRequestId = null
                        onSave(candidate, reqId)
                    }
                }
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = {
                confirmDelete = false
                pendingDeleteProfileId = null
            },
            title = { Text(pdshLocalize(UiStrings.PROVIDER_DELETE_CONFIRM_TITLE)) },
            text = { Text(pdshLocalize(UiStrings.PROVIDER_DELETE_CONFIRM_TEXT)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        val deletedId = pendingDeleteProfileId ?: draft.id
                        pendingDeleteProfileId = null
                        onDelete(deletedId)
                        if (draft.id == deletedId) {
                            val remainingRows = state.rows.filterNot { it.id == deletedId }
                            val fallbackRow = remainingRows.firstOrNull { it.selected } ?: remainingRows.firstOrNull()
                            if (fallbackRow != null) {
                                draft = ProviderDraft.from(fallbackRow)
                                activePillKey = findMatchedPresetForRow(remainingRows, fallbackRow)?.let { "preset:${it.id}" }
                                    ?: "row:${fallbackRow.id}"
                            } else {
                                val firstPreset = ProviderPreset.BUILTIN.first()
                                draft = presetDraft(firstPreset)
                                activePillKey = "preset:${firstPreset.id}"
                            }
                            saveRequestId = null
                            handledSaveRequestId = null
                            selectAfterSave = null
                        }
                    },
                ) {
                    Text(pdshText("删除", "Delete"))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        pendingDeleteProfileId = null
                    },
                ) {
                    Text(pdshLocalize(UiStrings.CANCEL))
                }
            },
            containerColor = dialogPalette.container,
            textContentColor = dialogPalette.content,
        )
    }
}

@Composable
private fun ModelsSectionHeader(title: String) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = title,
        style = settingsFootnoteStyle().copy(
            fontWeight = FontWeight.Medium,
            color = tokens.colors.textSecondary,
        ),
    )
}

// ---------------------------------------------------------------------------
// Per-model capability sheet (Vision & Reasoning Effort)
// ---------------------------------------------------------------------------

@Composable
private fun ModelDefinitionEditorSheet(
    model: ProviderModelDraft,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onUpdateModel: (ProviderModelDraft) -> Unit,
    onDeleteModel: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val english = pdshIsEnglish()
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val maxHeight = (screenHeight - statusBar - HomeMetrics.composerOpenMinHeight)
        .coerceAtLeast(HomeMetrics.composerOpenMinHeight)

    PdshSheet(
        pageId = "modelProvider",
        chrome = SheetChrome.HomeSheet,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .background(tokens.colors.page)
                .navigationBarsPadding()
                .padding(bottom = HomeMetrics.blockGap),
        ) {
            SettingsNavBar(
                title = model.id,
                modifier = Modifier
                    .consumeWindowInsets(WindowInsets.statusBars)
                    .heightIn(min = HomeMetrics.navButton),
                trailing = {
                    ProviderCircleIconAction(
                        icon = PdshIcon.CHECK,
                        description = pdshText("完成", "Done"),
                        enabled = true,
                        emphasized = true,
                        onClick = onDismiss,
                        tag = PROVIDER_MODEL_SHEET_DONE_TAG,
                    )
                },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(top = tokens.spacing.cardInset),
                verticalArrangement = Arrangement.spacedBy(HomeMetrics.paragraphGap),
            ) {
                SettingsGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = tokens.spacing.badgeInsetV),
                    ) {
                        // Image input (Vision) toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = HomeMetrics.homePrimaryButtonHeight)
                                .clickable(role = Role.Switch) {
                                    onUpdateModel(model.copy(imageInput = !model.imageInput))
                                }
                                .testTag(PROVIDER_MODEL_VISION_TOGGLE_TAG)
                                .padding(
                                    horizontal = HomeMetrics.chromeInset,
                                    vertical = tokens.spacing.jsonStack,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = pdshText("图片输入（识图）", "Image input (Vision)"),
                                style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
                                modifier = Modifier.weight(1f),
                            )
                            SettingsSwitch(checked = model.imageInput)
                        }

                        // Reasoning effort chips
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = HomeMetrics.chromeInset,
                                    vertical = tokens.spacing.cardInset,
                                ),
                            verticalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
                        ) {
                            BasicText(
                                text = pdshText("推理强度", "Reasoning effort"),
                                style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
                            )
                            val efforts = listOf("", "off", "low", "high", "max")
                            val selectedEffort = model.reasoningEffort.orEmpty().lowercase()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                            ) {
                                efforts.forEach { effort ->
                                    val active = selectedEffort == effort
                                    val label = if (effort.isEmpty()) {
                                        pdshText("默认", "Default")
                                    } else {
                                        providerEffortLabel(effort, english)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .height(SettingsMetrics.segmentedHeight)
                                            .clip(CircleShape)
                                            .background(
                                                if (active) tokens.colors.primaryButton
                                                else tokens.colors.userBubble,
                                            )
                                            .then(
                                                if (!active) {
                                                    Modifier.border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            .clickable(role = Role.Button) {
                                                onUpdateModel(
                                                    model.copy(reasoningEffort = effort.ifEmpty { null }),
                                                )
                                            }
                                            .testTag("pdsh.provider.model.effort.${effort.ifEmpty { "default" }}")
                                            .padding(horizontal = tokens.spacing.cardInset),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = label,
                                            style = settingsFootnoteStyle().copy(
                                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (active) {
                                                    tokens.colors.primaryButtonInk
                                                } else {
                                                    tokens.colors.textPrimary
                                                },
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (canDelete) {
                    SettingsGroupCard {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                .clickable(role = Role.Button, onClick = onDeleteModel)
                                .testTag(PROVIDER_MODEL_SHEET_DELETE_TAG)
                                .padding(
                                    horizontal = HomeMetrics.chromeInset,
                                    vertical = tokens.spacing.cardInset,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = pdshText("删除此模型", "Delete Model"),
                                style = settingsLabelStyle().copy(
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.danger,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Reusable UI building blocks (zero bare dp/sp literals)
// ---------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProviderSwitchPill(
    label: String,
    active: Boolean,
    isSelectedDefault: Boolean,
    tag: String,
    onClick: () -> Unit,
    contextMenuSurfaceId: String? = null,
    contextMenuState: ContextMenuRowState = ContextMenuRowState.unconditional,
    onDeleteFromMenu: (() -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    @Composable
    fun renderPillBody(pillModifier: Modifier) {
        Row(
            modifier = pillModifier
                .height(SettingsMetrics.segmentedHeight)
                .clip(CircleShape)
                .background(if (active) tokens.colors.primaryButton else tokens.colors.userBubble)
                .then(
                    if (!active) {
                        Modifier.border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = tokens.spacing.cardInset),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
        ) {
            if (isSelectedDefault) {
                Box(
                    modifier = Modifier
                        .size(tokens.geometry.summaryDotDiameter)
                        .clip(CircleShape)
                        .background(tokens.colors.success),
                )
            }
            BasicText(
                text = label,
                style = settingsFootnoteStyle().copy(
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (active) tokens.colors.primaryButtonInk else tokens.colors.textPrimary,
                ),
                maxLines = 1,
            )
        }
    }

    renderPillBody(
        Modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(tag),
    )
}

@Composable
private fun ProviderCircleIconAction(
    // The accessible name leads, like the other page-layer button wrappers, so the
    // P09 page-structure gate reads 保存 / 完成 as the iOS toolbar actions.
    description: String,
    icon: PdshIcon,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    tag: String? = null,
) {
    val tokens = LocalUiTokens.current
    val bg = when {
        emphasized && enabled -> tokens.colors.primaryButton
        emphasized -> tokens.colors.userBubble
        else -> tokens.colors.surface
    }
    val tint = when {
        emphasized && enabled -> tokens.colors.primaryButtonInk
        emphasized -> tokens.colors.iconMuted
        enabled -> tokens.colors.textPrimary
        else -> tokens.colors.tertiary
    }
    Box(
        modifier = modifier
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .size(HomeMetrics.sendButton)
            .clip(CircleShape)
            .background(bg)
            .then(
                if (!emphasized || !enabled) {
                    Modifier.border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = icon,
            size = HomeMetrics.processIcon,
            tint = tint,
            contentDescription = null,
        )
    }
}

@Composable
private fun ProviderSearchFieldRow(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    onDone: (() -> Unit)? = null,
    tag: String? = null,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
            .padding(
                horizontal = HomeMetrics.chromeInset,
                vertical = tokens.spacing.jsonStack,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
    ) {
        PdshIconView(
            icon = PdshIcon.SEARCH,
            size = HomeMetrics.processIcon,
            tint = tokens.colors.textPlaceholder,
            contentDescription = null,
        )
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = if (onDone != null) ImeAction.Done else ImeAction.Search,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
            textStyle = settingsValueStyle().copy(color = tokens.colors.textPrimary),
            cursorBrush = SolidColor(tokens.colors.textPrimary),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        BasicText(
                            text = placeholder,
                            style = settingsValueStyle().copy(color = tokens.colors.textPlaceholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
            modifier = Modifier
                .weight(1f)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        )
        if (query.isNotEmpty()) {
            val clearDesc = pdshText("清空搜索", "Clear search")
            Box(
                modifier = Modifier
                    .size(HomeMetrics.tabIcon)
                    .clip(CircleShape)
                    .background(tokens.colors.userBubble)
                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                    .clickable(role = Role.Button) { onQueryChange("") }
                    .semantics { contentDescription = clearDesc },
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.CLOSE,
                    size = HomeMetrics.processIcon,
                    tint = tokens.colors.textSecondary,
                    contentDescription = null,
                )
            }
        }
    }
}

@Composable
private fun ProviderField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    secure: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    tag: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = HomeMetrics.homePrimaryButtonHeight)
            .padding(horizontal = tokens.geometry.pageOuterMarginH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
    ) {
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
            modifier = Modifier.widthIn(min = HomeMetrics.navPillWidth),
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = if (secure) {
                KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                )
            } else {
                keyboardOptions
            },
            visualTransformation = if (secure) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            textStyle = settingsValueStyle().copy(
                color = if (enabled) tokens.colors.textPrimary else tokens.colors.tertiary,
            ),
            cursorBrush = SolidColor(tokens.colors.textPrimary),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        BasicText(
                            text = placeholder,
                            style = settingsValueStyle().copy(color = tokens.colors.textPlaceholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    field()
                }
            },
            modifier = Modifier
                .weight(1f)
                .then(if (secure) Modifier.semantics { password() } else Modifier)
                .testTag(tag ?: (PROVIDER_FIELD_TAG_PREFIX + label)),
        )
        trailing?.invoke()
    }
}

@Composable
private fun ProviderFooterLine(text: String, restartNotice: Boolean = false) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = pdshLocalize(text),
        style = settingsFootnoteStyle().copy(
            color = if (restartNotice) tokens.colors.pageWarning else tokens.colors.secondary,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = tokens.geometry.pageOuterMarginH,
                vertical = tokens.spacing.badgeInsetV,
            ),
    )
}

@Composable
private fun ProviderProgressLine(label: String) {
    val tokens = LocalUiTokens.current
    val localized = pdshLocalize(label)
    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = tokens.geometry.pageRowMinHeight)
            .padding(horizontal = tokens.geometry.pageOuterMarginH)
            .semantics { contentDescription = localized },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(tokens.geometry.statusDotDiameter),
            color = tokens.colors.accent,
            strokeWidth = tokens.stroke.hairline,
        )
        BasicText(localized, style = settingsLabelStyle().copy(color = tokens.colors.accent))
    }
}

private fun modelCapabilitySummary(model: ProviderModelDraft, english: Boolean): String {
    val parts = mutableListOf<String>()
    if (model.imageInput) {
        parts.add(if (english) "Vision" else "识图")
    }
    val effort = model.reasoningEffort?.trim().orEmpty()
    if (effort.isNotEmpty()) {
        val label = providerEffortLabel(effort, english)
        if (label.isNotEmpty()) {
            parts.add(if (english) "Effort $label" else "推理 $label")
        }
    }
    return parts.joinToString(" · ")
}

private fun providerEffortLabel(raw: String, english: Boolean = false): String = when (raw.lowercase()) {
    "off", "none", "minimal" -> if (english) "Off" else UiStrings.PROVIDER_EFFORT_OFF
    "low" -> if (english) "Low" else UiStrings.PROVIDER_EFFORT_LOW
    "medium", "mid" -> if (english) "Medium" else "中"
    "high" -> if (english) "High" else UiStrings.PROVIDER_EFFORT_HIGH
    "max", "maximum" -> if (english) "Max" else UiStrings.PROVIDER_EFFORT_MAX
    else -> raw
}

/** Hot-apply hints retained for ScreenState compatibility. */
internal const val PROVIDER_APPLY_HINT_STOPPED: String = "保存或切换配置后，启动本地引擎即可生效。"
internal const val PROVIDER_APPLY_HINT_RUNNING: String =
    "保存或切换配置后会自动应用；若当前有对话运行，将在本轮结束后生效。"
internal const val PROVIDER_PROTOCOL_ANTHROPIC_RUNTIME_HINT: String =
    "当前运行时统一使用 Anthropic Messages 协议（请求 /v1/messages，密钥走 x-api-key）；请填写兼容 Anthropic Messages 的接口地址。"

private const val KEY_SUFFIX_LENGTH: Int = 4
private const val KEY_MASK_MIN_LENGTH: Int = 8
private val HOST_PATTERN: Regex = Regex("""^[A-Za-z0-9](?:[A-Za-z0-9.\-]*[A-Za-z0-9])?(?::\d{1,5})?$""")

private const val RETRY_GLYPH: String = "↻"
internal const val PROVIDER_CONNECTION_ADVANCED_TAG: String = "pdsh.provider.connection-advanced"
internal const val PROVIDER_CONNECTION_DELETE_TAG: String = "pdsh.provider.connection-delete"
internal const val PROVIDER_DELETE_KEY_TOGGLE_TAG: String = "pdsh.provider.delete-key"
internal const val PROVIDER_MODEL_SEARCH_TAG: String = "pdsh.provider.model.search"
internal const val PROVIDER_MODEL_ADD_CUSTOM_TAG: String = "pdsh.provider.model.add-custom"
internal const val PROVIDER_EDITOR_DELETE_TAG: String = "pdsh.provider.editor.delete"
internal const val PROVIDER_MODEL_VISION_TOGGLE_TAG: String = "pdsh.provider.model.vision-toggle"
internal const val PROVIDER_MODEL_SHEET_DONE_TAG: String = "pdsh.provider.model.sheet.done"
internal const val PROVIDER_MODEL_SHEET_DELETE_TAG: String = "pdsh.provider.model.sheet.delete"
private const val PROVIDER_TEST_RESULT_TAG: String = "pdsh.provider.test-result"
private const val PROVIDER_SAVE_RESULT_TAG: String = "pdsh.provider.save-result"
internal const val PROVIDER_MODEL_ID_HINT_TAG: String = "pdsh.provider.model-id-hint"

/**
 * Custom model IDs accepted from the search field: 1..128 characters of
 * `[A-Za-z0-9._:/@+-]` (covers vendor/model, model:tag and Vertex `model@date`
 * IDs). Mirrors `ProviderModelID.isValid` in `ModelProviderSettingsPage.swift`.
 */
internal object ProviderModelIds {
    const val MAX_LENGTH: Int = 128
    private val ALLOWED = Regex("[A-Za-z0-9._:/@+\\-]+")

    fun isValid(id: String): Boolean = id.isNotEmpty() && id.length <= MAX_LENGTH && ALLOWED.matches(id)
}
private const val PROVIDER_FIELD_TAG_PREFIX: String = "pdsh.provider.field."

/** Token inventory pinned by `PageTokenReferenceTest`. */
internal object ModelProviderSettingsPageTokens {
    val refs: List<String> = listOf(
        UiTokenNames.COLORS_ACCENT,
        UiTokenNames.COLORS_BORDER_LIST,
        UiTokenNames.COLORS_DANGER,
        UiTokenNames.COLORS_ICON_MUTED,
        UiTokenNames.COLORS_PAGE,
        UiTokenNames.COLORS_PAGE_WARNING,
        UiTokenNames.COLORS_PRIMARY,
        UiTokenNames.COLORS_PRIMARY_BUTTON,
        UiTokenNames.COLORS_PRIMARY_BUTTON_INK,
        UiTokenNames.COLORS_SECONDARY,
        UiTokenNames.COLORS_SESSION_SUCCESS,
        UiTokenNames.COLORS_SURFACE,
        UiTokenNames.COLORS_TERTIARY,
        UiTokenNames.COLORS_TEXT_PLACEHOLDER,
        UiTokenNames.COLORS_TEXT_PRIMARY,
        UiTokenNames.COLORS_TEXT_SECONDARY,
        UiTokenNames.COLORS_USER_BUBBLE,
        UiTokenNames.TYPOGRAPHY_BODY,
        UiTokenNames.TYPOGRAPHY_SECONDARY,
        UiTokenNames.SPACING_BADGE_INSET_H,
        UiTokenNames.SPACING_BADGE_INSET_V,
        UiTokenNames.SPACING_CARD_INSET,
        UiTokenNames.SPACING_COPY_GAP,
        UiTokenNames.SPACING_ICON_TEXT,
        UiTokenNames.SPACING_JSON_STACK,
        UiTokenNames.GEOMETRY_PAGE_OUTER_MARGIN_H,
        UiTokenNames.GEOMETRY_PAGE_ROW_MIN_HEIGHT,
        UiTokenNames.GEOMETRY_STATUS_DOT_DIAMETER,
        UiTokenNames.GEOMETRY_SUMMARY_DOT_DIAMETER,
        UiTokenNames.STROKE_HAIRLINE,
    )
}
