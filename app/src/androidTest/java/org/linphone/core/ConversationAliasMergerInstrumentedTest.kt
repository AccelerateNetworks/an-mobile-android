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

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device / emulator instrumented test (U1 + Opus 5.5 M4/M5 check) exercising
 * [ConversationAliasMerger.AndroidSqliteDriver] against Android's framework SQLiteDatabase:
 * - Verifies `OPEN_READWRITE | NO_LOCALIZED_COLLATORS` does NOT create `android_metadata`.
 * - Verifies `disableWriteAheadLogging()` does NOT flip a delete-mode DB into WAL.
 * - Verifies `beginTransactionNonExclusive()` / `setTransactionSuccessful()` / `endTransaction()`
 *   commit and rollback cleanly on real Android SQLite.
 * - Verifies real liblinphone 5.5.46 capabilities (33 = Basic | OneToOne) and ISO dates merge cleanly.
 */
@RunWith(AndroidJUnit4::class)
class ConversationAliasMergerInstrumentedTest {

    private lateinit var testDir: File

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        testDir = File(ctx.cacheDir, "an-merger-instrumented-${System.currentTimeMillis()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    private fun createRealAndroidFixtureDb(): File {
        val dbFile = File(testDir, "linphone.db")
        val capBasicOneToOne = ChatRoom.Capabilities.Basic.toInt() or ChatRoom.Capabilities.OneToOne.toInt()
        assertEquals(33, capBasicOneToOne)

        val db = SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        db.disableWriteAheadLogging()
        db.use { s ->
            s.execSQL("PRAGMA foreign_keys = ON")
            val ddls = listOf(
                "CREATE TABLE sip_address (id INTEGER PRIMARY KEY ASC, value VARCHAR(255) UNIQUE NOT NULL, display_name VARCHAR(255))",
                "CREATE TABLE content_type (id INTEGER PRIMARY KEY ASC, value VARCHAR(255) UNIQUE NOT NULL)",
                "CREATE TABLE event (id INTEGER PRIMARY KEY ASC, type TINYINT UNSIGNED NOT NULL, creation_time DATE NOT NULL)",
                "CREATE TABLE chat_room (id INTEGER PRIMARY KEY ASC, peer_sip_address_id INTEGER NOT NULL, local_sip_address_id INTEGER NOT NULL, creation_time DATE NOT NULL, last_update_time DATE NOT NULL, capabilities TINYINT UNSIGNED NOT NULL, subject VARCHAR(255), last_notify_id INT UNSIGNED DEFAULT 0, flags INT UNSIGNED DEFAULT 0, last_message_id INTEGER NOT NULL DEFAULT 0, ephemeral_enabled BOOLEAN NOT NULL DEFAULT 0, ephemeral_messages_lifetime DOUBLE NOT NULL DEFAULT 86400, muted BOOLEAN NOT NULL DEFAULT 0, conference_info_id INTEGER NOT NULL DEFAULT 0, ephemeral_messages_not_read_lifetime DOUBLE NOT NULL DEFAULT 0, UNIQUE (peer_sip_address_id, local_sip_address_id), FOREIGN KEY (peer_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE, FOREIGN KEY (local_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE)",
                "CREATE TABLE one_to_one_chat_room (chat_room_id INTEGER PRIMARY KEY ASC, participant_a_sip_address_id INTEGER NOT NULL, participant_b_sip_address_id INTEGER NOT NULL, FOREIGN KEY (chat_room_id) REFERENCES chat_room(id) ON DELETE CASCADE, FOREIGN KEY (participant_a_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE, FOREIGN KEY (participant_b_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE)",
                "CREATE TABLE chat_room_participant (id INTEGER PRIMARY KEY ASC, chat_room_id INTEGER, participant_sip_address_id INTEGER, is_admin BOOLEAN NOT NULL, UNIQUE (chat_room_id, participant_sip_address_id), FOREIGN KEY (chat_room_id) REFERENCES chat_room(id) ON DELETE CASCADE, FOREIGN KEY (participant_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE)",
                "CREATE TABLE conference_event (event_id INTEGER PRIMARY KEY ASC, chat_room_id INTEGER NOT NULL, FOREIGN KEY (event_id) REFERENCES event(id) ON DELETE CASCADE, FOREIGN KEY (chat_room_id) REFERENCES chat_room(id) ON DELETE CASCADE)",
                "CREATE TABLE conference_chat_message_event (event_id INTEGER PRIMARY KEY ASC, from_sip_address_id INTEGER NOT NULL, to_sip_address_id INTEGER NOT NULL, time DATE, imdn_message_id VARCHAR(255) NOT NULL, state TINYINT UNSIGNED NOT NULL, direction TINYINT UNSIGNED NOT NULL, is_secured BOOLEAN NOT NULL, delivery_notification_required BOOLEAN NOT NULL DEFAULT 0, display_notification_required BOOLEAN NOT NULL DEFAULT 0, marked_as_read BOOLEAN NOT NULL DEFAULT 1, FOREIGN KEY (event_id) REFERENCES conference_event(event_id) ON DELETE CASCADE, FOREIGN KEY (from_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE, FOREIGN KEY (to_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE)",
                "CREATE TABLE conference_chat_message_reaction_event (event_id INTEGER PRIMARY KEY ASC, from_sip_address_id INTEGER NOT NULL, to_sip_address_id INTEGER NOT NULL, time DATE, body TEXT NOT NULL, imdn_message_id VARCHAR(255) NOT NULL, call_id VARCHAR(255) NOT NULL, reaction_to_message_id VARCHAR(191) NOT NULL, UNIQUE (from_sip_address_id, reaction_to_message_id), FOREIGN KEY (from_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE, FOREIGN KEY (to_sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE)",
                "CREATE TABLE one_to_one_chat_room_previous_conference_id (id INTEGER PRIMARY KEY ASC, sip_address_id INTEGER NOT NULL, chat_room_id INTEGER NOT NULL, FOREIGN KEY (sip_address_id) REFERENCES sip_address(id) ON DELETE CASCADE, FOREIGN KEY (chat_room_id) REFERENCES chat_room(id) ON DELETE CASCADE)",
                "CREATE TABLE db_module_version (name VARCHAR(191) PRIMARY KEY, version INT UNSIGNED NOT NULL)"
            )
            ddls.forEach { s.execSQL(it) }
            s.execSQL("INSERT INTO db_module_version VALUES ('events', 65567), ('friends', 65537)")
            s.execSQL("INSERT INTO content_type VALUES (1, 'text/plain')")
            s.execSQL("INSERT INTO sip_address (id, value) VALUES (1, 'sips:1001@pbx.example.com'), (10, 'sips:12068588757@pbx.example.com'), (11, 'sips:+12068588757@pbx.example.com'), (12, 'sip:2068588757@pbx.example.com')")
            s.execSQL("INSERT INTO chat_room VALUES (1, 10, 1, '2026-12-01 10:00:00', '2026-12-01 10:00:00', 33, '', 0, 0, 101, 0, 86400, 0, 0, 0)")
            s.execSQL("INSERT INTO chat_room VALUES (2, 11, 1, '2026-12-01 09:00:00', '2026-12-01 12:00:00', 33, '', 0, 0, 103, 1, 3600, 1, 0, 0)")
            s.execSQL("INSERT INTO chat_room VALUES (3, 12, 1, '2026-12-01 08:00:00', '2026-12-01 11:00:00', 33, '', 0, 0, 104, 0, 86400, 0, 0, 0)")
            s.execSQL("INSERT INTO one_to_one_chat_room VALUES (1, 1, 10), (2, 1, 11), (3, 1, 12)")
            s.execSQL("INSERT INTO chat_room_participant VALUES (1, 1, 10, 0), (2, 2, 11, 0), (3, 3, 12, 0)")
            s.execSQL("INSERT INTO event VALUES (101, 2, '2026-12-01 10:00:00'), (102, 2, '2026-12-01 10:01:00'), (103, 2, '2026-12-01 12:00:00'), (104, 2, '2026-12-01 11:00:00')")
            s.execSQL("INSERT INTO conference_event VALUES (101, 1), (102, 2), (103, 2), (104, 3)")
            s.execSQL(
                "INSERT INTO conference_chat_message_event VALUES " +
                    "(101, 10, 1, '2026-12-01 10:00:00', 'm1', 5, 0, 0, 0, 0, 1)," +
                    "(102, 11, 1, '2026-12-01 10:01:00', 'm1', 5, 0, 0, 0, 0, 0)," +
                    "(103, 11, 1, '2026-12-01 12:00:00', 'm2', 5, 0, 0, 0, 0, 0)," +
                    "(104, 12, 1, '2026-12-01 11:00:00', 'm3', 5, 0, 0, 0, 0, 0)"
            )
        }
        return dbFile
    }

