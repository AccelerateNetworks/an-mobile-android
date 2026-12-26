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
import org.junit.Assert.assertTrue
import org.junit.Test

class AbandonedChatRoomsTest {
    @Test
    fun `addresses compare without parameters, brackets or domain case`() {
        assertEquals(
            AbandonedChatRooms.key("sip:101@example.org", "sip:chatroom-3d7a5bebf3@example.org"),
            AbandonedChatRooms.key("\"Mock 101\" <sip:101@Example.ORG>", "sip:chatroom-3d7a5bebf3@EXAMPLE.org;transport=tcp")
        )
        assertEquals("sip:chatroom-x@example.org", AbandonedChatRooms.normalize("<sip:chatroom-x@example.org;transport=tcp>;isfocus"))
        // conversations at one group chat server address differ by conf-id only
        assertEquals("sip:focus@example.org;conf-id=Ab1", AbandonedChatRooms.normalize("sip:focus@Example.org;transport=tcp;conf-id=Ab1"))
        assertFalse(
            AbandonedChatRooms.key("sip:101@example.org", "sip:focus@example.org;conf-id=a") ==
                AbandonedChatRooms.key("sip:101@example.org", "sip:focus@example.org;conf-id=b")
        )
    }

    @Test
    fun `stored list round trips, skips broken lines and duplicates`() {
        val entries = listOf(
            AbandonedChatRooms.Entry("sip:101@example.org", "sip:chatroom-a@example.org;transport=tcp"),
            AbandonedChatRooms.Entry("sip:101@example.org", "sip:chatroom-a@example.org"),
            AbandonedChatRooms.Entry("sip:101@example.org", "sip:conference-focus@example.org;conf-id=b")
        )
        val stored = AbandonedChatRooms.serialize(entries)
        assertFalse(stored.contains('\n')) // a config value is a single line
        val parsed = AbandonedChatRooms.parse(stored + "\nbroken line\n|sip:x@y\n")
        assertEquals(2, parsed.size) // the two chatroom-a lines are one conversation
        assertEquals("sip:chatroom-a@example.org;transport=tcp", parsed[0].peer)
        assertEquals(emptyList<AbandonedChatRooms.Entry>(), AbandonedChatRooms.parse(null))
    }

    @Test
    fun `a peer the server has not named yet is not stored`() {
        assertFalse(AbandonedChatRooms.isStorable("sip:"))
        assertFalse(AbandonedChatRooms.isStorable("sip:@example.org"))
        assertTrue(AbandonedChatRooms.isStorable("sip:chatroom-a@example.org;transport=tcp"))
    }

    @Test
    fun `tried keys round trip sorted and without blanks`() {
        val keys = AbandonedChatRooms.parseKeys(" b|x  a|y ")
        assertEquals(listOf("a|y", "b|x"), keys.toList())
        assertEquals("a|y b|x", AbandonedChatRooms.serializeKeys(keys))
        assertEquals(emptySet<String>(), AbandonedChatRooms.parseKeys(null))
    }
}
