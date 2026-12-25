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
import org.junit.Assert.assertNull
import org.junit.Test

class SipAddressInputTest {
    private val own = "pbx.example.com"

    @Test
    fun `digits before the at sign are always a phone number regardless of domain`() {
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358", own))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("4253338358@pbx.example.com", own))
        assertEquals("4253338358", SipAddressInput.phoneNumberIn("sip:4253338358@pbx.example.com", own))
        assertEquals("+14253338358", SipAddressInput.phoneNumberIn("SIP:+1 (425) 333-8358@pbx.example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("sips:1001@pbx.example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("1001@other.example.com", own))
        assertEquals("1001", SipAddressInput.phoneNumberIn("sip:1001@partner-pbx.example.com", own))
        assertEquals("+12068588757", SipAddressInput.phoneNumberIn("+12068588757@pbx.example.com.evil.net", own))
        assertEquals("14253338358", SipAddressInput.phoneNumberIn("  1-425-333-8358  ", own))
        assertEquals("+447911123456", SipAddressInput.phoneNumberIn("sip:+44 7911 123456@uk.example.net", own))
    }

    @Test
    fun `malformed digit strings and non-numeric sip addresses stay untouched`() {
        assertNull(SipAddressInput.phoneNumberIn("24253338358@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("123456789012@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("+1234567@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("+1234567890123456@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("alice@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:alice@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:*9664@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("sip:@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("1001a@example.com", own))
        assertNull(SipAddressInput.phoneNumberIn("", own))
    }

    @Test
    fun `matches shared sip_field_4_1 vectors from numbers json`() {
        val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream("numbers.json")) {
            "Missing shared numbers.json test vectors"
        }.bufferedReader().use { it.readText() }

        val section = raw.substringAfter("\"sip_field_4_1\"")
        val caseRegex = Regex("""\{\s*"input":\s*"([^"]+)",\s*"expected_phone":\s*(null|"([^"]+)")\s*\}""")
        val cases = caseRegex.findAll(section).toList()
        assertEquals("Expected 6 shared sip_field_4_1 vectors", 6, cases.size)

        for (match in cases) {
            val input = match.groupValues[1]
            val expected = if (match.groupValues[2] == "null") null else match.groupValues[3]
            assertEquals("Failed for shared vector: $input", expected, SipAddressInput.phoneNumberIn(input, own))
        }
    }
}