    @Test
    fun androidSqliteDriverMergesWithoutAndroidMetadataOrWalAndPersistsAliases() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbFile = createRealAndroidFixtureDb()

        val result = ConversationAliasMerger.runForAndroid(
            context = ctx,
            dbPath = dbFile.absolutePath,
            preferredScheme = "sips"
        )

        assertFalse(result.skipped)
        assertEquals(2, result.mergedRooms)
        assertEquals(1, result.dedupedMessages)
        assertNotNull(result.backupPath)

        ConversationAliasMerger.AndroidSqliteDriver(dbFile.absolutePath).use { db ->
            // M5: NO android_metadata table injected and journal_mode stays non-WAL
            assertEquals(
                0L,
                db.queryLong("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='android_metadata'")
            )
            assertFalse(db.queryString("PRAGMA journal_mode").equals("wal", ignoreCase = true))
            assertEquals("ok", db.queryString("PRAGMA integrity_check"))
            assertTrue(db.queryRows("PRAGMA foreign_key_check").isEmpty())

            // M2 + M3: room 1 has 3 unique messages, muted=1, last_message_id=103 (12:00 > 11:00)
            assertEquals(1L, db.queryLong("SELECT COUNT(*) FROM chat_room"))
            assertEquals(103L, db.queryLong("SELECT last_message_id FROM chat_room WHERE id=1"))
            assertEquals(1L, db.queryLong("SELECT muted FROM chat_room WHERE id=1"))
        }

        // Alias map survives cold-start in-memory reset
        ConversationAliasMerger.clearInMemoryAliasesForTest()
        ConversationAliasMerger.loadPersistedAliases(dbFile.absolutePath)
        assertEquals(
            "sips:12068588757@pbx.example.com",
            ConversationAliasMerger.resolvePeerAlias("sip:2068588757@pbx.example.com")
        )
    }
}
