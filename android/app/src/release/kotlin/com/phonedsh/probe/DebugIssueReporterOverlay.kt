// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import androidx.compose.runtime.Composable

/**
 * Release no-op stub: the in-app debug issue reporter is compiled only in debug
 * builds (`app/src/debug/kotlin/.../DebugIssueReporterOverlay.kt`, DEV-01).
 * Release therefore carries no overlay code, no WindowManager window and no
 * screenshot capability.
 */
@Composable
internal fun DebugIssueReporterOverlay(
    screen: String,
    activeBot: String,
    adbEndpoint: String,
) = Unit
