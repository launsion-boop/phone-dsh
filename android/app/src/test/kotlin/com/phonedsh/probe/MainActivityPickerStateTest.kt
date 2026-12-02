// Regression tests for MainActivity document/image picker pending-state survival across recreation.
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityPickerStateTest {
    @Test
    fun `pending picker ids round-trip through savedInstanceState bundle`() {
        val original = PickerPendingState(
            workspaceImportRequestId = "req-files-42",
            chatFileSessionId = "chat-file-7",
            chatImageSessionId = "chat-image-9",
        )
        val bundle = Bundle()
        original.writeTo(bundle)

        val restored = PickerPendingState.readFrom(bundle)
        assertEquals(original, restored)
    }

    @Test
    fun `empty chat id for fresh untitled session survives bundle round-trip distinct from null`() {
        val original = PickerPendingState(
            workspaceImportRequestId = null,
            chatFileSessionId = "",
            chatImageSessionId = "",
        )
        val bundle = Bundle()
        original.writeTo(bundle)

        val restored = PickerPendingState.readFrom(bundle)
        assertNull(restored.workspaceImportRequestId)
        assertEquals("", restored.chatFileSessionId)
        assertEquals("", restored.chatImageSessionId)
    }

    @Test
    fun `null bundle restores empty pending state and fallback resolves active chat id`() {
        val restored = PickerPendingState.readFrom(null)
        assertEquals(PickerPendingState(), restored)
        assertEquals("chat-live", resolvePendingChatSessionId(restored.chatFileSessionId, "chat-live"))
        assertEquals("chat-saved", resolvePendingChatSessionId("chat-saved", "chat-live"))
        assertEquals("", resolvePendingChatSessionId("", "chat-live"))
    }
}
