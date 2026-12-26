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

class GroupTitleTest {
    @Test
    fun webGroupWithoutOwnNumber() {
        // the user is 2062098768: the subject lists it, the participants don't
        assertEquals(
            "(206) 739-3026",
            GroupTitle.display("+1 206-209-8768, +1 206-739-3026", listOf("12067393026"))
        )
        assertEquals(
            "(206) 739-3026, (425) 555-9876",
            GroupTitle.display("+1 206-209-8768, +1 206-739-3026, +1 425-555-9876", listOf("12067393026", "14255559876"))
        )
    }

    @Test
    fun allNumbersShownWhenNoParticipantIsANumber() {
        assertEquals(
            "(206) 209-8768, (206) 739-3026",
            GroupTitle.display("+1 206-209-8768, +1 206-739-3026", emptyList())
        )
        assertEquals(
            "(206) 209-8768, (206) 739-3026",
            GroupTitle.display("12062098768;2067393026", listOf("101", "alice"))
        )
    }

    @Test
    fun membersShownWhenSubjectNumbersAreAllGone() {
        assertEquals("(425) 555-9876", GroupTitle.display("+1 206-209-8768", listOf("14255559876")))
    }

    @Test
    fun realSubjectsKept() {
        assertEquals("Family", GroupTitle.display("Family", listOf("12067393026")))
        assertEquals("Team 2065551234", GroupTitle.display("Team 2065551234", emptyList()))
        assertEquals("+1 206-209-8768, Bob", GroupTitle.display("+1 206-209-8768, Bob", emptyList()))
        assertEquals("555-1234, 555-9876", GroupTitle.display("555-1234, 555-9876", emptyList()))
        assertEquals("+44 20 7946 0958", GroupTitle.display("+44 20 7946 0958", emptyList()))
        assertEquals("", GroupTitle.display("", emptyList()))
        assertEquals(" , ", GroupTitle.display(" , ", emptyList()))
    }

    @Test
    fun duplicatesAndForms() {
        assertEquals(
            "(206) 209-8768",
            GroupTitle.display("+1 206-209-8768, 12062098768, (206) 209-8768", emptyList())
        )
    }
}
