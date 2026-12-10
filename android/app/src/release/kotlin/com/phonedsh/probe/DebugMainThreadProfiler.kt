// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.view.Window

/** Release-build no-op stub; the full profiler lives only in `src/debug`. */
internal object DebugMainThreadProfiler {
    const val TAG: String = "PDSHPerf"
    @Volatile var currentScreen: String = ""

    fun setAppForeground(foreground: Boolean) = Unit
    fun installIfDebug() = Unit
    fun attachFrameMetrics(window: Window) = Unit

    inline fun <T> measureMain(
        label: String,
        warnMs: Long = 8L,
        detail: () -> String = { "" },
        block: () -> T,
    ): T = block()

    fun isInstalled(): Boolean = false
    fun noteRecompose(scope: String, detail: String = "") = Unit
}
