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
package org.linphone.contacts

import androidx.annotation.WorkerThread
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Tells whether the provisioned directory (misc/contacts-vcard-list) changed since the SDK last imported it,
 * without the core thread: the SDK parses and stores every vCard of the list on each sync, which holds the core
 * thread for seconds with a large directory, so it only syncs when this says the list changed.
 */
object DirectoryChangeCheck {
    private const val TIMEOUT_MS = 15000

    sealed class Outcome {
        /** HTTP 200: [hash] of what the server sends now. */
        class Fetched(val hash: String) : Outcome()

        /** HTTP 204: the server has nothing to show and the SDK keeps what it has (it cannot import zero). */
        object NoContent : Outcome()

        /** Anything else (network error, auth, redirect...): let the SDK sync as before. */
        object Failed : Outcome()
    }

    /** Keyed to the URL too, so a new URL (new domain or token) always syncs. */
    fun hash(uri: String, body: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(uri.toByteArray(Charsets.UTF_8))
        digest.update(0)
        val buf = ByteArray(16384)
        while (true) {
            val n = body.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Same request as the SDK's vCard 4 list download (Accept, From, User-Agent). */
    @WorkerThread
    fun fetch(uri: String, from: String?, userAgent: String?): Outcome {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(uri).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "text/vcard")
            if (!from.isNullOrEmpty()) connection.setRequestProperty("From", from)
            if (!userAgent.isNullOrEmpty()) connection.setRequestProperty("User-Agent", userAgent)
            when (connection.responseCode) {
                200 -> Outcome.Fetched(connection.inputStream.use { hash(uri, it) })
                204 -> Outcome.NoContent
                else -> Outcome.Failed
            }
        } catch (e: Exception) {
            Outcome.Failed
        } finally {
            connection?.disconnect()
        }
    }
}
