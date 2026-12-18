// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the 语音识别, 语音合成 and UI 操作 tabs of 模型服务 (iOS parity:
// VoiceServiceSettings.swift + VisionSettingsPage.swift). The user's own keys for
// speech recognition, speech synthesis and visual UI control sit next to the chat-model
// keys, so every capability key is on one page.
// The page never writes: it hands each save/test to the host as a PdshHostAction
// and redraws from the facts the host re-reads.

package com.phonedsh.ui.page

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.SettingsFootnoteRow
import com.phonedsh.ui.surface.SettingsFormRow
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.theme.LocalUiTokens

/** The four tabs of 模型服务 (matching iOS ModelServiceKind: 对话 / 语音识别 / 语音合成 / UI 操作). */
public enum class ModelServiceKind(public val zh: String, public val en: String) {
    CHAT("对话", "Chat"),
    ASR("语音识别", "Speech in"),
    TTS("语音合成", "Speech out"),
    UI_ACTION("UI 操作", "UI actions"),
}

/** The transcription service meeting recording uses (no key material, only presence). */
public data class VoiceAsrFacts(
    public val baseUrl: String = "",
    public val model: String = "whisper-1",
    public val language: String = "zh",
    public val hasKey: Boolean = false,
)

/** Tono cloud (`custom = false`) or the user's OpenAI-compatible `/audio/speech`. */
public data class VoiceTtsFacts(
    public val custom: Boolean = false,
    public val baseUrl: String = DEFAULT_BASE_URL,
    public val model: String = DEFAULT_MODEL,
    public val voice: String = DEFAULT_VOICE,
    public val hasKey: Boolean = false,
) {
    public companion object {
        public const val DEFAULT_BASE_URL: String = "https://api.openai.com/v1"
        public const val DEFAULT_MODEL: String = "gpt-4o-mini-tts"
        public const val DEFAULT_VOICE: String = "alloy"
    }
}

/**
 * The screenshot-reading vision model + Android AccessibilityService status behind
 * 模型服务 › UI 操作 (iOS parity: VisionSettingsPage.swift; Android uses AccessibilityService).
 */
public data class UiOperationFacts(
    public val baseUrl: String = "",
    public val model: String = DEFAULT_MODEL,
    public val hasKey: Boolean = false,
    public val availableModels: List<String> = emptyList(),
    public val accessibilityEnabled: Boolean = false,
    public val apiSupported: Boolean = true,
) {
    public companion object {
        public const val DEFAULT_MODEL: String = "ui-venus-2-9b"
        public val SUPPORTED_MODELS: List<String> = listOf(
            "qwen3.5-9b",
            "gui-owl-1.5-8b",
            "ui-venus-2-9b",
            "ui-tars-1.5-7b",
            "autoglm-phone-9b",
            "minicpm-ocr",
        )

        public fun isOcr(model: String): Boolean = model == "minicpm-ocr"
    }
}

public data class VoiceServiceFacts(
    public val asr: VoiceAsrFacts = VoiceAsrFacts(),
    public val tts: VoiceTtsFacts = VoiceTtsFacts(),
    public val ui: UiOperationFacts = UiOperationFacts(),
    /** The last save/test outcome, shown in the page toast. */
    public val notice: String? = null,
    public val testing: Boolean = false,
    /** A host request to open 模型服务 on this tab (e.g. from meeting recording); bump [requestNonce]. */
    public val requestedKind: ModelServiceKind? = null,
    public val requestNonce: Int = 0,
)

