// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.ui.page.ProviderKeyStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ApiKeyStoreFactCacheTest {

    private class MutableFakeSecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        var forceUnreadable: Boolean = false
        private val entries = LinkedHashMap<String, ByteArray>()

        override suspend fun put(account: String, value: ByteArray) {
            entries[account] = value.copyOf()
        }

        override suspend fun get(account: String): SecureLookup {
            if (forceUnreadable) return SecureLookup.Unreadable("keystore_invalidated")
            val bytes = entries[account] ?: return SecureLookup.Absent
            return SecureLookup.Found(bytes.copyOf())
        }

        override suspend fun delete(account: String) {
            entries.remove(account)
        }
    }

    @Test
    fun `fact cache refreshes to UNKNOWN when keystore becomes unreadable`() {
        val fake = MutableFakeSecureStore()
        val store = ApiKeyStore(fake)

        store.save("sk-fact-cache-0000")
        assertEquals(ProviderKeyStatus.CONFIGURED, store.fact().status)

        fake.forceUnreadable = true
        val state = store.read()
        assertEquals("keystore_invalidated", (state as ApiKeyState.Unreadable).reason)
        assertEquals(ProviderKeyStatus.UNKNOWN, store.fact().status)

        fake.forceUnreadable = false
        store.invalidateFactCache()
        assertEquals(ProviderKeyStatus.CONFIGURED, store.fact().status)
    }
}
