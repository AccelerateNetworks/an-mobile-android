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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoNotDisturbPolicyTest {
    @Test
    fun `incoming calls ring when Do Not Disturb is off`() {
        assertEquals(
            DoNotDisturbPolicy.IncomingCallAction.RING,
            DoNotDisturbPolicy.incomingCallAction(doNotDisturb = false, isIncomingRingingState = true)
        )
    }

    @Test
    fun `incoming calls decline as Busy when Do Not Disturb is on`() {
        assertEquals(
            DoNotDisturbPolicy.IncomingCallAction.DECLINE_BUSY,
            DoNotDisturbPolicy.incomingCallAction(doNotDisturb = true, isIncomingRingingState = true)
        )
    }

    @Test
    fun `active and held calls are untouched when Do Not Disturb is on`() {
        assertEquals(
            DoNotDisturbPolicy.IncomingCallAction.RING,
            DoNotDisturbPolicy.incomingCallAction(doNotDisturb = true, isIncomingRingingState = false)
        )
        assertFalse(DoNotDisturbPolicy.affectsExistingCall())
    }

    @Test
    fun `Do Not Disturb overrides auto-answer`() {
        assertFalse(DoNotDisturbPolicy.shouldAutoAnswer(doNotDisturb = true, autoAnswerEnabled = true))
        assertTrue(DoNotDisturbPolicy.shouldAutoAnswer(doNotDisturb = false, autoAnswerEnabled = true))
        assertFalse(DoNotDisturbPolicy.shouldAutoAnswer(doNotDisturb = false, autoAnswerEnabled = false))
    }

    @Test
    fun `messages arrive silently when Do Not Disturb is on`() {
        assertFalse(DoNotDisturbPolicy.playsMessageSound(doNotDisturb = true))
        assertTrue(DoNotDisturbPolicy.playsMessageSound(doNotDisturb = false))
    }
}
