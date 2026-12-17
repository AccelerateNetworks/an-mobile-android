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

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.linphone.utils.WireNumberCanonicalizer

/**
 * UI-free SQLite merger that consolidates split 1-to-1 Basic chat rooms sharing the same
 * canonical US/NANP peer (`1NXXNXXXXXX` across `sip:`/`sips:`, `+1`, 10-digit, 11-digit)
 * within the same local account, using the cross-platform `merge_alias_chat_rooms.sql`.
 *
 * Safety guarantees:
 * - Gated on liblinphone's stored `db_module_version` (`events = 65567` for SDK 5.5.46).
 *   Unknown schema versions are skipped cleanly with zero writes.
 * - Takes a short-lived `VACUUM INTO` snapshot before starting the transaction (only when
 *   work exists) and deletes it once the Core opens the merged DB.
 * - Runs all updates in a single `BEGIN IMMEDIATE` transaction and verifies message count,
 *   reaction count, `PRAGMA integrity_check`, and `PRAGMA foreign_key_check` before commit.
 */
object ConversationAliasMerger {
    const val SUPPORTED_EVENTS_SCHEMA_VERSION = 65567L
    const val BACKUP_SUFFIX = ".an-merge-backup"
    const val SQL_ASSET_NAME = "merge_alias_chat_rooms.sql"

    private const val CAP_BASIC = 1
    private const val CAP_ONE_TO_ONE = 2
    private const val CAP_CONFERENCE = 4

    private val peerAliases = ConcurrentHashMap<String, String>()

    data class MergeResult(
        val skipped: Boolean = false,
        val skipReason: String? = null,
        val mergedRooms: Int = 0,
        val renamedRooms: Int = 0,
        val dedupedMessages: Int = 0,
        val backupPath: String? = null,
        val aliasMap: Map<String, String> = emptyMap()
    )

    interface SqlDriver : AutoCloseable {
        fun exec(sql: String)
        fun execArgs(sql: String, args: Array<Any?>)
        fun queryLong(sql: String, args: Array<String> = emptyArray()): Long?
        fun queryString(sql: String, args: Array<String> = emptyArray()): String?
        fun queryRows(sql: String, args: Array<String> = emptyArray()): List<List<String?>>
    }

    class AndroidSqliteDriver(dbPath: String) : SqlDriver {
        private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(
            dbPath,
            null,
            SQLiteDatabase.OPEN_READWRITE
        )

        override fun exec(sql: String) {
            db.execSQL(sql)
        }

        override fun execArgs(sql: String, args: Array<Any?>) {
            db.execSQL(sql, args)
        }

