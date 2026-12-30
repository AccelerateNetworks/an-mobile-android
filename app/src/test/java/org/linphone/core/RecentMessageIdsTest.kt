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
package org.linphone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentMessageIdsTest {
    private val room = "sip:100@an.example~sip:+12065550100@an.example"
    private val otherRoom = "sip:100@an.example~sip:+12065550199@an.example"
    private val pbxId = "9342f606-1c2b-4f0e-9d4a-2b7f3c1e5a10"

    private fun key(conversation: String = room, id: String = pbxId) = RecentMessageIds.key(conversation, id)!!

    @Test
    fun `the second SIP message with the same id is a repeat`() {
        val set = RecentMessageIds()
        assertFalse(set.isRepeat(key(), "call-id-1"))
        assertTrue(set.isRepeat(key(), "call-id-2"))
        // and stays one: the first copy keeps the id
        assertTrue(set.isRepeat(key(), "call-id-3"))
        assertFalse(set.isRepeat(key(), "call-id-1"))
    }

    @Test
    fun `both copies in one batch, in order`() {
        val set = RecentMessageIds()
        val batch = listOf("99dda038" to pbxId, "ea03e3a1" to pbxId)
        val repeats = batch.map { (callId, id) -> set.isRepeat(key(id = id), callId) }
        assertEquals(listOf(false, true), repeats)
    }

    @Test
    fun `the same SIP message seen twice is not a repeat`() {
        val set = RecentMessageIds()
        assertFalse(set.isRepeat(key(), "call-id-1"))
        assertFalse(set.isRepeat(key(), "call-id-1"))
        assertEquals(1, set.size)
    }

    @Test
    fun `identical texts with different ids are both kept`() {
        val set = RecentMessageIds()
        assertFalse(set.isRepeat(key(id = "aaaaaaaa-0000-0000-0000-000000000001"), "call-id-1"))
        assertFalse(set.isRepeat(key(id = "aaaaaaaa-0000-0000-0000-000000000002"), "call-id-2"))
    }

    @Test
    fun `the same id in another conversation is not a repeat`() {
        val set = RecentMessageIds()
        assertFalse(set.isRepeat(key(), "call-id-1"))
        assertFalse(set.isRepeat(key(conversation = otherRoom), "call-id-2"))
    }

    @Test
    fun `ids differing only in case are the same text`() {
        val set = RecentMessageIds()
        assertFalse(set.isRepeat(key(id = pbxId), "call-id-1"))
        assertTrue(set.isRepeat(key(id = pbxId.uppercase()), "call-id-2"))
    }

    @Test
    fun `no key without an id, a conversation, or with a line break`() {
        assertNull(RecentMessageIds.key(room, ""))
        assertNull(RecentMessageIds.key(room, "   "))
        assertNull(RecentMessageIds.key("", pbxId))
        assertNull(RecentMessageIds.key(room, "a\nb"))
        assertNull(RecentMessageIds.key(room, "a\tb"))
        assertNull(RecentMessageIds.key(room, "x".repeat(513)))
    }

    @Test
    fun `only the newest ids are kept`() {
        val set = RecentMessageIds(capacity = 3)
        for (i in 1..4) assertFalse(set.isRepeat(key(id = "id-$i"), "call-$i"))
        assertEquals(3, set.size)
        assertFalse(set.contains(key(id = "id-1")))
        assertTrue(set.contains(key(id = "id-4")))
        // the oldest one went: a late copy of it is no longer caught (and not wrongly dropped either)
        assertFalse(set.isRepeat(key(id = "id-1"), "call-1b"))
        assertFalse(set.contains(key(id = "id-2")))
    }

    @Test
    fun `the default keeps 500`() {
        val set = RecentMessageIds()
        for (i in 1..600) set.isRepeat(key(id = "id-$i"), "call-$i")
        assertEquals(500, set.size)
        assertTrue(set.contains(key(id = "id-101")))
        assertFalse(set.contains(key(id = "id-100")))
    }

    @Test
    fun `a copy after a restart is still caught`() {
        val before = RecentMessageIds()
        assertFalse(before.isRepeat(key(), "call-id-1"))
        val after = RecentMessageIds.parse(before.serialize())
        assertTrue(after.isRepeat(key(), "call-id-2"))
        assertFalse(after.isRepeat(key(), "call-id-1"))
    }

    @Test
    fun `the round trip keeps the order and the capacity`() {
        val set = RecentMessageIds(capacity = 5)
        for (i in 1..5) set.isRepeat(key(id = "id-$i"), "call-$i")
        val smaller = RecentMessageIds.parse(set.serialize(), capacity = 2)
        assertEquals(2, smaller.size)
        assertTrue(smaller.contains(key(id = "id-4")))
        assertTrue(smaller.contains(key(id = "id-5")))
        assertEquals(set.serialize(), RecentMessageIds.parse(set.serialize(), capacity = 5).serialize())
    }

    @Test
    fun `bad lines in the file are skipped`() {
        val text = "garbage\n$room\t$pbxId\t\n$room\tgood-id\tcall-1\n\n$room\tx\ty\tz\n"
        val set = RecentMessageIds.parse(text)
        assertEquals(1, set.size)
        assertTrue(set.contains(key(id = "good-id")))
    }

    @Test
    fun `the owner is the SIP message that brought the id first`() {
        val set = RecentMessageIds()
        assertNull(set.owner(key()))
        set.isRepeat(key(), "call-id-1")
        set.isRepeat(key(), "call-id-2")
        assertEquals("call-id-1", set.owner(key()))
        assertEquals("call-id-1", RecentMessageIds.parse(set.serialize()).owner(key()))
    }

    @Test
    fun `an empty file is an empty set`() {
        assertEquals(0, RecentMessageIds.parse("").size)
    }
}
