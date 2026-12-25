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
import org.linphone.R

class ProvisioningUrlTest {
    @Test
    fun `https and file urls are accepted as given`() {
        assertEquals("https://pbx.example.com/app/provision?token=AbC", ProvisioningUrl.parse("https://pbx.example.com/app/provision?token=AbC"))
        assertEquals("file:///sdcard/linphonerc.xml", ProvisioningUrl.parse("file:///sdcard/linphonerc.xml"))
        assertEquals("https://pbx.example.com/x", ProvisioningUrl.parse("  https://pbx.example.com/x \n"))
    }

    @Test
    fun `config links become https`() {
        assertEquals("https://pbx.example.com/p?token=AbC", ProvisioningUrl.parse("linphone-config://pbx.example.com/p?token=AbC"))
        assertEquals("https://pbx.example.com/p", ProvisioningUrl.parse("LINPHONE-CONFIG://pbx.example.com/p"))
        assertEquals("https://pbx.example.com/p", ProvisioningUrl.parse("linphone-config:https://pbx.example.com/p"))
        assertEquals("https://pbx.example.com/p", ProvisioningUrl.parse("//pbx.example.com/p"))
    }

    @Test
    fun `only the scheme is lowercased`() {
        assertEquals("https://PBX.example.com/P?token=AbC", ProvisioningUrl.parse("HTTPS://PBX.example.com/P?token=AbC"))
        assertEquals("https://pbx.example.com/p", ProvisioningUrl.parse("linphone-config:HtTpS://pbx.example.com/p"))
    }

    @Test
    fun `other schemes and schemeless input are refused`() {
        assertNull(ProvisioningUrl.parse("http://pbx.example.com/p"))
        assertNull(ProvisioningUrl.parse("linphone-config:http://pbx.example.com/p"))
        assertNull(ProvisioningUrl.parse("pbx.example.com/p"))
        assertNull(ProvisioningUrl.parse("ftp://pbx.example.com/p"))
        assertNull(ProvisioningUrl.parse(""))
    }

    @Test
    fun `failure messages map to toasts`() {
        val https = "https://pbx.example.com/p"
        assertEquals(R.string.remote_provisioning_config_failed_toast, ProvisioningUrl.getProvisioningFailureMessage(null, https))
        assertEquals(R.string.remote_provisioning_config_failed_toast, ProvisioningUrl.getProvisioningFailureMessage("  ", https))
        assertEquals(R.string.remote_provisioning_failed_bad_uri_toast, ProvisioningUrl.getProvisioningFailureMessage("Bad URI", https))
        assertEquals(R.string.remote_provisioning_failed_bad_uri_toast, ProvisioningUrl.getProvisioningFailureMessage("bad uri", null))
        assertEquals(R.string.remote_provisioning_failed_network_toast, ProvisioningUrl.getProvisioningFailureMessage("http error", https))
        assertEquals(R.string.remote_provisioning_failed_network_toast, ProvisioningUrl.getProvisioningFailureMessage("HTTP IO error", https))
        assertEquals(R.string.remote_provisioning_failed_timeout_toast, ProvisioningUrl.getProvisioningFailureMessage(" http timeout ", https))
        assertEquals(R.string.remote_provisioning_failed_auth_toast, ProvisioningUrl.getProvisioningFailureMessage("http auth requested", https))
        assertEquals(R.string.remote_provisioning_failed_invalid_request_toast, ProvisioningUrl.getProvisioningFailureMessage("invalid request", https))
        assertEquals(R.string.remote_provisioning_failed_invalid_config_toast, ProvisioningUrl.getProvisioningFailureMessage("invalid xml", https))
        assertEquals(R.string.remote_provisioning_failed_invalid_config_toast, ProvisioningUrl.getProvisioningFailureMessage("Extra content at the end of the document", https))
    }

    @Test
    fun `an unreadable file is reported as such, not as a bad uri`() {
        assertEquals(
            R.string.remote_provisioning_failed_file_unreadable_toast,
            ProvisioningUrl.getProvisioningFailureMessage("Bad URI", "file:///sdcard/missing.xml")
        )
    }
}
