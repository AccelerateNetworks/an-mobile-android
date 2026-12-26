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
 * The form the PBX uses for a US/NANP number in a SIP address: 1NXXNXXXXXX, 11 digits without
 * a plus. The group chat server only knows participants under that form (the group bridge's
 * numbers register without the plus), so a +1 participant made it refuse the whole group, and
 * a number typed once as +1 and once as 1 showed as two suggestions. Extensions, short codes
 * and other countries' numbers are left as they are.
 *
 * Pure Kotlin on purpose so it can be unit tested without a Core.
 */
object PbxNumberForm {
    private val NANP_11 = Regex("^1[2-9]\\d{2}[2-9]\\d{6}$")

    /**
     * Returns [username] in PBX form when it is a NANP number (+1NXXNXXXXXX, 1NXXNXXXXXX or
     * NXXNXXXXXX, separators allowed), or null when it is anything else.
     *
     * @param countryCallingCode the account's international prefix without "+"; only "1" or
     * none (our accounts are all North American) allow a 10-digit number to be read as NANP
     */
    fun nanpUsername(username: String, countryCallingCode: String? = null): String? {
        val code = countryCallingCode?.trim()?.removePrefix("+").orEmpty()
        val trimmed = username.trim()
        if (code.isNotEmpty() && code != DialPrefixPolicy.NANP_COUNTRY_CODE && !trimmed.startsWith("+")) return null
        val wire = WireNumberCanonicalizer.canonicalWire(trimmed)
        return wire.takeIf { NANP_11.matches(it) }
    }

    /** Key that is the same for every form of one NANP number, and the username itself otherwise. */
    fun key(username: String, domain: String?, countryCallingCode: String? = null): String {
        val user = nanpUsername(username, countryCallingCode) ?: username
        return "$user@${domain.orEmpty().lowercase()}"
    }
}
