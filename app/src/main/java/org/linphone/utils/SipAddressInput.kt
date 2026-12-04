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
 * What a user typed into a contact's SIP address field (an-mobile-android#36).
 *
 * People type phone numbers there ("4253338358", "+1 425 333 8358", "sip:4253338358@pbx..."), which
 * were then stored as SIP addresses: shown as full URIs and not matched as numbers. Per the
 * decision on the issue, digits before the '@' are a phone number.
 */
object SipAddressInput {
    private val SCHEMES = listOf("sips:", "sip:")

    /** The phone number in [input]'s user part (separators removed), or null if it isn't one. */
    fun phoneNumberIn(input: String): String? {
        var value = input.trim()
        for (scheme in SCHEMES) {
            if (value.startsWith(scheme, ignoreCase = true)) {
                value = value.substring(scheme.length)
                break
            }
        }
        val userPart = value.substringBefore('@')
        return DialPrefixPolicy.dialableDigits(userPart)
    }
}