        override fun queryLong(sql: String, args: Array<String>): Long? {
            db.rawQuery(sql, args).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) return null
                return cursor.getLong(0)
            }
        }

        override fun queryString(sql: String, args: Array<String>): String? {
            db.rawQuery(sql, args).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) return null
                return cursor.getString(0)
            }
        }

        override fun queryRows(sql: String, args: Array<String>): List<List<String?>> {
            val out = ArrayList<List<String?>>()
            db.rawQuery(sql, args).use { cursor ->
                val cols = cursor.columnCount
                while (cursor.moveToNext()) {
                    val row = ArrayList<String?>(cols)
                    for (i in 0 until cols) {
                        row.add(if (cursor.isNull(i)) null else cursor.getString(i))
                    }
                    out.add(row)
                }
            }
            return out
        }

        override fun close() {
            db.close()
        }
    }

    /**
     * Resolves an old pre-merge peer URI (e.g. from an existing notification or shortcut)
     * to its merged canonical peer URI when known.
     */
    fun resolvePeerAlias(peerUri: String): String = peerAliases[peerUri] ?: peerUri

    /**
     * Canonicalizes a `sip:` or `sips:` URI's user part via `WireNumberCanonicalizer` and
     * normalizes its scheme to `preferredScheme` (`"sips"` or `"sip"`), stripping URI params.
     */
    fun canonicalPeerUri(rawPeerUri: String, preferredScheme: String = "sips"): String? {
        val trimmed = rawPeerUri.trim().substringBefore(';')
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return null
        val scheme = trimmed.substring(0, colonIdx).lowercase()
        if (scheme != "sip" && scheme != "sips") return null
        val rest = trimmed.substring(colonIdx + 1)
        val atIdx = rest.indexOf('@')
        if (atIdx <= 0 || atIdx == rest.lastIndex) return null
        val user = rest.substring(0, atIdx)
        val domain = rest.substring(atIdx + 1).lowercase()
        val canonicalUser = WireNumberCanonicalizer.canonicalWire(user)
        val normalizedScheme = if (preferredScheme.equals("sip", ignoreCase = true)) "sip" else "sips"
        return "$normalizedScheme:$canonicalUser@$domain"
    }

    fun splitSqlStatements(sql: String): List<String> {
        val cleaned = sql.lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
        return cleaned.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * Runs the merge on Android using the bundled `assets/merge_alias_chat_rooms.sql` before
     * `core.start()`. Safe to call on every launch (no-op in <1 ms when nothing needs merging).
     */
    fun runForAndroid(
        context: Context,
        dbPath: String,
        preferredScheme: String = "sips"
    ): MergeResult {
        val file = File(dbPath)
        if (!file.exists() || file.length() == 0L) {
            return MergeResult(skipped = true, skipReason = "db_missing")
        }
        val sql = context.assets.open(SQL_ASSET_NAME).bufferedReader().use { it.readText() }
        return merge(
            dbPath = dbPath,
            driverFactory = { AndroidSqliteDriver(it) },
            mergeSql = sql,
            preferredScheme = preferredScheme
        )
    }

    fun cleanupBackup(dbPath: String) {
        val backup = File(dbPath + BACKUP_SUFFIX)
        if (backup.exists()) {
            backup.delete()
        }
    }

    internal data class RoomRow(
        val id: Long,
        val peerAddressId: Long,
        val peerUri: String,
        val localAddressId: Long,
        val lastUpdateTime: Long
    )

    internal data class PlanEntry(
        val sourceRoomId: Long,
        val targetRoomId: Long,
        val targetPeerUri: String,
        val oldPeerAddressId: Long,
        val oldPeerUri: String,
        val renameInPlace: Boolean
    )

    fun merge(
        dbPath: String,
        driverFactory: (String) -> SqlDriver,
        mergeSql: String,
        preferredScheme: String = "sips",
        supportedEventsVersions: Set<Long> = setOf(SUPPORTED_EVENTS_SCHEMA_VERSION),
        injectFailureAfterSqlForTest: Boolean = false
    ): MergeResult {
        val dbFile = File(dbPath)
        if (!dbFile.exists() || dbFile.length() == 0L) {
            return MergeResult(skipped = true, skipReason = "db_missing")
        }

        val statements = splitSqlStatements(mergeSql)

        driverFactory(dbPath).use { db ->
            db.exec("PRAGMA foreign_keys = ON")

            // 1. Gate strictly on liblinphone's stored schema version.
            val hasVersionTable = db.queryLong(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='db_module_version'"
            ) ?: 0L
            if (hasVersionTable == 0L) {
                return MergeResult(skipped = true, skipReason = "missing_db_module_version")
            }
            val eventsVersion = db.queryLong(
                "SELECT version FROM db_module_version WHERE name = 'events'"
            )
            if (eventsVersion == null || eventsVersion !in supportedEventsVersions) {
                return MergeResult(
                    skipped = true,
                    skipReason = "unsupported_events_version:$eventsVersion"
                )
            }

            // 2. Scan Basic + OneToOne rooms only (never touch group/conference rooms).
            val rows = db.queryRows(
                """
                SELECT cr.id, cr.peer_sip_address_id, pa.value, cr.local_sip_address_id, cr.last_update_time
                FROM chat_room cr
                JOIN sip_address pa ON pa.id = cr.peer_sip_address_id
                WHERE (cr.capabilities & ${CAP_BASIC or CAP_ONE_TO_ONE}) = ${CAP_BASIC or CAP_ONE_TO_ONE}
                  AND (cr.capabilities & $CAP_CONFERENCE) = 0
                """.trimIndent()
            ).map { r ->
                RoomRow(
                    id = r[0]!!.toLong(),
                    peerAddressId = r[1]!!.toLong(),
                    peerUri = r[2]!!,
                    localAddressId = r[3]!!.toLong(),
                    lastUpdateTime = r[4]?.toLongOrNull() ?: 0L
                )
            }

            // Group strictly within the same local account by canonicalPeerUri.
            val grouped = LinkedHashMap<Pair<Long, String>, MutableList<RoomRow>>()
            for (row in rows) {
                val canonical = canonicalPeerUri(row.peerUri, preferredScheme) ?: continue
                grouped.getOrPut(row.localAddressId to canonical) { ArrayList() }.add(row)
            }

            val plan = ArrayList<PlanEntry>()
            val newAliases = LinkedHashMap<String, String>()

            for ((key, groupRooms) in grouped) {
                val canonicalUri = key.second
                val exactTarget = groupRooms.firstOrNull { it.peerUri == canonicalUri }
                if (exactTarget != null) {
                    for (src in groupRooms) {
                        if (src.id == exactTarget.id) continue
                        plan.add(
                            PlanEntry(
                                sourceRoomId = src.id,
                                targetRoomId = exactTarget.id,
                                targetPeerUri = canonicalUri,
                                oldPeerAddressId = src.peerAddressId,
                                oldPeerUri = src.peerUri,
                                renameInPlace = false
                            )
                        )
                        newAliases[src.peerUri] = canonicalUri
                    }
                } else {
                    // No canonical room yet: rename the most recently updated alias room in-place,
                    // and merge any remaining aliases into it.
                    val sorted = groupRooms.sortedWith(
                        compareByDescending<RoomRow> { it.lastUpdateTime }.thenBy { it.id }
                    )
                    val primary = sorted.first()
                    if (primary.peerUri != canonicalUri) {
                        plan.add(
                            PlanEntry(
                                sourceRoomId = primary.id,
                                targetRoomId = primary.id,
                                targetPeerUri = canonicalUri,
                                oldPeerAddressId = primary.peerAddressId,
                                oldPeerUri = primary.peerUri,
                                renameInPlace = true
                            )
                        )
                        newAliases[primary.peerUri] = canonicalUri
                    }
                    for (src in sorted.drop(1)) {
                        plan.add(
                            PlanEntry(
                                sourceRoomId = src.id,
                                targetRoomId = primary.id,
                                targetPeerUri = canonicalUri,
                                oldPeerAddressId = src.peerAddressId,
                                oldPeerUri = src.peerUri,
                                renameInPlace = false
                            )
                        )
                        newAliases[src.peerUri] = canonicalUri
                    }
                }
            }

            if (plan.isEmpty()) {
                return MergeResult(skipped = false)
            }

            // 3. Take a short-lived pre-merge snapshot via VACUUM INTO before opening the transaction.
            val backupPath = dbPath + BACKUP_SUFFIX
            val backupFile = File(backupPath)
            if (backupFile.exists()) {
                backupFile.delete()
            }
            val escapedBackup = backupPath.replace("'", "''")
            db.exec("VACUUM INTO '$escapedBackup'")

            val beforeMessages = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event") ?: 0L
            val beforeReactions = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_reaction_event") ?: 0L

            var inTx = false
            try {
                db.exec("BEGIN IMMEDIATE")
                inTx = true

                // Ensure every target canonical peer URI exists in sip_address.
                val targetIds = HashMap<String, Long>()
                for (uri in plan.map { it.targetPeerUri }.distinct()) {
                    db.execArgs("INSERT OR IGNORE INTO sip_address (value) VALUES (?)", arrayOf(uri))
                    val id = db.queryLong("SELECT id FROM sip_address WHERE value = ?", arrayOf(uri))
                        ?: throw IllegalStateException("Failed to resolve sip_address id for $uri")
                    targetIds[uri] = id
                }

                db.exec("DROP TABLE IF EXISTS temp._an_merge_plan")
                db.exec(
                    """
                    CREATE TEMP TABLE _an_merge_plan (
                        source_room_id INTEGER PRIMARY KEY,
                        target_room_id INTEGER NOT NULL,
                        target_peer_sip_address_id INTEGER NOT NULL,
                        old_peer_sip_address_id INTEGER NOT NULL,
                        rename_in_place INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                for (entry in plan) {
                    db.execArgs(
                        "INSERT INTO _an_merge_plan VALUES (?, ?, ?, ?, ?)",
                        arrayOf(
                            entry.sourceRoomId,
                            entry.targetRoomId,
                            targetIds.getValue(entry.targetPeerUri),
                            entry.oldPeerAddressId,
                            if (entry.renameInPlace) 1 else 0
                        )
                    )
                }

                for (stmt in statements) {
                    db.exec(stmt)
                }

                if (injectFailureAfterSqlForTest) {
                    throw IllegalStateException("Injected failure for rollback verification")
                }

                val deduped = db.queryLong("SELECT COUNT(*) FROM _an_dedup_events") ?: 0L
                val afterMessages = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event") ?: 0L
                val afterReactions = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_reaction_event") ?: 0L
                val integrity = db.queryString("PRAGMA integrity_check")
                val fkIssues = db.queryRows("PRAGMA foreign_key_check")

                if (afterMessages != beforeMessages - deduped) {
                    throw IllegalStateException(
                        "Message count invariant failed: after=$afterMessages before=$beforeMessages deduped=$deduped"
                    )
                }
                if (afterReactions != beforeReactions) {
                    throw IllegalStateException(
                        "Reaction count invariant failed: after=$afterReactions before=$beforeReactions"
                    )
                }
                if (integrity != "ok") {
                    throw IllegalStateException("PRAGMA integrity_check failed: $integrity")
                }
                if (fkIssues.isNotEmpty()) {
                    throw IllegalStateException("PRAGMA foreign_key_check failed: ${fkIssues.size} violation(s)")
                }

                db.exec("COMMIT")
                inTx = false

                peerAliases.putAll(newAliases)
                return MergeResult(
                    skipped = false,
                    mergedRooms = plan.count { !it.renameInPlace },
                    renamedRooms = plan.count { it.renameInPlace },
                    dedupedMessages = deduped.toInt(),
                    backupPath = backupPath,
                    aliasMap = newAliases
                )
            } catch (t: Throwable) {
                if (inTx) {
                    runCatching { db.exec("ROLLBACK") }
                }
                throw t
            }
        }
    }
}
