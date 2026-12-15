// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: PhoneControlDevice backed by AccessibilityService.
package com.phonedsh.probe.control

import android.accessibilityservice.AccessibilityService
import com.phonedsh.venus.PhoneAction
import com.phonedsh.venus.PhoneAgentError
import com.phonedsh.venus.PhoneControlDevice
import com.phonedsh.venus.PhoneFrame
import com.phonedsh.venus.VenusAction
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

/**
 * [PhoneControlDevice] backed by [AccessibilityControlBridge].
 * Converts normalized 0..1000 coordinates to clamped device pixels, translates directional scrolls
 * to 40% screen swipe vectors, and enforces an explicit task token lifecycle.
 */
public class AccessibilityPhoneControlDevice(
    private val bridge: AccessibilityControlBridge = ServiceAccessibilityControlBridge(),
    private val tokenGenerator: () -> String = { UUID.randomUUID().toString() },
) : PhoneControlDevice {

    private val activeToken = AtomicReference<String?>(null)

    override suspend fun prepare() {
        if (!bridge.isServiceConnected) {
            throw PhoneAgentError("请先在「系统设置 → 无障碍」中开启 XiaoZhi Bot 视觉控屏服务")
        }
        val existing = activeToken.get()
        if (existing != null) return
        val token = tokenGenerator()
        if (!bridge.beginTask(token)) {
            throw PhoneAgentError("已有控屏任务正在运行，请先等待完成或急停")
        }
        activeToken.set(token)
    }

    override suspend fun screenshot(afterFrame: Int?): PhoneFrame {
        val token = requireToken()
        val shot = bridge.captureScreenshot(token)
        if (shot.uiTreeSummary.isNotBlank()) return shot
        val summary = try {
            bridge.readUiTreeSummary(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            ""
        }
        return shot.copy(uiTreeSummary = summary)
    }

    override suspend fun uiTreeSummary(): String {
        val token = requireToken()
        return bridge.readUiTreeSummary(token)
    }

    override suspend fun perform(action: PhoneAction): String {
        val token = requireToken()
        val (w, h) = bridge.screenSize()
        return when (action.name.lowercase()) {
            "click", "tap" -> {
                val p = action.points.firstOrNull()
                    ?: throw PhoneAgentError("Click 缺少目标坐标")
                val (px, py) = VenusAction.toPixel(p, w, h)
                bridge.dispatchTap(token, px.toFloat(), py.toFloat(), durationMs = 80L)
                "tapped ($px, $py)"
            }
            "doubleclick" -> {
                val p = action.points.firstOrNull()
                    ?: throw PhoneAgentError("DoubleClick 缺少目标坐标")
                val (px, py) = VenusAction.toPixel(p, w, h)
                bridge.dispatchDoubleTap(token, px.toFloat(), py.toFloat())
                "double-tapped ($px, $py)"
            }
            "longpress" -> {
                val p = action.points.firstOrNull()
                    ?: throw PhoneAgentError("LongPress 缺少目标坐标")
                val (px, py) = VenusAction.toPixel(p, w, h)
                bridge.dispatchLongPress(token, px.toFloat(), py.toFloat(), durationMs = 1000L)
                "long-pressed ($px, $py)"
            }
            "swipe" -> {
                if (action.points.size < 2) throw PhoneAgentError("Swipe 缺少起止坐标")
                val (x1, y1) = VenusAction.toPixel(action.points[0], w, h)
                val (x2, y2) = VenusAction.toPixel(action.points[1], w, h)
                bridge.dispatchSwipe(token, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durationMs = 300L)
                "swiped ($x1,$y1)->($x2,$y2)"
            }
            "drag" -> {
                if (action.points.size < 2) throw PhoneAgentError("Drag 缺少起止坐标")
                val (x1, y1) = VenusAction.toPixel(action.points[0], w, h)
                val (x2, y2) = VenusAction.toPixel(action.points[1], w, h)
                bridge.dispatchSwipe(token, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durationMs = 1000L)
                "dragged ($x1,$y1)->($x2,$y2)"
            }
            "scroll" -> {
                val (x1, y1, x2, y2) = computeScrollVector(action, w, h)
                bridge.dispatchSwipe(token, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durationMs = 300L)
                "scrolled ${action.direction ?: "down"} ($x1,$y1)->($x2,$y2)"
            }
            "type" -> {
                if (action.text.isEmpty()) throw PhoneAgentError("Type 缺少输入文本")
                val ok = bridge.inputText(token, action.text)
                if (!ok) throw PhoneAgentError("未能定位可编辑输入框，文本未输入")
                "typed ${action.text.length} chars"
            }
            "pressback" -> {
                val ok = bridge.performSystemAction(token, AccessibilityService.GLOBAL_ACTION_BACK)
                if (!ok) throw PhoneAgentError("执行返回键失败")
                "pressed back"
            }
            "presshome" -> {
                val ok = bridge.performSystemAction(token, AccessibilityService.GLOBAL_ACTION_HOME)
                if (!ok) throw PhoneAgentError("执行桌面键失败")
                "pressed home"
            }
            "pressrecent" -> {
                val ok = bridge.performSystemAction(token, AccessibilityService.GLOBAL_ACTION_RECENTS)
                if (!ok) throw PhoneAgentError("执行最近任务键失败")
                "pressed recent"
            }
            "notifications" -> {
                val ok = bridge.performSystemAction(token, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                if (!ok) throw PhoneAgentError("下拉通知栏失败")
                "opened notifications"
            }
            "pressenter" -> {
                val ok = bridge.inputText(token, "\n")
                if (!ok) throw PhoneAgentError("执行回车失败：未定位可编辑输入框")
                "pressed enter"
            }
            "launchapp", "launch" -> {
                val target = action.text.trim()
                if (target.isEmpty()) throw PhoneAgentError("LaunchApp 缺少应用名称或包名")
                SensitiveAppPolicy.blockedReason(target)?.let { throw PhoneAgentError(it) }
                val ok = bridge.launchApp(target)
                if (!ok) throw PhoneAgentError("未找到应用：$target")
                "launched $target"
            }
            "wait", "getscreenshot" -> "waited"
            else -> throw PhoneAgentError("不支持的控屏动作：${action.name}")
        }
    }

    override fun stopCurrentTask() {
        val token = activeToken.getAndSet(null)
        if (token != null) {
            bridge.endTask(token)
        }
        bridge.stopCurrentTask()
    }

    private fun requireToken(): String =
        activeToken.get() ?: throw PhoneAgentError("控屏任务未初始化或已停止")

    internal companion object {
        /** Computes a 40% screen swipe vector for a directional Scroll action, clamped to screen bounds. */
        fun computeScrollVector(action: PhoneAction, width: Int, height: Int): IntArray {
            val anchor = action.points.firstOrNull()?.let { VenusAction.toPixel(it, width, height) }
            val cx = anchor?.first ?: (width / 2)
            val cy = anchor?.second ?: (height / 2)
            val dx = (width * 0.20).toInt().coerceAtLeast(1)
            val dy = (height * 0.20).toInt().coerceAtLeast(1)
            val maxX = (width - 1).coerceAtLeast(0)
            val maxY = (height - 1).coerceAtLeast(0)
            return when (action.direction?.lowercase()) {
                "up" -> intArrayOf(cx, (cy - dy).coerceIn(0, maxY), cx, (cy + dy).coerceIn(0, maxY))
                "left" -> intArrayOf((cx + dx).coerceIn(0, maxX), cy, (cx - dx).coerceIn(0, maxX), cy)
                "right" -> intArrayOf((cx - dx).coerceIn(0, maxX), cy, (cx + dx).coerceIn(0, maxX), cy)
                else -> intArrayOf(cx, (cy + dy).coerceIn(0, maxY), cx, (cy - dy).coerceIn(0, maxY))
            }
        }
    }
}
