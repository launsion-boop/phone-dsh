// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.view.KeyEvent
import com.phonedsh.adb.TvMotionProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvMotionVolumeKeyTest {
    @Test
    fun volumeUpMapsToPrimaryAndSuppressesRepeats() {
        val events = mutableListOf<Pair<TvMotionProtocol.Button, Boolean>>()
        assertTrue(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0) { button, pressed ->
                events += button to pressed
            },
        )
        assertTrue(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 1) { button, pressed ->
                events += button to pressed
            },
        )
        assertTrue(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, 0) { button, pressed ->
                events += button to pressed
            },
        )
        assertEquals(
            listOf(
                TvMotionProtocol.Button.PRIMARY to true,
                TvMotionProtocol.Button.PRIMARY to false,
            ),
            events,
        )
    }

    @Test
    fun volumeDownMapsToSecondaryAndNonVolumeKeysPassThrough() {
        val events = mutableListOf<Pair<TvMotionProtocol.Button, Boolean>>()
        assertTrue(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0) { button, pressed ->
                events += button to pressed
            },
        )
        assertTrue(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP, 0) { button, pressed ->
                events += button to pressed
            },
        )
        assertFalse(
            handleTvMotionVolumeKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 0) { button, pressed ->
                events += button to pressed
            },
        )
        assertEquals(
            listOf(
                TvMotionProtocol.Button.SECONDARY to true,
                TvMotionProtocol.Button.SECONDARY to false,
            ),
            events,
        )
    }
}
