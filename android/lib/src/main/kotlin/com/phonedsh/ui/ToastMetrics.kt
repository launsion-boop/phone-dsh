// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the toast's sizes (iOS `HomeToast.swift`).
package com.phonedsh.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

public object ToastMetrics {
    /** Source: `HomeToast.swift` 2 s. Confidence: exact. */
    public const val DURATION_MS: Long = 2_000

    /** Source: `HomeToast.swift` frame(minHeight: 40). Confidence: exact. */
    public val minHeight: Dp get() = 40.dp

    /** Source: `HomeToast.swift` padding(.horizontal, 16). Confidence: exact. */
    public val innerInset: Dp get() = 16.dp

    /** Source: `HomeToast.swift` padding(.horizontal, 24). Confidence: exact. */
    public val outerInset: Dp get() = 24.dp

    /** Source: `HomeToast.swift` padding(.top, 8). Confidence: exact. */
    public val topInset: Dp get() = 8.dp

    /** Source: `HomeToast.swift` HStack(spacing: 8). Confidence: exact. */
    public val gap: Dp get() = 8.dp

    /** Source: `HomeToast.swift` 14 pt glyph. Confidence: exact. */
    public val icon: Dp get() = 14.dp

    /** Source: `HomeToast.swift` shadow radius 10. Confidence: close. */
    public val shadow: Dp get() = 10.dp

    /** Source: `HomeToast.swift` 14 pt medium. Confidence: exact. */
    public val textSize: TextUnit get() = 14.sp
}
