/*
 * Copyright (c) 2026 Accelerate Networks.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.utils

/**
 * Stock Linphone configs, the linphone.org account assistant and older builds stored the linphone.org list server
 * (rls) and conference factories, in [sip] rls_uri, in each friend list's own RLS address (friends DB, which
 * provisioning never touches) and in account params. On a PBX account they only make the app SUBSCRIBE or INVITE
 * linphone.org through our proxy, which refuses to relay them. They are dropped at every core start unless an
 * account really is on linphone.org.
 */
object UpstreamServiceUris {
    private const val UPSTREAM_DOMAIN = "linphone.org"

    fun isUpstreamDomain(domain: String?): Boolean {
        val d = domain?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        return d == UPSTREAM_DOMAIN || d.endsWith(".$UPSTREAM_DOMAIN")
    }

    /** Host of a SIP URI such as "sips:rls@sip.linphone.org;transport=tls" or "<sip:host:5061>"; null if none. */
    fun sipUriDomain(uri: String?): String? {
        var s = uri?.trim()?.removePrefix("<")?.trim().orEmpty()
        if (s.isEmpty()) return null
        val colon = s.indexOf(':')
        if (colon > 0 && s.substring(0, colon).lowercase() in setOf("sip", "sips")) s = s.substring(colon + 1)
        s = s.substringAfterLast('@')
        val host = if (s.startsWith("[")) {
            s.substringBefore(']') + "]"
        } else {
            s.takeWhile { it != ':' && it != ';' && it != '>' && it != '?' }
        }
        return host.takeIf { it.isNotEmpty() }
    }

    /** Whether a service URI on [domain] should be dropped, given the identity domains of the accounts. */
    fun shouldDrop(domain: String?, accountDomains: Collection<String?>): Boolean {
        return isUpstreamDomain(domain) && accountDomains.none { isUpstreamDomain(it) }
    }
}
