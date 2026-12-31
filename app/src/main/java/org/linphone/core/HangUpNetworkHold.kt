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
package org.linphone.core

/**
 * Decides how long a transport reset (or telling the Core the network is down) waits for a call that is
 * hanging up.
 *
 * The SDK takes a call out of its calls list when it reaches End, then reports Released once the BYE
 * transaction is over. Telling the Core the network is unreachable in between resets the SIP transports
 * and the BYE is lost, so the PBX keeps the call up. That happens e.g. on Wi-Fi with a VPN app, where
 * Android can make the VPN the default network right at hang-up. While the old network is still up,
 * the BYE can still go out on it: wait until every ending call is Released, at most [maxHoldMs] after it
 * ended. A live call never waits: the reset is what moves it to the new network.
 *
 * Times are SystemClock.elapsedRealtime() values; not thread safe (used on the Core thread).
 */
class HangUpNetworkHold(private val maxHoldMs: Long = MAX_HOLD_MS) {
    companion object {
        // BYE over TCP/TLS is answered well within this; over UDP it covers the first retransmissions
        const val MAX_HOLD_MS = 5000L
    }

    // Call-ID of each call between End (or Error) and Released, with when it ended
    private val ending = HashMap<String, Long>()

    fun onCallEnding(callId: String, now: Long) {
        // No Call-ID means no dialog, so no BYE to wait for
        if (callId.isEmpty()) return
        if (!ending.containsKey(callId)) ending[callId] = now
    }

    /** Returns true if that call was being waited for. */
    fun onCallReleased(callId: String): Boolean {
        return ending.remove(callId) != null
    }

    fun clear() {
        ending.clear()
    }

    /**
     * When a reset or "down" on the network the Core uses now may happen: 0 means at once, otherwise the
     * time to try again.
     */
    fun holdUntil(now: Long, liveCalls: Int, oldNetworkUp: Boolean): Long {
        val iterator = ending.values.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() + maxHoldMs <= now) iterator.remove()
        }
        if (liveCalls > 0 || !oldNetworkUp || ending.isEmpty()) return 0
        return ending.values.maxOf { it } + maxHoldMs
    }
}
