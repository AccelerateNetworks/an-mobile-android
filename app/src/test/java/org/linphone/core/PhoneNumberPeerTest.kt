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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneNumberPeerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class JdbcSqlDriver(dbPath: String) : ConversationAliasMerger.SqlDriver {
        private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")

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
                    while (rs.next()) out.add((1..cols).map { rs.getString(it) })
                }
            }
            return out
        }

        override fun beginImmediateTransaction() = exec("BEGIN IMMEDIATE")

        override fun setTransactionSuccessful() = Unit

        override fun endTransaction() = exec("COMMIT")

        override fun close() {
            conn.close()
        }
    }

    // Rooms: 1 basic 1-1 with a number, 2 basic 1-1 with extension 102, 3 group, 4 basic 1-1 with a +1 number,
    // 5 old 1-1 on the group chat server with a number (not basic). Addresses 7 and 8: alice and a number's device
    private fun fixture(): File {
        val dbFile = tmp.newFile("linphone.db")
        val stream = javaClass.classLoader!!.getResourceAsStream("liblinphone_5_5_46_schema.sql")!!
        val schema = stream.bufferedReader().use { reader -> reader.readText() }
        JdbcSqlDriver(dbFile.absolutePath).use { db ->
            db.exec("PRAGMA foreign_keys = ON")
            for (stmt in ConversationAliasMerger.splitSqlStatements(schema)) db.exec(stmt)
            db.exec(
                """
                INSERT INTO sip_address (id, value) VALUES (1, 'sip:101@example.org'),
                (2, 'sip:12065550101@example.org;transport=tcp'), (3, 'sip:102@example.org'),
                (4, 'sip:focus@example.org;conf-id=team'), (5, 'sips:+12065550177@example.org'),
                (6, 'sip:chatroom-a@example.org'), (7, 'sip:alice@example.org'),
                (8, 'sips:+12065550188@example.org;gr=urn:uuid:0000')
                """.trimIndent()
            )
            db.exec("INSERT INTO chat_room VALUES (1, 2, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 33, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (2, 3, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 33, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (3, 4, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 4, 'Team', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (4, 5, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 33, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (5, 6, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 36, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            // event id = room * 10 + n; direction 0 incoming, 1 outgoing
            val messages = listOf(
                // room, n, from, to, direction, delivery owed, display owed
                listOf(1, 1, 2, 1, 0, 1, 1),
                listOf(1, 2, 2, 1, 0, 0, 1),
                listOf(1, 3, 1, 2, 1, 1, 1),
                listOf(1, 4, 2, 1, 0, 0, 0),
                listOf(2, 1, 3, 1, 0, 1, 1),
                listOf(3, 1, 2, 4, 0, 1, 1),
                listOf(3, 2, 7, 4, 0, 1, 1),
                listOf(3, 3, 8, 4, 0, 1, 0),
                listOf(3, 4, 1, 4, 1, 1, 1),
                listOf(3, 5, 2, 4, 0, 0, 1),
                listOf(4, 1, 5, 1, 0, 1, 0),
                listOf(5, 1, 2, 6, 0, 1, 1)
            )
            for (m in messages) {
                val id = m[0] * 10 + m[1]
                db.exec("INSERT INTO event VALUES ($id, 5, '2026-12-01 10:00:00')")
                db.exec("INSERT INTO conference_event VALUES ($id, ${m[0]})")
                db.exec(
                    "INSERT INTO conference_chat_message_event (event_id, from_sip_address_id, to_sip_address_id, time, " +
                        "imdn_message_id, state, direction, is_secured, delivery_notification_required, " +
                        "display_notification_required, marked_as_read) VALUES ($id, ${m[2]}, ${m[3]}, " +
                        "'2026-12-01 10:00:00', 'm$id', 6, ${m[4]}, 0, ${m[5]}, ${m[6]}, 0)"
                )
            }
        }
        return dbFile
    }

    private fun owed(db: File): Map<Int, String> = JdbcSqlDriver(db.absolutePath).use { driver ->
        driver.queryRows(
            "SELECT event_id, delivery_notification_required || '/' || display_notification_required " +
                "FROM conference_chat_message_event ORDER BY event_id"
        ).associate { it[0]!!.toInt() to it[1]!! }
    }

    @Test
    fun `incoming marks owed to numbers are cleared, in groups the delivered one only`() {
        val db = fixture()
        val cleared = JdbcSqlDriver(db.absolutePath).use { PhoneNumberPeer.clearOwed(it) }
        assertEquals(6, cleared)
        assertEquals(
            mapOf(
                11 to "0/0", // number, incoming: cleared
                12 to "0/0", // number, incoming, read notice only: cleared
                13 to "1/1", // number, outgoing: kept
                14 to "0/0", // nothing owed
                21 to "1/1", // extension: kept
                31 to "0/1", // group, from a number: delivered cleared, read kept
                32 to "1/1", // group, from alice: kept
                33 to "0/0", // group, from a +1 number's device (gr): delivered cleared
                34 to "1/1", // group, outgoing: kept
                35 to "0/1", // group, from a number, read only: kept
                41 to "0/0", // +1 number: cleared
                51 to "0/1" // old 1-1 on the group chat server, from a number: delivered cleared
            ),
            owed(db)
        )
        assertEquals(0, JdbcSqlDriver(db.absolutePath).use { PhoneNumberPeer.clearOwed(it) })
    }

    @Test
    fun `an empty database clears nothing`() {
        val dbFile = tmp.newFile("empty.db")
        val stream = javaClass.classLoader!!.getResourceAsStream("liblinphone_5_5_46_schema.sql")!!
        val schema = stream.bufferedReader().use { reader -> reader.readText() }
        JdbcSqlDriver(dbFile.absolutePath).use { db ->
            for (stmt in ConversationAliasMerger.splitSqlStatements(schema)) db.exec(stmt)
            assertEquals(0, PhoneNumberPeer.clearOwed(db))
        }
    }

    @Test
    fun `numbers in the PBX spellings`() {
        assertTrue(PhoneNumberPeer.isNumber("12065551234"))
        assertTrue(PhoneNumberPeer.isNumber("+12065551234"))
        assertTrue(PhoneNumberPeer.isNumber("2065551234"))
        assertFalse(PhoneNumberPeer.isNumber("102"))
        assertFalse(PhoneNumberPeer.isNumber("1065551234"))
        assertFalse(PhoneNumberPeer.isNumber("2061551234"))
        assertFalse(PhoneNumberPeer.isNumber("442071234567"))
        assertFalse(PhoneNumberPeer.isNumber(null))
        assertFalse(PhoneNumberPeer.isNumber(""))
    }

    @Test
    fun `read notices only skipped for a basic 1-1 with a number`() {
        assertFalse(PhoneNumberPeer.sendsReadNotices(true, "12065551234"))
        assertTrue(PhoneNumberPeer.sendsReadNotices(true, "102"))
        assertTrue(PhoneNumberPeer.sendsReadNotices(false, "12065551234"))
        assertEquals("12065551234", PhoneNumberPeer.userPart("sips:12065551234@example.org;transport=tls"))
        assertEquals("+12065551234", PhoneNumberPeer.userPart("sip:+12065551234@example.org"))
    }

    @Test
    fun `delivered notices off for a batch with a text from a number`() {
        // 1-1: unchanged
        assertFalse(PhoneNumberPeer.sendsDeliveredNotices(true, "12065551234", listOf("12065551234")))
        assertTrue(PhoneNumberPeer.sendsDeliveredNotices(true, "102", listOf("102")))
        assertTrue(PhoneNumberPeer.sendsDeliveredNotices(true, "102", emptyList()))
        // Group, all from app users
        assertTrue(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-a", listOf("alice", "bob")))
        // Group, from a number in any spelling
        assertFalse(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-a", listOf("12068589310")))
        assertFalse(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-a", listOf("+12068589310")))
        // Mixed batch: one switch for all of it
        assertFalse(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-a", listOf("alice", "2068589310")))
        // Unknown sender: kept
        assertTrue(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-a", listOf(null)))
        // Old 1-1 on the group chat server with a number
        assertFalse(PhoneNumberPeer.sendsDeliveredNotices(false, "chatroom-b", listOf("12065551234")))
    }

    @Test
    fun `read notices off in a group with a number among its members`() {
        // 1-1: unchanged, members not looked at
        assertFalse(PhoneNumberPeer.sendsReadNotices(true, "12065551234", emptyList()))
        assertTrue(PhoneNumberPeer.sendsReadNotices(true, "102", emptyList()))
        assertTrue(PhoneNumberPeer.sendsReadNotices(true, "102", listOf("12065551234")))
        // Group of app users
        assertTrue(PhoneNumberPeer.sendsReadNotices(false, "chatroom-a", listOf("alice", "bob")))
        assertTrue(PhoneNumberPeer.sendsReadNotices(false, "chatroom-a", emptyList()))
        // Group with a number among its members, whoever sent the text
        assertFalse(PhoneNumberPeer.sendsReadNotices(false, "chatroom-a", listOf("alice", "12068589310")))
        assertFalse(PhoneNumberPeer.sendsReadNotices(false, "chatroom-a", listOf("+12068589310")))
        // Extensions and other short user parts are not numbers
        assertTrue(PhoneNumberPeer.sendsReadNotices(false, "chatroom-a", listOf("102", "1065551234", null)))
    }
}
