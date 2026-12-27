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
package org.linphone.ui.main.chat

import android.view.ViewTreeObserver
import androidx.annotation.UiThread
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.OrientationHelper
import androidx.recyclerview.widget.RecyclerView
import org.linphone.core.tools.Log

/**
 * Keeps the item a list was scrolled to in view while rows change height afterwards, for example when a picture
 * above it finishes decoding after a conversation is opened. The item stays at the top of the list, or the list
 * stays at its end when everything from the item down fits on screen. Before each frame is drawn the item's place
 * is checked and the scroll is applied again if it moved. This stops as soon as the list is scrolled by anything
 * but a layout (a finger, a mouse wheel, an accessibility action), when [release] is called (the keyboard opens, the
 * user jumps to a message or leaves) or when the item leaves the list. A picture still downloading when the
 * conversation is opened can take a while, so there is no time limit.
 */
class ScrollPin<T>(
    private val recyclerView: RecyclerView,
    private val itemAt: (Int) -> T?,
    private val positionOf: (T) -> Int
) {
    companion object {
        private const val TAG = "[Scroll Pin]"

        private const val MAX_CORRECTIONS = 30
    }

    private var item: T? = null
    private var position = -1
    private var corrections = 0

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener { keepInPlace() }

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                release("user is scrolling")
            }
        }

        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            // A layout, including the ones this class asks for, reports 0; a real scroll moves the list
            if (dy != 0) {
                release("list was scrolled")
            }
        }
    }

    init {
        recyclerView.addOnScrollListener(scrollListener)
    }

    private val layoutManager: LinearLayoutManager
        get() = recyclerView.layoutManager as LinearLayoutManager

    @UiThread
    fun pin(item: T, position: Int) {
        this.item = item
        this.position = position
        corrections = 0
        val observer = recyclerView.viewTreeObserver
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(preDrawListener)
            observer.addOnPreDrawListener(preDrawListener)
        }
        layoutManager.scrollToPositionWithOffset(position, 0)
    }

    @UiThread
    fun release(reason: String) {
        if (item == null) return
        Log.i("$TAG Item no longer kept in view: $reason")
        item = null
        val observer = recyclerView.viewTreeObserver
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(preDrawListener)
        }
    }

    @UiThread
    private fun keepInPlace(): Boolean {
        val pinned = item ?: return true
        if (!recyclerView.isLaidOut || recyclerView.height == 0 || recyclerView.isComputingLayout) return true

        // Positions shift when older history is loaded above, and a rebuilt list holds new instances of the same items
        if (itemAt(position) !== pinned) {
            position = positionOf(pinned)
            if (position < 0) {
                release("item left the list")
                return true
            }
            item = itemAt(position) ?: pinned
        }
        if (isInPlace(position)) return true

        corrections += 1
        if (corrections > MAX_CORRECTIONS) {
            release("it keeps moving")
            return true
        }
        Log.i("$TAG Item at [$position] moved, scrolling back to it")
        layoutManager.scrollToPositionWithOffset(position, 0)
        // Skip this frame, the next one is drawn after the list is laid out again
        return false
    }

    private fun isInPlace(position: Int): Boolean {
        val helper = OrientationHelper.createVerticalHelper(layoutManager)
        val view = layoutManager.findViewByPosition(position) ?: return false
        val start = helper.getDecoratedStart(view)
        if (start == helper.startAfterPadding) return true
        if (start < helper.startAfterPadding) return false

        // Lower than the top is fine only when the list is at its end, everything from the item down being visible
        val last = layoutManager.findViewByPosition(layoutManager.itemCount - 1) ?: return false
        return helper.getDecoratedEnd(last) <= helper.endAfterPadding
    }
}
