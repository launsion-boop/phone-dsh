// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: Android native AccessibilityService control backend.
package com.phonedsh.probe.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.phonedsh.venus.PhoneAgentError
import com.phonedsh.venus.PhoneFrame
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Seam between [AccessibilityPhoneControlDevice] and the system [AccessibilityPhoneControlService].
 * Allows deterministic JVM unit tests without a running Android AccessibilityService.
 */
public interface AccessibilityControlBridge {
    public val isServiceConnected: Boolean
    public fun beginTask(taskToken: String): Boolean
    public fun endTask(taskToken: String)
    public fun stopCurrentTask()
    public suspend fun captureScreenshot(taskToken: String): PhoneFrame
    public suspend fun readUiTreeSummary(taskToken: String): String
    public suspend fun dispatchTap(taskToken: String, x: Float, y: Float, durationMs: Long = 80L)
    public suspend fun dispatchDoubleTap(taskToken: String, x: Float, y: Float)
    public suspend fun dispatchLongPress(taskToken: String, x: Float, y: Float, durationMs: Long = 1000L)
    public suspend fun dispatchSwipe(
        taskToken: String,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 300L,
    )
    public suspend fun performSystemAction(taskToken: String, globalAction: Int): Boolean
    public suspend fun inputText(taskToken: String, text: String): Boolean
    public fun screenSize(): Pair<Int, Int>
    public fun launchApp(appNameOrPackage: String): Boolean
}

/**
 * Explicit deny-list of sensitive applications and system security/credential surfaces
 * that [AccessibilityPhoneControlService] must never screenshot, inspect, drive, or launch.
 */
public object SensitiveAppPolicy {
    private val DENIED_EXACT_PACKAGES: Set<String> = setOf(
        // Password managers & authenticators
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "com.x8bit.bitwarden.beta",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        "com.dashlane",
        "com.lastpass.lpandroid",
        "com.lastpass.authenticator",
        "com.enpass.android",
        "com.keepersecurity.android",
        "com.nordpass.android",
        "proton.android.pass",
        "com.authy.authy",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.android.credentialmanager",
        // Payment & wallet apps
        "com.eg.android.alipaygphone",
        "com.unionpay",
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay",
        "com.huawei.wallet",
        "com.mipay.wallet",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        // Major banking apps
        "com.icbc",
        "com.icbc.im",
        "com.chinamworld.main",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "cmb.pb",
        "com.bankcomm.bankcomm",
        "com.pingan.paces.ccms",
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.htsu.hsbcpersonalbanking",
        "com.barclays.android.barclaysmobilebanking",
        "com.revolut.revolut",
        "co.uk.getmondo",
        "com.nu.production",
        // System credential, permission, and package-installer surfaces
        "com.android.keychain",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
    )

    private val DENIED_PACKAGE_PREFIXES: List<String> = listOf(
        "keepass2android.",
        "com.kunzisoft.keepass.",
        "com.agilebits.onepassword.",
        "com.onepassword.",
        "com.x8bit.bitwarden.",
        "com.android.systemui.biometrics",
        "com.google.android.gms.auth",
        "com.google.android.gms.fido",
        "com.google.android.gms.credential",
    )

    private val SENSITIVE_PACKAGE_SEGMENTS: Set<String> = setOf(
        "bank",
        "banking",
        "ebank",
        "mbank",
        "mobilebank",
        "netbank",
        "password",
        "passman",
        "keepass",
        "bitwarden",
        "1password",
        "onepassword",
        "lastpass",
        "dashlane",
        "authenticator",
        "keychain",
        "biometric",
        "wallet",
        "spay",
        "alipay",
        "unionpay",
    )

