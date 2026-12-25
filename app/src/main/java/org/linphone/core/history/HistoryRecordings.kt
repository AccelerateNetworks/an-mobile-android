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

import androidx.annotation.AnyThread
import java.io.File
import org.json.JSONObject
import org.linphone.core.CallLog
import org.linphone.core.tools.Log

/**
 * Per server call id, from the history sync: recording, transcript, transcript still pending, and whether
 * the call was this extension's own.
 * A call log carries the server id as refKey (or "pbx:<id>" call id) when it was imported; a live
 * call log the import matched as a duplicate is mapped by its own call id.
 */
class HistoryRecordings(private val file: File) {
    companion object {
        private const val TAG = "[History Recordings]"
        private const val RECORDING = 1
        private const val TRANSCRIPT = 2

        // the PBX says this extension was not on the call (ring group or queue call that rang it, or would have)
        private const val NOT_MINE = 4

        // recorded, transcript not written yet: the sync asks the PBX again (action=flags)
        private const val PENDING = 8
    }

    /** What the PBX keeps for one call: the recording (only calls this extension answered) and/or its transcript. */
    class Recording(val id: String, val hasRecording: Boolean, val hasTranscript: Boolean)

    private val flags = HashMap<String, Int>()
    private val aliases = HashMap<String, String>()
    private var loaded = false
    private var dirty = false

    @Synchronized
    private fun load() {
        if (loaded) return
        loaded = true
        try {
            if (!file.exists()) return
            val json = JSONObject(file.readText())
            json.optJSONObject("r")?.let { r -> r.keys().forEach { flags[it] = r.optInt(it) } }
            json.optJSONObject("a")?.let { a -> a.keys().forEach { aliases[it] = a.optString(it) } }
        } catch (e: Exception) {
            Log.e("$TAG Failed to read store: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun put(id: String, hasRecording: Boolean, hasTranscript: Boolean, mine: Boolean = true, pending: Boolean = false) {
        load()
        val value = (if (hasRecording) RECORDING else 0) or (if (hasTranscript) TRANSCRIPT else 0) or
            (if (mine) 0 else NOT_MINE) or (if (pending) PENDING else 0)
        if (value == 0) {
            if (flags.remove(id) != null) dirty = true
        } else if (flags[id] != value) {
            flags[id] = value
            dirty = true
        }
    }

    /** Flags re-read from the PBX for a call already stored (keeps "mine"). */
    @Synchronized
    fun update(id: String, hasRecording: Boolean, hasTranscript: Boolean, pending: Boolean) {
        load()
        val mine = (flags[id] ?: 0) and NOT_MINE == 0
        put(id, hasRecording, hasTranscript, mine, pending)
    }

    /** Server ids still waiting for a transcript, newest first is not known here: the caller caps the count. */
    @Synchronized
    fun pendingIds(): List<String> {
        load()
        return flags.filter { it.value and PENDING != 0 }.keys.toList()
    }

    @Synchronized
    fun alias(callId: String, id: String) {
        load()
        if (aliases[callId] != id) {
            aliases[callId] = id
            dirty = true
        }
    }

    @Synchronized
    fun clear() {
        flags.clear()
        aliases.clear()
        loaded = true
        dirty = true
        save()
    }

    @Synchronized
    fun save() {
        if (!dirty) return
        try {
            val json = JSONObject()
            json.put("r", JSONObject(flags as Map<*, *>))
            json.put("a", JSONObject(aliases as Map<*, *>))
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) Log.e("$TAG Failed to replace store")
            dirty = false
        } catch (e: Exception) {
            Log.e("$TAG Failed to write store: ${e.javaClass.simpleName}")
        }
    }

    @AnyThread
    @Synchronized
    fun find(callLog: CallLog): Recording? {
        load()
        if (flags.isEmpty()) return null
        val callId = callLog.callId.orEmpty()
        val candidates = listOfNotNull(
            callLog.refKey,
            callId.takeIf { it.startsWith("pbx:") }?.removePrefix("pbx:"),
            aliases[callId]
        )
        for (id in candidates) {
            val value = flags[id] ?: continue
            if (value and (RECORDING or TRANSCRIPT) != 0) return Recording(id, value and RECORDING != 0, value and TRANSCRIPT != 0)
        }
        return null
    }

    /**
     * True for an imported call log the PBX marked as not this extension's own call (a ring group or queue call
     * someone else took or nobody took). Live call logs always count as mine: they rang this phone.
     */
    @AnyThread
    @Synchronized
    fun isNotMine(callLog: CallLog): Boolean {
        load()
        val callId = callLog.callId.orEmpty()
        if (!callId.startsWith("pbx:")) return false
        return (flags[callId.removePrefix("pbx:")] ?: 0) and NOT_MINE != 0
    }
}
