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

/** One assertion per row of the shared spec's test table (phone-number-entry.md), then the edges. */
class PhoneEntryTest {
    private val one = PhoneEntry.Result.Numbers(listOf("12065551234"))

    private fun numbers(vararg n: String, body: String? = null) = PhoneEntry.Result.Numbers(n.toList(), body)

    private fun reject(reason: PhoneEntry.Reason) = PhoneEntry.Result.Reject(reason)

    @Test
    fun `plain forms of one number`() {
        assertEquals(one, PhoneEntry.parse("12065551234"))
        assertEquals(one, PhoneEntry.parse("2065551234"))
        assertEquals(one, PhoneEntry.parse("+1 (206) 555-1234"))
        assertEquals(one, PhoneEntry.parse("206.555.1234"))
        assertEquals(one, PhoneEntry.parse("1-206-555-1234"))
        assertEquals(one, PhoneEntry.parse("206 555 1234"))
        assertEquals(one, PhoneEntry.parse("(206)555-1234"))
        assertEquals(one, PhoneEntry.parse("+1 206 555 1234"))
    }

    @Test
    fun `unicode forms`() {
        // full-width plus, digits and ideographic spaces
        assertEquals(one, PhoneEntry.parse("\uFF0B\uFF11\u3000\uFF12\uFF10\uFF16\u3000\uFF15\uFF15\uFF15\u3000\uFF11\uFF12\uFF13\uFF14"))
        // en dashes
        assertEquals(one, PhoneEntry.parse("206\u2013555\u20131234"))
        // left-to-right and right-to-left marks around it
        assertEquals(one, PhoneEntry.parse("\u200E+1 206 555 1234\u200F"))
    }

    @Test
    fun `words and characters around the number`() {
        assertEquals(one, PhoneEntry.parse("call me at 206-555-1234 thanks!"))
        assertEquals(one, PhoneEntry.parse("Dan's cell: (206)555-1234 (mobile)"))
        assertEquals(one, PhoneEntry.parse("206-555-1234 x55"))
        assertEquals(one, PhoneEntry.parse("206-555-1234 ext. 55"))
    }

    @Test
    fun `links`() {
        assertEquals(one, PhoneEntry.parse("tel:+1-206-555-1234"))
        assertEquals(one, PhoneEntry.parse("tel:2065551234;ext=12"))
        assertEquals(one, PhoneEntry.parse("TEL:+12065551234"))
        assertEquals(numbers("12065551234", body = "hi"), PhoneEntry.parse("sms:+12065551234?body=hi"))
        assertEquals(one, PhoneEntry.parse("smsto:2065551234"))
        assertEquals(one, PhoneEntry.parse("sip:+12065551234@example.com"))
    }

