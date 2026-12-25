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
        private var txSuccess = false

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

        override fun beginImmediateTransaction() {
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

    private fun loadResource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }

    private fun createFixtureDb(eventsVersion: Long = 65567L): File {
        val dbFile = tmp.newFile("linphone.db")
        val schemaSql = loadResource("liblinphone_5_5_46_schema.sql")
        val capBasicOneToOne = ChatRoom.Capabilities.Basic.toInt() or ChatRoom.Capabilities.OneToOne.toInt() // 33
        val capConference = ChatRoom.Capabilities.Conference.toInt() // 4
        assertEquals(33, capBasicOneToOne)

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
            db.exec("INSERT INTO sip_address (id, value) VALUES (14, 'sips:+14253338358@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (20, 'sips:group-conf-1@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (21, 'sip:alice@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (22, 'sip:5035550199@pbx.example.com')")
            db.exec("INSERT INTO sip_address (id, value) VALUES (23, 'sips:15035550199@pbx.example.com')")

            // Rooms (real liblinphone 5.5.46 capabilities=33 & ISO text dates):
            // 1: canonical (acct 1, sips:12068588757)
            // 2: +1 alias (acct 1, sips:+12068588757) muted=1, ephemeral=1 (3600s), last_update=12:00:00
            // 3: 10d sip: alias (acct 1, sip:2068588757) creation=08:00:00, last_update=11:00:00
            // 4: separate account 2 (acct 2, sips:+12068588757) -> renamed in-place for acct 2, NEVER merged with acct 1!
            // 5 & 7: two non-canonical rooms for 4253338358 (room 7 is NEWER by ISO date -> room 7 renamed in-place, room 5 merged into 7!)
            // 6: group chat (acct 1, capabilities=4) -> untouched!
            // 8: standalone non-phone room (sip:alice@pbx.example.com, cap=33) -> untouched (M9)!
            // 9 & 10: collision test — room 10 (Conference, cap=4) already occupies sips:15035550199, so room 9 (sip:5035550199) is skipped (M8)!
            db.exec("INSERT INTO chat_room VALUES (1, 10, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', $capBasicOneToOne, '', 0, 0, 101, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (2, 11, 1, '2026-12-01 09:00:00', '2026-12-01 12:00:00', $capBasicOneToOne, '', 0, 0, 103, 1, 3600, 1, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (3, 12, 1, '2026-12-01 08:00:00', '2026-12-01 11:00:00', $capBasicOneToOne, '', 0, 0, 104, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (4, 11, 2, '2026-12-01 10:00:00', '2026-12-01 10:00:00', $capBasicOneToOne, '', 0, 0, 105, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (5, 13, 1, '2026-12-01 08:30:00', '2026-12-01 09:30:00', $capBasicOneToOne, '', 0, 0, 106, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (6, 20, 1, '2026-12-01 07:00:00', '2026-12-01 13:00:00', $capConference, 'Team', 0, 0, 107, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (7, 14, 1, '2026-12-01 09:00:00', '2026-12-01 14:00:00', $capBasicOneToOne, '', 0, 0, 108, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (8, 21, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', $capBasicOneToOne, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (9, 22, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', $capBasicOneToOne, '', 0, 0, 0, 0, 86400, 0, 0, 0)")
            db.exec("INSERT INTO chat_room VALUES (10, 23, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', $capConference, 'Conf', 0, 0, 0, 0, 86400, 0, 0, 0)")

            db.exec("INSERT INTO one_to_one_chat_room VALUES (1, 1, 10), (2, 1, 11), (3, 1, 12), (4, 2, 11), (5, 1, 13), (7, 1, 14), (8, 1, 21), (9, 1, 22)")
            db.exec("INSERT INTO chat_room_participant VALUES (1, 1, 10, 0), (2, 2, 11, 0), (3, 3, 12, 0), (4, 4, 11, 0), (5, 5, 13, 0), (7, 7, 14, 0), (8, 8, 21, 0), (9, 9, 22, 0)")

            // Messages + IMDN duplicate + Reaction (note: event 103 at 12:00 is NEWER than event 104 at 11:00!)
            db.exec(
                """
                INSERT INTO event VALUES
                (101, 2, '2026-12-01 10:00:00'),
                (102, 2, '2026-12-01 10:01:00'),
                (103, 2, '2026-12-01 12:00:00'),
                (104, 2, '2026-12-01 11:00:00'),
                (105, 2, '2026-12-01 10:00:00'),
                (106, 2, '2026-12-01 09:30:00'),
                (107, 2, '2026-12-01 13:00:00'),
                (108, 2, '2026-12-01 14:00:00'),
                (201, 20, '2026-12-01 12:01:00')
                """.trimIndent()
            )
            db.exec("INSERT INTO conference_event VALUES (101, 1), (102, 2), (103, 2), (104, 3), (105, 4), (106, 5), (107, 6), (108, 7), (201, 2)")
            db.exec(
                """
                INSERT INTO conference_chat_message_event
                (event_id, from_sip_address_id, to_sip_address_id, time, imdn_message_id, state, direction, is_secured, delivery_notification_required, display_notification_required, marked_as_read)
                VALUES
                (101, 10, 1, '2026-12-01 10:00:00', 'm1', 5, 0, 0, 0, 0, 1),
                (102, 11, 1, '2026-12-01 10:01:00', 'm1', 5, 0, 0, 0, 0, 0),
                (103, 11, 1, '2026-12-01 12:00:00', 'm2', 5, 0, 0, 0, 0, 0),
                (104, 12, 1, '2026-12-01 11:00:00', 'm3', 5, 0, 0, 0, 0, 0),
                (105, 11, 2, '2026-12-01 10:00:00', 'm4', 5, 0, 0, 0, 0, 1),
                (106, 13, 1, '2026-12-01 09:30:00', 'm5', 5, 0, 0, 0, 0, 0),
                (107, 20, 1, '2026-12-01 13:00:00', 'm6', 5, 0, 0, 0, 0, 1),
                (108, 14, 1, '2026-12-01 14:00:00', 'm7', 5, 0, 0, 0, 0, 0)
                """.trimIndent()
            )
            db.exec("INSERT INTO conference_chat_message_reaction_event VALUES (201, 11, 1, '2026-12-01 12:01:00', '👍', 'r1', 'c1', 'm2')")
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
        // Merged: rooms 2 & 3 -> 1, room 5 -> 7 (3 merged). Renamed in-place: room 4, room 7 (2 renamed).
        assertEquals(3, result.mergedRooms)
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

            // Room 1: 3 unique messages (m1, m2, m3), 2 unread, 1 reaction, muted=1, ephemeral=1/3600,
            // creation=08:00:00, last_update=12:00:00, last_message_id=103 (time 12:00 > 104's 11:00!)
            assertEquals(3L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id=ce.event_id WHERE ce.chat_room_id=1"))
            assertEquals(2L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id=ce.event_id WHERE ce.chat_room_id=1 AND m.marked_as_read=0"))
            assertEquals(1L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_reaction_event r ON r.event_id=ce.event_id WHERE ce.chat_room_id=1"))
            assertEquals(1L, db.queryLong("SELECT muted FROM chat_room WHERE id=1"))
            assertEquals(1L, db.queryLong("SELECT ephemeral_enabled FROM chat_room WHERE id=1"))
            assertEquals("2026-12-01 08:00:00", db.queryString("SELECT creation_time FROM chat_room WHERE id=1"))
            assertEquals("2026-12-01 12:00:00", db.queryString("SELECT last_update_time FROM chat_room WHERE id=1"))
            assertEquals(103L, db.queryLong("SELECT last_message_id FROM chat_room WHERE id=1"))

            // Room 7 (newer ISO date 14:00 vs room 5's 09:30) was chosen as primary & renamed in-place; room 5 merged into 7!
            assertEquals("sips:14253338358@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=7"))
            assertEquals(2L, db.queryLong("SELECT COUNT(*) FROM conference_event ce JOIN conference_chat_message_event m ON m.event_id=ce.event_id WHERE ce.chat_room_id=7"))
            assertEquals(108L, db.queryLong("SELECT last_message_id FROM chat_room WHERE id=7"))
            assertEquals(0L, db.queryLong("SELECT COUNT(*) FROM chat_room WHERE id=5"))

            // Two accounts stay separate; group chat untouched; non-phone room 8 untouched (M9); colliding room 9 skipped (M8)
            assertEquals(7L, db.queryLong("SELECT COUNT(*) FROM chat_room"))
            assertEquals("sips:12068588757@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=4"))
            assertEquals("sips:group-conf-1@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=6"))
            assertEquals("sip:alice@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=8"))
            assertEquals("sip:5035550199@pbx.example.com", db.queryString("SELECT sa.value FROM chat_room cr JOIN sip_address sa ON sa.id=cr.peer_sip_address_id WHERE cr.id=9"))
        }

        // Cleanup backup & verify alias persistence across cold process restart
        ConversationAliasMerger.cleanupBackup(dbFile.absolutePath)
        assertFalse(File(result.backupPath).exists())
        assertTrue(File(dbFile.absolutePath + ConversationAliasMerger.ALIAS_MAP_SUFFIX).exists())
        ConversationAliasMerger.clearInMemoryAliasesForTest()
        assertEquals("sip:2068588757@pbx.example.com", ConversationAliasMerger.resolvePeerAlias("sip:2068588757@pbx.example.com"))
        ConversationAliasMerger.loadPersistedAliases(dbFile.absolutePath)
        assertEquals("sips:12068588757@pbx.example.com", ConversationAliasMerger.resolvePeerAlias("sip:2068588757@pbx.example.com"))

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
    fun rollbackOnFailureLeavesDatabaseByteIdenticalAndActivatesBackoff() {
        val dbFile = createFixtureDb()
        val beforeBytes = dbFile.readBytes()
        val mergeSql = loadResource("merge_alias_chat_rooms.sql")
        val t0 = 1_700_000_000L

        try {
            ConversationAliasMerger.merge(
                dbPath = dbFile.absolutePath,
                driverFactory = { JdbcSqlDriver(it) },
                mergeSql = mergeSql,
                preferredScheme = "sips",
                injectFailureAfterSqlForTest = true,
                nowSeconds = t0
            )
            fail("Expected injected failure")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("Injected failure"))
        }

        assertArrayEquals(beforeBytes, dbFile.readBytes())
        ConversationAliasMerger.cleanupBackup(dbFile.absolutePath)

        // Immediate retry within 300s backoff window skips cleanly with no new backup (M8)
        val skipped = ConversationAliasMerger.merge(
            dbPath = dbFile.absolutePath,
            driverFactory = { JdbcSqlDriver(it) },
            mergeSql = mergeSql,
            preferredScheme = "sips",
            nowSeconds = t0 + 60L
        )
        assertTrue(skipped.skipped)
        assertEquals("backoff_active", skipped.skipReason)
        assertFalse(File(dbFile.absolutePath + ConversationAliasMerger.BACKUP_SUFFIX).exists())

        // After backoff expires, merge retries and clears the failure marker
        val retried = ConversationAliasMerger.merge(
            dbPath = dbFile.absolutePath,
            driverFactory = { JdbcSqlDriver(it) },
            mergeSql = mergeSql,
            preferredScheme = "sips",
            nowSeconds = t0 + 301L
        )
        assertFalse(retried.skipped)
        assertEquals(3, retried.mergedRooms)
        assertFalse(File(dbFile.absolutePath + ConversationAliasMerger.FAILURE_MARKER_SUFFIX).exists())
    }

    @Test
    fun supportsVacuumIntoVersionParsing() {
        assertFalse(ConversationAliasMerger.supportsVacuumInto("3.22.0"))
        assertFalse(ConversationAliasMerger.supportsVacuumInto("3.26.9"))
        assertTrue(ConversationAliasMerger.supportsVacuumInto("3.27.0"))
        assertTrue(ConversationAliasMerger.supportsVacuumInto("3.47.2"))
        assertTrue(ConversationAliasMerger.supportsVacuumInto("4.0.0"))
        assertFalse(ConversationAliasMerger.supportsVacuumInto(null))
    }
}
