// Real, token-free diagnostics report exporter and share helper (BUG-AND-714).
// SPDX-License-Identifier: MIT
//
// Security boundary: diagnostics reports NEVER contain API keys, bearer tokens,
// phone numbers, session transcripts, or raw header secrets. Only coarse runtime
// readiness, device/app metadata, kernel verdict, and counts are written.
package com.phonedsh.probe

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.phonedsh.ui.page.ExportFacts
import com.phonedsh.ui.page.ExportSnapshot
import com.phonedsh.ui.page.FactState
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Measured, secret-free inputs for generating a diagnostics report. */
internal data class HostDiagnosticsInput(
    val appVersion: String,
    val buildNumber: String,
    val environment: String,
    val device: String,
    val androidSdkInt: Int,
    val engineStateLabel: String,
    val hostStateLabel: String,
    val workerReady: Boolean,
    val webViewProvider: String?,
    val webViewVersion: String?,
    val webViewVerdict: String?,
    val activeProviderLabel: String?,
    val providerConfigured: Boolean,
    val mcpServerCount: Int?,
    val workspaceFolderCount: Int?,
    val sessionCount: Int?,
    val lastError: String?,
    val generatedAtMs: Long = System.currentTimeMillis(),
)

/** Export state published by the host coordinator. */
internal data class HostExportState(
    val facts: ExportFacts = ExportFacts(),
    val lastWrittenFile: File? = null,
)

internal const val DIAGNOSTICS_FORMAT_VERSION: String = "android-diag-v1"
private const val DIAGNOSTICS_CACHE_DIRECTORY: String = "diagnostics"
private val DIAGNOSTICS_FILE_TIMESTAMP: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

/** Builds a clean, token-free plain-text diagnostics summary. */
internal fun formatDiagnosticsReport(input: HostDiagnosticsInput): String = buildString {
    val generatedIso = Instant.ofEpochMilli(input.generatedAtMs).toString()
    appendLine("PhoneDSH Diagnostics Report")
    appendLine("===========================")
    appendLine("FormatVersion: $DIAGNOSTICS_FORMAT_VERSION")
    appendLine("GeneratedAt: $generatedIso")
    appendLine("AppVersion: ${input.appVersion} (build ${input.buildNumber})")
    appendLine("Environment: ${input.environment}")
    appendLine("Device: ${input.device} (Android API ${input.androidSdkInt})")
    appendLine()
    appendLine("[Engine & Host]")
    appendLine("EngineState: ${input.engineStateLabel}")
    appendLine("HostState: ${input.hostStateLabel}")
    appendLine("WorkerReady: ${input.workerReady}")
    appendLine("WebViewProvider: ${input.webViewProvider ?: "unknown"}")
    appendLine("WebViewVersion: ${input.webViewVersion ?: "unknown"}")
    appendLine("WebViewKernelVerdict: ${input.webViewVerdict ?: "unknown"}")
    appendLine()
    appendLine("[Configuration & Counts]")
    appendLine("ActiveModelProvider: ${input.activeProviderLabel ?: "unconfigured"}")
    appendLine("ProviderTrafficReady: ${input.providerConfigured}")
    appendLine("McpServerCount: ${input.mcpServerCount?.toString() ?: "unknown"}")
    appendLine("WorkspaceFolderCount: ${input.workspaceFolderCount?.toString() ?: "unknown"}")
    appendLine("SessionCount: ${input.sessionCount?.toString() ?: "unknown"}")
    appendLine()
    appendLine("[Recent Error]")
    appendLine(input.lastError?.take(240)?.ifBlank { "none" } ?: "none")
}

/**
 * Writes the diagnostics report into `<cacheDir>/diagnostics/` and returns the resulting
 * [HostExportState]. Pure directory parameter allows direct JVM unit testing.
 */
internal fun writeDiagnosticsReport(
    cacheDir: File,
    input: HostDiagnosticsInput,
): HostExportState {
    val preview = formatDiagnosticsReport(input)
    val baseSnapshot = ExportSnapshot(
        reportStatus = if (input.workerReady) "运行正常" else input.engineStateLabel,
        environment = input.environment,
        device = input.device,
        formatVersion = DIAGNOSTICS_FORMAT_VERSION,
        preview = preview,
    )
    return try {
        val dir = File(cacheDir, DIAGNOSTICS_CACHE_DIRECTORY)
        if (!dir.isDirectory && !dir.mkdirs()) {
            return HostExportState(
                facts = ExportFacts(
                    snapshot = baseSnapshot.copy(
                        written = FactState.NO,
                        writeError = "无法创建诊断报告缓存目录",
                    ),
                ),
            )
        }
        val stamp = DIAGNOSTICS_FILE_TIMESTAMP.format(Instant.ofEpochMilli(input.generatedAtMs))
        val fileName = "pdsh-diagnostics-$stamp.txt"
        val file = File(dir, fileName)
        file.writeText(preview, Charsets.UTF_8)
        HostExportState(
            facts = ExportFacts(
                snapshot = baseSnapshot.copy(
                    written = FactState.YES,
                    fileName = fileName,
                    writeError = null,
                ),
            ),
            lastWrittenFile = file,
        )
    } catch (failure: Exception) {
        HostExportState(
            facts = ExportFacts(
                snapshot = baseSnapshot.copy(
                    written = FactState.NO,
                    writeError = failure.message?.substringBefore('\n')?.take(140) ?: "写入诊断报告失败",
                ),
            ),
        )
    }
}

/** Shares a previously written diagnostics file through Android's `FileProvider` share sheet. */
internal fun shareDiagnosticsReport(context: Context, file: File): String? {
    if (!file.isFile) return "诊断文件不存在，请先重新写入报告"
    val uri = try {
        FileProvider.getUriForFile(context, context.packageName + TRANSCRIPT_PROVIDER_SUFFIX, file)
    } catch (_: IllegalArgumentException) {
        return "当前宿主无法通过安全共享通道分享该诊断文件"
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(send, "分享诊断报告").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        val activity = context.findHostActivity()
        if (activity != null) {
            activity.startActivity(chooser)
        } else {
            context.startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        null
    } catch (_: ActivityNotFoundException) {
        "没有可以接收诊断文件的应用"
    } catch (_: SecurityException) {
        "系统拒绝启动分享面板"
    }
}

internal fun androidDeviceSummary(): String =
    listOfNotNull(
        Build.MANUFACTURER?.takeIf(String::isNotBlank),
        Build.MODEL?.takeIf(String::isNotBlank),
    ).distinct().joinToString(" ").ifBlank { "Android" }

private fun Context.findHostActivity(): android.app.Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is android.app.Activity) return current
        current = current.baseContext
    }
    return current as? android.app.Activity
}
