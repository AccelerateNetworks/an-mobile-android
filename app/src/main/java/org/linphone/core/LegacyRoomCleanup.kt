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

import org.linphone.utils.AbandonedChatRooms

/**
 * Runs on the database before the Core starts, like ConversationAliasMerger:
 *
 * 1. Removes the conversations in the abandoned list (AbandonedChatRooms) that the app already asked the
 *    SDK to delete and that are still there, when they hold no text and their key is in [removable] (null: any),
 *    the ones whose leave was tried; the others stay in the list until it is.
 * 2. Moves the texts of each old 1-1 conversation on the group chat server (Conference | OneToOne, not
 *    Basic) into the basic conversation of its number, which is made if missing. The group chat server
 *    never delivered them, so texts sent are marked not delivered (the user can resend them to the PBX);
 *    texts received keep their state, unread ones stay unread. Times are kept. The emptied conversation
 *    is returned so the app deletes it once registered, which makes it leave it on the server.
 *
 * Gated on the same schema version as the merger. What to do is read first; only when there is something
 * to remove or move does it run, in one transaction, rolled back if the message count changes or, when
 * texts were moved, if the integrity or foreign key checks fail. Old 1-1 conversations it can't move (no
 * other participant, or more than one) stay as they are and cost no transaction at the next starts.
 */
object LegacyRoomCleanup {
    private val capBasic = ChatRoom.Capabilities.Basic.toInt()
    private val capConference = ChatRoom.Capabilities.Conference.toInt()
    private val capOneToOne = ChatRoom.Capabilities.OneToOne.toInt()
    private val stateNotDelivered = ChatMessage.State.NotDelivered.toInt()
    private const val DIRECTION_OUTGOING = 1

    data class Result(
        val skipReason: String? = null,
        val deletedRooms: Int = 0,
        val movedRooms: Int = 0,
        val movedTexts: Int = 0,
        /**
         * Conversations still to leave: the old 1-1 ones now without texts, and the abandoned ones without texts
         * that weren't removable. The app deletes them once registered.
         */
        val emptied: List<AbandonedChatRooms.Entry> = emptyList()
    )

    private data class Room(val id: Long, val localId: Long, val local: String, val peer: String, val capabilities: Int)

    fun run(
        db: ConversationAliasMerger.SqlDriver,
        abandoned: List<AbandonedChatRooms.Entry>,
        preferredScheme: String,
        nowIso: String,
        removable: Set<String>? = null,
        supportedEventsVersions: Set<Long> = setOf(ConversationAliasMerger.SUPPORTED_EVENTS_SCHEMA_VERSION)
    ): Result {
        db.exec("PRAGMA foreign_keys = ON")
        val hasVersionTable = db.queryLong(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='db_module_version'"
        ) ?: 0L
        if (hasVersionTable == 0L) return Result(skipReason = "missing_db_module_version")
        val eventsVersion = db.queryLong("SELECT version FROM db_module_version WHERE name = 'events'")
        if (eventsVersion == null || eventsVersion !in supportedEventsVersions) {
            return Result(skipReason = "unsupported_events_version:$eventsVersion")
        }

        // Planned with reads only: the transaction and the integrity checks run only when something changes,
        // not at every start for the old conversations that stay (more or fewer than one other participant)
        val work = nonBasicRooms(db)
        val abandonedKeys = abandoned.mapTo(HashSet()) { it.key }
        val counts = HashMap<Long, Long>()
        val count = { room: Room -> counts.getOrPut(room.id) { messageCount(db, room.id) } }
        val abandonedEmpty = work.filter { AbandonedChatRooms.key(it.local, it.peer) in abandonedKeys && count(it) == 0L }
        val toRemove = abandonedEmpty.filter { removable == null || AbandonedChatRooms.key(it.local, it.peer) in removable }
        val oneToOne = work.filter { isLegacy(it.capabilities) }.mapNotNull { room ->
            val remote = remoteParticipants(db, room).singleOrNull() ?: return@mapNotNull null
            val peerUri = ConversationAliasMerger.canonicalPeerUri(remote, preferredScheme) ?: return@mapNotNull null
            room to peerUri
        }
        val toMove = oneToOne.filter { (room, _) -> room !in toRemove && count(room) > 0L }
        // Still to leave: the old 1-1 ones (emptied now or before) and the abandoned ones kept for their leave
        val legacyKept = oneToOne.map { it.first }.filter { it !in toRemove }
        val emptied = (legacyKept + abandonedEmpty.filter { it !in toRemove && it !in legacyKept }).map { room ->
            AbandonedChatRooms.Entry(room.local, room.peer)
        }
        if (toRemove.isEmpty() && toMove.isEmpty()) return Result(emptied = emptied)

        db.beginImmediateTransaction()
        try {
            val messagesBefore = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event") ?: 0L

            for (room in toRemove) {
                db.execArgs(
                    "DELETE FROM event WHERE id IN (SELECT event_id FROM conference_event WHERE chat_room_id = ?)",
                    arrayOf(room.id)
                )
                db.execArgs("DELETE FROM chat_room WHERE id = ?", arrayOf(room.id))
            }

            var movedRooms = 0
            var movedTexts = 0
            for ((room, peerUri) in toMove) {
                val moved = moveTexts(db, room, peerUri, nowIso)
                if (moved > 0) {
                    movedRooms++
                    movedTexts += moved
                }
            }

            val messagesAfter = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event") ?: 0L
            if (messagesAfter != messagesBefore) {
                throw IllegalStateException("Message count changed: before=$messagesBefore after=$messagesAfter")
            }
            // Removing conversations without texts only deletes rows (count checked above); the full checks
            // are for the texts moved
            if (movedTexts > 0) {
                val integrity = db.queryString("PRAGMA integrity_check")
                if (integrity != "ok") throw IllegalStateException("PRAGMA integrity_check failed: $integrity")
                val fkIssues = db.queryRows("PRAGMA foreign_key_check")
                if (fkIssues.isNotEmpty()) throw IllegalStateException("PRAGMA foreign_key_check failed: ${fkIssues.size}")
            }

            db.setTransactionSuccessful()
            return Result(deletedRooms = toRemove.size, movedRooms = movedRooms, movedTexts = movedTexts, emptied = emptied)
        } finally {
            db.endTransaction()
        }
    }

