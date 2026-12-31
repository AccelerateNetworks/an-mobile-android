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
            assertNull(s.multipath())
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
        // /etc/fusionpbx/an-tunnel-default-off: mode=auto + an_multipath=off on every fetch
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
