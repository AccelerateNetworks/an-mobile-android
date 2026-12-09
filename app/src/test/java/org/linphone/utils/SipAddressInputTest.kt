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
    private val own = "pbx.example.com"

    @Test
    fun `digits before the at sign are a phone number`() {
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358", own))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358@pbx.example.com", own))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("sip:4253338358@pbx.example.com", own))
        assertEquals("+14253338358", SipAddressInput.phoneNumberIn("SIP:+1 (425) 333-8358@pbx.example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("sips:1001@pbx.example.com", own))
        assertEquals("14253338358", SipAddressInput.phoneNumberIn("  1-425-333-8358  ", own))
    }

    @Test
    fun `own domain matches ignoring case and port`() {
        assertEquals("1001", SipAddressInput.phoneNumberIn("1001@PBX.Example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("sip:1001@pbx.example.com:5060;transport=tls", own))
    }

    @Test
    fun `extensions on another domain stay sip addresses`() {
        assertNull(SipAddressInput.phoneNumberIn("sip:1001@partner-pbx.example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("1001@partner-pbx.example.com", null))
        assertNull(SipAddressInput.phoneNumberIn("+1234567@partner-pbx.example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("142533383581@partner-pbx.example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("1001", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("1001", null))
    }

    @Test
    fun `phone numbers on another domain still move`() {
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358@otherprovider.com", own))
        assertEquals("14253338358", SipAddressInput.phoneNumberIn("sip:1-425-333-8358@otherprovider.com", own))
        assertEquals("+14253338358", SipAddressInput.phoneNumberIn("+14253338358@otherprovider.com", null))
        assertEquals("+447911123456", SipAddressInput.phoneNumberIn("sip:+44 7911 123456@uk.example.net", own))
    }

    @Test
    fun `real sip usernames stay sip addresses`() {
        assertNull(SipAddressInput.phoneNumberIn("alice@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:alice@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:*9664@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("1001a@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("", own))
    }
}
