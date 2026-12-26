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

class ConfigChangesTest {
    private val before = "[misc]\nconfig-uri=https://example.org/p.xml\n\n[proxy_0]\nreg_identity=sip:101@example.org\nreg_expires=600\n"

    @Test
    fun `same config fetched again changes nothing`() {
        assertEquals(emptyList<String>(), ConfigChanges.changedKeys(before, before))
    }

    @Test
    fun `changed, added and removed keys are named without their values`() {
        val after = "[misc]\nconfig-uri=https://example.org/p.xml\n[proxy_0]\nreg_identity=sip:101@example.org\nreg_expires=3600\n" +
            "[proxy_1]\nreg_identity=sip:102@example.org\n"
        assertEquals(listOf("proxy_0/reg_expires", "proxy_1/reg_identity"), ConfigChanges.changedKeys(before, after))
        assertEquals(listOf("misc/config-uri"), ConfigChanges.changedKeys(before, before.replace("config-uri=https://example.org/p.xml\n", "")))
    }
}
