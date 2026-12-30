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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.AudioDevice
import org.linphone.core.Call

class OutgoingAudioRoutePolicyTest {
    @After
    fun tearDown() {
        OutgoingAudioRoutePolicy.clear()
    }

    @Test
    fun `speaker button works in every outgoing state before the answer`() {
        assertTrue(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.OutgoingInit))
        assertTrue(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.OutgoingProgress))
        assertTrue(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.OutgoingRinging))
        // 183 Session Progress with SDP: carrier ringback, announcements, IVRs
        assertTrue(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.OutgoingEarlyMedia))
    }

    @Test
    fun `outgoing screen button is off once the call left the outgoing states`() {
        assertFalse(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.Connected))
        assertFalse(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.End))
        assertFalse(OutgoingAudioRoutePolicy.canChangeOutputDevice(Call.State.IncomingReceived))
        assertFalse(OutgoingAudioRoutePolicy.canChangeOutputDevice(null))
    }

    @Test
    fun `automatic bluetooth routing never overrides the user's pick`() {
        assertTrue(OutgoingAudioRoutePolicy.shouldAutoRoute(true, null))
        assertFalse(OutgoingAudioRoutePolicy.shouldAutoRoute(true, AudioDevice.Type.Speaker))
        assertFalse(OutgoingAudioRoutePolicy.shouldAutoRoute(true, AudioDevice.Type.Earpiece))
        assertFalse(OutgoingAudioRoutePolicy.shouldAutoRoute(false, null))
    }

    @Test
    fun `choice is applied again when ringing or early media starts`() {
        assertTrue(OutgoingAudioRoutePolicy.shouldReapplyChoice(Call.State.OutgoingRinging, AudioDevice.Type.Speaker))
        assertTrue(OutgoingAudioRoutePolicy.shouldReapplyChoice(Call.State.OutgoingEarlyMedia, AudioDevice.Type.Speaker))
        assertFalse(OutgoingAudioRoutePolicy.shouldReapplyChoice(Call.State.OutgoingRinging, null))
        assertFalse(OutgoingAudioRoutePolicy.shouldReapplyChoice(Call.State.Connected, AudioDevice.Type.Speaker))
    }

    @Test
    fun `proximity sensor stays off when the outgoing call plays on speaker`() {
        assertTrue(OutgoingAudioRoutePolicy.proximitySensorWhileOutgoing(false, null))
        assertTrue(OutgoingAudioRoutePolicy.proximitySensorWhileOutgoing(false, AudioDevice.Type.Earpiece))
        assertFalse(OutgoingAudioRoutePolicy.proximitySensorWhileOutgoing(false, AudioDevice.Type.Speaker))
        assertFalse(OutgoingAudioRoutePolicy.proximitySensorWhileOutgoing(false, AudioDevice.Type.Bluetooth))
        assertFalse(OutgoingAudioRoutePolicy.proximitySensorWhileOutgoing(true, AudioDevice.Type.Earpiece))
    }

    @Test
    fun `choice is kept per call until forgotten`() {
        OutgoingAudioRoutePolicy.rememberChoice("call-a", AudioDevice.Type.Speaker)
        OutgoingAudioRoutePolicy.rememberChoice("call-b", AudioDevice.Type.Earpiece)
        assertEquals(AudioDevice.Type.Speaker, OutgoingAudioRoutePolicy.choice("call-a"))
        assertEquals(AudioDevice.Type.Earpiece, OutgoingAudioRoutePolicy.choice("call-b"))

        OutgoingAudioRoutePolicy.rememberChoice("call-a", AudioDevice.Type.Earpiece)
        assertEquals(AudioDevice.Type.Earpiece, OutgoingAudioRoutePolicy.choice("call-a"))

        OutgoingAudioRoutePolicy.forget("call-a")
        assertNull(OutgoingAudioRoutePolicy.choice("call-a"))
        assertEquals(AudioDevice.Type.Earpiece, OutgoingAudioRoutePolicy.choice("call-b"))
    }

    @Test
    fun `a pick made before the call has a Call-ID moves to that call`() {
        // OutgoingInit: the SDK sets the Call-ID only at OutgoingProgress
        OutgoingAudioRoutePolicy.rememberChoice(null, AudioDevice.Type.Speaker)
        assertEquals(AudioDevice.Type.Speaker, OutgoingAudioRoutePolicy.choice(""))
        assertEquals(AudioDevice.Type.Speaker, OutgoingAudioRoutePolicy.choice("call-a"))
        // adopted once: another call does not inherit it
        assertNull(OutgoingAudioRoutePolicy.choice("call-b"))
        assertEquals(AudioDevice.Type.Speaker, OutgoingAudioRoutePolicy.choice("call-a"))
    }

    @Test
    fun `a pending pick is dropped when the call ends`() {
        OutgoingAudioRoutePolicy.rememberChoice("", AudioDevice.Type.Speaker)
        OutgoingAudioRoutePolicy.forget("")
        assertNull(OutgoingAudioRoutePolicy.choice("call-a"))
    }
}
