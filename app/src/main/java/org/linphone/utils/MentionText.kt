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
 * @mentions in a group conversation, written the same way as the iPhone app. Pure: user parts as strings, no core.
 *
 * App users are mentioned as "@<user>". A US/Canada phone number member is mentioned as "@(206) 858-9310": in a
 * texting group the carrier recipients read the message as it is, and a raw "12068589310" reads as noise.
 */
object MentionText {
    /** A mention found in a message: where it is and which member it names. */
    data class Found(val start: Int, val end: Int, val index: Int)

    /** What a picked member becomes in the message, after the "@". */
    fun insertion(username: String): String {
        val shown = PhoneNumberDisplayFormatter.formatForDisplay(username)
        return if (shown != username && shown.startsWith("(")) shown else username
    }

    /**
     * The members the mention picker offers: never our own account, nor any other member with our own user part,
     * whatever its domain (the texting bridge's web device of our extension is one).
     */
    fun <T> pickable(members: List<T>, username: (T) -> String?, ownUsernames: Collection<String?>): List<T> {
        val own = ownUsernames.mapNotNull { it?.trim()?.lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (own.isEmpty()) return members
        return members.filter { member ->
            val user = username(member)?.trim()?.lowercase()
            user.isNullOrEmpty() || user !in own
        }
    }

    /**
     * Every mention of a phone number member in `text`, in the form `insertion` writes ("@(206) 858-9310", not
     * followed by a digit), in text order; `index` is the member's place in `usernames`. Mentions of app users
     * ("@alice", "@12068589310") are single words and are found by the usual pattern instead.
     */
    fun formattedNumberMentions(text: String, usernames: List<String?>): List<Found> {
        if (!text.contains("@(")) return emptyList()
        val tokens = usernames.mapIndexedNotNull { index, user ->
            if (user.isNullOrEmpty()) return@mapIndexedNotNull null
            val shown = insertion(user)
            if (shown.startsWith("(")) Pair(index, "@$shown") else null
        }
        if (tokens.isEmpty()) return emptyList()

        val found = arrayListOf<Found>()
        var position = text.indexOf("@(")
        while (position >= 0) {
            var next = position + 1
            for ((index, token) in tokens) {
                if (!text.startsWith(token, position)) continue
                val end = position + token.length
                if (end < text.length && text[end].isDigit()) continue
                found.add(Found(position, end, index))
                next = end
                break
            }
            position = text.indexOf("@(", next)
        }
        return found
    }

    /**
     * The message after a keystroke that follows a mention just put in it (`inserted`, ending with a space, with the
     * cursor at `cursor` right after it): a space typed there is not doubled. Null when the keystroke stays as typed.
     */
    fun absorbingSpace(inserted: String, cursor: Int, typed: String): String? {
        if (cursor < 1 || cursor > inserted.length || inserted[cursor - 1] != ' ') return null
        val expected = inserted.substring(0, cursor) + " " + inserted.substring(cursor)
        return if (typed == expected) inserted else null
    }
}
