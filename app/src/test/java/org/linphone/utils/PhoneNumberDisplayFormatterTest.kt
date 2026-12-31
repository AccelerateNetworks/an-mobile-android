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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The "Tests (input -> shown when hidden)" list of the shared spec sip-address-display.md, SIP URI forms */
class PhoneNumberDisplayFormatterTest {
    private fun shown(input: String) = PhoneNumberDisplayFormatter.formatForDisplay(input)

    @Test
    fun `NANP numbers in SIP URIs show as (NPA) NXX-XXXX without domain or params`() {
        assertEquals("(206) 555-1234", shown("sip:12065551234@acceleratenetworks.sip.callpipe.com"))
        assertEquals("(206) 555-1234", shown("sip:+12065551234@x;user=phone"))
        assertEquals("(206) 555-1234", shown("sip:2065551234@x"))
        assertEquals("(206) 555-1234", shown("sips:+12065551234@x;transport=tls"))
    }

    @Test
    fun `everything that is not NANP shows the user part unchanged`() {
        assertEquals("8675309", shown("sip:8675309@acceleratenetworks.sip.callpipe.com"))
        assertEquals("101", shown("sip:101@x"))
        assertEquals("12345", shown("sip:12345@x"))
        assertEquals("+442079460958", shown("sip:+442079460958@x"))
        assertEquals("erik", shown("sip:erik@x"))
        // NPA starting with 0/1 is not NANP
        assertEquals("11065551234", shown("sip:11065551234@x"))
    }

    @Test
    fun `a name that is the address number shows once, formatted`() {
        // LinphoneUtils.getDisplayName formats a name without letters, subtitleUnderName then drops the duplicate
        assertEquals("(206) 555-1234", shown("+12065551234"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("+12065551234", "sip:12065551234@x"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("(206) 555-1234", "sip:12065551234@x"))
        assertEquals("(206) 555-1234", PhoneNumberDisplayFormatter.subtitleUnderName("Erik", "sip:12065551234@x"))
    }
}
