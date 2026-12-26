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
package org.linphone.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DirectoryChangeCheckTest {
    private fun h(uri: String, body: String) = DirectoryChangeCheck.hash(uri, body.byteInputStream())

    @Test
    fun sameListSameHash() {
        val body = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:A\r\nEND:VCARD\r\n".repeat(2000)
        assertEquals(h("https://pbx/app/an_directory/?t=1", body), h("https://pbx/app/an_directory/?t=1", body))
        assertEquals(64, h("https://pbx/x", body).length)
    }

    @Test
    fun changedListOrUrlChangesHash() {
        val body = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:A\r\nEND:VCARD\r\n"
        assertNotEquals(h("https://pbx/x", body), h("https://pbx/x", body.replace("FN:A", "FN:B")))
        assertNotEquals(h("https://pbx/x?t=1", body), h("https://pbx/x?t=2", body))
        // the URL and the body are kept apart, so moving bytes between them changes the hash
        assertNotEquals(h("https://pbx/xB", "C"), h("https://pbx/x", "BC"))
    }
}
