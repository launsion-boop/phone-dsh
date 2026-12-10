// JVM unit tests for token-free diagnostics report generation and export (BUG-AND-714).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.ui.page.ExportScreenState
import com.phonedsh.ui.page.FactState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostDiagnosticsExportTest {

    @Test
    fun `writeDiagnosticsReport writes report file and projects shareable ExportScreenState`() {
        val tempDir = Files.createTempDirectory("pdsh-diag-test").toFile()
        try {
            val input = HostDiagnosticsInput(
                appVersion = "1.2.3",
                buildNumber = "42",
                environment = "release",
                device = "Pixel 9",
                androidSdkInt = 35,
                engineStateLabel = "运行中",
                hostStateLabel = "RUNNING",
                workerReady = true,
                webViewProvider = "com.google.android.webview",
                webViewVersion = "131.0.0",
                webViewVerdict = "SUPPORTED",
                activeProviderLabel = "DeepSeek",
                providerConfigured = true,
                mcpServerCount = 2,
                workspaceFolderCount = 3,
                sessionCount = 5,
                lastError = null,
                generatedAtMs = 1_763_942_400_000L,
            )

            val result = writeDiagnosticsReport(tempDir, input)
            val writtenFile = result.lastWrittenFile
            assertNotNull(writtenFile)
            assertTrue(writtenFile!!.isFile)
            assertTrue(writtenFile.parentFile?.name == "diagnostics")
            assertTrue(writtenFile.name.startsWith("pdsh-diagnostics-"))

            val content = writtenFile.readText(Charsets.UTF_8)
            assertTrue(content.contains("FormatVersion: $DIAGNOSTICS_FORMAT_VERSION"))
            assertTrue(content.contains("AppVersion: 1.2.3 (build 42)"))
            assertTrue(content.contains("ActiveModelProvider: DeepSeek"))
            assertTrue(content.contains("McpServerCount: 2"))
            assertTrue(content.contains("WorkspaceFolderCount: 3"))
            assertFalse("report must never carry api keys", content.contains("sk-"))

            val screenState = ExportScreenState.from(result.facts)
            assertEquals(FactState.YES, screenState.written)
            assertTrue(screenState.canShare)
            assertEquals(writtenFile.name, screenState.fileName)
            assertTrue(screenState.previewReported)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `writeDiagnosticsReport surfaces write error when cache root is blocked by a file`() {
        val blockingFile = Files.createTempFile("pdsh-diag-block", ".tmp").toFile()
        try {
            val input = HostDiagnosticsInput(
                appVersion = "1.0.0",
                buildNumber = "1",
                environment = "debug",
                device = "Test",
                androidSdkInt = 35,
                engineStateLabel = "已停止",
                hostStateLabel = "STOPPED",
                workerReady = false,
                webViewProvider = null,
                webViewVersion = null,
                webViewVerdict = null,
                activeProviderLabel = null,
                providerConfigured = false,
                mcpServerCount = null,
                workspaceFolderCount = null,
                sessionCount = null,
                lastError = null,
            )

            val result = writeDiagnosticsReport(blockingFile, input)
            assertEquals(FactState.NO, result.facts.snapshot?.written)
            assertNotNull(result.facts.snapshot?.writeError)
            assertFalse(ExportScreenState.from(result.facts).canShare)
        } finally {
            blockingFile.delete()
        }
    }
}
