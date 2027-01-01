package org.linphone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.TunnelModeChoice.Outcome

class TunnelModeChoiceTest {
    private class MapStore : TunnelModeChoice.Store {
        val map = HashMap<String, String>()

        override fun get(section: String, key: String): String? = map["$section/$key"]

        override fun set(section: String, key: String, value: String) {
            map["$section/$key"] = value
        }

        override fun remove(section: String, key: String) {
            map.remove("$section/$key")
        }

        fun mode() = map["tunnel/mode"]

        fun multipath() = map["tunnel/an_multipath"]

        fun user() = map["app/an_tunnel_mode_user"]

        fun held() = map["app/an_tunnel_multipath_held"]

        /** What liblinphone does with a served payload: every key in it is written, nothing else changes. */
        fun serve(vararg entries: Pair<String, String>) {
            for ((k, v) in entries) map[k] = v
        }
    }

    private fun picked(mode: String, multipath: String? = "duplicate"): MapStore {
        val s = MapStore()
        s.map["tunnel/mode"] = mode
        if (multipath != null) s.map["tunnel/an_multipath"] = multipath
        TunnelModeChoice.remember(s, mode)
        return s
    }

    @Test
    fun parsesTheSameWordsAsTheSdk() {
        assertEquals("enable", TunnelModeChoice.normalize(" Enable "))
        assertEquals("disable", TunnelModeChoice.normalize("disable"))
        assertEquals("auto", TunnelModeChoice.normalize("auto"))
        assertNull(TunnelModeChoice.normalize("always"))
        assertNull(TunnelModeChoice.normalize(""))
        assertNull(TunnelModeChoice.normalize(null))
        for (i in TunnelModeChoice.MODES.indices) {
            assertEquals(i, TunnelModeChoice.indexOf(TunnelModeChoice.modeOf(i)))
        }
        // Tunnel.Mode order: Disable, Enable, Auto
        assertEquals("disable", TunnelModeChoice.modeOf(0))
        assertEquals("enable", TunnelModeChoice.modeOf(1))
        assertEquals("auto", TunnelModeChoice.modeOf(2))
    }

    @Test
    fun withoutAChoiceTheProvisionedModeApplies() {
        val s = MapStore()
        s.map["tunnel/mode"] = "enable"
        s.map["tunnel/an_multipath"] = "duplicate"
        assertFalse(TunnelModeChoice.beforeFetch(s))
        assertEquals("duplicate", s.multipath()) // nothing held
        s.serve("tunnel/mode" to "auto")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("duplicate", s.multipath())
        assertNull(s.user())
    }

    @Test
    fun aChoiceSurvivesTheDefaultSentAtEveryStart() {
        val s = picked("enable")
        repeat(3) {
            assertTrue(TunnelModeChoice.beforeFetch(s))
            assertEquals("duplicate", s.multipath()) // stays in place: calls during the fetch keep it
            assertEquals("duplicate", s.held())
            // baseline payload: server_addresses, mode=auto, verify_cert, sip; no an_multipath
            s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
            assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
            assertEquals("enable", s.mode())
            assertEquals("duplicate", s.multipath())
            assertNull(s.held())
            assertEquals("enable", s.user())
        }
    }

