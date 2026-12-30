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
package org.linphone.core.history

import android.content.Context
import android.net.Uri
import androidx.annotation.AnyThread
import androidx.annotation.WorkerThread
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.linphone.BuildConfig
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Account
import org.linphone.core.Address
import org.linphone.core.Call
import org.linphone.core.ChatMessage
import org.linphone.core.ChatRoom
import org.linphone.core.Conference
import org.linphone.core.Core
import org.linphone.core.GlobalState
import org.linphone.core.RegistrationState
import org.linphone.core.tools.Log
import org.linphone.utils.FileUtils
import org.linphone.utils.LinphoneUtils

/**
 * Backfills past calls and 1-1 texts from the PBX ([HistoryApi]) into the local history, silently:
 * the SDK's import calls fire no callback, post no notification, keep missed and unread counts and
 * skip duplicates (same server id, or same direction and number within the match window, which
 * covers the live copy of the same call or text). First sync asks for [app] history_sync_days
 * (default 30) days, later ones only for what came after the stored cursors.
 */
class HistorySync(context: Context) {
    companion object {
        private const val TAG = "[History Sync]"
        private const val SECTION = "app"
        private const val MAX_PAGES = 100
        private const val AUTO_INTERVAL_MS = 2 * 60 * 1000L
        private const val CALL_MATCH_WINDOW = 60
        private const val TEXT_MATCH_WINDOW = 300

        // longest the import holds the core thread at a time; the rest waits behind other core thread work
        private const val STEP_BUDGET_MS = 50L

        // pictures fetched right after the import when auto-download allows it: small images only, newest first
        private const val AUTO_IMAGE_MAX = 5 * 1024 * 1024
        private const val AUTO_IMAGES_PER_SYNC = 50

        // texts in one import from which the conversations are indexed once instead of searched for each new number
        private const val ROOM_INDEX_MIN_TEXTS = 50
    }

    fun interface Listener {
        @WorkerThread
        fun onHistoryImported(calls: Int, texts: Int)

        /** Recording/transcript flags of calls already in the history changed (a pending transcript arrived). */
        @WorkerThread
        fun onHistoryFlagsUpdated() { }
    }

    class Result(
        val calls: Int = 0,
        val texts: Int = 0,
        val duplicateCalls: Int = 0,
        val duplicateTexts: Int = 0,
        val skippedGroup: Int = 0,
        val skippedMedia: Int = 0,
        val skippedInvalid: Int = 0,
        val errorCode: Int = 0
    ) {
        override fun toString(): String =
            "imported calls=$calls texts=$texts, duplicates calls=$duplicateCalls texts=$duplicateTexts, " +
                "skipped group=$skippedGroup media=$skippedMedia invalid=$skippedInvalid, error=$errorCode"
    }

    val recordings = HistoryRecordings(File(context.filesDir, "history_recordings.json"))
    private val groupPending = HistoryGroupPending(File(context.filesDir, "history_group_pending.json"))

    private val listeners = CopyOnWriteArrayList<Listener>()

    private val running = AtomicBoolean(false)

    private var lastAutoAttempt = 0L

    // url + token that answered 401: automatic syncs stop until provisioning changes them
    private var unauthorizedKey = ""

    @AnyThread
    fun addListener(listener: Listener) { listeners.add(listener) }

    @AnyThread
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    @WorkerThread
    fun isConfigured(core: Core): Boolean = HistoryApi.fromConfig(core.config) != null

    /** App start/foreground and account registered: sync unless one ran a moment ago. */
    @WorkerThread
    fun autoSync(core: Core) {
        if (core.globalState != GlobalState.On) return
        val api = HistoryApi.fromConfig(core.config) ?: return
        if (unauthorizedKey == keyOf(core)) return
        val account = accountFor(core, api) ?: return
        if (account.state != RegistrationState.Ok) return
        val now = System.currentTimeMillis()
        if (now - lastAutoAttempt < AUTO_INTERVAL_MS) return
        lastAutoAttempt = now
        start(core, null)
    }

