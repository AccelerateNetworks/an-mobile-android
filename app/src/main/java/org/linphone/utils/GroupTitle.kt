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
 * The title of a group whose subject is only phone numbers (groups made on the web read "+1 206-209-8768,
 * +1 206-739-3026"): "(206) 209-8768, (206) 739-3026", without the user's own number. Any other subject is kept.
 * Display only: the subject on the server is not changed.
 */
object GroupTitle {
    /**
     * @param participantUsernames the user parts of the group's participants (the user is never one of them). When
     * some are numbers, a number of the subject that is not among them is the user's own and is left out.
     */
    fun display(subject: String, participantUsernames: List<String>): String {
        val pieces = subject.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (pieces.isEmpty()) return subject
        val numbers = arrayListOf<String>()
        for (piece in pieces) {
            val number = PhoneEntry.bareNumber(piece) ?: return subject
            if (number !in numbers) numbers.add(number)
        }
        val members = participantUsernames.mapNotNull { PhoneEntry.bareNumber(it) }
        var shown: List<String> = numbers
        if (members.isNotEmpty()) {
            shown = numbers.filter { it in members }
            if (shown.isEmpty()) shown = members.distinct()
        }
        return shown.joinToString(", ") { PhoneEntry.display(it) ?: it }
    }
}
