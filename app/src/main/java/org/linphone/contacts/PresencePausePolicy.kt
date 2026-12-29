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
package org.linphone.contacts

import android.app.ActivityManager.RunningAppProcessInfo

/**
 * When directory presence pauses after the UI leaves the foreground.
 *
 * Without a foreground service the app's process is soon cached: Android then cuts its network (about 5 s after
 * the UI left, on the phone whose log showed it), the app tells the Core the network is gone, and the SDK drops
 * every presence subscription without an Expires 0. The server keeps each one until it expires (10 min) and sends its NOTIFYs to a
 * dialog nobody knows. So the pause has to send its unsubscribes right away. A grace only helps a process a
 * foreground service keeps running (keep-alive service, a call), whose network stays.
 */
object PresencePausePolicy {
    fun delayMs(processImportance: Int, graceMs: Long): Long {
        return if (processImportance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) graceMs else 0L
    }
}