    /** "Sync history" action: runs even if the account isn't registered (yet). */
    @AnyThread
    fun syncNow(onDone: ((Result) -> Unit)?) {
        coreContext.postOnCoreThread { core ->
            if (core.globalState != GlobalState.On) {
                onDone?.let { coreContext.postOnMainThread { it(Result(errorCode = -1)) } }
                return@postOnCoreThread
            }
            start(core, onDone)
        }
    }

    private fun keyOf(core: Core): String =
        core.config.getString(SECTION, "history_api_url", "").orEmpty() + "|" +
            core.config.getString(SECTION, "history_api_token", "").orEmpty().hashCode()

    @WorkerThread
    private fun start(core: Core, onDone: ((Result) -> Unit)?) {
        fun done(result: Result) {
            onDone?.let { coreContext.postOnMainThread { it(result) } }
        }

        val api = HistoryApi.fromConfig(core.config)
        val account = api?.let { accountFor(core, it) }
        if (api == null || account == null) {
            Log.w("$TAG Not configured or no account, nothing to sync")
            done(Result(errorCode = -1))
            return
        }
        if (!running.compareAndSet(false, true)) {
            Log.i("$TAG A sync is already running")
            done(Result(errorCode = -2))
            return
        }

        val config = core.config
        val identity = account.params.identityAddress?.asStringUriOnly().orEmpty()
        if (config.getString(SECTION, "history_cursor_url", "") != api.url ||
            config.getString(SECTION, "history_cursor_account", "") != identity
        ) {
            Log.i("$TAG History URL or account changed, starting over")
            config.setString(SECTION, "history_calls_cursor", "")
            config.setString(SECTION, "history_texts_cursor", "")
            config.setString(SECTION, "history_cursor_url", api.url)
            config.setString(SECTION, "history_cursor_account", identity)
            recordings.clear()
            groupPending.clear()
        }
        val callsCursor = config.getString(SECTION, "history_calls_cursor", "").orEmpty()
        val textsCursor = config.getString(SECTION, "history_texts_cursor", "").orEmpty()
        val days = config.getInt(SECTION, "history_sync_days", 30).coerceIn(1, 365)
        val key = keyOf(core)

        Thread({
            val calls = ArrayList<JSONObject>()
            val texts = ArrayList<JSONObject>()
            val nextCalls: String
            val nextTexts: String
            try {
                nextCalls = fetchAll(api, "calls", callsCursor, days, calls)
                nextTexts = fetchAll(api, "texts", textsCursor, days, texts)
            } catch (e: Exception) {
                val code = (e as? HistoryApi.ApiException)?.code ?: 0
                // exception class and HTTP code only, a JSON parse error message carries body text
                Log.e("$TAG Fetch failed: ${e.javaClass.simpleName} $code")
                coreContext.postOnCoreThread {
                    if (code == 401) {
                        Log.w("$TAG Token refused, automatic syncs stop until it is re-provisioned")
                        unauthorizedKey = key
                    }
                    running.set(false)
                }
                done(Result(errorCode = if (code != 0) code else -3))
                return@Thread
            }
            Log.i("$TAG Fetched [${calls.size}] call(s) and [${texts.size}] text(s)")
            retryGroups(api, texts)
            val flagsChanged = refreshPending(api, calls)
            val import = Import(account, identity, calls, texts.sortedBy { it.optLong("time") }, nextCalls, nextTexts)
            coreContext.postOnCoreThreadWhenAvailableForHeavyTask({ c ->
                importStep(c, api, import, flagsChanged, ::done)
            }, "history import")
        }, "History sync").start()
    }

    /**
     * Group texts skipped earlier because their room did not exist: ask the PBX for them again and import the ones
     * that have a room now (the import keeps the rest pending). Ids the PBX no longer returns (out of the window,
     * deleted) are dropped. Failures only log, the next sync tries again.
     */
    @WorkerThread
    private fun retryGroups(api: HistoryApi, texts: ArrayList<JSONObject>) {
        val inThisSync = texts.map { it.optString("id") }.toHashSet()
        val ids = groupPending.ids().filter { it !in inThisSync }
        if (ids.isEmpty()) {
            groupPending.save()
            return
        }
        try {
            val items = api.textsByIds(ids)
            val returned = items.map { it.optString("id") }.toHashSet()
            for (id in ids) if (id !in returned) groupPending.remove(id)
            texts.addAll(items)
            groupPending.save()
            Log.i("$TAG Asked again for [${ids.size}] skipped group text(s), [${items.count { !it.isNull("group_room") }}] have a room now")
        } catch (e: Exception) {
            Log.w("$TAG Group re-read failed: ${e.javaClass.simpleName} ${(e as? HistoryApi.ApiException)?.code ?: 0}")
        }
    }

