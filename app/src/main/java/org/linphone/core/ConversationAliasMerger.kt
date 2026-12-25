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
import kotlin.math.min
import org.linphone.utils.WireNumberCanonicalizer

/**
 * UI-free SQLite merger that consolidates split 1-to-1 Basic chat rooms sharing the same
 * canonical US/NANP peer (`1NXXNXXXXXX` across `sip:`/`sips:`, `+1`, 10-digit, 11-digit)
 * within the same local account, using the cross-platform `merge_alias_chat_rooms.sql`.
 *
 * Safety guarantees:
 * - Gated on liblinphone's stored `db_module_version` (`events = 65567` for SDK 5.5.46).
 *   Unknown schema versions are skipped cleanly with zero writes.
 * - Uses SDK capability flags (`Basic | OneToOne = 33`, never `Conference`), ISO text
 *   `last_update_time` sorting, and only plans phone-number alias renames or multi-room merges.
 * - Opens Android SQLite with `NO_LOCALIZED_COLLATORS`, disables compatibility WAL, and uses
 *   framework transactions (`beginTransactionNonExclusive` / `setTransactionSuccessful` / `endTransaction`).
 * - Takes a short-lived snapshot (`VACUUM INTO` on SQLite >= 3.27.0, or direct file copy when
 *   not in WAL on older Android 9/10 SQLite 3.22), builds the authoritative plan INSIDE the
 *   transaction, verifies invariants, and records exponential backoff on persistent failure.
 */
object ConversationAliasMerger {
    const val SUPPORTED_EVENTS_SCHEMA_VERSION = 65567L
    const val BACKUP_SUFFIX = ".an-merge-backup"
    const val FAILURE_MARKER_SUFFIX = ".an-merge-failed"
    const val ALIAS_MAP_SUFFIX = ".an-merge-aliases.json"
    const val SQL_ASSET_NAME = "merge_alias_chat_rooms.sql"

    private const val BASE_BACKOFF_SECONDS = 300L
    private const val MAX_BACKOFF_SECONDS = 86_400L

    private val capBasic: Int = ChatRoom.Capabilities.Basic.toInt()
    private val capOneToOne: Int = ChatRoom.Capabilities.OneToOne.toInt()
    private val capConference: Int = ChatRoom.Capabilities.Conference.toInt()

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

        fun beginImmediateTransaction()

        fun setTransactionSuccessful()

