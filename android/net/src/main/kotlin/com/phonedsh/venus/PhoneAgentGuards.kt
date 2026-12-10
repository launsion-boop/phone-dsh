// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: ScreenDiff & LoopGuard preventing agent flailing.
package com.phonedsh.venus

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Decodes an encoded screenshot (PNG or JPEG) into a `[width] * [height]` unsigned 8-bit
 * grayscale thumbnail (row-major). Returns `null` when decoding fails.
 */
public fun interface ScreenGrayscaleDecoder {
    public fun decodeGrayscale(bytes: ByteArray, width: Int, height: Int): ByteArray?
}

/**
 * Mean absolute difference (0..255) of 36x52 grayscale thumbnails, mirrored from
 * `Sources/PhoneDSHVenus/IPhoneAgentGuards.swift`.
 *
 * `:net` is a pure JVM module that also runs on Android ART (where `javax.imageio` is absent).
 * [defaultDecoder] therefore uses a pure-Kotlin PNG decoder first and safely attempts reflective
 * `javax.imageio.ImageIO` on host JVMs, catching `LinkageError` / `ClassNotFoundException`.
 * Android `:app` injects `AndroidScreenGrayscaleDecoder` backed by `BitmapFactory`.
 */
public object ScreenDiff {
    public const val UNCHANGED_THRESHOLD: Double = 2.0
    public const val THUMB_WIDTH: Int = 36
    public const val THUMB_HEIGHT: Int = 52

    /**
     * Mean absolute difference of two pre-decoded unsigned grayscale buffers (`0..255`).
     * Uses `and 0xFF` to avoid signed-byte wraparound bugs.
     */
    public fun meanGray(a: ByteArray, b: ByteArray): Double? {
        if (a.isEmpty() || a.size != b.size) return null
        var sum = 0L
        for (i in a.indices) {
            val va = a[i].toInt() and 0xFF
            val vb = b[i].toInt() and 0xFF
            sum += abs(va - vb)
        }
        return sum.toDouble() / a.size.toDouble()
    }

    /** Returns the mean grayscale diff (0..255) or `null` if either image cannot be decoded. */
    public fun mean(
        a: ByteArray,
        b: ByteArray,
        decoder: ScreenGrayscaleDecoder = defaultDecoder,
    ): Double? {
        val pa = decoder.decodeGrayscale(a, THUMB_WIDTH, THUMB_HEIGHT) ?: return null
        val pb = decoder.decodeGrayscale(b, THUMB_WIDTH, THUMB_HEIGHT) ?: return null
        return meanGray(pa, pb)
    }

    /** Default pure-JVM decoder: pure-Kotlin PNG decoder + reflective host `ImageIO` fallback. */
    public val defaultDecoder: ScreenGrayscaleDecoder = ScreenGrayscaleDecoder { bytes, width, height ->
        if (bytes.isEmpty() || width <= 0 || height <= 0) {
            null
        } else {
            PurePngGrayscaleDecoder.decode(bytes, width, height)
                ?: ReflectiveImageIoGrayscaleDecoder.decode(bytes, width, height)
        }
    }
}

/**
 * Detects repeating or ping-ponging UI agent runs (`A, A, A` or `A, B, A, B` with `A != B`).
 * Mirrors `IPhoneLoopGuard` in `Sources/PhoneDSHVenus/IPhoneAgentGuards.swift`.
 */
public class LoopGuard {
    public sealed interface Verdict {
        public data object Proceed : Verdict
        public data class Nudge(public val prompt: String) : Verdict
        public data class Stop(public val reason: String) : Verdict
    }

    private val keys = ArrayList<String>()
    private val raws = ArrayList<String>()

    public var nudged: Boolean = false
        private set

    public fun record(action: PhoneAction): Verdict {
        keys.add(key(action))
        raws.add(action.raw)
        val n = keys.size
        val repeated = n >= 3 && keys[n - 1] == keys[n - 2] && keys[n - 2] == keys[n - 3]
        val pingPong = n >= 4 &&
            keys[n - 1] != keys[n - 2] &&
            keys[n - 1] == keys[n - 3] &&
            keys[n - 2] == keys[n - 4]
        if (!repeated && !pingPong) return Verdict.Proceed

        val what = if (repeated) {
            "repeated ${raws[n - 1]} three times"
        } else {
            "gone back and forth between ${raws[n - 2]} and ${raws[n - 1]} twice"
        }
        if (nudged) {
            val detail = if (repeated) raws[n - 1] else "${raws[n - 2]} ⇄ ${raws[n - 1]}"
            return Verdict.Stop("卡住了：反复执行同样的操作没有进展（$detail），已停止")
        }
        nudged = true
        keys.clear()
        raws.clear()
        return Verdict.Nudge(
            "You have $what without finishing, so you have already seen these screens. " +
                "If the current screenshot or one you just saw showed what the task asks for, " +
                "reply Answer or Finished now with that information, without navigating again. " +
                "Otherwise try something different.",
        )
    }