public object VoiceServiceTags {
    public const val TAB_PREFIX: String = "pdsh.modelService.tab."
    public const val ROOT: String = "pdsh.voiceService.root"
    public const val ASR_URL: String = "pdsh.voice.asr.baseURL"
    public const val ASR_KEY: String = "pdsh.voice.asr.key"
    public const val ASR_SAVE: String = "pdsh.voice.asr.save"
    public const val TTS_CLOUD: String = "pdsh.voice.tts.provider.tono"
    public const val TTS_CUSTOM: String = "pdsh.voice.tts.provider.custom"
    public const val TTS_URL: String = "pdsh.voice.tts.baseURL"
    public const val TTS_KEY: String = "pdsh.voice.tts.key"
    public const val TTS_SAVE: String = "pdsh.voice.tts.save"
    public const val UI_URL: String = "pdsh.vision.ui.baseURL"
    public const val UI_KEY: String = "pdsh.vision.ui.key"
    public const val UI_MODEL: String = "pdsh.vision.ui.model"
    public const val UI_SAVE: String = "pdsh.vision.ui.save"
    public const val UI_ACCESSIBILITY_STATUS: String = "pdsh.vision.ui.accessibility.status"
    public const val UI_ACCESSIBILITY_OPEN: String = "pdsh.vision.ui.accessibility.open"
    public const val TEST: String = "pdsh.voice.test"
    public const val MORE: String = "pdsh.voice.more"
    public const val ASR_CLOUD: String = "pdsh.voice.asr.provider.tono"
    public const val ASR_CUSTOM: String = "pdsh.voice.asr.provider.custom"
    public const val CLEAR_KEY: String = "pdsh.voice.clearKey"
    public const val NOTICE: String = "pdsh.voice.notice"
}

/** The tab strip drawn under the 模型服务 header on all four tabs. */
@Composable
public fun ModelServiceTabs(selected: ModelServiceKind, onSelect: (ModelServiceKind) -> Unit) {
    val tokens = LocalUiTokens.current
    val english = pdshIsEnglish()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.jsonStack),
        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
    ) {
        ModelServiceKind.entries.forEach { kind ->
            ProviderSwitchPill(
                label = if (english) kind.en else kind.zh,
                active = kind == selected,
                isSelectedDefault = false,
                tag = VoiceServiceTags.TAB_PREFIX + kind.name.lowercase(),
                onClick = { onSelect(kind) },
            )
        }
    }
}

/** 语音识别 / 语音合成 / UI 操作, framed like the 对话模型 tab. */
@Composable
public fun VoiceServicePage(
    kind: ModelServiceKind,
    facts: VoiceServiceFacts,
    onBack: () -> Unit,
    onAction: (PdshHostAction) -> Unit,
    tabs: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    val english = pdshIsEnglish()
    var saveTick by remember { mutableStateOf(0) }
    var testTick by remember { mutableStateOf(0) }
    var clearTick by remember { mutableStateOf(0) }
    // Results go to the one toast, not under the fields.
    val testingText = if (english) "Testing…" else "正在测试…"
    LaunchedEffect(facts.testing) {
        if (facts.testing) com.phonedsh.ui.surface.PdshToastCenter.show(testingText, busy = true)
    }
    LaunchedEffect(facts.notice) {
        val notice = facts.notice ?: return@LaunchedEffect
        val ok = notice.startsWith("已保存") || notice.startsWith("Saved") || notice.startsWith("连接正常") ||
            notice.startsWith("Connected") || notice.startsWith("已删除") || notice.startsWith("Key deleted")
        com.phonedsh.ui.surface.PdshToastCenter.show(notice, failed = !ok)
    }
    SettingsSubPageFrame(
        title = if (embedded) null else (if (english) "Model providers" else "模型服务"),
        embedded = embedded,
        backGlyph = BACK_GLYPH,
        onBack = onBack,
        rootTag = VoiceServiceTags.ROOT,
        modifier = modifier,
        // Saved only with ✓; 测试连接 and 删除已保存的密钥 sit behind … (iOS toolbar).
        trailing = { Row(
            horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Box {
                var menuOpen by remember { mutableStateOf(false) }
                ProviderCircleIconAction(
                    icon = PdshIcon.MORE,
                    description = if (english) "More" else "更多",
                    enabled = true,
                    onClick = { menuOpen = true },
                    tag = VoiceServiceTags.MORE,
                )
                com.phonedsh.ui.theme.PdshDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    val itemColors = com.phonedsh.ui.theme.pdshMenuItemColors(LocalUiTokens.current)
                    androidx.compose.material3.DropdownMenuItem(
                        text = { androidx.compose.material3.Text(if (english) "Test connection" else "测试连接") },
                        colors = itemColors,
                        enabled = !facts.testing,
                        onClick = { menuOpen = false; testTick++ },
                        modifier = Modifier.testTag(VoiceServiceTags.TEST),
                    )
                    val hasKey = when (kind) {
                        ModelServiceKind.TTS -> facts.tts.hasKey
                        ModelServiceKind.UI_ACTION -> facts.ui.hasKey
                        else -> facts.asr.hasKey
                    }
                    if (hasKey) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { androidx.compose.material3.Text(if (english) "Delete saved key" else "删除已保存的密钥", color = LocalUiTokens.current.colors.danger) },
                            colors = itemColors,
                            onClick = { menuOpen = false; clearTick++ },
                            modifier = Modifier.testTag(VoiceServiceTags.CLEAR_KEY),
                        )
                    }
                }
            }
            ProviderCircleIconAction(
                icon = PdshIcon.CHECK,
                description = if (english) "Save" else "保存",
                enabled = true,
                emphasized = true,
                onClick = { saveTick++ },
                tag = when (kind) {
                    ModelServiceKind.TTS -> VoiceServiceTags.TTS_SAVE
                    ModelServiceKind.UI_ACTION -> VoiceServiceTags.UI_SAVE
                    else -> VoiceServiceTags.ASR_SAVE
                },
            )
        } },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = HomeMetrics.navButton),
        ) {
            tabs()
            when (kind) {
                ModelServiceKind.TTS -> TtsSections(facts, onAction, english, saveTick, testTick, clearTick)
                ModelServiceKind.UI_ACTION -> UiOperationSections(facts, onAction, english, saveTick, testTick, clearTick)
                else -> AsrSections(facts, onAction, english, saveTick, testTick, clearTick)
            }
        }
    }
}

