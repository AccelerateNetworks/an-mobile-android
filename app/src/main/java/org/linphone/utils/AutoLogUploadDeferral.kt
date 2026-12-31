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

/**
 * Keeps automatic log uploads away from calls. An upload waits:
 * - while any call exists (ringing, early media, outgoing, connected, paused...);
 * - [callSettleMs] after the last call ended (the caller asks again then, see [onCallEnded]);
 * - [wakeQuietMs] after the app woke up: Core start, a push, or the process coming back from a freeze
 *   (seen as one of our timers running far later than asked), because an incoming call's INVITE
 *   follows its push by a few seconds.
 *
 * A deferred upload stays pending and runs by itself once its timer allows it ([onDue] gets its reason
 * and the callers' callbacks), or goes with the next upload that starts ([takePending]). Callers waiting
 * on a timer keep waiting (the WorkManager job stays alive meanwhile); once a call holds it up they get
 * true at once and the upload goes with the request that follows the call.
 *
 * Not thread safe: use from the Core thread only. [clock] must keep counting in deep sleep
 * (SystemClock.elapsedRealtime).
 */
class AutoLogUploadDeferral(
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    private val log: (String) -> Unit = {},
    private val wakeQuietMs: Long = WAKE_QUIET_MS,
    private val callSettleMs: Long = CALL_SETTLE_MS
) {
    interface Scheduler {
        fun schedule(delayMs: Long, task: Runnable)

        fun cancel(task: Runnable)
    }

    companion object {
        // The network monitor also lets the app use the network for 30 s after a push
        const val WAKE_QUIET_MS = 30_000L
        const val CALL_SETTLE_MS = 30_000L

        // A timer at least this late means the process was frozen or the phone slept: something
        // (often a push for a call) just woke it
        const val LATE_TIMER_MS = 5_000L

        // A WorkManager job can be let run by the very push that thaws the app for a call: the job waits
        // this long before asking, so that push reaches the Core (and [onWake]) first
        const val JOB_START_DELAY_MS = 3_000L

        /** [waitMs]: a call exists, wait for the last one to end. */
        const val WAIT_FOR_CALLS = -1L
    }

    /** A deferred upload: what it was for, and the callers waiting on it (null when none). */
    class Pending(val reason: String, val done: ((Boolean) -> Unit)?)

    var onDue: ((reason: String, done: ((Boolean) -> Unit)?) -> Unit)? = null

    private var lastWakeMs: Long? = null
    private var lastCallEndMs: Long? = null

    private var pendingReason: String? = null
    private val pendingWaiters = arrayListOf<(Boolean) -> Unit>()

    private var timerArmed = false
    private var waitingForCalls = false
    private var dueAtMs = 0L
    private val check = Runnable { onTimer() }

    val isPending: Boolean
        get() = pendingReason != null

    /** 0 = may upload now, [WAIT_FOR_CALLS] = a call exists, otherwise how long to wait. */
    fun waitMs(callsNb: Int): Long {
        if (callsNb > 0) return WAIT_FOR_CALLS
        val now = clock()
        var until = Long.MIN_VALUE
        lastWakeMs?.let { until = maxOf(until, it + wakeQuietMs) }
        lastCallEndMs?.let { until = maxOf(until, it + callSettleMs) }
        return if (until == Long.MIN_VALUE) 0L else maxOf(0L, until - now)
    }

    /** Keeps an upload for later; [waitMs] must have said it can't run now. */
    fun defer(reason: String, callsNb: Int, done: ((Boolean) -> Unit)?) {
        val current = pendingReason
        pendingReason = when {
            current == null -> reason
            current.split(" + ").contains(reason) -> current
            else -> "$current + $reason"
        }
        done?.let { pendingWaiters.add(it) }
        reschedule(callsNb)
    }

    /** Core start or push received. */
    fun onWake() {
        lastWakeMs = clock()
        // Not while waiting for calls: their end picks it up
        if (isPending && !waitingForCalls) arm(waitMs(0))
    }

    /**
     * Any call ended; [callsNb] is how many are left. What waits for the calls stays parked: the caller
     * asks again [callSettleMs] after the last call (AutoLogUploader's after-call job), and that request
     * takes it along, so the two never make two uploads.
     */
    fun onCallEnded(callsNb: Int) {
        if (callsNb == 0) lastCallEndMs = clock()
    }

    /**
     * The Core stops: callers get false (their job tries again later). The upload itself stays pending
     * and is timed again by the next [onWake] (Core start).
     */
    fun clear() {
        disarm()
        waitingForCalls = false
        releaseWaiters(false)
    }

    private fun reschedule(callsNb: Int) {
        val wait = waitMs(callsNb)
        if (wait == WAIT_FOR_CALLS) {
            // Nothing to time: onCallEnded picks it up again. A worker needn't stay alive for the call.
            disarm()
            waitingForCalls = true
            releaseWaiters(true)
        } else {
            arm(wait)
        }
    }

    private fun arm(delayMs: Long) {
        disarm()
        waitingForCalls = false
        timerArmed = true
        dueAtMs = clock() + delayMs
        scheduler.schedule(delayMs, check)
    }

    private fun disarm() {
        if (timerArmed) scheduler.cancel(check)
        timerArmed = false
    }

    /**
     * An upload is starting anyway: it sends the same logs, so whatever was pending goes with it.
     * Returns null when nothing was pending.
     */
    fun takePending(): Pending? {
        val reason = pendingReason ?: return null
        disarm()
        waitingForCalls = false
        pendingReason = null
        val waiters = pendingWaiters.toList()
        pendingWaiters.clear()
        val done: ((Boolean) -> Unit)? = if (waiters.isEmpty()) {
            null
        } else {
            { ok -> waiters.forEach { it.invoke(ok) } }
        }
        return Pending(reason, done)
    }

    private fun onTimer() {
        timerArmed = false
        val reason = pendingReason ?: return
        val late = clock() - dueAtMs
        if (late >= LATE_TIMER_MS) {
            log("Timer ran ${late / 1000} s late (app was frozen or asleep), treating it as a wake ($reason)")
            lastWakeMs = clock()
            arm(waitMs(0))
            return
        }
        val pending = takePending() ?: return
        val callback = onDue
        if (callback == null) {
            pending.done?.invoke(false)
        } else {
            callback(pending.reason, pending.done)
        }
    }

    private fun releaseWaiters(success: Boolean) {
        val waiters = pendingWaiters.toList()
        pendingWaiters.clear()
        waiters.forEach { it.invoke(success) }
    }
}
