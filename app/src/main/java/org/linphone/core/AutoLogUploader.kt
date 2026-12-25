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
import org.linphone.utils.AutoLogUploadPolicy

/**
 * Sends the debug logs to our server on its own: a short while after a call ends, and once a day
 * (WorkManager). Large logs wait for an unmetered network. After a successful upload the local logs are
 * reset, so each upload only holds what is new. See [AutoLogUploadPolicy] for when it is allowed.
 */
class AutoLogUploader(
    private val context: Context,
    private val handler: Handler
) {
    companion object {
        private const val TAG = "[Auto Log Upload]"

        private const val CALL_END_DEBOUNCE_MS = 20_000L
        private const val UPLOAD_TIMEOUT_MS = 120_000L

        const val WORK_DAILY = "auto-log-upload-daily"
        const val WORK_UNMETERED = "auto-log-upload-unmetered"
        const val KEY_DAILY = "daily"
    }

    private var core: Core? = null
    private var inFlight = false
    private val waiters = arrayListOf<(Boolean) -> Unit>()

    private val afterCall = Runnable { core?.let { uploadIfAllowed(it, "call ended", null) } }
    private val timedOut = Runnable {
        if (inFlight) {
            Log.w("$TAG No answer from the upload within ${UPLOAD_TIMEOUT_MS / 1000} s")
            finish(false)
        }
    }

    private val listener = object : CoreListenerStub() {
        @WorkerThread
        override fun onLogCollectionUploadStateChanged(
            core: Core,
            state: Core.LogCollectionUploadState,
            info: String
        ) {
            if (!inFlight) return // a manual upload from Help
            when (state) {
                Core.LogCollectionUploadState.Delivered -> {
                    Log.i("$TAG Logs delivered, starting new ones")
                    corePreferences.autoLogUploadLastSuccess = System.currentTimeMillis()
                    core.resetLogCollection()
                    finish(true)
                }
                Core.LogCollectionUploadState.NotDelivered -> {
                    Log.w("$TAG Logs not delivered: $info")
                    finish(false)
                }
                else -> {}
            }
        }
    }

    @WorkerThread
    fun start(core: Core) {
        this.core?.removeListener(listener) // the Core restarts after remote provisioning
        this.core = core
        core.logCollectionMaxFileSize = AutoLogUploadPolicy.MAX_LOG_FILE_BYTES
        core.addListener(listener)
        updateSchedule(core)
    }

    @WorkerThread
    fun stop(core: Core) {
        handler.removeCallbacks(afterCall)
        core.removeListener(listener)
        if (inFlight) finish(false)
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
            return
        }
        val daily = PeriodicWorkRequestBuilder<AutoLogUploadWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putBoolean(KEY_DAILY, true).build())
            .build()
        workManager.enqueueUniquePeriodicWork(WORK_DAILY, ExistingPeriodicWorkPolicy.KEEP, daily)
    }

    @WorkerThread
    fun onCallReleased(core: Core) {
        if (!isEnabled(core)) return
        handler.removeCallbacks(afterCall)
        handler.postDelayed(afterCall, CALL_END_DEBOUNCE_MS)
    }

    /**
     * Uploads now if allowed on this network, otherwise leaves it to a job that waits for an unmetered
     * network. [done] gets false only when an upload was tried and failed.
     */
    @WorkerThread
    fun uploadIfAllowed(core: Core, reason: String, done: ((Boolean) -> Unit)?) {
        if (!isEnabled(core)) {
            done?.invoke(true)
            return
        }
        if (core.callsNb > 0) {
            Log.i("$TAG A call is active, not uploading ($reason)")
            done?.invoke(true)
            return
        }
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
        handler.postDelayed(timedOut, UPLOAD_TIMEOUT_MS)
        core.uploadLogCollection()
    }

    @WorkerThread
    private fun finish(success: Boolean) {
        inFlight = false
        handler.removeCallbacks(timedOut)
        val toCall = waiters.toList()
        waiters.clear()
        toCall.forEach { it.invoke(success) }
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
