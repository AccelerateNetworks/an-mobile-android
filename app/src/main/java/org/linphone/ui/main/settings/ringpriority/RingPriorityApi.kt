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
package org.linphone.ui.main.settings.ringpriority

import androidx.annotation.WorkerThread
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONException
import org.json.JSONObject

/**
 * Client of the PBX ring priority API. Provisioning sets [app] ring_priority_api_url and
 * [app] ring_priority_api_token (per-device token). The token only travels in the Authorization header.
 * Without both, the feature is off: no request is ever made and Settings shows nothing.
 */
class RingPriorityApi(
    private val url: String,
    private val token: String,
    private val timeoutMs: Int = 15000
) {
    companion object {
        const val URL_KEY = "ring_priority_api_url"
        const val TOKEN_KEY = "ring_priority_api_token"
        const val NAME_SENT_KEY = "ring_priority_name_sent"
        private val TOKEN = Regex("^[0-9a-fA-F]{64}$")
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")

        /** [allowLocalHttp] is for debug builds and tests only: plain http to a local mock server. */
        fun from(url: String?, token: String?, allowLocalHttp: Boolean, timeoutMs: Int = 15000): RingPriorityApi? {
            val u = url.orEmpty().trim()
            val t = token.orEmpty().trim()
            if (!TOKEN.matches(t)) return null
            val parsed = try {
                URL(u)
            } catch (_: Exception) {
                return null
            }
            val ok = when (parsed.protocol) {
                "https" -> parsed.host.isNotEmpty()
                "http" -> allowLocalHttp && parsed.host in LOCAL_HOSTS
                else -> false
            }
            return if (ok) RingPriorityApi(u, t, timeoutMs) else null
        }

        /** Parses a GET/PUT answer; anything outside the allowlists is an [ApiException] with code 0. */
        fun parseState(body: String): RingPriority.State {
            try {
                val json = JSONObject(body)
                val ringFirst = json.optString("ring_first", "")
                if (!RingPriority.isValidRingFirst(ringFirst)) throw ApiException(0, "unexpected ring_first")
                val raw = json.opt("others_after")
                val othersAfter: Any? = when (raw) {
                    // org.json gives Integer for 5; a double such as 5.5 or a string "5" is not accepted
                    is Int -> raw
                    is String -> raw
                    else -> null
                }
                if (!RingPriority.isValidOthersAfter(othersAfter)) throw ApiException(0, "unexpected others_after")
                val devices = ArrayList<RingPriority.Device>()
                val array = json.optJSONArray("devices")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val d = array.optJSONObject(i) ?: continue
                        devices.add(
                            RingPriority.Device(
                                id = d.optString("id", ""),
                                deviceClass = d.optString("class", ""),
                                name = if (d.isNull("name")) "" else d.optString("name", ""),
                                thisDevice = d.optBoolean("this_device", false),
                                online = d.optBoolean("online", true)
                            )
                        )
                    }
                }
                return RingPriority.State(ringFirst, othersAfter!!, RingPriority.usable(devices))
            } catch (e: JSONException) {
                throw ApiException(0, "unexpected answer")
            }
        }

        fun stateBody(ringFirst: String, othersAfter: Any): String {
            require(RingPriority.isValidRingFirst(ringFirst)) { "ring_first not allowed" }
            require(RingPriority.isValidOthersAfter(othersAfter)) { "others_after not allowed" }
            return JSONObject().put("ring_first", ringFirst).put("others_after", othersAfter).toString()
        }

        fun nameBody(id: String, name: String): String {
            require(RingPriority.isValidDeviceId(id)) { "id not allowed" }
            val n = RingPriority.normalizeName(name)
            require(n.isNotEmpty()) { "empty name" }
            return JSONObject().put("id", id.lowercase()).put("name", n).toString()
        }
    }

    /** [code] is the HTTP status, or 0 when the answer could not be used. */
    class ApiException(val code: Int, message: String) : IOException(message)

    /** The marker saved once the PBX has this device's name: changes when the id, name or URL change. */
    fun nameMarker(id: String, name: String) = "${id.lowercase()}|${RingPriority.normalizeName(name)}|$url"

    private fun open(target: String, method: String): HttpURLConnection {
        val conn = URL(target).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $token")
        return conn
    }

    private fun send(conn: HttpURLConnection, body: String?): String {
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.errorStream?.close()
                throw ApiException(code, "HTTP $code")
            }
            return if (code == 204) "" else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    @WorkerThread
    fun get(): RingPriority.State = parseState(send(open(url, "GET"), null))

    @WorkerThread
    fun put(ringFirst: String, othersAfter: Any): RingPriority.State =
        parseState(send(open(url, "PUT"), stateBody(ringFirst, othersAfter)))

    @WorkerThread
    fun putName(id: String, name: String) {
        send(open(RingPriority.nameUrl(url), "PUT"), nameBody(id, name))
    }
}
