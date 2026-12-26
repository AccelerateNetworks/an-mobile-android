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
 * Earlier versions made a new 1-1 conversation on the group chat server whenever one was set. That
 * server only does groups and holds those texts, so 1-1 conversations are now basic ones (a SIP
 * MESSAGE to the PBX). The old ones stay in the database, with their undelivered texts: one is
 * hidden once the number has a basic conversation with texts in it, and opening one opens the
 * basic conversation of its number instead, so a number shows as one conversation.
 */
object LegacyOneToOneRooms {
    // ChatRoom.Capabilities: Basic 1, Conference 4, OneToOne 32 (the SDK enum stays out of this pure helper)
    private const val CAP_BASIC = 1
    private const val CAP_CONFERENCE = 4
    private const val CAP_ONE_TO_ONE = 32

    /** A 1-1 conversation on the group chat server. */
    fun isLegacy(capabilities: Int): Boolean =
        capabilities and CAP_ONE_TO_ONE != 0 && capabilities and CAP_BASIC == 0 && capabilities and CAP_CONFERENCE != 0

    /**
     * [key] is the number's PbxNumberForm.key: the peer of a basic conversation, the other participant
     * of a legacy one (null when it has none, then it is never hidden). [hasTexts] is only read for
     * basic conversations, [lastUpdate] only for legacy ones.
     */
    class Room<T>(val ref: T, val legacy: Boolean, val key: String?, val hasTexts: () -> Boolean, val lastUpdate: Long)

    /**
     * The legacy conversations to leave out of a list: those whose number has a basic conversation with
     * texts in it and, of several legacy ones for a number without one, all but the most recent.
     */
    fun <T> hidden(rooms: List<Room<T>>): Set<T> {
        val legacy = rooms.filter { it.legacy && it.key != null }
        if (legacy.isEmpty()) return emptySet()
        val legacyKeys = legacy.mapTo(HashSet()) { it.key }
        val withBasic = HashSet<String>()
        for (room in rooms) {
            val key = room.key ?: continue
            if (!room.legacy && key in legacyKeys && key !in withBasic && room.hasTexts()) withBasic.add(key)
        }
        val hidden = HashSet<T>()
        for ((key, group) in legacy.groupBy { it.key!! }) {
            if (key in withBasic) {
                group.forEach { hidden.add(it.ref) }
            } else {
                group.sortedByDescending { it.lastUpdate }.drop(1).forEach { hidden.add(it.ref) }
            }
        }
        return hidden
    }
}
