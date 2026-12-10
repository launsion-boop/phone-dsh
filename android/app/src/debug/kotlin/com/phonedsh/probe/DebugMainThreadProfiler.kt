// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import com.phonedsh.ui.PdshDebugPerf
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * DEBUG-only full-app performance profiler (tag `PDSHPerf`).
 *
 * Captures five complementary signals with low overhead:
 * 1. Main-thread Looper stalls (>= 20ms) + watchdog stack traces (>= 22ms)
 *    with guaranteed `com.phonedsh.*` attribution even when deep inside Compose/Android.
 * 2. StrictMode main-thread disk/SQLite/Keystore/network violations (deduplicated).
 * 3. Per-frame `FrameMetrics` jank breakdown (>= 24ms total) showing input/anim/layout/draw/sync/cmd/swap.
 * 4. 1-second windowed recomposition burst alerts (`>= 4` recomposes/sec per scope).
 * 5. Targeted slow-operation timers (`measureMain` & `:lib`'s `PdshDebugPerf.measure`).
 */
internal object DebugMainThreadProfiler {
    const val TAG: String = "PDSHPerf"

    private val installed = AtomicBoolean(false)
    private val dispatchStartMs = AtomicLong(0L)
    @Volatile private var appForeground: Boolean = true
    @Volatile private var currentMsg: String = ""
    @Volatile private var sampledThisDispatch = false
    @Volatile var currentScreen: String = "Boot"

    fun setAppForeground(foreground: Boolean) {
        appForeground = foreground
        if (!foreground) {
            dispatchStartMs.set(0L)
            sampledThisDispatch = false
        }
    }

    private val strictLastLogged = ConcurrentHashMap<String, Long>()
    private val recomposeWindows = ConcurrentHashMap<String, RecomposeWindow>()
    private var frameMetricsThread: HandlerThread? = null

    private class RecomposeWindow {
        var windowStartMs: Long = 0L
        var count: Int = 0
        var lastDetail: String = ""
    }

    fun installIfDebug() {
        if (!BuildConfig.DEBUG) return
        if (!installed.compareAndSet(false, true)) return

        val mainLooper = Looper.getMainLooper()
        val mainThread = mainLooper.thread

        mainLooper.setMessageLogging { line ->
            if (line.startsWith(">>>>>")) {
                currentMsg = line.removePrefix(">>>>> Dispatching to ").take(140)
                sampledThisDispatch = false
                dispatchStartMs.set(SystemClock.uptimeMillis())
            } else if (line.startsWith("<<<<<")) {
                val started = dispatchStartMs.getAndSet(0L)
                if (started > 0L && appForeground) {
                    val elapsed = SystemClock.uptimeMillis() - started
                    if (elapsed >= 20L) {
                        Log.w(TAG, "MAIN_STALL ${elapsed}ms screen=$currentScreen msg=$currentMsg")
                    }
                }
            }
        }

        val watchdog = Thread(
            {
                while (true) {
                    try {
                        Thread.sleep(if (appForeground) 12L else 250L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (!appForeground) continue
                    val started = dispatchStartMs.get()
                    if (started > 0L && !sampledThisDispatch) {
                        val elapsed = SystemClock.uptimeMillis() - started
                        if (elapsed >= 22L) {
                            sampledThisDispatch = true
                            val trace = mainThread.stackTrace
                            val top = trace.take(14)
                            val deepApp = trace.drop(14)
                                .filter { it.className.startsWith("com.phonedsh.") }
                                .take(6)
                            val sb = StringBuilder()
                            sb.append("MAIN_BLOCKED >=").append(elapsed)
                                .append("ms screen=").append(currentScreen)
                                .append(" msg=").append(currentMsg)
                            for (f in top) {
                                sb.append("\n    at ").append(f.className).append('.').append(f.methodName)
                                    .append('(').append(f.fileName).append(':').append(f.lineNumber).append(')')
                            }
                            if (deepApp.isNotEmpty()) {
                                sb.append("\n    --- app frames ---")
                                for (f in deepApp) {
                                    sb.append("\n    at ").append(f.className).append('.').append(f.methodName)
                                        .append('(').append(f.fileName).append(':').append(f.lineNumber).append(')')
                                }
                            }
                            Log.w(TAG, sb.toString())
                        }
                    }
                }
            },
            "pdsh-main-stall-watch",
        )
        watchdog.isDaemon = true
        watchdog.start()

        installStrictMode()

        PdshDebugPerf.slowOpSink = { label, ms, mainThreadFlag, detail ->
            val extra = if (detail.isBlank()) "" else " $detail"
            Log.w(TAG, "SLOW_OP screen=$currentScreen main=$mainThreadFlag label=$label ms=$ms$extra")
        }
        PdshDebugPerf.recomposeSink = { scope, detail ->
            noteRecompose(scope, detail)
        }

        Log.i(TAG, "DebugMainThreadProfiler installed (stall>=20ms, sample>=22ms, strictMode=on)")
    }

    private fun installStrictMode() {
        val builder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
            .detectCustomSlowCalls()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "pdsh-strictmode-log").apply { isDaemon = true }
            }
            builder.penaltyListener(executor) { violation ->
                val kind = violation.javaClass.simpleName
                val appFrames = violation.stackTrace
                    .filter { it.className.startsWith("com.phonedsh.") && !it.className.contains("DebugMainThreadProfiler") }
                    .take(5)
                val firstApp = appFrames.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    ?: violation.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    ?: "unknown"
                val key = "$kind|$firstApp"
                val now = SystemClock.uptimeMillis()
                val prev = strictLastLogged[key] ?: 0L
                if (now - prev < 2_000L) return@penaltyListener
                strictLastLogged[key] = now
                val chain = if (appFrames.isEmpty()) {
                    violation.stackTrace.take(5).joinToString(" <- ") { "${it.fileName}:${it.lineNumber}(${it.methodName})" }
                } else {
                    appFrames.joinToString(" <- ") { "${it.fileName}:${it.lineNumber}(${it.methodName})" }
                }
                Log.w(TAG, "STRICT_MAIN_IO screen=$currentScreen kind=$kind msg=${violation.message ?: ""} chain=$chain")
            }
        } else {
            builder.penaltyLog()
        }
        StrictMode.setThreadPolicy(builder.build())
    }

    fun attachFrameMetrics(window: Window) {
        if (!BuildConfig.DEBUG) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val thread = synchronized(this) {
            frameMetricsThread ?: HandlerThread("pdsh-frame-metrics").apply {
                isDaemon = true
                start()
            }.also { frameMetricsThread = it }
        }
        val handler = Handler(thread.looper)
        window.addOnFrameMetricsAvailableListener(
            { _, metrics, dropCount ->
                val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                val totalMs = totalNs / 1_000_000L
                if (totalMs >= 24L) {
                    val inputMs = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) / 1_000_000L
                    val animMs = metrics.getMetric(FrameMetrics.ANIMATION_DURATION) / 1_000_000L
                    val layoutMs = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) / 1_000_000L
                    val drawMs = metrics.getMetric(FrameMetrics.DRAW_DURATION) / 1_000_000L
                    val syncMs = metrics.getMetric(FrameMetrics.SYNC_DURATION) / 1_000_000L
                    val cmdMs = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION) / 1_000_000L
                    val swapMs = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION) / 1_000_000L
                    Log.w(
                        TAG,
                        "JANK_FRAME screen=$currentScreen total=${totalMs}ms drop=$dropCount " +
                            "input=${inputMs}ms anim=${animMs}ms layout=${layoutMs}ms draw=${drawMs}ms " +
                            "sync=${syncMs}ms cmd=${cmdMs}ms swap=${swapMs}ms",
                    )
                }
            },
            handler,
        )
    }

    inline fun <T> measureMain(
        label: String,
        warnMs: Long = 8L,
        detail: () -> String = { "" },
        block: () -> T,
    ): T {
        if (!BuildConfig.DEBUG || !isInstalled()) return block()
        val start = SystemClock.uptimeMillis()
        try {
            return block()
        } finally {
            val ms = SystemClock.uptimeMillis() - start
            val isMain = Looper.myLooper() == Looper.getMainLooper()
            if ((isMain && ms >= warnMs) || ms >= 40L) {
                val extra = detail()
                val suffix = if (extra.isBlank()) "" else " $extra"
                Log.w(TAG, "SLOW_OP screen=$currentScreen main=$isMain label=$label ms=$ms$suffix")
            }
        }
    }

    fun isInstalled(): Boolean = installed.get()

    fun noteRecompose(scope: String, detail: String = "") {
        if (!BuildConfig.DEBUG || !installed.get()) return
        val now = SystemClock.uptimeMillis()
        val win = recomposeWindows.computeIfAbsent(scope) { RecomposeWindow() }
        synchronized(win) {
            if (win.windowStartMs == 0L) {
                win.windowStartMs = now
                win.count = 1
                win.lastDetail = detail
                return
            }
            if (now - win.windowStartMs >= 1_000L) {
                if (win.count >= 4) {
                    val extra = if (win.lastDetail.isBlank()) "" else " last=(${win.lastDetail})"
                    Log.i(TAG, "RECOMPOSE_BURST screen=$currentScreen scope=$scope count=${win.count}/1s$extra")
                }
                win.windowStartMs = now
                win.count = 1
                win.lastDetail = detail
            } else {
                win.count++
                win.lastDetail = detail
            }
        }
    }
}
