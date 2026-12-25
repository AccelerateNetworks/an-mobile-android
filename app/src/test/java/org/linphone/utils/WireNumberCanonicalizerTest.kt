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

class WireNumberCanonicalizerTest {
    @Test
    fun `matches shared wire canonicalization vectors`() {
        val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream("numbers.json")) {
            "Missing shared numbers.json test vectors"
        }.bufferedReader().use { it.readText() }

        val wireSection = raw.substringAfter("\"wire_canonicalization\"").substringBefore("\"us_display\"")
        val caseRegex = Regex("""\{\s*"input":\s*"([^"]+)",\s*"expected":\s*"([^"]+)"[^}]*\}""")
        val cases = caseRegex.findAll(wireSection).toList()
        assertEquals("Expected 27 shared wire vectors", 27, cases.size)

        for (match in cases) {
            val input = match.groupValues[1]
            val expected = match.groupValues[2]
            assertEquals("Failed for input: $input", expected, WireNumberCanonicalizer.canonicalWire(input))
        }
    }

    @Test
    fun `matches shared US display vectors and avoids duplicate caller subtitle`() {
        val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream("numbers.json"))
            .bufferedReader().use { it.readText() }

        val displaySection = raw.substringAfter("\"us_display\"").substringBefore("\"sip_field_4_1\"")
        val caseRegex = Regex("""\{\s*"input":\s*"([^"]+)",\s*"expected":\s*"([^"]+)"\s*\}""")
        val cases = caseRegex.findAll(displaySection).toList()
        assertEquals("Expected 8 shared US display vectors", 8, cases.size)

        for (match in cases) {
            val input = match.groupValues[1]
            val expected = match.groupValues[2]
            assertEquals("Display failed for: $input", expected, PhoneNumberDisplayFormatter.formatForDisplay(input))
        }

        assertEquals("(206) 858-8757", PhoneNumberDisplayFormatter.subtitleUnderName("Jane Doe", "sip:12068588757@sip.callpipe.com"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("(206) 858-8757", "12068588757"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("2068588757", "+12068588757"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("", "12068588757"))
        // the number as the name, with the SIP URI production code passes: no second copy below it
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("+12068588757", "sip:+12068588757@sip.callpipe.com"))
        assertNull(PhoneNumberDisplayFormatter.subtitleUnderName("206-858-8757", "sip:12068588757@sip.callpipe.com"))
        assertEquals("(206) 858-8757", PhoneNumberDisplayFormatter.subtitleUnderName("Front Desk", "sip:+12068588757@sip.callpipe.com"))
    }
}
