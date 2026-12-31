package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLogUploadDeferralTest {
    private val wake = AutoLogUploadDeferral.WAKE_QUIET_MS
    private val settle = AutoLogUploadDeferral.CALL_SETTLE_MS
    private val jobDelay = AutoLogUploadDeferral.JOB_START_DELAY_MS

    /** A Core thread handler (and WorkManager) with a clock we move by hand. */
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

        fun count(task: Runnable): Int = tasks.count { it.second === task }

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
     * The uploader as seen by the deferral, like AutoLogUploader: [callsNb] is the Core's call count, an
     * upload "runs" when the gate says 0 (taking whatever was pending along) and is deferred otherwise.
     * The last call released enqueues a job [settle] ms later (WorkManager: it survives a freeze and may
     * run late, on the thaw); like AutoLogUploadWorker it asks [jobDelay] ms after it starts.
     */
    private class Harness {
        val scheduler = FakeScheduler()
        val deferral = AutoLogUploadDeferral({ scheduler.now }, scheduler)
        var callsNb = 0
        val uploads = mutableListOf<Pair<Long, String>>()

        private val workerAsks = Runnable { request("call ended") }
        private val afterCallJob = Runnable {
            scheduler.schedule(AutoLogUploadDeferral.JOB_START_DELAY_MS, workerAsks)
        }

        init {
            deferral.onDue = { reason, done -> request(reason, done) }
        }

        fun request(reason: String, done: ((Boolean) -> Unit)? = null) {
            if (deferral.waitMs(callsNb) != 0L) {
                deferral.defer(reason, callsNb, done)
                return
            }
            var all = reason
            deferral.takePending()?.let { pending ->
                if (!pending.reason.split(" + ").contains(reason)) all = "$reason + ${pending.reason}"
                pending.done?.invoke(true)
            }
            uploads.add(Pair(scheduler.now, all))
            done?.invoke(true)
        }

        fun callStarts() {
            callsNb++
        }

        fun callReleased() {
            callsNb--
            deferral.onCallEnded(callsNb)
            if (callsNb == 0) {
                // unique work, REPLACE
                scheduler.cancel(afterCallJob)
                scheduler.cancel(workerAsks)
                scheduler.schedule(AutoLogUploadDeferral.CALL_SETTLE_MS, afterCallJob)
            }
        }

        /** Timers of the deferral itself, not the after-call job. */
        val deferralTimers: Int
            get() = scheduler.armed - scheduler.count(afterCallJob) - scheduler.count(workerAsks)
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
    fun dailyUploadUnaffectedWhenIdle() {
        val h = idleHarness()
        var result: Boolean? = null
        h.request("daily") { result = it }
        assertEquals(listOf("daily"), h.uploads.map { it.second })
        assertEquals(true, result)
        assertFalse(h.deferral.isPending)
        assertEquals(0, h.deferralTimers)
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
        assertEquals(0, h.deferralTimers)

        h.scheduler.advance(60 * 60_000L)
        assertTrue(h.uploads.isEmpty())

        val endedAt = h.scheduler.now
        h.callReleased()
        h.scheduler.advance(settle + jobDelay - 1)
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(1)
        // the daily and the per-call upload go out as one
        assertEquals(listOf(Pair(endedAt + settle + jobDelay, "call ended + daily")), h.uploads)
    }

    @Test
    fun callEndedUploadRunsAfterTheSettleDelay() {
        val h = idleHarness()
        h.callStarts()
        val endedAt = h.scheduler.now
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf(Pair(endedAt + settle + jobDelay, "call ended")), h.uploads)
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
        h.scheduler.advance(settle + jobDelay)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun callStartingDuringTheSettleDelayWaitsAgain() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(settle / 2)
        h.callStarts() // e.g. a ring group calls again
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended"), h.uploads.map { it.second })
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
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended + daily"), h.uploads.map { it.second })
    }

    @Test
    fun pushDuringACallDoesNotStartATimer() {
        val h = idleHarness()
        h.callStarts()
        h.request("daily")
        h.deferral.onWake()
        assertEquals(0, h.deferralTimers)
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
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
    fun afterCallJobThawedByThePushOfTheNextCallWaits() {
        // 2026-12-31: call released 07:18:36, app frozen 07:18:48, thawed by the push of a call at
        // 08:10:41; the old in-process 20 s timer ran on the thaw and the upload started as the call came in
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(12_000L)
        h.scheduler.freezeThenThaw(52 * 60_000L) // the overdue job is let run by the push
        h.scheduler.advance(100L)
        h.deferral.onWake() // the push reaches the Core before the job asks
        h.scheduler.advance(1_000L)
        h.callStarts() // the INVITE
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        val endedAt = h.scheduler.now
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf(Pair(endedAt + settle + jobDelay, "call ended")), h.uploads)
    }

    @Test
    fun lateTimerCountsAsAWake() {
        // A deferred upload's own timer, frozen with the process and run on the thaw by a push
        val h = idleHarness()
        h.deferral.onWake()
        h.request("daily")
        h.scheduler.freezeThenThaw(52 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(100L)
        h.deferral.onWake()
        h.scheduler.advance(1_000L)
        h.callStarts()
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended + daily"), h.uploads.map { it.second })
    }

    @Test
    fun lateTimerWithNoCallUploadsAfterTheQuietWindow() {
        val h = idleHarness()
        h.deferral.onWake()
        h.request("unmetered network")
        h.scheduler.freezeThenThaw(60 * 60_000L)
        val thawAt = h.scheduler.now
        assertTrue(h.uploads.isEmpty())
        h.scheduler.advance(wake)
        assertEquals(listOf(Pair(thawAt + wake, "unmetered network")), h.uploads)
    }

    @Test
    fun timerOnTimeIsNotAWake() {
        val h = idleHarness()
        h.deferral.onWake()
        h.request("daily")
        // a little late (busy thread) is fine
        h.scheduler.freezeThenThaw(wake + AutoLogUploadDeferral.LATE_TIMER_MS - 1)
        assertEquals(1, h.uploads.size)
    }

    @Test
    fun coreStopReleasesWaitersAndKeepsTheUploadForTheNextStart() {
        val h = idleHarness()
        h.deferral.onWake()
        var result: Boolean? = null
        h.request("daily") { result = it }
        h.deferral.clear() // Core stops (e.g. provisioning applied)
        assertEquals(false, result)
        assertTrue(h.deferral.isPending)
        assertEquals(0, h.deferralTimers)
        h.scheduler.advance(10 * 60_000L)
        assertTrue(h.uploads.isEmpty())
        val startAt = h.scheduler.now
        h.deferral.onWake() // Core started again
        h.scheduler.advance(wake)
        assertEquals(listOf(Pair(startAt + wake, "daily")), h.uploads)
    }

    @Test
    fun anUploadTakesWhatWasPendingAlong() {
        val h = idleHarness()
        h.callStarts()
        var result: Boolean? = null
        h.request("unmetered network") { result = it }
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended + unmetered network"), h.uploads.map { it.second })
        assertEquals(true, result)
        assertFalse(h.deferral.isPending)
        assertEquals(0, h.deferralTimers)
    }

    @Test
    fun sameReasonIsNotRepeated() {
        val h = idleHarness()
        h.callStarts()
        h.callReleased()
        h.callStarts()
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended"), h.uploads.map { it.second })
    }

    @Test
    fun reasonsAreMerged() {
        val h = idleHarness()
        h.callStarts()
        h.request("daily")
        h.request("unmetered network")
        h.request("daily")
        h.callReleased()
        h.scheduler.advance(settle + jobDelay)
        assertEquals(listOf("call ended + daily + unmetered network"), h.uploads.map { it.second })
    }
}
