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
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.core.tools.Log
import org.linphone.utils.AutoLogUploadDeferral
import org.linphone.utils.AutoLogUploadPolicy

/**
 * The daily upload, the one after a call, and the one that waited for an unmetered network. Runs
 * [AutoLogUploader] on the Core thread.
 */
class AutoLogUploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        private const val TAG = "[Auto Log Upload Worker]"
        private const val CORE_WAIT_TRIES = 30
    }

    override fun doWork(): Result {
        val daily = inputData.getBoolean(AutoLogUploader.KEY_DAILY, false)
        val reason = if (daily) "daily" else inputData.getString(AutoLogUploader.KEY_REASON) ?: "unmetered network"
        // Posts to a Core thread that isn't there yet are dropped: try again later instead of waiting
        if (!coreContext.isCoreThreadReady()) {
            Log.w("$TAG The Core's thread isn't up yet, retrying later")
            return Result.retry()
        }
        val latch = CountDownLatch(1)
        var success = false
        val done: (Boolean) -> Unit = {
            success = it
            latch.countDown()
        }

        // The app process (and the Core) is started by LinphoneApplication before any worker runs
        fun attempt(triesLeft: Int) {
            coreContext.postOnCoreThreadDelayed({ core ->
                if (core.globalState != GlobalState.On) {
                    if (triesLeft > 0) attempt(triesLeft - 1) else done(false)
                    return@postOnCoreThreadDelayed
                }
                if (daily && !AutoLogUploadPolicy.isDailyUploadDue(
                        corePreferences.autoLogUploadLastSuccess,
                        System.currentTimeMillis()
                    )
                ) {
                    Log.i("$TAG Logs were sent recently, skipping the daily upload")
                    done(true)
                } else {
                    coreContext.autoLogUploader.uploadIfAllowed(core, reason, done)
                }
            }, if (triesLeft == CORE_WAIT_TRIES) AutoLogUploadDeferral.JOB_START_DELAY_MS else 1000L)
        }
        attempt(CORE_WAIT_TRIES)

        if (!latch.await(180, TimeUnit.SECONDS)) return Result.retry()
        return if (success) Result.success() else Result.retry()
    }
}
