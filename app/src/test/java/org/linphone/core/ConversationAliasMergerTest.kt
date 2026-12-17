/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationAliasMergerTest {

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

        override fun queryLong(sql: String, args: Array<String>): Long? {
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, value -> ps.setString(idx + 1, value) }
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val v = rs.getLong(1)
                    return if (rs.wasNull()) null else v
                }
            }
        }

        override fun queryString(sql: String, args: Array<String>): String? {
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, value -> ps.setString(idx + 1, value) }
                ps.executeQuery().use { rs ->
                    return if (rs.next()) rs.getString(1) else null
                }
            }
        }

        override fun queryRows(sql: String, args: Array<String>): List<List<String?>> {
            val out = ArrayList<List<String?>>()
            conn.prepareStatement(sql).use { ps ->
                args.forEachIndexed { idx, value -> ps.setString(idx + 1, value) }
                ps.executeQuery().use { rs ->
                    val cols = rs.metaData.columnCount
                    while (rs.next()) {
                        val row = ArrayList<String?>(cols)
                        for (i in 1..cols) row.add(rs.getString(i))
                        out.add(row)
                    }
                }
            }
            return out
        }

        override fun close() {
            conn.close()
        }
    }

    private fun loadResource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }

    private fun createFixtureDb(eventsVersion: Long = 65567L): File {
        val dbFile = tmp.newFile("linphone.db")
        val schemaSql = loadResource("liblinphone_5_5_46_schema.sql")
        JdbcSqlDriver(dbFile.absolutePath).use { db ->
            db.exec("PRAGMA foreign_keys = ON")
            for (stmt in ConversationAliasMerger.splitSqlStatements(schemaSql)) {
                db.exec(stmt)
            }
            db.exec("INSERT INTO db_module_version (name, version) VALUES ('events', $eventsVersion), ('friends', 65537)")
            db.exec("INSERT INTO content_type (id, value) VALUES (1, 'text/plain')")

            // SIP addresses
            db.exec("INSERT INTO sip_address (id, value) VALUES (1, 'sips:1001@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (2, 'sips:1002@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (10, 'sips:12068588757@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (11, 'sips:+12068588757@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (12, 'sip:2068588757@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (13, 'sip:4253338358@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (20, 'sips:group-conf-1@pbx.example.com')")

            // Rooms:
            // 1: canonical (acct 1, sips:12068588757)
            // 2: +1 alias (acct 1, sips:+12068588757) muted=1, ephemeral=1 (3600s), last_update=200
            // 3: 10d sip: alias (acct 1, sip:2068588757) creation=50, last_update=150
            // 4: separate account 2 (acct 2, sips:+12068588757) -> renamed in-place for acct 2, NEVER merged with acct 1!
            // 5: rename-in-place (acct 1, sip:4253338358) -> becomes sips:14253338358
            // 6: group chat (acct 1, capabilities=4) -> untouched!
            db.exec("INSERT INTO chat_room VALUES (1, 10, 1, 100, 100, 3, '', 0, 0, 101, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (2, 11, 1, 90, 200, 3, '', 0, 0, 103, 1, 3600, 1, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (3, 12, 1, 50, 150, 3, '', 0, 0, 104, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (4, 11, 2, 100, 100, 3, '', 0, 0, 105, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (5, 13, 1, 80, 120, 3, '', 0, 0, 106, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (6, 20, 1, 70, 130, 4, 'Team', 0, 0, 107, 0, 86400, 0, 0, 0)")

            db.exec("INSERT INTO one_to_one_chat_room VALUES (1, 1, 10), (2, 1, 11), (3, 1, 12), (4, 2, 11), (5, 1, 13)")
            db.exec("INSERT INTO chat_room_participant VALUES (1, 1, 10, 0), (2, 2, 11, 0), (3, 3, 12, 0), (4, 4, 11, 0), (5, 5, 13, 0)")

            // Messages + IMDN duplicate + Reaction
            db.exec("INSERT INTO event VALUES (101, 2, 100), (102, 2, 101), (103, 2, 200), (104, 2, 150), (105, 2, 100), (106, 2, 120), (107, 2, 130), (201, 20, 201)")
            db.exec("INSERT INTO conference_event VALUES (101, 1), (102, 2), (103, 2), (104, 3), (105, 4), (106, 5), (107, 6), (201, 2)")
            db.exec(
                """
                INSERT INTO conference_chat_message_event
                (event_id, from_sip_address_id, to_sip_address_id, time, imdn_message_id, state, direction, is_secured, delivery_notification_required, display_notification_required, marked_as_read)
                VALUES
                (101, 10, 1, 100, 'm1', 5, 0, 0, 0, 0, 1),
                (102, 11, 1, 101, 'm1', 5, 0, 0, 0, 0, 0),
                (103, 11, 1, 200, 'm2', 5, 0, 0, 0, 0, 0),
                (104, 12, 1, 150, 'm3', 5, 0, 0, 0, 0, 0),
                (105, 11, 2, 100, 'm4', 5, 0, 0, 0, 0, 1),
                (106, 13, 1, 120, 'm5', 5, 0, 0, 0, 0, 0),
                (107, 20, 1, 130, 'm6', 5, 0, 0, 0, 0, 1)
                """.trimIndent()
            )
            db.exec("INSERT INTO conference_chat_message_reaction_event VALUES (201, 11, 1, 201, '👍', 'r1', 'c1', 'm2')")
        }
        return dbFile
    }

    @Test
    fun mergesAliasesDedupsImdnCarriesStateSeparatesAccountsAndIsIdempotent() {
        val dbFile = createFixtureDb()
        val mergeSql = loadResource("merge_alias_chat_rooms.sql")

        val result = ConversationAliasMerger.merge(
            dbPath = dbFile.absolutePath,
            driverFactory = { JdbcSqlDriver(it) },
            mergeSql = mergeSql,
            preferredScheme = "sips"
        )

        assertFalse(result.skipped)
        assertEquals(2, result.mergedRooms)
        assertEquals(2, result.renamedRooms)
        assertEquals(1, result.dedupedMessages)
        assertNotNull(result.backupPath)
        assertTrue(File(result.backupPath!!).exists())
        assertEquals(
            "sips:12068588757@pbx.example.com",
            ConversationAliasMerger.resolvePeerAlias("sip:2068588757@pbx.example.com")
        )

        JdbcSqlDriver(dbFile.absolutePath).use { db ->
            assertEquals("ok", db.queryString("PRAGMA integrity_check"))
            assertTrue(db.queryRows("PRAGMA foreign_key_check").isEmpty())

            // Room 1 now has 3 unique messages (m1, m2, m3), 2 unread, 1 reaction, muted=1, ephemeral=1/3600, creation=50, last_update=200
            assertEquals(3L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id=ce.event_id WHERE ce.chat_room_id=1"))
            assertEquals(2L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id=ce.event_id WHERE ce.chat_room_id=1 AND m.marked_as_read=0"))
            assertEquals(1L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_reaction_event r ON r.event_id=ce.event_id WHERE ce.chat_room_id=1"))
            assertEquals(1L, db.queryLong("SELECT muted FROM chat_room WHERE id=1"))
            assertEquals(1L, db.queryLong("SELECT ephemeral_enabled FROM chat_room WHERE id=1"))
            assertEquals(50L, db.queryLong("SELECT creation_time FROM chat_room WHERE id=1"))
            assertEquals(200L, db.queryLong("SELECT last_update_time FROM chat_room WHERE id=1"))
            assertEquals(104L, db.queryLong("SELECT last_message_id FROM chat_room WHERE id=1"))

            // Two accounts stay separate; group chat untouched; room 5 renamed to sips:14253338358@pbx.example.com
            assertEquals(4L, db.queryLong("SELECT COUNT(*) FROM chat_room"))
            assertEquals("sips:12068588757@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=4"))
            assertEquals("sips:14253338358@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=5"))
            assertEquals("sips:group-conf-1@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=6"))
        }

        // Cleanup backup
        ConversationAliasMerger.cleanupBackup(dbFile.absolutePath)
        assertFalse(File(result.backupPath!!).exists())

        // Second run is a pure no-op (no writes, no backup created)
        val second = ConversationAliasMerger.merge(
            dbPath = dbFile.absolutePath,
            driverFactory = { JdbcSqlDriver(it) },
            mergeSql = mergeSql,
            preferredScheme = "sips"
        )
        assertFalse(second.skipped)
        assertEquals(0, second.mergedRooms)
        assertEquals(0, second.renamedRooms)
        assertFalse(File(dbFile.absolutePath + ConversationAliasMerger.BACKUP_SUFFIX).exists())
    }

    @Test
    fun skipsUnknownSchemaVersionWithoutTouchingDatabase() {
        val dbFile = createFixtureDb(eventsVersion = 99999L)
        val beforeBytes = dbFile.readBytes()
        val mergeSql = loadResource("merge_alias_chat_rooms.sql")

        val result = ConversationAliasMerger.merge(
            dbPath = dbFile.absolutePath,
            driverFactory = { JdbcSqlDriver(it) },
            mergeSql = mergeSql,
            preferredScheme = "sips"
        )

        assertTrue(result.skipped)
        assertEquals("unsupported_events_version:99999", result.skipReason)
        assertArrayEquals(beforeBytes, dbFile.readBytes())
    }

    @Test
    fun rollbackOnFailureLeavesDatabaseByteIdentical() {
        val dbFile = createFixtureDb()
        val beforeBytes = dbFile.readBytes()
        val mergeSql = loadResource("merge_alias_chat_rooms.sql")

        try {
            ConversationAliasMerger.merge(
                dbPath = dbFile.absolutePath,
                driverFactory = { JdbcSqlDriver(it) },
                mergeSql = mergeSql,
                preferredScheme = "sips",
                injectFailureAfterSqlForTest = true
            )
            fail("Expected injected failure")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("Injected failure"))
        }

        assertArrayEquals(beforeBytes, dbFile.readBytes())
    }
}
