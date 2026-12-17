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
 * Canonicalizes valid US/NANP numbers to Accelerate Networks' wire format (`1NXXNXXXXXX`, no '+'),
 * matching sms.callpipe.com, fusionpbx-webtexting Canonical::wire, and iOS.
 */
object WireNumberCanonicalizer {
    private val ALLOWED_CHARS = Regex("^[0-9 .\\-()+]+$")
    private val NANP_10 = Regex("^[2-9]\\d{2}[2-9]\\d{6}$")
    private val NANP_11 = Regex("^1[2-9]\\d{2}[2-9]\\d{6}$")

    fun canonicalWire(input: String): String {
        val trimmed = input.replace("\u00A0", " ").replace("%20", " ").trim()
        if (trimmed.isEmpty() || !ALLOWED_CHARS.matches(trimmed)) return input
        if (trimmed.length > 1 && trimmed.substring(1).contains('+')) return input

        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return input

        if (!hasPlus && digits.length == 10 && NANP_10.matches(digits)) {
            return "1$digits"
        }
        if (digits.length == 11 && NANP_11.matches(digits)) {
            return digits
        }
        return input
    }
}