    @Test
    fun `several numbers make one group`() {
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("sms:+12065551234,+14255559876"))
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("206-555-1234, 425-555-9876"))
    }

    @Test
    fun `rejects`() {
        assertEquals(reject(PhoneEntry.Reason.AREA_CODE), PhoneEntry.parse("555-1234"))
        assertEquals(reject(PhoneEntry.Reason.US_CANADA_ONLY), PhoneEntry.parse("+44 20 7946 0958"))
        assertEquals(reject(PhoneEntry.Reason.INVALID), PhoneEntry.parse("1-106-555-1234"))
    }

    @Test
    fun `short codes, extensions and names keep today's handling`() {
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("12345"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("101"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("john.doe"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("sip:101@example.org"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("user1234"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse(""))
    }

    @Test
    fun `edges`() {
        // a comma followed by a short run is an extension, followed by a full number another recipient
        assertEquals(one, PhoneEntry.parse("206-555-1234,55"))
        assertEquals(one, PhoneEntry.parse("206-555-1234 #55"))
        assertEquals(one, PhoneEntry.parse("206-555-1234 extension 55"))
        assertEquals(one, PhoneEntry.parse("206-555-1234;55"))
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("206 555 1234 and 425 555 9876"))
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("2065551234\n4255559876"))
        // two numbers side by side, only a space between them
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("206 555 1234 425 555 9876"))
        // duplicates collapse
        assertEquals(one, PhoneEntry.parse("+1 206 555 1234 or 206-555-1234"))
        assertEquals(one, PhoneEntry.parse("+ 1 206 555 1234"))
        assertEquals(reject(PhoneEntry.Reason.US_CANADA_ONLY), PhoneEntry.parse("011 44 20 7946 0958"))
        assertEquals(reject(PhoneEntry.Reason.INVALID), PhoneEntry.parse("206-055-1234"))
        assertEquals(reject(PhoneEntry.Reason.INVALID), PhoneEntry.parse("20655512345"))
        assertEquals(numbers("12065551234", body = "see you at 5"), PhoneEntry.parse("smsto:2065551234?body=see%20you%20at%205"))
        assertEquals(numbers("12065551234", "14255559876"), PhoneEntry.parse("mms:2065551234,4255559876"))
        assertEquals(one, PhoneEntry.parse("callto:2065551234"))
        assertEquals(one, PhoneEntry.parse("tel:%2B1%20206%20555%201234"))
    }

    @Test
    fun `display`() {
        assertEquals("(206) 555-1234", PhoneEntry.display("12065551234"))
        assertNull(PhoneEntry.display("101"))
    }

    @Test
    fun smsLinks() {
        assertEquals(
            PhoneEntry.SmsLink(listOf("12065551234"), emptyList(), null, "Hi there"),
            PhoneEntry.smsLink("sms:+12065551234?body=Hi%20there")
        )
        assertEquals(
            PhoneEntry.SmsLink(listOf("12065551234", "14255559876"), emptyList(), null, null),
            PhoneEntry.smsLink("smsto:2065551234,(425) 555-9876")
        )
        assertEquals(
            PhoneEntry.SmsLink(listOf("12065551234"), emptyList(), null, "a&b"),
            PhoneEntry.smsLink("MMSTO:12065551234;foo=bar?subject=x&body=a%26b")
        )
        assertEquals(PhoneEntry.SmsLink(emptyList(), listOf("101"), null, null), PhoneEntry.smsLink("sms:101"))
        assertEquals(PhoneEntry.SmsLink(emptyList(), listOf("12345"), null, "STOP"), PhoneEntry.smsLink("sms:12345?body=STOP"))
        assertEquals(
            PhoneEntry.SmsLink(emptyList(), emptyList(), PhoneEntry.Reason.US_CANADA_ONLY, null),
            PhoneEntry.smsLink("sms:+442079460958")
        )
        assertEquals(
            PhoneEntry.SmsLink(listOf("12065551234"), emptyList(), PhoneEntry.Reason.AREA_CODE, null),
            PhoneEntry.smsLink("sms:555-1234,2065551234")
        )
        assertEquals(PhoneEntry.SmsLink(emptyList(), emptyList(), null, "hello"), PhoneEntry.smsLink("sms:?body=hello"))
        assertEquals(null, PhoneEntry.smsLink("tel:2065551234"))
        assertEquals(null, PhoneEntry.smsLink("206-555-1234"))
    }

    @Test
    fun phoneNumberUsers() {
        for (user in listOf("12065551234", "+12065551234", "2065551234", "+442079460958")) {
            assertEquals(user, true, PhoneEntry.isPhoneNumberUser(user))
        }
        for (user in listOf(null, "", "101", "12345", "5551234", "alice", "chatroom-1a2b3c", "1206555123a")) {
            assertEquals(user, false, PhoneEntry.isPhoneNumberUser(user))
        }
    }

    @Test
    fun `digits inside a web link are not a number`() {
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("https://example.com/item/2065551234"))
        assertEquals(PhoneEntry.Result.NotANumber, PhoneEntry.parse("see http://example.com/2026/12/26/4255559876"))
        assertEquals(
            PhoneEntry.Result.Numbers(listOf("12065551234")),
            PhoneEntry.parse("(206) 555-1234 https://example.com/4255559876")
        )
    }
}
