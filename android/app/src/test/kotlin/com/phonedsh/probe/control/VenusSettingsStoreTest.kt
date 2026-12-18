// SPDX-License-Identifier: MIT
package com.phonedsh.probe.control

import android.content.Context
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.venus.VenusFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VenusSettingsStoreTest {
    private lateinit var context: Context
    private lateinit var memorySecrets: InMemorySecureStore

    private class InMemorySecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        private val map = LinkedHashMap<String, ByteArray>()
        override suspend fun put(key: String, value: ByteArray) {
            map[key] = value.copyOf()
        }

        override suspend fun get(key: String): SecureLookup =
            map[key]?.let { SecureLookup.Found(it.copyOf()) } ?: SecureLookup.Absent

        override suspend fun delete(key: String) {
            map.remove(key)
        }
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(VenusSettingsStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        memorySecrets = InMemorySecureStore()
    }

    @Test
    fun `saves HTTPS config and key, resolves target, and requires key when changing base URL`() = runBlocking {
        var connected = false
        val store = VenusSettingsStore(
            context = context,
            secure = memorySecrets,
            isServiceConnected = { connected },
            sdkIntProvider = { 34 },
        )
        assertFalse(store.isConfigured())

        // Rejects insecure HTTP URL.
        val httpError = runCatching {
            store.save("http://vision.example.com/v1", "ui-venus-2-9b", "sk-test-123", clearKey = false)
        }.exceptionOrNull()
        assertTrue(httpError is VenusFailure)

        // Saves valid HTTPS URL + key.
        store.save("https://vision.example.com/v1", "ui-venus-2-9b", "sk-test-123", clearKey = false)
        assertTrue(store.isConfigured())

        val target = store.resolve(null)
        assertEquals("https://vision.example.com/v1", target.baseUrl.toString())
        assertEquals("ui-venus-2-9b", target.model)
        assertEquals("sk-test-123", target.apiKey)

        // Switching model on same URL keeps saved key.
        store.save("https://vision.example.com/v1", "qwen3.5-9b", null, clearKey = false)
        assertEquals("qwen3.5-9b", store.resolve(null).model)
        assertEquals("sk-test-123", store.resolve(null).apiKey)

        // Changing baseUrl without re-entering key is rejected (never forwards old key to new host).
        val hostChangeError = runCatching {
            store.save("https://other.example.com/v1", "qwen3.5-9b", null, clearKey = false)
        }.exceptionOrNull()
        assertTrue(hostChangeError is VenusFailure)
        assertEquals("venus_key", (hostChangeError as VenusFailure).code)

        // Accessibility state reflects live service connection.
        assertFalse(store.facts().accessibilityEnabled)
        connected = true
        assertTrue(store.facts().accessibilityEnabled)

        // Clearing key drops configured status.
        store.save("", "", null, clearKey = true)
        assertFalse(store.isConfigured())
        assertFalse(store.facts().hasKey)
    }

    @Test
    fun `parses OpenAI models response and deduplicates IDs`() {
        val ids = VenusSettingsStore.parseModelIds(
            """{"data":[{"id":"ui-venus-2-9b"},{"id":"qwen3.5-9b"},{"id":"ui-venus-2-9b"}]}""",
        )
        assertEquals(listOf("ui-venus-2-9b", "qwen3.5-9b"), ids)
    }
}
