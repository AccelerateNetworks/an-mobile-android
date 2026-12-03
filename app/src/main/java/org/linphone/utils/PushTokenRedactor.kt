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
 * Shortens push tokens (the pn-prid URI parameter of REGISTER Contact headers) before log lines
 * reach logcat or Crashlytics (an-mobile-ios#39, same on Android: liblinphone logs whole SIP
 * messages). Keeps the first 8 characters so a malformed or stale binding is still recognisable.
 * The log file used by "Send logs" is written by liblinphone and is not affected.
 *
 * Pure Kotlin so it can be unit tested on the JVM.
 */
object PushTokenRedactor {
    private const val KEPT_CHARACTERS = 8

    // RFC 8599 pn-prid value: up to the next URI parameter / header delimiter
    private val PN_PRID = Regex("(pn-prid=)([^;>\\s\"',]+)", RegexOption.IGNORE_CASE)

    fun redact(message: String): String {
        if (!message.contains("pn-prid", ignoreCase = true)) return message
        return PN_PRID.replace(message) { match ->
            val value = match.groupValues[2]
            if (value.length <= KEPT_CHARACTERS) {
                match.value
            } else {
                match.groupValues[1] + value.take(KEPT_CHARACTERS) + "..."
            }
        }
    }
}
