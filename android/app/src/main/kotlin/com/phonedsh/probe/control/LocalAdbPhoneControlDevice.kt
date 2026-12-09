// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: PhoneControlDevice backed by local TCP/IP ADB.
package com.phonedsh.probe.control

import com.phonedsh.adb.AdbCommandExecuting
import com.phonedsh.adb.AdbEndpoint
import com.phonedsh.venus.PhoneAction
import com.phonedsh.venus.PhoneAgentError
import com.phonedsh.venus.PhoneControlDevice
import com.phonedsh.venus.PhoneFrame
import com.phonedsh.venus.VenusAction
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/**
 * Optional high-privilege [PhoneControlDevice] reusing `:net`'s [AdbCommandExecuting]
 * over local wireless/loopback TCP/IP ADB (default `127.0.0.1:5555`).
 *
 * Security invariants:
 * - Strict ASCII validation + POSIX single-quote escaping for `input text` (matching `AdbTools.kt`).
 * - Strict package regex validation before `monkey -p ...`.
 * - Cancellation / [stopCurrentTask] aborts the active coroutine, closing the ADB TCP socket.
 */
public class LocalAdbPhoneControlDevice(
    private val executor: AdbCommandExecuting,
    private val endpoint: AdbEndpoint = AdbEndpoint.of("127.0.0.1", 5555),
    defaultWidth: Int = 1080,
    defaultHeight: Int = 2400,
    private val commandTimeoutMs: Long = 15_000L,
) : PhoneControlDevice {

    private val frameCounter = AtomicInteger(0)
    private val activeJob = AtomicReference<Job?>(null)

    @Volatile
    private var screenWidth: Int = defaultWidth.coerceAtLeast(1)

    @Volatile
    private var screenHeight: Int = defaultHeight.coerceAtLeast(1)

    override suspend fun prepare() {
        val result = runShell("wm size", outputLimit = 65_536)
        if (result.exitCode != 0) {
            val err = String(result.stderr, Charsets.UTF_8).trim()
            throw PhoneAgentError("本地 ADB 连接失败：${err.ifEmpty { "exit=${result.exitCode}" }}")
        }
        parseWmSize(String(result.stdout, Charsets.UTF_8))?.let { (w, h) ->
            screenWidth = w
            screenHeight = h
        }
    }

    override suspend fun screenshot(afterFrame: Int?): PhoneFrame {
        val result = runShell("screencap -p", outputLimit = MAX_SCREENSHOT_BYTES)
        if (result.exitCode != 0 || result.stdout.isEmpty()) {
            val err = String(result.stderr, Charsets.UTF_8).trim()
            throw PhoneAgentError("ADB 截屏失败：${err.ifEmpty { "empty output" }}")
        }
        parsePngDimensions(result.stdout)?.let { (w, h) ->
            screenWidth = w
            screenHeight = h
        }
        return PhoneFrame(
            imageBytes = result.stdout,
            width = screenWidth,
            height = screenHeight,
            frame = frameCounter.incrementAndGet(),
            mimeType = PhoneFrame.detectMimeType(result.stdout),
        )
    }

    override suspend fun perform(action: PhoneAction): String {
        val command = buildCommand(action, screenWidth, screenHeight)
            ?: return "waited"
        val result = runShell(command, outputLimit = 65_536)
        if (result.exitCode != 0) {
            val err = String(result.stderr, Charsets.UTF_8).trim()
            throw PhoneAgentError("ADB 执行失败（exit=${result.exitCode}）：${err.ifEmpty { command }}")
        }
        return "adb: $command"
    }

    override fun stopCurrentTask() {
        activeJob.getAndSet(null)?.cancel(CancellationException("本地 ADB 控屏任务已急停"))
    }

    private suspend fun runShell(command: String, outputLimit: Int) = run {
        val job = currentCoroutineContext()[Job]
        activeJob.set(job)
        try {
            executor.shell(
                endpoint = endpoint,
                command = command,
                stdin = ByteArray(0),
                timeoutMillis = commandTimeoutMs,
                outputLimit = outputLimit,
            )
        } finally {
            activeJob.compareAndSet(job, null)
        }
    }

    public companion object {
        private const val MAX_SCREENSHOT_BYTES: Int = 10 * 1024 * 1024
        private val WM_SIZE_REGEX = Regex("""(\d+)x(\d+)""")
        private val PACKAGE_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")

        /** Builds the validated ADB shell command for [action], or `null` for no-op Wait/GetScreenshot. */
        public fun buildCommand(action: PhoneAction, width: Int, height: Int): String? {
            return when (action.name.lowercase()) {
                "click", "tap" -> {
                    val p = action.points.firstOrNull() ?: throw PhoneAgentError("Click 缺少目标坐标")
                    val (px, py) = VenusAction.toPixel(p, width, height)
                    "input tap $px $py"
                }
                "doubleclick" -> {
                    val p = action.points.firstOrNull() ?: throw PhoneAgentError("DoubleClick 缺少目标坐标")
                    val (px, py) = VenusAction.toPixel(p, width, height)
                    "input tap $px $py && input tap $px $py"
                }
                "longpress" -> {
                    val p = action.points.firstOrNull() ?: throw PhoneAgentError("LongPress 缺少目标坐标")
                    val (px, py) = VenusAction.toPixel(p, width, height)
                    "input swipe $px $py $px $py 1000"
                }
                "swipe" -> {
                    if (action.points.size < 2) throw PhoneAgentError("Swipe 缺少起止坐标")
                    val (x1, y1) = VenusAction.toPixel(action.points[0], width, height)
                    val (x2, y2) = VenusAction.toPixel(action.points[1], width, height)
                    "input swipe $x1 $y1 $x2 $y2 300"
                }
                "drag" -> {
                    if (action.points.size < 2) throw PhoneAgentError("Drag 缺少起止坐标")
                    val (x1, y1) = VenusAction.toPixel(action.points[0], width, height)
                    val (x2, y2) = VenusAction.toPixel(action.points[1], width, height)
                    "input swipe $x1 $y1 $x2 $y2 1000"
                }
                "scroll" -> {
                    val v = AccessibilityPhoneControlDevice.computeScrollVector(action, width, height)
                    "input swipe ${v[0]} ${v[1]} ${v[2]} ${v[3]} 300"
                }
                "type" -> {
                    val value = action.text
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    if (value.isEmpty() ||
                        bytes.size > 1000 ||
                        bytes.any { it < 32 || it > 126 } ||
                        value.contains("%s")
                    ) {
                        throw PhoneAgentError(
                            "本地 ADB 文本输入仅支持可打印 ASCII（≤1000 字节，不含 %s）；中文请使用无障碍控屏后端",
                        )
                    }
                    "input text ${posixQuote(value.replace(" ", "%s"))}"
                }
                "pressback" -> "input keyevent KEYCODE_BACK"
                "presshome" -> "input keyevent KEYCODE_HOME"
                "pressrecent" -> "input keyevent KEYCODE_APP_SWITCH"
                "pressenter" -> "input keyevent KEYCODE_ENTER"
                "launchapp", "launch" -> {
                    val pkg = action.text.trim()
                    if (pkg.length > 255 || !PACKAGE_REGEX.matches(pkg)) {
                        throw PhoneAgentError("本地 ADB 启动应用需要合法包名（如 com.android.settings）")
                    }
                    "monkey -p ${posixQuote(pkg)} -c android.intent.category.LAUNCHER 1"
                }
                "wait", "getscreenshot" -> null
                else -> throw PhoneAgentError("本地 ADB 不支持的控屏动作：${action.name}")
            }
        }

        internal fun posixQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        internal fun parseWmSize(output: String): Pair<Int, Int>? {
            // Prefer Override size when present, else last WxH match (e.g. Physical size).
            val lines = output.lines()
            val overrideLine = lines.firstOrNull { it.contains("Override", ignoreCase = true) }
            val candidate = overrideLine ?: lines.lastOrNull { WM_SIZE_REGEX.containsMatchIn(it) } ?: return null
            val match = WM_SIZE_REGEX.find(candidate) ?: return null
            val w = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..32_768 } ?: return null
            val h = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..32_768 } ?: return null
            return w to h
        }

        internal fun parsePngDimensions(bytes: ByteArray): Pair<Int, Int>? {
            if (bytes.size < 24 || PhoneFrame.detectMimeType(bytes) != "image/png") return null
            if (String(bytes, 12, 4, Charsets.US_ASCII) != "IHDR") return null
            fun readInt(offset: Int): Int =
                ((bytes[offset].toInt() and 0xFF) shl 24) or
                    ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                    (bytes[offset + 3].toInt() and 0xFF)
            val w = readInt(16)
            val h = readInt(20)
            return if (w in 1..32_768 && h in 1..32_768) w to h else null
        }
    }
}