        fun endTransaction()
    }

    class AndroidSqliteDriver(dbPath: String) : SqlDriver {
        private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(
            dbPath,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        ).apply {
            disableWriteAheadLogging()
            // Wait for a lock instead of failing at once if the SDK or a notification action holds the database
            rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        }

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

        override fun beginImmediateTransaction() {
            db.beginTransactionNonExclusive()
        }

        override fun setTransactionSuccessful() {
            db.setTransactionSuccessful()
        }

        override fun endTransaction() {
            db.endTransaction()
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

    fun loadPersistedAliases(dbPath: String): Map<String, String> {
        val file = File(dbPath + ALIAS_MAP_SUFFIX)
        if (!file.exists()) return emptyMap()
        val parsed = LinkedHashMap<String, String>()
        runCatching {
            val raw = file.readText()
            val entryRegex = Regex(""""((?:[^"\\]|\\.)*)"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            for (match in entryRegex.findAll(raw)) {
                val key = unescapeJson(match.groupValues[1])
                val value = unescapeJson(match.groupValues[2])
                parsed[key] = value
            }
        }
        if (parsed.isNotEmpty()) {
            peerAliases.putAll(parsed)
        }
        return parsed
    }

    internal fun clearInMemoryAliasesForTest() {
        peerAliases.clear()
    }

    private fun persistAliases(dbPath: String, newAliases: Map<String, String>) {
        if (newAliases.isEmpty()) return
        val merged = LinkedHashMap<String, String>()
        merged.putAll(loadPersistedAliases(dbPath))
        merged.putAll(newAliases)
        val json = merged.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
            """"${escapeJson(k)}":"${escapeJson(v)}""""
        }
        runCatching {
            val target = File(dbPath + ALIAS_MAP_SUFFIX)
            val tmp = File(dbPath + ALIAS_MAP_SUFFIX + ".tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(target)) {
                target.writeText(json)
                tmp.delete()
            }
        }
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun unescapeJson(s: String): String =
        s.replace("\\\"", "\"").replace("\\\\", "\\")

    internal data class ParsedPeerUri(
        val canonicalUri: String,
        val userChanged: Boolean
    )

    internal fun parsePeerUri(rawPeerUri: String, preferredScheme: String = "sips"): ParsedPeerUri? {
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
        return ParsedPeerUri(
            canonicalUri = "$normalizedScheme:$canonicalUser@$domain",
            userChanged = canonicalUser != user
        )
    }

    /**
     * Canonicalizes a `sip:` or `sips:` URI's user part via `WireNumberCanonicalizer` and
     * normalizes its scheme to `preferredScheme` (`"sips"` or `"sip"`), stripping URI params.
     */
    fun canonicalPeerUri(rawPeerUri: String, preferredScheme: String = "sips"): String? =
        parsePeerUri(rawPeerUri, preferredScheme)?.canonicalUri

    internal fun supportsVacuumInto(sqliteVersion: String?): Boolean {
        if (sqliteVersion.isNullOrBlank()) return false
        val parts = sqliteVersion.trim().split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return major > 3 || (major == 3 && minor >= 27)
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

    private fun isBackoffActive(dbPath: String, nowSeconds: Long): Boolean {
        val marker = File(dbPath + FAILURE_MARKER_SUFFIX)
        if (!marker.exists()) return false
        val parts = runCatching { marker.readText().trim().split(':') }.getOrNull() ?: return false
        val count = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(1) ?: return false
        val lastFail = parts.getOrNull(1)?.toLongOrNull() ?: return false
        val shift = (count - 1).coerceAtMost(10)
        val backoff = min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS shl shift)
        return nowSeconds < lastFail + backoff
    }

    private fun recordFailure(dbPath: String, nowSeconds: Long) {
        val marker = File(dbPath + FAILURE_MARKER_SUFFIX)
        val prevCount = runCatching {
            marker.takeIf { it.exists() }?.readText()?.trim()?.split(':')?.getOrNull(0)?.toIntOrNull()
        }.getOrNull() ?: 0
        runCatching {
            marker.writeText("${prevCount + 1}:$nowSeconds")
        }
    }

    private fun clearFailureMarker(dbPath: String) {
        val marker = File(dbPath + FAILURE_MARKER_SUFFIX)
        if (marker.exists()) {
            marker.delete()
        }
    }

    internal data class RoomRow(
        val id: Long,
        val peerAddressId: Long,
        val peerUri: String,
        val localAddressId: Long,
        val lastUpdateTime: String,
        val canonicalUri: String,
        val userChanged: Boolean
    )

    internal data class PlanEntry(
        val sourceRoomId: Long,
        val targetRoomId: Long,
        val targetPeerUri: String,
        val oldPeerAddressId: Long,
        val oldPeerUri: String,
        val renameInPlace: Boolean
    )

    private fun buildPlan(
        db: SqlDriver,
        preferredScheme: String
    ): Pair<List<PlanEntry>, Map<String, String>> {
        // Track ALL existing (local_sip_address_id, peer_uri) pairs across the entire chat_room
        // table (including non-Basic/group rooms) so rename-in-place never hits UNIQUE(peer, local).
        val allRoomMap = HashMap<Pair<Long, String>, Long>()
        for (r in db.queryRows(
            """
            SELECT cr.id, cr.local_sip_address_id, pa.value
            FROM chat_room cr
            JOIN sip_address pa ON pa.id = cr.peer_sip_address_id
            """.trimIndent()
        )) {
            val id = r[0]?.toLongOrNull() ?: continue
            val localId = r[1]?.toLongOrNull() ?: continue
            val uri = r[2] ?: continue
            allRoomMap[localId to uri] = id
        }

        val requiredMask = capBasic or capOneToOne
        val rows = db.queryRows(
            """
            SELECT cr.id, cr.peer_sip_address_id, pa.value, cr.local_sip_address_id, cr.last_update_time
            FROM chat_room cr
            JOIN sip_address pa ON pa.id = cr.peer_sip_address_id
            WHERE (cr.capabilities & $requiredMask) = $requiredMask
              AND (cr.capabilities & $capConference) = 0
            """.trimIndent()
        ).mapNotNull { r ->
            val peerUri = r[2] ?: return@mapNotNull null
            val parsed = parsePeerUri(peerUri, preferredScheme) ?: return@mapNotNull null
            RoomRow(
                id = r[0]!!.toLong(),
                peerAddressId = r[1]!!.toLong(),
                peerUri = peerUri,
                localAddressId = r[3]!!.toLong(),
                lastUpdateTime = r[4] ?: "",
                canonicalUri = parsed.canonicalUri,
                userChanged = parsed.userChanged
            )
        }

        val grouped = LinkedHashMap<Pair<Long, String>, MutableList<RoomRow>>()
        for (row in rows) {
            grouped.getOrPut(row.localAddressId to row.canonicalUri) { ArrayList() }.add(row)
        }

        val plan = ArrayList<PlanEntry>()
        val newAliases = LinkedHashMap<String, String>()

        for ((key, groupRooms) in grouped) {
            val localAddressId = key.first
            val canonicalUri = key.second

            // M9: Only touch rooms when the phone user part actually canonicalized OR >= 2 rooms share the group.
            if (groupRooms.size == 1 && !groupRooms[0].userChanged) {
                continue
            }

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
                // M8: If another room outside this Basic+OneToOne group already owns (local, canonicalUri),
                // skip this group so rename-in-place never violates UNIQUE(peer_sip_address_id, local_sip_address_id).
                val occupantId = allRoomMap[localAddressId to canonicalUri]
                if (occupantId != null && groupRooms.none { it.id == occupantId }) {
                    continue
                }

                // M2: Sort by ISO text last_update_time descending, tie-breaking by lowest id.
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

        return plan to newAliases
    }

    private fun createPreMergeBackup(db: SqlDriver, dbPath: String): String? {
        val backupPath = dbPath + BACKUP_SUFFIX
        val backupFile = File(backupPath)
        if (backupFile.exists()) {
            backupFile.delete()
        }
        val sqliteVersion = db.queryString("SELECT sqlite_version()")
        if (supportsVacuumInto(sqliteVersion)) {
            val escapedBackup = backupPath.replace("'", "''")
            db.exec("VACUUM INTO '$escapedBackup'")
            return backupPath
        }
        // M4: Android 9/10 ship SQLite 3.22 (< 3.27). Fall back to plain file copy when not in WAL.
        val journalMode = db.queryString("PRAGMA journal_mode")?.lowercase() ?: ""
        if (journalMode != "wal") {
            File(dbPath).copyTo(backupFile, overwrite = true)
            return backupPath
        }
        return null
    }

    fun merge(
        dbPath: String,
        driverFactory: (String) -> SqlDriver,
        mergeSql: String,
        preferredScheme: String = "sips",
        supportedEventsVersions: Set<Long> = setOf(SUPPORTED_EVENTS_SCHEMA_VERSION),
        injectFailureAfterSqlForTest: Boolean = false,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): MergeResult {
        val dbFile = File(dbPath)
        if (!dbFile.exists() || dbFile.length() == 0L) {
            return MergeResult(skipped = true, skipReason = "db_missing")
        }
        loadPersistedAliases(dbPath)
        if (isBackoffActive(dbPath, nowSeconds)) {
            return MergeResult(skipped = true, skipReason = "backoff_active")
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

            // 2. Fast read-only pre-check before creating any backup file.
            val (prePlan, _) = buildPlan(db, preferredScheme)
            if (prePlan.isEmpty()) {
                clearFailureMarker(dbPath)
                return MergeResult(skipped = false)
            }

            // 3. Create short-lived pre-merge snapshot OUTSIDE the transaction (VACUUM INTO cannot run inside a tx).
            val backupPath = try {
                createPreMergeBackup(db, dbPath)
            } catch (t: Throwable) {
                recordFailure(dbPath, nowSeconds)
                throw t
            }

            // 4. Begin transaction BEFORE scanning authoritative plan & counts (M7).
            db.beginImmediateTransaction()
            try {
                val (plan, newAliases) = buildPlan(db, preferredScheme)
                if (plan.isEmpty()) {
                    db.setTransactionSuccessful()
                    if (backupPath != null) cleanupBackup(dbPath)
                    clearFailureMarker(dbPath)
                    return MergeResult(skipped = false)
                }

                val beforeMessages = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_event") ?: 0L
                val beforeReactions = db.queryLong("SELECT COUNT(*) FROM conference_chat_message_reaction_event") ?: 0L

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

                db.setTransactionSuccessful()
                clearFailureMarker(dbPath)
                peerAliases.putAll(newAliases)
                persistAliases(dbPath, newAliases)
                return MergeResult(
                    skipped = false,
                    mergedRooms = plan.count { !it.renameInPlace },
                    renamedRooms = plan.count { it.renameInPlace },
                    dedupedMessages = deduped.toInt(),
                    backupPath = backupPath,
                    aliasMap = newAliases
                )
            } catch (t: Throwable) {
                recordFailure(dbPath, nowSeconds)
                throw t
            } finally {
                db.endTransaction()
            }
        }
    }
}
