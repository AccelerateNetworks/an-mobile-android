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
package org.linphone.ui.main.voicemail

import androidx.annotation.WorkerThread
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject
import org.linphone.BuildConfig
import org.linphone.core.Config

/**
 * Voicemail list of the provisioned extension, served by the PBX (app/an_voicemail/api.php).
 *
 * Provisioning sets [app] voicemail_api_url (already carries domain, extension and device) and
 * [app] voicemail_api_token (per-device HMAC). The token only travels in the Authorization header,
 * never in a URL. Both empty means the feature is off and the app keeps calling the voicemail number.
 * Read/unread and delete go to the PBX, which updates the message waiting light on every phone.
 */
class VoicemailApi(private val url: String, private val token: String) {
    companion object {
        private const val TIMEOUT_MS = 15000

        @WorkerThread
        fun fromConfig(config: Config): VoicemailApi? {
            val url = config.getString("app", "voicemail_api_url", "").orEmpty().trim()
            val token = config.getString("app", "voicemail_api_token", "").orEmpty().trim()
            // plain http only for the local mock server in debug builds
            val schemeOk = url.startsWith("https://") || (BuildConfig.DEBUG && url.startsWith("http://"))
            if (!schemeOk || !Regex("^[0-9a-fA-F]{64}$").matches(token)) return null
            return VoicemailApi(url, token)
        }

        @WorkerThread
        fun isConfigured(config: Config): Boolean = fromConfig(config) != null
    }

    class ApiException(val code: Int, message: String) : IOException(message)

    data class Message(
        val id: String,
        val callerName: String,
        val callerNumber: String,
        val created: Long,
        val duration: Int,
        val read: Boolean,
        val transcription: String?,
        val hasAudio: Boolean
    )

    data class Mailbox(val newCount: Int, val savedCount: Int, val messages: List<Message>)

    private fun open(query: String, method: String): HttpURLConnection {
        val sep = if (url.contains("?")) "&" else "?"
        val conn = URL(url + sep + query).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Authorization", "Bearer $token")
        return conn
    }

    private fun check(conn: HttpURLConnection): Int {
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.errorStream?.close()
            throw ApiException(code, "HTTP $code")
        }
        return code
    }

    @WorkerThread
    fun list(): Mailbox {
        val conn = open("action=list", "GET")
        try {
            check(conn)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val array = json.optJSONArray("messages")
            val messages = ArrayList<Message>()
            if (array != null) {
                for (i in 0 until array.length()) {
                    val m = array.getJSONObject(i)
                    messages.add(
                        Message(
                            id = m.getString("id"),
                            callerName = m.optString("caller_name"),
                            callerNumber = m.optString("caller_number"),
                            created = m.optLong("created"),
                            duration = m.optInt("duration"),
                            read = m.optBoolean("read"),
                            transcription = if (m.isNull("transcription")) null else m.optString("transcription"),
                            hasAudio = m.optBoolean("has_audio")
                        )
                    )
                }
            }
            return Mailbox(json.optInt("new"), json.optInt("saved"), messages)
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads the audio into [dir]; returns the file (extension from the content type). */
    @WorkerThread
    fun download(id: String, dir: File): File {
        val conn = open("action=audio&id=" + URLEncoder.encode(id, "UTF-8"), "GET")
        try {
            check(conn)
            val ext = if (conn.contentType.orEmpty().contains("wav")) "wav" else "mp3"
            dir.mkdirs()
            val file = File(dir, "vm_$id.$ext")
            val tmp = File(dir, "vm_$id.part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(file)) throw IOException("rename failed")
            return file
        } finally {
            conn.disconnect()
        }
    }

    private fun post(form: String): JSONObject {
        val conn = open("", "POST")
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(form.toByteArray()) }
            check(conn)
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    @WorkerThread
    fun mark(id: String, read: Boolean): JSONObject =
        post("action=mark&id=" + URLEncoder.encode(id, "UTF-8") + "&read=" + (if (read) "1" else "0"))

    @WorkerThread
    fun delete(id: String): JSONObject =
        post("action=delete&id=" + URLEncoder.encode(id, "UTF-8"))
}
