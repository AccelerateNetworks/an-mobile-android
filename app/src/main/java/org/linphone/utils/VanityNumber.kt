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
 * Turns a typed vanity number such as "1-800-FLOWERS" into the digits a keypad would send
 * (an-mobile-ios#34; Android's numpad already shows the letters, but typed letters were dialed
 * as a SIP username). Pure Kotlin so it can be unit tested on the JVM.
 */
object VanityNumber {
    private val KEYPAD: Map<Char, Char> = buildMap {
        "ABC".forEach { put(it, '2') }
        "DEF".forEach { put(it, '3') }
        "GHI".forEach { put(it, '4') }
        "JKL".forEach { put(it, '5') }
        "MNO".forEach { put(it, '6') }
        "PQRS".forEach { put(it, '7') }
        "TUV".forEach { put(it, '8') }
        "WXYZ".forEach { put(it, '9') }
    }
    private const val SEPARATORS = " -.()"

    /**
     * Digits for [input] if it starts like a number (digit or +) and contains at least one letter;
     * null otherwise (names, SIP usernames/addresses, plain numbers), so callers keep the input.
     */
    fun toDigits(input: String): String? {
        val trimmed = input.trim()
        val first = trimmed.firstOrNull() ?: return null
        if (!(first in '0'..'9' || first == '+')) return null

        val digits = StringBuilder()
        var hasLetter = false
        for (char in trimmed) {
            when {
                char in '0'..'9' || char == '+' || char == '*' || char == '#' -> digits.append(char)
                char.uppercaseChar() in KEYPAD -> {
                    digits.append(KEYPAD.getValue(char.uppercaseChar()))
                    hasLetter = true
                }
                char in SEPARATORS -> Unit
                else -> return null
            }
        }
        return if (hasLetter) digits.toString() else null
    }
}