@Composable
private fun AsrSections(
    facts: VoiceServiceFacts,
    onAction: (PdshHostAction) -> Unit,
    english: Boolean,
    saveTick: Int,
    testTick: Int,
    clearTick: Int,
) {
    fun t(zh: String, en: String) = if (english) en else zh
    var url by remember(facts.asr) { mutableStateOf(facts.asr.baseUrl) }
    var model by remember(facts.asr) { mutableStateOf(facts.asr.model) }
    var language by remember(facts.asr) { mutableStateOf(facts.asr.language) }
    var key by remember(facts.asr) { mutableStateOf("") }
    LaunchedEffect(saveTick) {
        if (saveTick > 0) onAction(PdshHostAction.SaveVoiceAsr(url, model, language, key.ifBlank { null }, clearKey = false))
    }
    LaunchedEffect(testTick) {
        if (testTick > 0) onAction(PdshHostAction.TestVoiceService(ModelServiceKind.ASR, url, model, "", key.ifBlank { null }))
    }
    LaunchedEffect(clearTick) {
        if (clearTick > 0) onAction(PdshHostAction.SaveVoiceAsr(url, model, language, null, clearKey = true))
    }

    // Tono cloud recognition is reserved here; it ships later.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = HomeMetrics.chromeInset),
        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
    ) {
        ProviderSwitchPill(t("Tono 云端（即将推出）", "Tono cloud (coming soon)"), active = false, isSelectedDefault = false,
            tag = VoiceServiceTags.ASR_CLOUD, onClick = {})
        ProviderSwitchPill(t("自定义（OpenAI 兼容）", "Custom (OpenAI-compatible)"), active = true, isSelectedDefault = false,
            tag = VoiceServiceTags.ASR_CUSTOM, onClick = {})
    }
    SettingsGroupCard {
        ProviderField(t("接口地址", "API URL"), url, "https://api.openai.com/v1", { url = it },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), tag = VoiceServiceTags.ASR_URL)
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        ProviderField(t("模型", "Model"), model, "whisper-1", { model = it })
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        ProviderField(t("语言", "Language"), language, "zh", { language = it })
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        ProviderField(t("密钥", "API key"), key,
            if (facts.asr.hasKey) t("已保存（留空保持不变）", "Saved (leave empty to keep)") else t("粘贴 API 密钥", "Paste API key"),
            { key = it }, secure = true, tag = VoiceServiceTags.ASR_KEY)
    }
}

