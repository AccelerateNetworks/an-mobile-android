/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
import java.nio.charset.StandardCharsets

/**
 * Pure policy & message helpers for declining an incoming call with a quick SMS/message reply.
 */
object IncomingCallQuickReplyHelper {
    const val MAX_SLOT_COUNT = 4
    const val MAX_MESSAGE_LENGTH = 320

    private val NON_REPLYABLE_USERNAMES = setOf(
        "anonymous",
        "unknown",
        "restricted",
        "private",
        "unavailable",
        "withheld",
        "blocked",
        "payphone",
        "hidden",
        "asterisk",
        "noparty",
        "nocallerid",
        "no_caller_id"
    )

    private val NON_REPLYABLE_SHORT_NUMBERS = setOf(
        "911",
        "933",
        "988",
        "112",
        "999",
        "000",
        "211",
        "311",
        "411",
        "511",
        "611",
        "711",
        "811"
    )

    private val WHITESPACE_RUN = Regex("[\\r\\n\\t]+")
    private val DIALABLE_PUNCTUATION = Regex("[+\\-()\\s.]")

    /**
     * Returns true when the incoming call has a valid, replyable remote peer and messaging is allowed.
     * Pass `Address.username` and `Address.domain` directly rather than serialized URIs.
     */
    fun isReplyableRemotePeer(
        rawUsername: String?,
        rawDomain: String?,
        isConference: Boolean,
        isChatDisabled: Boolean,
        accountDomain: String? = null,
        isEncryptionMandatory: Boolean = false,
        isCallIncoming: Boolean = true
    ): Boolean {
        if (!isCallIncoming || isConference || isChatDisabled) return false
        val decodedUser = decodePercentSafe(rawUsername)
            ?.substringBefore(';')
            ?.trim()
            .orEmpty()
        if (decodedUser.isEmpty()) return false
        if (decodedUser.startsWith("*") || decodedUser.startsWith("#")) return false

        val lowerNoSpaces = decodedUser.lowercase().replace(" ", "")
        if (lowerNoSpaces in NON_REPLYABLE_USERNAMES) return false

        val strippedDialable = decodedUser.replace(DIALABLE_PUNCTUATION, "")
        if (strippedDialable.isNotEmpty() && strippedDialable.all { it.isDigit() }) {
            if (strippedDialable.all { it == '0' }) return false
            if (strippedDialable.length < 3) return false
            if (strippedDialable in NON_REPLYABLE_SHORT_NUMBERS) return false
        }

        val remoteDomain = rawDomain?.substringBefore(':')?.trim()
        if (isEncryptionMandatory &&
            !remoteDomain.isNullOrBlank() &&
            !accountDomain.isNullOrBlank() &&
            !remoteDomain.equals(accountDomain.trim(), ignoreCase = true)
        ) {
            return false
        }

        return true
    }

    /**
     * Builds a stable non-empty identifier for targeting a specific incoming call instance.
     */
    fun callTargetKey(callId: String?, fallbackIdentity: Int): String {
        val trimmed = callId?.trim().orEmpty()
        return trimmed.ifEmpty { "instance:$fallbackIdentity" }
    }

    /**
     * Cleans user/configured quick-reply text for SMS delivery, or returns null when blank.
     * Truncation avoids splitting UTF-16 surrogate pairs (e.g. emojis).
     */
    fun sanitizeMessage(raw: String?): String? {
        if (raw == null) return null
        val collapsed = raw.replace(WHITESPACE_RUN, " ").trim()
        if (collapsed.isEmpty()) return null
        if (collapsed.length <= MAX_MESSAGE_LENGTH) return collapsed

        var end = MAX_MESSAGE_LENGTH
        if (end > 0 && Character.isHighSurrogate(collapsed[end - 1])) {
            end -= 1
        }
        return collapsed.substring(0, end).trimEnd().ifEmpty { null }
    }

    /**
     * Resolves the ordered, non-empty list of quick replies shown on the incoming call sheet.
     * Falls back to [defaults] when uncustomized or when all custom slots were cleared.
     */
    fun resolveQuickReplies(
        configuredSlots: List<String?>,
        defaults: List<String>,
        isCustomized: Boolean
    ): List<String> {
        val cleanDefaults = deduplicatePreservingOrder(defaults.mapNotNull(::sanitizeMessage))
            .take(MAX_SLOT_COUNT)
        if (!isCustomized) {
            return cleanDefaults
        }
        val cleanCustom = deduplicatePreservingOrder(
            configuredSlots.take(MAX_SLOT_COUNT).mapNotNull(::sanitizeMessage)
        )
        return cleanCustom.ifEmpty { cleanDefaults }
    }

    /**
     * Normalizes user-edited quick-reply slots for persistence.
     * Returns `(isCustomized, slotsOfLengthMaxSlotCount)`. Clearing all fields resets to defaults.
     */
    fun normalizeForStorage(inputs: List<String?>): Pair<Boolean, List<String>> {
        val normalized = (0 until MAX_SLOT_COUNT).map { idx ->
            sanitizeMessage(inputs.getOrNull(idx)).orEmpty()
        }
        val hasAny = normalized.any { it.isNotEmpty() }
        return Pair(hasAny, normalized)
    }

    private fun decodePercentSafe(value: String?): String? {
        if (value == null) return null
        if (!value.contains('%')) return value
        return try {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            value
        }
    }

    private fun deduplicatePreservingOrder(items: List<String>): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>(items.size)
        for (item in items) {
            if (seen.add(item.lowercase())) {
                result.add(item)
            }
        }
        return result
    }
}
