/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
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
package org.linphone.ui.main.chat.viewmodel

import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.R
import org.linphone.core.Address
import org.linphone.core.ChatRoom
import org.linphone.core.ChatRoomListenerStub
import org.linphone.core.Conference
import org.linphone.core.Friend
import org.linphone.core.RegistrationState
import org.linphone.core.tools.Log
import org.linphone.ui.main.viewmodel.AddressSelectionViewModel
import org.linphone.utils.AppUtils
import org.linphone.utils.ChatRoomCreationGuard
import org.linphone.utils.Event
import org.linphone.utils.LinphoneUtils

class StartConversationViewModel
    @UiThread
    constructor() : AddressSelectionViewModel() {
    companion object {
        private const val TAG = "[Start Conversation ViewModel]"
        private const val CREATION_TIMEOUT_MS = 30_000L
        private const val FAILED_ROOM_DELETE_DELAY_MS = 500L
    }

    // several numbers typed or pasted at once: one row selects them all for a group
    override val offersGroupRow = true

    val hideGroupChatButton = MutableLiveData<Boolean>()

    val subject = MutableLiveData<String>()

    val createGroupConversationButtonEnabled = MediatorLiveData<Boolean>()

    val operationInProgress = MutableLiveData<Boolean>()

    /**
     * The body of an sms: link shared from another app: for the message field of the conversation the user picks
     * here, once it opens (kept for another try when a group could not be created).
     */
    var pendingComposerText: String? = null

    val chatRoomCreatedEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    // Why a new group could not be made; the screen keeps its subject and participants for a retry
    val groupCreationFailedEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    private enum class CreationFailure { REFUSED, NO_ANSWER, LOCAL }

    private val chatRoomListener = object : ChatRoomListenerStub() {
        @WorkerThread
        override fun onStateChanged(chatRoom: ChatRoom, newState: ChatRoom.State?) {
            val state = chatRoom.state
            if (state == ChatRoom.State.Instantiated) return

            val id = LinphoneUtils.getConversationId(chatRoom)
            Log.i("$TAG Conversation [$id] (${chatRoom.subjectUtf8}) state changed: [$state]")

            if (state == ChatRoom.State.Created) {
                Log.i("$TAG Conversation [$id] successfully created")
                chatRoom.removeListener(this)
                if (pendingChatRoom == chatRoom) pendingChatRoom = null
                operationInProgress.postValue(false)
                chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(chatRoom)))
            } else if (state == ChatRoom.State.CreationFailed ||
                state == ChatRoom.State.Terminated ||
                state == ChatRoom.State.TerminationFailed ||
                state == ChatRoom.State.Deleted
            ) {
                // The server can refuse the new room and the SDK then goes straight from
                // CreationPending to Deleted without CreationFailed: stop waiting on any end state
                Log.e("$TAG Conversation [$id] creation has failed (state [$state])!")
                failCreation(chatRoom, CreationFailure.REFUSED)
            }
        }
    }

    // Set while a group creation is waiting for the server; cleared once it ends either way
    private var pendingChatRoom: ChatRoom? = null

    @WorkerThread
    private fun waitForCreation(chatRoom: ChatRoom) {
        chatRoom.addListener(chatRoomListener)
        pendingChatRoom = chatRoom
        // Never leave the "operation in progress" overlay up forever if the server stops
        // answering: give up after a while and tell the user
        coreContext.postOnCoreThreadDelayed({
            if (pendingChatRoom == chatRoom && chatRoom.state != ChatRoom.State.Created) {
                Log.e(
                    "$TAG Conversation [${chatRoom.subjectUtf8}] still not created after ${CREATION_TIMEOUT_MS / 1000}s (state [${chatRoom.state}]), giving up"
                )
                failCreation(chatRoom, CreationFailure.NO_ANSWER)
            }
        }, CREATION_TIMEOUT_MS)
    }

    @WorkerThread
    private fun failCreation(chatRoom: ChatRoom?, failure: CreationFailure) {
        val isGroup = chatRoom == null || !chatRoom.hasCapability(ChatRoom.Capabilities.OneToOne.toInt())
        if (chatRoom != null) {
            chatRoom.removeListener(chatRoomListener)
            if (pendingChatRoom == chatRoom) pendingChatRoom = null
            removeFailedChatRoom(chatRoom)
        }
        operationInProgress.postValue(false)
        if (!isGroup) {
            showRedToast(R.string.conversation_failed_to_create_toast, R.drawable.warning_circle)
            return
        }

        val core = coreContext.core
        val account = chatRoom?.account ?: core.defaultAccount
        val reason = when {
            !core.isNetworkReachable || account?.state != RegistrationState.Ok ->
                R.string.conversation_group_creation_failed_offline
            failure == CreationFailure.NO_ANSWER -> R.string.conversation_group_creation_failed_no_answer
            failure == CreationFailure.LOCAL -> R.string.conversation_group_creation_failed_local
            else -> R.string.conversation_group_creation_failed_refused
        }
        Log.e("$TAG Group creation failed ($failure, account state [${account?.state}]), telling the user")
        val message = AppUtils.getString(reason) + "\n\n" +
            AppUtils.getString(R.string.conversation_group_creation_failed_kept)
        groupCreationFailedEvent.postValue(Event(message))
    }

    /**
     * A group the server never created must not stay behind: one still waiting when the app gave up kept its
     * INVITE open, so the server could still create it after the user was told it failed. The SDK deletes a
     * refused room by itself only on a 403. Done a moment later, outside the SDK's own state change handling: a
     * room still waiting is left (its INVITE is cancelled), then deleted.
     */
    @WorkerThread
    private fun removeFailedChatRoom(chatRoom: ChatRoom) {
        coreContext.postOnCoreThreadDelayed({ core ->
            val state = chatRoom.state
            if (state == ChatRoom.State.Deleted || state == ChatRoom.State.Terminated ||
                state == ChatRoom.State.TerminationPending
            ) {
                Log.i("$TAG Failed conversation [${chatRoom.subjectUtf8}] is already being removed (state [$state])")
                return@postOnCoreThreadDelayed
            }
            Log.i("$TAG Deleting failed conversation [${chatRoom.subjectUtf8}] (state [$state])")
            chatRoom.addListener(AbandonedRoomWatcher())
            core.deleteChatRoom(chatRoom)
        }, FAILED_ROOM_DELETE_DELAY_MS)
    }

    /**
     * A server that answered the creation and then stalled names the room only when the app leaves it, and
     * when it then refuses the leave the SDK keeps the room (back to Created). It goes in the abandoned list
     * as soon as it has an address (left out of the lists, removed on the next start) and is deleted once more.
     */
    private class AbandonedRoomWatcher : ChatRoomListenerStub() {
        private var deletedAgain = false

        @WorkerThread
        override fun onStateChanged(chatRoom: ChatRoom, newState: ChatRoom.State?) {
            if (newState == ChatRoom.State.Deleted) {
                chatRoom.removeListener(this)
                return
            }
            LinphoneUtils.addAbandonedChatRoom(chatRoom)
            if (newState == ChatRoom.State.Created && !deletedAgain) {
                deletedAgain = true
                chatRoom.removeListener(this)
                Log.w("$TAG Failed conversation [${LinphoneUtils.getConversationId(chatRoom)}] is back to Created, deleting it again")
                coreContext.postOnCoreThreadDelayed({ core ->
                    if (chatRoom.state == ChatRoom.State.Created) core.deleteChatRoom(chatRoom)
                }, FAILED_ROOM_DELETE_DELAY_MS)
            }
        }
    }

    init {
        createGroupConversationButtonEnabled.value = false
        createGroupConversationButtonEnabled.addSource(selection) {
            createGroupConversationButtonEnabled.value = it.isNotEmpty()
        }

        updateGroupChatButtonVisibility()
    }

    @WorkerThread
    override fun onSingleAddressSelected(address: Address, friend: Friend?) {
        createOneToOneChatRoomWith(address)
    }

    @UiThread
    fun createGroupChatRoom() {
        coreContext.postOnCoreThread { core ->
            val account = core.defaultAccount
            if (account == null) {
                Log.e(
                    "$TAG No default account found, can't create group conversation!"
                )
                return@postOnCoreThread
            }

            operationInProgress.postValue(true)

            val groupChatRoomSubject = subject.value.orEmpty().trim()
            val params = coreContext.core.createConferenceParams(null)
            params.isChatEnabled = true
            params.isGroupEnabled = true
            params.subject = groupChatRoomSubject
            if (LinphoneUtils.isEndToEndEncryptedChatAvailable(core)) {
                params.securityLevel = Conference.SecurityLevel.EndToEnd
            } else {
                params.securityLevel = Conference.SecurityLevel.None
            }
            params.account = account

            val chatParams = params.chatParams ?: return@postOnCoreThread
            chatParams.backend = ChatRoom.Backend.FlexisipChat

            // The group chat server knows numbers only in the PBX form: one +1 participant made it refuse the group
            val participants = arrayListOf<Address>()
            for (participant in selection.value.orEmpty()) {
                participants.add(LinphoneUtils.getPbxNumberAddress(participant.address, account))
            }
            Log.i(
                "$TAG Creating group conversation [$groupChatRoomSubject] with [${participants.joinToString { it.asStringUriOnly() }}]"
            )

            val participantsArray = arrayOf<Address>()
            val chatRoom = core.createChatRoom(params, participants.toArray(participantsArray))
            if (chatRoom != null) {
                if (chatParams.backend == ChatRoom.Backend.FlexisipChat) {
                    if (chatRoom.state == ChatRoom.State.Created) {
                        val id = LinphoneUtils.getConversationId(chatRoom)
                        Log.i(
                            "$TAG Group conversation [$id] ($groupChatRoomSubject) has been created"
                        )
                        operationInProgress.postValue(false)
                        chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(chatRoom)))
                    } else if (ChatRoomCreationGuard.isFailed(chatRoom.state)) {
                        // Failed before anything was sent (no INVITE could be made): no state change will follow
                        Log.e("$TAG Conversation [$groupChatRoomSubject] failed at once (state [${chatRoom.state}])")
                        failCreation(chatRoom, CreationFailure.LOCAL)
                    } else {
                        Log.i(
                            "$TAG Conversation [$groupChatRoomSubject] isn't in Created state yet, wait for it"
                        )
                        waitForCreation(chatRoom)
                    }
                } else {
                    val id = LinphoneUtils.getConversationId(chatRoom)
                    Log.i("$TAG Conversation successfully created [$id] ($groupChatRoomSubject)")
                    operationInProgress.postValue(false)
                    chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(chatRoom)))
                }
            } else {
                Log.e("$TAG Failed to create group conversation [$groupChatRoomSubject]!")
                failCreation(null, CreationFailure.LOCAL)
            }
        }
    }

    @WorkerThread
    fun createOneToOneChatRoomWith(remote: Address) {
        val core = coreContext.core
        val account = core.defaultAccount
        if (account == null) {
            Log.e(
                "$TAG No default account found, can't create conversation with [${remote.asStringUriOnly()}]!"
            )
            return
        }

        operationInProgress.postValue(true)

        val params = LinphoneUtils.getChatRoomParamsForOneToOneConversationWithAddress(remote)
        if (params == null) {
            Log.e(
                "$TAG Account is in secure mode, can't chat with SIP address of different domain [${remote.asStringUriOnly()}]"
            )
            operationInProgress.postValue(false)
            showRedToast(R.string.conversation_invalid_participant_due_to_security_mode_toast, R.drawable.warning_circle)
            return
        }

        val participants = arrayOf(LinphoneUtils.getChatPeerAddress(remote))
        val localAddress = account.params.identityAddress
        val existingChatRoom = LinphoneUtils.searchOneToOneChatRoom(core, params, localAddress, participants)
        if (existingChatRoom == null) {
            Log.i(
                "$TAG No existing 1-1 conversation between local account [${localAddress?.asStringUriOnly()}] and remote [${remote.asStringUriOnly()}] was found for given parameters, let's create it"
            )
            val chatRoom = core.createChatRoom(params, participants)
            if (chatRoom != null) {
                if (params.chatParams?.backend == ChatRoom.Backend.FlexisipChat) {
                    val state = chatRoom.state
                    if (state == ChatRoom.State.Created) {
                        val id = LinphoneUtils.getConversationId(chatRoom)
                        Log.i("$TAG 1-1 conversation [$id] has been created")
                        operationInProgress.postValue(false)
                        chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(chatRoom)))
                    } else {
                        Log.i("$TAG Conversation isn't in Created state yet (state is [$state]), wait for it")
                        waitForCreation(chatRoom)
                    }
                } else {
                    val id = LinphoneUtils.getConversationId(chatRoom)
                    Log.i("$TAG Conversation successfully created [$id]")
                    operationInProgress.postValue(false)
                    chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(chatRoom)))
                }
            } else {
                Log.e("$TAG Failed to create 1-1 conversation with [${remote.asStringUriOnly()}]!")
                operationInProgress.postValue(false)
                showRedToast(R.string.conversation_failed_to_create_toast, R.drawable.warning_circle)
            }
        } else {
            Log.w(
                "$TAG A 1-1 conversation between local account [${localAddress?.asStringUriOnly()}] and remote [${remote.asStringUriOnly()}] for given parameters already exists!"
            )
            operationInProgress.postValue(false)
            chatRoomCreatedEvent.postValue(Event(LinphoneUtils.getConversationId(existingChatRoom)))
        }
    }

    @UiThread
    fun updateGroupChatButtonVisibility() {
        coreContext.postOnCoreThread { core ->
            val hideGroupChat = !LinphoneUtils.isGroupChatAvailable(core)
            hideGroupChatButton.postValue(hideGroupChat)
        }
    }
}
