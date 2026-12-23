package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckUrlMigrationTest {
    @Test
    fun migratesLegacyBelledonneUpdateUrls() {
        val legacyCases = listOf(
            "https://www.linphone.org/releases",
            "https://www.linphone.org/releases/",
            "https://download.linphone.org/releases",
            "https://download.linphone.org/releases/",
            "  http://DOWNLOAD.LINPHONE.ORG/Releases/  "
        )
        for (url in legacyCases) {
            assertTrue("Expected migration for $url", UpdateCheckUrlMigration.shouldMigrateLegacyUrl(url))
            assertEquals(
                UpdateCheckUrlMigration.AN_UPDATE_CHECK_SERVER_URL,
                UpdateCheckUrlMigration.migrateIfLegacy(url)
            )
        }
    }

    @Test
    fun preservesEmptyCustomNearMissAndAlreadyMigratedUrls() {
        val keepCases = listOf(
            null,
            "",
            "   ",
            UpdateCheckUrlMigration.AN_UPDATE_CHECK_SERVER_URL,
            "https://staging.example.com/app/linphone",
            "https://download.linphone.org/releases/ios",
            "https://linphone.org.example.com/releases",
            "https://download.linphone.org/releases?v=1",
            "ftp://download.linphone.org/releases"
        )
        for (url in keepCases) {
            assertFalse("Must not migrate $url", UpdateCheckUrlMigration.shouldMigrateLegacyUrl(url))
            assertNull(UpdateCheckUrlMigration.migrateIfLegacy(url))
        }
    }
}
