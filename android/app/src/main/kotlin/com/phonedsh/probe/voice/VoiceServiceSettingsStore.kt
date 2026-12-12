// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — storage behind 模型服务 › 语音合成 (iOS: VoiceTTSSettings).
// Non-secret fields in SharedPreferences; the key in the Keystore-backed SecureStore.
// 语音识别 reuses the meeting pipeline's own store (MeetingPipelineConfigStore).

package com.phonedsh.probe.voice

import android.content.Context
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.ui.page.VoiceTtsFacts
import com.phonedsh.voice.CloudTTSClient
import com.phonedsh.voice.CloudVoiceCredentialProvider
import com.phonedsh.voice.UserTtsEndpoint
import com.phonedsh.voice.UserTtsTransport

internal class VoiceTtsSettingsStore(
    context: Context,
    private val secure: SecureStore = AndroidSecureStore(context.applicationContext),
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    suspend fun facts(): VoiceTtsFacts = VoiceTtsFacts(
        custom = prefs.getBoolean(KEY_CUSTOM, false),
        baseUrl = prefs.getString(KEY_URL, null) ?: VoiceTtsFacts.DEFAULT_BASE_URL,
        model = prefs.getString(KEY_MODEL, null) ?: VoiceTtsFacts.DEFAULT_MODEL,
        voice = prefs.getString(KEY_VOICE, null) ?: VoiceTtsFacts.DEFAULT_VOICE,
        hasKey = apiKey() != null,
    )

    suspend fun apiKey(): String? = when (val lookup = runCatching { secure.get(ACCOUNT_KEY) }.getOrNull()) {
        is SecureLookup.Found -> try { String(lookup.value, Charsets.UTF_8).trim().ifEmpty { null } } finally { lookup.value.fill(0) }
        else -> null
    }

    suspend fun save(custom: Boolean, baseUrl: String, model: String, voice: String, apiKey: String?, clearKey: Boolean) {
        prefs.edit()
            .putBoolean(KEY_CUSTOM, custom)
            .putString(KEY_URL, baseUrl.trim().ifEmpty { VoiceTtsFacts.DEFAULT_BASE_URL })
            .putString(KEY_MODEL, model.trim().ifEmpty { VoiceTtsFacts.DEFAULT_MODEL })
            .putString(KEY_VOICE, voice.trim().ifEmpty { VoiceTtsFacts.DEFAULT_VOICE })
            .apply()
        if (clearKey) {
            secure.delete(ACCOUNT_KEY)
        } else if (!apiKey.isNullOrBlank()) {
            val bytes = apiKey.trim().toByteArray(Charsets.UTF_8)
            try { secure.put(ACCOUNT_KEY, bytes) } finally { bytes.fill(0) }
        }
    }

    /** The user's endpoint when 自己的服务 is chosen and has a key; null means Tono cloud. */
    suspend fun endpoint(): UserTtsEndpoint? {
        val f = facts()
        if (!f.custom) return null
        val key = apiKey() ?: return null
        return UserTtsEndpoint(f.baseUrl, key, f.model, f.voice)
    }

    /** A TTS client factory for the voice turn host: the user's service, else Tono cloud. */
    fun clientFactory(): (String) -> CloudTTSClient = { credential ->
        CloudTTSClient(
            credentials = CloudVoiceCredentialProvider { credential },
            transport = UserTtsTransport(endpoint = { endpoint() }),
        )
    }

    companion object {
        const val PREFS: String = "pdsh_voice_services"
        const val KEY_CUSTOM: String = "tts_custom"
        const val KEY_URL: String = "tts_base_url"
        const val KEY_MODEL: String = "tts_model"
        const val KEY_VOICE: String = "tts_voice"
        const val ACCOUNT_KEY: String = "voice.tts.api-key"
    }
}
