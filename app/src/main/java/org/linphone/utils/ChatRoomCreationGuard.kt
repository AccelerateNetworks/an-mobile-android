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

import androidx.annotation.WorkerThread
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.ChatRoom
import org.linphone.core.ChatRoomListener
import org.linphone.core.tools.Log

/**
 * Screens that show "operation in progress" while the conference server creates a conversation waited for
 * Created or CreationFailed only. A server that refuses the room can make the SDK go from CreationPending
 * straight to Deleted, and one that never answers leaves it pending: the overlay then stayed up for good.
 */
object ChatRoomCreationGuard {
    private const val TAG = "[Chat Room Creation]"
    const val TIMEOUT_MS = 30_000L

    /** Any state after which the room will never become Created. */
    fun isFailed(state: ChatRoom.State?): Boolean = state == ChatRoom.State.CreationFailed ||
        state == ChatRoom.State.Terminated || state == ChatRoom.State.TerminationFailed ||
        state == ChatRoom.State.Deleted

    /**
     * If [chatRoom] is still waiting for the server after [TIMEOUT_MS], removes [listener] (the one that handles
     * Created and failures) and calls [onTimeout] on the core thread.
     */
    @WorkerThread
    fun giveUpLater(chatRoom: ChatRoom, listener: ChatRoomListener, onTimeout: () -> Unit) {
        coreContext.postOnCoreThreadDelayed({
            val state = chatRoom.state
            if (state == ChatRoom.State.Instantiated || state == ChatRoom.State.CreationPending) {
                Log.e("$TAG Conversation still not created after ${TIMEOUT_MS / 1000} s (state [$state]), giving up")
                chatRoom.removeListener(listener)
                onTimeout()
            }
        }, TIMEOUT_MS)
    }
}