    fun isLegacy(capabilities: Int): Boolean =
        capabilities and capOneToOne != 0 && capabilities and capConference != 0 && capabilities and capBasic == 0

    private fun nonBasicRooms(db: ConversationAliasMerger.SqlDriver): List<Room> = db.queryRows(
        """
        SELECT cr.id, cr.local_sip_address_id, l.value, p.value, cr.capabilities
        FROM chat_room cr
        JOIN sip_address l ON l.id = cr.local_sip_address_id
        JOIN sip_address p ON p.id = cr.peer_sip_address_id
        WHERE (cr.capabilities & $capBasic) = 0
        """.trimIndent()
    ).mapNotNull { r ->
        Room(
            id = r[0]?.toLongOrNull() ?: return@mapNotNull null,
            localId = r[1]?.toLongOrNull() ?: return@mapNotNull null,
            local = r[2] ?: return@mapNotNull null,
            peer = r[3] ?: return@mapNotNull null,
            capabilities = r[4]?.toIntOrNull() ?: return@mapNotNull null
        )
    }

    private fun messageCount(db: ConversationAliasMerger.SqlDriver, roomId: Long): Long = db.queryLong(
        """
        SELECT COUNT(*) FROM conference_event ce
        JOIN conference_chat_message_event m ON m.event_id = ce.event_id
        WHERE ce.chat_room_id = ?
        """.trimIndent(),
        arrayOf(roomId.toString())
    ) ?: 0L

    /** The participants of [room] other than its own account. */
    private fun remoteParticipants(db: ConversationAliasMerger.SqlDriver, room: Room): List<String> {
        val local = AbandonedChatRooms.normalize(room.local).substringAfter(':')
        return db.queryRows(
            """
            SELECT s.value FROM chat_room_participant p
            JOIN sip_address s ON s.id = p.participant_sip_address_id
            WHERE p.chat_room_id = ?
            """.trimIndent(),
            arrayOf(room.id.toString())
        ).mapNotNull { it[0] }.filter { AbandonedChatRooms.normalize(it).substringAfter(':') != local }
    }