@Composable
private fun TtsSections(
    facts: VoiceServiceFacts,
    onAction: (PdshHostAction) -> Unit,
    english: Boolean,
    saveTick: Int,
    testTick: Int,
    clearTick: Int,
) {
    fun t(zh: String, en: String) = if (english) en else zh
    var custom by remember(facts.tts) { mutableStateOf(facts.tts.custom) }
    var url by remember(facts.tts) { mutableStateOf(facts.tts.baseUrl) }
    var model by remember(facts.tts) { mutableStateOf(facts.tts.model) }
    var voice by remember(facts.tts) { mutableStateOf(facts.tts.voice) }
    var key by remember(facts.tts) { mutableStateOf("") }
    LaunchedEffect(saveTick) {
        if (saveTick > 0) onAction(PdshHostAction.SaveVoiceTts(custom, url, model, voice, key.ifBlank { null }, clearKey = false))
    }
    LaunchedEffect(testTick) {
        if (testTick > 0 && custom) onAction(PdshHostAction.TestVoiceService(ModelServiceKind.TTS, url, model, voice, key.ifBlank { null }))
    }
    LaunchedEffect(clearTick) {
        if (clearTick > 0) onAction(PdshHostAction.SaveVoiceTts(custom, url, model, voice, null, clearKey = true))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = HomeMetrics.chromeInset),
        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
    ) {
        ProviderSwitchPill(t("Tono 云端", "Tono cloud"), active = !custom, isSelectedDefault = false,
            tag = VoiceServiceTags.TTS_CLOUD, onClick = { custom = false })
        ProviderSwitchPill(t("自定义（OpenAI 兼容）", "Custom (OpenAI-compatible)"), active = custom, isSelectedDefault = false,
            tag = VoiceServiceTags.TTS_CUSTOM, onClick = { custom = true })
    }
    if (custom) {
        SettingsGroupCard {
            ProviderField(t("接口地址", "API URL"), url, VoiceTtsFacts.DEFAULT_BASE_URL, { url = it },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), tag = VoiceServiceTags.TTS_URL)
            SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
            ProviderField(t("模型", "Model"), model, VoiceTtsFacts.DEFAULT_MODEL, { model = it })
            SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
            ProviderField(t("音色", "Voice"), voice, VoiceTtsFacts.DEFAULT_VOICE, { voice = it })
            SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
            ProviderField(t("密钥", "API key"), key,
                if (facts.tts.hasKey) t("已保存（留空保持不变）", "Saved (leave empty to keep)") else t("粘贴 API 密钥", "Paste API key"),
                { key = it }, secure = true, tag = VoiceServiceTags.TTS_KEY)
        }
    }
}

