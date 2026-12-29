package org.linphone.core

import org.junit.Assert.assertEquals
import org.junit.Test
import org.linphone.core.TunnelMultipathPolicy.Decision

class TunnelMultipathPolicyTest {
    @Test
    fun parsesTheSameValuesAsTheSdk() {
        assertEquals(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.parseMode(null))
        assertEquals(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.parseMode(""))
        assertEquals(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.parseMode("off"))
        assertEquals(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.parseMode("0"))
        assertEquals(TunnelMultipathPolicy.MODE_OFF, TunnelMultipathPolicy.parseMode("both"))
        assertEquals(TunnelMultipathPolicy.MODE_STANDBY, TunnelMultipathPolicy.parseMode("standby"))
        assertEquals(TunnelMultipathPolicy.MODE_STANDBY, TunnelMultipathPolicy.parseMode("1"))
        assertEquals(TunnelMultipathPolicy.MODE_DUPLICATE, TunnelMultipathPolicy.parseMode("duplicate"))
        assertEquals(TunnelMultipathPolicy.MODE_DUPLICATE, TunnelMultipathPolicy.parseMode("Duplicate"))
        assertEquals(TunnelMultipathPolicy.MODE_DUPLICATE, TunnelMultipathPolicy.parseMode(" 2 "))
    }

    @Test
    fun settingsIndexesMapToConfigValues() {
        for (i in TunnelMultipathPolicy.VALUES.indices) {
            assertEquals(i, TunnelMultipathPolicy.parseMode(TunnelMultipathPolicy.valueOf(i)))
        }
        assertEquals("off", TunnelMultipathPolicy.valueOf(-1))
        assertEquals("off", TunnelMultipathPolicy.valueOf(7))
    }

    @Test
    fun decidesPerCall() {
        val d = TunnelMultipathPolicy.MODE_DUPLICATE
        assertEquals(Decision.OFF, TunnelMultipathPolicy.decide(TunnelMultipathPolicy.MODE_OFF, true, true))
        assertEquals(Decision.TUNNEL_NOT_IN_USE, TunnelMultipathPolicy.decide(d, false, true))
        assertEquals(Decision.WAIT_FOR_WIFI, TunnelMultipathPolicy.decide(d, true, false))
        assertEquals(Decision.START, TunnelMultipathPolicy.decide(d, true, true))
        assertEquals(Decision.START, TunnelMultipathPolicy.decide(TunnelMultipathPolicy.MODE_STANDBY, true, true))
    }
}