    private fun addressId(db: ConversationAliasMerger.SqlDriver, uri: String): Long {
        db.execArgs("INSERT OR IGNORE INTO sip_address (value) VALUES (?)", arrayOf(uri))
        return db.queryLong("SELECT id FROM sip_address WHERE value = ?", arrayOf(uri))
            ?: throw IllegalStateException("No sip_address id for $uri")
    }

    private fun moveTexts(db: ConversationAliasMerger.SqlDriver, room: Room, peerUri: String, nowIso: String): Int {
        val texts = db.queryRows(
            """
            SELECT m.event_id, m.direction, m.state FROM conference_event ce
            JOIN conference_chat_message_event m ON m.event_id = ce.event_id
            WHERE ce.chat_room_id = ?
            """.trimIndent(),
            arrayOf(room.id.toString())
        )
        if (texts.isEmpty()) return 0

        val peerId = addressId(db, peerUri)
        val basicMask = capBasic or capOneToOne
        var targetId = db.queryLong(
            """
            SELECT id FROM chat_room
            WHERE peer_sip_address_id = ? AND local_sip_address_id = ?
              AND (capabilities & $basicMask) = $basicMask AND (capabilities & $capConference) = 0
            """.trimIndent(),
            arrayOf(peerId.toString(), room.localId.toString())
        )
        if (targetId == null) {
            db.execArgs(
                """
                INSERT INTO chat_room (peer_sip_address_id, local_sip_address_id, creation_time, last_update_time, capabilities, subject)
                SELECT ?, ?, creation_time, last_update_time, ?, subject FROM chat_room WHERE id = ?
                """.trimIndent(),
                arrayOf(peerId, room.localId, basicMask, room.id)
            )
            targetId = db.queryLong(
                "SELECT id FROM chat_room WHERE peer_sip_address_id = ? AND local_sip_address_id = ?",
                arrayOf(peerId.toString(), room.localId.toString())
            ) ?: throw IllegalStateException("Basic conversation for $peerUri not created")
            db.execArgs(
                "INSERT OR IGNORE INTO chat_room_participant (chat_room_id, participant_sip_address_id, is_admin) VALUES (?, ?, 0), (?, ?, 0)",
                arrayOf(targetId, room.localId, targetId, peerId)
            )
        }

        for (row in texts) {
            val eventId = row[0]?.toLongOrNull() ?: continue
            val outgoing = row[1]?.toIntOrNull() == DIRECTION_OUTGOING
            db.execArgs("UPDATE conference_event SET chat_room_id = ? WHERE event_id = ?", arrayOf(targetId, eventId))
            db.execArgs("DELETE FROM chat_message_participant WHERE event_id = ?", arrayOf(eventId))
            if (outgoing) {
                db.execArgs(
                    """
                    UPDATE conference_chat_message_event
                    SET from_sip_address_id = ?, to_sip_address_id = ?, state = ?, is_secured = 0
                    WHERE event_id = ?
                    """.trimIndent(),
                    arrayOf(room.localId, peerId, stateNotDelivered, eventId)
                )
                db.execArgs(
                    "INSERT INTO chat_message_participant (event_id, participant_sip_address_id, state, state_change_time) VALUES (?, ?, ?, ?)",
                    arrayOf(eventId, peerId, stateNotDelivered, nowIso)
                )
            } else {
                db.execArgs(
                    """
                    UPDATE conference_chat_message_event
                    SET from_sip_address_id = ?, to_sip_address_id = ?, is_secured = 0
                    WHERE event_id = ?
                    """.trimIndent(),
                    arrayOf(peerId, room.localId, eventId)
                )
            }
        }

        db.execArgs(
            """
            UPDATE chat_room SET
                last_update_time = MAX(last_update_time, (SELECT last_update_time FROM chat_room WHERE id = ?)),
                last_message_id = COALESCE((
                    SELECT ce.event_id FROM conference_event ce
                    JOIN event e ON e.id = ce.event_id
                    JOIN conference_chat_message_event m ON m.event_id = ce.event_id
                    WHERE ce.chat_room_id = chat_room.id
                    ORDER BY COALESCE(m.time, e.creation_time) DESC, ce.event_id DESC
                    LIMIT 1
                ), 0)
            WHERE id = ?
            """.trimIndent(),
            arrayOf(room.id, targetId)
        )
        db.execArgs("UPDATE chat_room SET last_message_id = 0 WHERE id = ?", arrayOf(room.id))
        return texts.size
    }
}
