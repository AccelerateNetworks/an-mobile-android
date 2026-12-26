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
 * Conversations on the group chat server the app gave up on and must remove: a group the server never
 * finished creating, and the old 1-1 conversations whose texts were moved to their number's basic
 * conversation. Deleting one makes the app leave it on the server, but when the server doesn't take the
 * leave the SDK keeps it (back to Created): a later start then removes it from the database (LegacyRoomCleanup),
 * once its leave was tried while registered, or after [GIVE_UP_STARTS] starts without registering. Stored in [app] abandoned_chat_rooms as "local|peer" items separated by spaces (a config
 * value is one line); addresses are kept as the SDK gave them and compared without their URI parameters.
 */
object AbandonedChatRooms {
    const val CONFIG_SECTION = "app"
    const val CONFIG_KEY = "abandoned_chat_rooms"

    /** Keys (see [key]) of the conversations whose leave was tried while their account was registered. */
    const val CONFIG_KEY_LEAVE_TRIED = "abandoned_leave_tried"

    /** Starts in a row with conversations in the list and no account registering. */
    const val CONFIG_KEY_STARTS_UNREGISTERED = "abandoned_starts_unregistered"

    /**
     * After that many starts without registering, the conversations are removed from the database even though
     * their leave was never tried: the server is gone or the account can't register any more.
     */
    const val GIVE_UP_STARTS = 5

    data class Entry(val local: String, val peer: String) {
        val key: String get() = key(local, peer)
    }

    /**
     * "sip:user@domain" without display name, brackets or URI parameters, domain in lower case. The conf-id
     * parameter is kept: on newer group chat servers it is what tells conversations at one address apart.
     */
    fun normalize(uri: String): String {
        var s = uri.trim()
        val lt = s.indexOf('<')
        if (lt >= 0) s = s.substring(lt + 1).substringBefore('>')
        s = s.substringBefore('?')
        val params = s.substringAfter(';', "").split(';')
        val confId = params.firstOrNull { it.startsWith("conf-id=", ignoreCase = true) }?.substringAfter('=')
        s = s.substringBefore(';')
        val at = s.lastIndexOf('@')
        val base = if (at < 0) s.lowercase() else s.substring(0, at) + "@" + s.substring(at + 1).lowercase()
        return if (confId.isNullOrEmpty()) base else "$base;conf-id=$confId"
    }

    fun key(local: String, peer: String): String = normalize(local) + "|" + normalize(peer)

    fun parse(stored: String?): List<Entry> {
        if (stored.isNullOrBlank()) return emptyList()
        return stored.split(' ', '\n').mapNotNull { line ->
            val local = line.substringBefore('|', "").trim()
            val peer = line.substringAfter('|', "").trim()
            if (local.isEmpty() || peer.isEmpty()) null else Entry(local, peer)
        }.distinctBy { it.key }
    }

    fun serialize(entries: List<Entry>): String =
        entries.distinctBy { it.key }.joinToString(" ") { "${it.local}|${it.peer}" }

    fun parseKeys(stored: String?): Set<String> =
        stored.orEmpty().split(' ').map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()

    fun serializeKeys(keys: Collection<String>): String = keys.toSortedSet().joinToString(" ")

    /** A peer the SDK gives before the server named the conversation ("sip:" or no user) can't be stored. */
    fun isStorable(peer: String): Boolean {
        val n = normalize(peer)
        return n.contains('@') && n.substringAfter(':').substringBefore('@').isNotEmpty()
    }
}
