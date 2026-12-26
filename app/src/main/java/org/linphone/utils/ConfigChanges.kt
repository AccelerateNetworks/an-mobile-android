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
package org.linphone.utils

/**
 * What a remote provisioning fetch changed: the config dumped before the Core started is compared with the one
 * after the fetch was applied. Only "section/key" names are returned, never values (they hold credentials).
 */
object ConfigChanges {
    fun parse(dump: String): Map<String, String> {
        val out = HashMap<String, String>()
        var section = ""
        for (raw in dump.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1)
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            out["$section/${line.substring(0, eq).trim()}"] = line.substring(eq + 1).trim()
        }
        return out
    }

    /** The "section/key" names added, removed or changed between [before] and [after], sorted. */
    fun changedKeys(before: String, after: String): List<String> {
        val a = parse(before)
        val b = parse(after)
        return (a.keys + b.keys).filter { a[it] != b[it] }.sorted()
    }
}