    private val SETTINGS_PACKAGES: Set<String> = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.huawei.systemmanager",
        "com.samsung.android.lool",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.vivo.permissionmanager",
    )

    private val SENSITIVE_SETTINGS_KEYWORDS: List<String> = listOf(
        "security",
        "biometric",
        "fingerprint",
        "face",
        "lockscreen",
        "chooselock",
        "confirmlock",
        "password",
        "credential",
        "cryptkeeper",
        "trustagent",
        "deviceadmin",
        "accessibility",
        "keyguard",
        "passkey",
        "autofill",
        "screenlock",
        "pin",
        "pattern",
    )

    public fun isSensitivePackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg in DENIED_EXACT_PACKAGES) return true
        if (DENIED_PACKAGE_PREFIXES.any { pkg.startsWith(it) }) return true
        val segments = pkg.split('.', '_', '-')
        return segments.any { it in SENSITIVE_PACKAGE_SEGMENTS }
    }

    public fun isSensitiveSettingsSurface(packageName: String?, className: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg !in SETTINGS_PACKAGES) return false
        val cls = className?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (cls.isEmpty()) return false
        return SENSITIVE_SETTINGS_KEYWORDS.any { cls.contains(it) }
    }

    /**
     * Returns `null` when [packageName]/[className] is permitted for automated control,
     * or a user-facing denial reason when blocked by the sensitive-app policy.
     */
    public fun blockedReason(packageName: String?, className: String? = null): String? {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        if (isSensitivePackage(pkg)) {
            return "出于安全保护，已拒绝在敏感应用（$pkg，如银行/密码管理/支付/系统凭证）中执行截屏或控屏操作 (blocked sensitive package: $pkg)"
        }
        if (isSensitiveSettingsSurface(pkg, className)) {
            return "出于安全保护，已拒绝在系统安全/生物识别/锁屏设置页面（${className.orEmpty()}）中执行截屏或控屏操作 (blocked sensitive settings activity)"
        }
        return null
    }
}

/**
 * Android native AccessibilityService for zero-peripheral visual screen control.
 *
 * Security invariants:
 * - [onAccessibilityEvent] only tracks the active foreground package/class from
 *   `TYPE_WINDOW_STATE_CHANGED` for [SensitiveAppPolicy] enforcement (zero content collection).
 * - Every screenshot, UI tree read, gesture, global action, and text entry requires a matching
 *   explicit [activeTaskToken] and posts a persistent ongoing notification with a Stop action.
 * - [SensitiveAppPolicy] blocks banking, password-manager, payment/wallet, and system security/
 *   biometric settings surfaces from screenshots, UI inspection, gestures, text input, and launch.
 * - [stopCurrentTask], [onInterrupt], [onUnbind], and [onDestroy] immediately clear the active task
 *   token, dismiss the active-control notification, and cancel every suspended continuation.
 */
public class AccessibilityPhoneControlService : AccessibilityService() {

    private val activeTaskToken = AtomicReference<String?>(null)
    private val frameCounter = AtomicInteger(0)
    private val indicatorVisible = AtomicBoolean(false)
    private val lastForegroundPackage = AtomicReference<String?>(null)
    private val lastForegroundClass = AtomicReference<String?>(null)
    private val pendingContinuations: MutableSet<CancellableContinuation<*>> =
        Collections.newSetFromMap(ConcurrentHashMap())

