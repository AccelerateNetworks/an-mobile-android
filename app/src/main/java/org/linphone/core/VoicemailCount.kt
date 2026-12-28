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
package org.linphone.core

/**
 * What the voicemail alert shows for one account, taken from a message-summary NOTIFY: whether messages are
 * waiting, and the new and old counts of its first summary (null when the NOTIFY had no summary line).
 */
data class VoicemailCount(
    val waiting: Boolean,
    val newCount: Int?,
    val oldCount: Int?
) {
    companion object {
        /** Reads what [encode] wrote; null if [value] is empty or not in that format. */
        fun decode(value: String?): Pair<String, VoicemailCount>? {
            val parts = value?.split(";", limit = 4) ?: return null
            if (parts.size != 4) return null
            val waiting = when (parts[0]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            val newCount = parseCount(parts[1]) ?: return null
            val oldCount = parseCount(parts[2]) ?: return null
            val identity = parts[3]
            if (identity.isEmpty()) return null
            return identity to VoicemailCount(waiting, newCount.takeIf { it >= 0 }, oldCount.takeIf { it >= 0 })
        }

        // -1 for "-" (no count), null if it isn't a count at all
        private fun parseCount(value: String): Int? {
            if (value == "-") return -1
            return value.toIntOrNull()?.takeIf { it >= 0 }
        }
    }

    /** One line for the config file, keyed by the account's identity, read back by [decode]. */
    fun encode(identity: String): String {
        return "${if (waiting) 1 else 0};${newCount ?: "-"};${oldCount ?: "-"};$identity"
    }
}

/**
 * When the app holds its own message-summary subscription. The PBX no longer sends a NOTIFY at each REGISTER, so the
 * app asks for the count while the UI is in the foreground, and only then: a push wake (a text or a call with no UI)
 * must not subscribe.
 */
object VoicemailCountPolicy {
    enum class Action {
        NONE,
        SUBSCRIBE,
        UNSUBSCRIBE,
        RESUBSCRIBE
    }

    /**
     * [subscribedIdentity] is the identity of the subscription the app holds now, null if none. [accountIdentity] is
     * the default account's. [sdkMwiConfigured] means that account has an MWI server set, so the SDK subscribes
     * itself. [reconnected] means the account has just registered again after losing its connection, so a
     * subscription made on the old connection is started over.
     */
    fun decide(
        foreground: Boolean,
        coreOn: Boolean,
        accountIdentity: String?,
        accountRegistered: Boolean,
        sdkMwiConfigured: Boolean,
        subscribedIdentity: String?,
        reconnected: Boolean
    ): Action {
        val wanted = foreground && coreOn && !accountIdentity.isNullOrEmpty() && !sdkMwiConfigured
        if (!wanted) {
            return if (subscribedIdentity != null) Action.UNSUBSCRIBE else Action.NONE
        }
        if (subscribedIdentity != null && subscribedIdentity != accountIdentity) {
            return if (accountRegistered) Action.RESUBSCRIBE else Action.UNSUBSCRIBE
        }
        // Not registered (yet, or the connection is lost): keep what there is, the next registration decides
        if (!accountRegistered) return Action.NONE
        if (subscribedIdentity == null) return Action.SUBSCRIBE
        return if (reconnected) Action.RESUBSCRIBE else Action.NONE
    }
}