    /**
     * Imported pictures (image types only) follow the auto-download setting like received ones, for small images
     * only (at most AUTO_IMAGE_MAX and the setting's own limit), newest first, AUTO_IMAGES_PER_SYNC per sync;
     * everything else stays tap to load. The app fetches them itself with the URL the sync just got and hands the
     * file to the SDK (setImportedFileDownloaded): no SDK transfer, so no transfer service notification and no
     * message state change.
     */
    private fun autoDownload(core: Core, api: HistoryApi, pictures: List<Pair<ChatMessage, String>>) {
        val limit = core.maxSizeForAutoDownloadIncomingFiles
        if (limit < 0 || pictures.isEmpty()) return
        val max = if (limit == 0) AUTO_IMAGE_MAX else minOf(limit, AUTO_IMAGE_MAX)
        val jobs = ArrayList<Triple<ChatMessage, String, File>>()
        for ((message, url) in pictures.sortedByDescending { it.first.time }) {
            if (jobs.size >= AUTO_IMAGES_PER_SYNC) break
            val content = message.contents.firstOrNull { it.isFileTransfer } ?: continue
            val name = content.name.orEmpty()
            val size = content.fileSize
            if (name.isEmpty() || size <= 0 || size > max) continue
            val dest = FileUtils.getFileStoragePath(name, true)
            // two pictures with one name in this batch: the second stays tap to load
            if (jobs.any { it.third.path == dest.path }) continue
            jobs.add(Triple(message, url, dest))
        }
        if (jobs.isEmpty()) return
        Log.i("$TAG Auto-downloading [${jobs.size}] imported picture(s)")
        Thread({
            for ((message, url, dest) in jobs) {
                val ok = api.downloadMedia(url, max, dest)
                coreContext.postOnCoreThread {
                    if (!ok || !message.setImportedFileDownloaded(dest.path)) {
                        dest.delete()
                        Log.w("$TAG Auto-download of an imported picture failed, it stays tap to load")
                    }
                }
            }
        }, "History pictures").start()
    }

    /**
     * Transcripts are written minutes after the call, after the sync cursor passed it: ask again for the calls
     * that were recorded without a transcript yet (the PBX stops reporting them pending after two days).
     * Failures only log, the next sync tries again.
     */
    @WorkerThread
    private fun refreshPending(api: HistoryApi, fetched: List<JSONObject>): Boolean {
        val inThisSync = fetched.map { it.optString("id") }.toHashSet()
        val ids = recordings.pendingIds().filter { it !in inThisSync }.take(100)
        if (ids.isEmpty()) return false
        return try {
            val answer = api.flags(ids).associateBy { it.id }
            for (id in ids) {
                val f = answer[id]
                if (f == null) {
                    // out of scope now (window passed, device moved): stop asking
                    recordings.update(id, hasRecording = false, hasTranscript = false, pending = false)
                } else {
                    recordings.update(id, f.hasRecording, f.hasTranscript, f.pending)
                }
            }
            recordings.save()
            val arrived = answer.values.count { it.hasTranscript }
            Log.i("$TAG Re-read flags of [${ids.size}] call(s) waiting for a transcript, [$arrived] now have one")
            arrived > 0
        } catch (e: Exception) {
            Log.w("$TAG Flags refresh failed: ${e.javaClass.simpleName} ${(e as? HistoryApi.ApiException)?.code ?: 0}")
            false
        }
    }

    @WorkerThread
    private fun fetchAll(api: HistoryApi, kind: String, cursor: String, days: Int, out: ArrayList<JSONObject>): String {
        var since = cursor
        for (i in 0 until MAX_PAGES) {
            val page = api.page(kind, since, days)
            out.addAll(page.items)
            if (page.nextCursor.isNotEmpty()) {
                if (page.nextCursor == since && page.more) break
                since = page.nextCursor
            }
            if (!page.more) break
        }
        return since
    }

