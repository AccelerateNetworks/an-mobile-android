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

    /**
     * Returns true when a SIP RLS URI targets Belledonne's `sip.linphone.org` presence server (iOS #8).
     * Handles user@host, userless (`sips:sip.linphone.org`), and `<...>` / display-name forms.
     */
    fun isLegacyBelledonneRlsUri(raw: String?): Boolean {
        var s = raw?.trim()?.lowercase().orEmpty()
        val lt = s.indexOf('<')
        val gt = s.lastIndexOf('>')
        if (lt in 0 until gt) {
            s = s.substring(lt + 1, gt).trim()
        }
        val withoutScheme = when {
            s.startsWith("sips:") -> s.removePrefix("sips:")
            s.startsWith("sip:") -> s.removePrefix("sip:")
            else -> return false
        }
        val beforeParams = withoutScheme.substringBefore(';')
        val atIdx = beforeParams.lastIndexOf('@')
        val hostPort = if (atIdx >= 0) beforeParams.substring(atIdx + 1) else beforeParams
        val host = hostPort.substringBefore(':')
        return host == "sip.linphone.org"
    }

    /** Returns true when `[account_creator] url` points at Belledonne's `subscribe.linphone.org` (iOS #8). */
    fun isLegacyBelledonneAccountCreatorUrl(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return uri.host?.lowercase() == "subscribe.linphone.org"
    }

    /** Returns true when `[ui] contacts_filter` is still the stock `sip.linphone.org` default (iOS #8). */
    fun isLegacyBelledonneContactsFilter(raw: String?): Boolean {
        return raw?.trim()?.lowercase() == "sip.linphone.org"
    }

    /**
     * Clears legacy Belledonne defaults (`rls_uri`, `account_creator.url`, `contacts_filter`)
     * via lambdas so the mutation and idempotence are directly unit-testable (parity with iOS).
     */
    fun clearLegacyBelledonneServerDefaults(
        getString: (section: String, key: String) -> String?,
        setString: (section: String, key: String, value: String) -> Unit
    ): Boolean {
        var changed = false
        if (isLegacyBelledonneRlsUri(getString("sip", "rls_uri"))) {
            setString("sip", "rls_uri", "")
            changed = true
        }
        if (isLegacyBelledonneAccountCreatorUrl(getString("account_creator", "url"))) {
            setString("account_creator", "url", "")
            changed = true
        }
        if (isLegacyBelledonneContactsFilter(getString("ui", "contacts_filter"))) {
            setString("ui", "contacts_filter", "")
            changed = true
        }
        return changed
    }
}
