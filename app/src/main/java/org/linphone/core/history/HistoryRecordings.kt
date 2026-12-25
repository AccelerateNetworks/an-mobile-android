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
 * Server call ids that have a recording (and maybe a transcript), from the history sync.
 * A call log carries the server id as refKey (or "pbx:<id>" call id) when it was imported; a live
 * call log the import matched as a duplicate is mapped by its own call id.
 */
class HistoryRecordings(private val file: File) {
    companion object {
        private const val TAG = "[History Recordings]"
        private const val RECORDING = 1
        private const val TRANSCRIPT = 2
    }

    class Recording(val id: String, val hasTranscript: Boolean)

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
    fun put(id: String, hasRecording: Boolean, hasTranscript: Boolean) {
        load()
        val value = (if (hasRecording) RECORDING else 0) or (if (hasTranscript) TRANSCRIPT else 0)
        if (value == 0) {
            if (flags.remove(id) != null) dirty = true
        } else if (flags[id] != value) {
            flags[id] = value
            dirty = true
        }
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
            if (value and RECORDING != 0) return Recording(id, value and TRANSCRIPT != 0)
        }
        return null
    }
}