    /** The account the history URL was provisioned for (d= domain, e= extension), else the default one. */
    @WorkerThread
    private fun accountFor(core: Core, api: HistoryApi): Account? {
        val uri = Uri.parse(api.url)
        val domain = uri.getQueryParameter("d").orEmpty()
        val ext = uri.getQueryParameter("e").orEmpty()
        if (domain.isNotEmpty() && ext.isNotEmpty()) {
            val match = core.accountList.find {
                val id = it.params.identityAddress
                id != null && id.username == ext && id.domain.equals(domain, ignoreCase = true)
            }
            if (match != null) return match
        }
        return core.defaultAccount
    }

    /** State of one import, carried from one core thread step to the next. */
    private class Import(
        val account: Account,
        val identity: String,
        val calls: List<JSONObject>,
        val texts: List<JSONObject>,
        val nextCalls: String,
        val nextTexts: String
    ) {
        var callIndex = 0
        var textIndex = 0
        var importedCalls = 0
        var duplicateCalls = 0
        var importedTexts = 0
        var duplicateTexts = 0
        var group = 0
        var media = 0
        var invalid = 0
        var liveLogs: List<org.linphone.core.CallLog>? = null
        val rooms = HashMap<String, ChatRoom?>()
        val groupRooms = HashMap<String, ChatRoom?>()

        // rooms (keys of rooms/groupRooms) this import created: nothing was ever sent or received in them, so a text
        // filed there can only be a copy of another imported one (same id), never of a live message
        val newRooms = HashSet<String>()

        // user parts of every conversation's peer, for big imports: a number no conversation has needs no search
        var roomUsers: HashSet<String>? = null
        val seen = HashSet<String>()
        val pictures = ArrayList<Pair<ChatMessage, String>>()
        val started = android.os.SystemClock.elapsedRealtime()
        var steps = 0

        // core thread time of the steps, by what they imported first
        var callNanos = 0L
        var textNanos = 0L

        val finished: Boolean get() = callIndex >= calls.size && textIndex >= texts.size
    }

    /**
     * Imports what fits in [STEP_BUDGET_MS] (one database transaction), then queues the rest behind whatever else
     * waits for the core thread: a big first sync used to hold the core thread for half a minute, so calls, SIP
     * and every screen waited for it. Steps also wait while a call is active. Cursors move and listeners run once,
     * after the last step; an import cut short (app killed) starts again from the old cursors and skips what is
     * already stored.
     */
    @WorkerThread
    private fun importStep(core: Core, api: HistoryApi, import: Import, flagsChanged: Boolean, done: (Result) -> Unit) {
        fun finish(result: Result) {
            autoDownload(core, api, import.pictures)
            unauthorizedKey = ""
            running.set(false)
            Log.i(
                "$TAG Sync done in [${android.os.SystemClock.elapsedRealtime() - import.started}] ms, [${import.steps}] step(s) " +
                    "(core thread [${import.callNanos / 1000000}] ms calls, [${import.textNanos / 1000000}] ms texts): $result"
            )
            if (result.calls + result.texts > 0) {
                for (listener in listeners) listener.onHistoryImported(result.calls, result.texts)
            } else if (flagsChanged) {
                for (listener in listeners) listener.onHistoryFlagsUpdated()
            }
            done(result)
        }

        val local = import.account.params.identityAddress
        if (core.globalState != GlobalState.On || local == null || local.asStringUriOnly() != import.identity ||
            !core.accountList.contains(import.account)
        ) {
            Log.w("$TAG Core or account changed while importing, dropping this sync")
            recordings.save()
            groupPending.save()
            finish(Result(errorCode = -5))
            return
        }

        val stepEnd = android.os.SystemClock.elapsedRealtime() + STEP_BUDGET_MS
        import.steps++
        val stepStart = System.nanoTime()
        val callsStep = import.callIndex < import.calls.size
        try {
            // one database transaction per step instead of one per item
            val batched = core.beginHistoryImport()
            try {
                while (!import.finished && android.os.SystemClock.elapsedRealtime() < stepEnd) {
                    if (import.callIndex < import.calls.size) {
                        importCall(core, import, local, import.calls[import.callIndex++])
                    } else {
                        importText(core, import, local, import.texts[import.textIndex++])
                    }
                }
            } finally {
                if (batched) core.endHistoryImport()
                val spent = System.nanoTime() - stepStart
                if (callsStep) import.callNanos += spent else import.textNanos += spent
            }
        } catch (e: Exception) {
            Log.e("$TAG Import failed: ${e.javaClass.simpleName}")
            recordings.save()
            groupPending.save()
            finish(Result(errorCode = -4))
            return
        }

        if (!import.finished) {
            queueStep(api, import, flagsChanged, done)
            return
        }

        recordings.save()
        groupPending.save()
        // cursors move only once everything up to them is stored
        core.config.setString(SECTION, "history_calls_cursor", import.nextCalls)
        core.config.setString(SECTION, "history_texts_cursor", import.nextTexts)
        core.config.sync()
        finish(
            Result(
                import.importedCalls, import.importedTexts, import.duplicateCalls, import.duplicateTexts,
                import.group, import.media, import.invalid
            )
        )
    }

