// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.phonedsh.adb.AdbClient
import com.phonedsh.adb.AdbCommandExecuting
import com.phonedsh.adb.AdbEndpoint
import com.phonedsh.adb.AdbFailure
import com.phonedsh.adb.AdbFailureKind
import com.phonedsh.adb.AdbTelemetry
import com.phonedsh.adb.TvAdbInputChannel
import com.phonedsh.ui.UiStrings
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.json.JSONObject
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class TvAdbConnectionState {
    DISCONNECTED,
    CONNECTING,
    AWAITING_AUTH,
    CONNECTED,
}

internal enum class TvAdbAction {
    CLEAR_TEXT,
    OPEN_SETTINGS,
    OPEN_WIFI,
    SLEEP,
    WAKEUP,
    LAUNCH,
    FORCE_STOP,
}

internal data class TvInstalledApp(
    val packageName: String,
    val label: String,
)

internal data class TvPlayOnTvApp(
    val id: String,
    val name: String,
    val type: String = "game", // "game" | "app"
)

internal data class TvAdbRemoteUiState(
    val host: String = "",
    val portText: String = "5555",
    val connectionState: TvAdbConnectionState = TvAdbConnectionState.DISCONNECTED,
    val deviceModel: String = "",
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val foregroundApp: String = "",
    val statusMessage: String = "",
    val toastMessage: String = "",
    val sendingText: Boolean = false,
    val screenshotBitmap: ImageBitmap? = null,
    val screenshotLoading: Boolean = false,
    val autoRefresh: Boolean = false,
    val installedApps: List<TvInstalledApp> = emptyList(),
    val playOnTvApps: List<TvPlayOnTvApp> = emptyList(),
    val appsLoading: Boolean = false,
    val appsLoaded: Boolean = false,
) {
    val connected: Boolean
        get() = connectionState == TvAdbConnectionState.CONNECTED

    val stateLabel: String
        get() = stateLabel(null)

    fun stateLabel(languageId: String?): String = when (connectionState) {
        TvAdbConnectionState.CONNECTED -> if (deviceModel.isNotEmpty()) deviceModel else UiStrings.settingsNativeText(languageId, "已连接", "Connected")
        TvAdbConnectionState.CONNECTING -> UiStrings.settingsNativeText(languageId, "连接中…", "Connecting…")
        TvAdbConnectionState.AWAITING_AUTH -> UiStrings.settingsNativeText(languageId, "请在电视点允许", "Allow on TV")
        TvAdbConnectionState.DISCONNECTED -> UiStrings.settingsNativeText(languageId, "未连接 ADB", "ADB Disconnected")
    }
}

/**
 * Pure ADB remote command builders & output parsers inspired by StudyOnTV's `TvRemoteService`.
 */
internal object TvAdbRemoteCommands {
    const val PLAYONTV_PACKAGE = "com.voicestick.tv"
    const val PLAYONTV_APPS_DIR = "/sdcard/Android/data/com.voicestick.tv/files/apps"
    val PACKAGE_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    val PLAYONTV_ID_RE = Regex("^[A-Za-z0-9._-]{1,64}$")
    val PROTECTED_PACKAGES = setOf("android", "com.android.systemui")

    val ALLOWED_KEYCODES: Set<Int> = setOf(
        3,   // HOME
        4,   // BACK
        19,  // DPAD_UP
        20,  // DPAD_DOWN
        21,  // DPAD_LEFT
        22,  // DPAD_RIGHT
        23,  // DPAD_CENTER (OK)
        24,  // VOLUME_UP
        25,  // VOLUME_DOWN
        26,  // POWER
        66,  // ENTER
        67,  // DEL
        82,  // MENU
        84,  // SEARCH
        85,  // MEDIA_PLAY_PAUSE
        89,  // MEDIA_REWIND
        90,  // MEDIA_FAST_FORWARD
        123, // MOVE_END
        164, // VOLUME_MUTE
        166, // CHANNEL_UP
        167, // CHANNEL_DOWN
        176, // SETTINGS
        187, // APP_SWITCH
        223, // SLEEP
        224, // WAKEUP
        279, // PASTE
    )

