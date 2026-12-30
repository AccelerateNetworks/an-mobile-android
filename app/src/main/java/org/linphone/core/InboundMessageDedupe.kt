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
import androidx.annotation.WorkerThread
import java.io.File
import org.linphone.core.tools.Log
import org.linphone.utils.LinphoneUtils

/**
 * Drops the second copy of a text the PBX sent twice. FreeSWITCH sends one text to each registration row it holds
 * for the phone, and for a while it can hold two for the same device: both copies carry the same X-Message-ID (the
 * PBX's message id) but different Call-IDs, so the SDK's own duplicate check (by Call-ID) stores both.
 *
 * The SDK has stored the copy by the time the app hears of it, so the copy is deleted from the conversation (which
 * also takes it out of the unread count) before the other listeners run: [listener] must be the Core's first
 * listener. They still get the copy in their array, so the ones that show texts ask [wasDropped].
 *
 * Texts without X-Message-ID, and texts with different ids, are never touched. The ids are kept in a file so a copy
 * that comes after the app restarted (a push woke it for the first one) is still caught.
 */
class InboundMessageDedupe(context: Context) {
    companion object {
        private const val TAG = "[Inbound Dedupe]"
        private const val FILE_NAME = "recent_inbound_message_ids"
        private const val HEADER = "X-Message-ID"
        private const val DROPPED_KEPT = 100
    }

    private val file = File(context.filesDir, FILE_NAME)
    private var ids: RecentMessageIds? = null

    // Call-ID based ids of the copies deleted lately, for the listeners that run after the deletion
    private val dropped = LinkedHashSet<String>()

    val listener = object : CoreListenerStub() {
        @WorkerThread
        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            check(chatRoom, arrayOf(message))
        }

        @WorkerThread
        override fun onMessagesReceived(core: Core, chatRoom: ChatRoom, messages: Array<out ChatMessage?>) {
            check(chatRoom, messages)
        }
    }

    /** True for a copy this class deleted: show it nowhere. */
    @WorkerThread
    fun wasDropped(message: ChatMessage?): Boolean {
        if (message == null || dropped.isEmpty()) return false
        val id = message.messageId
        return !id.isNullOrEmpty() && dropped.contains(id)
    }

    /**
     * True when a text with this PBX id came in live in this conversation and is still stored there (history import
     * skips it). The stored check matters: the id file outlives a deleted message or conversation, and then the import
     * must bring the text back.
     */
    @WorkerThread
    fun receivedLive(chatRoom: ChatRoom, pbxId: String): Boolean {
        val key = RecentMessageIds.key(conversation(chatRoom), pbxId) ?: return false
        val owner = load().owner(key) ?: return false
        return chatRoom.findMessage(owner) != null
    }

    @WorkerThread
    private fun check(chatRoom: ChatRoom, messages: Array<out ChatMessage?>) {
        var changed = false
        for (message in messages) {
            if (message == null || message.isOutgoing) continue
            val pbxId = message.getCustomHeader(HEADER).orEmpty()
            if (pbxId.isEmpty()) continue
            // the SIP message's own id (its Call-ID for these texts): tells the copies apart
            val owner = message.messageId.orEmpty()
            if (owner.isEmpty()) continue
            val key = RecentMessageIds.key(conversation(chatRoom), pbxId) ?: continue
            val set = load()
            val known = set.contains(key)
            if (set.isRepeat(key, owner)) {
                Log.w("$TAG Text [$pbxId] came again in a second SIP message [$owner], deleting this copy")
                dropped.add(owner)
                while (dropped.size > DROPPED_KEPT) dropped.remove(dropped.first())
                chatRoom.deleteMessage(message)
            } else if (!known) {
                changed = true
            }
        }
        if (changed) save()
    }

    @WorkerThread
    private fun conversation(chatRoom: ChatRoom): String {
        val id = LinphoneUtils.getConversationId(chatRoom)
        if (id.isNotEmpty()) return id
        return "${chatRoom.localAddress.asStringUriOnly()}~${chatRoom.peerAddress.asStringUriOnly()}"
    }

    @WorkerThread
    private fun load(): RecentMessageIds {
        ids?.let { return it }
        val loaded = try {
            if (file.exists()) RecentMessageIds.parse(file.readText()) else RecentMessageIds()
        } catch (e: Exception) {
            Log.e("$TAG Failed to read [${file.name}]: $e")
            RecentMessageIds()
        }
        ids = loaded
        return loaded
    }

    // every new id at once: a process woken by a push can be killed right after the text
    @WorkerThread
    private fun save() {
        val set = ids ?: return
        try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(set.serialize())
            if (!tmp.renameTo(file)) {
                file.writeText(set.serialize())
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.e("$TAG Failed to write [${file.name}]: $e")
        }
    }
}
