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
 * Notices a phone (SMS/MMS) can never receive: delivered and read notices of a 1-1 text with a number. The PBX
 * receives each one, runs its text hook and drops it. Pure: no SDK, see PhoneReadNotices for the Core side.
 */
object PhoneNumberPeer {
    private val NANP_USER = Regex("^\\+?1?[2-9]\\d{2}[2-9]\\d{6}$")

    /** A US/Canada number in any of the PBX's spellings: 12065551234, +12065551234, 2065551234. */
    fun isNumber(username: String?): Boolean = username != null && NANP_USER.matches(username)

    /** Delivered and read notices: not in a basic (1-1) text with a number. Groups keep them (the bridge answers). */
    fun sendsReadNotices(isBasicOneToOne: Boolean, peerUsername: String?): Boolean =
        !(isBasicOneToOne && isNumber(peerUsername))

    /** The user part of a SIP URI: sip:12065551234@example.org;transport=tls gives 12065551234. */
    fun userPart(uri: String): String = uri.substringAfter(':').substringBefore('@').substringBefore(';')

    /**
     * Every Core start sends each delivered notice the database still marks as owed (loadChatRooms), whatever the
     * conversation. Incoming texts in basic conversations with a number owe none: their delivered and read marks are
     * cleared. Extensions, groups and outgoing texts are left alone. Before the Core starts. Returns the count.
     */
    fun clearOwed(db: ConversationAliasMerger.SqlDriver): Int {
        val rooms = db.queryRows(
            "SELECT cr.id, sa.value FROM chat_room cr JOIN sip_address sa ON sa.id = cr.peer_sip_address_id " +
                "WHERE (cr.capabilities & 1) <> 0"
        ).filter { isNumber(userPart(it[1].orEmpty())) }.mapNotNull { it[0]?.toLongOrNull() }
        if (rooms.isEmpty()) return 0
        val where = "WHERE direction = 0 " +
            "AND (delivery_notification_required <> 0 OR display_notification_required <> 0) " +
            "AND event_id IN (SELECT event_id FROM conference_event WHERE chat_room_id IN (${rooms.joinToString(",")}))"
        val count = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event $where") ?: 0L
        if (count > 0) {
            db.exec(
                "UPDATE conference_chat_message_event SET delivery_notification_required = 0, " +
                    "display_notification_required = 0 $where"
            )
        }
        return count.toInt()
    }
}