    public val isControlIndicatorVisible: Boolean
        get() = indicatorVisible.get()

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance.set(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CONTROL) {
            stopCurrentTask()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val cls = event.className?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (pkg != null) {
                lastForegroundPackage.set(pkg)
                lastForegroundClass.set(cls)
            }
        }
    }

    override fun onInterrupt() {
        stopCurrentTask()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopCurrentTask()
        activeInstance.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopCurrentTask()
        activeInstance.compareAndSet(this, null)
        super.onDestroy()
    }

    public fun beginTask(taskToken: String): Boolean {
        if (taskToken.isBlank()) return false
        val started = activeTaskToken.compareAndSet(null, taskToken)
        if (started) {
            showActiveControlNotification()
        }
        return started
    }

    public fun endTask(taskToken: String) {
        if (taskToken.isBlank()) return
        if (activeTaskToken.compareAndSet(taskToken, null)) {
            dismissActiveControlNotification()
        }
    }

    /** Emergency stop: revokes task token, dismisses the active indicator, and cancels all in-flight operations. */
    public fun stopCurrentTask() {
        activeTaskToken.set(null)
        dismissActiveControlNotification()
        val snapshot = pendingContinuations.toList()
        pendingContinuations.clear()
        val cause = CancellationException("控屏任务已急停")
        for (continuation in snapshot) {
            if (continuation.isActive) {
                continuation.cancel(cause)
            }
        }
    }

    private fun requireActiveTask(taskToken: String) {
        if (taskToken.isBlank() || activeTaskToken.get() != taskToken) {
            throw PhoneAgentError("控屏任务未激活或已停止，拒绝执行任何操作")
        }
    }

    internal fun requireAllowedForeground() {
        val overrideTarget = foregroundTargetProvider?.invoke()
        val rootPkg = if (overrideTarget != null) {
            overrideTarget.first
        } else {
            runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        }
        val trackedPkg = overrideTarget?.first ?: lastForegroundPackage.get()
        val effectivePkg = rootPkg?.takeIf { it.isNotBlank() } ?: trackedPkg
        val effectiveClass = if (overrideTarget != null) {
            overrideTarget.second
        } else if (effectivePkg != null && effectivePkg == trackedPkg) {
            lastForegroundClass.get()
        } else {
            null
        }
        val blocked = SensitiveAppPolicy.blockedReason(effectivePkg, effectiveClass)
        if (blocked != null) {
            throw PhoneAgentError(blocked)
        }
    }

    private fun showActiveControlNotification() {
        indicatorVisible.set(true)
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (sdkIntProvider() >= Build.VERSION_CODES.O) {
                val channelName = if (Locale.getDefault().language.equals("en", ignoreCase = true)) {
                    "Screen Control Active"
                } else {
                    "屏幕控制状态"
                }
                val channel = NotificationChannel(
                    CONTROL_NOTIFICATION_CHANNEL_ID,
                    channelName,
                    NotificationManager.IMPORTANCE_LOW,
                )
                nm.createNotificationChannel(channel)
            }
            val stopIntent = Intent(this, AccessibilityPhoneControlService::class.java).apply {
                action = ACTION_STOP_CONTROL
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, pendingFlags)
            val isEn = Locale.getDefault().language.equals("en", ignoreCase = true)
            val title = if (isEn) {
                "phoneDSH is controlling the screen — Stop"
            } else {
                "phoneDSH 正在控制屏幕 — 点击停止"
            }
            val stopLabel = if (isEn) "Stop" else "停止"
            val builder = if (sdkIntProvider() >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CONTROL_NOTIFICATION_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            @Suppress("DEPRECATION")
            val notification = builder
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(stopPendingIntent)
                .addAction(android.R.drawable.ic_media_pause, stopLabel, stopPendingIntent)
                .build()
            nm.notify(CONTROL_NOTIFICATION_ID, notification)
        }
    }

    private fun dismissActiveControlNotification() {
        indicatorVisible.set(false)
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(CONTROL_NOTIFICATION_ID)
        }
    }

    public fun currentScreenSize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.coerceAtLeast(1)
        val h = metrics.heightPixels.coerceAtLeast(1)
        return w to h
    }

    public suspend fun captureScreenshot(taskToken: String): PhoneFrame {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        if (sdkIntProvider() < Build.VERSION_CODES.R) {
            throw PhoneAgentError(API_BELOW_30_SCREENSHOT_ERROR)
        }
        return captureScreenshotApi30WithRetry(taskToken)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotApi30WithRetry(taskToken: String): PhoneFrame {
        return try {
            captureScreenshotApi30Once(taskToken)
        } catch (rateLimited: ScreenshotIntervalShortException) {
            delay(SCREENSHOT_RETRY_BACKOFF_MS)
            requireActiveTask(taskToken)
            try {
                captureScreenshotApi30Once(taskToken)
            } catch (_: ScreenshotIntervalShortException) {
                throw PhoneAgentError("系统截屏频率受限，请稍后重试")
            }
        }
    }

    private class ScreenshotIntervalShortException : Exception()

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotApi30Once(taskToken: String): PhoneFrame {
        requireActiveTask(taskToken)
        return suspendCancellableCoroutine { cont ->
            pendingContinuations.add(cont)
            cont.invokeOnCancellation { pendingContinuations.remove(cont) }
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            pendingContinuations.remove(cont)
                            val hb = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            try {
                                if (!cont.isActive) return
                                if (activeTaskToken.get() != taskToken) {
                                    cont.resumeWithException(CancellationException("控屏任务已停止"))
                                    return
                                }
                                val hwBitmap = Bitmap.wrapHardwareBuffer(hb, colorSpace)
                                    ?: throw PhoneAgentError("无法读取硬件截屏缓冲")
                                try {
                                    val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                        ?: throw PhoneAgentError("无法转换截屏为软件位图")
                                    try {
                                        val origW = swBitmap.width.coerceAtLeast(1)
                                        val origH = swBitmap.height.coerceAtLeast(1)
                                        val maxEdge = maxOf(origW, origH)
                                        val scaled = if (maxEdge > MAX_SCREENSHOT_EDGE) {
                                            val scale = MAX_SCREENSHOT_EDGE.toFloat() / maxEdge.toFloat()
                                            val dstW = (origW * scale).toInt().coerceAtLeast(1)
                                            val dstH = (origH * scale).toInt().coerceAtLeast(1)
                                            Bitmap.createScaledBitmap(swBitmap, dstW, dstH, true)
                                        } else {
                                            swBitmap
                                        }
                                        try {
                                            val out = ByteArrayOutputStream()
                                            if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                                                throw PhoneAgentError("截屏 JPEG 编码失败")
                                            }
                                            if (cont.isActive) {
                                                cont.resume(
                                                    PhoneFrame(
                                                        imageBytes = out.toByteArray(),
                                                        width = scaled.width,
                                                        height = scaled.height,
                                                        frame = frameCounter.incrementAndGet(),
                                                        mimeType = "image/jpeg",
                                                    ),
                                                )
                                            }
                                        } finally {
                                            if (scaled !== swBitmap) {
                                                scaled.recycle()
                                            }
                                        }
                                    } finally {
                                        swBitmap.recycle()
                                    }
                                } finally {
                                    hwBitmap.recycle()
                                }
                            } catch (failure: Throwable) {
                                if (cont.isActive) cont.resumeWithException(failure)
                            } finally {
                                runCatching { hb.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            pendingContinuations.remove(cont)
                            if (!cont.isActive) return
                            if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                                cont.resumeWithException(ScreenshotIntervalShortException())
                            } else {
                                cont.resumeWithException(PhoneAgentError("无障碍截屏失败（错误码 $errorCode）"))
                            }
                        }
                    },
                )
            } catch (failure: Throwable) {
                pendingContinuations.remove(cont)
                if (cont.isActive) cont.resumeWithException(failure)
            }
        }
    }

    public fun readUiTreeSummary(taskToken: String): String {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        val root = rootInActiveWindow ?: return ""
        val (w, h) = currentScreenSize()
        val snapshot = snapshotAndRecycle(root, depth = 0)
        return UiTreeSummarizer.summarize(snapshot, screenWidth = w, screenHeight = h)
    }

    private fun snapshotAndRecycle(node: AccessibilityNodeInfo, depth: Int): UiNodeSnapshot {
        try {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val isPassword = node.isPassword
            val children = if (depth < UiTreeSummarizer.MAX_DEPTH && !isPassword) {
                val count = node.childCount
                val list = ArrayList<UiNodeSnapshot>(count)
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    list.add(snapshotAndRecycle(child, depth + 1))
                }
                list
            } else {
                emptyList()
            }
            return UiNodeSnapshot(
                className = node.className?.toString().orEmpty(),
                text = if (isPassword) null else node.text?.toString(),
                contentDescription = if (isPassword) null else node.contentDescription?.toString(),
                viewIdResourceName = node.viewIdResourceName,
                clickable = node.isClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                enabled = node.isEnabled,
                visibleToUser = node.isVisibleToUser,
                isPassword = isPassword,
                bounds = UiNodeBounds(rect.left, rect.top, rect.right, rect.bottom),
                children = children,
            )
        } finally {
            recycleNodeIfNeeded(node)
        }
    }

    public suspend fun dispatchTap(taskToken: String, x: Float, y: Float, durationMs: Long = 80L) {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        val (cx, cy) = clampPoint(x, y)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        dispatchGestureAwait(taskToken, GestureDescription.Builder().addStroke(stroke).build())
    }

    public suspend fun dispatchDoubleTap(taskToken: String, x: Float, y: Float) {
        dispatchTap(taskToken, x, y, durationMs = 60L)
        delay(DOUBLE_TAP_GAP_MS)
        requireActiveTask(taskToken)
        dispatchTap(taskToken, x, y, durationMs = 60L)
    }

    public suspend fun dispatchLongPress(taskToken: String, x: Float, y: Float, durationMs: Long = 1000L) {
        dispatchTap(taskToken, x, y, durationMs = durationMs.coerceAtLeast(500L))
    }

    public suspend fun dispatchSwipe(
        taskToken: String,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 300L,
    ) {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        val (sx, sy) = clampPoint(x1, y1)
        val (ex, ey) = clampPoint(x2, y2)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(50L))
        dispatchGestureAwait(taskToken, GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAwait(taskToken: String, gesture: GestureDescription) {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        suspendCancellableCoroutine<Unit> { cont ->
            pendingContinuations.add(cont)
            cont.invokeOnCancellation { pendingContinuations.remove(cont) }
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        pendingContinuations.remove(cont)
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        pendingContinuations.remove(cont)
                        if (cont.isActive) {
                            cont.resumeWithException(CancellationException("无障碍手势被中断"))
                        }
                    }
                },
                null,
            )
            if (!accepted) {
                pendingContinuations.remove(cont)
                if (cont.isActive) {
                    cont.resumeWithException(PhoneAgentError("系统拒绝派发无障碍手势"))
                }
            }
        }
    }

    public fun performSystemAction(taskToken: String, globalAction: Int): Boolean {
        requireActiveTask(taskToken)
        return performGlobalAction(globalAction)
    }

    public fun inputText(taskToken: String, text: String): Boolean {
        requireActiveTask(taskToken)
        requireAllowedForeground()
        val target = findEditableNode() ?: return false
        try {
            if (target.isPassword) {
                throw PhoneAgentError("检测到密码输入框，拒绝自动填入文本，请由用户亲自输入")
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
            return pasteViaClipboardFallback(target, text)
        } finally {
            recycleNodeIfNeeded(target)
        }
    }

    private fun findEditableNode(): AccessibilityNodeInfo? {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) return focused
        val root = rootInActiveWindow ?: return null
        return try {
            findFirstEditable(root, depth = 0)
        } finally {
            recycleNodeIfNeeded(root)
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > UiTreeSummarizer.MAX_DEPTH) return null
        if (node.isEditable && node.isFocused) {
            return AccessibilityNodeInfo.obtain(node)
        }
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            try {
                val found = findFirstEditable(child, depth + 1)
                if (found != null) return found
            } finally {
                recycleNodeIfNeeded(child)
            }
        }
        return null
    }

    private fun pasteViaClipboardFallback(node: AccessibilityNodeInfo, text: String): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val previous: ClipData? = runCatching {
            if (clipboard.hasPrimaryClip()) clipboard.primaryClip else null
        }.getOrNull()
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("pdsh_input", text))
            return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } finally {
            runCatching {
                if (previous != null) {
                    clipboard.setPrimaryClip(previous)
                } else if (sdkIntProvider() >= Build.VERSION_CODES.P) {
                    clipboard.clearPrimaryClip()
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }
    }

    public fun launchApp(appNameOrPackage: String): Boolean {
        val query = appNameOrPackage.trim()
        if (query.isEmpty()) return false
        SensitiveAppPolicy.blockedReason(query)?.let { throw PhoneAgentError(it) }
        val pm = packageManager
        val directIntent = pm.getLaunchIntentForPackage(query)
        if (directIntent != null) {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(directIntent)
            return true
        }
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(launcherIntent, 0)
        val exact = activities.firstOrNull { info ->
            info.loadLabel(pm).toString().equals(query, ignoreCase = true)
        }
        val fuzzy = exact ?: activities.firstOrNull { info ->
            info.loadLabel(pm).toString().contains(query, ignoreCase = true)
        } ?: return false
        val pkg = fuzzy.activityInfo?.packageName ?: return false
        SensitiveAppPolicy.blockedReason(pkg)?.let { throw PhoneAgentError(it) }
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }

    private fun clampPoint(x: Float, y: Float): Pair<Float, Float> {
        val (w, h) = currentScreenSize()
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        return cx to cy
    }

    private fun recycleNodeIfNeeded(node: AccessibilityNodeInfo) {
        if (sdkIntProvider() < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    public companion object {
        public const val MAX_SCREENSHOT_EDGE: Int = 1280
        public const val JPEG_QUALITY: Int = 80
        public const val SCREENSHOT_RETRY_BACKOFF_MS: Long = 350L
        public const val DOUBLE_TAP_GAP_MS: Long = 100L
        public const val ACTION_STOP_CONTROL: String = "com.phonedsh.probe.control.ACTION_STOP_CONTROL"
        public const val CONTROL_NOTIFICATION_CHANNEL_ID: String = "pdsh_screen_control_active"
        public const val CONTROL_NOTIFICATION_ID: Int = 0x50445348
        public const val API_BELOW_30_SCREENSHOT_ERROR: String =
            "当前 Android 版本低于 Android 11（API 30），无障碍原生截屏不可用；请升级系统或切换本地无线 ADB 控屏后端"

        private val activeInstance = AtomicReference<AccessibilityPhoneControlService?>(null)

        @Volatile
        internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

        @Volatile
        internal var foregroundTargetProvider: (() -> Pair<String?, String?>)? = null

        public fun current(): AccessibilityPhoneControlService? = activeInstance.get()
    }
}

/** Default production bridge delegating to the running [AccessibilityPhoneControlService]. */
public class ServiceAccessibilityControlBridge(
    private val serviceProvider: () -> AccessibilityPhoneControlService? = {
        AccessibilityPhoneControlService.current()
    },
) : AccessibilityControlBridge {
    override val isServiceConnected: Boolean
        get() = serviceProvider() != null

    override fun beginTask(taskToken: String): Boolean =
        serviceProvider()?.beginTask(taskToken) ?: false

    override fun endTask(taskToken: String) {
        serviceProvider()?.endTask(taskToken)
    }

    override fun stopCurrentTask() {
        serviceProvider()?.stopCurrentTask()
    }

    override suspend fun captureScreenshot(taskToken: String): PhoneFrame {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接，请在系统设置中开启 XiaoZhi Bot 视觉控屏服务")
        return service.captureScreenshot(taskToken)
    }

    override suspend fun readUiTreeSummary(taskToken: String): String =
        serviceProvider()?.readUiTreeSummary(taskToken).orEmpty()

    override suspend fun dispatchTap(taskToken: String, x: Float, y: Float, durationMs: Long) {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        service.dispatchTap(taskToken, x, y, durationMs)
    }

    override suspend fun dispatchDoubleTap(taskToken: String, x: Float, y: Float) {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        service.dispatchDoubleTap(taskToken, x, y)
    }

    override suspend fun dispatchLongPress(taskToken: String, x: Float, y: Float, durationMs: Long) {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        service.dispatchLongPress(taskToken, x, y, durationMs)
    }

    override suspend fun dispatchSwipe(
        taskToken: String,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ) {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        service.dispatchSwipe(taskToken, x1, y1, x2, y2, durationMs)
    }

    override suspend fun performSystemAction(taskToken: String, globalAction: Int): Boolean {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        return service.performSystemAction(taskToken, globalAction)
    }

    override suspend fun inputText(taskToken: String, text: String): Boolean {
        val service = serviceProvider()
            ?: throw PhoneAgentError("无障碍控屏服务未连接")
        return service.inputText(taskToken, text)
    }

    override fun screenSize(): Pair<Int, Int> =
        serviceProvider()?.currentScreenSize() ?: (1080 to 2400)

    override fun launchApp(appNameOrPackage: String): Boolean =
        serviceProvider()?.launchApp(appNameOrPackage) ?: false
}
