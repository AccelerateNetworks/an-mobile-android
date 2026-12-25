/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
 * Formats US/NANP numbers for customer display as `(NXX) NXX-XXXX` (no leading '+', no '@domain').
 * Extensions, short codes, and non-NANP international numbers pass through unchanged.
 */
object PhoneNumberDisplayFormatter {
    private val NANP_11 = Regex("^1([2-9]\\d{2})([2-9]\\d{2})(\\d{4})$")

    fun formatForDisplay(raw: String): String {
        val trimmed = raw.trim()
        val userPart = trimmed
            .removePrefix("sip:")
            .removePrefix("sips:")
            .substringBefore('@')
            .trim()
        val wire = WireNumberCanonicalizer.canonicalWire(userPart)
        val match = NANP_11.matchEntire(wire)
        if (match != null) {
            val (npa, nxx, line) = match.destructured
            return "($npa) $nxx-$line"
        }
        return userPart
    }

    /**
     * Returns the formatted subtitle to show under a contact's display name, or null when the
     * caller is unknown / the display name already matches the number (avoiding duplicate lines).
     */
    fun subtitleUnderName(displayName: String?, rawNumber: String?): String? {
        if (rawNumber.isNullOrBlank()) return null
        val formatted = formatForDisplay(rawNumber)
        if (formatted.isBlank()) return null
        val name = displayName?.trim().orEmpty()
        if (name.isEmpty()) return null
        if (name.equals(formatted, ignoreCase = true)) return null
        // rawNumber is usually a SIP URI (sip:+1206...@domain): compare its formatted number part,
        // so "+12068180879" or "206-818-0879" as the name doesn't get the same number again below it
        if (formatForDisplay(name) == formatted) return null
        return formatted
    }
}
