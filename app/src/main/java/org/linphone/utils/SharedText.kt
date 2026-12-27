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

import java.net.URLDecoder

/**
 * Text or a link shared to the app from another app: what goes in the New conversation search, and what goes in the
 * message field once the user has picked the conversation. When the share is one sms: link, that is its body if it
 * has one; it is nothing for a bare tel: or sms: link, and the whole shared text otherwise (links included). Nothing
 * is sent.
 * Pure Kotlin so it can be unit tested.
 */
object SharedText {
    /** The longest text put in the search. */
    const val MAX_SEARCH_LENGTH = 300

    private const val MAX_INPUT_LENGTH = 4000

    data class Compose(val search: String, val body: String? = null)

    private val MESSAGE_LINK = Regex("\\b(?:sms|smsto|mms|mmsto):\\S+", RegexOption.IGNORE_CASE)
    private val LINK_ONLY = Regex("^(tel|callto|sms|smsto|mms|mmsto):(\\S+)$", RegexOption.IGNORE_CASE)
    private val WEB_LINK = Regex("\\b(?:https?|ftp)://\\S+", RegexOption.IGNORE_CASE)

    fun compose(raw: String): Compose {
        var text = raw.take(MAX_INPUT_LENGTH)
        val trimmed = raw.trim()
        // a share that is one tel: or sms: link gives the message its body, if it has one; any other share, even one
        // with such a link inside, is the message itself
        val linkOnly = LINK_ONLY.matchEntire(trimmed) != null
        var body: String? = null
        // sms:+12065551234?body=..., sms:12065551234&body=...: the body is not where numbers are looked for
        for (match in MESSAGE_LINK.findAll(text).toList().asReversed()) {
            val link = match.value
            val split = link.indexOfFirst { it == '?' || it == '&' }
            if (split < 0) continue
            for (pair in link.substring(split + 1).split('&')) {
                if (!pair.startsWith("body=", ignoreCase = true)) continue
                val decoded = decode(pair.substring(5)).trim()
                if (body == null && decoded.isNotEmpty()) body = decoded
            }
            text = text.replaceRange(match.range, link.substring(0, split))
        }
        val message = if (linkOnly) body else trimmed.ifEmpty { null }
        // digits in a web link (a page id, a date) are not phone numbers
        val withoutLinks = WEB_LINK.replace(text, " ")
        val parsed = PhoneEntry.parse(withoutLinks)
        if (parsed is PhoneEntry.Result.Numbers) {
            return Compose(parsed.numbers.map { PhoneEntry.display(it) ?: it }.joinToString(", "), message)
        }
        // one tel: or sms: link to an extension or a short code: the search takes what it is sent to
        val link = LINK_ONLY.matchEntire(text.trim())
        if (link != null) {
            val recipients = link.groupValues[2].substringBefore('?').removePrefix("//").split(',')
                .map { decode(it.substringBefore(';')).trim() }
                .filter { it.isNotEmpty() }
            if (recipients.isNotEmpty()) return Compose(recipients.joinToString(", ").take(MAX_SEARCH_LENGTH), message)
        }
        val flat = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        return Compose(flat.take(MAX_SEARCH_LENGTH), message)
    }

    private fun decode(value: String): String = runCatching {
        // "+" is a plus sign in these links, not a space as in a form
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(value)
}
