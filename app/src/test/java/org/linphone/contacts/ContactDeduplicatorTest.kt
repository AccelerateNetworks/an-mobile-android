/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
import org.junit.Test

class ContactDeduplicatorTest {
    @Test
    fun removesStaleProvisionedVCard4ListWhenConfigUrlRotatesAndLeavesUserCardDavUntouched() {
        val activeUrl = "https://pbx.callpipe.com/directory/vcard?token=new-token"
        val lists = listOf(
            ContactDeduplicator.FriendListDescriptor(
                index = 0,
                displayName = "Native address-book",
                uri = "",
                isVCard4Directory = false,
                isProtectedBuiltIn = true,
                friendCount = 120
            ),
            ContactDeduplicator.FriendListDescriptor(
                index = 1,
                displayName = "User CardDAV 1",
                uri = "https://dav.example.com/books/shared",
                isVCard4Directory = false,
                isProtectedBuiltIn = false,
                friendCount = 10
            ),
            ContactDeduplicator.FriendListDescriptor(
                index = 2,
                displayName = "User CardDAV 2",
                uri = "https://dav.example.com/books/shared",
                isVCard4Directory = false,
                isProtectedBuiltIn = false,
                friendCount = 10
            ),
            ContactDeduplicator.FriendListDescriptor(
                index = 3,
                displayName = "https://pbx.callpipe.com/directory/vcard?token=old-token",
                uri = "https://pbx.callpipe.com/directory/vcard?token=old-token",
                isVCard4Directory = true,
                isProtectedBuiltIn = false,
                friendCount = 50
            ),
            ContactDeduplicator.FriendListDescriptor(
                index = 4,
                displayName = activeUrl,
                uri = activeUrl,
                isVCard4Directory = true,
                isProtectedBuiltIn = false,
                friendCount = 50
            )
        )

        assertEquals(
            listOf(3),
            ContactDeduplicator.selectStaleOrDuplicateVCard4ListsToRemove(lists, activeProvisionedUri = activeUrl)
        )
    }

    @Test
    fun tieBreakOnEqualVCard4FriendCountKeepsEarliestUnlessPreferredSpecified() {
        val url = "https://pbx.callpipe.com/directory/vcard"
        val lists = listOf(
            ContactDeduplicator.FriendListDescriptor(
                index = 0,
                displayName = url,
                uri = url,
                isVCard4Directory = true,
                isProtectedBuiltIn = false,
                friendCount = 25
            ),
            ContactDeduplicator.FriendListDescriptor(
                index = 1,
                displayName = url,
                uri = url,
                isVCard4Directory = true,
                isProtectedBuiltIn = false,
                friendCount = 25
            )
        )

        // Tie without preferredKeepIndex: earliest index (0) wins, removes index 1 (matches iOS)
        assertEquals(listOf(1), ContactDeduplicator.selectStaleOrDuplicateVCard4ListsToRemove(lists, activeProvisionedUri = url))
        // With preferredKeepIndex (newly synced list = 1): keeps 1, removes 0
        assertEquals(
            listOf(0),
            ContactDeduplicator.selectStaleOrDuplicateVCard4ListsToRemove(lists, activeProvisionedUri = url, preferredKeepIndex = 1)
        )
    }

    @Test
    fun collapsesExactNativeAndDirectoryDuplicateAndPreservesSipPresenceEntry() {
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 1001L,
                displayName = "  jane   doe ",
                phoneNumbers = listOf("(425) 555-0199"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 1002L,
                displayName = "Jane Doe",
                phoneNumbers = emptyList(),
                sipUris = listOf("sip:14255550199@customer.sip.callpipe.com"),
                isNative = false,
                isReadOnly = true,
                isStarred = false
            )
        )

        // Equal endpoint count: SIP-bearing directory entry wins so presence & SIP lookup stay intact
        assertEquals(listOf(1), ContactDeduplicator.deduplicateIndices(candidates))
    }

    @Test
    fun keepsSupersetContactOrderIndependentlyAcrossThreeEntries() {
        // A{x}, B{y}, C{x,y} -> only C survives regardless of input order
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 2001L,
                displayName = "Alex Smith",
                phoneNumbers = listOf("(206) 555-0100"),
                sipUris = emptyList(),
                isNative = false,
                isReadOnly = true,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 2002L,
                displayName = "Alex Smith",
                phoneNumbers = listOf("(425) 555-0199"),
                sipUris = emptyList(),
                isNative = false,
                isReadOnly = true,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 2,
                nativePointer = 2003L,
                displayName = "Alex Smith",
                phoneNumbers = listOf("+1 206-555-0100", "14255550199"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            )
        )

        assertEquals(listOf(2), ContactDeduplicator.deduplicateIndices(candidates))
    }

    @Test
    fun neverCollapsesDistinctPeopleSharingMainCompanyLine() {
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 3001L,
                displayName = "Alice Support",
                phoneNumbers = listOf("(206) 555-0100"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 3002L,
                displayName = "Bob Sales",
                phoneNumbers = listOf("12065550100"),
                sipUris = emptyList(),
                isNative = false,
                isReadOnly = true,
                isStarred = false
            )
        )

        assertEquals(listOf(0, 1), ContactDeduplicator.deduplicateIndices(candidates))
    }

    @Test
    fun neverCollapsesTwoDistinctNativeAddressBookContacts() {
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 3501L,
                displayName = "Sam Patel",
                phoneNumbers = listOf("(206) 555-0100"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 3502L,
                displayName = "Sam Patel",
                phoneNumbers = listOf("12065550100"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            )
        )

        assertEquals(listOf(0, 1), ContactDeduplicator.deduplicateIndices(candidates))
    }

    @Test
    fun keepsSameNamedContactsWithDisjointEndpointsSoNoNumberIsLost() {
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 4001L,
                displayName = "Chris Lee",
                phoneNumbers = listOf("(425) 555-0188"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 4002L,
                displayName = "Chris Lee",
                phoneNumbers = emptyList(),
                sipUris = listOf("sip:101@customer.sip.callpipe.com"),
                isNative = false,
                isReadOnly = true,
                isStarred = false
            )
        )

        assertEquals(listOf(0, 1), ContactDeduplicator.deduplicateIndices(candidates))
    }

    @Test
    fun collapsesSameUnderlyingNativePointerReturnedTwiceByMagicSearch() {
        val candidates = listOf(
            ContactDeduplicator.ContactCandidate(
                index = 0,
                nativePointer = 5555L,
                displayName = "Taylor Jones",
                phoneNumbers = listOf("2065550101"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            ),
            ContactDeduplicator.ContactCandidate(
                index = 1,
                nativePointer = 5555L,
                displayName = "Taylor Jones",
                phoneNumbers = listOf("2065550101"),
                sipUris = emptyList(),
                isNative = true,
                isReadOnly = false,
                isStarred = false
            )
        )

        assertEquals(listOf(0), ContactDeduplicator.deduplicateIndices(candidates))
    }
}
