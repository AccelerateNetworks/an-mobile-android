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

import java.util.concurrent.ConcurrentHashMap
import org.linphone.core.AudioDevice
import org.linphone.core.Call

/**
 * Output audio device choice on outgoing calls before they are answered.
 *
 * Our PBXs answer most outgoing calls with 183 Session Progress and SDP, so the call sits in
 * OutgoingEarlyMedia (carrier ringback, announcements, IVRs) until the 200 OK. The user can pick
 * speaker, earpiece or a headset in any of these states, and that choice is kept through
 * Connected/StreamsRunning: the automatic Bluetooth/headset routing does not override it.
 *
 * The SDK keeps a device set before the audio stream exists and uses it when the early-media
 * stream starts. The local ringback (180 without SDP) only follows a device set while ringing,
 * so the choice is applied again when the call enters OutgoingRinging.
 */
object OutgoingAudioRoutePolicy {
    /** States of an outgoing call that is not answered yet, where the speaker button works. */
    fun canChangeOutputDevice(state: Call.State?): Boolean {
        return when (state) {
            Call.State.OutgoingInit,
            Call.State.OutgoingProgress,
            Call.State.OutgoingRinging,
            Call.State.OutgoingEarlyMedia -> true
            else -> false
        }
    }

    /** Automatic Bluetooth/headset routing only runs when the user did not pick a device. */
    fun shouldAutoRoute(routeToBluetoothWhenPossible: Boolean, userChoice: AudioDevice.Type?): Boolean {
        return routeToBluetoothWhenPossible && userChoice == null
    }

    /** The user's choice is applied again when the call enters these states. */
    fun shouldReapplyChoice(state: Call.State?, userChoice: AudioDevice.Type?): Boolean {
        if (userChoice == null) return false
        return state == Call.State.OutgoingRinging || state == Call.State.OutgoingEarlyMedia
    }

    /**
     * Proximity sensor on a not yet answered outgoing call: on unless video is on or the audio is
     * known to play somewhere else than the earpiece (speaker on the table must not blank the screen).
     */
    fun proximitySensorWhileOutgoing(videoEnabled: Boolean, outputType: AudioDevice.Type?): Boolean {
        if (videoEnabled) return false
        return outputType == null || outputType == AudioDevice.Type.Earpiece
    }

    private val choices = ConcurrentHashMap<String, AudioDevice.Type>()

    // A pick made in OutgoingInit, before the SDK gave the call its Call-ID (set at OutgoingProgress).
    // The first lookup with a Call-ID adopts it.
    @Volatile
    private var pendingChoice: AudioDevice.Type? = null

    /** Key of a call in [choices]; empty when the call has no Call-ID yet. */
    fun key(callId: String?): String = callId.orEmpty()

    fun rememberChoice(callId: String?, type: AudioDevice.Type) {
        val k = key(callId)
        if (k.isEmpty()) {
            pendingChoice = type
            return
        }
        pendingChoice = null
        choices[k] = type
    }

    fun choice(callId: String?): AudioDevice.Type? {
        val k = key(callId)
        if (k.isEmpty()) return pendingChoice
        choices[k]?.let { return it }
        val pending = pendingChoice ?: return null
        pendingChoice = null
        choices[k] = pending
        return pending
    }

    fun forget(callId: String?) {
        pendingChoice = null
        val k = key(callId)
        if (k.isEmpty()) return
        choices.remove(k)
    }

    /** For tests. */
    fun clear() {
        choices.clear()
        pendingChoice = null
    }
}