    /** The next step goes behind what is queued on the core thread now, and waits while a call is active. */
    @AnyThread
    private fun queueStep(api: HistoryApi, import: Import, flagsChanged: Boolean, done: (Result) -> Unit) {
        coreContext.postOnCoreThread { core ->
            if (core.callsNb > 0) {
                coreContext.postOnCoreThreadDelayed({ queueStep(api, import, flagsChanged, done) }, 1000)
            } else {
                importStep(core, api, import, flagsChanged, done)
            }
        }
    }

    @WorkerThread
    private fun importCall(core: Core, import: Import, local: Address, item: JSONObject) {
        val account = import.account
        val id = item.optString("id")
        val incoming = item.optString("direction") == "in"
        val remote = callPeer(account, item.str("remote_number"), item.str("remote_name"), incoming)
        if (id.isEmpty() || remote == null) {
            import.invalid++
            return
        }
        val start = item.optLong("start")
        val answer = if (item.isNull("answer")) 0L else item.optLong("answer")
        val status = callStatus(item.optString("status"), incoming)
        val log = core.importCallLog(
            if (incoming) remote else local,
            if (incoming) local else remote,
            if (incoming) Call.Dir.Incoming else Call.Dir.Outgoing,
            item.optInt("duration"),
            start,
            if (status == Call.Status.Success && answer == 0L) start else answer,
            status,
            "pbx:$id",
            id,
            CALL_MATCH_WINDOW
        )
        val hasRecording = item.optBoolean("has_recording")
        if (log != null) {
            import.importedCalls++
        } else {
            import.duplicateCalls++
            if (hasRecording) {
                // matched a live call log: remember which one so it shows the recording too
                val logs = import.liveLogs ?: core.callLogs.filter {
                    !it.callId.orEmpty().startsWith("pbx:")
                }.also { import.liveLogs = it }
                val digits = remote.username.orEmpty().filter { it.isDigit() }.takeLast(10)
                val dir = if (incoming) Call.Dir.Incoming else Call.Dir.Outgoing
                logs.find {
                    it.dir == dir && kotlin.math.abs(it.startDate - start) <= CALL_MATCH_WINDOW &&
                        it.remoteAddress.username.orEmpty().filter { c -> c.isDigit() }.takeLast(10) == digits
                }?.callId?.let { recordings.alias(it, id) }
            }
        }
        recordings.put(
            id,
            hasRecording,
            item.optBoolean("has_transcript"),
            item.optBoolean("mine", true),
            item.optBoolean("transcript_pending")
        )
    }

