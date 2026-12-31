package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLogUploadDeferralTest {
    private val wake = AutoLogUploadDeferral.WAKE_QUIET_MS
    private val settle = AutoLogUploadDeferral.CALL_SETTLE_MS

    /** A Core thread handler with a clock we move by hand. */
    private class FakeScheduler : AutoLogUploadDeferral.Scheduler {
        var now = 1_000_000L
        private val tasks = mutableListOf<Pair<Long, Runnable>>()

        override fun schedule(delayMs: Long, task: Runnable) {
            tasks.add(Pair(now + delayMs, task))
        }

        override fun cancel(task: Runnable) {
            tasks.removeAll { it.second === task }
        }

        val armed: Int
            get() = tasks.size

        /** Time passes with the process running: due timers run on time. */
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.filter { it.first <= end }.minByOrNull { it.first } ?: break
                tasks.remove(next)
                now = next.first
                next.second.run()
            }
            now = end
        }

        /** Time passes with the process frozen: nothing runs, then whatever was due runs at once. */
        fun freezeThenThaw(ms: Long) {
            now += ms
            val due = tasks.filter { it.first <= now }
            tasks.removeAll(due)
            due.forEach { it.second.run() }
        }
    }

    /**
     * The uploader as seen by the deferral: [callsNb] is the Core's call count, an upload "runs" when the
     * gate says 0 and is deferred otherwise, like AutoLogUploader.uploadIfAllowed.
     */
    private class Harness {
        val scheduler = FakeScheduler()
        val deferral = AutoLogUploadDeferral({ scheduler.now }, scheduler)
        var callsNb = 0
        val uploads = mutableListOf<Pair<Long, String>>()

        init {
            deferral.onDue = { reason, done -> request(reason, done) }
        }

        fun request(reason: String, done: ((Boolean) -> Unit)? = null) {
            if (deferral.waitMs(callsNb) != 0L) {
                deferral.defer(reason, callsNb, done)
                return
            }
            uploads.add(Pair(scheduler.now, reason))
            done?.invoke(true)
        }

        fun callStarts() {
            callsNb++
        }

        fun callReleased() {
            callsNb--
            deferral.onCallEnded(callsNb)
            deferral.defer("call ended", callsNb, null)
        }
    }

    private fun idleHarness(): Harness {
        // Started long ago, nothing since
        val h = Harness()
        h.deferral.onWake()
        h.scheduler.advance(10 * 60_000L)
        return h
    }

    @Test
    fun uploadsAtOnceWhenNothingHappened() {
        val h = Harness()
        assertEquals(0L, h.deferral.waitMs(0))
        h.request("daily")
        assertEquals(listOf("daily"), h.uploads.map { it.second })
    }

    @Test
    fun anyCallHoldsTheUploadUntilItEndsPlusSettle() {
        val h = idleHarness()
        h.callStarts() // ringing, early media, outgoing, connected or paused: all count
        assertEquals(AutoLogUploadDeferral.WAIT_FOR_CALLS, h.deferral.waitMs(h.callsNb))
        var result: Boolean? = null
        h.request("daily") { result = it }
        assertTrue(h.uploads.isEmpty())
        // a worker waiting on it isn't kept alive for the whole call
        assertEquals(true, result)
        assertEquals(0, h.scheduler.armed)

        h.scheduler.advance(60 * 60_000L)
        assertTrue(h.uploads.isEmpty())

        val endedAt = h.scheduler.now
        h.callReleased()
        h.scheduler.advance(settle - 1)
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(1)
        assertEquals(1, h.uploads.size)
        assertEquals(endedAt + settle, h.uploads[0].first)
        // the daily and the per-call upload go out as one
        assertEquals("daily + call ended", h.uploads[0].second)
    }

    @Test
    fun callEndedUploadRunsAfterTheSettleDelay() {
        val h = idleHarness()
        h.callStarts()
        val endedAt = h.scheduler.now
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(listOf(Pair(endedAt + settle, "call ended")), h.uploads)
    }

    @Test
    fun secondCallKeepsWaitingUntilTheLastOneEnds() {
        val h = idleHarness()
        h.callStarts()
        h.callStarts()
        h.callReleased() // one call left
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun callStartingDuringTheSettleDelayWaitsAgain() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(settle / 2)
        h.callStarts() // e.g. a ring group calls again
        h.scheduler.advance(settle)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun pushHoldsUploadsForTheQuietWindow() {
        val h = idleHarness()
        val pushAt = h.scheduler.now
        h.deferral.onWake()
        h.request("unmetered network")
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(wake)
        assertEquals(listOf(Pair(pushAt + wake, "unmetered network")), h.uploads)
    }

    @Test
    fun pushThenIncomingCallWaitsForTheCall() {
        val h = idleHarness()
        h.deferral.onWake() // push
        var result: Boolean? = null
        h.request("daily") { result = it }
        assertEquals(null, result) // the worker keeps waiting for the short delay
        h.scheduler.advance(2_000L)
        h.callStarts() // the INVITE arrives
        h.scheduler.advance(wake)
        assertTrue(h.uploads.isEmpty())
        assertEquals(true, result) // released once a call holds it up
        h.scheduler.advance(5 * 60_000L)
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun appStartCountsAsAWake() {
        val h = Harness()
        h.deferral.onWake() // Core start, maybe from a push
        h.request("daily")
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(wake)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun timerRunningLateAfterAFreezeCountsAsAWake() {
        // 2026-12-31: call released 07:18:36, app frozen 07:18:48, thawed by a push for a call at 08:10:41;
        // the old 20 s timer ran on the thaw and the upload started while the call was arriving
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(12_000L)
        h.scheduler.freezeThenThaw(52 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        val thawAt = h.scheduler.now
        // push handled 0.1 s later, INVITE 1 s later
        h.scheduler.advance(100L)
        h.deferral.onWake()
        h.scheduler.advance(1_000L)
        h.callStarts()
        h.scheduler.advance(wake)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(1, h.uploads.size)
        assertTrue(h.uploads[0].first > thawAt + wake)
    }

    @Test
    fun lateTimerWithNoCallUploadsAfterTheQuietWindow() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.scheduler.freezeThenThaw(60 * 60_000L)
        val thawAt = h.scheduler.now
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(wake)
        assertEquals(listOf(Pair(thawAt + wake, "call ended")), h.uploads)
    }

    @Test
    fun timerOnTimeIsNotAWake() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        // a little late (busy thread) is fine
        h.scheduler.freezeThenThaw(settle + AutoLogUploadDeferral.LATE_TIMER_MS - 1)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun dailyUploadUnaffectedWhenIdle() {
        val h = idleHarness()
        var result: Boolean? = null
        h.request("daily") { result = it }
        assertEquals(listOf("daily"), h.uploads.map { it.second })
        assertEquals(true, result)
        assertFalse(h.deferral.isPending)
    }

    @Test
    fun coreStopReleasesWaitersAndKeepsTheUploadForTheNextStart() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        var result: Boolean? = null
        h.request("daily") { result = it }
        h.deferral.clear() // Core stops (e.g. provisioning applied after the call)
        assertEquals(false, result)
        assertEquals(0, h.scheduler.armed)
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        val startAt = h.scheduler.now
        h.deferral.onWake() // Core started again
        h.scheduler.advance(wake)
        assertEquals(listOf(Pair(startAt + wake, "call ended + daily")), h.uploads)
    }

    @Test
    fun pushDuringACallDoesNotStartATimer() {
        val h = idleHarness()
        h.callStarts()
        h.request("daily")
        h.deferral.onWake()
        assertEquals(0, h.scheduler.armed)
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun sameReasonIsNotRepeated() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(settle)
        assertEquals(listOf("call ended"), h.uploads.map { it.second })
    }
}