    public companion object {
        /** Actions differing by only a few points on screen bucket into the same key. */
        public fun key(action: PhoneAction): String {
            val parts = ArrayList<String>(action.points.size + 2)
            parts.add(action.name)
            for (point in action.points) {
                val bx = roundHalfAwayFromZero(point.x / 30.0)
                val by = roundHalfAwayFromZero(point.y / 30.0)
                parts.add("$bx,$by")
            }
            parts.add(action.text)
            return parts.joinToString("|")
        }

        /** Matches Swift `Double.rounded()` (half-away-from-zero, avoiding JVM banker's rounding). */
        internal fun roundHalfAwayFromZero(value: Double): Long {
            if (!value.isFinite()) return 0L
            return if (value >= 0.0) {
                floor(value + 0.5).toLong()
            } else {
                ceil(value - 0.5).toLong()
            }
        }
    }
}

/**
 * Pure-Kotlin 8-bit non-interlaced PNG decoder (Gray, RGB, GA, RGBA) using `java.util.zip.Inflater`.
 * Runs identically on Android ART and host JVM without `javax.imageio`.
 */
internal object PurePngGrayscaleDecoder {
    private val PNG_SIG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private const val MAX_DIM = 16_384
    private const val MAX_RAW_PIXELS = 24_000_000L

    fun decode(bytes: ByteArray, outW: Int, outH: Int): ByteArray? {
        if (bytes.size < 33) return null
        for (i in PNG_SIG.indices) {
            if (bytes[i] != PNG_SIG[i]) return null
        }
        var offset = 8
        var imgW = -1
        var imgH = -1
        var bitDepth = -1
        var colorType = -1
        var interlace = -1
        val idat = ByteArrayOutputStream()

        while (offset + 12 <= bytes.size) {
            val length = readIntBe(bytes, offset)
            if (length < 0 || offset + 12L + length > bytes.size) return null
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            val dataStart = offset + 8
            when (type) {
                "IHDR" -> {
                    if (length < 13) return null
                    imgW = readIntBe(bytes, dataStart)
                    imgH = readIntBe(bytes, dataStart + 4)
                    bitDepth = bytes[dataStart + 8].toInt() and 0xFF
                    colorType = bytes[dataStart + 9].toInt() and 0xFF
                    val compression = bytes[dataStart + 10].toInt() and 0xFF
                    val filter = bytes[dataStart + 11].toInt() and 0xFF
                    interlace = bytes[dataStart + 12].toInt() and 0xFF
                    if (imgW !in 1..MAX_DIM || imgH !in 1..MAX_DIM) return null
                    if (imgW.toLong() * imgH.toLong() > MAX_RAW_PIXELS) return null
                    if (bitDepth != 8 || compression != 0 || filter != 0 || interlace != 0) return null
                }
                "IDAT" -> idat.write(bytes, dataStart, length)
                "IEND" -> break
            }
            offset += 12 + length
        }
        if (imgW <= 0 || imgH <= 0) return null
        val bpp = when (colorType) {
            0 -> 1 // Grayscale
            2 -> 3 // RGB
            4 -> 2 // Grayscale + Alpha
            6 -> 4 // RGBA
            else -> return null
        }
        val stride = imgW * bpp
        val expectedRaw = (stride + 1).toLong() * imgH.toLong()
        if (expectedRaw > Int.MAX_VALUE) return null

        val raw = inflate(idat.toByteArray(), expectedRaw.toInt()) ?: return null
        if (raw.size < expectedRaw.toInt()) return null

        val prev = ByteArray(stride)
        val curr = ByteArray(stride)
        val gray = ByteArray(imgW * imgH)

        for (y in 0 until imgH) {
            val rowOffset = y * (stride + 1)
            val filterType = raw[rowOffset].toInt() and 0xFF
            for (x in 0 until stride) {
                val r = raw[rowOffset + 1 + x].toInt() and 0xFF
                val left = if (x >= bpp) curr[x - bpp].toInt() and 0xFF else 0
                val up = prev[x].toInt() and 0xFF
                val upLeft = if (x >= bpp) prev[x - bpp].toInt() and 0xFF else 0
                val recon = when (filterType) {
                    0 -> r
                    1 -> (r + left) and 0xFF
                    2 -> (r + up) and 0xFF
                    3 -> (r + ((left + up) ushr 1)) and 0xFF
                    4 -> (r + paeth(left, up, upLeft)) and 0xFF
                    else -> return null
                }
                curr[x] = recon.toByte()
            }
            val grayRow = y * imgW
            when (colorType) {
                0 -> {
                    for (px in 0 until imgW) {
                        gray[grayRow + px] = curr[px]
                    }
                }
                4 -> {
                    for (px in 0 until imgW) {
                        gray[grayRow + px] = curr[px * 2]
                    }
                }
                2, 6 -> {
                    for (px in 0 until imgW) {
                        val base = px * bpp
                        val r = curr[base].toInt() and 0xFF
                        val g = curr[base + 1].toInt() and 0xFF
                        val b = curr[base + 2].toInt() and 0xFF
                        val luma = (299 * r + 587 * g + 114 * b + 500) / 1000
                        gray[grayRow + px] = luma.coerceIn(0, 255).toByte()
                    }
                }
            }
            System.arraycopy(curr, 0, prev, 0, stride)
        }

        return downsampleGray(gray, imgW, imgH, outW, outH)
    }

