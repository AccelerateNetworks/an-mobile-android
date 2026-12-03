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

class PhoneNumberCanonicalizerTest {
    @Test
    fun `issue 46 spellings all become one E164 number`() {
        val expected = "+14253338358"
        for (input in listOf("(425) 333-8358", "425-333-8358", "4253338358", "1-425-333-8358", "14253338358", "+1 425 333 8358", "011 1 425 333 8358")) {
            assertEquals(input, expected, PhoneNumberCanonicalizer.toE164(input, "US"))
        }
    }

    @Test
    fun `invalid numbers are not trimmed to fit`() {
        assertNull(PhoneNumberCanonicalizer.toE164("42533383589", "US")) // #49
        assertNull(PhoneNumberCanonicalizer.toE164("447911123456", "US")) // #49, needs + or 011
    }

    @Test
    fun `international numbers keep their country`() {
        assertEquals("+447911123456", PhoneNumberCanonicalizer.toE164("+44 7911 123456", "US"))
        assertEquals("+447911123456", PhoneNumberCanonicalizer.toE164("011447911123456", "US"))
    }

    @Test
    fun `codes, extensions and uris are left alone`() {
        assertNull(PhoneNumberCanonicalizer.toE164("*9664", "US"))
        assertNull(PhoneNumberCanonicalizer.toE164("1001", "US"))
        assertNull(PhoneNumberCanonicalizer.toE164("911", "US"))
        assertNull(PhoneNumberCanonicalizer.toE164("sip:4253338358@example.com", "US"))
        assertNull(PhoneNumberCanonicalizer.toE164("alice", "US"))
    }

    @Test
    fun `chat peers use the eleven digit form for NANP only`() {
        assertEquals("14253338358", PhoneNumberCanonicalizer.chatPeerUsername("(425) 333-8358", "US"))
        assertEquals("14253338358", PhoneNumberCanonicalizer.chatPeerUsername("+14253338358", "US"))
        assertEquals("14253338358", PhoneNumberCanonicalizer.chatPeerUsername("14253338358", "US"))
        assertNull(PhoneNumberCanonicalizer.chatPeerUsername("+447911123456", "US"))
        assertNull(PhoneNumberCanonicalizer.chatPeerUsername("1001", "US"))
    }

    @Test
    fun `region resolution`() {
        assertEquals("US", PhoneNumberCanonicalizer.regionFor("US", "1"))
        assertEquals("US", PhoneNumberCanonicalizer.regionFor("USA", "1"))
        assertEquals("US", PhoneNumberCanonicalizer.regionFor(null, null))
        assertEquals("US", PhoneNumberCanonicalizer.regionFor("", "+1"))
        assertEquals("CA", PhoneNumberCanonicalizer.regionFor("ca", "1"))
        assertEquals("FR", PhoneNumberCanonicalizer.regionFor("FRA", "33"))
        assertEquals("GB", PhoneNumberCanonicalizer.regionFor(null, "44"))
        assertEquals("US", PhoneNumberCanonicalizer.regionFor("XX", "999"))
    }

    @Test
    fun `national numbers parse in the account region`() {
        assertEquals("+33612345678", PhoneNumberCanonicalizer.toE164("06 12 34 56 78", "FR"))
    }

    @Test
    fun `lookup variants cover call, text and contact spellings`() {
        assertEquals(listOf("14253338358", "4253338358"), PhoneNumberCanonicalizer.lookupVariants("+14253338358", "US"))
        assertEquals(listOf("+14253338358", "4253338358"), PhoneNumberCanonicalizer.lookupVariants("14253338358", "US"))
        assertEquals(listOf("+14253338358", "14253338358"), PhoneNumberCanonicalizer.lookupVariants("4253338358", "US"))
        assertEquals(emptyList<String>(), PhoneNumberCanonicalizer.lookupVariants("*9664", "US"))
    }
}
