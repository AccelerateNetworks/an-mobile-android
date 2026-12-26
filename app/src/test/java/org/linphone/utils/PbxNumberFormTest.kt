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

class PbxNumberFormTest {
    @Test
    fun `every form of a NANP number becomes 11 digits without plus`() {
        for (input in listOf(
            "+12062098768", "12062098768", "2062098768", "(206) 209-8768", "206-209-8768",
            "+1 206 209 8768", "1-206-209-8768", "206.209.8768"
        )) {
            assertEquals("for $input", "12062098768", PbxNumberForm.nanpUsername(input))
        }
    }

    @Test
    fun `extensions short codes and invalid numbers are left alone`() {
        for (input in listOf(
            "101", "1001", "*97", "911", "611", "12345", "1234567890", "42533383589", "0123456789",
            "+442071234567", "alice", "", "2061098768", "+2062098768"
        )) {
            assertNull("for $input", PbxNumberForm.nanpUsername(input))
        }
    }

    @Test
    fun `country code other than 1 keeps national numbers but still maps an explicit plus 1`() {
        assertNull(PbxNumberForm.nanpUsername("2062098768", "44"))
        assertNull(PbxNumberForm.nanpUsername("12062098768", "44"))
        assertEquals("12062098768", PbxNumberForm.nanpUsername("+12062098768", "44"))
        assertEquals("12062098768", PbxNumberForm.nanpUsername("2062098768", "1"))
        assertEquals("12062098768", PbxNumberForm.nanpUsername("2062098768", "+1"))
        assertEquals("12062098768", PbxNumberForm.nanpUsername("2062098768", ""))
    }

    @Test
    fun `key is the same for both forms and the domain case`() {
        val a = PbxNumberForm.key("+12062098768", "Mock.Test")
        val b = PbxNumberForm.key("12062098768", "mock.test")
        val c = PbxNumberForm.key("2062098768", "mock.test")
        assertEquals(a, b)
        assertEquals(b, c)
        assertEquals("101@mock.test", PbxNumberForm.key("101", "mock.test"))
    }
}
