package org.linphone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HangUpNetworkHoldTest {
    private val max = HangUpNetworkHold.MAX_HOLD_MS

    @Test
    fun noCallEndingMeansNoHold() {
        val hold = HangUpNetworkHold()
        assertEquals(0L, hold.holdUntil(now = 1000, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun networkChangeRightAfterHangUpWaitsForTheBye() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        // VPN becomes the default network 200 ms after End, the Wi-Fi under it is still up
        assertEquals(1000 + max, hold.holdUntil(now = 1200, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun releasedEndsTheHold() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        assertTrue(hold.onCallReleased("call-1"))
        assertEquals(0L, hold.holdUntil(now = 1200, liveCalls = 0, oldNetworkUp = true))
        // a second Released (or one for a call never seen ending) changes nothing
        assertFalse(hold.onCallReleased("call-1"))
        assertFalse(hold.onCallReleased("other"))
    }

    @Test
    fun oldNetworkGoneMeansNoHold() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        // nothing can go out on a network that is gone: reset at once
        assertEquals(0L, hold.holdUntil(now = 1200, liveCalls = 0, oldNetworkUp = false))
    }

    @Test
    fun liveCallMeansNoHold() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        // the reset is what moves the live call to the new network
        assertEquals(0L, hold.holdUntil(now = 1200, liveCalls = 1, oldNetworkUp = true))
        // once that call is gone too, the first one's hold still applies
        assertEquals(1000 + max, hold.holdUntil(now = 1300, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun holdIsBoundedEvenWithoutReleased() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        assertEquals(1000 + max, hold.holdUntil(now = 1000 + max - 1, liveCalls = 0, oldNetworkUp = true))
        assertEquals(0L, hold.holdUntil(now = 1000 + max, liveCalls = 0, oldNetworkUp = true))
        // the expired entry is dropped, it doesn't come back
        assertEquals(0L, hold.holdUntil(now = 1000 + max + 10, liveCalls = 0, oldNetworkUp = true))
        assertFalse(hold.onCallReleased("call-1"))
    }

    @Test
    fun latestEndingCallSetsTheEnd() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        hold.onCallEnding("call-2", now = 3000)
        assertEquals(3000 + max, hold.holdUntil(now = 3100, liveCalls = 0, oldNetworkUp = true))
        hold.onCallReleased("call-2")
        assertEquals(1000 + max, hold.holdUntil(now = 3200, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun endThenErrorKeepsTheFirstTime() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        hold.onCallEnding("call-1", now = 4000)
        assertEquals(1000 + max, hold.holdUntil(now = 4100, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun callWithoutCallIdIsNotWaitedFor() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("", now = 1000)
        assertEquals(0L, hold.holdUntil(now = 1200, liveCalls = 0, oldNetworkUp = true))
    }

    @Test
    fun clearDropsEverything() {
        val hold = HangUpNetworkHold()
        hold.onCallEnding("call-1", now = 1000)
        hold.clear()
        assertEquals(0L, hold.holdUntil(now = 1200, liveCalls = 0, oldNetworkUp = true))
    }
}
