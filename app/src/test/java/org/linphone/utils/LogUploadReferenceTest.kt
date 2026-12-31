package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LogUploadReferenceTest {
    private val locator =
        "https://applogs.example.com/an-app-logs/pbx.example.com/100/0f8e7d6c-1111-2222-3333-444455556666/20261231T203944Z-8885a2.gz"

    @Test
    fun referenceIsTheStoredFileName() {
        assertEquals("20261231T203944Z-8885a2", LogUploadReference.reference(locator))
    }

    @Test
    fun referenceNeverCarriesTheQuery() {
        val withToken = "https://applogs.example.com/v1/upload?d=pbx.example.com&e=100&u=abc&t=0123456789abcdef"
        val ref = LogUploadReference.reference(withToken)
        assertEquals("upload", ref)
        assertFalse(ref!!.contains("t="))
        assertEquals("20261231T203944Z-8885a2", LogUploadReference.reference("$locator?t=secret#frag"))
    }

    @Test
    fun unusableAnswersHaveNoReference() {
        assertNull(LogUploadReference.reference(null))
        assertNull(LogUploadReference.reference(""))
        assertNull(LogUploadReference.reference("   "))
        assertNull(LogUploadReference.reference("https://applogs.example.com"))
        assertNull(LogUploadReference.reference("https://applogs.example.com/"))
        assertNull(LogUploadReference.reference("https://applogs.example.com/?t=secret"))
        assertNull(LogUploadReference.reference("https://host/dir/na me.gz"))
        assertNull(LogUploadReference.reference("https://host/dir/<script>.gz"))
        assertNull(LogUploadReference.reference("https://host/dir/" + "a".repeat(65)))
        assertNull(LogUploadReference.reference("https://host/dir/..gz"))
        assertNull(LogUploadReference.reference("not a url"))
    }

    @Test
    fun redactHidesOnlyTheQuery() {
        assertEquals(
            "https://applogs.example.com/v1/upload?…",
            LogUploadReference.redact("https://applogs.example.com/v1/upload?d=a&e=1&u=x&t=secret")
        )
        assertEquals("https://files.example.com/upload?…", LogUploadReference.redact("https://files.example.com/upload#t=x"))
        assertEquals(locator, LogUploadReference.redact(locator))
        assertEquals("", LogUploadReference.redact(null))
        assertEquals("", LogUploadReference.redact(""))
    }
}
