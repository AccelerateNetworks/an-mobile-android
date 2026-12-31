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
 * What the app may show or share about an upload server and an uploaded log file. The upload server URL
 * carries its access token in the query, so neither it nor any query string goes to the share sheet, the
 * clipboard, the screen or the logs. Help shares only the reference of the stored file (its name).
 */
object LogUploadReference {
    private const val MAX_REFERENCE_LENGTH = 64
    private val REFERENCE_CHARS = Regex("^[A-Za-z0-9._-]+$")

    /** The URL without query string or fragment. */
    fun withoutQuery(url: String): String = url.substringBefore('#').substringBefore('?')

    /**
     * The stored file's name, without extension (e.g. 20261231T203944Z-8885a2 for
     * https://host/an-app-logs/<domain>/<ext>/<device>/20261231T203944Z-8885a2.gz), or null when the
     * server's answer has no usable name.
     */
    fun reference(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val path = withoutQuery(url.trim()).substringAfter("://", "").substringAfter('/', "")
        val name = path.trimEnd('/').substringAfterLast('/')
        val ref = name.removeSuffix(".gz").removeSuffix(".log").removeSuffix(".txt")
        if (ref.isEmpty() || ref.length > MAX_REFERENCE_LENGTH || !REFERENCE_CHARS.matches(ref)) return null
        if (ref.trim('.').isEmpty()) return null
        return ref
    }

    /** A URL for the logs or the screen: its query string is replaced by "?…". */
    fun redact(url: String?): String {
        if (url.isNullOrEmpty()) return ""
        val bare = withoutQuery(url)
        return if (bare.length < url.length) "$bare?…" else url
    }
}
