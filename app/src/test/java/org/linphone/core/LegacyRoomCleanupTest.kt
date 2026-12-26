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

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.linphone.utils.AbandonedChatRooms

class LegacyRoomCleanupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class JdbcSqlDriver(dbPath: String) : ConversationAliasMerger.SqlDriver {
        private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")
        private var txSuccess = false
        var transactions = 0

        override fun exec(sql: String) {
            conn.createStatement().use { it.execute(sql) }
        }

        override fun execArgs(sql: String, args: Array<Any?>) {
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, value -> ps.setObject(idx + 1, value) }
                ps.executeUpdate()
            }
        }

        override fun queryLong(sql: String, args: Array<String>): Long? =
            queryRows(sql, args).firstOrNull()?.get(0)?.toLongOrNull()

        override fun queryString(sql: String, args: Array<String>): String? =
            queryRows(sql, args).firstOrNull()?.get(0)

        override fun queryRows(sql: String, args: Array<String>): List<List<String?>> {
            val out = ArrayList<List<String?>>()
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, value -> ps.setString(idx + 1, value) }
                ps.executeQuery().use { rs ->
                    val cols = rs.metaData.columnCount
                    while (rs.next()) {
                        out.add((1..cols).map { rs.getString(it) })
                    }
                }
            }
            return out
        }

        override fun beginImmediateTransaction() {
            transactions++
            txSuccess = false
            exec("BEGIN IMMEDIATE")
        }

        override fun setTransactionSuccessful() {
            txSuccess = true
        }

        override fun endTransaction() {
            exec(if (txSuccess) "COMMIT" else "ROLLBACK")
        }

        override fun close() {
            conn.close()
        }
    }

    private val local = "sip:101@example.org"
    private val legacy0101 = "sip:chatroom-a@example.org;transport=tcp"
    private val legacy0177 = "sip:chatroom-b@example.org;transport=tcp"
    private val stuckGroup = "sip:focus@example.org;conf-id=stuck"
    private val groupWithText = "sip:focus@example.org;conf-id=texts"

    private fun fixture(): File {
        val dbFile = tmp.newFile("linphone.db")
        val stream = javaClass.classLoader!!.getResourceAsStream("liblinphone_5_5_46_schema.sql")!!
        val schema = stream.bufferedReader().use { reader -> reader.readText() }
        JdbcSqlDriver(dbFile.absolutePath).use { db ->
            db.exec("PRAGMA foreign_keys = ON")
            for (stmt in ConversationAliasMerger.splitSqlStatements(schema)) db.exec(stmt)
            db.exec("INSERT INTO db_module_version (name, version) VALUES ('events', 65567), ('friends', 65537)")
            db.exec("INSERT INTO content_type (id, value) VALUES (1, 'text/plain')")
            db.exec(
                """
                INSERT INTO sip_address (id, value) VALUES (1, '$local'), (2, 'sip:12065550101@example.org'),
                (3, '$legacy0101'), (4, 'sip:+12065550101@example.org'), (5, '$legacy0177'), (6, 'sip:12065550177@example.org'),
                (7, '$stuckGroup'), (8, '$groupWithText'), (9, 'sip:101@10.0.2.16;transport=tcp'),
                (10, 'sip:chatroom-c@example.org'), (11, 'sip:12065550188@example.org'), (12, 'sip:12065550199@example.org')
                """.trimIndent()
            )
            // 1: basic 0101; 5: old 1-1 for +1 0101; 6: old 1-1 for 0177 (no basic one); 7: group given up on, no
            // events; 8: group in the abandoned list but with a text; 9: old 1-1 with two other participants
            db.exec("INSERT INTO chat_room VALUES (1, 2, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 33, 'Dummy subject', 0, 0, 101, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (5, 3, 1, '2026-12-02 10:00:00', '2026-12-03 10:00:00', 36, 'Dummy subject', 0, 0, 502, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (6, 5, 1, '2026-12-02 11:00:00', '2026-12-02 11:00:00', 36, 'Dummy subject', 0, 0, 601, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (7, 7, 1, '2026-12-02 12:00:00', '2026-12-02 12:00:00', 4, 'Stuck', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (8, 8, 1, '2026-12-02 12:00:00', '2026-12-02 12:00:00', 4, 'Team', 0, 0, 801, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (9, 10, 1, '2026-12-02 12:00:00', '2026-12-02 12:00:00', 36, 'Dummy subject', 0, 0, 901, 0, 86400, 0, 0, 0)")
            db.exec(
                "INSERT INTO chat_room_participant (chat_room_id, participant_sip_address_id, is_admin) VALUES " +
                    "(1, 1, 0), (1, 2, 0), (5, 1, 0), (5, 4, 0), (6, 1, 0), (6, 6, 0), (8, 1, 0), (8, 2, 0), (9, 1, 0), (9, 11, 0), (9, 12, 0)"
            )
            db.exec(
                """
                INSERT INTO event VALUES (101, 5, '2026-12-01 10:00:00'), (501, 5, '2026-12-02 10:00:00'),
                (502, 5, '2026-12-03 10:00:00'), (601, 5, '2026-12-02 11:00:00'), (701, 1, '2026-12-02 12:00:00'),
                (801, 5, '2026-12-02 12:00:00'), (901, 5, '2026-12-02 12:00:00')
                """.trimIndent()
            )
            db.exec("INSERT INTO conference_event VALUES (101, 1), (501, 5), (502, 5), (601, 6), (701, 7), (801, 8), (901, 9)")
            db.exec(
                """
                INSERT INTO conference_chat_message_event
                (event_id, from_sip_address_id, to_sip_address_id, time, imdn_message_id, state, direction, is_secured, delivery_notification_required, display_notification_required, marked_as_read)
                VALUES
                (101, 2, 1, '2026-12-01 10:00:00', 'm101', 7, 0, 0, 0, 0, 1),
                (501, 9, 3, '2026-12-02 10:00:00', 'm501', 2, 1, 0, 0, 0, 1),
                (502, 4, 1, '2026-12-03 10:00:00', 'm502', 6, 0, 0, 0, 0, 0),
                (601, 9, 5, '2026-12-02 11:00:00', 'm601', 2, 1, 0, 0, 0, 1),
                (801, 9, 8, '2026-12-02 12:00:00', 'm801', 2, 1, 0, 0, 0, 1),
                (901, 9, 10, '2026-12-02 12:00:00', 'm901', 2, 1, 0, 0, 0, 1)
                """.trimIndent()
            )
            db.exec("INSERT INTO chat_message_participant VALUES (501, 9, 2, '2026-12-02 10:00:00'), (501, 4, 2, '2026-12-02 10:00:00')")
        }
        return dbFile
    }

    private fun abandoned(vararg peers: String) = peers.map { AbandonedChatRooms.Entry(local, it) }

    private fun run(db: File, abandoned: List<AbandonedChatRooms.Entry>) = JdbcSqlDriver(db.absolutePath).use {
        LegacyRoomCleanup.run(it, abandoned, "sip", "2026-12-26 12:00:00")
    }

    private fun query(db: File, sql: String) = JdbcSqlDriver(db.absolutePath).use { it.queryRows(sql) }

    @Test
    fun `texts of an old 1-1 conversation move to its number's basic one, sent ones marked not delivered`() {
        val db = fixture()
        val result = run(db, abandoned(stuckGroup, groupWithText))
        assertNull(result.skipReason)
        assertEquals(2, result.movedRooms)
        assertEquals(3, result.movedTexts)
        assertEquals(1, result.deletedRooms)

        // 0101: into the existing basic conversation, the sent text marked not delivered, the unread one kept unread
        assertEquals(
            listOf(listOf("101", "1", "7", "0", "1"), listOf("501", "1", "3", "1", "1"), listOf("502", "1", "6", "0", "0")),
            query(
                db,
                "SELECT m.event_id, ce.chat_room_id, m.state, m.direction, m.marked_as_read FROM conference_chat_message_event m " +
                    "JOIN conference_event ce ON ce.event_id = m.event_id WHERE ce.chat_room_id = 1 ORDER BY m.event_id"
            )
        )
        assertEquals(
            listOf(listOf("sip:101@example.org", "sip:12065550101@example.org", "2026-12-02 10:00:00")),
            query(
                db,
                "SELECT f.value, t.value, m.time FROM conference_chat_message_event m JOIN sip_address f ON f.id = m.from_sip_address_id " +
                    "JOIN sip_address t ON t.id = m.to_sip_address_id WHERE m.event_id = 501"
            )
        )
        assertEquals(listOf(listOf("2", "3")), query(db, "SELECT participant_sip_address_id, state FROM chat_message_participant WHERE event_id = 501"))
        assertEquals(listOf(listOf("sip:12065550101@example.org")), query(db, "SELECT s.value FROM conference_chat_message_event m JOIN sip_address s ON s.id = m.from_sip_address_id WHERE m.event_id = 502"))
        assertEquals(listOf(listOf("2026-12-03 10:00:00", "502")), query(db, "SELECT last_update_time, last_message_id FROM chat_room WHERE id = 1"))

        // 0177: a basic conversation is made for it
        val made = query(
            db,
            "SELECT cr.id, cr.capabilities, cr.creation_time FROM chat_room cr JOIN sip_address p ON p.id = cr.peer_sip_address_id " +
                "WHERE p.value = 'sip:12065550177@example.org'"
        )
        assertEquals(1, made.size)
        assertEquals("33", made[0][1])
        assertEquals("2026-12-02 11:00:00", made[0][2])
        assertEquals(listOf(listOf(made[0][0], "3")), query(db, "SELECT ce.chat_room_id, m.state FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id = ce.event_id WHERE m.event_id = 601"))
        assertEquals(listOf(listOf("2")), query(db, "SELECT COUNT(*) FROM chat_room_participant WHERE chat_room_id = ${made[0][0]}"))

        // the emptied ones are kept for the app to delete; the stuck group is gone, the group with a text and the
        // old conversation with two other participants are left alone
        assertEquals(listOf(legacy0101, legacy0177), result.emptied.map { it.peer })
        assertEquals(listOf(listOf("1"), listOf("5"), listOf("6"), listOf("8"), listOf("9")), query(db, "SELECT id FROM chat_room WHERE id IN (1, 5, 6, 7, 8, 9) ORDER BY id"))
        assertEquals(listOf(listOf("0")), query(db, "SELECT COUNT(*) FROM event WHERE id = 701"))
        assertEquals(listOf(listOf("9")), query(db, "SELECT ce.chat_room_id FROM conference_event ce WHERE ce.event_id = 901"))
        assertEquals(listOf(listOf("6")), query(db, "SELECT COUNT(*) FROM conference_chat_message_event"))
    }

    @Test
    fun `next start deletes the emptied ones still there, then there is nothing to do`() {
        val db = fixture()
        val first = run(db, emptyList())
        val second = run(db, first.emptied)
        assertEquals(2, second.deletedRooms)
        assertEquals(0, second.movedTexts)
        assertEquals(listOf(listOf("0")), query(db, "SELECT COUNT(*) FROM chat_room WHERE id IN (5, 6)"))
        val third = run(db, emptyList())
        assertEquals(0, third.movedTexts)
        assertEquals(0, third.deletedRooms)
        assertEquals(listOf(listOf("6")), query(db, "SELECT COUNT(*) FROM conference_chat_message_event"))
    }

    @Test
    fun `old conversations left as they are cost no transaction at the next starts`() {
        val db = fixture()
        val first = run(db, abandoned(stuckGroup))
        run(db, first.emptied)
        // left: the old 1-1 conversation with two other participants (9) and the group with a text (8)
        assertEquals(listOf(listOf("8"), listOf("9")), query(db, "SELECT id FROM chat_room WHERE capabilities & 1 = 0 ORDER BY id"))
        val (result, transactions) = JdbcSqlDriver(db.absolutePath).use {
            LegacyRoomCleanup.run(it, abandoned(groupWithText), "sip", "2026-12-26 12:00:00") to it.transactions
        }
        assertEquals(0, transactions)
        assertEquals(0, result.deletedRooms)
        assertEquals(0, result.movedTexts)
        assertEquals(emptyList<AbandonedChatRooms.Entry>(), result.emptied)
    }

    @Test
    fun `an old 1-1 conversation already emptied stays in the list to delete without a transaction`() {
        val db = fixture()
        val first = run(db, emptyList())
        val (second, transactions) = JdbcSqlDriver(db.absolutePath).use {
            LegacyRoomCleanup.run(it, emptyList(), "sip", "2026-12-26 12:00:00") to it.transactions
        }
        assertEquals(0, transactions)
        assertEquals(first.emptied, second.emptied)
    }

    @Test
    fun `an abandoned conversation is removed only once its leave was tried`() {
        val db = fixture()
        val first = JdbcSqlDriver(db.absolutePath).use {
            LegacyRoomCleanup.run(it, abandoned(stuckGroup), "sip", "2026-12-26 12:00:00", emptySet())
        }
        // nothing tried yet: the stuck group stays, kept in the list with the two emptied ones
        assertEquals(0, first.deletedRooms)
        assertEquals(listOf(legacy0101, legacy0177, stuckGroup), first.emptied.map { it.peer })
        assertEquals(listOf(listOf("1")), query(db, "SELECT COUNT(*) FROM chat_room WHERE id = 7"))

        val tried = setOf(AbandonedChatRooms.key(local, legacy0101))
        val second = JdbcSqlDriver(db.absolutePath).use {
            LegacyRoomCleanup.run(it, first.emptied, "sip", "2026-12-26 12:00:00", tried)
        }
        assertEquals(1, second.deletedRooms)
        assertEquals(listOf(legacy0177, stuckGroup), second.emptied.map { it.peer })
        assertEquals(listOf(listOf("6"), listOf("7")), query(db, "SELECT id FROM chat_room WHERE id IN (5, 6, 7) ORDER BY id"))
    }

    @Test
    fun `an unknown schema is left untouched`() {
        val db = fixture()
        query(db, "SELECT 1")
        JdbcSqlDriver(db.absolutePath).use { it.exec("UPDATE db_module_version SET version = 1 WHERE name = 'events'") }
        val result = run(db, abandoned(stuckGroup))
        assertEquals("unsupported_events_version:1", result.skipReason)
        assertEquals(listOf(listOf("6")), query(db, "SELECT COUNT(*) FROM chat_room"))
    }
}
