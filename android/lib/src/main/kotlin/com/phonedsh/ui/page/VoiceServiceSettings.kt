// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the 语音识别 and 语音合成 tabs of 模型服务 (iOS parity:
// VoiceServiceSettings.swift). The user's own keys for speech recognition and
// speech synthesis sit next to the chat-model keys, so every key is on one page.
// The page never writes: it hands each save/test to the host as a PdshHostAction
// and redraws from the facts the host re-reads.

package com.phonedsh.ui.page

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.i18n.pdshIsEnglish
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.surface.BACK_GLYPH
import com.phonedsh.ui.surface.HomePrimaryAction
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSubPageFrame
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle

/** The three tabs of 模型服务. */
public enum class ModelServiceKind(public val zh: String, public val en: String) {
    CHAT("对话模型", "Chat model"),
    ASR("语音识别", "Speech recognition"),
    TTS("语音合成", "Speech synthesis"),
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

public data class VoiceServiceFacts(
    public val asr: VoiceAsrFacts = VoiceAsrFacts(),
    public val tts: VoiceTtsFacts = VoiceTtsFacts(),
    /** The last save/test outcome, shown under the buttons. */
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
    public const val TEST: String = "pdsh.voice.test"
    public const val CLEAR_KEY: String = "pdsh.voice.clearKey"
    public const val NOTICE: String = "pdsh.voice.notice"
}

/** The tab strip drawn under the 模型服务 header on all three tabs. */
@Composable
public fun ModelServiceTabs(selected: ModelServiceKind, onSelect: (ModelServiceKind) -> Unit) {
    val tokens = LocalUiTokens.current
    val english = pdshIsEnglish()
    Row(
        modifier = Modifier
            .fillMaxWidth()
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

/** 语音识别 / 语音合成, framed like the 对话模型 tab. */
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
    SettingsSubPageFrame(
        title = if (embedded) null else (if (english) "Model providers" else "模型服务"),
        embedded = embedded,
        backGlyph = BACK_GLYPH,
        onBack = onBack,
        rootTag = VoiceServiceTags.ROOT,
        modifier = modifier,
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
                ModelServiceKind.TTS -> TtsSections(facts, onAction, english)
                else -> AsrSections(facts, onAction, english)
            }
        }
    }
}

@Composable
private fun AsrSections(facts: VoiceServiceFacts, onAction: (PdshHostAction) -> Unit, english: Boolean) {
    fun t(zh: String, en: String) = if (english) en else zh
    var url by remember(facts.asr) { mutableStateOf(facts.asr.baseUrl) }
    var model by remember(facts.asr) { mutableStateOf(facts.asr.model) }
    var language by remember(facts.asr) { mutableStateOf(facts.asr.language) }
    var key by remember(facts.asr) { mutableStateOf("") }

    SettingsSectionLabel(t("自己的识别服务（OpenAI 兼容 / Whisper / SeedASR）", "Your own recognition (OpenAI-compatible)"))
    SettingsGroupCard {
        ProviderField(t("接口地址", "API URL"), url, "https://api.openai.com/v1", { url = it },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), tag = VoiceServiceTags.ASR_URL)
        ProviderField(t("模型", "Model"), model, "whisper-1", { model = it })
        ProviderField(t("语言", "Language"), language, "zh", { language = it })
        ProviderField(t("密钥", "API key"), key,
            if (facts.asr.hasKey) t("已保存（留空保持不变）", "Saved (leave empty to keep)") else t("粘贴 API 密钥", "Paste API key"),
            { key = it }, secure = true, tag = VoiceServiceTags.ASR_KEY)
    }
    ProviderFooterLine(t(
        "会议录音转写使用这里的服务。实时语音对话目前仍由 Tono 云端识别（按积分）。密钥只保存在这台手机的安全存储里。",
        "Meeting transcription uses this service. Live voice turns still recognise through Tono cloud (credits). The key stays in this phone's secure storage.",
    ))
    VoiceActions(
        facts = facts, english = english, saveTag = VoiceServiceTags.ASR_SAVE, canClear = facts.asr.hasKey,
        onSave = { onAction(PdshHostAction.SaveVoiceAsr(url, model, language, key.ifBlank { null }, clearKey = false)) },
        onClear = { onAction(PdshHostAction.SaveVoiceAsr(url, model, language, null, clearKey = true)) },
        onTest = { onAction(PdshHostAction.TestVoiceService(ModelServiceKind.ASR, url, model, "", key.ifBlank { null })) },
    )
}

