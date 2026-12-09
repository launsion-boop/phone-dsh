// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: BitmapFactory grayscale decoder for ScreenDiff.
package com.phonedsh.probe.control

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.phonedsh.venus.ScreenGrayscaleDecoder

/**
 * Android implementation of [ScreenGrayscaleDecoder] backed by [BitmapFactory] and BT.601 luma.
 * Always recycles native bitmaps in `try/finally` blocks to prevent native memory leaks.
 */
public class AndroidScreenGrayscaleDecoder : ScreenGrayscaleDecoder {
    override fun decodeGrayscale(bytes: ByteArray, width: Int, height: Int): ByteArray? {
        if (bytes.isEmpty() || width <= 0 || height <= 0) return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        try {
            val scaled = if (decoded.width == width && decoded.height == height) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, width, height, true)
            }
            try {
                val pixels = IntArray(width * height)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                val out = ByteArray(pixels.size)
                for (i in pixels.indices) {
                    val argb = pixels[i]
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    val luma = (299 * r + 587 * g + 114 * b + 500) / 1000
                    out[i] = luma.coerceIn(0, 255).toByte()
                }
                return out
            } finally {
                if (scaled !== decoded) {
                    scaled.recycle()
                }
            }
        } finally {
            decoded.recycle()
        }
    }
}
