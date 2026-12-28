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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.linphone.core.VoicemailCountPolicy.Action

class VoicemailCountTest {
    private val me = "sip:101@example.org"

    @Test
    fun `a count survives the config round trip`() {
        val count = VoicemailCount(waiting = true, newCount = 2, oldCount = 1)
        assertEquals(me to count, VoicemailCount.decode(count.encode(me)))
    }

    @Test
    fun `missing counts and no waiting messages survive the round trip`() {
        val count = VoicemailCount(waiting = false, newCount = null, oldCount = null)
        assertEquals("0;-;-;$me", count.encode(me))
        assertEquals(me to count, VoicemailCount.decode(count.encode(me)))
    }

    @Test
    fun `an identity with semicolons is kept whole`() {
        val identity = "sip:101@example.org;transport=tcp"
        val count = VoicemailCount(waiting = true, newCount = 3, oldCount = 0)
        assertEquals(identity to count, VoicemailCount.decode(count.encode(identity)))
    }

    @Test
    fun `an empty or damaged cache is ignored`() {
        assertNull(VoicemailCount.decode(null))
        assertNull(VoicemailCount.decode(""))
        assertNull(VoicemailCount.decode("1;2;1"))
        assertNull(VoicemailCount.decode("yes;2;1;$me"))
        assertNull(VoicemailCount.decode("1;two;1;$me"))
        assertNull(VoicemailCount.decode("1;-3;1;$me"))
        assertNull(VoicemailCount.decode("1;2;1;"))
    }

    private fun decide(
        foreground: Boolean = true,
        coreOn: Boolean = true,
        accountIdentity: String? = me,
        accountRegistered: Boolean = true,
        sdkMwiConfigured: Boolean = false,
        subscribedIdentity: String? = null,
        reconnected: Boolean = false
    ) = VoicemailCountPolicy.decide(
        foreground,
        coreOn,
        accountIdentity,
        accountRegistered,
        sdkMwiConfigured,
        subscribedIdentity,
        reconnected
    )

    @Test
    fun `subscribes when the UI is in the foreground and the account is registered`() {
        assertEquals(Action.SUBSCRIBE, decide())
    }

    @Test
    fun `a push wake with no UI never subscribes`() {
        assertEquals(Action.NONE, decide(foreground = false))
        assertEquals(Action.NONE, decide(foreground = false, reconnected = true))
    }

    @Test
    fun `waits for the Core and the registration`() {
        assertEquals(Action.NONE, decide(coreOn = false))
        assertEquals(Action.NONE, decide(accountRegistered = false))
        assertEquals(Action.NONE, decide(accountIdentity = null))
    }

    @Test
    fun `going to the background ends the subscription`() {
        assertEquals(Action.UNSUBSCRIBE, decide(foreground = false, subscribedIdentity = me))
    }

    @Test
    fun `keeps the subscription while registered or while the connection is down`() {
        assertEquals(Action.NONE, decide(subscribedIdentity = me))
        assertEquals(Action.NONE, decide(subscribedIdentity = me, accountRegistered = false))
    }

    @Test
    fun `starts over after registering again on a new connection`() {
        assertEquals(Action.RESUBSCRIBE, decide(subscribedIdentity = me, reconnected = true))
    }

    @Test
    fun `follows a change of default account`() {
        val other = "sip:102@example.org"
        assertEquals(Action.RESUBSCRIBE, decide(subscribedIdentity = other))
        assertEquals(Action.UNSUBSCRIBE, decide(subscribedIdentity = other, accountRegistered = false))
        assertEquals(Action.UNSUBSCRIBE, decide(accountIdentity = null, subscribedIdentity = other))
    }

    @Test
    fun `leaves it to the SDK when an MWI server is set on the account`() {
        assertEquals(Action.NONE, decide(sdkMwiConfigured = true))
        assertEquals(Action.UNSUBSCRIBE, decide(sdkMwiConfigured = true, subscribedIdentity = me))
    }
}
