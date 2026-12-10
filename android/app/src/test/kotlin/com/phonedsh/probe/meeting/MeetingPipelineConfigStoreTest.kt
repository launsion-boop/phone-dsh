// SPDX-License-Identifier: MIT
// Unit tests for MeetingPipelineConfigStore (SecureStore migration & non-plaintext persistence)
// and English-mode localization of MeetingRecordingScreen / MeetingDetailScreen copy.

package com.phonedsh.probe.meeting

import android.content.SharedPreferences
import com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingPipelineConfigStoreTest {

    @Test
    fun `saving keys stores them in SecureStore and writes no secrets to SharedPreferences`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val secureStore = InMemorySecureStore()
        val store = MeetingPipelineConfigStore(prefs, secureStore)

        val saved = store.save(
            MeetingPipelineConfig(
                asrEndpointUrl = "https://asr.example.test/v1/audio/transcriptions",
                asrApiKey = "meeting-asr-token-alpha",
                asrModel = "whisper-1",
                asrLanguage = "en",
                summaryEndpointUrl = "https://summary.example.test/v1/chat/completions",
                summaryApiKey = "meeting-summary-token-beta",
                summaryModel = "model-demo",
            ),
        )

        assertEquals("meeting-asr-token-alpha", saved.asrApiKey)
        assertEquals("meeting-summary-token-beta", saved.summaryApiKey)

        // Secrets live exclusively in SecureStore
        assertEquals(
            "meeting-asr-token-alpha",
            secureStore.readUtf8(MeetingPipelineConfigStore.ACCOUNT_ASR_API_KEY),
        )
        assertEquals(
            "meeting-summary-token-beta",
            secureStore.readUtf8(MeetingPipelineConfigStore.ACCOUNT_SUMMARY_API_KEY),
        )

        // Plaintext SharedPreferences must contain neither key name nor secret value
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY))
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY))
        assertFalse(prefs.all.values.any { it.toString().contains("meeting-asr-token-alpha") })
        assertFalse(prefs.all.values.any { it.toString().contains("meeting-summary-token-beta") })

        // Non-secret config is persisted and reloads together with encrypted secrets
        val reloaded = store.load()
        assertEquals("https://asr.example.test/v1/audio/transcriptions", reloaded.asrEndpointUrl)
        assertEquals("meeting-asr-token-alpha", reloaded.asrApiKey)
        assertEquals("https://summary.example.test/v1/chat/completions", reloaded.summaryEndpointUrl)
        assertEquals("meeting-summary-token-beta", reloaded.summaryApiKey)
        assertEquals("model-demo", reloaded.summaryModel)
    }

    @Test
    fun `legacy plaintext SharedPreferences keys are migrated on first load and purged`() = runBlocking {
        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                MeetingPipelineConfigStore.KEY_ASR_URL to "https://asr.example.test/v1/audio/transcriptions",
                MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY to "legacy-asr-secret",
                MeetingPipelineConfigStore.KEY_SUM_URL to "https://summary.example.test/v1/chat/completions",
                MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY to "legacy-summary-secret",
            ),
        )
        val secureStore = InMemorySecureStore()
        val store = MeetingPipelineConfigStore(prefs, secureStore)

        val loaded = store.load()

        assertEquals("legacy-asr-secret", loaded.asrApiKey)
        assertEquals("legacy-summary-secret", loaded.summaryApiKey)
        assertEquals("legacy-asr-secret", secureStore.readUtf8(MeetingPipelineConfigStore.ACCOUNT_ASR_API_KEY))
        assertEquals("legacy-summary-secret", secureStore.readUtf8(MeetingPipelineConfigStore.ACCOUNT_SUMMARY_API_KEY))

        // Legacy plaintext entries must be deleted from SharedPreferences
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY))
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY))
    }

    @Test
    fun `existing SecureStore keys take precedence and stale plaintext prefs are still purged`() = runBlocking {
        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY to "old-plaintext-asr",
                MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY to "old-plaintext-sum",
            ),
        )
        val secureStore = InMemorySecureStore()
        secureStore.put(
            MeetingPipelineConfigStore.ACCOUNT_ASR_API_KEY,
            "current-secure-asr".toByteArray(Charsets.UTF_8),
        )
        secureStore.put(
            MeetingPipelineConfigStore.ACCOUNT_SUMMARY_API_KEY,
            "current-secure-sum".toByteArray(Charsets.UTF_8),
        )
        val store = MeetingPipelineConfigStore(prefs, secureStore)

        val loaded = store.load()

        assertEquals("current-secure-asr", loaded.asrApiKey)
        assertEquals("current-secure-sum", loaded.summaryApiKey)
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY))
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY))
    }

    @Test
    fun `clearing keys deletes entries from SecureStore`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val secureStore = InMemorySecureStore()
        val store = MeetingPipelineConfigStore(prefs, secureStore)

        store.save(
            MeetingPipelineConfig(
                asrApiKey = "temporary-asr-key",
                summaryApiKey = "temporary-sum-key",
            ),
        )
        store.save(MeetingPipelineConfig(asrApiKey = "", summaryApiKey = ""))

        assertEquals(SecureLookup.Absent, secureStore.get(MeetingPipelineConfigStore.ACCOUNT_ASR_API_KEY))
        assertEquals(SecureLookup.Absent, secureStore.get(MeetingPipelineConfigStore.ACCOUNT_SUMMARY_API_KEY))
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_ASR_KEY))
        assertFalse(prefs.contains(MeetingPipelineConfigStore.LEGACY_KEY_SUM_KEY))
    }

    @Test
    fun `english mode localization contains no CJK characters and discloses audio host`() {
        val en = "en"
        val samples = mutableListOf(
            MeetingUiStrings.screenTitle(en),
            MeetingUiStrings.stopConfirmTitle(en),
            MeetingUiStrings.stopConfirmMessage(en),
            MeetingUiStrings.stopConfirmButton(en),
            MeetingUiStrings.keepRecordingButton(en),
            MeetingUiStrings.activeIndicatorLabel(en, paused = false, clock = "01:23"),
            MeetingUiStrings.activeIndicatorLabel(en, paused = true, clock = "01:23"),
            MeetingUiStrings.savedMeetingSubtitle(en, clock = "01:23", totalFrames = 420L, markCount = 3),
            MeetingUiStrings.audioPrivacyDisclosure(en, "https://asr.example.test/v1/audio/transcriptions"),
            MeetingUiStrings.audioPrivacyDisclosure(en, ""),
        )
        for (state in MeetingSessionState.entries) {
            samples.add(stateLabel(state, en))
        }

        val cjkRegex = Regex("[\\u4E00-\\u9FFF]")
        for (sample in samples) {
            assertTrue("Expected non-blank English string", sample.isNotBlank())
            assertFalse("Unexpected CJK character in English mode: $sample", cjkRegex.containsMatchIn(sample))
        }
        assertEquals(
            "01:23 · 420 frames · 3 marks",
            MeetingUiStrings.savedMeetingSubtitle(en, clock = "01:23", totalFrames = 420L, markCount = 3),
        )
        assertEquals(
            "01:23 · 420 帧 · 打点 3",
            MeetingUiStrings.savedMeetingSubtitle("zh", clock = "01:23", totalFrames = 420L, markCount = 3),
        )
        assertTrue(
            MeetingUiStrings.audioPrivacyDisclosure(en, "https://asr.example.test/v1/audio/transcriptions")
                .contains("asr.example.test"),
        )
        assertTrue(
            MeetingUiStrings.audioPrivacyDisclosure("zh", "https://asr.example.test/v1/audio/transcriptions")
                .contains("asr.example.test"),
        )
    }

    private class InMemorySecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        private val data = LinkedHashMap<String, ByteArray>()

        override suspend fun put(key: String, value: ByteArray) {
            data[key] = value.copyOf()
        }

        override suspend fun get(key: String): SecureLookup =
            data[key]?.let { SecureLookup.Found(it.copyOf()) } ?: SecureLookup.Absent

        override suspend fun delete(key: String) {
            data.remove(key)
        }

        fun readUtf8(key: String): String? = data[key]?.toString(Charsets.UTF_8)
    }

    private class InMemorySharedPreferences(
        private val backing: MutableMap<String, Any?> = LinkedHashMap(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(backing)
        override fun getString(key: String?, defValue: String?): String? =
            (backing[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (backing[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (backing[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (backing[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (backing[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (backing[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = backing.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = values?.toSet()
                }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    updates.remove(key)
                    removals.add(key)
                }
            }
            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                updates.clear()
                removals.clear()
            }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) backing.clear()
                for (k in removals) backing.remove(k)
                for ((k, v) in updates) {
                    if (v == null) backing.remove(k) else backing[k] = v
                }
            }
        }
    }
}
