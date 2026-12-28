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
 * Notices a phone (SMS/MMS) can never receive: delivered and read notices to a number. The PBX receives each one,
 * runs its text hook and drops it. In a group each one also costs a 1-1 room on the group chat server (the SDK sends
 * them through a "<sender>'s IMDNs" room it creates for each sender). Pure: no SDK, see PhoneReadNotices for the Core
 * side.
 */
object PhoneNumberPeer {
    private val NANP_USER = Regex("^\\+?1?[2-9]\\d{2}[2-9]\\d{6}$")

    /** A US/Canada number in any of the PBX's spellings: 12065551234, +12065551234, 2065551234. */
    fun isNumber(username: String?): Boolean = username != null && NANP_USER.matches(username)

    /** Delivered and read notices: not in a basic (1-1) text with a number. */
    fun sendsReadNotices(isBasicOneToOne: Boolean, peerUsername: String?): Boolean =
        !(isBasicOneToOne && isNumber(peerUsername))

    /**
     * Delivered notices of a batch of received texts (one conversation): none when any of them comes from a number,
     * in a group too, nor in a basic 1-1 with a number. The SDK only has one switch for the whole batch.
     */
    fun sendsDeliveredNotices(
        isBasicOneToOne: Boolean,
        peerUsername: String?,
        senderUsernames: Iterable<String?>
    ): Boolean = sendsReadNotices(isBasicOneToOne, peerUsername) && senderUsernames.none { isNumber(it) }

    /**
     * Read notices of a conversation: none in a basic 1-1 with a number, nor in a group with any number among its
     * members. markAsRead has one switch for the whole conversation, so the app users of such a group get no read
     * notice from this phone either.
     */
    fun sendsReadNotices(
        isBasicOneToOne: Boolean,
        peerUsername: String?,
        memberUsernames: Iterable<String?>
    ): Boolean = sendsReadNotices(isBasicOneToOne, peerUsername) &&
        (isBasicOneToOne || memberUsernames.none { isNumber(it) })

    /** The user part of a SIP URI: sip:12065551234@example.org;transport=tls gives 12065551234. */
    fun userPart(uri: String): String = uri.substringAfter(':').substringBefore('@').substringBefore(';')

    /**
     * Every Core start sends each delivered notice the database still marks as owed (loadChatRooms), whatever the
     * conversation. None is owed to a number:
     * - incoming texts in basic conversations with a number: their delivered and read marks are cleared;
     * - incoming texts from a number in a group (or an old 1-1 on the group chat server): their delivered mark is
     *   cleared. Their read mark is left: the read notice follows the conversation's members (sendsReadNotices).
     * Extensions, texts from app users and outgoing texts are left alone. Before the Core starts. Returns the count of
     * texts changed.
     */
    fun clearOwed(db: ConversationAliasMerger.SqlDriver): Int {
        val rooms = db.queryRows(
            "SELECT cr.id, sa.value FROM chat_room cr JOIN sip_address sa ON sa.id = cr.peer_sip_address_id " +
                "WHERE (cr.capabilities & 1) <> 0"
        ).filter { isNumber(userPart(it[1].orEmpty())) }.mapNotNull { it[0]?.toLongOrNull() }
        var count = 0L
        if (rooms.isNotEmpty()) {
            val where = "WHERE direction = 0 " +
                "AND (delivery_notification_required <> 0 OR display_notification_required <> 0) " +
                "AND event_id IN (SELECT event_id FROM conference_event WHERE chat_room_id IN (${rooms.joinToString(",")}))"
            val owed = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event $where") ?: 0L
            if (owed > 0) {
                db.exec(
                    "UPDATE conference_chat_message_event SET delivery_notification_required = 0, " +
                        "display_notification_required = 0 $where"
                )
            }
            count += owed
        }
        // Senders that are numbers: only the ids go in the SQL, whole numbers read back from the database
        val senders = db.queryRows(
            "SELECT DISTINCT sa.id, sa.value FROM conference_chat_message_event m " +
                "JOIN sip_address sa ON sa.id = m.from_sip_address_id " +
                "WHERE m.direction = 0 AND m.delivery_notification_required <> 0"
        ).filter { isNumber(userPart(it[1].orEmpty())) }.mapNotNull { it[0]?.toLongOrNull() }
        for (chunk in senders.chunked(500)) {
            val where = "WHERE direction = 0 AND delivery_notification_required <> 0 " +
                "AND from_sip_address_id IN (${chunk.joinToString(",")}) " +
                "AND event_id IN (SELECT ce.event_id FROM conference_event ce " +
                "JOIN chat_room cr ON cr.id = ce.chat_room_id WHERE (cr.capabilities & 1) = 0)"
            val owed = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event $where") ?: 0L
            if (owed > 0) {
                db.exec("UPDATE conference_chat_message_event SET delivery_notification_required = 0 $where")
            }
            count += owed
        }
        return count.toInt()
    }
}
