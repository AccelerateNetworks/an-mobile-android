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
package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallQuickReplyHelperTest {
    private val defaults = listOf(
        "I'm in a meeting. I'll call you back shortly.",
        "I'm on the other line. Can I call you right back?",
        "Can't talk right now. Please text me.",
        "On my way - I'll reach out shortly."
    )

    @Test
    fun `allows external NANP toll-free international user-params and internal extensions`() {
        val allowed = listOf(
            Pair("+12065550100", "acceleratenetworks.sip.callpipe.com"),
            Pair("2065550199", "acceleratenetworks.sip.callpipe.com:5061"),
            Pair("+18005550199", "acceleratenetworks.sip.callpipe.com"),
            Pair("+33123456789", "acceleratenetworks.sip.callpipe.com"),
            Pair("+442079460958", "acceleratenetworks.sip.callpipe.com"),
            Pair("+12065550100;npdi;rn=+12065550000", "acceleratenetworks.sip.callpipe.com"),
            Pair("1001", "acceleratenetworks.sip.callpipe.com")
        )
        for ((user, domain) in allowed) {
            assertTrue(
                "Expected [$user@$domain] to be replyable",
                IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                    rawUsername = user,
                    rawDomain = domain,
                    isConference = false,
                    isChatDisabled = false
                )
            )
        }
    }

    @Test
    fun `rejects anonymous restricted percent-encoded and zeroed callers`() {
        val blocked = listOf(
            null,
            "",
            "   ",
            "anonymous",
            "Anonymous",
            "restricted",
            "private",
            "unknown",
            "unavailable",
            "withheld",
            "blocked",
            "payphone",
            "No Caller ID",
            "No%20Caller%20ID",
            "no%5Fcaller%5Fid",
            "0000000000"
        )
        for (user in blocked) {
            assertFalse(
                "Expected [$user] to be non-replyable",
                IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                    rawUsername = user,
                    rawDomain = "sip.callpipe.com",
                    isConference = false,
                    isChatDisabled = false
                )
            )
        }
    }

    @Test
    fun `rejects service codes emergency and very short numeric codes`() {
        val blocked = listOf("*97", "*9664", "#123", "911", "988", "112", "411", "12")
        for (user in blocked) {
            assertFalse(
                "Expected [$user] to be non-replyable",
                IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                    rawUsername = user,
                    rawDomain = "sip.callpipe.com",
                    isConference = false,
                    isChatDisabled = false
                )
            )
        }
    }

    @Test
    fun `rejects conferences chat disabled non-incoming calls and cross-domain encrypted accounts`() {
        assertFalse(
            IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                rawUsername = "+12065550100",
                rawDomain = "other.example.com",
                isConference = true,
                isChatDisabled = false
            )
        )
        assertFalse(
            IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                rawUsername = "+12065550100",
                rawDomain = "other.example.com",
                isConference = false,
                isChatDisabled = true
            )
        )
        assertFalse(
            IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                rawUsername = "+12065550100",
                rawDomain = "other.example.com",
                isConference = false,
                isChatDisabled = false,
                isCallIncoming = false
            )
        )
        assertFalse(
            IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                rawUsername = "+12065550100;npdi;rn=+12065550000",
                rawDomain = "other.example.com:5061",
                isConference = false,
                isChatDisabled = false,
                accountDomain = "acceleratenetworks.sip.callpipe.com",
                isEncryptionMandatory = true
            )
        )
        assertTrue(
            IncomingCallQuickReplyHelper.isReplyableRemotePeer(
                rawUsername = "+12065550100;npdi",
                rawDomain = "acceleratenetworks.sip.callpipe.com:5061",
                isConference = false,
                isChatDisabled = false,
                accountDomain = "acceleratenetworks.sip.callpipe.com",
                isEncryptionMandatory = true
            )
        )
    }

    @Test
    fun `sanitizes whitespace newlines and avoids splitting surrogate pairs on truncation`() {
        assertNull(IncomingCallQuickReplyHelper.sanitizeMessage(null))
        assertNull(IncomingCallQuickReplyHelper.sanitizeMessage("   \n\t  "))
        assertEquals(
            "In a meeting Call you back",
            IncomingCallQuickReplyHelper.sanitizeMessage("  In a meeting\n\r\tCall you back  ")
        )
        val overlong = "a".repeat(400)
        assertEquals(
            IncomingCallQuickReplyHelper.MAX_MESSAGE_LENGTH,
            IncomingCallQuickReplyHelper.sanitizeMessage(overlong)?.length
        )
        // Put a surrogate-pair emoji right across the 320-char boundary (319 'a' + 2-char emoji)
        val emojiBoundary = "a".repeat(IncomingCallQuickReplyHelper.MAX_MESSAGE_LENGTH - 1) + "\uD83D\uDCDE"
        val truncated = IncomingCallQuickReplyHelper.sanitizeMessage(emojiBoundary)!!
        assertEquals(IncomingCallQuickReplyHelper.MAX_MESSAGE_LENGTH - 1, truncated.length)
        assertFalse(Character.isHighSurrogate(truncated.last()))
    }

    @Test
    fun `callTargetKey falls back to instance identity when callId is blank`() {
        assertEquals("abc-123", IncomingCallQuickReplyHelper.callTargetKey("  abc-123  ", 42))
        assertEquals("instance:42", IncomingCallQuickReplyHelper.callTargetKey("", 42))
        assertEquals("instance:99", IncomingCallQuickReplyHelper.callTargetKey(null, 99))
    }

    @Test
    fun `resolves defaults custom deduplicated subsets and empty fallback cleanly`() {
        assertEquals(
            defaults,
            IncomingCallQuickReplyHelper.resolveQuickReplies(
                configuredSlots = listOf("Custom 1"),
                defaults = defaults,
                isCustomized = false
            )
        )
        assertEquals(
            listOf("With a client", "Text me"),
            IncomingCallQuickReplyHelper.resolveQuickReplies(
                configuredSlots = listOf("  With a client  ", "with a client", "", "Text me"),
                defaults = defaults,
                isCustomized = true
            )
        )
        assertEquals(
            defaults,
            IncomingCallQuickReplyHelper.resolveQuickReplies(
                configuredSlots = listOf("", "   ", null, ""),
                defaults = defaults,
                isCustomized = true
            )
        )
    }

    @Test
    fun `normalizeForStorage pads to four slots and clears customized flag when empty`() {
        val (customized, slots) = IncomingCallQuickReplyHelper.normalizeForStorage(
            listOf("  Busy now ", "")
        )
        assertTrue(customized)
        assertEquals(listOf("Busy now", "", "", ""), slots)

        val (emptyCustomized, emptySlots) = IncomingCallQuickReplyHelper.normalizeForStorage(
            listOf(" ", "\n", null)
        )
        assertFalse(emptyCustomized)
        assertEquals(listOf("", "", "", ""), emptySlots)
    }
}
