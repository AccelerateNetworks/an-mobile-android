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

import java.net.URI

/**
 * When the app may send its debug logs on its own (after a call ends, and once a day).
 *
 * Provisioning turns it on with [app] auto_log_upload=1 and points misc/log_collection_upload_server_url at
 * our own server; the user can turn it off in Settings > Advanced (a separate key, so a provisioning
 * refresh never turns it back on). Logs never go to the upstream public file server.
 */
object AutoLogUploadPolicy {
    // Raw size of the log files (the SDK uploads them uncompressed when built without zlib)
    const val SMALL_LOG_BYTES = 2L * 1024 * 1024

    // Each of the two rotating log files; the upload is at most twice this
    const val MAX_LOG_FILE_BYTES = 5 * 1024 * 1024

    const val DAY_MS = 24L * 60 * 60 * 1000

    // Daily job: skip if an upload (e.g. after a call) succeeded within this window
    const val DAILY_RECENT_ENOUGH_MS = 20L * 60 * 60 * 1000

    // After a failed automatic upload, wait 15 min, then 30, 60... at most 6 h
    const val BACKOFF_BASE_MS = 15L * 60 * 1000
    const val BACKOFF_MAX_MS = 6L * 60 * 60 * 1000

    private const val UPSTREAM_DOMAIN = "linphone.org"

    fun isEnabled(provisioned: Boolean, userDisabled: Boolean, serverUrl: String?): Boolean {
        return provisioned && !userDisabled && isOwnServer(serverUrl)
    }

    /** Our own server: https only, never the upstream one. */
    fun isOwnServer(serverUrl: String?): Boolean {
        val uri = parse(serverUrl) ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !isUpstreamHost(uri.host)
    }

    /** True for the upstream public file server that stock Linphone configs send logs to. */
    fun isUpstreamServer(serverUrl: String?): Boolean {
        val uri = parse(serverUrl) ?: return false
        return isUpstreamHost(uri.host)
    }

    /** Large logs wait for Wi-Fi (or any unmetered network); small ones go on any network. */
    fun mayUploadNow(unmetered: Boolean, logBytes: Long): Boolean {
        return unmetered || logBytes < SMALL_LOG_BYTES
    }

    fun isDailyUploadDue(lastSuccessMs: Long, nowMs: Long): Boolean {
        return lastSuccessMs <= 0 || nowMs < lastSuccessMs || nowMs - lastSuccessMs >= DAILY_RECENT_ENOUGH_MS
    }

    /** How long automatic uploads wait after [failures] failures in a row (0 = no wait). */
    fun backoffMs(failures: Int): Long {
        if (failures <= 0) return 0L
        val shift = minOf(failures - 1, 20)
        return minOf(BACKOFF_BASE_MS shl shift, BACKOFF_MAX_MS)
    }

    /** True while automatic uploads should wait after earlier failures. */
    fun isBackingOff(failures: Int, lastFailureMs: Long, nowMs: Long): Boolean {
        if (failures <= 0 || lastFailureMs <= 0 || nowMs < lastFailureMs) return false
        return nowMs - lastFailureMs < backoffMs(failures)
    }

    private fun isUpstreamHost(host: String?): Boolean {
        val h = host?.lowercase()?.trimEnd('.') ?: return false
        return h == UPSTREAM_DOMAIN || h.endsWith(".$UPSTREAM_DOMAIN")
    }

    private fun parse(serverUrl: String?): URI? {
        val trimmed = serverUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty()) return null
        return uri
    }
}
