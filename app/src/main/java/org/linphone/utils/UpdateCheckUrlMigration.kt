package org.linphone.utils

import java.net.URI

/**
 * Pure update-check URL migration helper shared across Android & iOS (#29 / #8).
 * Replaces legacy Belledonne update-check root URLs with Accelerate Networks' update server
 * while preserving custom provisioned/MDM URLs, near-misses, and absent/empty values.
 */
object UpdateCheckUrlMigration {
    const val AN_UPDATE_CHECK_SERVER_URL = "https://acceleratenetworks.sip.callpipe.com/app/linphone"

    private val LEGACY_UPSTREAM_HOSTS = setOf(
        "www.linphone.org",
        "download.linphone.org"
    )

    fun shouldMigrateLegacyUrl(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        if (host !in LEGACY_UPSTREAM_HOSTS) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        val normalizedPath = (uri.path ?: "").lowercase().trim('/')
        return normalizedPath == "releases"
    }

    fun migrateIfLegacy(raw: String?): String? {
        return if (shouldMigrateLegacyUrl(raw)) AN_UPDATE_CHECK_SERVER_URL else null
    }
}
