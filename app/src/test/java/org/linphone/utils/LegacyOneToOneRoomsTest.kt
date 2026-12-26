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

class LegacyOneToOneRoomsTest {
    private fun basic(id: String, key: String?, texts: Boolean = true) =
        LegacyOneToOneRooms.Room(id, legacy = false, key = key, hasTexts = { texts }, lastUpdate = 0L)

    private fun legacy(id: String, key: String?, lastUpdate: Long = 0L) =
        LegacyOneToOneRooms.Room(id, legacy = true, key = key, hasTexts = ::notRead, lastUpdate = lastUpdate)

    private fun notRead(): Boolean = error("not read for legacy rooms")

    @Test
    fun `capabilities of a 1-1 conversation on the group chat server are legacy, basic and groups are not`() {
        assertTrue(LegacyOneToOneRooms.isLegacy(36)) // Conference | OneToOne, as stored by the old versions
        assertFalse(LegacyOneToOneRooms.isLegacy(33)) // Basic | OneToOne
        assertFalse(LegacyOneToOneRooms.isLegacy(4)) // group
        assertFalse(LegacyOneToOneRooms.isLegacy(36 or 1))
    }

    @Test
    fun `a legacy conversation is hidden when its number has a basic conversation with texts`() {
        val rooms = listOf(
            basic("b1", "12065550101@example.org"),
            legacy("l1", "12065550101@example.org"),
            legacy("l2", "12065550177@example.org")
        )
        assertEquals(setOf("l1"), LegacyOneToOneRooms.hidden(rooms))
    }

    @Test
    fun `an empty basic conversation does not hide it, so backing out of a new one keeps the number listed`() {
        val rooms = listOf(
            basic("b1", "12065550177@example.org", texts = false),
            legacy("l1", "12065550177@example.org")
        )
        assertEquals(emptySet<String>(), LegacyOneToOneRooms.hidden(rooms))
    }

    @Test
    fun `of several legacy conversations for one number only the most recent is kept`() {
        val rooms = listOf(legacy("old", "12065550177@example.org", 10), legacy("new", "12065550177@example.org", 20))
        assertEquals(setOf("old"), LegacyOneToOneRooms.hidden(rooms))
    }

    @Test
    fun `a legacy conversation without a participant is never hidden and nothing is read without legacy ones`() {
        assertEquals(emptySet<String>(), LegacyOneToOneRooms.hidden(listOf(legacy("l1", null), basic("b1", "x@example.org"))))
        val reads = intArrayOf(0)
        val onlyBasic = listOf(LegacyOneToOneRooms.Room("b1", false, "x@example.org", { reads[0]++; true }, 0L))
        assertEquals(emptySet<String>(), LegacyOneToOneRooms.hidden(onlyBasic))
        assertEquals(0, reads[0])
    }
}
