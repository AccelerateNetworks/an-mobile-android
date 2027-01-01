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
package org.linphone.ui.main.settings.ringpriority

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list, its wording and the value checks, against the vectors shared by the Android, iOS and desktop apps. */
class RingPriorityTest {
    private val vectors: JSONObject by lazy {
        val raw = checkNotNull(javaClass.classLoader?.getResourceAsStream("ring_priority_vectors.json")) {
            "Missing shared ring_priority_vectors.json"
        }.bufferedReader().use { it.readText() }
        JSONObject(raw)
    }

    private fun devices(array: JSONArray): List<RingPriority.Device> = (0 until array.length()).map {
        val d = array.getJSONObject(it)
        RingPriority.Device(
            id = d.optString("id"),
            deviceClass = d.optString("class"),
            name = d.optString("name"),
            thisDevice = d.optBoolean("this_device"),
            online = d.optBoolean("online", true)
        )
    }

    @Test
    fun everySharedCaseGivesTheSameListAndLine() {
        val cases = vectors.getJSONArray("cases")
        assertEquals(13, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val ringFirst = c.getString("ring_first")
            val othersAfter = c.get("others_after")
            val list = devices(c.getJSONArray("devices"))
            val expected = c.getJSONArray("rows").let { rows ->
                (0 until rows.length()).map {
                    val r = rows.getJSONObject(it)
                    RingPriority.Row(
                        r.getString("label"),
                        r.getString("value"),
                        r.getString("secondary"),
                        r.getString("section") == "more"
                    )
                }
            }
            assertEquals(name, expected, RingPriority.rows(ringFirst, list))
            assertEquals(name, c.getString("explanation"), RingPriority.explain(ringFirst, othersAfter, list))
            assertEquals(name, c.getBoolean("more_expanded"), RingPriority.moreExpanded(ringFirst))
            assertEquals(name, c.getBoolean("delay_enabled"), RingPriority.delayEnabled(ringFirst))
        }
    }

    @Test
    fun onlyAllowedValuesPass() {
        val api = vectors.getJSONObject("api")
        val rfOk = api.getJSONArray("ring_first_valid")
        for (i in 0 until rfOk.length()) assertTrue(rfOk.getString(i), RingPriority.isValidRingFirst(rfOk.getString(i)))
        val rfBad = api.getJSONArray("ring_first_invalid")
        for (i in 0 until rfBad.length()) assertFalse(rfBad.getString(i), RingPriority.isValidRingFirst(rfBad.getString(i)))
        val oaOk = api.getJSONArray("others_after_valid")
        for (i in 0 until oaOk.length()) assertTrue("${oaOk.get(i)}", RingPriority.isValidOthersAfter(oaOk.get(i)))
        val oaBad = api.getJSONArray("others_after_invalid")
        for (i in 0 until oaBad.length()) {
            val v = oaBad.get(i).takeUnless { it == JSONObject.NULL }
            assertFalse("$v", RingPriority.isValidOthersAfter(v))
        }
    }

    @Test
    fun nameUrlAndNames() {
        val api = vectors.getJSONObject("api")
        val urls = api.getJSONArray("name_url")
        for (i in 0 until urls.length()) {
            val pair = urls.getJSONArray(i)
            assertEquals(pair.getString(1), RingPriority.nameUrl(pair.getString(0)))
        }
        val names = api.getJSONArray("names")
        for (i in 0 until names.length()) {
            val pair = names.getJSONArray(i)
            assertEquals(pair.getString(1), RingPriority.normalizeName(pair.getString(0)))
        }
        // an emoji at the 40th character is not cut in half
        val emoji = "A".repeat(39) + "\uD83D\uDE00"
        assertEquals("A".repeat(39), RingPriority.normalizeName(emoji))
    }

    @Test
    fun tabletFromSmallestWidth() {
        assertEquals("phone", RingPriority.deviceClassForSmallestWidth(360))
        assertEquals("phone", RingPriority.deviceClassForSmallestWidth(599))
        assertEquals("tablet", RingPriority.deviceClassForSmallestWidth(600))
        assertEquals("tablet", RingPriority.deviceClassForSmallestWidth(800))
    }

    @Test
    fun onlyTabletsMarkTheirUserAgent() {
        assertEquals(" an-dev/tablet", RingPriority.userAgentToken("tablet"))
        assertEquals("", RingPriority.userAgentToken("phone"))
    }

    @Test
    fun contactParameterKeepsOthersAndIsNeverDoubled() {
        assertEquals("an-dev=phone", RingPriority.contactParametersWithDevice(null, "phone"))
        assertEquals("an-dev=phone", RingPriority.contactParametersWithDevice("", "phone"))
        assertEquals("+foo=1;an-dev=tablet", RingPriority.contactParametersWithDevice("+foo=1", "tablet"))
        assertEquals("x=1;an-dev=tablet", RingPriority.contactParametersWithDevice("an-dev=phone;x=1", "tablet"))
        // already right: same string back, so nothing is written and no REGISTER is caused
        assertEquals("x=1;an-dev=phone", RingPriority.contactParametersWithDevice("x=1;an-dev=phone", "phone"))
        assertEquals("an-dev=phone", RingPriority.contactParametersWithDevice("AN-DEV=tablet;;", "phone"))
    }

    @Test
    fun saveErrorsAreWordedPerCause() {
        assertEquals("Couldn't save. Check your connection and try again.", RingPriority.saveErrorText(null))
        assertEquals("Couldn't save: unexpected answer from the server.", RingPriority.saveErrorText(0))
        assertEquals("The server didn't accept this choice.", RingPriority.saveErrorText(400))
        assertEquals("This device isn't allowed to change this setting.", RingPriority.saveErrorText(401))
        assertEquals("This device isn't allowed to change this setting.", RingPriority.saveErrorText(403))
        assertEquals("Too many changes. Try again in a minute.", RingPriority.saveErrorText(429))
        assertEquals(
            "Your administrator set up ringing for this extension, so it can't be changed here.",
            RingPriority.saveErrorText(409)
        )
        assertEquals("Couldn't save (error 500). Try again later.", RingPriority.saveErrorText(500))
    }
}
