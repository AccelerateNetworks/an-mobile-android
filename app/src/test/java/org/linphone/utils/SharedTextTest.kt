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
import org.junit.Test

class SharedTextTest {
    private fun compose(text: String) = SharedText.compose(text)

    @Test
    fun `numbers in shared text go in the search and the whole text in the message`() {
        val text = "SHR174 text Dan (206) 715-5700 thx"
        assertEquals(SharedText.Compose("(206) 715-5700", text), compose(text))
        assertEquals(SharedText.Compose("(206) 715-5700", "call Dan (206) 715-5700 thx"), compose(" call Dan (206) 715-5700 thx\n"))
        assertEquals(
            SharedText.Compose("(206) 555-1234, (425) 555-9876", "(206) 555-1234 and 425.555.9876"),
            compose("(206) 555-1234 and 425.555.9876")
        )
    }

    @Test
    fun `a bare tel or sms link puts nothing in the message`() {
        assertEquals(SharedText.Compose("(206) 555-1234"), compose("tel:+1-206-555-1234"))
        assertEquals(SharedText.Compose("(206) 555-1234"), compose(" sms:+12065551234 "))
        assertEquals(SharedText.Compose("(206) 555-1234"), compose("sms:+12065551234?body="))
        assertEquals(SharedText.Compose("(206) 555-1234, (425) 555-9876"), compose("sms:+12065551234,+14255559876"))
        assertEquals(SharedText.Compose("102"), compose("tel:102"))
    }

    @Test
    fun `the body of an sms link is the message`() {
        assertEquals(SharedText.Compose("(206) 555-1234", "Running late"), compose("sms:+12065551234?body=Running%20late"))
        assertEquals(SharedText.Compose("(206) 555-1234", "Hi, there"), compose("sms:12065551234&body=Hi%2C%20there"))
        // numbers in the body are not recipients; a link inside other text leaves the whole text as the message
        val text = "Text sms:+12065551234?body=Call%20425-555-9876 please"
        assertEquals(SharedText.Compose("(206) 555-1234", text), compose(text))
        // a link to an extension: the search takes the extension
        assertEquals(SharedText.Compose("102", "hi"), compose("sms:102?body=hi"))
    }

    @Test
    fun `text without a number goes in the search and the message as it is`() {
        assertEquals(SharedText.Compose("lunch at noon", "lunch at noon"), compose("lunch at noon"))
        assertEquals(SharedText.Compose("Line one line two", "Line one\n\nline two"), compose("Line one\n\nline two "))
        assertEquals(SharedText.Compose("555-1234", "555-1234"), compose("555-1234"))
        assertEquals(
            SharedText.Compose("https://example.com/page", "https://example.com/page"),
            compose("https://example.com/page")
        )
        assertEquals("https://example.com/item/2065551234", compose("https://example.com/item/2065551234").search)
        val shop = "Shop (206) 555-1234 https://example.com/2026/12/26/4255559876"
        assertEquals(SharedText.Compose("(206) 555-1234", shop), compose(shop))
        val long = "a".repeat(1000)
        assertEquals(SharedText.MAX_SEARCH_LENGTH, compose(long).search.length)
        assertEquals(long, compose(long).body)
    }
}