    @Test
    fun aPayloadWithoutModeChangesNothing() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/sip" to "1")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("enable", s.mode())
        assertEquals("duplicate", s.multipath())
    }

    @Test
    fun anAutoChoiceBeatsTheOneTimeAlwaysDefault() {
        val s = picked("auto", multipath = "off")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/mode" to "enable", "tunnel/an_multipath" to "duplicate")
        assertEquals(Outcome.Kept("auto", "enable"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("off", s.multipath()) // the device's own value, not the default
    }

    @Test
    fun theRollbackWinsAndDropsTheChoice() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        // the server's tunnel rollback: mode=auto + an_multipath=off on every fetch
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "off")
        assertEquals(Outcome.RolledBack("enable"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("off", s.multipath())
        assertNull(s.user())
        assertNull(s.held())
        // next start: no choice left, the provisioned mode keeps applying
        assertFalse(TunnelModeChoice.beforeFetch(s))
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "off")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
    }

    @Test
    fun theRollbackIsSeenEvenWhenMultipathWasAlreadyOff() {
        val s = picked("enable", multipath = "off")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "Off")
        assertEquals(Outcome.RolledBack("enable"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertNull(s.user())
    }

    @Test
    fun theServerCanDropTheChoiceItself() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/mode" to "auto", "app/an_tunnel_mode_user" to "")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("duplicate", s.multipath())
        assertFalse(TunnelModeChoice.beforeFetch(s))
    }

    @Test
    fun theServerDroppingTheChoiceWithTheRollbackKeepsMultipathOff() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "off", "app/an_tunnel_mode_user" to "")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("off", s.multipath())
        assertNull(s.user())
    }

    @Test
    fun aFailedOrSkippedFetchPutsMultipathBack() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = false))
        assertEquals("duplicate", s.multipath())
        assertEquals("enable", s.mode())
        assertEquals("enable", s.user())
        assertNull(s.held())
    }

    @Test
    fun aMissingMultipathStaysMissing() {
        val s = picked("enable", multipath = null)
        TunnelModeChoice.beforeFetch(s)
        assertEquals(TunnelModeChoice.ABSENT, s.held())
        s.serve("tunnel/mode" to "auto")
        TunnelModeChoice.afterFetch(s, applied = true)
        assertNull(s.multipath())
        assertFalse(s.map.containsKey("tunnel/an_multipath"))
        TunnelModeChoice.beforeFetch(s)
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = false))
        assertFalse(s.map.containsKey("tunnel/an_multipath"))
    }

    @Test
    fun aFetchCutShortIsRecoveredAtTheNextStart() {
        val s = picked("enable", multipath = "standby")
        TunnelModeChoice.beforeFetch(s)
        // app killed before the fetch's result
        assertTrue(TunnelModeChoice.recover(s))
        assertEquals("standby", s.multipath())
        assertNull(s.held())
        assertFalse(TunnelModeChoice.recover(s))
        // beforeFetch recovers by itself and holds the right value again
        TunnelModeChoice.beforeFetch(s)
        TunnelModeChoice.beforeFetch(s)
        assertEquals("standby", s.held())
        TunnelModeChoice.afterFetch(s, applied = false)
        assertEquals("standby", s.multipath())
    }

    /** What Settings shows for an_multipath when it opens, and writes back when it is left. */
    private fun settingsOpens(s: MapStore): String = TunnelMultipathPolicy.valueOf(
        TunnelMultipathPolicy.parseMode(TunnelModeChoice.multipath(s))
    )

    @Test
    fun settingsOpenedDuringTheFetchShowsTheHeldValue() {
        val s = picked("enable")
        assertEquals("duplicate", TunnelModeChoice.multipath(s))
        assertFalse(TunnelModeChoice.isMultipathHeld(s))
        TunnelModeChoice.beforeFetch(s)
        assertEquals("duplicate", s.multipath()) // the live key stays in place
        assertTrue(TunnelModeChoice.isMultipathHeld(s))
        assertEquals("duplicate", TunnelModeChoice.multipath(s))
        assertEquals("duplicate", settingsOpens(s))
        // nothing held when the key did not exist: shown as off, as before
        val absent = picked("enable", multipath = null)
        TunnelModeChoice.beforeFetch(absent)
        assertEquals(TunnelModeChoice.ABSENT, absent.held())
        assertNull(TunnelModeChoice.multipath(absent))
        assertEquals("off", settingsOpens(absent))
    }

    @Test
    fun settingsLeftDuringTheFetchKeepsThePickAndMultipath() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        // Settings opened and left while the fetch runs: its pause writes what it showed
        val shown = settingsOpens(s)
        assertTrue(TunnelModeChoice.setMultipath(s, shown))
        assertEquals("duplicate", s.multipath()) // the live key follows the held value, never off
        assertEquals("duplicate", s.held())
        s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
        assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("enable", s.mode())
        assertEquals("duplicate", s.multipath())
        assertEquals("enable", s.user())
        assertNull(s.held())
    }

    @Test
    fun settingsLeftAfterTheFetchKeepsMultipath() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        val shown = settingsOpens(s) // opened during the fetch
        s.serve("tunnel/mode" to "auto")
        assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
        // left after it: the write goes to the live key, with the value the user had
        assertFalse(TunnelModeChoice.setMultipath(s, shown))
        assertEquals("duplicate", s.multipath())
        assertEquals("enable", s.user())
        assertTrue(TunnelModeChoice.beforeFetch(s))
        assertEquals("duplicate", s.held())
    }

    @Test
    fun offPickedInSettingsDuringTheFetchIsNotTakenForTheRollback() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        // the user really turns multipath off while the fetch runs
        assertTrue(TunnelModeChoice.setMultipath(s, "off"))
        assertNull(s.multipath())
        s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
        assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("enable", s.user())
        assertEquals("enable", s.mode())
        assertEquals("off", s.multipath()) // the user's own value
    }

    @Test
    fun theRollbackStillWinsOverASettingsWriteDuringTheFetch() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        TunnelModeChoice.setMultipath(s, settingsOpens(s))
        // the fetch itself sends the rollback
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "off")
        assertEquals(Outcome.RolledBack("enable"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("off", s.multipath())
        assertNull(s.user())
        assertNull(s.held())
    }

    @Test
    fun aSettingsWriteDuringAFetchCutShortIsWhatComesBack() {
        val s = picked("enable", multipath = "duplicate")
        TunnelModeChoice.beforeFetch(s)
        TunnelModeChoice.setMultipath(s, "standby")
        // app killed before the fetch's result
        assertTrue(TunnelModeChoice.recover(s))
        assertEquals("standby", s.multipath())
        assertNull(s.held())
        // a failed fetch puts it back too
        TunnelModeChoice.beforeFetch(s)
        TunnelModeChoice.setMultipath(s, "duplicate")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = false))
        assertEquals("duplicate", s.multipath())
    }

    @Test
    fun withoutAHoldSettingsWritesTheLiveKey() {
        val s = MapStore()
        s.map["tunnel/an_multipath"] = "standby"
        assertFalse(TunnelModeChoice.beforeFetch(s)) // never picked: nothing held
        assertEquals("standby", TunnelModeChoice.multipath(s))
        assertFalse(TunnelModeChoice.setMultipath(s, "duplicate"))
        assertEquals("duplicate", s.multipath())
        assertNull(s.held())
    }

    /** What a call start reads: the SDK reads the live key, the app reads through TunnelModeChoice.multipath. */
    private fun callSees(s: MapStore): Pair<Int, Int> = Pair(
        TunnelMultipathPolicy.parseMode(s.multipath()),
        TunnelMultipathPolicy.parseMode(TunnelModeChoice.multipath(s))
    )

    @Test
    fun aCallDuringTheFetchUsesTheUserMultipath() {
        for (value in listOf("duplicate", "standby")) {
            val s = picked("enable", multipath = value)
            assertTrue(TunnelModeChoice.beforeFetch(s))
            assertTrue(TunnelModeChoice.isMultipathHeld(s))
            val mode = TunnelMultipathPolicy.parseMode(value)
            assertEquals(Pair(mode, mode), callSees(s))
            s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
            assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
            assertEquals(value, s.multipath())
            assertEquals(Pair(mode, mode), callSees(s))
        }
    }

    @Test
    fun anOffValueIsTakenOutDuringTheFetchAndComesBack() {
        for (value in listOf("off", "Off", "0")) {
            val s = picked("enable", multipath = value)
            TunnelModeChoice.beforeFetch(s)
            assertFalse(s.map.containsKey("tunnel/an_multipath")) // never off in the live key during the hold
            assertEquals(value, s.held())
            assertEquals(value, TunnelModeChoice.multipath(s))
            assertEquals(Pair(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.MODE_OFF), callSees(s))
            s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
            assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
            assertEquals(value, s.multipath())
            assertEquals("enable", s.user())
        }
    }

    @Test
    fun settingsChangesDuringTheFetchReachTheLiveKeyButNeverAsOff() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        assertTrue(TunnelModeChoice.setMultipath(s, "standby"))
        assertEquals("standby", s.multipath())
        assertEquals("standby", s.held())
        assertTrue(TunnelModeChoice.setMultipath(s, "off"))
        assertFalse(s.map.containsKey("tunnel/an_multipath"))
        assertEquals("off", s.held())
        assertEquals(Pair(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.MODE_OFF), callSees(s))
        assertTrue(TunnelModeChoice.setMultipath(s, "duplicate"))
        assertEquals("duplicate", s.multipath())
        s.serve("tunnel/mode" to "auto", "tunnel/sip" to "1")
        assertEquals(Outcome.Kept("enable", "auto"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("duplicate", s.multipath())
        assertNull(s.held())
    }

    @Test
    fun theRollbackStillWinsOverAStandbyPickedDuringTheFetch() {
        val s = picked("enable")
        TunnelModeChoice.beforeFetch(s)
        TunnelModeChoice.setMultipath(s, "standby")
        s.serve("tunnel/mode" to "auto", "tunnel/an_multipath" to "off")
        assertEquals(Outcome.RolledBack("enable"), TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        assertEquals("off", s.multipath())
        assertNull(s.user())
    }

    @Test
    fun theOneTimeDuplicateDefaultDoesNotReplaceAStandbyValue() {
        val s = picked("enable", multipath = "standby")
        TunnelModeChoice.beforeFetch(s)
        s.serve("tunnel/mode" to "enable", "tunnel/an_multipath" to "duplicate")
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("standby", s.multipath())
        assertEquals("enable", s.user())
    }

    @Test
    fun aFetchCutShortKeepsTheValueThatStayedInPlace() {
        val s = picked("enable", multipath = "duplicate")
        TunnelModeChoice.beforeFetch(s)
        // app killed before the fetch's result: the live key already holds the user's value
        assertTrue(TunnelModeChoice.recover(s))
        assertEquals("duplicate", s.multipath())
        assertNull(s.held())
        assertEquals("enable", s.user())
    }

    @Test
    fun anUnknownStoredChoiceIsIgnored() {
        val s = MapStore()
        s.map["tunnel/mode"] = "auto"
        s.map["app/an_tunnel_mode_user"] = "always"
        assertFalse(TunnelModeChoice.beforeFetch(s))
        assertEquals(Outcome.Unchanged, TunnelModeChoice.afterFetch(s, applied = true))
        assertEquals("auto", s.mode())
        TunnelModeChoice.remember(s, "bogus")
        assertEquals("always", s.user())
    }
}