    fun normalizeHost(raw: String): String {
        val trimmed = raw.trim()
        val colon = trimmed.lastIndexOf(':')
        return if (colon > 0 && !trimmed.contains(']')) trimmed.substring(0, colon) else trimmed
    }

    fun parsePort(raw: String, fallback: Int = 5555): Int =
        raw.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: fallback

    fun keyEventCommand(keyCode: Int): String {
        require(keyCode in ALLOWED_KEYCODES) { "不支持的遥控器按键：$keyCode" }
        return "input keyevent $keyCode"
    }

    fun tapCommand(xRatio: Double, yRatio: Double, width: Int, height: Int): String {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val x = (xRatio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val y = (yRatio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        return "input tap $x $y"
    }

    fun swipeCommand(
        x1Ratio: Double,
        y1Ratio: Double,
        x2Ratio: Double,
        y2Ratio: Double,
        durationMs: Int,
        width: Int,
        height: Int,
    ): String {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val x1 = (x1Ratio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val y1 = (y1Ratio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        val x2 = (x2Ratio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val y2 = (y2Ratio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        val dur = durationMs.coerceIn(120, 1200)
        return "input swipe $x1 $y1 $x2 $y2 $dur"
    }

    fun encodeAsciiForInputText(text: String): String {
        val sb = StringBuilder("'")
        for (ch in text) {
            when (ch) {
                ' ' -> sb.append("%s")
                '\'' -> sb.append("'\\''")
                else -> sb.append(ch)
            }
        }
        sb.append('\'')
        return sb.toString()
    }

    fun inputTextCommand(text: String, submit: Boolean): String {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "请输入要发送的文字" }
        require(clean.length <= 500) { "单次发送文字不能超过 500 字" }
        require(clean.all { it.code in 0x20..0x7E } && !clean.contains("%s")) {
            "ADB 直输目前支持英文和数字，中文请在电视输入法中输入"
        }
        val escaped = encodeAsciiForInputText(clean)
        return if (submit) "input text $escaped && input keyevent 66" else "input text $escaped"
    }

    fun validatePackage(raw: String): String {
        val pkg = raw.trim()
        require(pkg.length in 3..200 && PACKAGE_RE.matches(pkg)) { "无效的应用包名" }
        return pkg
    }

    fun actionCommand(action: TvAdbAction, packageName: String = ""): String = when (action) {
        TvAdbAction.CLEAR_TEXT ->
            "input keyevent 123 && input keyevent 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67"
        TvAdbAction.OPEN_SETTINGS -> "am start -a android.settings.SETTINGS"
        TvAdbAction.OPEN_WIFI -> "am start -a android.settings.WIFI_SETTINGS"
        TvAdbAction.SLEEP -> "input keyevent 223"
        TvAdbAction.WAKEUP -> "input keyevent 224"
        TvAdbAction.LAUNCH -> {
            val pkg = validatePackage(packageName)
            "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
        }
        TvAdbAction.FORCE_STOP -> {
            val pkg = validatePackage(packageName)
            require(pkg !in PROTECTED_PACKAGES) { "为防止失控，不允许强停系统核心进程" }
            "am force-stop $pkg"
        }
    }

    fun parseScreenSize(output: String): Pair<Int, Int>? {
        val match = Regex("(\\d+)x(\\d+)").findAll(output).lastOrNull() ?: return null
        val w = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val h = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return w to h
    }

    fun parseForegroundPackage(output: String): String {
        val line = output.lineSequence()
            .firstOrNull { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }
            ?: output
        val match = Regex("([A-Za-z][A-Za-z0-9_]*\\.[A-Za-z0-9_.]+)/").find(line)
        return match?.groupValues?.get(1).orEmpty()
    }

    fun parsePackageList(output: String): List<TvInstalledApp> =
        output.lineSequence()
            .map { it.trim().removePrefix("package:").trim() }
            .filter { PACKAGE_RE.matches(it) }
            .distinct()
            .sorted()
            .map { pkg -> TvInstalledApp(packageName = pkg, label = friendlyAppLabel(pkg)) }
            .toList()

    fun friendlyAppLabel(packageName: String): String {
        val parts = packageName.split('.').filter { it.isNotBlank() }
        val tail = parts.lastOrNull() ?: return packageName
        val chosen = if (tail.equals("tv", ignoreCase = true) || tail.equals("android", ignoreCase = true)) {
            parts.getOrNull(parts.lastIndex - 1) ?: tail
        } else {
            tail
        }
        return chosen.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    fun isValidPlayOnTvId(raw: String): Boolean {
        val id = raw.trim()
        return PLAYONTV_ID_RE.matches(id) && id != "." && id != ".."
    }

    fun playOnTvHomeCommand(): String =
        "am start -a android.intent.action.VIEW -d 'playontv://home'"

    /**
     * Captures TV screen as PNG. Writes to a temporary regular file first (with `-d 0` fallback)
     * because some Android 8/9 TV vendor `screencap` builds exit 1 with 0 bytes when stdout is a
     * `shell,v2,raw:` socketpair; falls back to direct stdout preserving stderr for diagnostics.
     */
    fun screenshotCommand(): String =
        "p=/data/local/tmp/.pdsh_cap_\$\$.png; trap 'rm -f \"\$p\"' EXIT; " +
            "if (screencap -p \"\$p\" 2>/dev/null || screencap -p -d 0 \"\$p\" 2>/dev/null) && [ -s \"\$p\" ]; then " +
            "cat \"\$p\"; else screencap -p || screencap -p -d 0; fi"

    fun playOnTvOpenAppCommand(rawAppId: String): String {
        val id = rawAppId.trim()
        require(isValidPlayOnTvId(id)) { "无效的 PlayOnTV 应用 ID" }
        return "am start -a android.intent.action.VIEW -d 'playontv://open/$id'"
    }

    fun playOnTvOpenUrlCommand(rawUrl: String): String {
        val clean = rawUrl.trim()
        require(clean.startsWith("http://") || clean.startsWith("https://")) {
            "请输入以 http:// 或 https:// 开头的网页地址"
        }
        require(clean.length <= 1500 && clean.none { it.isISOControl() || it.isWhitespace() }) {
            "网页地址格式无效"
        }
        val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        return "am start -a android.intent.action.VIEW -d 'playontv://url?src=$encoded'"
    }

    fun playOnTvDeleteAppCommand(rawAppId: String): String {
        val id = rawAppId.trim()
        require(isValidPlayOnTvId(id)) { "无效的 PlayOnTV 应用 ID" }
        return "rm -rf -- '$PLAYONTV_APPS_DIR/$id' && ${playOnTvHomeCommand()}"
    }

    fun playOnTvDsuSubscribeCommand(rawHost: String, port: Int = 26760): String {
        val host = normalizeHost(rawHost)
        require(host.isNotEmpty() && host.length <= 253 && host.none { it.isWhitespace() || it in "'\"/\\@?#" }) {
            "无效的 DSU 服务器地址"
        }
        val safePort = port.coerceIn(1, 65535)
        return "am start -a android.intent.action.VIEW -d 'playontv://dsu?host=$host&port=$safePort'"
    }

    fun playOnTvListAppsCommand(): String =
        "d='$PLAYONTV_APPS_DIR'; if [ -d \"\$d\" ]; then for p in \"\$d\"/*; do [ -d \"\$p\" ] || continue; id=\${p##*/}; if [ -f \"\$p/playontv.json\" ]; then printf '__PDSH_APP__:%s\\n' \"\$id\"; cat \"\$p/playontv.json\"; printf '\\n__PDSH_APP_END__\\n'; elif [ -f \"\$p/index.html\" ]; then printf '__PDSH_APP__:%s\\n{\"type\":\"app\"}\\n__PDSH_APP_END__\\n' \"\$id\"; fi; done; fi"

    fun parsePlayOnTvApps(output: String): List<TvPlayOnTvApp> {
        val result = ArrayList<TvPlayOnTvApp>()
        val seen = HashSet<String>()
        val blocks = output.split("__PDSH_APP__:")
        for (i in 1 until blocks.size) {
            val block = blocks[i].substringBefore("__PDSH_APP_END__")
            val nl = block.indexOf('\n')
            val id = (if (nl >= 0) block.substring(0, nl) else block).trim()
            if (!isValidPlayOnTvId(id) || !seen.add(id)) continue
            val jsonBody = if (nl >= 0) block.substring(nl + 1).trim() else ""
            var name = id
            var type = "app"
            if (jsonBody.startsWith("{")) {
                runCatching {
                    val obj = JSONObject(jsonBody)
                    name = obj.optString("name", obj.optString("title", id)).trim().ifEmpty { id }
                    type = obj.optString("type", "game").trim().lowercase().let { if (it == "app") "app" else "game" }
                }
            }
            result.add(TvPlayOnTvApp(id = id, name = name, type = type))
        }
        return result
    }
}

/**
 * Serialized LAN TCP/IP ADB TV remote controller.
 *
 * Classic `adbd` over TCP (`adb tcpip 5555`) accepts one active client at a time,
 * so every shell call runs under [adbMutex] and silent auto-refresh uses `tryLock`
 * so interactive key presses always take priority.
 */
internal class TvAdbRemoteController(
    private val adbClient: AdbCommandExecuting,
    initialHost: String,
    initialPort: Int,
    private val inputChannel: TvAdbInputChannel? = (adbClient as? AdbClient)?.createInputChannel(),
    private val languageId: String? = null,
) {
    private fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adbMutex = Mutex()
    private var autoRefreshJob: Job? = null
    private var toastClearJob: Job? = null

    private val _state = MutableStateFlow(
        TvAdbRemoteUiState(
            host = TvAdbRemoteCommands.normalizeHost(initialHost),
            portText = initialPort.coerceIn(1, 65535).toString(),
        ),
    )
    val state: StateFlow<TvAdbRemoteUiState> = _state.asStateFlow()

    fun updateHost(host: String) {
        _state.update { it.copy(host = host) }
    }

    fun updatePort(portText: String) {
        _state.update { it.copy(portText = portText.filter { ch -> ch.isDigit() }.take(5)) }
    }

    fun closeFastInput() {
        val ch = inputChannel ?: return
        scope.launch { runCatching { ch.close() } }
    }

    private fun resolveEndpoint(): AdbEndpoint? {
        val host = TvAdbRemoteCommands.normalizeHost(_state.value.host)
        if (host.isEmpty()) return null
        val port = TvAdbRemoteCommands.parsePort(_state.value.portText)
        return runCatching { AdbEndpoint.of(host, port) }.getOrNull()
    }

    fun connect(silent: Boolean = false) {
        val endpoint = resolveEndpoint()
        if (endpoint == null) {
            _state.update {
                it.copy(
                    connectionState = TvAdbConnectionState.DISCONNECTED,
                    statusMessage = t("请先填写电视局域网 IP 地址", "Enter TV LAN IP address first"),
                )
            }
            return
        }
        scope.launch {
            _state.update {
                it.copy(
                    host = endpoint.host,
                    portText = endpoint.port.toString(),
                    connectionState = TvAdbConnectionState.CONNECTING,
                    statusMessage = if (silent) it.statusMessage else "",
                )
            }
            try {
                inputChannel?.reset(endpoint)
                val res = adbMutex.withLock {
                    adbClient.shell(
                        endpoint = endpoint,
                        command = "getprop ro.product.model; echo __PDSH_SIZE__; wm size; echo __PDSH_FG__; dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                        timeoutMillis = 8_000,
                        outputLimit = 64 * 1024,
                    )
                }
                val text = String(res.stdout, StandardCharsets.UTF_8)
                val parts = text.split("__PDSH_SIZE__")
                val model = parts.getOrNull(0)?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }.orEmpty()
                val rest = parts.getOrNull(1).orEmpty().split("__PDSH_FG__")
                val size = TvAdbRemoteCommands.parseScreenSize(rest.getOrNull(0).orEmpty())
                val fg = TvAdbRemoteCommands.parseForegroundPackage(rest.getOrNull(1).orEmpty())
                _state.update {
                    it.copy(
                        connectionState = TvAdbConnectionState.CONNECTED,
                        deviceModel = model,
                        screenWidth = size?.first ?: it.screenWidth,
                        screenHeight = size?.second ?: it.screenHeight,
                        foregroundApp = fg,
                        statusMessage = "",
                    )
                }
                inputChannel?.warmUp(endpoint)
                if (!silent) showToast(t("ADB 遥控已连接", "ADB remote connected"))
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "tv_remote.connect",
                        mapOf("ok" to true, "host" to endpoint.host, "port" to endpoint.port, "model" to model),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("连接 ADB 失败", "ADB connect failed"))
            }
        }
    }

    fun sendKey(keyCode: Int) {
        val cmd = runCatching { TvAdbRemoteCommands.keyEventCommand(keyCode) }.getOrElse {
            showToast(it.message ?: t("不支持的按键", "Unsupported key"))
            return
        }
        val endpoint = resolveEndpoint() ?: run {
            showToast(t("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        scope.launch {
            try {
                val fastOk = inputChannel?.sendKey(endpoint, keyCode) == true
                if (!fastOk) {
                    adbMutex.withLock {
                        adbClient.shell(
                            endpoint = endpoint,
                            command = cmd,
                            timeoutMillis = 5_000,
                            outputLimit = 8 * 1024,
                        )
                    }
                }
                if (!_state.value.connected) {
                    _state.update { it.copy(connectionState = TvAdbConnectionState.CONNECTED, statusMessage = "") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("发送按键失败", "Key failed"))
            }
        }
    }

    fun sendText(text: String, submit: Boolean, onSent: () -> Unit) {
        val cmd = runCatching { TvAdbRemoteCommands.inputTextCommand(text, submit) }.getOrElse {
            showToast(it.message ?: t("无法发送文字", "Unable to send text"))
            return
        }
        val endpoint = resolveEndpoint() ?: run {
            showToast(t("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        scope.launch {
            _state.update { it.copy(sendingText = true) }
            try {
                adbMutex.withLock {
                    adbClient.shell(
                        endpoint = endpoint,
                        command = cmd,
                        timeoutMillis = 6_000,
                        outputLimit = 8 * 1024,
                    )
                }
                onSent()
                showToast(
                    if (submit) t("已发送并确认", "Sent & submitted") else t("已发送到电视", "Sent to TV"),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("发送文字失败", "Send text failed"))
            } finally {
                _state.update { it.copy(sendingText = false) }
            }
        }
    }

    fun runAction(action: TvAdbAction, packageName: String = "", successToast: String? = null) {
        val cmd = runCatching { TvAdbRemoteCommands.actionCommand(action, packageName) }.getOrElse {
            showToast(it.message ?: t("指令无效", "Invalid command"))
            return
        }
        val endpoint = resolveEndpoint() ?: run {
            showToast(t("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        scope.launch {
            try {
                adbMutex.withLock {
                    adbClient.shell(
                        endpoint = endpoint,
                        command = cmd,
                        timeoutMillis = 8_000,
                        outputLimit = 16 * 1024,
                    )
                }
                if (!successToast.isNullOrEmpty()) showToast(successToast)
                if (action == TvAdbAction.LAUNCH || action == TvAdbAction.FORCE_STOP) {
                    delay(450)
                    refreshForegroundApp()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("执行失败", "Action failed"))
            }
        }
    }

    fun captureScreenshot(silent: Boolean = false) {
        val endpoint = resolveEndpoint() ?: return
        scope.launch {
            if (silent && !adbMutex.tryLock()) return@launch
            if (!silent) {
                _state.update { it.copy(screenshotLoading = true) }
            }
            var locked = silent
            try {
                if (!locked) {
                    adbMutex.lock()
                    locked = true
                }
                val res = adbClient.shell(
                    endpoint = endpoint,
                    command = TvAdbRemoteCommands.screenshotCommand(),
                    timeoutMillis = 15_000,
                    outputLimit = 16 * 1024 * 1024,
                )
                val decoded = withContext(Dispatchers.Default) {
                    decodeScreenshot(res.stdout)
                }
                if (decoded != null) {
                    _state.update {
                        it.copy(
                            connectionState = TvAdbConnectionState.CONNECTED,
                            screenshotBitmap = decoded.bitmap,
                            screenWidth = decoded.origWidth,
                            screenHeight = decoded.origHeight,
                            statusMessage = "",
                        )
                    }
                } else if (!silent) {
                    val errDetail = String(res.stderr, StandardCharsets.UTF_8).trim()
                    showToast(
                        if (errDetail.isEmpty()) {
                            t("截屏数据为空（可能当前电视界面受保护或不支持截屏）", "Empty screenshot (protected screen or unsupported)")
                        } else {
                            t("截屏失败：${errDetail.take(100)}", "Screenshot failed: ${errDetail.take(100)}")
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!silent) handleAdbError(e, prefix = t("获取画面失败", "Screenshot failed"))
            } finally {
                if (locked) adbMutex.unlock()
                if (!silent) _state.update { it.copy(screenshotLoading = false) }
            }
        }
    }

    fun tapScreen(xRatio: Double, yRatio: Double) {
        val endpoint = resolveEndpoint() ?: return
        val st = _state.value
        val w = st.screenWidth.takeIf { it > 0 } ?: 1920
        val h = st.screenHeight.takeIf { it > 0 } ?: 1080
        val px = (xRatio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val py = (yRatio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        val cmd = TvAdbRemoteCommands.tapCommand(xRatio, yRatio, w, h)
        scope.launch {
            try {
                val fastOk = inputChannel?.sendTap(endpoint, px, py) == true
                if (!fastOk) {
                    adbMutex.withLock {
                        adbClient.shell(endpoint = endpoint, command = cmd, timeoutMillis = 5_000, outputLimit = 8 * 1024)
                    }
                }
                delay(550)
                captureScreenshot(silent = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("点击画面失败", "Tap failed"))
            }
        }
    }

    fun swipeScreen(x1Ratio: Double, y1Ratio: Double, x2Ratio: Double, y2Ratio: Double, durationMs: Int) {
        val endpoint = resolveEndpoint() ?: return
        val st = _state.value
        val w = st.screenWidth.takeIf { it > 0 } ?: 1920
        val h = st.screenHeight.takeIf { it > 0 } ?: 1080
        val sx = (x1Ratio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val sy = (y1Ratio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        val ex = (x2Ratio.coerceIn(0.0, 1.0) * w).roundToInt().coerceIn(0, w - 1)
        val ey = (y2Ratio.coerceIn(0.0, 1.0) * h).roundToInt().coerceIn(0, h - 1)
        val dur = durationMs.coerceIn(120, 1200)
        val cmd = TvAdbRemoteCommands.swipeCommand(x1Ratio, y1Ratio, x2Ratio, y2Ratio, dur, w, h)
        scope.launch {
            try {
                val fastOk = inputChannel?.sendSwipe(endpoint, sx, sy, ex, ey, dur) == true
                if (!fastOk) {
                    adbMutex.withLock {
                        adbClient.shell(endpoint = endpoint, command = cmd, timeoutMillis = 6_000, outputLimit = 8 * 1024)
                    }
                }
                delay(550)
                captureScreenshot(silent = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("滑动画面失败", "Swipe failed"))
            }
        }
    }

    fun setAutoRefresh(enabled: Boolean) {
        _state.update { it.copy(autoRefresh = enabled) }
        autoRefreshJob?.cancel()
        autoRefreshJob = null
        if (enabled) {
            autoRefreshJob = scope.launch {
                while (isActive) {
                    delay(2_000)
                    if (_state.value.connected) {
                        captureScreenshot(silent = true)
                    }
                }
            }
        }
    }

    fun stopAutoRefresh() {
        autoRefreshJob?.cancel()
        autoRefreshJob = null
        if (_state.value.autoRefresh) {
            _state.update { it.copy(autoRefresh = false) }
        }
    }

    fun openPlayOnTvHome() {
        runPlayOnTvShell(
            TvAdbRemoteCommands.playOnTvHomeCommand(),
            t("已打开 PlayOnTV 大厅", "Opened PlayOnTV lobby"),
        )
    }

    fun openPlayOnTvApp(app: TvPlayOnTvApp) {
        val cmd = runCatching { TvAdbRemoteCommands.playOnTvOpenAppCommand(app.id) }.getOrElse {
            showToast(it.message ?: t("无效的应用 ID", "Invalid app ID"))
            return
        }
        runPlayOnTvShell(cmd, t("已在电视启动 ${app.name}", "Launched ${app.name}"))
    }

    fun openPlayOnTvUrl(rawUrl: String, onSent: () -> Unit) {
        val cmd = runCatching { TvAdbRemoteCommands.playOnTvOpenUrlCommand(rawUrl) }.getOrElse {
            showToast(it.message ?: t("网址格式无效", "Invalid URL format"))
            return
        }
        runPlayOnTvShell(cmd, t("已在 PlayOnTV 打开网页", "Opened URL in PlayOnTV"), onSuccess = onSent)
    }

    fun deletePlayOnTvApp(app: TvPlayOnTvApp) {
        val cmd = runCatching { TvAdbRemoteCommands.playOnTvDeleteAppCommand(app.id) }.getOrElse {
            showToast(it.message ?: t("无效的应用 ID", "Invalid app ID"))
            return
        }
        runPlayOnTvShell(cmd, t("已删除 ${app.name}", "Deleted ${app.name}")) {
            _state.update { st -> st.copy(playOnTvApps = st.playOnTvApps.filterNot { it.id == app.id }) }
        }
    }

    private fun runPlayOnTvShell(command: String, successToast: String, onSuccess: (() -> Unit)? = null) {
        val endpoint = resolveEndpoint() ?: run {
            showToast(t("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        scope.launch {
            try {
                adbMutex.withLock {
                    adbClient.shell(
                        endpoint = endpoint,
                        command = command,
                        timeoutMillis = 8_000,
                        outputLimit = 16 * 1024,
                    )
                }
                onSuccess?.invoke()
                showToast(successToast)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("PlayOnTV 指令失败", "PlayOnTV command failed"))
            }
        }
    }

    fun loadInstalledApps(force: Boolean = false) {
        if (!force && (_state.value.appsLoaded || _state.value.appsLoading)) return
        val endpoint = resolveEndpoint() ?: return
        scope.launch {
            _state.update { it.copy(appsLoading = true) }
            try {
                val (appsOut, playOnTvOut, fgOut) = adbMutex.withLock {
                    val pkgRes = adbClient.shell(
                        endpoint = endpoint,
                        command = "pm list packages -3",
                        timeoutMillis = 10_000,
                        outputLimit = 256 * 1024,
                    )
                    val playRes = runCatching {
                        adbClient.shell(
                            endpoint = endpoint,
                            command = TvAdbRemoteCommands.playOnTvListAppsCommand(),
                            timeoutMillis = 6_000,
                            outputLimit = 64 * 1024,
                        )
                    }.getOrNull()
                    val fgRes = runCatching {
                        adbClient.shell(
                            endpoint = endpoint,
                            command = "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                            timeoutMillis = 5_000,
                            outputLimit = 32 * 1024,
                        )
                    }.getOrNull()
                    Triple(
                        String(pkgRes.stdout, StandardCharsets.UTF_8),
                        playRes?.stdout?.let { String(it, StandardCharsets.UTF_8) }.orEmpty(),
                        fgRes?.stdout?.let { String(it, StandardCharsets.UTF_8) }.orEmpty(),
                    )
                }
                val apps = TvAdbRemoteCommands.parsePackageList(appsOut)
                val playApps = TvAdbRemoteCommands.parsePlayOnTvApps(playOnTvOut)
                val fg = TvAdbRemoteCommands.parseForegroundPackage(fgOut)
                _state.update {
                    it.copy(
                        installedApps = apps,
                        playOnTvApps = playApps,
                        appsLoaded = true,
                        foregroundApp = fg.ifEmpty { it.foregroundApp },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleAdbError(e, prefix = t("读取应用列表失败", "Failed to list apps"))
            } finally {
                _state.update { it.copy(appsLoading = false) }
            }
        }
    }

    fun refreshForegroundApp() {
        val endpoint = resolveEndpoint() ?: return
        scope.launch {
            if (!adbMutex.tryLock()) return@launch
            try {
                val res = adbClient.shell(
                    endpoint = endpoint,
                    command = "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                    timeoutMillis = 5_000,
                    outputLimit = 32 * 1024,
                )
                val fg = TvAdbRemoteCommands.parseForegroundPackage(String(res.stdout, StandardCharsets.UTF_8))
                if (fg.isNotEmpty()) {
                    _state.update { it.copy(foregroundApp = fg) }
                }
            } catch (_: Exception) {
            } finally {
                adbMutex.unlock()
            }
        }
    }

    fun dispose() {
        autoRefreshJob?.cancel()
        toastClearJob?.cancel()
        inputChannel?.destroy()
        scope.cancel()
    }

    private fun handleAdbError(e: Exception, prefix: String) {
        val kind = (e as? AdbFailure)?.kind
        val raw = e.message.orEmpty()
        val awaiting = kind == AdbFailureKind.UNAUTHORIZED ||
            raw.contains("authoriz", ignoreCase = true) ||
            raw.contains("允许")
        val msg = when {
            awaiting -> t("请在电视屏幕上点「一律允许」后重试", "Tap Allow on the TV screen and retry")
            raw.isNotEmpty() -> "$prefix：$raw"
            else -> prefix
        }
        _state.update {
            it.copy(
                connectionState = if (awaiting) TvAdbConnectionState.AWAITING_AUTH else TvAdbConnectionState.DISCONNECTED,
                statusMessage = msg,
            )
        }
        showToast(msg)
    }

    private fun showToast(message: String) {
        _state.update { it.copy(toastMessage = message) }
        toastClearJob?.cancel()
        toastClearJob = scope.launch {
            delay(2_200)
            _state.update { if (it.toastMessage == message) it.copy(toastMessage = "") else it }
        }
    }

    private data class DecodedScreen(
        val bitmap: ImageBitmap,
        val origWidth: Int,
        val origHeight: Int,
    )

    private fun decodeScreenshot(rawPng: ByteArray): DecodedScreen? {
        if (rawPng.size < 64) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawPng, 0, rawPng.size, bounds)
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        if (origW <= 0 || origH <= 0) return null

        var sample = 1
        while (maxOf(origW / sample, origH / sample) > SCREENSHOT_MAX_DIM * 2) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(
            rawPng,
            0,
            rawPng.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        return DecodedScreen(bmp.asImageBitmap(), origW, origH)
    }

    private companion object {
        const val SCREENSHOT_MAX_DIM = 960
    }
}