    @WorkerThread
    private fun importText(core: Core, import: Import, local: Address, item: JSONObject) {
        val account = import.account
        if (!import.seen.add(item.optString("id"))) return
        val id = item.optString("id")
        val incoming = item.optString("direction") == "in"
        val time = item.optLong("time")
        val text = if (item.isNull("text")) "" else item.optString("text")
        // pictures: a file transfer content with the PBX's signed URL, downloaded only when tapped
        val mediaJson = item.optJSONObject("media")
        val mediaUrl = mediaJson?.optString("url").orEmpty()
        val isMedia = mediaUrl.startsWith("https://") || (BuildConfig.DEBUG && mediaUrl.startsWith("http://"))
        if (text.isBlank() && !isMedia) {
            import.media++
            return
        }
        if (id.isEmpty()) {
            import.invalid++
            return
        }
        val domain = local.domain.orEmpty()
        val room: ChatRoom?
        val roomKey: String
        var sender: Address? = null
        if (!item.isNull("group_id") && item.optString("group_id").isNotEmpty()) {
            // only into the bridged group room live group messages use; none (no conference server) = skip
            val roomAddress = if (item.isNull("group_room")) "" else item.optString("group_room")
            if (roomAddress.isEmpty() || account.params.conferenceFactoryAddress == null) {
                // kept and asked for again on later syncs, until the room exists or it leaves the window
                if (id.isNotEmpty()) groupPending.put(id, time)
                import.group++
                return
            }
            groupPending.remove(id)
            room = if (import.groupRooms.containsKey(roomAddress)) {
                import.groupRooms[roomAddress]
            } else {
                groupRoom(core, account, domain, roomAddress, item, import.newRooms).also { import.groupRooms[roomAddress] = it }
            }
            roomKey = roomAddress
            if (incoming) {
                val from = item.optString("remote_number").filter { it.isDigit() }
                sender = if (from.isEmpty()) null else core.interpretUrl("sip:$from@$domain", false)
            }
        } else {
            val number = item.str("remote_e164").ifEmpty { item.str("remote_number") }.trim()
            val base = if (number.isEmpty()) null else LinphoneUtils.interpretUrl(number, account)
            if (base == null) {
                import.invalid++
                return
            }
            val peer = LinphoneUtils.getChatPeerAddress(base, account, quiet = true)
            val key = peer.asStringUriOnly()
            room = if (import.rooms.containsKey(key)) {
                import.rooms[key]
            } else {
                oneToOneRoom(core, account, peer, key, import).also { import.rooms[key] = it }
            }
            roomKey = key
        }
        if (room == null) {
            import.invalid++
            return
        }
        // came in live already (its X-Message-ID is this id): the live copy can be older than the match window
        if (incoming && coreContext.inboundDedupe.receivedLive(room, id)) {
            import.duplicateTexts++
            return
        }
        // the live-copy check (same text or file a few minutes apart) is a database scan per text: not for new rooms
        val matchWindow = if (roomKey in import.newRooms) -1 else TEXT_MATCH_WINDOW
        val message = if (isMedia) {
            room.importFileMessage(
                sender,
                mediaUrl,
                mediaJson?.optString("name").orEmpty().ifEmpty { "picture" },
                mediaJson?.optString("content_type")?.takeIf { it.isNotEmpty() },
                mediaJson?.optInt("size") ?: 0,
                incoming,
                time,
                id,
                matchWindow
            )
        } else {
            room.importMessageFrom(sender, text, incoming, time, id, matchWindow)
        }
        if (message != null) {
            import.importedTexts++
            // the SDK content type is the file transfer XML's: the picture's own type comes from the PBX
            if (isMedia && mediaJson?.optString("content_type").orEmpty().startsWith("image/")) {
                import.pictures.add(Pair(message, mediaUrl))
            }
        } else {
            import.duplicateTexts++
        }
    }

    /** JSON string field, "" when missing or null (optString turns a JSON null into the text "null"). */
    private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

    /**
     * Same address as the live call log of this call: outgoing calls are logged with what the app
     * dials (1NXXNXXXXXX from the call pickers, E.164 from LinphoneUtils.interpretUrl elsewhere; the
     * SDK matches the two on the last 10 digits), incoming ones with the caller number the PBX sends,
     * which it also writes to its CDR (+1NXXNXXXXXX, 1NXXNXXXXXX or 10 digits depending on the domain),
     * so it is kept as is. Extensions stay as they are.
     */
    @WorkerThread
    private fun callPeer(account: Account, number: String, name: String, incoming: Boolean): Address? {
        val raw = number.trim()
        if (raw.isEmpty()) return null
        val cleaned = if (Regex("^[+0-9 ().\\-]+$").matches(raw)) raw.filter { it.isDigit() || it == '+' } else raw
        if (cleaned.isEmpty()) return null
        if (!incoming) return LinphoneUtils.interpretUrl(cleaned, account)
        val address = account.params.identityAddress?.clone() ?: return null
        address.clean()
        address.username = cleaned
        address.displayName = name.trim().takeIf { it.isNotEmpty() && it != raw && it != cleaned }
        return address
    }

