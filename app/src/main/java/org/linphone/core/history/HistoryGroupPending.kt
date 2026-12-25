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

import java.io.File
import org.json.JSONObject
import org.linphone.core.tools.Log

/**
 * Group texts the sync had to skip because their bridged group room did not exist yet (or the account had no
 * conference factory): server id -> message time. Each sync asks the PBX for them again (action=texts&ids=)
 * until they import or fall out of the 90-day window.
 */
class HistoryGroupPending(private val file: File) {
    companion object {
        private const val TAG = "[History Group Pending]"
        const val MAX_AGE_S = 90L * 24 * 3600
        const val MAX_IDS = 100
    }

    private val times = HashMap<String, Long>()
    private var loaded = false
    private var dirty = false

    @Synchronized
    private fun load() {
        if (loaded) return
        loaded = true
        try {
            if (!file.exists()) return
            val json = JSONObject(file.readText())
            for (k in json.keys()) times[k] = json.optLong(k)
        } catch (e: Exception) {
            Log.e("$TAG Failed to read store: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun put(id: String, time: Long) {
        load()
        if (times[id] != time) {
            times[id] = time
            dirty = true
        }
    }

    @Synchronized
    fun remove(id: String) {
        load()
        if (times.remove(id) != null) dirty = true
    }

    /** Oldest first, at most [MAX_IDS]; entries past the window are dropped here. */
    @Synchronized
    fun ids(now: Long = System.currentTimeMillis() / 1000): List<String> {
        load()
        if (times.entries.removeAll { now - it.value > MAX_AGE_S }) dirty = true
        return times.entries.sortedBy { it.value }.take(MAX_IDS).map { it.key }
    }

    @Synchronized
    fun size(): Int {
        load()
        return times.size
    }

    @Synchronized
    fun clear() {
        times.clear()
        loaded = true
        dirty = true
        save()
    }

    @Synchronized
    fun save() {
        if (!dirty) return
        try {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(JSONObject(times as Map<*, *>).toString())
            if (!tmp.renameTo(file)) Log.e("$TAG Failed to replace store")
            dirty = false
        } catch (e: Exception) {
            Log.e("$TAG Failed to write store: ${e.javaClass.simpleName}")
        }
    }
}
