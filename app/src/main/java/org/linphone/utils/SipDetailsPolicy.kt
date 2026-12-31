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

import kotlin.math.roundToInt

/**
 * The one place that decides whether SIP addresses and call details are shown
 * ([ui] show_sip_details, Settings > Advanced, shared spec sip-address-display.md).
 *
 * Display only: dialing, redial, contact matching and the wire always use the real Address.
 * With show_sip_details off every answer equals the raw upstream preference, so the app
 * behaves exactly as before the toggle existed.
 *
 * Pure Kotlin on purpose so it can be unit tested without a Core.
 */
object SipDetailsPolicy {
    /** hide = hide_sip_addresses AND NOT show_sip_details */
    fun hideSipAddresses(hideSipAddresses: Boolean, showSipDetails: Boolean): Boolean {
        return hideSipAddresses && !showSipDetails
    }

    /** Upstream only_display_sip_uri_username shortens home-domain URIs to the username; details show the full URI */
    fun onlyDisplaySipUriUsername(onlyDisplaySipUriUsername: Boolean, showSipDetails: Boolean): Boolean {
        return onlyDisplaySipUriUsername && !showSipDetails
    }

    /** The toggle forces the advanced call stats rows on without writing [ui] show_advanced_call_stats */
    fun showAdvancedCallStats(showAdvancedCallStats: Boolean, showSipDetails: Boolean): Boolean {
        return showAdvancedCallStats || showSipDetails
    }

    /** TransportType name (Udp, Tcp, Tls, Dtls) as shown: UDP, TCP, TLS, DTLS; "tunnel" appended when SIP rides an-tunnel */
    fun transportLabel(transportName: String?, viaTunnel: Boolean): String {
        val name = transportName?.trim()?.uppercase().orEmpty().ifEmpty { "-" }
        return if (viaTunnel) "$name (tunnel)" else name
    }

    /** MediaEncryption name (None, SRTP, ZRTP, DTLS) as shown */
    fun mediaEncryptionLabel(encryptionName: String?): String {
        val name = encryptionName?.trim().orEmpty()
        return when {
            name.isEmpty() -> "-"
            name.equals("none", ignoreCase = true) -> "None"
            else -> name.uppercase()
        }
    }

    /** liblinphone interarrival jitter is in seconds (RTCP jitter divided by the clock rate) */
    fun jitterMs(seconds: Float): String {
        if (seconds.isNaN() || seconds.isInfinite() || seconds < 0f) return "-"
        return "${(seconds * 1000f).roundToInt()} ms"
    }

    /** Empty values show as "-" so a row never collapses to just its label */
    fun valueOrDash(value: String?): String {
        return value?.trim().orEmpty().ifEmpty { "-" }
    }
}
