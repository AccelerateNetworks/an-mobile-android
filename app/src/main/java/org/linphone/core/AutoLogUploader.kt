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
package org.linphone.core

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.SystemClock
import androidx.annotation.WorkerThread
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.io.File
import java.util.concurrent.TimeUnit
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.core.tools.Log
import org.linphone.utils.AutoLogUploadDeferral
import org.linphone.utils.AutoLogUploadPolicy
import org.linphone.utils.LogFileTrim

/**
 * Sends the debug logs to our server on its own: a short while after a call ends, and once a day
 * (WorkManager). Large logs wait for an unmetered network. After a successful upload the local logs are
 * reset, so each upload only holds what is new. See [AutoLogUploadPolicy] for when it is allowed.
 * No automatic upload starts while a call exists, right after the last call, or right after the app
 * woke up (a push may be for a call): see [AutoLogUploadDeferral].
 */
class AutoLogUploader(
    private val context: Context,
    private val handler: Handler
) {
    companion object {
        private const val TAG = "[Auto Log Upload]"

        private const val UPLOAD_TIMEOUT_MS = 120_000L

        const val WORK_DAILY = "auto-log-upload-daily"
        const val WORK_UNMETERED = "auto-log-upload-unmetered"
        const val WORK_AFTER_CALL = "auto-log-upload-after-call"
        const val KEY_DAILY = "daily"
        const val KEY_REASON = "reason"
    }

    private var core: Core? = null

    // An automatic upload is running
    private var inFlight = false

    // An automatic upload timed out but the SDK may still answer for it: that answer is ours too
    private var lateAnswerPossible = false

    // Help's "Send logs" is running: no automatic upload starts meanwhile, and its answer is Help's
    private var manualInFlight = false

    private val waiters = arrayListOf<(Boolean) -> Unit>()

    // Calls, push wakes and process freezes hold automatic uploads back; runs them once allowed
    private val deferral = AutoLogUploadDeferral(
        clock = { SystemClock.elapsedRealtime() },
        scheduler = object : AutoLogUploadDeferral.Scheduler {
            override fun schedule(delayMs: Long, task: Runnable) {
                handler.postDelayed(task, delayMs)
            }

            override fun cancel(task: Runnable) {
                handler.removeCallbacks(task)
            }
        },
        log = { Log.i("$TAG $it") }
    ).apply {
        onDue = { reason, done ->
            val c = core
            if (c == null) done?.invoke(false) else uploadIfAllowed(c, reason, done)
        }
    }

    private val timedOut = Runnable {
        if (inFlight) {
            Log.w("$TAG No answer from the upload within ${UPLOAD_TIMEOUT_MS / 1000} s")
            lateAnswerPossible = true
            finish(false)
        }
    }
    private val manualTimedOut = Runnable { manualInFlight = false }

    private val listener = object : CoreListenerStub() {
        @WorkerThread
        override fun onPushNotificationReceived(core: Core, payload: String?) {
            // The INVITE of a call follows its push: keep the network free for it
            deferral.onWake()
        }

        @WorkerThread
        override fun onCallStateChanged(core: Core, call: Call, state: Call.State?, message: String) {
            if (inFlight && (state == Call.State.IncomingReceived || state == Call.State.OutgoingInit)) {
                // liblinphone has no way to stop a log upload once started
                Log.w("$TAG A call started while logs are being uploaded, the upload can't be stopped")
            }
        }

        @WorkerThread
        override fun onLogCollectionUploadStateChanged(
            core: Core,
            state: Core.LogCollectionUploadState,
            info: String
        ) {
            if (state != Core.LogCollectionUploadState.Delivered &&
                state != Core.LogCollectionUploadState.NotDelivered
            ) {
                return
            }
            if (!inFlight && !lateAnswerPossible) {
                // Help's own upload: Help handles it
                if (manualInFlight) {
                    manualInFlight = false
                    handler.removeCallbacks(manualTimedOut)
                }
                return
            }
            val late = !inFlight
            lateAnswerPossible = false
            if (state == Core.LogCollectionUploadState.Delivered) {
                Log.i("$TAG Logs delivered${if (late) " (after the timeout)" else ""}, starting new ones")
                recordSuccess()
                core.resetLogCollection()
                if (!late) finish(true)
            } else {
                Log.w("$TAG Logs not delivered: $info")
                if (!late) finish(false)
            }
        }
    }

    @WorkerThread
    fun start(core: Core) {
        this.core?.removeListener(listener) // the Core restarts after remote provisioning
        this.core = core
        core.logCollectionMaxFileSize = AutoLogUploadPolicy.MAX_LOG_FILE_BYTES
        core.addListener(listener)
        // A push may have started the app for an incoming call
        deferral.onWake()
        updateSchedule(core)
    }

    @WorkerThread
    fun stop(core: Core) {
        deferral.clear()
        core.removeListener(listener)
        // The Core stopping isn't the server's fault: no backoff for it
        if (inFlight) finish(false, countFailure = false)
        lateAnswerPossible = false
        manualInFlight = false
        handler.removeCallbacks(manualTimedOut)
        this.core = null
    }

    @WorkerThread
    fun isEnabled(core: Core): Boolean {
        return AutoLogUploadPolicy.isEnabled(
            core.config.getBool("app", "auto_log_upload", false),
            corePreferences.autoLogUploadUserDisabled,
            core.logCollectionUploadServerUrl
        )
    }

    /** Schedules or cancels the daily upload; call when provisioning or the user setting changes. */
    @WorkerThread
    fun updateSchedule(core: Core) {
        val workManager = WorkManager.getInstance(context)
        if (!isEnabled(core)) {
            workManager.cancelUniqueWork(WORK_DAILY)
            workManager.cancelUniqueWork(WORK_UNMETERED)
            workManager.cancelUniqueWork(WORK_AFTER_CALL)
            return
        }
        val daily = PeriodicWorkRequestBuilder<AutoLogUploadWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putBoolean(KEY_DAILY, true).build())
            .build()
        workManager.enqueueUniquePeriodicWork(WORK_DAILY, ExistingPeriodicWorkPolicy.KEEP, daily)
    }

    /**
     * A call was released: upload once all calls are over and things settled. A WorkManager job, not a
     * timer here: the app is often frozen in the background within seconds of a call, and a frozen timer
     * fires on the next thaw, usually the push of the next call. The job keeps the process up while it runs
     * and goes through the same checks as every automatic upload.
     */
    @WorkerThread
    fun onCallReleased(core: Core) {
        val calls = core.callsNb
        deferral.onCallEnded(calls)
        if (calls > 0 || !isEnabled(core)) return
        Log.i("$TAG Last call released, uploading in ${AutoLogUploadDeferral.CALL_SETTLE_MS / 1000} s unless something else happens")
        val afterCall = OneTimeWorkRequestBuilder<AutoLogUploadWorker>()
            .setInitialDelay(AutoLogUploadDeferral.CALL_SETTLE_MS, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString(KEY_REASON, "call ended").build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_AFTER_CALL, ExistingWorkPolicy.REPLACE, afterCall)
    }

    /**
     * Uploads now if allowed on this network, otherwise leaves it to a job that waits for an unmetered
     * network. [requestDone] gets false only when an upload was tried and failed.
     */
    @WorkerThread
    fun uploadIfAllowed(core: Core, requestReason: String, requestDone: ((Boolean) -> Unit)?) {
        var reason = requestReason
        var done = requestDone
        if (!isEnabled(core)) {
            done?.invoke(true)
            return
        }
        val wait = deferral.waitMs(core.callsNb)
        if (wait != 0L) {
            if (wait == AutoLogUploadDeferral.WAIT_FOR_CALLS) {
                Log.i("$TAG A call exists, uploading after it ends ($reason)")
            } else {
                Log.i("$TAG Just woke up or a call just ended, uploading in ${(wait + 999) / 1000} s ($reason)")
            }
            deferral.defer(reason, core.callsNb, done)
            return
        }
        // Anything deferred earlier goes with this one (the same logs)
        deferral.takePending()?.let { pending ->
            if (!pending.reason.split(" + ").contains(reason)) reason = "$reason + ${pending.reason}"
            val mine = done
            done = pending.done?.let { theirs ->
                { ok: Boolean ->
                    mine?.invoke(ok)
                    theirs(ok)
                }
            } ?: mine
        }
        if (manualInFlight) {
            Log.i("$TAG Logs are being sent from Help, not uploading ($reason)")
            done?.invoke(true)
            return
        }
        if (!inFlight && AutoLogUploadPolicy.isBackingOff(
                corePreferences.autoLogUploadFailures,
                corePreferences.autoLogUploadLastFailure,
                System.currentTimeMillis()
            )
        ) {
            Log.i("$TAG ${corePreferences.autoLogUploadFailures} failed upload(s) in a row, waiting before the next ($reason)")
            done?.invoke(true)
            return
        }
        trimOversizedLogs(core)
        val bytes = logBytes(core)
        val unmetered = isUnmetered()
        if (!AutoLogUploadPolicy.mayUploadNow(unmetered, bytes)) {
            Log.i("$TAG $bytes bytes of logs on a metered network, waiting for an unmetered one ($reason)")
            val wifi = OneTimeWorkRequestBuilder<AutoLogUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_UNMETERED, ExistingWorkPolicy.KEEP, wifi)
            done?.invoke(true)
            return
        }
        done?.let { waiters.add(it) }
        if (inFlight) return
        Log.i("$TAG Uploading $bytes bytes of logs ($reason, unmetered=$unmetered)")
        inFlight = true
        lateAnswerPossible = false
        handler.postDelayed(timedOut, UPLOAD_TIMEOUT_MS)
        core.uploadLogCollection()
    }

    /**
     * Help's "Send logs". Returns false when an automatic upload is already running: its answer then
     * goes to Help too (the same logs), so Help just waits for it.
     */
    @WorkerThread
    fun startManualUpload(core: Core): Boolean {
        if (inFlight) {
            Log.i("$TAG An automatic upload is running, Help gets its result")
            return false
        }
        manualInFlight = true
        lateAnswerPossible = false // the next answer is this upload's
        handler.removeCallbacks(manualTimedOut)
        handler.postDelayed(manualTimedOut, UPLOAD_TIMEOUT_MS)
        trimOversizedLogs(core)
        core.uploadLogCollection()
        return true
    }

    private fun recordSuccess() {
        corePreferences.autoLogUploadLastSuccess = System.currentTimeMillis()
        corePreferences.autoLogUploadFailures = 0
        corePreferences.autoLogUploadLastFailure = 0L
    }

    private fun recordFailure() {
        corePreferences.autoLogUploadFailures = minOf(corePreferences.autoLogUploadFailures + 1, 30)
        corePreferences.autoLogUploadLastFailure = System.currentTimeMillis()
    }

    @WorkerThread
    private fun finish(success: Boolean, countFailure: Boolean = true) {
        if (inFlight && !success && countFailure) recordFailure()
        inFlight = false
        handler.removeCallbacks(timedOut)
        val toCall = waiters.toList()
        waiters.clear()
        toCall.forEach { it.invoke(success) }
    }

    // Log lines written before the Core started used the SDK's 10 MB default limit (see LogFileTrim)
    private fun trimOversizedLogs(core: Core) {
        val dir = core.logCollectionPath?.takeIf { it.isNotEmpty() } ?: context.filesDir.absolutePath
        val prefix = core.logCollectionPrefix?.takeIf { it.isNotEmpty() } ?: "linphone"
        try {
            val removed = LogFileTrim.trimOversized(File(dir), prefix, AutoLogUploadPolicy.MAX_LOG_FILE_BYTES.toLong())
            if (removed > 0) Log.i("$TAG Cut $removed bytes of old log lines written before the size limit applied")
        } catch (e: Exception) {
            Log.w("$TAG Could not trim the log files: $e")
        }
    }

    private fun logBytes(core: Core): Long {
        val dir = core.logCollectionPath?.takeIf { it.isNotEmpty() } ?: context.filesDir.absolutePath
        val prefix = core.logCollectionPrefix?.takeIf { it.isNotEmpty() } ?: "linphone"
        return File(dir, "${prefix}1.log").length() + File(dir, "${prefix}2.log").length()
    }

    private fun isUnmetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }
}