    private fun inflate(compressed: ByteArray, expectedSize: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(minOf(expectedSize, 1024 * 1024))
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    if (out.size() + n > expectedSize + 1024) return null
                    out.write(buffer, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun readIntBe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    internal fun downsampleGray(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray {
        val out = ByteArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val y0 = (dy.toLong() * srcH / dstH).toInt().coerceIn(0, srcH - 1)
            val y1 = maxOf(y0 + 1, ((dy + 1).toLong() * srcH / dstH).toInt()).coerceIn(y0 + 1, srcH)
            for (dx in 0 until dstW) {
                val x0 = (dx.toLong() * srcW / dstW).toInt().coerceIn(0, srcW - 1)
                val x1 = maxOf(x0 + 1, ((dx + 1).toLong() * srcW / dstW).toInt()).coerceIn(x0 + 1, srcW)
                var sum = 0L
                var count = 0
                for (sy in y0 until y1) {
                    val row = sy * srcW
                    for (sx in x0 until x1) {
                        sum += src[row + sx].toInt() and 0xFF
                        count += 1
                    }
                }
                out[dy * dstW + dx] = (if (count > 0) (sum / count).toInt() else 0).coerceIn(0, 255).toByte()
            }
        }
        return out
    }
}

/**
 * Safe host-JVM fallback using reflection on `javax.imageio.ImageIO`.
 * Never throws `LinkageError` or `ClassNotFoundException` on Android ART.
 */
internal object ReflectiveImageIoGrayscaleDecoder {
    fun decode(bytes: ByteArray, outW: Int, outH: Int): ByteArray? {
        return try {
            val imageIoClass = Class.forName("javax.imageio.ImageIO")
            val readMethod = imageIoClass.getMethod("read", java.io.InputStream::class.java)
            val bufferedImage = readMethod.invoke(null, ByteArrayInputStream(bytes)) ?: return null
            val biClass = bufferedImage.javaClass
            val srcW = biClass.getMethod("getWidth").invoke(bufferedImage) as Int
            val srcH = biClass.getMethod("getHeight").invoke(bufferedImage) as Int
            if (srcW <= 0 || srcH <= 0) return null
            val getRgb = biClass.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val gray = ByteArray(outW * outH)
            for (dy in 0 until outH) {
                val sy = ((dy + 0.5) * srcH / outH).toInt().coerceIn(0, srcH - 1)
                for (dx in 0 until outW) {
                    val sx = ((dx + 0.5) * srcW / outW).toInt().coerceIn(0, srcW - 1)
                    val rgb = getRgb.invoke(bufferedImage, sx, sy) as Int
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    val luma = (299 * r + 587 * g + 114 * b + 500) / 1000
                    gray[dy * outW + dx] = luma.coerceIn(0, 255).toByte()
                }
            }
            gray
        } catch (_: Throwable) {
            null
        }
    }
}
