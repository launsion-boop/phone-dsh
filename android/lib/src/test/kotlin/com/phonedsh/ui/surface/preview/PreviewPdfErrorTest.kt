// Regression tests for BUG-AND-406: corrupted/encrypted/oversized PDFs must
// transition to the failure card rather than hanging or crashing.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.surface.preview

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.theme.PdshTheme
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PreviewPdfErrorTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `runPdfRender maps IO, Security, IllegalState, IllegalArgument and OOM to empty pages`() {
        val ioResult = runPdfRender { throw IOException("truncated pdf") }
        assertEquals(PdfPages.EMPTY, ioResult)

        val encryptedResult = runPdfRender { throw SecurityException("password required") }
        assertEquals(PdfPages.EMPTY, encryptedResult)

        val malformedResult = runPdfRender { throw IllegalStateException("corrupt xref") }
        assertEquals(PdfPages.EMPTY, malformedResult)

        val invalidDimResult = runPdfRender { throw IllegalArgumentException("bad page size") }
        assertEquals(PdfPages.EMPTY, invalidDimResult)

        val oomResult = runPdfRender { throw OutOfMemoryError("oversized pdf page") }
        assertEquals(PdfPages.EMPTY, oomResult)
    }

    @Test
    fun `renderPdf returns empty pages instead of null or crashing on missing file`() {
        val missing = File(System.getProperty("java.io.tmpdir"), "nonexistent-bug-and-406.pdf")
        if (missing.exists()) missing.delete()
        val result = renderPdf(missing, targetWidthPx = 480, background = 0xFFFFFFFF.toInt())
        assertTrue(result.pages.isEmpty())
        assertEquals(0, result.total)
    }

    @Test
    fun `PdfBody shows failure card instead of hanging when PDF is encrypted or corrupted`() {
        val tempPdf = Files.createTempFile("bug-and-406-encrypted", ".pdf")
        try {
            Files.write(tempPdf, "not a valid pdf".toByteArray(Charsets.UTF_8))
            compose.setContent {
                PdshTheme {
                    PdfBody(
                        file = tempPdf,
                        render = { _, _, _ ->
                            runPdfRender { throw SecurityException("password required") }
                        },
                    )
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText(UiStrings.PREVIEW_PDF_FAILED)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText(UiStrings.PREVIEW_PDF_FAILED).assertIsDisplayed()
            compose.onNodeWithText(UiStrings.PREVIEW_PDF_FAILED_HINT).assertIsDisplayed()
            assertEquals(
                0,
                compose.onAllNodesWithText(UiStrings.PREVIEW_PDF_RENDERING)
                    .fetchSemanticsNodes()
                    .size,
            )
        } finally {
            Files.deleteIfExists(tempPdf)
        }
    }
}
