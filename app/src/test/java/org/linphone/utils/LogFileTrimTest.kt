package org.linphone.utils

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogFileTrimTest {
    private fun dir(): File = Files.createTempDirectory("logtrim").toFile()

    private fun lines(n: Int, tag: String) = (1..n).joinToString("") { "$tag line $it\n" }

    @Test
    fun oversizedOlderFileKeepsNewestWholeLines() {
        val d = dir()
        val old = File(d, "linphone1.log")
        old.writeText(lines(100_000, "old")) // ~1.6 MB
        val max = 200_000L
        val removed = LogFileTrim.trimOversized(d, "linphone", max)
        assertTrue(removed > 0)
        val text = old.readText()
        assertTrue(old.length() <= max)
        assertTrue(text.startsWith("old line "))
        assertTrue(text.endsWith("old line 100000\n"))
        assertFalse(File(d, "linphone1.log.trim").exists())
    }

    @Test
    fun filesWithinLimitPlusMarginAreLeftAlone() {
        val d = dir()
        val open = File(d, "linphone2.log")
        val content = "x".repeat(1000) + "\n"
        open.writeText(content.repeat(300)) // ~300 KB, under 200 KB + 256 KB margin
        val before = open.length()
        assertEquals(0L, LogFileTrim.trimOversized(d, "linphone", 200_000L))
        assertEquals(before, open.length())
    }

    @Test
    fun missingFilesAreFine() {
        assertEquals(0L, LogFileTrim.trimOversized(dir(), "linphone", 5L * 1024 * 1024))
    }

    @Test
    fun bothFilesTrimmedIndependently() {
        val d = dir()
        File(d, "linphone1.log").writeText(lines(80_000, "a"))
        File(d, "linphone2.log").writeText(lines(80_000, "b"))
        LogFileTrim.trimOversized(d, "linphone", 100_000L)
        assertTrue(File(d, "linphone1.log").length() <= 100_000L)
        assertTrue(File(d, "linphone2.log").length() <= 100_000L)
        assertTrue(File(d, "linphone2.log").readText().endsWith("b line 80000\n"))
    }
}
