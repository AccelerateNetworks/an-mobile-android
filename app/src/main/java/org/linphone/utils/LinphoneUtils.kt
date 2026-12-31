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
package org.linphone.utils

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.util.Base64
import androidx.annotation.AnyThread
import androidx.annotation.DrawableRes
import androidx.annotation.IntegerRes
import androidx.annotation.WorkerThread
import androidx.core.text.toSpannable
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.R
import org.linphone.contacts.getListOfSipAddresses
import org.linphone.core.Account
import org.linphone.core.Address
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.Call.Dir
import org.linphone.core.Call.Status
import org.linphone.core.CallLog
import org.linphone.core.ChatMessage
import org.linphone.core.ChatRoom
import org.linphone.core.Conference
import org.linphone.core.ConferenceInfo
import org.linphone.core.ConferenceParams
import org.linphone.core.ConferenceScheduler
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.Friend
import org.linphone.core.MediaDirection
import org.linphone.core.Reason
import org.linphone.core.tools.Log
import org.linphone.ui.call.CallActivity
import org.linphone.ui.main.contacts.model.ContactAvatarModel
import org.linphone.ui.main.model.isEndToEndEncryptionMandatory

class LinphoneUtils {
    companion object {
        private const val TAG = "[Linphone Utils]"

        const val RECORDING_FILE_NAME_HEADER = "call_recording_"
        const val RECORDING_FILE_NAME_URI_TIMESTAMP_SEPARATOR = "_on_"
        const val RECORDING_MKV_FILE_EXTENSION = ".mkv"
        const val RECORDING_SMFF_FILE_EXTENSION = ".smff"

        @AnyThread
        fun getCallActivityIntent(context: Context): Intent {
            return Intent(context, CallActivity::class.java).apply {
                action = Intent.ACTION_MAIN // Needed as well
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            }
        }

        @WorkerThread
        fun getDefaultAccount(): Account? {
            return coreContext.core.defaultAccount ?: coreContext.core.accountList.firstOrNull()
        }

        @WorkerThread
        fun getAccountForAddress(address: Address): Account? {
            return coreContext.core.accountList.find {
                it.params.identityAddress?.weakEqual(address) == true
            }
        }

        @WorkerThread
        fun applyInternationalPrefix(account: Account? = null): Boolean {
            return account?.params?.useInternationalPrefixForCallsAndChats
                ?: (getDefaultAccount()?.params?.useInternationalPrefixForCallsAndChats == true)
        }

        /**
         * Use instead of Core.interpretUrl for typed and contact input. When liblinphone applies the
         * international prefix it keeps only the last national-length digits, so a mistyped
         * 42533383589 would become +12533383589. Here a valid number becomes E.164 and anything else
         * is kept as typed. A NANP vanity number (see [VanityNumber]) becomes its keypad digits when
         * those form a valid number for the account's country.
         */
        @WorkerThread
        fun interpretUrl(input: String, account: Account? = getDefaultAccount()): Address? {
            val core = coreContext.core
            val vanityDigits = VanityNumber.toDigits(input)
            if (vanityDigits != null && account != null && PhoneNumberUtils.getE164(vanityDigits, account) != null) {
                return interpretUrl(vanityDigits, account)
            }
            if (account == null || !applyInternationalPrefix(account) || !account.isPhoneNumber(input)) {
                return core.interpretUrl(input, applyInternationalPrefix(account))
            }
            val e164 = PhoneNumberUtils.getE164(input, account)
                // Not valid for the account's country: dial the digits as typed, without the
                // separators liblinphone would otherwise keep in the SIP username.
                ?: return core.interpretUrl(
                    android.telephony.PhoneNumberUtils.stripSeparators(input),
                    false
                )
            val address = account.params.identityAddress?.clone() ?: return core.interpretUrl(e164, false)
            address.setUsername(e164)
            address.setDisplayName(null)
            address.clean()
            return address
        }

        /**
         * [address] with a NANP number's username in the PBX form 1NXXNXXXXXX (see [PbxNumberForm]) when it is on
         * [account]'s domain, otherwise [address] itself. Use for every number typed or picked as a call target,
         * conversation peer or group participant: the group chat server refuses a group with a +1 participant.
         */
        @WorkerThread
        fun getPbxNumberAddress(address: Address, account: Account? = getDefaultAccount()): Address {
            val pbxAccount = account ?: return address
            val username = address.username ?: return address
            if (!address.domain.equals(pbxAccount.params.domain, ignoreCase = true)) return address
            val pbx = PbxNumberForm.nanpUsername(username, pbxAccount.params.internationalPrefix) ?: return address
            if (pbx == username) return address
            val copy = address.clone()
            copy.username = pbx
            return copy
        }

        /**
         * AN's messaging service delivers inbound texts from, and keys server-side threads on, a
         * +1 number's E.164 form without the plus (14253338358), under the scheme in
         * [app] chat_peer_scheme ("sip", the default, or "sips") whatever the account's identity
         * uses; it must match the server's, as liblinphone treats sip: and sips: peers as different
         * conversations. Other addresses are returned unchanged. A 1-on-1 conversation must be both
         * searched for and created with the address returned here, or it splits from its inbound
         * half. Applied whether or not the account adds the international prefix, so a 10-digit
         * number typed with the prefix setting off doesn't start a conversation of its own.
         */

        /** True when every other member of the conversation is a phone number, which can't see typing. */
        @WorkerThread
        fun isOnlyPhoneNumberPeers(chatRoom: ChatRoom): Boolean {
            val usernames = if (chatRoom.hasCapability(ChatRoom.Capabilities.OneToOne.toInt())) {
                listOf(chatRoom.peerAddress?.username)
            } else {
                chatRoom.participants.map { it.address.username }
            }
            return usernames.isNotEmpty() && usernames.all { PhoneEntry.isPhoneNumberUser(it) }
        }

        /** The subject shown for a group: one made only of phone numbers reads (206) 209-8768, see [GroupTitle]. */
        @WorkerThread
        fun getGroupTitle(chatRoom: ChatRoom): String {
            val subject = chatRoom.subjectUtf8.orEmpty()
            return GroupTitle.display(subject, chatRoom.participants.mapNotNull { it.address.username })
        }

        @WorkerThread
        fun getChatPeerAddress(address: Address, account: Account? = null, quiet: Boolean = false): Address {
            val chatAccount = account ?: getDefaultAccount() ?: return address
            val username = address.username ?: return address
            if (!address.domain.equals(chatAccount.params.domain, ignoreCase = true)) return address

            val pbx = PbxNumberForm.nanpUsername(username, chatAccount.params.internationalPrefix)
            if (pbx == null) {
                if (!quiet && chatAccount.isPhoneNumber(username)) {
                    Log.i("$TAG [$username] isn't a North American number, using it as typed for chat peer [${address.asStringUriOnly()}]")
                }
                return address
            }

            val peer = address.clone()
            peer.username = pbx
            peer.secure = isChatPeerSecure()
            if (!quiet) {
                Log.i("$TAG Using [${peer.asStringUriOnly()}] as chat peer for [${address.asStringUriOnly()}]")
            }
            return peer
        }

        /**
         * Use instead of Core.searchChatRoom to find a 1-on-1 conversation with a participant from
         * [getChatPeerAddress]. The search matches participants ignoring the scheme, but incoming
         * messages are filed by exact scheme, so a basic conversation found under the other scheme
         * is treated as no match.
         */
        @WorkerThread
        fun searchOneToOneChatRoom(
            core: Core,
            params: ConferenceParams?,
            localAddress: Address?,
            participants: Array<Address>
        ): ChatRoom? {
            val chatRoom = core.searchChatRoom(params, localAddress, null, participants) ?: return null
            if (params?.chatParams?.backend == ChatRoom.Backend.Basic &&
                !chatRoom.hasCapability(ChatRoom.Capabilities.Basic.toInt())
            ) {
                // A 1-1 conversation an earlier version made on the group chat server: never reuse it
                Log.w("$TAG Ignoring 1-1 conversation [${chatRoom.peerAddress.asStringUriOnly()}] on the group chat server")
                return null
            }
            val peer = participants.firstOrNull() ?: return chatRoom
            return withExactScheme(core, chatRoom, localAddress, peer)
        }

        /**
         * Use instead of Core.searchChatRoom to find a conversation by its peer address, for
         * example the one a notification was posted for. Same scheme handling as
         * [searchOneToOneChatRoom].
         */
        @WorkerThread
        fun searchChatRoomByPeer(core: Core, localAddress: Address?, peer: Address): ChatRoom? {
            val params: ConferenceParams? = null
            val chatRoom = core.searchChatRoom(params, localAddress, peer, arrayOfNulls<Address>(0)) ?: return null
            return withExactScheme(core, chatRoom, localAddress, peer)
        }

        @WorkerThread
        private fun withExactScheme(core: Core, chatRoom: ChatRoom, localAddress: Address?, peer: Address): ChatRoom? {
            if (!chatRoom.hasCapability(ChatRoom.Capabilities.Basic.toInt()) ||
                chatRoom.peerAddress.secure == peer.secure
            ) {
                return chatRoom
            }
            // The search returns its first match only. When conversations exist under both
            // schemes it can return the other-scheme one, so look for the exact one directly.
            val exact = core.chatRooms.find { room ->
                room.hasCapability(ChatRoom.Capabilities.Basic.toInt()) &&
                    room.hasCapability(ChatRoom.Capabilities.OneToOne.toInt()) &&
                    room.state != ChatRoom.State.Deleted &&
                    (localAddress == null || room.localAddress.weakEqual(localAddress)) &&
                    room.peerAddress.weakEqual(peer) &&
                    room.peerAddress.secure == peer.secure
            }
            if (exact != null) {
                Log.i("$TAG Found conversation [${exact.peerAddress.asStringUriOnly()}] for [${peer.asStringUriOnly()}] after skipping [${chatRoom.peerAddress.asStringUriOnly()}], its scheme differs")
                return exact
            }
            Log.i("$TAG Ignoring conversation [${chatRoom.peerAddress.asStringUriOnly()}] found for [${peer.asStringUriOnly()}], its scheme differs")
            return null
        }

        @AnyThread
        private fun isChatPeerSecure(): Boolean {
            return corePreferences.config.getString("app", "chat_peer_scheme", "sip") == "sips"
        }

        @WorkerThread
        fun getAddressAsCleanStringUriOnly(address: Address): String {
            val scheme = address.scheme ?: "sip"
            val username = address.username
            if (username.isNullOrEmpty()) {
                return "$scheme:${address.domain}"
            }
            return "$scheme:$username@${address.domain}"
        }

        @WorkerThread
        fun getDisplayAddress(address: Address): String {
            val username = address.username
            if (corePreferences.effectiveHideSipAddresses && !username.isNullOrEmpty()) {
                // AN: never show a full SIP URI when they are hidden, only the formatted number/extension (#25)
                return PhoneNumberDisplayFormatter.formatForDisplay(username)
            }
            if (corePreferences.showSipDetails) {
                // AN: Advanced "Show SIP addresses and call details": the full URI, params (transport) included
                return address.asStringUriOnly()
            }
            if (!corePreferences.effectiveOnlyDisplaySipUriUsername || username.isNullOrEmpty()) {
                return getAddressAsCleanStringUriOnly(address)
            }
            val homeDomain = getDefaultAccount()?.params?.domain
            if (address.domain == homeDomain || address.domain == corePreferences.defaultDomain) {
                return username
            }
            return getAddressAsCleanStringUriOnly(address)
        }

        @WorkerThread
        fun getDisplayName(address: Address?): String {
            if (address == null) return "[null]"
            // withheld caller ID arrives as sip:anonymous@anonymous.invalid
            if (address.username.equals("anonymous", ignoreCase = true) ||
                address.domain.equals("anonymous.invalid", ignoreCase = true)
            ) {
                return AppUtils.getString(R.string.caller_id_withheld)
            }

            val displayName = address.displayName
            if (displayName.isNullOrEmpty()) {
                val account = coreContext.core.accountList.find { account ->
                    account.params.identityAddress?.asStringUriOnly() == address.asStringUriOnly()
                }
                val localDisplayName = account?.params?.identityAddress?.displayName
                // Do not return an empty local display name
                if (!localDisplayName.isNullOrEmpty()) {
                    return localDisplayName
                }
            }

            // Do not return an empty display name.
            // AN: names stay formatted on the raw hide_sip_addresses even with show_sip_details on: the
            // toggle only adds the SIP URI below them, it never turns (206) 555-1234 back into 12065551234
            return if (displayName.isNullOrEmpty()) {
                val username = address.username
                if (!username.isNullOrEmpty() && corePreferences.hideSipAddresses) {
                    PhoneNumberDisplayFormatter.formatForDisplay(username)
                } else {
                    username ?: address.asString()
                }
            } else if (corePreferences.hideSipAddresses && displayName.none { it.isLetter() }) {
                // a caller ID name that is just the number ("+12068180879"): show it the way numbers show
                PhoneNumberDisplayFormatter.formatForDisplay(displayName)
            } else {
                displayName
            }
        }

        @WorkerThread
        fun getSingleAvailableAddressForFriend(friend: Friend): Address? {
            val addresses = friend.getListOfSipAddresses()
            val addressesCount = addresses.size
            val numbersCount = friend.phoneNumbers.size

            // Do not consider phone numbers if default account is in secure mode
            val enablePhoneNumbers = !corePreferences.hidePhoneNumbers && !isEndToEndEncryptionMandatory()

            if (addressesCount == 1 && (numbersCount == 0 || !enablePhoneNumbers)) {
                val address = addresses.first()
                Log.i("$TAG Only 1 SIP address found for contact [${friend.name}], using it")
                return address
            } else if (addressesCount == 0 && numbersCount == 1 && enablePhoneNumbers) {
                val number = friend.phoneNumbers.first()
                val address = interpretUrl(number)
                if (address != null) {
                    Log.i("$TAG Only 1 phone number found for contact [${friend.name}], using it")
                    return address
                } else {
                    Log.e("$TAG Failed to interpret phone number [$number] as SIP address")
                }
            }

            val defaultDomain = corePreferences.defaultDomain
            val currentDomain = getDefaultAccount()?.params?.identityAddress?.domain
            if (defaultDomain != currentDomain) return null

            var defaultDomainAddressesCount = 0
            var firstDefaultDomainAddress: Address? = null
            for (address in addresses) {
                if (address.domain == defaultDomain) {
                    defaultDomainAddressesCount += 1
                    firstDefaultDomainAddress = address
                }
            }
            Log.i("$TAG Friend has [$defaultDomainAddressesCount] SIP addresses on the default domain")
            if (defaultDomainAddressesCount == 1) {
                return firstDefaultDomainAddress
            }

            return null
        }

        @WorkerThread
        fun getFirstAvailableAddressForFriend(friend: Friend): Address? {
            // Return any SIP address first
            val address = friend.address ?: friend.addresses.firstOrNull()
            if (address != null) return address

            val phoneNumbers = friend.phoneNumbers
            // If no SIP address stored in Friend, check for SIP address in phone numbers presence
            for (phoneNumber in phoneNumbers) {
                val presenceModel = friend.getPresenceModelForUriOrTel(phoneNumber)
                val hasPresenceInfo = !presenceModel?.contact.isNullOrEmpty()
                if (presenceModel != null && hasPresenceInfo) {
                    val contact = presenceModel.contact
                    if (!contact.isNullOrEmpty()) {
                        val address = coreContext.core.interpretUrl(contact, false)
                        if (address != null) {
                            address.clean() // To remove ;user=phone
                            return address
                        }
                    }
                }
            }

            // Finally format any phone number as SIP address
            for (phoneNumber in phoneNumbers) {
                val address = coreContext.core.interpretUrl(phoneNumber, false)
                if (address != null) {
                    return address
                }
            }

            return null
        }

        @WorkerThread
        fun getPhoneNumberLinkedToSipAddressByPresence(friend: Friend, sipAddress: Address): String? {
            for (phoneNumber in friend.phoneNumbers) {
                val presenceModel = friend.getPresenceModelForUriOrTel(phoneNumber)
                if (presenceModel != null) {
                    val contact = presenceModel.contact
                    if (!contact.isNullOrEmpty()) {
                        if (
                            sipAddress.asStringUriOnly() == contact ||
                            Factory.instance().createAddress(contact)?.weakEqual(sipAddress) == true
                        ) {
                            Log.i("$TAG SIP address [$sipAddress] is presence contact address for phone number [$phoneNumber]")
                            return phoneNumber
                        }
                    }
                }
            }
            return null
        }

        @WorkerThread
        fun isSipAddressLinkedToPhoneNumberByPresence(friend: Friend, sipAddress: Address): Boolean {
            return !getPhoneNumberLinkedToSipAddressByPresence(friend, sipAddress).isNullOrEmpty()
        }

        @AnyThread
        fun isCallIncoming(callState: Call.State): Boolean {
            return when (callState) {
                Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> true
                else -> false
            }
        }

        @AnyThread
        fun isCallOutgoing(callState: Call.State, considerEarlyMedia: Boolean = true): Boolean {
            return when (callState) {
                Call.State.OutgoingInit, Call.State.OutgoingProgress, Call.State.OutgoingRinging -> true
                Call.State.OutgoingEarlyMedia -> considerEarlyMedia
                else -> false
            }
        }

        @AnyThread
        fun isCallPaused(callState: Call.State): Boolean {
            return when (callState) {
                Call.State.Pausing, Call.State.Paused, Call.State.PausedByRemote, Call.State.Resuming -> true
                else -> false
            }
        }

        @AnyThread
        fun isCallEnding(callState: Call.State, considerReleasedAsEnding: Boolean = false): Boolean {
            return when (callState) {
                Call.State.End, Call.State.Error -> true
                Call.State.Released -> considerReleasedAsEnding
                else -> false
            }
        }

        @AnyThread
        fun isCallActive(callState: Call.State): Boolean {
            return when (callState) {
                Call.State.Connected, Call.State.StreamsRunning, Call.State.UpdatedByRemote, Call.State.Updating -> true
                else -> false
            }
        }

        @WorkerThread
        fun getCallErrorInfoToast(call: Call): String {
            val errorInfo = call.errorInfo
            Log.w(
                "$TAG Call error reason is [${errorInfo.reason}](${errorInfo.protocolCode}): ${errorInfo.phrase}"
            )
            return when (errorInfo.reason) {
                Reason.Busy -> {
                    AppUtils.getString(R.string.call_error_user_busy_toast)
                }
                Reason.IOError -> {
                    AppUtils.getString(R.string.call_error_io_error_toast)
                }
                Reason.NotAcceptable -> {
                    AppUtils.getString(R.string.call_error_incompatible_media_params_toast)
                }
                Reason.NotFound -> {
                    AppUtils.getString(R.string.call_error_user_not_found_toast)
                }
                Reason.ServerTimeout -> {
                    AppUtils.getString(R.string.call_error_server_timeout_toast)
                }
                Reason.TemporarilyUnavailable -> {
                    AppUtils.getString(R.string.call_error_temporarily_unavailable_toast)
                }
                else -> {
                    "${errorInfo.protocolCode} / ${errorInfo.phrase}"
                }
            }
        }

        @WorkerThread
        fun isEndToEndEncryptedChatAvailable(core: Core): Boolean {
            return core.isLimeX3DhEnabled &&
                core.defaultAccount?.params?.limeServerUrl != null &&
                core.defaultAccount?.params?.conferenceFactoryUri != null
        }

        @WorkerThread
        fun isGroupChatAvailable(core: Core): Boolean {
            return core.defaultAccount?.params?.conferenceFactoryUri != null
        }

        @WorkerThread
        fun isRemoteConferencingAvailable(core: Core): Boolean {
            return core.defaultAccount?.params?.audioVideoConferenceFactoryAddress != null
        }

        @WorkerThread
        fun isVideoEnabled(call: Call): Boolean {
            if (!call.core.isVideoEnabled) {
                Log.w("$TAG Video is disabled in Core, assume call is audio only")
                return false
            }

            val conference = call.conference
            val isConference = conference != null

            val isIncoming = isCallIncoming(call.state)
            return if (isConference || getConferenceInfoIfAny(call) != null) {
                true
            } else if (isIncoming || call.state == Call.State.Connected) { // In connected state call.currentParams.isVideoEnabled will return false...
                // An offer with a video stream (e.g. a ring group whose SIP profile adds one) isn't a
                // video call when this device can't do video at all (#30)
                call.core.isVideoEnabled &&
                    call.remoteParams?.isVideoEnabled == true && call.remoteParams?.videoDirection != MediaDirection.Inactive
            } else {
                call.currentParams.isVideoEnabled && call.currentParams.videoDirection != MediaDirection.Inactive
            }
        }

        @WorkerThread
        fun getConferenceInfoIfAny(call: Call): ConferenceInfo? {
            val remoteContactAddress = call.remoteContactAddress
            return if (remoteContactAddress != null) {
                call.core.findConferenceInformationFromUri(remoteContactAddress) ?: call.callLog.conferenceInfo
            } else {
                call.callLog.conferenceInfo
            }
        }

        @WorkerThread
        fun createConferenceScheduler(account: Account?): ConferenceScheduler {
            if (!account?.params?.ccmpServerUrl.isNullOrEmpty()) {
                Log.i(
                    "$TAG CCMP server URL has been set in Account's params, using CCMP conference scheduler"
                )
                return coreContext.core.createConferenceSchedulerWithType(
                    account,
                    ConferenceScheduler.Type.CCMP
                )
            }
            Log.i(
                "$TAG CCMP server URL hasn't been set in Account's params, using SIP conference scheduler"
            )
            return coreContext.core.createConferenceSchedulerWithType(
                account,
                ConferenceScheduler.Type.SIP
            )
        }

        @WorkerThread
        fun createGroupCall(account: Account?, subject: String): Conference? {
            val core = coreContext.core
            val conferenceParams = core.createConferenceParams(null)
            conferenceParams.isVideoEnabled = true
            conferenceParams.account = account
            conferenceParams.subject = subject

            // Enable end-to-end encryption if client supports it
            conferenceParams.securityLevel = if (corePreferences.createEndToEndEncryptedMeetingsAndGroupCalls) {
                Log.i("$TAG Requesting EndToEnd security level for conference")
                Conference.SecurityLevel.EndToEnd
            } else {
                Log.i("$TAG Requesting PointToPoint security level for conference")
                Conference.SecurityLevel.PointToPoint
            }

            // Allows to have a chat room within the conference
            conferenceParams.isChatEnabled = true

            Log.i("$TAG Creating group call with subject ${conferenceParams.subject}")
            return core.createConferenceWithParams(conferenceParams)
        }

        @WorkerThread
        fun getChatRoomParamsForMeetingInvitationsAndUpdates(): ConferenceParams? {
            val core = coreContext.core
            val chatRoomParams = core.createConferenceParams(null)
            chatRoomParams.isChatEnabled = true
            chatRoomParams.isGroupEnabled = false
            chatRoomParams.subject = "Meeting invitation" // Won't be used
            val chatParams = chatRoomParams.chatParams ?: return null

            if (isEndToEndEncryptedChatAvailable(core)) {
                Log.i("$TAG LIME is available, sending invitation through 1-1 E2E encrypted chat rooms with each participant")
                chatParams.backend = ChatRoom.Backend.FlexisipChat
                chatRoomParams.securityLevel = Conference.SecurityLevel.EndToEnd
            } else {
                Log.w("$TAG LIME is not available, sending invitation through 1-1 clear text chat rooms with each participant")
                chatParams.backend = ChatRoom.Backend.Basic
                chatRoomParams.securityLevel = Conference.SecurityLevel.None
            }
            return chatRoomParams
        }

        @WorkerThread
        fun getChatRoomParamsForOneToOneConversationWithAddress(address: Address, conference: Conference? = null): ConferenceParams? {
            val account = getDefaultAccount() ?: return null

            val params = coreContext.core.createConferenceParams(conference)
            params.isChatEnabled = true
            params.isGroupEnabled = false
            params.account = account
            params.subject = AppUtils.getString(R.string.conversation_one_to_one_hidden_subject)
            val chatParams = params.chatParams ?: return null

            val sameDomain = address.domain == corePreferences.defaultDomain && address.domain == account.params.domain
            if (account.params.instantMessagingEncryptionMandatory && !sameDomain) {
                return null
            }
            // AN: a 1-1 conversation is always a basic one (a SIP MESSAGE to the PBX), even when a
            // conference factory is set: the group chat server only does groups, and holds a 1-1
            // conversation's texts forever. The peer must come from getChatPeerAddress.
            chatParams.backend = ChatRoom.Backend.Basic
            params.securityLevel = Conference.SecurityLevel.None
            return params
        }

        @WorkerThread
        fun arePushNotificationsAvailable(core: Core): Boolean {
            if (!core.isPushNotificationAvailable) {
                Log.w(
                    "$TAG Push notifications aren't available in the Core, disable account creation"
                )
                return false
            }

            val pushConfig = core.pushNotificationConfig
            if (pushConfig == null) {
                Log.w(
                    "$TAG Core's push notifications configuration is null, disable account creation"
                )
                return false
            }

            if (pushConfig.provider.isNullOrEmpty()) {
                Log.w(
                    "$TAG Core's push notifications configuration provider is null or empty, disable account creation"
                )
                return false
            }
            if (pushConfig.param.isNullOrEmpty()) {
                Log.w(
                    "$TAG Core's push notifications configuration param is null or empty, disable account creation"
                )
                return false
            }
            if (pushConfig.prid.isNullOrEmpty()) {
                Log.w(
                    "$TAG Core's push notifications configuration prid is null or empty, disable account creation"
                )
                return false
            }

            Log.i("$TAG Push notifications seems to be available")
            return true
        }

        @WorkerThread
        fun isCallLogMissed(callLog: CallLog): Boolean {
            if (callLog.dir == Dir.Outgoing) return false
            return callLog.status == Status.Missed ||
                callLog.status == Status.Aborted ||
                callLog.status == Status.EarlyAborted
        }

        @AnyThread
        @IntegerRes
        fun getCallIconResId(callStatus: Status, callDir: Dir): Int {
            return when (callStatus) {
                Status.Missed -> {
                    if (callDir == Dir.Outgoing) {
                        R.drawable.outgoing_call_missed
                    } else {
                        R.drawable.incoming_call_missed
                    }
                }

                Status.Success -> {
                    if (callDir == Dir.Outgoing) {
                        R.drawable.outgoing_call
                    } else {
                        R.drawable.incoming_call
                    }
                }

                else -> {
                    if (callDir == Dir.Outgoing) {
                        R.drawable.outgoing_call_rejected
                    } else {
                        R.drawable.incoming_call_rejected
                    }
                }
            }
        }

        @AnyThread
        @DrawableRes
        fun getChatIconResId(chatState: ChatMessage.State): Int {
            return when (chatState) {
                ChatMessage.State.Displayed, ChatMessage.State.FileTransferDone -> {
                    R.drawable.checks
                }
                ChatMessage.State.DeliveredToUser -> {
                    R.drawable.check
                }
                ChatMessage.State.Delivered -> {
                    R.drawable.envelope_simple
                }
                ChatMessage.State.NotDelivered, ChatMessage.State.FileTransferError -> {
                    R.drawable.warning_circle
                }
                ChatMessage.State.InProgress, ChatMessage.State.FileTransferInProgress -> {
                    R.drawable.animated_in_progress
                }
                ChatMessage.State.PendingDelivery, ChatMessage.State.Queued -> {
                    R.drawable.hourglass
                }
                else -> {
                    R.drawable.animated_in_progress
                }
            }
        }

        @WorkerThread
        fun getComposingIconAndText(chatRoom: ChatRoom): Pair<Int, String> {
            val composing = chatRoom.isRemoteComposing
            if (!composing) {
                return Pair(0, "")
            }

            val icon = R.drawable.chat_teardrop_dots
            val composingFriends = arrayListOf<String>()
            var label = ""
            for (participant in chatRoom.composingParticipants) {
                val address = participant.address
                val avatar = coreContext.contactsManager.getContactAvatarModelForAddress(address)
                val name = avatar.name.value ?: getDisplayName(address)
                composingFriends.add(name)
                label += "$name, "
            }
            if (composingFriends.isNotEmpty()) {
                label = label.dropLast(2)

                // TODO: use voice recording content type to change icon/text
                val format = AppUtils.getStringWithPlural(
                    R.plurals.conversation_composing_label,
                    composingFriends.size,
                    label
                )
                return Pair(icon, format)
            }

            return Pair(icon, label)
        }

        @AnyThread
        fun formatEphemeralExpiration(duration: Long): String {
            return when (duration) {
                0L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_disabled
                )
                60L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_one_minute
                )
                3600L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_one_hour
                )
                86400L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_one_day
                )
                259200L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_three_days
                )
                604800L -> AppUtils.getString(
                    R.string.conversation_ephemeral_messages_duration_one_week
                )
                else -> "$duration s"
            }
        }

        @WorkerThread
        fun getConversationId(chatRoom: ChatRoom): String {
            return chatRoom.identifier ?: ""
        }

        @WorkerThread
        fun isChatRoomAGroup(chatRoom: ChatRoom): Boolean {
            val oneToOne = chatRoom.hasCapability(ChatRoom.Capabilities.OneToOne.toInt())
            val conference = chatRoom.hasCapability(ChatRoom.Capabilities.Conference.toInt())
            return !oneToOne && conference
        }

        /** A conversation by its local and peer addresses as stored in the abandoned list, empty ones included. */
        @WorkerThread
        fun findChatRoomByAddresses(core: Core, local: String, peer: String): ChatRoom? {
            val identifier = "${AbandonedChatRooms.normalize(peer)}##${AbandonedChatRooms.normalize(local)}"
            core.searchChatRoomByIdentifier(identifier)?.let { return it }
            val localAddress = core.interpretUrl(local, false) ?: return null
            val peerAddress = core.interpretUrl(peer, false) ?: return null
            val params: ConferenceParams? = null
            return core.searchChatRoom(params, localAddress, peerAddress, arrayOfNulls<Address>(0))
        }

        private val deletedByUser = HashSet<String>()

        /**
         * The user asked to delete [chatRoom]: only then does the list say "conversation deleted". The app also
         * deletes conversations by itself (a group the server didn't create, old ones on the group chat server)
         * and the SDK deletes a group the server refused, all without a word.
         */
        @WorkerThread
        fun markDeletedByUser(chatRoom: ChatRoom) {
            val id = getConversationId(chatRoom)
            if (id.isNotEmpty()) synchronized(deletedByUser) { deletedByUser.add(id) }
        }

        /** Whether the user asked to delete [chatRoom], now deleted; forgets it. */
        @WorkerThread
        fun takeDeletedByUser(chatRoom: ChatRoom): Boolean {
            val id = getConversationId(chatRoom)
            return id.isNotEmpty() && synchronized(deletedByUser) { deletedByUser.remove(id) }
        }

        /**
         * Puts [chatRoom] in the abandoned list (see [AbandonedChatRooms]), its leave tried: left out of the lists,
         * deleted again when its account registers and, if the SDK still keeps it, removed from the database at the
         * next start.
         */
        @WorkerThread
        fun addAbandonedChatRoom(chatRoom: ChatRoom): Boolean {
            val peer = chatRoom.peerAddress.asStringUriOnly()
            val local = chatRoom.localAddress.asStringUriOnly()
            if (!AbandonedChatRooms.isStorable(peer)) return false
            val config = coreContext.core.config
            val entries = AbandonedChatRooms.parse(config.getString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY, null))
            val entry = AbandonedChatRooms.Entry(local, peer)
            if (entries.none { it.key == entry.key }) {
                config.setString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY, AbandonedChatRooms.serialize(entries + entry))
                config.sync()
                Log.i("$TAG Conversation [${getConversationId(chatRoom)}] added to the abandoned list")
            }
            // Only called once the app asked the SDK to delete it, which is the leave
            markLeaveTried(entry.key)
            return true
        }

        /** The leave of the abandoned conversation [key] was tried: a later start may remove it from the database. */
        @WorkerThread
        fun markLeaveTried(key: String) {
            val config = coreContext.core.config
            val tried = AbandonedChatRooms.parseKeys(config.getString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY_LEAVE_TRIED, null))
            if (key !in tried) {
                config.setString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY_LEAVE_TRIED, AbandonedChatRooms.serializeKeys(tried + key))
                config.sync()
            }
        }

        /** The keys of the abandoned list, see [AbandonedChatRooms]. */
        @WorkerThread
        fun getAbandonedChatRoomKeys(): Set<String> {
            val stored = coreContext.core.config.getString(AbandonedChatRooms.CONFIG_SECTION, AbandonedChatRooms.CONFIG_KEY, null)
            return AbandonedChatRooms.parse(stored).mapTo(HashSet()) { it.key }
        }

        @WorkerThread
        fun isAbandoned(chatRoom: ChatRoom, keys: Set<String>): Boolean {
            if (keys.isEmpty() || chatRoom.hasCapability(ChatRoom.Capabilities.Basic.toInt())) return false
            return AbandonedChatRooms.key(chatRoom.localAddress.asStringUriOnly(), chatRoom.peerAddress.asStringUriOnly()) in keys
        }

        /** A 1-1 conversation an earlier version made on the group chat server, see [LegacyOneToOneRooms]. */
        @WorkerThread
        fun isLegacyOneToOne(chatRoom: ChatRoom): Boolean {
            return LegacyOneToOneRooms.isLegacy(chatRoom.capabilities)
        }

        /** The other participant of a legacy 1-1 conversation: its peer is the group chat server's address. */
        @WorkerThread
        private fun getLegacyOneToOneParticipant(chatRoom: ChatRoom): Address? {
            val local = chatRoom.localAddress
            return chatRoom.participants.map { it.address }.firstOrNull { !it.weakEqual(local) }
        }

        /** The number or extension a 1-1 conversation is with, as PbxNumberForm.key; null for groups. */
        @WorkerThread
        private fun getOneToOneKey(chatRoom: ChatRoom, legacy: Boolean): String? {
            val address: Address = when {
                legacy -> getLegacyOneToOneParticipant(chatRoom)
                chatRoom.hasCapability(ChatRoom.Capabilities.Basic.toInt()) -> chatRoom.peerAddress
                else -> null
            } ?: return null
            val username = address.username ?: return null
            val account = chatRoom.account ?: getDefaultAccount()
            return PbxNumberForm.key(username, address.domain, account?.params?.internationalPrefix)
        }

        /** The legacy 1-1 conversations of [chatRooms] to leave out of a list, see [LegacyOneToOneRooms.hidden]. */
        @WorkerThread
        fun getHiddenLegacyOneToOneRooms(chatRooms: List<ChatRoom>): Set<ChatRoom> {
            if (chatRooms.none { isLegacyOneToOne(it) }) return emptySet()
            val rooms = chatRooms.map { room ->
                val legacy = isLegacyOneToOne(room)
                LegacyOneToOneRooms.Room(
                    room,
                    legacy,
                    getOneToOneKey(room, legacy),
                    { room.lastMessageInHistory != null },
                    room.lastUpdateTime
                )
            }
            return LegacyOneToOneRooms.hidden(rooms)
        }

        /** Whether [chatRoom] is a basic 1-1 conversation with texts and [legacy] one for the same number. */
        @WorkerThread
        fun replacesLegacyOneToOne(chatRoom: ChatRoom, legacy: ChatRoom): Boolean {
            if (!isLegacyOneToOne(legacy) || isLegacyOneToOne(chatRoom)) return false
            val key = getOneToOneKey(chatRoom, false) ?: return false
            return key == getOneToOneKey(legacy, true) && chatRoom.lastMessageInHistory != null
        }

        /**
         * The basic 1-1 conversation to use for a legacy one: found, or created (empty) for its other
         * participant in the PBX form. Null if it has no participant or the account can't chat with it.
         */
        @WorkerThread
        fun getBasicRoomForLegacyOneToOne(core: Core, legacy: ChatRoom): ChatRoom? {
            val address = getLegacyOneToOneParticipant(legacy) ?: return null
            val account = legacy.account ?: getDefaultAccount() ?: return null
            val params = getChatRoomParamsForOneToOneConversationWithAddress(address) ?: return null
            params.account = account
            val participants = arrayOf(getChatPeerAddress(address, account))
            val local = account.params.identityAddress
            val room = searchOneToOneChatRoom(core, params, local, participants)
                ?: core.createChatRoom(params, participants)
            Log.i(
                "$TAG Using [${room?.let { getConversationId(it) }}] for 1-1 conversation [${getConversationId(legacy)}] on the group chat server"
            )
            return room
        }

        @WorkerThread
        fun getRecordingFilePathForAddress(address: Address): String {
            val extension = if (corePreferences.callRecordingUseSmffFormat) {
                RECORDING_SMFF_FILE_EXTENSION
            } else {
                RECORDING_MKV_FILE_EXTENSION
            }
            Log.i("$TAG Using [$extension] file format for call recording")
            val fileName = "${RECORDING_FILE_NAME_HEADER}${address.asStringUriOnly()}${RECORDING_FILE_NAME_URI_TIMESTAMP_SEPARATOR}${System.currentTimeMillis()}$extension"
            return FileUtils.getFileStoragePath(fileName, isRecording = true).absolutePath
        }

        @WorkerThread
        fun callStateToString(state: Call.State): String {
            return when (state) {
                Call.State.IncomingEarlyMedia, Call.State.IncomingReceived -> {
                    AppUtils.getString(R.string.call_state_incoming_received)
                }
                Call.State.OutgoingInit, Call.State.OutgoingProgress -> {
                    AppUtils.getString(R.string.call_state_outgoing_progress)
                }
                Call.State.OutgoingRinging, Call.State.OutgoingEarlyMedia -> {
                    AppUtils.getString(R.string.call_state_outgoing_ringing)
                }
                Call.State.Connected, Call.State.StreamsRunning, Call.State.Updating, Call.State.UpdatedByRemote -> {
                    AppUtils.getString(R.string.call_state_connected)
                }
                Call.State.Pausing, Call.State.Paused, Call.State.PausedByRemote -> {
                    AppUtils.getString(R.string.call_state_paused)
                }
                Call.State.Resuming -> {
                    AppUtils.getString(R.string.call_state_resuming)
                }
                Call.State.End, Call.State.Released, Call.State.Error -> {
                    AppUtils.getString(R.string.call_state_ended)
                }
                else -> {
                    // TODO: handle other states?
                    ""
                }
            }
        }

        @WorkerThread
        fun getFormattedTextDescribingMessage(message: ChatMessage): Spannable {
            val pair = getTextDescribingMessage(message)
            val builder = SpannableStringBuilder(
                "${pair.first} ${pair.second}".trim()
            )
            if (pair.first.isNotEmpty()) { // prevent error log due to zero length exclusive span
                builder.setSpan(
                    StyleSpan(Typeface.ITALIC),
                    0,
                    pair.first.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            return builder.toSpannable()
        }

        @WorkerThread
        fun getPlainTextDescribingMessage(message: ChatMessage): String {
            val pair = getTextDescribingMessage(message)
            return "${pair.first} ${pair.second}".trim()
        }

        @WorkerThread
        private fun getTextDescribingMessage(message: ChatMessage): Pair<String, String> {
            // Check if message is empty (when deleted by its sender, for everyone)
            if (message.isRetracted) {
                val text = if (message.isOutgoing) {
                    AppUtils.getString(R.string.conversation_message_content_deleted_by_us_label)
                } else {
                    AppUtils.getString(R.string.conversation_message_content_deleted_label)
                }
                return Pair(text, "")
            }

            // If message contains text, then use that
            var text = message.contents.find { content -> content.isText }?.utf8Text.orEmpty()
            var contentDescription = ""

            if (text.isEmpty()) {
                val firstContent = message.contents.firstOrNull()
                if (firstContent?.isIcalendar == true) {
                    val conferenceInfo = Factory.instance().createConferenceInfoFromIcalendarContent(
                        firstContent
                    )
                    if (conferenceInfo != null) {
                        text = conferenceInfo.subject.orEmpty()
                        contentDescription = when (conferenceInfo.state) {
                            ConferenceInfo.State.Cancelled -> {
                                AppUtils.getString(
                                    R.string.message_meeting_invitation_cancelled_content_description
                                )
                            }
                            ConferenceInfo.State.Updated -> {
                                AppUtils.getString(
                                    R.string.message_meeting_invitation_updated_content_description
                                )
                            }
                            else -> {
                                AppUtils.getString(
                                    R.string.message_meeting_invitation_content_description
                                )
                            }
                        }
                    } else {
                        Log.e(
                            "$TAG Failed to parse content with iCalendar content type as conference info!"
                        )
                        text = firstContent.name.orEmpty()
                    }
                } else if (firstContent?.isVoiceRecording == true) {
                    val label = AppUtils.getString(
                        R.string.message_voice_message_content_description
                    )
                    val formattedDuration = SimpleDateFormat(
                        "mm:ss",
                        Locale.getDefault()
                    ).format(firstContent.fileDuration) // duration is in ms
                    contentDescription = "$label ($formattedDuration)"
                } else {
                    for (content in message.contents) {
                        if (text.isNotEmpty()) {
                            text += ", "
                        }
                        if (!content.name.isNullOrEmpty()) {
                            text += content.name
                        }
                    }
                }
            }

            return Pair(contentDescription, text)
        }

        @WorkerThread
        fun chatRoomConfigureEphemeralMessagesLifetime(chatRoom: ChatRoom, lifetime: Long) {
            if (lifetime == 0L) {
                if (chatRoom.isEphemeralEnabled) {
                    Log.i("$TAG Disabling ephemeral messages")
                    chatRoom.isEphemeralEnabled = false
                }
            } else {
                if (!chatRoom.isEphemeralEnabled) {
                    Log.i("$TAG Enabling ephemeral messages")
                    chatRoom.isEphemeralEnabled = true
                }

                if (chatRoom.ephemeralLifetime != lifetime) {
                    Log.i("$TAG Updating lifetime to [$lifetime]")
                    chatRoom.ephemeralLifetime = lifetime
                }
            }
            Log.i(
                "$TAG Ephemeral messages are [${if (chatRoom.isEphemeralEnabled) "enabled" else "disabled"}], lifetime is [${chatRoom.ephemeralLifetime}]"
            )
        }

        @WorkerThread
        fun getAvatarModelForConferenceInfo(conferenceInfo: ConferenceInfo): ContactAvatarModel {
            val fakeFriend = coreContext.core.createFriend()
            fakeFriend.address = conferenceInfo.uri
            fakeFriend.name = conferenceInfo.subject

            val avatarModel = ContactAvatarModel(fakeFriend)
            avatarModel.defaultToConferenceIcon.postValue(true)
            avatarModel.skipInitials.postValue(true)
            avatarModel.showTrust.postValue(false)

            return avatarModel
        }

        @WorkerThread
        fun getAudioDeviceName(device: AudioDevice): String {
            return when (device.type) {
                AudioDevice.Type.Microphone -> {
                    AppUtils.getString(R.string.call_audio_device_type_microphone)
                }
                AudioDevice.Type.Earpiece -> {
                    AppUtils.getString(R.string.call_audio_device_type_earpiece)
                }
                AudioDevice.Type.Speaker -> {
                    AppUtils.getString(R.string.call_audio_device_type_speaker)
                }
                AudioDevice.Type.Headset -> {
                    AppUtils.getString(R.string.call_audio_device_type_headset)
                }
                AudioDevice.Type.Headphones -> {
                    AppUtils.getString(R.string.call_audio_device_type_headphones)
                }
                AudioDevice.Type.Bluetooth -> {
                    AppUtils.getFormattedString(
                        R.string.call_audio_device_type_bluetooth,
                        device.deviceName
                    )
                }
                AudioDevice.Type.HearingAid -> {
                    AppUtils.getFormattedString(
                        R.string.call_audio_device_type_hearing_aid,
                        device.deviceName
                    )
                }
                AudioDevice.Type.Hdmi -> {
                    AppUtils.getString(R.string.call_audio_device_type_hdmi)
                }
                else -> "${device.deviceName}(${device.type})"
            }
        }

        @AnyThread
        fun jwtTokenToJson(token: String): JSONObject? {
            val parts = token.split(".")
            if (parts.size < 2) {
                Log.e("$TAG Failed to parse JWT token, at least a '.' character was expected!")
                return null
            }

            // base64url -> standard base64
            var b64 = parts[1].replace("-", "+").replace("_", "/")
            // Fix padding if needed
            while (b64.length % 4 != 0) {
                b64 = "$b64="
            }
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val decoded = String(bytes, charset("UTF-8"))
                val json = JSONObject(decoded)
                Log.i("$TAG Successfully decoded JWT token")
                return json
            } catch (exception: Exception) {
                Log.e("$TAG Failed to parse base64: $exception")
            }

            return null
        }
    }
}
