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

class MentionTextTest {
    @Test
    fun `phone numbers are inserted formatted and app users as they are`() {
        assertEquals("(206) 858-9310", MentionText.insertion("12068589310"))
        assertEquals("(206) 858-9310", MentionText.insertion("+12068589310"))
        assertEquals("(206) 858-9310", MentionText.insertion("2068589310"))
        assertEquals("alice", MentionText.insertion("alice"))
        assertEquals("9998", MentionText.insertion("9998"))
        assertEquals("+447911123456", MentionText.insertion("+447911123456"))
    }

    @Test
    fun `formatted number mentions are found with their member`() {
        val members = listOf("alice", "12068589310", "14255559876")
        val text = "@(206) 858-9310 MEN175 and @(425) 555-9876 too"
        val found = MentionText.formattedNumberMentions(text, members)
        assertEquals(2, found.size)
        assertEquals(MentionText.Found(0, "@(206) 858-9310".length, 1), found[0])
        val second = text.indexOf("@(425)")
        assertEquals(MentionText.Found(second, second + "@(425) 555-9876".length, 2), found[1])
    }

    @Test
    fun `other text is not taken for a formatted mention`() {
        val members = listOf("12068589310", "alice")
        for (text in listOf("@(206) 858-9311 hi", "@(206) 858-93101", "(206) 858-9310", "@alice hi", "@12068589310 hi")) {
            assertEquals(text, emptyList<MentionText.Found>(), MentionText.formattedNumberMentions(text, members))
        }
    }

    @Test
    fun `own account is left out of the picker on any domain`() {
        val members = listOf("9998", "12068589310", "alice", null)
        assertEquals(listOf("12068589310", "alice", null), MentionText.pickable(members, { it }, listOf("9998")))
        assertEquals(members, MentionText.pickable(members, { it }, listOf(null, "")))
    }

    @Test
    fun `a space typed right after a mention is not doubled`() {
        val inserted = "Hi @(206) 858-9310 "
        val cursor = inserted.length
        assertEquals(inserted, MentionText.absorbingSpace(inserted, cursor, "$inserted "))
        assertNull(MentionText.absorbingSpace(inserted, cursor, "${inserted}M"))
        assertNull(MentionText.absorbingSpace(inserted, cursor, "Hi @(206) 858-9310"))
        val middle = "Hi @(206) 858-9310 there"
        val at = "Hi @(206) 858-9310 ".length
        assertEquals(middle, MentionText.absorbingSpace(middle, at, "Hi @(206) 858-9310  there"))
        assertEquals("@(206) 858-9310 MEN175", "@" + MentionText.insertion("12068589310") + " " + "MEN175")
    }
}
