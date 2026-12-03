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

import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.util.Locale

/**
 * Canonical forms of phone numbers (an-mobile-android#46, paired with iOS #66 / PR #67).
 *
 * (425) 333-8358, 1-425-333-8358 and +1 425 333 8358 used to become three different SIP peers,
 * so one person got three conversations, and replies to inbound texts (which arrive as
 * 14253338358) split from their thread. Numbers are parsed with libphonenumber in the account's
 * country; anything libphonenumber doesn't consider valid there is left exactly as typed rather
 * than trimmed to fit (see #49).
 *
 * Pure Kotlin + libphonenumber so it can be unit tested on the JVM.
 */
object PhoneNumberCanonicalizer {
    private const val DEFAULT_REGION = "US"

    private val util: PhoneNumberUtil by lazy { PhoneNumberUtil.getInstance() }

    /**
     * Region (ISO 3166 alpha-2) to parse national numbers in. Accounts may carry a 2-letter code,
     * the 3-letter "USA" older builds stored, or only a calling code.
     */
    fun regionFor(isoCountryCode: String?, countryCallingCode: String?): String {
        val iso = isoCountryCode?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (iso.length == 2 && util.getCountryCodeForRegion(iso) != 0) return iso
        if (iso == "USA") return DEFAULT_REGION

        val code = countryCallingCode?.trim()?.removePrefix("+").orEmpty()
        if (code.isEmpty() || code == "1") return DEFAULT_REGION
        val region = code.toIntOrNull()?.let { util.getRegionCodeForCountryCode(it) }
        return if (region == null || region == PhoneNumberUtil.REGION_CODE_FOR_NON_GEO_ENTITY || region == "ZZ") {
            DEFAULT_REGION
        } else {
            region
        }
    }

    /** E.164 form (+14253338358) of a valid number, or null for anything else (codes, URIs, invalid numbers). */
    fun toE164(number: String, region: String): String? {
        val dialable = DialPrefixPolicy.dialableDigits(number) ?: return null
        return try {
            val parsed = util.parse(dialable, region)
            if (util.isValidNumber(parsed)) {
                util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164)
            } else {
                null
            }
        } catch (e: NumberParseException) {
            null
        }
    }

    /**
     * Other spellings the same number may be stored or received under: E.164 (+14253338358), E.164
     * without the plus (14253338358, how AN delivers texts) and the national number (4253338358).
     * Excludes [number] itself; empty if it isn't a valid number in [region].
     */
    fun lookupVariants(number: String, region: String): List<String> {
        val e164 = toE164(number, region) ?: return emptyList()
        val parsed = try {
            util.parse(e164, region)
        } catch (e: NumberParseException) {
            return emptyList()
        }
        val variants = linkedSetOf(e164, e164.substring(1), parsed.nationalNumber.toString())
        variants.remove(number)
        return variants.toList()
    }

    /**
     * Username for a 1-on-1 conversation peer. AN's messaging service delivers inbound texts from,
     * and keys server threads on, a NANP number's E.164 form without the plus (14253338358), so
     * outgoing conversations must use the same form or they split. Other countries' numbers, and
     * anything that isn't a valid number, return null: use the address unchanged.
     */
    fun chatPeerUsername(username: String, region: String): String? {
        val e164 = toE164(username, region) ?: return null
        return if (e164.startsWith("+1")) e164.substring(1) else null
    }
}
