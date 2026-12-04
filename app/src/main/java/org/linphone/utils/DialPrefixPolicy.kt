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
 * Decides whether the account's international prefix may be applied to a dialed string
 * (an-mobile-android#49).
 *
 * liblinphone's DialPlan::formatPhoneNumber keeps only the national-number length of
 * digits when it prepends the country code, so with the US prefix 42533383589 became
 * +12533383589 and 447911123456 became +17911123456: the wrong person was called.
 * For the North American prefix we only let liblinphone format strings that are
 * unambiguously NANP; anything else is dialed exactly as typed.
 *
 * Pure Kotlin on purpose so it can be unit tested without a Core.
 */
object DialPrefixPolicy {
    const val NANP_COUNTRY_CODE = "1"

    private val VISUAL_SEPARATORS = Regex("[\\s().\\-/]")

    /** Strips the separators people type or paste between digits; returns null if anything else remains. */
    fun dialableDigits(input: String): String? {
        val stripped = input.trim().replace(VISUAL_SEPARATORS, "")
        if (stripped.isEmpty()) return null
        val body = if (stripped.startsWith("+")) stripped.substring(1) else stripped
        if (body.isEmpty() || !body.all { it in '0'..'9' }) return null
        return stripped
    }

    /**
     * @param input what the user dialed or what a tel: link/contact holds
     * @param prefixEnabled the account's "apply prefix for calls and chats" setting
     * @param countryCallingCode the account's international prefix, without "+"
     */
    fun shouldApplyPrefix(input: String, prefixEnabled: Boolean, countryCallingCode: String?): Boolean {
        if (!prefixEnabled) return false
        val number = dialableDigits(input) ?: return false // SIP URI, username, star code with letters...
        // Already international: liblinphone keeps it as is, the flag is harmless.
        if (number.startsWith("+") || number.startsWith("011")) return true

        val code = countryCallingCode?.trim()?.removePrefix("+").orEmpty()
        if (code != NANP_COUNTRY_CODE) {
            // Only the NANP truncation is reported and specified; keep upstream behaviour elsewhere.
            return true
        }
        return when (number.length) {
            10 -> true
            11 -> number.startsWith(NANP_COUNTRY_CODE)
            else -> false
        }
    }
}
