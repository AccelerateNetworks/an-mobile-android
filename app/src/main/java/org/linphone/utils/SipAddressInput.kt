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
 * Classifies what a user typed into a contact's SIP address field (an-mobile-android#36,
 * updated per Dec 10 decision 4.1).
 *
 * All calls route through FusionPBX, which rewrites the domain to the customer's own, and open
 * SIP-to-SIP calling is not supported. Any valid phone number or extension typed before '@' is
 * therefore saved as a phone number regardless of domain, while malformed digit strings (e.g.
 * 11 digits not starting with 1) stay untouched as typed.
 */
object SipAddressInput {
    private val SCHEMES = listOf("sips:", "sip:")

    fun phoneNumberIn(input: String, ownDomain: String? = null): String? {
        var value = input.trim()
        for (scheme in SCHEMES) {
            if (value.startsWith(scheme, ignoreCase = true)) {
                value = value.substring(scheme.length)
                break
            }
        }
        val userPart = value.substringBefore('@')
        val number = DialPrefixPolicy.dialableDigits(userPart) ?: return null
        if (!value.contains('@')) return number
        return number.takeIf { isValidPhoneNumberOrExtension(it) }
    }

    private fun isValidPhoneNumberOrExtension(number: String): Boolean {
        if (number.startsWith("+")) return number.length - 1 in 8..15
        if (number.length in 1..10) return true
        return number.length == 11 && number.startsWith("1")
    }
}
