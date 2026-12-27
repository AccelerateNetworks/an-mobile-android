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
import java.text.Normalizer

/**
 * Reads the phone numbers in what someone typed, pasted or opened as a link to start a conversation (shared spec
 * phone-number-entry.md, the same rules as Web Texting and iOS): "call me at 206-555-1234 thanks!", "+1 (206)
 * 555-1234", tel:, sms:, smsto:, mms:, mmsto:, callto:, and sip:/sips: with a number as user. US and Canada numbers come
 * back in the PBX form 1NXXNXXXXXX. Extensions, short codes and SIP usernames are not this parser's business
 * ([Result.NotANumber]): they keep today's handling.
 *
 * Pure Kotlin on purpose so it can be unit tested without a Core.
 */
object PhoneEntry {
    sealed class Result {
        /** One or more numbers (several: one group), in PBX form, without duplicates; [body] from an sms: link. */
        data class Numbers(val numbers: List<String>, val body: String? = null) : Result()

        /** Looks like a phone number but can't be texted: say why, never use it as an address. */
        data class Reject(val reason: Reason) : Result()

        /** No phone number here: an extension, a short code, a SIP username or a name, handled as before. */
        object NotANumber : Result()
    }

    enum class Reason {
        /** 7 digits: "Add the area code". */
        AREA_CODE,

        /** Another country (+44..., 011...): "Texting reaches US and Canada numbers only". */
        US_CANADA_ONLY,

        /** Not a valid US or Canada number (area code or exchange starting with 0 or 1, wrong length). */
        INVALID
    }

    private val NANP_11 = Regex("^1[2-9]\\d{2}[2-9]\\d{6}$")
    private val URI = Regex("^(tel|sms|smsto|mms|mmsto|callto|sip|sips):(.*)$", RegexOption.IGNORE_CASE)

    // Zero-width and direction marks pasted along with numbers (U+200B-U+200F, U+202A-U+202E, U+2066-U+2069, U+FEFF)
    private val INVISIBLE = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
    private val DASHES = Regex("[\\u2010-\\u2015\\u2212]")
    private val SPACES = Regex("[\\u00A0\\u2000-\\u200A\\u202F\\u205F\\u3000]")
    private const val SEPARATORS = " .-/()"

    fun parse(input: String): Result {
        val text = clean(input).trim()
        if (text.isEmpty()) return Result.NotANumber
        val uri = URI.matchEntire(text)
        if (uri != null) return parseUri(uri.groupValues[1].lowercase(), uri.groupValues[2])
        return parseText(text)
    }

    /** An sms:, smsto:, mms: or mmsto: link: what each recipient reads as, and the message body. */
    data class SmsLink(val numbers: List<String>, val others: List<String>, val reject: Reason?, val body: String?)

    /**
     * Reads an sms:, smsto:, mms: or mmsto: link, null for any other text. Each recipient goes through [parse]: US
     * and Canada numbers in [SmsLink.numbers] (1NXXNXXXXXX), extensions and short codes as written in
     * [SmsLink.others], and the reason of the first recipient that can't be texted in [SmsLink.reject].
     */
    fun smsLink(input: String): SmsLink? {
        val uri = URI.matchEntire(clean(input).trim()) ?: return null
        val scheme = uri.groupValues[1].lowercase()
        if (scheme != "sms" && scheme != "smsto" && scheme != "mms" && scheme != "mmsto") return null
        val rest = uri.groupValues[2]
        val recipients = rest.substringBefore('?').removePrefix("//").split(',')
            .map { decode(it.substringBefore(';')).trim() }
            .filter { it.isNotEmpty() }
        val numbers = arrayListOf<String>()
        val others = arrayListOf<String>()
        var reject: Reason? = null
        for (recipient in recipients) {
            when (val result = parse(recipient)) {
                is Result.Numbers -> result.numbers.filterNot { it in numbers }.forEach { numbers.add(it) }
                is Result.Reject -> if (reject == null) reject = result.reason
                Result.NotANumber -> if (SHORT.matches(recipient)) others.add(recipient)
            }
        }
        return SmsLink(numbers, others, reject, bodyOf(rest.substringAfter('?', "")))
    }

    // an extension, a short code or a SIP username given as a link recipient
    private val SHORT = Regex("^[A-Za-z0-9._-]{1,32}$")

    /** A text that is one US or Canada number and nothing else ("+1 206-209-8768"), as 1NXXNXXXXXX; else null. */
    fun bareNumber(input: String): String? {
        val text = clean(input).trim()
        if (text.isEmpty() || !text.all { it.isDigit() || it in "+-.() " }) return null
        return (parse(text) as? Result.Numbers)?.numbers?.singleOrNull()
    }

    /**
     * A SIP username that is a phone number reached by text (12065551234, +12065551234), not an extension: nobody
     * there sees typing or read receipts.
     */
    fun isPhoneNumberUser(username: String?): Boolean = username != null && PHONE_USER.matches(username)

    private val PHONE_USER = Regex("^\\+?\\d{10,15}$")

    /** Unicode clean-up: full-width digits and plus to ASCII, invisible marks dropped, dashes and spaces unified. */
    fun clean(input: String): String {
        val nfkc = Normalizer.normalize(input, Normalizer.Form.NFKC)
        return SPACES.replace(DASHES.replace(INVISIBLE.replace(nfkc, ""), "-"), " ")
    }

