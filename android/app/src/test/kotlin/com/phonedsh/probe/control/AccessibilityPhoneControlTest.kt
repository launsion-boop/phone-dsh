// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: AccessibilityService, UiTreeSummarizer & LocalAdb tests.
package com.phonedsh.probe.control

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.phonedsh.adb.AdbCommandExecuting
import com.phonedsh.adb.AdbEndpoint
import com.phonedsh.adb.AdbShellResult
import com.phonedsh.venus.PhoneAction
import com.phonedsh.venus.PhoneAgentError
import com.phonedsh.venus.PhoneFrame
import com.phonedsh.venus.PhonePoint
import com.phonedsh.venus.VenusAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AccessibilityPhoneControlTest {

    @After
    fun resetSdkProvider() {
        AccessibilityPhoneControlService.sdkIntProvider = { android.os.Build.VERSION.SDK_INT }
        AccessibilityPhoneControlService.foregroundTargetProvider = null
    }

    private class FakeAccessibilityBridge(
        override var isServiceConnected: Boolean = true,
        private val width: Int = 1080,
        private val height: Int = 2400,
    ) : AccessibilityControlBridge {
        var activeToken: String? = null
        val events = ArrayList<String>()
        var inputTextResult = true
        var systemActionResult = true
        var launchAppResult = true
        var uiSummary = "Button \"确认\" @ (500,800) [clickable]"
        var suspendOnTap = false
        val tapStarted = CompletableDeferred<Unit>()
        var stopCount = 0

        override fun beginTask(taskToken: String): Boolean {
            if (activeToken != null) return false
            activeToken = taskToken
            events.add("begin:$taskToken")
            return true
        }

        override fun endTask(taskToken: String) {
            if (activeToken == taskToken) activeToken = null
            events.add("end:$taskToken")
        }

        override fun stopCurrentTask() {
            stopCount += 1
            activeToken = null
            events.add("stop")
        }

        private fun requireToken(taskToken: String) {
            if (activeToken != taskToken) throw PhoneAgentError("task not active")
        }

        override suspend fun captureScreenshot(taskToken: String): PhoneFrame {
            requireToken(taskToken)
            events.add("screenshot")
            return PhoneFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), width, height, 1)
        }

        override suspend fun readUiTreeSummary(taskToken: String): String {
            requireToken(taskToken)
            return uiSummary
        }

        override suspend fun dispatchTap(taskToken: String, x: Float, y: Float, durationMs: Long) {
            requireToken(taskToken)
            events.add("tap:${x.toInt()},${y.toInt()},$durationMs")
            tapStarted.complete(Unit)
            if (suspendOnTap) delay(30_000L)
        }

        override suspend fun dispatchDoubleTap(taskToken: String, x: Float, y: Float) {
            requireToken(taskToken)
            events.add("doubleTap:${x.toInt()},${y.toInt()}")
        }

        override suspend fun dispatchLongPress(taskToken: String, x: Float, y: Float, durationMs: Long) {
            requireToken(taskToken)
            events.add("longPress:${x.toInt()},${y.toInt()},$durationMs")
        }

        override suspend fun dispatchSwipe(
            taskToken: String,
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
        ) {
            requireToken(taskToken)
            events.add("swipe:${x1.toInt()},${y1.toInt()}->${x2.toInt()},${y2.toInt()},$durationMs")
        }

        override suspend fun performSystemAction(taskToken: String, globalAction: Int): Boolean {
            requireToken(taskToken)
            events.add("global:$globalAction")
            return systemActionResult
        }

        override suspend fun inputText(taskToken: String, text: String): Boolean {
            requireToken(taskToken)
            events.add("type:$text")
            return inputTextResult
        }

        override fun screenSize(): Pair<Int, Int> = width to height

        override fun launchApp(appNameOrPackage: String): Boolean {
            events.add("launch:$appNameOrPackage")
            return launchAppResult
        }
    }

    @Test
    fun uiTreeSummarizerFiltersPasswordsAndRespectsBoundsAndLimits() {
        val root = UiNodeSnapshot(
            className = "android.widget.FrameLayout",
            children = listOf(
                UiNodeSnapshot(
                    className = "android.widget.Button",
                    text = "  登录\n按钮  ",
                    viewIdResourceName = "com.example:id/btn_login",
                    clickable = true,
                    bounds = UiNodeBounds(100, 200, 300, 400),
                ),
                UiNodeSnapshot(
                    className = "android.widget.EditText",
                    text = "SuperSecretPassword123!",
                    editable = true,
                    isPassword = true,
                    bounds = UiNodeBounds(0, 500, 1000, 600),
                    children = listOf(
                        UiNodeSnapshot(
                            className = "android.widget.TextView",
                            text = "NestedSecretToken",
                            bounds = UiNodeBounds(0, 500, 1000, 600),
                        ),
                    ),
                ),
                UiNodeSnapshot(
                    className = "android.widget.TextView",
                    text = "HiddenInvisibleText",
                    visibleToUser = false,
                    bounds = UiNodeBounds(0, 0, 100, 100),
                ),
            ),
        )

        val summary = UiTreeSummarizer.summarize(root, screenWidth = 1000, screenHeight = 2000)
        assertTrue(summary.contains("Button#btn_login \"登录 按钮\" @ (200,150) [clickable]"))
        assertFalse("Password text must never appear in UI tree", summary.contains("SuperSecretPassword123!"))
        assertFalse("Password subtree must never be traversed", summary.contains("NestedSecretToken"))
        assertFalse("Invisible nodes must be excluded", summary.contains("HiddenInvisibleText"))

        // Enforces maxNodes and maxChars.
        val many = UiNodeSnapshot(
            className = "LinearLayout",
            children = List(60) { i ->
                UiNodeSnapshot(
                    className = "TextView",
                    text = "Item-$i",
                    clickable = true,
                    bounds = UiNodeBounds(0, i * 10, 100, i * 10 + 10),
                )
            },
        )
        val bounded = UiTreeSummarizer.summarize(many, 1000, 2000, maxNodes = 5, maxChars = 120)
        assertTrue(bounded.lines().size <= 5)
        assertTrue(bounded.length <= 120)
    }

    @Test
    fun accessibilityDeviceEnforcesTaskLifecycleCoordinatesUnicodeAndActions() = runBlocking<Unit> {
        // Disconnected service fails fast with user-facing Chinese guidance.
        val disconnected = AccessibilityPhoneControlDevice(FakeAccessibilityBridge(isServiceConnected = false))
        val disconnectErr = assertThrows(PhoneAgentError::class.java) {
            runBlocking { disconnected.prepare() }
        }
        assertTrue(disconnectErr.message.orEmpty().contains("无障碍"))

        // Action before prepare() is rejected (zero silent background execution).
        val bridge = FakeAccessibilityBridge()
        val device = AccessibilityPhoneControlDevice(bridge, tokenGenerator = { "tok-1" })
        assertThrows(PhoneAgentError::class.java) {
            runBlocking { device.perform(VenusAction.parse("<action>PressHome()</action>")) }
        }

        device.prepare()
        val frame = device.screenshot()
        assertTrue(frame.uiTreeSummary.contains("确认"))

        // Clamped boundary coordinates (1000, 1000) -> (1079, 2399).
        device.perform(PhoneAction(name = "click", points = listOf(PhonePoint(1000.0, 1000.0))))
        device.perform(PhoneAction(name = "doubleclick", points = listOf(PhonePoint(500.0, 500.0))))
        device.perform(PhoneAction(name = "longpress", points = listOf(PhonePoint(500.0, 500.0))))
        device.perform(PhoneAction(name = "swipe", points = listOf(PhonePoint(100.0, 800.0), PhonePoint(100.0, 200.0))))
        device.perform(PhoneAction(name = "drag", points = listOf(PhonePoint(200.0, 200.0), PhonePoint(800.0, 200.0))))
        device.perform(PhoneAction(name = "scroll", direction = "down"))
        device.perform(PhoneAction(name = "type", text = "你好 Hello こんにちは"))
        device.perform(PhoneAction(name = "pressback"))
        device.perform(PhoneAction(name = "presshome"))
        device.perform(PhoneAction(name = "pressrecent"))
        device.perform(PhoneAction(name = "notifications"))
        device.perform(PhoneAction(name = "launchapp", text = "设置"))

        assertTrue(bridge.events.contains("tap:1079,2399,80"))
        assertTrue(bridge.events.contains("doubleTap:540,1200"))
        assertTrue(bridge.events.contains("longPress:540,1200,1000"))
        assertTrue(bridge.events.contains("swipe:108,1920->108,480,300"))
        assertTrue(bridge.events.contains("swipe:216,480->864,480,1000"))
        assertTrue(bridge.events.contains("type:你好 Hello こんにちは"))
        assertTrue(bridge.events.contains("global:${AccessibilityService.GLOBAL_ACTION_BACK}"))
        assertTrue(bridge.events.contains("global:${AccessibilityService.GLOBAL_ACTION_HOME}"))
        assertTrue(bridge.events.contains("global:${AccessibilityService.GLOBAL_ACTION_RECENTS}"))
        assertTrue(bridge.events.contains("global:${AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS}"))
        assertTrue(bridge.events.contains("launch:设置"))

        // After stopCurrentTask(), further actions are rejected immediately.
        device.stopCurrentTask()
        assertEquals(1, bridge.stopCount)
        assertThrows(PhoneAgentError::class.java) {
            runBlocking { device.perform(PhoneAction(name = "pressback")) }
        }
    }

    @Test
    fun accessibilityServiceLifecycleSafetyAndApiBelow30Downgrade() = runBlocking<Unit> {
        val controller = Robolectric.buildService(AccessibilityPhoneControlService::class.java).create()
        val service = controller.get()

        // Without active task token, screenshot and global action are refused (never silent).
        assertThrows(PhoneAgentError::class.java) {
            runBlocking { service.captureScreenshot("unregistered") }
        }
        assertThrows(PhoneAgentError::class.java) {
            service.performSystemAction("unregistered", AccessibilityService.GLOBAL_ACTION_HOME)
        }

        // onAccessibilityEvent is a safe no-op.
        service.onAccessibilityEvent(null)

        // API < 30 downgrade returns clear Chinese guidance prompting Android 11+ or local ADB.
        AccessibilityPhoneControlService.sdkIntProvider = { 29 }
        assertTrue(service.beginTask("task-api29"))
        assertFalse("Concurrent second task must be rejected", service.beginTask("task-2"))
        val err = assertThrows(PhoneAgentError::class.java) {
            runBlocking { service.captureScreenshot("task-api29") }
        }
        assertEquals(AccessibilityPhoneControlService.API_BELOW_30_SCREENSHOT_ERROR, err.message)
        assertTrue(err.message.orEmpty().contains("ADB"))

        // onInterrupt() immediately revokes active task token.
        service.onInterrupt()
        assertThrows(PhoneAgentError::class.java) {
            service.performSystemAction("task-api29", AccessibilityService.GLOBAL_ACTION_BACK)
        }

        // onDestroy() clears static instance reference preventing leaks.
        controller.destroy()
        assertNull(AccessibilityPhoneControlService.current())
    }

    @Test
    fun localAdbDeviceValidatesShellEscapingPackageNamesAndCancellation() = runBlocking<Unit> {
        val commands = ArrayList<String>()
        val pngStub = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            0, 0, 0x04, 0x38, // 1080
            0, 0, 0x09, 0x60, // 2400
            8, 2, 0, 0, 0, 0, 0, 0, 0,
        )
        var hang = false
        val started = CompletableDeferred<Unit>()
        val executor = object : AdbCommandExecuting {
            override suspend fun shell(
                endpoint: AdbEndpoint,
                command: String,
                stdin: ByteArray,
                timeoutMillis: Long,
                outputLimit: Int,
            ): AdbShellResult {
                commands.add(command)
                if (hang) {
                    started.complete(Unit)
                    delay(30_000L)
                }
                return when (command) {
                    "wm size" -> AdbShellResult(
                        stdout = "Physical size: 1440x3200\nOverride size: 1080x2400\n".toByteArray(),
                        stderr = ByteArray(0),
                        exitCode = 0,
                    )
                    "screencap -p" -> AdbShellResult(stdout = pngStub, stderr = ByteArray(0), exitCode = 0)
                    else -> AdbShellResult(stdout = ByteArray(0), stderr = ByteArray(0), exitCode = 0)
                }
            }
        }

        val device = LocalAdbPhoneControlDevice(executor)
        device.prepare()
        val shot = device.screenshot()
        assertEquals(1080, shot.width)
        assertEquals(2400, shot.height)
        assertEquals("image/png", shot.mimeType)

        // Safe POSIX single-quote escaping + %s space replacement.
        assertEquals(
            "input text 'a'\\''b%sc'",
            LocalAdbPhoneControlDevice.buildCommand(PhoneAction("type", text = "a'b c"), 1080, 2400),
        )
        assertEquals(
            "monkey -p 'com.android.settings' -c android.intent.category.LAUNCHER 1",
            LocalAdbPhoneControlDevice.buildCommand(PhoneAction("launchapp", text = "com.android.settings"), 1080, 2400),
        )
        assertEquals(
            "input keyevent KEYCODE_BACK",
            LocalAdbPhoneControlDevice.buildCommand(PhoneAction("pressback"), 1080, 2400),
        )

        // Injection & Unicode rejections.
        for (badText in listOf("中文", "hello%sworld", "", "a\u0000b", "a\nb", "x".repeat(1001))) {
            assertThrows(PhoneAgentError::class.java) {
                LocalAdbPhoneControlDevice.buildCommand(PhoneAction("type", text = badText), 1080, 2400)
            }
        }
        for (badPkg in listOf("com.foo; rm -rf /", "settings", "../etc", "com.foo bar")) {
            assertThrows(PhoneAgentError::class.java) {
                LocalAdbPhoneControlDevice.buildCommand(PhoneAction("launchapp", text = badPkg), 1080, 2400)
            }
        }

        // stopCurrentTask cancels active ADB coroutine immediately.
        hang = true
        val job = async { device.perform(PhoneAction("presshome")) }
        started.await()
        device.stopCurrentTask()
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun activeControlShowsPersistentNotificationAndStopIntentRevokesTask() {
        val controller = Robolectric.buildService(AccessibilityPhoneControlService::class.java).create()
        val service = controller.get()
        val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = shadowOf(nm)

        assertTrue(service.beginTask("tok-visible"))
        assertTrue(service.isControlIndicatorVisible)

        val posted = shadowNm.getNotification(AccessibilityPhoneControlService.CONTROL_NOTIFICATION_ID)
        assertTrue("Expected persistent active-control notification", posted != null)
        assertTrue(
            "Notification must be ongoing",
            (posted!!.flags and Notification.FLAG_ONGOING_EVENT) != 0,
        )
        val title = posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        assertTrue("Notification title should identify phoneDSH control: $title", title.contains("phoneDSH"))
        assertTrue("Notification should expose an actionable Stop button", posted.actions?.isNotEmpty() == true)

        // Tapping Stop fires ACTION_STOP_CONTROL, which immediately revokes the active task and dismisses the notification.
        service.onStartCommand(Intent(AccessibilityPhoneControlService.ACTION_STOP_CONTROL), 0, 1)
        assertFalse(service.isControlIndicatorVisible)
        assertNull(shadowNm.getNotification(AccessibilityPhoneControlService.CONTROL_NOTIFICATION_ID))
        assertThrows(PhoneAgentError::class.java) {
            service.performSystemAction("tok-visible", AccessibilityService.GLOBAL_ACTION_BACK)
        }

        // Starting again and ending normally also dismisses the notification.
        assertTrue(service.beginTask("tok-end"))
        assertTrue(service.isControlIndicatorVisible)
        service.endTask("tok-end")
        assertFalse(service.isControlIndicatorVisible)
        assertNull(shadowNm.getNotification(AccessibilityPhoneControlService.CONTROL_NOTIFICATION_ID))

        controller.destroy()
    }

    @Test
    fun sensitivePackagesAndSecuritySettingsAreBlockedAcrossAllControlPaths() = runBlocking<Unit> {
        val controller = Robolectric.buildService(AccessibilityPhoneControlService::class.java).create()
        val service = controller.get()
        assertTrue(service.beginTask("tok-sensitive"))

        val blockedTargets = listOf(
            "com.agilebits.onepassword" to "com.agilebits.onepassword.VaultActivity",
            "com.x8bit.bitwarden" to "com.x8bit.bitwarden.MainActivity",
            "keepass2android.keepass2android" to "keepass2android.PasswordActivity",
            "com.dashlane" to "com.dashlane.MainActivity",
            "com.lastpass.lpandroid" to "com.lastpass.lpandroid.VaultActivity",
            "com.eg.android.AlipayGphone" to "com.eg.android.AlipayGphone.PayActivity",
            "com.google.android.apps.walletnfcrel" to "com.google.android.apps.wallet.MainActivity",
            "com.chase.sig.android" to "com.chase.sig.android.ChaseActivity",
            "com.icbc" to "com.icbc.BankActivity",
            "com.example.mobilebank" to "com.example.mobilebank.HomeActivity",
            "com.android.keychain" to "com.android.keychain.KeyChainActivity",
            "com.android.settings" to "com.android.settings.biometrics.fingerprint.FingerprintEnrollIntroduction",
            "com.android.settings" to "com.android.settings.password.ChooseLockPassword",
        )

        for ((pkg, cls) in blockedTargets) {
            assertTrue("Expected blocked reason for $pkg/$cls", SensitiveAppPolicy.blockedReason(pkg, cls) != null)
            AccessibilityPhoneControlService.foregroundTargetProvider = { pkg to cls }

            assertThrows("Screenshot must block $pkg/$cls", PhoneAgentError::class.java) {
                runBlocking { service.captureScreenshot("tok-sensitive") }
            }
            assertThrows("UI tree read must block $pkg/$cls", PhoneAgentError::class.java) {
                service.readUiTreeSummary("tok-sensitive")
            }
            assertThrows("Tap gesture must block $pkg/$cls", PhoneAgentError::class.java) {
                runBlocking { service.dispatchTap("tok-sensitive", 100f, 100f) }
            }
            assertThrows("Text input must block $pkg/$cls", PhoneAgentError::class.java) {
                service.inputText("tok-sensitive", "hello")
            }
        }

        // Sensitive packages cannot be launched via service or AccessibilityPhoneControlDevice either.
        assertThrows(PhoneAgentError::class.java) {
            service.launchApp("com.x8bit.bitwarden")
        }
        val bridge = FakeAccessibilityBridge()
        val device = AccessibilityPhoneControlDevice(bridge, tokenGenerator = { "tok-dev" })
        device.prepare()
        assertThrows(PhoneAgentError::class.java) {
            runBlocking { device.perform(PhoneAction(name = "launchapp", text = "com.agilebits.onepassword")) }
        }
        assertFalse(bridge.events.any { it.startsWith("launch:") })

        // Ordinary apps and non-security settings remain allowed.
        assertNull(SensitiveAppPolicy.blockedReason("com.example.notes", "com.example.notes.MainActivity"))
        assertNull(SensitiveAppPolicy.blockedReason("com.android.settings", "com.android.settings.Settings"))

        service.endTask("tok-sensitive")
        controller.destroy()
    }
}
