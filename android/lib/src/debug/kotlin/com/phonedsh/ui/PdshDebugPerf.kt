// SPDX-License-Identifier: MIT
package com.phonedsh.ui

import android.os.Looper
import android.os.SystemClock

/**
 * Lightweight zero-overhead DEBUG profiling hook for `:lib` UI components.
 * In release builds and unit tests [slowOpSink] and [recomposeSink] stay null,
 * so every call reduces to a single volatile null-check.
 */
public object PdshDebugPerf {
    @Volatile public var slowOpSink: ((label: String, ms: Long, mainThread: Boolean, detail: String) -> Unit)? = null
    @Volatile public var recomposeSink: ((scope: String, detail: String) -> Unit)? = null

    public inline fun <T> measure(
        label: String,
        warnMs: Long = 8L,
        detail: () -> String = { "" },
        block: () -> T,
    ): T {
        val sink = slowOpSink ?: return block()
        val start = SystemClock.uptimeMillis()
        try {
            return block()
        } finally {
            val ms = SystemClock.uptimeMillis() - start
            val isMain = Looper.myLooper() == Looper.getMainLooper()
            if ((isMain && ms >= warnMs) || ms >= 40L) {
                sink(label, ms, isMain, detail())
            }
        }
    }

    public fun noteRecompose(scope: String, detail: () -> String = { "" }) {
        val sink = recomposeSink ?: return
        sink(scope, detail())
    }
}
