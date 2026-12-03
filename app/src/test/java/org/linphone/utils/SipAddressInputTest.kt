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

class SipAddressInputTest {
    @Test
    fun `digits before the at sign are a phone number`() {
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358"))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358@pbx.example.com"))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("sip:4253338358@pbx.example.com"))
        assertEquals("+14253338358", SipAddressInput.phoneNumberIn("SIP:+1 (425) 333-8358@pbx.example.com"))
        assertEquals("1001", SipAddressInput.phoneNumberIn("sips:1001@pbx.example.com"))
        assertEquals("14253338358", SipAddressInput.phoneNumberIn("  1-425-333-8358  "))
    }

    @Test
    fun `real sip usernames stay sip addresses`() {
        assertNull(SipAddressInput.phoneNumberIn("alice@example.com"))
        assertNull(SipAddressInput.phoneNumberIn("sip:alice@example.com"))
        assertNull(SipAddressInput.phoneNumberIn("sip:*9664@example.com"))
        assertNull(SipAddressInput.phoneNumberIn("sip:@example.com"))
        assertNull(SipAddressInput.phoneNumberIn("1001a@example.com"))
        assertNull(SipAddressInput.phoneNumberIn(""))
    }
}
