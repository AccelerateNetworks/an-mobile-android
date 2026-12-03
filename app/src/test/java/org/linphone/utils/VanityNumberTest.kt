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

class VanityNumberTest {
    @Test
    fun `vanity numbers become keypad digits`() {
        assertEquals("18003569377", VanityNumber.toDigits("1-800-FLOWERS"))
        assertEquals("18003569377", VanityNumber.toDigits("1 800 flowers"))
        assertEquals("+18003569377", VanityNumber.toDigits("+1 (800) FLOWERS"))
        assertEquals("4252255", VanityNumber.toDigits("425CALL"))
    }

    @Test
    fun `every keypad letter maps`() {
        assertEquals("122233344455566677778889999", VanityNumber.toDigits("1ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
    }

    @Test
    fun `names, uris and plain numbers are left alone`() {
        assertNull(VanityNumber.toDigits("alice"))
        assertNull(VanityNumber.toDigits("sip:1001@example.com"))
        assertNull(VanityNumber.toDigits("1001@example.com"))
        assertNull(VanityNumber.toDigits("4254997999"))
        assertNull(VanityNumber.toDigits("*9664"))
        assertNull(VanityNumber.toDigits(""))
        assertNull(VanityNumber.toDigits("1-800-ÉCOLE"))
    }
}
