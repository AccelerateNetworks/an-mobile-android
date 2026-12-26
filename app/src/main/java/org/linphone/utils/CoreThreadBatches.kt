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

import android.os.SystemClock
import androidx.annotation.WorkerThread
import org.linphone.LinphoneApplication.Companion.coreContext

/**
 * Builds list models on the core thread in steps of at most [STEP_MS], each queued behind the core thread work
 * waiting at that time, so a list of hundreds of conversations or thousands of calls no longer holds SIP, calls
 * and the other screens for seconds. The first [firstPage] models can be shown as soon as they exist.
 */
object CoreThreadBatches {
    const val STEP_MS = 50L

    class Stats(val items: Int, val steps: Int, val elapsedMs: Long)

    /**
     * Calls [build] for each of [items] in order (null = left out). [onFirstPage] gets the first [firstPage]
     * models when more are still to come. [onDone] gets all of them. As soon as [isCurrent] is false (a newer
     * build started, or the screen is gone) it stops and hands what it built to [onCancelled].
     */
    @WorkerThread
    fun <S, T> run(
        items: List<S>,
        firstPage: Int,
        isCurrent: () -> Boolean,
        build: (S) -> T?,
        onFirstPage: ((List<T>) -> Unit)?,
        onDone: (List<T>, Stats) -> Unit,
        onCancelled: (List<T>) -> Unit
    ) {
        val started = SystemClock.elapsedRealtime()
        val built = ArrayList<T>()
        var index = 0
        var steps = 0
        var firstPageSent = onFirstPage == null

        fun step() {
            if (!isCurrent()) {
                onCancelled(built)
                return
            }
            steps++
            val end = SystemClock.elapsedRealtime() + STEP_MS
            while (index < items.size && (SystemClock.elapsedRealtime() < end || (!firstPageSent && built.size < firstPage))) {
                build(items[index++])?.let { built.add(it) }
                if (!firstPageSent && built.size >= firstPage) break
            }
            if (!firstPageSent && (built.size >= firstPage || index >= items.size)) {
                firstPageSent = true
                if (index < items.size) onFirstPage?.invoke(ArrayList(built))
            }
            if (index < items.size) {
                coreContext.postOnCoreThread { step() }
            } else {
                onDone(built, Stats(built.size, steps, SystemClock.elapsedRealtime() - started))
            }
        }
        step()
    }
}