    private fun parseUri(scheme: String, rest: String): Result {
        if (scheme == "sip" || scheme == "sips") {
            val user = decode(rest.substringBefore('@').substringBefore(';'))
            // a SIP address whose user isn't a number (an extension, a name) is not ours
            if (user.any { it.isLetter() } || user.count { it.isDigit() } < 7) return Result.NotANumber
            return classify(listOf(candidate(user)))
        }
        val recipients = rest.substringBefore('?').removePrefix("//")
        val query = rest.substringAfter('?', "")
        val body = if (scheme == "tel" || scheme == "callto") null else bodyOf(query)
        // tel: and callto: name one number (a "," there is a pause before an extension); sms: and mms: may list several
        val parts = if (scheme == "tel" || scheme == "callto") {
            listOf(recipients.substringBefore(','))
        } else {
            recipients.split(',')
        }
        val numbers = parts.map { decode(it.substringBefore(';')).trim() }.filter { it.isNotEmpty() }
        if (numbers.isEmpty()) return Result.NotANumber
        return when (val result = classify(numbers.map { candidate(it) })) {
            is Result.Numbers -> result.copy(body = body)
            else -> result
        }
    }

    private fun bodyOf(query: String): String? {
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=')
            if (name.equals("body", ignoreCase = true)) {
                return decode(pair.substringAfter('=', "")).takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun decode(value: String): String = runCatching {
        // "+" is a plus sign in these links (+1206...), not a space as in a form
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(value)

    private data class Candidate(val digits: String, val plus: Boolean)

    private fun candidate(text: String): Candidate {
        val trimmed = text.trim()
        return Candidate(trimmed.filter { it.isDigit() }, trimmed.startsWith("+"))
    }

    // a web link: the digits in it (a page id, a date) are not phone numbers
    private val WEB_LINK = Regex("\\b(?:https?|ftp)://\\S+", RegexOption.IGNORE_CASE)

    /**
     * Runs of digits joined by space . - / ( ), with an optional leading "+" (one space allowed after it). Digits
     * inside a web link are left out.
     */
    private fun parseText(input: String): Result {
        val text = WEB_LINK.replace(input, " ")
        val candidates = arrayListOf<Candidate>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val plusStart = c == '+' && nextDigitOrParen(text, i + 1, allowSpace = true)
            val parenStart = c == '(' && i + 1 < text.length && text[i + 1].isDigit()
            if (!c.isDigit() && !plusStart && !parenStart) {
                i++
                continue
            }
            val digits = StringBuilder()
            var j = i
            if (plusStart) {
                j++
                if (j < text.length && text[j] == ' ') j++
            }
            while (j < text.length) {
                val ch = text[j]
                if (ch.isDigit()) {
                    digits.append(ch)
                    j++
                    continue
                }
                if (ch !in SEPARATORS) break
                // a run of separators continues the number only if a digit follows it
                var k = j
                while (k < text.length && text[k] in SEPARATORS && k - j < 3) k++
                if (k >= text.length || !text[k].isDigit()) break
                // two numbers side by side: a space after a complete number ends it
                if (text.substring(j, k).isBlank() && complete(digits, plusStart)) break
                j = k
            }
            candidates.add(Candidate(digits.toString(), plusStart))
            i = maxOf(j, i + 1)
        }
        val longEnough = candidates.filter { it.digits.length >= 7 }
        if (longEnough.isEmpty()) return Result.NotANumber
        return classify(longEnough)
    }

    private fun nextDigitOrParen(text: String, from: Int, allowSpace: Boolean): Boolean {
        var k = from
        if (allowSpace && k < text.length && text[k] == ' ') k++
        return k < text.length && (text[k].isDigit() || text[k] == '(')
    }

    private fun complete(digits: CharSequence, plus: Boolean): Boolean = when {
        digits.length == 11 && digits[0] == '1' -> true
        !plus && digits.length == 10 && digits[0] != '1' -> true
        else -> false
    }

    /** Numbers if any candidate is a valid US/Canada number, else the first candidate's reason. */
    private fun classify(candidates: List<Candidate>): Result {
        val numbers = LinkedHashSet<String>()
        var reason: Reason? = null
        for (candidate in candidates) {
            when (val outcome = normalize(candidate)) {
                is String -> numbers.add(outcome)
                is Reason -> if (reason == null) reason = outcome
            }
        }
        if (numbers.isNotEmpty()) return Result.Numbers(numbers.toList())
        return reason?.let { Result.Reject(it) } ?: Result.NotANumber
    }

    /** The PBX form 1NXXNXXXXXX, or why not. */
    private fun normalize(candidate: Candidate): Any {
        val digits = candidate.digits
        val eleven = when {
            candidate.plus && digits.startsWith("1") && digits.length == 11 -> digits
            candidate.plus -> return Reason.US_CANADA_ONLY
            digits.startsWith("011") && digits.length > 10 -> return Reason.US_CANADA_ONLY
            digits.length == 7 -> return Reason.AREA_CODE
            digits.length == 10 -> "1$digits"
            digits.length == 11 && digits.startsWith("1") -> digits
            else -> return Reason.INVALID
        }
        return if (NANP_11.matches(eleven)) eleven else Reason.INVALID
    }

    /** (206) 555-1234 for a PBX-form number, null for anything else. */
    fun display(pbxNumber: String): String? {
        if (!NANP_11.matches(pbxNumber)) return null
        return "(${pbxNumber.substring(1, 4)}) ${pbxNumber.substring(4, 7)}-${pbxNumber.substring(7)}"
    }
}
