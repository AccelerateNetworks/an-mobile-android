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

import androidx.annotation.WorkerThread
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.tools.Log

/**
 * No delivered or read notice to a phone number (PhoneNumberPeer). The SDK only has the Core-wide ImNotifPolicy and
 * checks it right after the message-received callbacks (delivered), inside markAsRead (read) and right after a
 * picture of a text already read finishes downloading (read): it is turned off just before and put back right after.
 * Delivered: off for a batch with a text from a number (1-1 or group). Read: off in a 1-1 with a number and in a
 * group with a number among its members. The value to put back is kept in the config in case the process ends in between.
 * Core thread only.
 */
object PhoneReadNotices {
    private const val TAG = "[Phone Read Notices]"
    private const val SECTION = "app"
    private const val RESTORE_KEY = "phone_notices_restore_delivered"
    private const val RESTORE_DISPLAYED_KEY = "phone_notices_restore_displayed"

    private var savedDelivered: Boolean? = null
    private var savedDisplayed: Boolean? = null

    // The SDK sends the read notice of a picture downloaded after its text was read right after this callback
    private val downloadListener = object : ChatMessageListenerStub() {
        @WorkerThread
        override fun onMsgStateChanged(message: ChatMessage, state: ChatMessage.State) {
            if (state == ChatMessage.State.FileTransferDone) {
                beforeDownloadedReadNotice(message.core)
            }
            if (state == ChatMessage.State.FileTransferDone || state == ChatMessage.State.FileTransferError) {
                val listener = this
                coreContext.postOnCoreThread { message.removeListener(listener) }
            }
        }
    }

    @WorkerThread
    fun sendsReadNotices(room: ChatRoom): Boolean {
        val basic = room.hasCapability(ChatRoom.Capabilities.Basic.toInt())
        return PhoneNumberPeer.sendsReadNotices(
            basic,
            room.peerAddress?.username,
            if (basic) emptyList() else room.participants.map { it.address.username }
        )
    }

    @WorkerThread
    private fun sendsDeliveredNotices(room: ChatRoom, messages: Array<out ChatMessage?>): Boolean =
        PhoneNumberPeer.sendsDeliveredNotices(
            room.hasCapability(ChatRoom.Capabilities.Basic.toInt()),
            room.peerAddress?.username,
            messages.filterNotNull().filter { !it.isOutgoing }.map { it.fromAddress.username }
        )

    /** At Core creation: puts back a delivered switch left off by a process that ended mid-way. */
    @WorkerThread
    fun recover(core: Core) {
        val policy = core.imNotifPolicy ?: return
        val pending = core.config.getInt(SECTION, RESTORE_KEY, -1)
        if (pending >= 0) {
            Log.w("$TAG Putting back the delivered notice setting left off")
            policy.sendImdnDelivered = pending == 1
            core.config.setInt(SECTION, RESTORE_KEY, -1)
        }
        if (core.config.getInt(SECTION, RESTORE_DISPLAYED_KEY, -1) == 1) {
            Log.w("$TAG Putting back the read notice setting left off")
            policy.sendImdnDisplayed = true
            core.config.setInt(SECTION, RESTORE_DISPLAYED_KEY, -1)
        }
        savedDelivered = null
        savedDisplayed = null
    }

    /**
     * From the message(s) received callbacks, before the SDK decides on the delivered notices of these texts: none
     * when one of them comes from a number.
     */
    @WorkerThread
    fun beforeDeliveredNotice(core: Core, room: ChatRoom, messages: Array<out ChatMessage?>) {
        val policy = core.imNotifPolicy ?: return
        val send = sendsDeliveredNotices(room, messages)
        if (savedDelivered == null) {
            if (send) return
            savedDelivered = policy.sendImdnDelivered
            core.config.setInt(SECTION, RESTORE_KEY, if (policy.sendImdnDelivered) 1 else 0)
        }
        policy.sendImdnDelivered = if (send) savedDelivered ?: true else false
    }

    /** Once the SDK sent (or skipped) the delivered notices: the next turn of the core thread. */
    @WorkerThread
    fun afterDeliveredNotices(core: Core) {
        val saved = savedDelivered ?: return
        core.imNotifPolicy?.sendImdnDelivered = saved
        core.config.setInt(SECTION, RESTORE_KEY, -1)
        savedDelivered = null
    }

    /** Texts received where read notices are off: their pictures will not send a read notice once downloaded. */
    @WorkerThread
    fun watchDownloads(room: ChatRoom, messages: Array<out ChatMessage?>) {
        if (sendsReadNotices(room)) return
        for (message in messages) {
            if (message != null) watchDownload(message)
        }
    }

    /** Before downloading a picture by hand: no read notice to a phone number once downloaded. */
    @WorkerThread
    fun watchDownload(message: ChatMessage) {
        val room = message.chatRoom ?: return
        if (sendsReadNotices(room) || message.contents.none { it.isFileTransfer }) return
        message.removeListener(downloadListener)
        message.addListener(downloadListener)
    }

    @WorkerThread
    private fun beforeDownloadedReadNotice(core: Core) {
        val policy = core.imNotifPolicy ?: return
        if (savedDisplayed != null || !policy.sendImdnDisplayed) return
        savedDisplayed = true
        core.config.setInt(SECTION, RESTORE_DISPLAYED_KEY, 1)
        policy.sendImdnDisplayed = false
        coreContext.postOnCoreThread { afterDownloadedReadNotice(core) }
    }

    @WorkerThread
    private fun afterDownloadedReadNotice(core: Core) {
        val saved = savedDisplayed ?: return
        core.imNotifPolicy?.sendImdnDisplayed = saved
        core.config.setInt(SECTION, RESTORE_DISPLAYED_KEY, -1)
        savedDisplayed = null
    }

    /** Marks the conversation read, without a read notice to a phone number. */
    @WorkerThread
    fun markAsRead(core: Core, room: ChatRoom) {
        withoutReadNotice(core, room) { room.markAsRead() }
    }

    /** Marks one message read, without a read notice to a phone number. */
    @WorkerThread
    fun markAsRead(core: Core, message: ChatMessage) {
        val room = message.chatRoom
        if (room == null) {
            message.markAsRead()
            return
        }
        withoutReadNotice(core, room) { message.markAsRead() }
    }

    @WorkerThread
    private fun withoutReadNotice(core: Core, room: ChatRoom, mark: () -> Unit) {
        val policy = core.imNotifPolicy
        if (policy == null) {
            mark()
            return
        }
        val current = policy.sendImdnDisplayed
        // While a downloaded picture holds the switch off, the setting to use is the saved one
        val wanted = (savedDisplayed ?: current) && sendsReadNotices(room)
        if (wanted == current) {
            mark()
            return
        }
        policy.sendImdnDisplayed = wanted
        try {
            mark()
        } finally {
            policy.sendImdnDisplayed = current
        }
    }
}
