// SPDX-License-Identifier: MIT
package com.phonedsh.ui

/** Release-build no-op stub; the active profiling hook lives only in `src/debug`. */
public object PdshDebugPerf {
    public inline fun <T> measure(
        label: String,
        warnMs: Long = 8L,
        detail: () -> String = { "" },
        block: () -> T,
    ): T = block()

    public fun noteRecompose(scope: String, detail: () -> String = { "" }) = Unit
}