@Composable
private fun UiOperationSections(
    facts: VoiceServiceFacts,
    onAction: (PdshHostAction) -> Unit,
    english: Boolean,
    saveTick: Int,
    testTick: Int,
    clearTick: Int,
) {
    fun t(zh: String, en: String) = if (english) en else zh
    val ui = facts.ui
    var url by remember(ui.baseUrl) { mutableStateOf(ui.baseUrl) }
    var model by remember(ui.model) { mutableStateOf(ui.model.ifBlank { UiOperationFacts.DEFAULT_MODEL }) }
    var key by remember(ui.baseUrl, ui.hasKey) { mutableStateOf("") }
    var modelMenuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onAction(PdshHostAction.RefreshUiOperation)
    }
    LaunchedEffect(saveTick) {
        if (saveTick > 0) {
            onAction(PdshHostAction.SaveUiOperation(url, model, key.ifBlank { null }, clearKey = false))
            key = ""
        }
    }
    LaunchedEffect(testTick) {
        if (testTick > 0) {
            onAction(PdshHostAction.TestUiOperation(url, model, key.ifBlank { null }))
            key = ""
        }
    }
    LaunchedEffect(clearTick) {
        if (clearTick > 0) {
            onAction(PdshHostAction.SaveUiOperation(url, model, null, clearKey = true))
            key = ""
        }
    }

    val modelOptions = remember(ui.availableModels, model) {
        val base = ui.availableModels.ifEmpty { UiOperationFacts.SUPPORTED_MODELS }
        if (model.isNotBlank() && model !in base) listOf(model) + base else base
    }
    fun modelDisplay(id: String): String =
        if (UiOperationFacts.isOcr(id)) "$id · OCR" else id

    SettingsSectionLabel(
        title = t("视觉控屏模型", "Vision control model"),
        indent = HomeMetrics.contentInset,
    )
    SettingsGroupCard {
        ProviderField(
            label = t("接口地址", "API URL"),
            value = url,
            placeholder = "https://api.example.com/v1",
            onValueChange = { url = it },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            tag = VoiceServiceTags.UI_URL,
        )
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        ProviderField(
            label = t("密钥", "API key"),
            value = key,
            placeholder = if (ui.hasKey) {
                t("已保存（留空保持不变）", "Saved (leave empty to keep)")
            } else {
                t("粘贴 API 密钥", "Paste API key")
            },
            onValueChange = { key = it },
            secure = true,
            tag = VoiceServiceTags.UI_KEY,
        )
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        Box(modifier = Modifier.fillMaxWidth()) {
            SettingsFormRow(
                title = t("模型", "Model"),
                value = modelDisplay(model),
                chevron = true,
                onClick = { modelMenuOpen = true },
                modifier = Modifier.testTag(VoiceServiceTags.UI_MODEL),
            )
            com.phonedsh.ui.theme.PdshDropdownMenu(
                expanded = modelMenuOpen,
                onDismissRequest = { modelMenuOpen = false },
            ) {
                val itemColors = com.phonedsh.ui.theme.pdshMenuItemColors(LocalUiTokens.current)
                modelOptions.forEach { option ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { androidx.compose.material3.Text(modelDisplay(option)) },
                        colors = itemColors,
                        onClick = {
                            model = option
                            modelMenuOpen = false
                        },
                    )
                }
            }
        }
    }

    SettingsSectionLabel(
        title = t("安卓无障碍控屏", "Android accessibility control"),
        indent = HomeMetrics.contentInset,
    )
    SettingsGroupCard {
        SettingsFormRow(
            title = t("无障碍服务", "Accessibility service"),
            value = if (ui.accessibilityEnabled) t("已开启", "Enabled") else t("未开启", "Off"),
            tone = if (ui.accessibilityEnabled) PageTone.ON else PageTone.DEGRADED,
            modifier = Modifier.testTag(VoiceServiceTags.UI_ACCESSIBILITY_STATUS),
        )
        SettingsHairline(Modifier.padding(horizontal = HomeMetrics.chromeInset))
        SettingsFormRow(
            title = if (ui.accessibilityEnabled) {
                t("管理无障碍权限", "Manage accessibility permission")
            } else {
                t("前往开启无障碍控屏服务", "Enable accessibility control service")
            },
            value = null,
            chevron = true,
            onClick = { onAction(PdshHostAction.OpenAccessibilitySettings) },
            modifier = Modifier.testTag(VoiceServiceTags.UI_ACCESSIBILITY_OPEN),
        )
    }
    SettingsFootnoteRow(
        text = if (!ui.apiSupported) {
            t(
                "当前系统低于 Android 11（API 30），无障碍原生截屏不可用，需升级系统后方可使用无障碍控屏。",
                "Android 11 (API 30) or higher is required for accessibility screenshots.",
            )
        } else {
            t(
                "安卓端通过系统无障碍权限完成截屏、点击、滑动与输入，无需 Root 或电脑调试；配置模型并开启「XiaoZhi Bot 视觉控屏服务」后即可在对话中操作手机界面。",
                "Android uses Accessibility permission for screenshots, taps, swipes and typing without root or ADB. Configure a model and enable XiaoZhi Bot visual control in Accessibility settings.",
            )
        },
        leadingIcon = if (ui.apiSupported) PdshIcon.INFO else PdshIcon.WARNING,
        leadingIconTint = if (ui.apiSupported) LocalUiTokens.current.colors.textPlaceholder else LocalUiTokens.current.colors.pageWarning,
    )
}

/** Opens the requested tab once per host request. */
@Composable
public fun rememberModelServiceKind(facts: VoiceServiceFacts): androidx.compose.runtime.MutableState<ModelServiceKind> {
    val state = remember { mutableStateOf(facts.requestedKind ?: ModelServiceKind.CHAT) }
    LaunchedEffect(facts.requestNonce) { facts.requestedKind?.let { state.value = it } }
    return state
}