@Composable
private fun TtsSections(facts: VoiceServiceFacts, onAction: (PdshHostAction) -> Unit, english: Boolean) {
    fun t(zh: String, en: String) = if (english) en else zh
    var custom by remember(facts.tts) { mutableStateOf(facts.tts.custom) }
    var url by remember(facts.tts) { mutableStateOf(facts.tts.baseUrl) }
    var model by remember(facts.tts) { mutableStateOf(facts.tts.model) }
    var voice by remember(facts.tts) { mutableStateOf(facts.tts.voice) }
    var key by remember(facts.tts) { mutableStateOf("") }

    SettingsSectionLabel(t("服务", "Service"))
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = HomeMetrics.chromeInset),
        horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
    ) {
        ProviderSwitchPill(t("Tono 云端（按积分）", "Tono cloud (credits)"), active = !custom, isSelectedDefault = false,
            tag = VoiceServiceTags.TTS_CLOUD, onClick = { custom = false })
        ProviderSwitchPill(t("自己的服务", "Your own"), active = custom, isSelectedDefault = false,
            tag = VoiceServiceTags.TTS_CUSTOM, onClick = { custom = true })
    }
    ProviderFooterLine(
        if (custom) t("语音回复改用你自己的服务；没有填好地址和密钥时仍回到 Tono 云端。", "Voice replies use your own service; without a URL and key they fall back to Tono cloud.")
        else t("语音回复使用 Tono 云端合成，按账号积分计费。", "Voice replies use Tono cloud synthesis, billed to your credits."),
    )
    if (custom) {
        SettingsSectionLabel(t("自己的合成服务（OpenAI 兼容）", "Your own synthesis (OpenAI-compatible)"))
        SettingsGroupCard {
            ProviderField(t("接口地址", "API URL"), url, VoiceTtsFacts.DEFAULT_BASE_URL, { url = it },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), tag = VoiceServiceTags.TTS_URL)
            ProviderField(t("模型", "Model"), model, VoiceTtsFacts.DEFAULT_MODEL, { model = it })
            ProviderField(t("音色", "Voice"), voice, VoiceTtsFacts.DEFAULT_VOICE, { voice = it })
            ProviderField(t("密钥", "API key"), key,
                if (facts.tts.hasKey) t("已保存（留空保持不变）", "Saved (leave empty to keep)") else t("粘贴 API 密钥", "Paste API key"),
                { key = it }, secure = true, tag = VoiceServiceTags.TTS_KEY)
        }
        ProviderFooterLine(t("需要支持 response_format: pcm 的 /audio/speech 接口。密钥只保存在这台手机的安全存储里。",
            "Needs an /audio/speech endpoint that supports response_format: pcm. The key stays in this phone's secure storage."))
    }
    VoiceActions(
        facts = facts, english = english, saveTag = VoiceServiceTags.TTS_SAVE,
        canClear = custom && facts.tts.hasKey, canTest = custom,
        onSave = { onAction(PdshHostAction.SaveVoiceTts(custom, url, model, voice, key.ifBlank { null }, clearKey = false)) },
        onClear = { onAction(PdshHostAction.SaveVoiceTts(custom, url, model, voice, null, clearKey = true)) },
        onTest = { onAction(PdshHostAction.TestVoiceService(ModelServiceKind.TTS, url, model, voice, key.ifBlank { null })) },
    )
}

@Composable
private fun VoiceActions(
    facts: VoiceServiceFacts,
    english: Boolean,
    saveTag: String,
    canClear: Boolean,
    onSave: () -> Unit,
    onClear: () -> Unit,
    onTest: () -> Unit,
    canTest: Boolean = true,
) {
    fun t(zh: String, en: String) = if (english) en else zh
    val tokens = LocalUiTokens.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = tokens.spacing.jsonStack),
        verticalArrangement = Arrangement.spacedBy(tokens.spacing.jsonStack),
    ) {
        HomePrimaryAction(label = t("保存", "Save"), onClick = onSave, modifier = Modifier.fillMaxWidth(), tag = saveTag)
        if (canTest) {
            ActionLine(if (facts.testing) t("正在测试…", "Testing…") else t("测试连接", "Test connection"),
                enabled = !facts.testing, tag = VoiceServiceTags.TEST, onClick = onTest)
        }
        if (canClear) {
            ActionLine(t("删除已保存的密钥", "Delete saved key"), tag = VoiceServiceTags.CLEAR_KEY, onClick = onClear,
                destructive = true)
        }
        facts.notice?.let {
            BasicText(it, style = settingsFootnoteStyle().copy(color = tokens.colors.secondary),
                modifier = Modifier.testTag(VoiceServiceTags.NOTICE))
        }
        Spacer(Modifier.height(tokens.spacing.jsonStack))
    }
}

@Composable
private fun ActionLine(label: String, tag: String, onClick: () -> Unit, enabled: Boolean = true, destructive: Boolean = false) {
    val tokens = LocalUiTokens.current
    BasicText(
        text = label,
        style = settingsLabelStyle().copy(
            color = when {
                !enabled -> tokens.colors.tertiary
                destructive -> tokens.colors.pageWarning
                else -> tokens.colors.textPrimary
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = tokens.spacing.badgeInsetV)
            .testTag(tag),
    )
}

/** Opens the requested tab once per host request. */
@Composable
public fun rememberModelServiceKind(facts: VoiceServiceFacts): androidx.compose.runtime.MutableState<ModelServiceKind> {
    val state = remember { mutableStateOf(facts.requestedKind ?: ModelServiceKind.CHAT) }
    LaunchedEffect(facts.requestNonce) { facts.requestedKind?.let { state.value = it } }
    return state
}
