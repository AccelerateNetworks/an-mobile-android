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
package org.linphone.core

/**
 * The PBX ids (X-Message-ID) of the last [capacity] texts received, each with the conversation it came in and the
 * SIP message that brought it. The PBX can send one text twice (two copies, same X-Message-ID, different Call-IDs):
 * the second copy is the one whose id this set already holds for another SIP message.
 *
 * Plain Kotlin (no Android or SDK types) so that it is unit tested. Not thread safe: core thread only.
 */
class RecentMessageIds(private val capacity: Int = DEFAULT_CAPACITY) {
    companion object {
        const val DEFAULT_CAPACITY = 500

        // longest id or conversation kept; anything longer is not a PBX id
        private const val MAX_PART_LENGTH = 512

        private const val SEPARATOR = '\t'

        /** null when either part is empty, too long or could break the stored lines. */
        fun key(conversation: String, messageId: String): String? {
            val c = conversation.trim()
            val id = messageId.trim()
            if (c.isEmpty() || id.isEmpty()) return null
            if (c.length > MAX_PART_LENGTH || id.length > MAX_PART_LENGTH) return null
            if (c.any { it == SEPARATOR || it == '\n' || it == '\r' }) return null
            if (id.any { it == SEPARATOR || it == '\n' || it == '\r' }) return null
            // ids are UUIDs: the PBX may write them in either case
            return "$c$SEPARATOR${id.lowercase()}"
        }

        /** Reads [serialize]'s text; lines it cannot read are skipped, the newest [capacity] are kept. */
        fun parse(text: String, capacity: Int = DEFAULT_CAPACITY): RecentMessageIds {
            val set = RecentMessageIds(capacity)
            for (line in text.lineSequence()) {
                val parts = line.split(SEPARATOR)
                if (parts.size != 3 || parts[2].isEmpty()) continue
                val key = key(parts[0], parts[1]) ?: continue
                set.entries.remove(key)
                set.entries[key] = parts[2]
                set.trim()
            }
            return set
        }
    }

    // key -> the SIP message (its Call-ID based id) that brought it first; oldest first
    private val entries = LinkedHashMap<String, String>()

    val size: Int
        get() = entries.size

    fun contains(key: String): Boolean = entries.containsKey(key)

    /** The SIP message that first brought [key], or null when it is not (or no longer) in the set. */
    fun owner(key: String): String? = entries[key]

    /**
     * Records that SIP message [owner] brought [key]. True when another SIP message already brought it: [owner] is a
     * repeated copy. The same message seen twice (a second callback for it) is not a copy.
     */
    fun isRepeat(key: String, owner: String): Boolean {
        val first = entries[key]
        if (first != null) return first != owner
        entries[key] = owner
        trim()
        return false
    }

    /** One line per entry, oldest first. */
    fun serialize(): String {
        val sb = StringBuilder()
        for ((key, owner) in entries) {
            if (owner.any { it == SEPARATOR || it == '\n' || it == '\r' }) continue
            sb.append(key).append(SEPARATOR).append(owner).append('\n')
        }
        return sb.toString()
    }

    private fun trim() {
        val it = entries.entries.iterator()
        while (entries.size > capacity && it.hasNext()) {
            it.next()
            it.remove()
        }
    }
}
