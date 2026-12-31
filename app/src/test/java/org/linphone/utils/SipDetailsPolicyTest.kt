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

class SipDetailsPolicyTest {
    @Test
    fun `hide is hide_sip_addresses and not show_sip_details`() {
        // off: the raw preference, as before the toggle existed
        assertTrue(SipDetailsPolicy.hideSipAddresses(hideSipAddresses = true, showSipDetails = false))
        assertFalse(SipDetailsPolicy.hideSipAddresses(hideSipAddresses = false, showSipDetails = false))
        // on: never hidden
        assertFalse(SipDetailsPolicy.hideSipAddresses(hideSipAddresses = true, showSipDetails = true))
        assertFalse(SipDetailsPolicy.hideSipAddresses(hideSipAddresses = false, showSipDetails = true))
    }

    @Test
    fun `username only display is skipped when details are on`() {
        assertTrue(SipDetailsPolicy.onlyDisplaySipUriUsername(onlyDisplaySipUriUsername = true, showSipDetails = false))
        assertFalse(SipDetailsPolicy.onlyDisplaySipUriUsername(onlyDisplaySipUriUsername = false, showSipDetails = false))
        assertFalse(SipDetailsPolicy.onlyDisplaySipUriUsername(onlyDisplaySipUriUsername = true, showSipDetails = true))
        assertFalse(SipDetailsPolicy.onlyDisplaySipUriUsername(onlyDisplaySipUriUsername = false, showSipDetails = true))
    }

    @Test
    fun `details force advanced call stats on without changing them when off`() {
        assertFalse(SipDetailsPolicy.showAdvancedCallStats(showAdvancedCallStats = false, showSipDetails = false))
        assertTrue(SipDetailsPolicy.showAdvancedCallStats(showAdvancedCallStats = true, showSipDetails = false))
        assertTrue(SipDetailsPolicy.showAdvancedCallStats(showAdvancedCallStats = false, showSipDetails = true))
        assertTrue(SipDetailsPolicy.showAdvancedCallStats(showAdvancedCallStats = true, showSipDetails = true))
    }

    @Test
    fun `transport labels`() {
        assertEquals("UDP", SipDetailsPolicy.transportLabel("Udp", false))
        assertEquals("TCP", SipDetailsPolicy.transportLabel("Tcp", false))
        assertEquals("TLS", SipDetailsPolicy.transportLabel("Tls", false))
        assertEquals("DTLS", SipDetailsPolicy.transportLabel("Dtls", false))
        assertEquals("TLS (tunnel)", SipDetailsPolicy.transportLabel("Tls", true))
        assertEquals("-", SipDetailsPolicy.transportLabel(null, false))
    }

    @Test
    fun `media encryption labels`() {
        assertEquals("None", SipDetailsPolicy.mediaEncryptionLabel("None"))
        assertEquals("SRTP", SipDetailsPolicy.mediaEncryptionLabel("SRTP"))
        assertEquals("ZRTP", SipDetailsPolicy.mediaEncryptionLabel("ZRTP"))
        assertEquals("DTLS", SipDetailsPolicy.mediaEncryptionLabel("DTLS"))
        assertEquals("-", SipDetailsPolicy.mediaEncryptionLabel(null))
    }

    @Test
    fun `jitter is seconds shown as milliseconds`() {
        assertEquals("12 ms", SipDetailsPolicy.jitterMs(0.0123f))
        assertEquals("0 ms", SipDetailsPolicy.jitterMs(0f))
        // liblinphone divides by the clock rate, which is 0 before the stream is up
        assertEquals("-", SipDetailsPolicy.jitterMs(Float.NaN))
        assertEquals("-", SipDetailsPolicy.jitterMs(Float.POSITIVE_INFINITY))
        assertEquals("-", SipDetailsPolicy.jitterMs(-1f))
    }

    @Test
    fun `empty values show a dash`() {
        assertEquals("-", SipDetailsPolicy.valueOrDash(null))
        assertEquals("-", SipDetailsPolicy.valueOrDash("  "))
        assertEquals("abc@host", SipDetailsPolicy.valueOrDash("abc@host"))
    }
}
