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

    @Test
    fun identifiesLegacyBelledonneServerDefaultsAndPreservesCustom() {
        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("sips:rls@sip.linphone.org"))
        assertTrue(
            UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("  SIP:rls@SIP.LINPHONE.ORG:5060;transport=tls ")
        )
        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("sips:sip.linphone.org"))
        assertTrue(
            UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("\"RLS\" <sips:rls@sip.linphone.org;transport=tls>")
        )
        assertFalse(
            UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("sips:sip.linphone.org@acceleratenetworks.sip.callpipe.com")
        )
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("sips:rls@acceleratenetworks.sip.callpipe.com"))
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneRlsUri("sips:rls@sip.linphone.org.example.com"))
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneRlsUri(""))

        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneAccountCreatorUrl("https://subscribe.linphone.org/api/"))
        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneAccountCreatorUrl("http://SUBSCRIBE.LINPHONE.ORG"))
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneAccountCreatorUrl("https://provisioning.callpipe.com/api/"))
        assertFalse(
            UpdateCheckUrlMigration.isLegacyBelledonneAccountCreatorUrl("https://subscribe.linphone.org.example.com/api/")
        )

        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneContactsFilter("sip.linphone.org"))
        assertTrue(UpdateCheckUrlMigration.isLegacyBelledonneContactsFilter("  SIP.LINPHONE.ORG "))
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneContactsFilter("acceleratenetworks.sip.callpipe.com"))
        assertFalse(UpdateCheckUrlMigration.isLegacyBelledonneContactsFilter(""))

        // Verify mutation, idempotence, and preservation of custom values (parity with iOS)
        val store = mutableMapOf(
            "sip:rls_uri" to "sips:rls@sip.linphone.org",
            "account_creator:url" to "https://subscribe.linphone.org/api/",
            "ui:contacts_filter" to "sip.linphone.org"
        )
        val changed = UpdateCheckUrlMigration.clearLegacyBelledonneServerDefaults(
            getString = { s, k -> store["$s:$k"] },
            setString = { s, k, v -> store["$s:$k"] = v }
        )
        assertTrue(changed)
        assertEquals("", store["sip:rls_uri"])
        assertEquals("", store["account_creator:url"])
        assertEquals("", store["ui:contacts_filter"])
        assertFalse(
            UpdateCheckUrlMigration.clearLegacyBelledonneServerDefaults(
                getString = { s, k -> store["$s:$k"] },
                setString = { s, k, v -> store["$s:$k"] = v }
            )
        )

        store["sip:rls_uri"] = "sips:rls@an.callpipe.com"
        store["account_creator:url"] = "https://an.callpipe.com/api/"
        store["ui:contacts_filter"] = "an.callpipe.com"
        assertFalse(
            UpdateCheckUrlMigration.clearLegacyBelledonneServerDefaults(
                getString = { s, k -> store["$s:$k"] },
                setString = { s, k, v -> store["$s:$k"] = v }
            )
        )
        assertEquals("sips:rls@an.callpipe.com", store["sip:rls_uri"])
        assertEquals("https://an.callpipe.com/api/", store["account_creator:url"])
        assertEquals("an.callpipe.com", store["ui:contacts_filter"])
    }
}