    private fun callStatus(status: String, incoming: Boolean): Call.Status = when (status) {
        "answered" -> Call.Status.Success
        "answered_elsewhere" -> Call.Status.AcceptedElsewhere
        "declined" -> if (incoming) Call.Status.Declined else Call.Status.Aborted
        "busy", "failed", "cancelled" -> if (incoming) Call.Status.Missed else Call.Status.Aborted
        else -> if (incoming) Call.Status.Missed else Call.Status.Aborted // missed, no-answer, voicemail
    }

    /**
     * The group chat room of a bridged webtexting group: the one this device already has (its main
     * conf-id or one the bridge maps to the same group), else stored by the SDK without contacting the
     * conference server; the room then syncs with the server like any stored room.
     */
    @WorkerThread
    private fun groupRoom(
        core: Core,
        account: Account,
        domain: String,
        roomAddress: String,
        item: JSONObject,
        created: MutableSet<String>
    ): ChatRoom? {
        val confIdOf = Regex(";conf-id=([^;>]+)")
        val confIds = HashSet<String>()
        confIdOf.find(roomAddress)?.let { confIds.add(it.groupValues[1]) }
        item.optJSONArray("group_room_aliases")?.let { a ->
            for (i in 0 until a.length()) confIdOf.find(a.optString(i))?.let { confIds.add(it.groupValues[1]) }
        }
        core.chatRooms.firstOrNull { r ->
            r.account == account && confIdOf.find(r.peerAddress.asStringUriOnly())?.groupValues?.get(1) in confIds
        }?.let { return it }
        val address = core.interpretUrl(roomAddress, false) ?: return null
        val participants = ArrayList<Address>()
        val members = item.optJSONArray("members")
        if (members != null) {
            for (i in 0 until members.length()) {
                val n = members.optString(i).filter { it.isDigit() }
                if (n.isNotEmpty()) core.interpretUrl("sip:$n@$domain", false)?.let { participants.add(it) }
            }
        }
        val name = if (item.isNull("group_name")) "" else item.optString("group_name").trim()
        val subject = name.ifEmpty { participants.joinToString(", ") { it.username.orEmpty() }.take(120) }
        return core.importGroupChatRoom(account, address, subject, participants.toTypedArray())
            ?.also { if (it.isEmpty) created.add(roomAddress) }
    }

    /**
     * The basic 1-1 conversation texts with [peer] are filed in, as the messaging service delivers
     * them; created with the app's 1-1 parameters when missing.
     */
    @WorkerThread
    private fun oneToOneRoom(core: Core, account: Account, peer: Address, key: String, import: Import): ChatRoom? {
        val params = LinphoneUtils.getChatRoomParamsForOneToOneConversationWithAddress(peer) ?: return null
        params.account = account
        params.chatParams?.backend = ChatRoom.Backend.Basic
        params.securityLevel = Conference.SecurityLevel.None
        val participants = arrayOf(peer)
        val local = account.params.identityAddress
        // The search walks every conversation (3-5 ms each with 450 of them on a slow phone): for a big import,
        // skip it for numbers no conversation has. createChatRoom still returns an exact match if there is one.
        val users = import.roomUsers ?: if (import.texts.size >= ROOM_INDEX_MIN_TEXTS) {
            HashSet<String>().also { set ->
                for (room in core.chatRooms) room.peerAddress.username?.let { set.add(it) }
                import.roomUsers = set
            }
        } else {
            null
        }
        val user = peer.username.orEmpty()
        val found = if (users != null && user !in users) {
            null
        } else {
            LinphoneUtils.searchOneToOneChatRoom(core, params, local, participants)
        }
        return found ?: core.createChatRoom(params, participants)?.also {
            users?.add(user)
            if (it.isEmpty) import.newRooms.add(key)
        }
    }
}
