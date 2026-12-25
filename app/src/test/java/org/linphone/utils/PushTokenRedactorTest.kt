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
import org.junit.Assert.assertSame
import org.junit.Test

class PushTokenRedactorTest {
    private val token = "dGVzdFRva2VuMTIzNDU2Nzg5MA:APA91bHxyz-ABC_def0123456789"

    @Test
    fun `fcm token in a contact header is shortened`() {
        val line = "Contact: <sip:1001@10.0.0.2;transport=tls;pn-provider=fcm;pn-param=linphone-app;pn-prid=$token;pn-timeout=0>"
        assertEquals(
            "Contact: <sip:1001@10.0.0.2;transport=tls;pn-provider=fcm;pn-param=linphone-app;pn-prid=dGVzdFRv...;pn-timeout=0>",
            PushTokenRedactor.redact(line)
        )
    }

    @Test
    fun `token at end of header and before angle bracket`() {
        assertEquals("pn-prid=dGVzdFRv...>", PushTokenRedactor.redact("pn-prid=$token>"))
        assertEquals("x pn-prid=dGVzdFRv... y", PushTokenRedactor.redact("x pn-prid=$token y"))
    }

    @Test
    fun `every occurrence and any case`() {
        assertEquals("PN-PRID=dGVzdFRv...;pn-prid=dGVzdFRv...", PushTokenRedactor.redact("PN-PRID=$token;pn-prid=$token"))
    }

    @Test
    fun `eight characters are kept, nine are shortened`() {
        assertEquals("pn-prid=12345678;", PushTokenRedactor.redact("pn-prid=12345678;"))
        assertEquals("pn-prid=12345678...;", PushTokenRedactor.redact("pn-prid=123456789;"))
    }

    @Test
    fun `token before a comma or quote`() {
        assertEquals("pn-prid=dGVzdFRv...,expires=600", PushTokenRedactor.redact("pn-prid=$token,expires=600"))
        assertEquals("\"pn-prid=dGVzdFRv...\"", PushTokenRedactor.redact("\"pn-prid=$token\""))
    }

    @Test
    fun `short or absent values and other lines are untouched`() {
        assertEquals("pn-prid=abc;", PushTokenRedactor.redact("pn-prid=abc;"))
        val plain = "Registration of [sip:1001@example.com] is Ok"
        assertSame(plain, PushTokenRedactor.redact(plain))
    }
}
