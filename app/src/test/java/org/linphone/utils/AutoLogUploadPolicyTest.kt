package org.linphone.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLogUploadPolicyTest {
    private val own = "https://example.sip.callpipe.com/app/linphone/log-upload.php?token=0123456789abcdef0123456789abcdef"

    @Test
    fun enabledOnlyWhenProvisionedNotDisabledAndOwnServer() {
        assertTrue(AutoLogUploadPolicy.isEnabled(true, false, own))
        assertFalse(AutoLogUploadPolicy.isEnabled(false, false, own))
        assertFalse(AutoLogUploadPolicy.isEnabled(true, true, own))
        assertFalse(AutoLogUploadPolicy.isEnabled(true, false, null))
        assertFalse(AutoLogUploadPolicy.isEnabled(true, false, ""))
        assertFalse(
            AutoLogUploadPolicy.isEnabled(true, false, "https://files.linphone.org/http-file-transfer-server/hft.php")
        )
    }

    @Test
    fun recognisesUpstreamServerOnly() {
        listOf(
            "https://files.linphone.org/http-file-transfer-server/hft.php",
            "https://files.linphone.org:443/http-file-transfer-server/hft.php",
            "  HTTP://Files.Linphone.ORG/x  ",
            "https://linphone.org/x"
        ).forEach { assertTrue(it, AutoLogUploadPolicy.isUpstreamServer(it)) }
        listOf(
            null,
            "",
            own,
            "https://linphone.org.example.com/x",
            "https://notlinphone.org/x",
            "ftp://files.linphone.org/x",
            "not a url"
        ).forEach { assertFalse("$it", AutoLogUploadPolicy.isUpstreamServer(it)) }
    }

    @Test
    fun largeLogsWaitForUnmeteredNetwork() {
        assertTrue(AutoLogUploadPolicy.mayUploadNow(unmetered = true, logBytes = 50L * 1024 * 1024))
        assertTrue(AutoLogUploadPolicy.mayUploadNow(unmetered = false, logBytes = 0))
        assertTrue(AutoLogUploadPolicy.mayUploadNow(unmetered = false, logBytes = AutoLogUploadPolicy.SMALL_LOG_BYTES - 1))
        assertFalse(AutoLogUploadPolicy.mayUploadNow(unmetered = false, logBytes = AutoLogUploadPolicy.SMALL_LOG_BYTES))
    }

    @Test
    fun dailyUploadDueAfterTwentyHours() {
        val now = 1_800_000_000_000L
        assertTrue(AutoLogUploadPolicy.isDailyUploadDue(0, now))
        assertTrue(AutoLogUploadPolicy.isDailyUploadDue(now - AutoLogUploadPolicy.DAILY_RECENT_ENOUGH_MS, now))
        assertFalse(AutoLogUploadPolicy.isDailyUploadDue(now - 60_000, now))
        // clock moved back: don't wait a day
        assertTrue(AutoLogUploadPolicy.isDailyUploadDue(now + 60_000, now))
    }
}
