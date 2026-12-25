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

import androidx.annotation.WorkerThread
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject
import org.linphone.BuildConfig
import org.linphone.core.Config

/**
 * Past calls and 1-1 texts of the provisioned extension, served by the PBX (app/an_history/api.php).
 *
 * Provisioning sets [app] history_api_url (already carries domain, extension and device) and
 * [app] history_api_token (per-device, 64 hex). The token only travels in the Authorization header,
 * never in a URL or a log. Either empty means the feature is off.
 */
class HistoryApi(val url: String, private val token: String) {
    companion object {
        private const val TIMEOUT_MS = 15000
        const val PAGE_LIMIT = 200

        @WorkerThread
        fun fromConfig(config: Config): HistoryApi? {
            val url = config.getString("app", "history_api_url", "").orEmpty().trim()
            val token = config.getString("app", "history_api_token", "").orEmpty().trim()
            // plain http only for the local mock server in debug builds
            val schemeOk = url.startsWith("https://") || (BuildConfig.DEBUG && url.startsWith("http://"))
            if (!schemeOk || !Regex("^[0-9a-fA-F]{64}$").matches(token)) return null
            return HistoryApi(url, token)
        }
    }

    class ApiException(val code: Int) : IOException("HTTP $code")

    class Page(val items: List<JSONObject>, val nextCursor: String, val more: Boolean)

    val authHeaders: Map<String, String>
        get() = mapOf("Authorization" to "Bearer $token")

    fun recordingUrl(id: String): String = query("action=recording&id=" + URLEncoder.encode(id, "UTF-8"))

    class Flags(val id: String, val hasRecording: Boolean, val hasTranscript: Boolean, val pending: Boolean)

    /** Current flags of calls already synced (at most 100 ids); ids the PBX leaves out are no longer in scope. */
    @WorkerThread
    fun flags(ids: List<String>): List<Flags> {
        if (ids.isEmpty()) return emptyList()
        val json = get("action=flags&ids=" + URLEncoder.encode(ids.take(100).joinToString(","), "UTF-8"))
        val array = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<Flags>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            out.add(Flags(id, o.optBoolean("has_recording"), o.optBoolean("has_transcript"), o.optBoolean("transcript_pending")))
        }
        return out
    }

    /** A fresh signed download URL for the picture of text [id] (the one stored at import lasts a day). */
    @WorkerThread
    fun mediaUrl(id: String): String? {
        val url = get("action=media_url&id=" + URLEncoder.encode(id, "UTF-8")).optString("url")
        return if (url.startsWith("https://") || (BuildConfig.DEBUG && url.startsWith("http://"))) url else null
    }

    private fun query(q: String): String = url + (if (url.contains("?")) "&" else "?") + q

    private fun get(q: String): JSONObject {
        val conn = URL(query(q)).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Authorization", "Bearer $token")
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.errorStream?.close()
                throw ApiException(code)
            }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /** One page of [kind] ("calls" or "texts"): since [cursor] when set, else the last [days] days. */
    @WorkerThread
    fun page(kind: String, cursor: String, days: Int): Page {
        val q = StringBuilder("action=").append(kind).append("&limit=").append(PAGE_LIMIT)
        if (cursor.isNotEmpty()) {
            q.append("&since=").append(URLEncoder.encode(cursor, "UTF-8"))
        } else {
            q.append("&days=").append(days)
        }
        val json = get(q.toString())
        val array = json.optJSONArray("items")
        val items = ArrayList<JSONObject>()
        if (array != null) {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { items.add(it) }
            }
        }
        val next = if (json.isNull("next_cursor")) "" else json.optString("next_cursor")
        return Page(items, next, json.optBoolean("more"))
    }

    /**
     * Downloads a picture from its signed media URL (no token; the PBX answers with a redirect to storage) into
     * [dest], at most [maxBytes]. Writes a temporary file first, so [dest] only ever holds a complete picture.
     */
    @WorkerThread
    fun downloadMedia(mediaUrl: String, maxBytes: Int, dest: java.io.File): Boolean {
        val tmp = java.io.File(dest.path + ".part")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(mediaUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            if (conn.responseCode != 200) return false
            if (conn.contentLengthLong > maxBytes) return false
            var total = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return false
                        out.write(buf, 0, n)
                    }
                }
            }
            if (total == 0L || !tmp.renameTo(dest)) return false
            return true
        } catch (e: Exception) {
            return false
        } finally {
            conn?.disconnect()
            tmp.delete()
        }
    }

    /** Texts by server id (at most 100, this extension's, last 90 days): group texts skipped earlier. */
    @WorkerThread
    fun textsByIds(ids: List<String>): List<JSONObject> {
        val json = get("action=texts&ids=" + URLEncoder.encode(ids.joinToString(","), "UTF-8"))
        val array = json.optJSONArray("items") ?: return emptyList()
        val items = ArrayList<JSONObject>()
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { items.add(it) }
        }
        return items
    }

    /** Transcript text of a recorded call, null when there is none (404). */
    @WorkerThread
    fun transcript(id: String): String? {
        return try {
            val json = get("action=transcript&id=" + URLEncoder.encode(id, "UTF-8"))
            if (json.isNull("text")) null else json.optString("text")
        } catch (e: ApiException) {
            if (e.code == 404) null else throw e
        }
    }
}
