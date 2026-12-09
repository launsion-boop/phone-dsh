// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Persists meeting ASR/summary pipeline configuration with non-secret settings in
// SharedPreferences and API keys encrypted in SecureStore (AndroidSecureStore under
// no_backup/secure-store), migrating and purging any legacy plaintext SharedPreferences keys.

package com.phonedsh.probe.meeting

import android.content.SharedPreferences
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore

internal class MeetingPipelineConfigStore(
    private val prefs: SharedPreferences,
    private val secureStore: SecureStore,
) {
    /**
     * Loads the current pipeline config. Any legacy plaintext `asr_api_key` /
     * `summary_api_key` values found in [prefs] are migrated into [secureStore]
     * and deleted from [prefs].
     */
    suspend fun load(): MeetingPipelineConfig {
        migrateLegacySecretIfPresent(LEGACY_KEY_ASR_KEY, ACCOUNT_ASR_API_KEY)
        migrateLegacySecretIfPresent(LEGACY_KEY_SUM_KEY, ACCOUNT_SUMMARY_API_KEY)

        val asrApiKey = readSecret(ACCOUNT_ASR_API_KEY)
        val summaryApiKey = readSecret(ACCOUNT_SUMMARY_API_KEY)

        return MeetingPipelineConfig(
            asrEndpointUrl = prefs.getString(KEY_ASR_URL, "").orEmpty(),
            asrApiKey = asrApiKey,
            asrModel = prefs.getString(KEY_ASR_MODEL, DEFAULT_ASR_MODEL).orEmpty().ifBlank { DEFAULT_ASR_MODEL },
            asrLanguage = prefs.getString(KEY_ASR_LANG, DEFAULT_ASR_LANG).orEmpty().ifBlank { DEFAULT_ASR_LANG },
            summaryEndpointUrl = prefs.getString(KEY_SUM_URL, "").orEmpty(),
            summaryApiKey = summaryApiKey,
            summaryModel = prefs.getString(KEY_SUM_MODEL, "").orEmpty(),
        )
    }

    /**
     * Persists non-secret pipeline settings to [prefs] and stores both API keys
     * exclusively in [secureStore]. Explicitly removes any legacy plaintext keys
     * from [prefs] so secrets never land in plaintext preferences.
     */
    suspend fun save(config: MeetingPipelineConfig): MeetingPipelineConfig {
        val normalized = MeetingPipelineConfig(
            asrEndpointUrl = config.asrEndpointUrl.trim(),
            asrApiKey = config.asrApiKey.trim(),
            asrModel = config.asrModel.trim().ifEmpty { DEFAULT_ASR_MODEL },
            asrLanguage = config.asrLanguage.trim().ifEmpty { DEFAULT_ASR_LANG },
            summaryEndpointUrl = config.summaryEndpointUrl.trim(),
            summaryApiKey = config.summaryApiKey.trim(),
            summaryModel = config.summaryModel.trim(),
        )

        writeOrDeleteSecret(ACCOUNT_ASR_API_KEY, normalized.asrApiKey)
        writeOrDeleteSecret(ACCOUNT_SUMMARY_API_KEY, normalized.summaryApiKey)

        prefs.edit()
            .putString(KEY_ASR_URL, normalized.asrEndpointUrl)
            .putString(KEY_ASR_MODEL, normalized.asrModel)
            .putString(KEY_ASR_LANG, normalized.asrLanguage)
            .putString(KEY_SUM_URL, normalized.summaryEndpointUrl)
            .putString(KEY_SUM_MODEL, normalized.summaryModel)
            .remove(LEGACY_KEY_ASR_KEY)
            .remove(LEGACY_KEY_SUM_KEY)
            .apply()

        return normalized
    }

    private suspend fun migrateLegacySecretIfPresent(legacyPrefKey: String, account: String) {
        if (!prefs.contains(legacyPrefKey)) return
        val legacyValue = prefs.getString(legacyPrefKey, null)?.trim().orEmpty()
        var canPurge = true
        if (legacyValue.isNotEmpty()) {
            val existing = runCatching { secureStore.get(account) }.getOrNull()
            if (existing == SecureLookup.Absent) {
                canPurge = runCatching {
                    writeOrDeleteSecret(account, legacyValue)
                }.isSuccess
            } else if (existing == null) {
                canPurge = false
            }
        }
        if (canPurge) {
            prefs.edit().remove(legacyPrefKey).apply()
        }
    }

    private suspend fun readSecret(account: String): String =
        when (val lookup = runCatching { secureStore.get(account) }.getOrNull()) {
            is SecureLookup.Found -> {
                try {
                    String(lookup.value, Charsets.UTF_8).trim()
                } finally {
                    lookup.value.fill(0)
                }
            }
            SecureLookup.Absent, is SecureLookup.Unreadable, null -> ""
        }

    private suspend fun writeOrDeleteSecret(account: String, value: String) {
        if (value.isEmpty()) {
            secureStore.delete(account)
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        try {
            secureStore.put(account, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        const val ACCOUNT_ASR_API_KEY: String = "meeting.asr.api-key"
        const val ACCOUNT_SUMMARY_API_KEY: String = "meeting.summary.api-key"

        const val KEY_ASR_URL: String = "asr_endpoint_url"
        const val LEGACY_KEY_ASR_KEY: String = "asr_api_key"
        const val KEY_ASR_MODEL: String = "asr_model"
        const val KEY_ASR_LANG: String = "asr_language"
        const val KEY_SUM_URL: String = "summary_endpoint_url"
        const val LEGACY_KEY_SUM_KEY: String = "summary_api_key"
        const val KEY_SUM_MODEL: String = "summary_model"

        const val DEFAULT_ASR_MODEL: String = "whisper-1"
        const val DEFAULT_ASR_LANG: String = "zh"
    }
}
