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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialPrefixPolicyTest {
    private fun us(input: String) = DialPrefixPolicy.shouldApplyPrefix(input, true, "1")

    @Test
    fun `issue 49 examples are dialed as typed`() {
        assertFalse(us("42533383589")) // was +12533383589
        assertFalse(us("447911123456")) // was +17911123456
    }

    @Test
    fun `ten digit national numbers get the prefix`() {
        assertTrue(us("4254997999"))
        assertTrue(us("(425) 499-7999"))
        assertTrue(us("425.499.7999"))
    }

    @Test
    fun `eleven digits only when starting with country code`() {
        assertTrue(us("14254997999"))
        assertTrue(us("1-425-499-7999"))
        assertFalse(us("24254997999"))
    }

    @Test
    fun `already international numbers keep the flag`() {
        assertTrue(us("+447911123456"))
        assertTrue(us("+1 425 499 7999"))
        assertTrue(us("011447911123456"))
    }

    @Test
    fun `short codes, extensions and star codes are never prefixed`() {
        assertFalse(us("*9664"))
        assertFalse(us("1001"))
        assertFalse(us("911"))
        assertFalse(us("411"))
    }

    @Test
    fun `sip uris and usernames are left to liblinphone`() {
        assertFalse(us("sip:1001@example.com"))
        assertFalse(us("alice"))
        assertFalse(us(""))
    }

    @Test
    fun `setting off means never`() {
        assertFalse(DialPrefixPolicy.shouldApplyPrefix("4254997999", false, "1"))
    }

    @Test
    fun `other country codes keep upstream behaviour`() {
        assertTrue(DialPrefixPolicy.shouldApplyPrefix("0612345678", true, "33"))
        assertTrue(DialPrefixPolicy.shouldApplyPrefix("0612345678", true, "+33"))
    }

    @Test
    fun `prefix given with plus sign is understood as NANP`() {
        assertFalse(DialPrefixPolicy.shouldApplyPrefix("42533383589", true, "+1"))
        assertTrue(DialPrefixPolicy.shouldApplyPrefix("4253338358", true, "+1"))
    }

    @Test
    fun `no country code keeps upstream behaviour`() {
        assertTrue(DialPrefixPolicy.shouldApplyPrefix("42533383589", true, null))
    }

    @Test
    fun `dialable digits strips separators only`() {
        assertEquals("+14254997999", DialPrefixPolicy.dialableDigits(" +1 (425) 499-7999 "))
        assertEquals("4254997999", DialPrefixPolicy.dialableDigits("425/499/7999"))
        assertEquals("4254997999", DialPrefixPolicy.dialableDigits("425\t499 7999"))
        assertNull(DialPrefixPolicy.dialableDigits("1-800-XFINITY"))
        assertNull(DialPrefixPolicy.dialableDigits("+"))
        assertNull(DialPrefixPolicy.dialableDigits("++14254997999"))
        assertNull(DialPrefixPolicy.dialableDigits("425#4997999"))
    }
}
