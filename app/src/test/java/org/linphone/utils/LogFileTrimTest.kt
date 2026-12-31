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

    private fun records(n: Int): String {
        val sb = StringBuilder()
        for (i in 1..n) {
            val ms = (i % 1000).toString().padStart(3, '0')
            sb.append("2026-12-31 09:33:54:$ms [app/belle-sip] MESSAGE record $i\n")
            if (i % 3 == 0) {
                // a SIP message: one record over several lines, only the first has the timestamp
                sb.append("REGISTER sips:example.com SIP/2.0\nVia: SIP/2.0/TLS 10.0.0.1:5061\nCall-ID: abc$i\n\n")
            }
        }
        return sb.toString()
    }

    @Test
    fun cutStartsAtARecordNotAContinuationLine() {
        val d = dir()
        val f = File(d, "linphone1.log")
        f.writeText(records(40_000))
        val max = 100_000L
        // try many cut points so some land inside a multi-line SIP record
        for (extra in 0 until 200 step 7) {
            f.writeText(records(40_000) + "x".repeat(extra) + "\n")
            LogFileTrim.keepTail(f, max)
            val head = f.readBytes().copyOfRange(0, 24)
            assertTrue("cut at +$extra starts with: " + String(head), LogFileTrim.isRecordHead(head))
            assertTrue(f.length() <= max)
        }
    }

    @Test
    fun tailWithoutRecordsFallsBackToLineStart() {
        val d = dir()
        val f = File(d, "linphone1.log")
        f.writeText(lines(100_000, "plain"))
        LogFileTrim.keepTail(f, 50_000L)
        assertTrue(f.readText().startsWith("plain line "))
        assertTrue(f.length() <= 50_000L)
    }

    @Test
    fun recordHeadPattern() {
        assertTrue(LogFileTrim.isRecordHead("2026-12-31 09:33:54:131 [x]".toByteArray()))
        assertFalse(LogFileTrim.isRecordHead("Via: SIP/2.0/TLS 10.0.0.1:5061;x".toByteArray()))
        assertFalse(LogFileTrim.isRecordHead("2026-12-31 09:33:54.131 [x]".toByteArray()))
        assertFalse(LogFileTrim.isRecordHead("short".toByteArray()))
    }
}
