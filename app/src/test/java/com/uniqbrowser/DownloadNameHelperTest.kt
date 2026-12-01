package com.uniqbrowser

import com.uniqbrowser.refactor.DownloadNameHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for DownloadNameHelper. No Android classes are used
 * here, so these run under `gradle :app:testDebugUnitTest` with JUnit only.
 */
class DownloadNameHelperTest {

    @Test
    fun `clean names pass through unchanged`() {
        assertEquals("report.pdf", DownloadNameHelper.sanitize("report.pdf"))
        assertEquals("my file (final).zip", DownloadNameHelper.sanitize("my file (final).zip"))
        assertEquals("archive.tar.gz", DownloadNameHelper.sanitize("archive.tar.gz"))
    }

    @Test
    fun `illegal and control characters become underscores`() {
        assertEquals("a_b_c_d_e_f_g_h_i", DownloadNameHelper.sanitize("a/b\\c:d*e?f\"g<h>i"))
        assertEquals("a_b", DownloadNameHelper.sanitize("a\u0000b"))
        assertEquals("a_b", DownloadNameHelper.sanitize("a\u007Fb"))
    }

    @Test
    fun `trailing dots and spaces are stripped and empty names get a fallback`() {
        assertEquals("file", DownloadNameHelper.sanitize("file..."))
        assertEquals("file", DownloadNameHelper.sanitize("  file  "))
        assertEquals("download", DownloadNameHelper.sanitize(""))
        assertEquals("download", DownloadNameHelper.sanitize("   "))
        assertEquals("download", DownloadNameHelper.sanitize("..."))
        assertEquals("___", DownloadNameHelper.sanitize("///"))
    }

    @Test
    fun `long names are truncated with the extension preserved`() {
        val longBase = "a".repeat(250)
        val sanitized = DownloadNameHelper.sanitize("$longBase.pdf")
        assertEquals(DownloadNameHelper.MAX_LENGTH, sanitized.length)
        assertTrue(sanitized.endsWith(".pdf"))
        assertEquals("a".repeat(DownloadNameHelper.MAX_LENGTH), DownloadNameHelper.sanitize(longBase))
    }

    @Test
    fun `split separates base and extension`() {
        assertEquals("report" to "pdf", DownloadNameHelper.split("report.pdf"))
        assertEquals("archive.tar" to "gz", DownloadNameHelper.split("archive.tar.gz"))
        assertEquals("notes" to "", DownloadNameHelper.split("notes"))
        assertEquals(".hidden" to "", DownloadNameHelper.split(".hidden"))
        assertEquals("file." to "", DownloadNameHelper.split("file."))
    }

    @Test
    fun `uniqueName returns the desired name when free`() {
        assertEquals("report.pdf", DownloadNameHelper.uniqueName("report.pdf", emptySet()))
    }

    @Test
    fun `uniqueName numbers collisions like DownloadCenter`() {
        val existing = setOf("report.pdf", "report (1).pdf")
        assertEquals("report (2).pdf", DownloadNameHelper.uniqueName("report.pdf", existing))
        val plain = setOf("notes", "notes (1)")
        assertEquals("notes (2)", DownloadNameHelper.uniqueName("notes", plain))
    }

    @Test
    fun `uniqueName skips to the first free number`() {
        val existing = setOf("a.txt", "a (1).txt", "a (3).txt")
        assertEquals("a (2).txt", DownloadNameHelper.uniqueName("a.txt", existing))
    }

    @Test
    fun `uniqueName accepts a predicate instead of a set`() {
        assertEquals("b (1).zip", DownloadNameHelper.uniqueName("b.zip") { it == "b.zip" })
        assertEquals("b.zip", DownloadNameHelper.uniqueName("b.zip") { false })
    }
}
