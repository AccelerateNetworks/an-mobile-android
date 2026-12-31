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
package org.linphone.contacts

import android.content.ContentUris
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import androidx.core.text.isDigitsOnly
import androidx.loader.app.LoaderManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.core.Account
import org.linphone.core.Address
import org.linphone.core.ConferenceInfo
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.Friend
import org.linphone.core.FriendList
import org.linphone.core.FriendListListenerStub
import org.linphone.core.GlobalState
import org.linphone.core.MagicSearch
import org.linphone.core.MagicSearchListenerStub
import org.linphone.core.RegistrationState
import org.linphone.core.SecurityLevel
import org.linphone.core.tools.Log
import org.linphone.ui.main.MainActivity
import org.linphone.ui.main.contacts.model.ContactAvatarModel
import org.linphone.ui.main.contacts.model.ContactNumberOrAddressClickListener
import org.linphone.ui.main.contacts.model.ContactNumberOrAddressModel
import org.linphone.ui.main.model.isEndToEndEncryptionMandatory
import org.linphone.utils.AppUtils
import org.linphone.utils.ImageUtils
import org.linphone.utils.LinphoneUtils
import org.linphone.utils.PhoneNumberDisplayFormatter
import org.linphone.utils.PhoneNumberUtils
import org.linphone.utils.ShortcutUtils
import java.io.FileNotFoundException

class ContactsManager
    @UiThread
    constructor() {
    companion object {
        private const val TAG = "[Contacts Manager]"

        // Each watched extension is one SUBSCRIBE dialog per device through Flexisip to the PBX.
        // A 213-extension domain would otherwise open 200+ dialogs per phone.
        private const val DIRECTORY_PRESENCE_MAX = 100

        private const val DELAY_BEFORE_RELOADING_CONTACTS_AFTER_PRESENCE_RECEIVED = 1000L // 1 second
        private const val DELAY_BEFORE_RELOADING_CONTACTS_AFTER_MAGIC_SEARCH_RESULT = 1000L // 1 second
        private const val FRIEND_LIST_TEMPORARY_STORED_REMOTE_DIRECTORY = "TempRemoteDirectoryContacts"

        // [app] key: hash of the directory list the SDK last imported (see DirectoryChangeCheck)
        private const val DIRECTORY_HASH_KEY = "directory_list_hash"
    }

    // core thread only: a newer check makes an older one's answer stale
    private var directoryCheckGeneration = 0
    private var directoryPendingHash: Pair<String, String>? = null

    private var nativeContactsLoaded = false

    private val listeners = arrayListOf<ContactsListener>()

    private val knownContactsAvatarsMap = hashMapOf<String, ContactAvatarModel>()
    private val unknownContactsAvatarsMap = hashMapOf<String, ContactAvatarModel>()
    private val conferenceAvatarMap = hashMapOf<String, ContactAvatarModel>()
    private val magicSearchMap = hashMapOf<String, MagicSearch>()

    private val unknownRemoteContactDirectoriesContactsMap = arrayListOf<String>()

    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var reloadPresenceContactsJob: Job? = null
    private var reloadRemoteContactsJob: Job? = null

    private var loadContactsOnlyFromDefaultDirectory = true

    private val magicSearchListener = object : MagicSearchListenerStub() {
        @WorkerThread
        override fun onSearchResultsReceived(magicSearch: MagicSearch) {
            var queriedSipUri = ""
            for ((key, value) in magicSearchMap.entries) {
                if (value == magicSearch) {
                    queriedSipUri = key
                }
            }

            val results = magicSearch.lastSearch
            Log.i(
                "$TAG [${results.size}] magic search results available for query upon SIP URI [$queriedSipUri]"
            )

            var found = false
            if (results.isNotEmpty()) {
                val result = results.first { it.friend != null }
                if (result != null) {
                    val friend = result.friend!!
                    Log.i("$TAG Found matching friend in source [${result.sourceFlags}]")
                    val address = result.address?.asStringUriOnly().orEmpty()
                    if (address.isEmpty() || (queriedSipUri.isNotEmpty() && queriedSipUri != address)) {
                        Log.w("$TAG Received friend [${friend.name}] with SIP URI [$address] doesn't match queried SIP URI [$queriedSipUri]")
                    } else {
                        found = true
                        reloadRemoteContactsJob?.cancel()

                        // Store friend in app's cache to be re-used in call history, conversations, etc...
                        val temporaryFriendList = getRemoteContactDirectoriesCacheFriendList()
                        temporaryFriendList.addFriend(friend)
                        newContactAdded(friend)
                        Log.i(
                            "$TAG Stored discovered friend [${friend.name}] in temporary friend list, for later use"
                        )

                        for (listener in listeners) {
                            listener.onContactFoundInRemoteDirectory(friend)
                        }

                        reloadRemoteContactsJob = coroutineScope.launch {
                            delay(DELAY_BEFORE_RELOADING_CONTACTS_AFTER_MAGIC_SEARCH_RESULT)
                            coreContext.postOnCoreThread {
                                Log.i("$TAG At least a new SIP address was discovered, reloading contacts")
                                conferenceAvatarMap.values.forEach(ContactAvatarModel::destroy)
                                conferenceAvatarMap.clear()

                                notifyContactsListChanged()
                            }
                        }
                    }
                }
            }

            if (queriedSipUri.isNotEmpty()) {
                magicSearchMap.remove(queriedSipUri)
                if (!found) {
                    Log.i(
                        "$TAG SIP URI [$queriedSipUri] wasn't found in remote directories, adding it to unknown list to prevent further queries"
                    )
                    unknownRemoteContactDirectoriesContactsMap.add(queriedSipUri)
                }
            }
            magicSearch.removeListener(this)
        }
    }

    private val friendListListener: FriendListListenerStub = object : FriendListListenerStub() {
        @WorkerThread
        override fun onPresenceReceived(friendList: FriendList, friends: Array<out Friend?>) {
            if (friendList.isSubscriptionBodyless) {
                Log.i("$TAG Bodyless friendlist [${withoutQuery(friendList.displayName)}] presence received")

                var atLeastOneFriendAdded = false
                for (friend in friends) {
                    if (friend != null) {
                        val address = friend.address
                        if (address != null) {
                            Log.i(
                                "$TAG Newly discovered SIP Address [${address.asStringUriOnly()}] for friend [${friend.name}] in bodyless list [${withoutQuery(friendList.displayName)}]"
                            )
                            newContactAddedWithSipUri(friend, address)
                            atLeastOneFriendAdded = true
                        }
                    }
                }

                if (atLeastOneFriendAdded) {
                    notifyContactsListChanged()
                } else {
                    Log.w("$TAG No new friend detected in the received bodyless friendlist, not refreshing contacts in app")
                }
            }
        }

        @WorkerThread
        override fun onNewSipAddressDiscovered(
            friendList: FriendList,
            friend: Friend,
            sipUri: String
        ) {
            reloadPresenceContactsJob?.cancel()
            Log.d(
                "$TAG Newly discovered SIP Address [$sipUri] for friend [${friend.name}] in list [${withoutQuery(friendList.displayName)}]"
            )
            val address = Factory.instance().createAddress(sipUri)
            if (address != null) {
                Log.i("$TAG Storing discovered SIP URI inside Friend")
                friend.edit()
                friend.addAddress(address)
                friend.done()

                newContactAddedWithSipUri(friend, address)
            } else {
                Log.e("$TAG Failed to parse SIP URI [$sipUri] as Address!")
            }

            reloadPresenceContactsJob = coroutineScope.launch {
                delay(DELAY_BEFORE_RELOADING_CONTACTS_AFTER_PRESENCE_RECEIVED)
                coreContext.postOnCoreThread {
                    Log.i("$TAG At least a new SIP address was discovered, reloading contacts")
                    conferenceAvatarMap.values.forEach(ContactAvatarModel::destroy)
                    conferenceAvatarMap.clear()

                    notifyContactsListChanged()
                }
            }
        }

        @WorkerThread
        override fun onContactCreated(friendList: FriendList, linphoneFriend: Friend) {
            invalidatePhoneNumberIndex()
            for (address in linphoneFriend.addresses) {
                removeUnknownAddressFromMap(address)
            }
        }

        @WorkerThread
        override fun onContactDeleted(friendList: FriendList, linphoneFriend: Friend) {
            invalidatePhoneNumberIndex()
            for (address in linphoneFriend.addresses) {
                removeKnownAddressFromMap(address)
            }
        }

        @WorkerThread
        override fun onContactUpdated(
            friendList: FriendList,
            newFriend: Friend,
            oldFriend: Friend
        ) {
            invalidatePhoneNumberIndex()
            for (address in oldFriend.addresses) {
                removeKnownAddressFromMap(address)
            }
            for (address in newFriend.addresses) {
                removeUnknownAddressFromMap(address)
            }
        }

        @WorkerThread
        override fun onSyncStatusChanged(
            friendList: FriendList,
            status: FriendList.SyncStatus?,
            message: String?
        ) {
            Log.i("$TAG Friend list [${withoutQuery(friendList.displayName)}] sync status changed to [$status]")
            invalidatePhoneNumberIndex()
            when (status) {
                FriendList.SyncStatus.Successful -> {
                    if (friendList.type == FriendList.Type.VCard4) {
                        directoryPendingHash?.let { (uri, hash) ->
                            if (friendList.uri == uri) {
                                coreContext.core.config.setString("app", DIRECTORY_HASH_KEY, hash)
                                directoryPendingHash = null
                            }
                        }
                        enableDirectoryPresenceSubscriptions(friendList)
                        refreshPbxStatus()
                    }
                    notifyContactsListChanged()
                }
                FriendList.SyncStatus.Failure -> {
                    Log.e("$TAG Friend list [${withoutQuery(friendList.displayName)}] sync failed: $message")
                }
                else -> {}
            }
        }
    }

    private val coreListener: CoreListenerStub = object : CoreListenerStub() {
        @WorkerThread
        override fun onFriendListCreated(core: Core, friendList: FriendList) {
            Log.i("$TAG Friend list [${withoutQuery(friendList.displayName)}] created")
            invalidatePhoneNumberIndex()
            friendList.addListener(friendListListener)
        }

        @WorkerThread
        override fun onFriendListRemoved(core: Core, friendList: FriendList) {
            Log.i("$TAG Friend list [${withoutQuery(friendList.displayName)}] removed")
            invalidatePhoneNumberIndex()
            friendList.removeListener(friendListListener)
        }

        @WorkerThread
        override fun onNetworkReachable(core: Core, reachable: Boolean) {
            if (!reachable) onConnectionLost()
        }

        @WorkerThread
        override fun onDefaultAccountChanged(core: Core, account: Account?) {
            Log.i("$TAG Default account changed, update all contacts' model showTrust value")
            updateContactsModelDependingOnDefaultAccountMode()
        }
    }

    @MainThread
    fun loadContacts(activity: MainActivity) {
        if (!corePreferences.importNativeContacts) {
            Log.i("$TAG Importing native contacts is disabled, not starting contacts loader")
            coreContext.postOnCoreThread { core ->
                val list = core.getFriendListByName(ContactLoader.NATIVE_ADDRESS_BOOK_FRIEND_LIST)
                if (list != null) {
                    Log.i("$TAG Removing previously imported native contacts")
                    for (friend in list.friends) {
                        list.removeFriend(friend)
                    }
                    core.removeFriendList(list)
                    onNativeContactsLoaded()
                }
            }
            return
        }
        Log.i("$TAG Starting contacts loader")
        val manager = LoaderManager.getInstance(activity)
        val args = Bundle()
        args.putBoolean("defaultDirectory", loadContactsOnlyFromDefaultDirectory)
        manager.restartLoader(0, args, ContactLoader())
    }

    @WorkerThread
    fun addListener(listener: ContactsListener) {
        // Post again to prevent ConcurrentModificationException
        coreContext.postOnCoreThread {
            try {
                listeners.add(listener)
            } catch (cme: ConcurrentModificationException) {
                Log.e("$TAG Can't add listener: $cme")
            }
        }
    }

    @WorkerThread
    fun removeListener(listener: ContactsListener) {
        if (coreContext.isReady()) {
            // Post again to prevent ConcurrentModificationException
            coreContext.postOnCoreThread {
                try {
                    listeners.remove(listener)
                } catch (cme: ConcurrentModificationException) {
                    Log.e("$TAG Can't remove listener: $cme")
                }
            }
        }
    }

    @WorkerThread
    fun removeKnownAddressFromMap(address: Address) {
        val key = address.asStringUriOnly()
        val wasKnown = knownContactsAvatarsMap.remove(key)
        if (wasKnown != null) {
            Log.d("$TAG Removed address [$key] from knownContactsAvatarsMap")
        }
    }

    @WorkerThread
    fun removeUnknownAddressFromMap(address: Address) {
        val key = address.asStringUriOnly()
        val wasUnknown = unknownContactsAvatarsMap.remove(key)
        if (wasUnknown != null) {
            Log.d("$TAG Removed address [$key] from unknownContactsAvatarsMap")
        }
    }

    @WorkerThread
    private fun newContactAddedWithSipUri(friend: Friend, address: Address) {
        val sipUri = address.asStringUriOnly()
        if (unknownContactsAvatarsMap.keys.contains(sipUri)) {
            Log.d("$TAG Found SIP URI [$sipUri] in unknownContactsAvatarsMap, removing it")
            val oldModel = unknownContactsAvatarsMap[sipUri]
            oldModel?.destroy()
            unknownContactsAvatarsMap.remove(sipUri)
        } else if (knownContactsAvatarsMap.keys.contains(sipUri)) {
            Log.d(
                "$TAG Found SIP URI [$sipUri] in knownContactsAvatarsMap, forcing presence update"
            )
            val oldModel = knownContactsAvatarsMap[sipUri]
            oldModel?.update(address)
        } else {
            Log.i(
                "$TAG New contact added with SIP URI [$sipUri] but no avatar yet, let's create it"
            )
            val model = ContactAvatarModel(friend)
            knownContactsAvatarsMap[sipUri] = model
        }
    }

    @WorkerThread
    fun newContactAdded(friend: Friend) {
        invalidatePhoneNumberIndex()
        for (sipAddress in friend.addresses) {
            newContactAddedWithSipUri(friend, sipAddress)
        }
    }

    @WorkerThread
    fun contactRemoved(friend: Friend) {
        val refKey = friend.refKey.orEmpty()
        if (refKey.isNotEmpty() && knownContactsAvatarsMap.keys.contains(refKey)) {
            Log.d("$TAG Found RefKey [$refKey] in knownContactsAvatarsMap, removing it")
            val oldModel = knownContactsAvatarsMap[refKey]
            oldModel?.destroy()
            knownContactsAvatarsMap.remove(refKey)
        }

        for (sipAddress in friend.addresses) {
            val sipUri = sipAddress.asStringUriOnly()
            if (knownContactsAvatarsMap.keys.contains(sipUri)) {
                Log.d("$TAG Found SIP URI [$sipUri] in knownContactsAvatarsMap, removing it")
                val oldModel = knownContactsAvatarsMap[sipUri]
                oldModel?.destroy()
                knownContactsAvatarsMap.remove(sipUri)
            }
        }

        conferenceAvatarMap.values.forEach(ContactAvatarModel::destroy)
        conferenceAvatarMap.clear()
        notifyContactsListChanged()
    }

    @WorkerThread
    fun onNativeContactsLoaded() {
        nativeContactsLoaded = true
        Log.i("$TAG Native contacts have been loaded, cleaning avatars maps")

        knownContactsAvatarsMap.values.forEach(ContactAvatarModel::destroy)
        knownContactsAvatarsMap.clear()
        unknownContactsAvatarsMap.values.forEach(ContactAvatarModel::destroy)
        unknownContactsAvatarsMap.clear()
        conferenceAvatarMap.values.forEach(ContactAvatarModel::destroy)
        conferenceAvatarMap.clear()
        unknownRemoteContactDirectoriesContactsMap.clear()

        notifyContactsListChanged()

        Log.i("$TAG Native contacts have been loaded")
        // No longer create chat room shortcuts depending on most recents ones, create it when a message is sent or received instead
        // ShortcutUtils.createShortcutsToChatRooms(coreContext.context)
    }

    @WorkerThread
    fun notifyContactsListChanged() {
        invalidatePhoneNumberIndex()
        for (listener in listeners) {
            listener.onContactsLoaded()
        }
    }

    @WorkerThread
    fun findContactById(id: String): Friend? {
        Log.d("$TAG Looking for a friend with ref key [$id]")
        for (friendList in coreContext.core.friendsLists) {
            val found = friendList.findFriendByRefKey(id)
            if (found != null) {
                Log.d("$TAG Found friend [${found.name}] matching ref key [$id]")
                return found
            }
        }
        Log.w("$TAG No friend matching ref key [$id] has been found")
        return null
    }

    /**
     * Calls arrive as +14253338358, texts as 14253338358 and contacts hold whatever was typed, so
     * an exact match misses the contact for one of them (#36). Try the other spellings, both as
     * phone numbers and as the username of a SIP address saved on the contact.
     */
    // Phone number (E.164 and plain digits) -> first friend holding it, over all friend lists in the Core's order.
    // Core.findFriendByPhoneNumber() walks and normalizes every number of every friend on each call: with a
    // 1,000 entry directory, the conversations list (one lookup and up to three variants per unknown number) held
    // the core thread for 17 s. Built on first use, dropped whenever contacts or friend lists change.
    private var phoneNumberIndex: HashMap<String, Friend>? = null

    @WorkerThread
    private fun invalidatePhoneNumberIndex() {
        phoneNumberIndex = null
    }

    @WorkerThread
    private fun phoneNumberKeys(number: String, account: Account): List<String> {
        val digits = number.filter { it.isDigit() || it == '+' }
        val e164 = PhoneNumberUtils.getE164(number, account)
        return listOfNotNull(digits.takeIf { it.isNotEmpty() }, e164?.takeIf { it != digits })
    }

    /** Same answer as Core.findFriendByPhoneNumber(), from the index; null without a default account. */
    @WorkerThread
    private fun findFriendByPhoneNumberIndexed(number: String): Friend? {
        val account = LinphoneUtils.getDefaultAccount() ?: return coreContext.core.findFriendByPhoneNumber(number)
        val index = phoneNumberIndex ?: HashMap<String, Friend>().also { built ->
            // the user's own contacts win over the provisioned directory, which wins over the remote search cache
            val lists = coreContext.core.friendsLists.sortedBy {
                when (it.type) {
                    FriendList.Type.VCard4 -> 1
                    FriendList.Type.ApplicationCache -> 2
                    else -> 0
                }
            }
            for (list in lists) {
                for (friend in list.friends) {
                    for (phone in friend.phoneNumbers) {
                        for (key in phoneNumberKeys(phone, account)) built.putIfAbsent(key, friend)
                    }
                }
            }
            phoneNumberIndex = built
            Log.i("$TAG Phone number index built with [${built.size}] key(s)")
        }
        for (key in phoneNumberKeys(number, account)) {
            index[key]?.let { return it }
        }
        return null
    }

    @WorkerThread
    private fun findContactByPhoneNumberVariants(address: Address, username: String): Friend? {
        val account = LinphoneUtils.getDefaultAccount() ?: return null
        val e164 = PhoneNumberUtils.getE164(username, account) ?: return null
        val variants = linkedSetOf(e164, e164.removePrefix("+"))
        if (e164.startsWith("+1")) variants.add(e164.removePrefix("+1"))
        variants.remove(username)
        for (variant in variants) {
            val byNumber = findFriendByPhoneNumberIndexed(variant)
            if (byNumber != null) {
                Log.i("$TAG Found friend [${byNumber.name}] using phone number variant [$variant] of [$username]")
                return byNumber
            }
            val variantAddress = address.clone()
            variantAddress.username = variant
            val byAddress = coreContext.core.findFriend(variantAddress)
            if (byAddress != null) {
                Log.i("$TAG Found friend [${byAddress.name}] using SIP address [${variantAddress.asStringUriOnly()}]")
                return byAddress
            }
        }
        return null
    }

    @WorkerThread
    fun findContactByAddress(address: Address): Friend? {
        Log.i("$TAG Looking for friend matching SIP address [${address.asStringUriOnly()}]")
        val found = coreContext.core.findFriend(address)
        if (found != null) {
            Log.i("$TAG Found friend [${found.name}] matching SIP address [${address.asStringUriOnly()}]")
            return found
        }

        val username = address.username
        val sipUri = LinphoneUtils.getAddressAsCleanStringUriOnly(address)
        // Start an async query in Magic Search in case LDAP or remote CardDAV is configured
        val remoteContactDirectories = coreContext.core.remoteContactDirectories
        if (remoteContactDirectories.isNotEmpty() && !magicSearchMap.keys.contains(sipUri) && !unknownRemoteContactDirectoriesContactsMap.contains(
                sipUri
            )
        ) {
            Log.i(
                "$TAG SIP URI [$sipUri] not found in locally stored Friends, trying LDAP/CardDAV remote directory"
            )

            val magicSearch = coreContext.core.createMagicSearch()
            magicSearch.addListener(magicSearchListener)
            magicSearchMap[sipUri] = magicSearch

            magicSearch.getContactsListAsync(
                username,
                address.domain,
                MagicSearch.Source.LdapServers.toInt() or MagicSearch.Source.RemoteCardDAV.toInt(),
                MagicSearch.Aggregation.Friend
            )
        }

        return if (!username.isNullOrEmpty() && (username.startsWith("+") || username.isDigitsOnly())) {
            Log.i("$TAG Looking for friend using phone number [$username]")
            val foundUsingPhoneNumber = findFriendByPhoneNumberIndexed(username)
                ?: findContactByPhoneNumberVariants(address, username)
            if (foundUsingPhoneNumber != null) {
                Log.i("$TAG Found friend [${foundUsingPhoneNumber.name}] matching phone number [$username]")
            }
            foundUsingPhoneNumber
        } else {
            null
        }
    }

    @WorkerThread
    fun findDisplayName(address: Address): String {
        return getContactAvatarModelForAddress(address).friend.name ?: LinphoneUtils.getDisplayName(
            address
        )
    }

    @WorkerThread
    fun getContactAvatarModelForAddress(address: Address?): ContactAvatarModel {
        if (address == null) {
            Log.w("$TAG Address is null, generic model will be used")
            val fakeFriend = coreContext.core.createFriend()
            return ContactAvatarModel(fakeFriend)
        }

        val clone = address.clone()
        clone.clean()
        val key = clone.asStringUriOnly()

        val foundInMap = getAvatarModelFromCache(key)
        if (foundInMap != null) {
            Log.d("$TAG Avatar model found in map for SIP URI [$key]")
            return foundInMap
        }

        val localAccount = coreContext.core.accountList.find {
            it.params.identityAddress?.weakEqual(clone) == true
        }
        val avatar = if (localAccount != null) {
            Log.d("$TAG [$key] SIP URI matches one of the local account")
            val fakeFriend = coreContext.core.createFriend()
            fakeFriend.address = clone
            fakeFriend.name = LinphoneUtils.getDisplayName(localAccount.params.identityAddress)
            fakeFriend.photo = localAccount.params.pictureUri
            val model = ContactAvatarModel(fakeFriend)
            model.trust.postValue(SecurityLevel.EndToEndEncryptedAndVerified)
            unknownContactsAvatarsMap[key] = model
            model
        } else {
            Log.d("$TAG Looking for friend matching SIP URI [$key]")
            val friend = findContactByAddress(clone)
            if (friend != null) {
                Log.d("$TAG Matching friend [${friend.name}] found for SIP URI [$key]")
                val model = ContactAvatarModel(friend, address)
                knownContactsAvatarsMap[key] = model
                model
            } else {
                Log.d("$TAG No matching friend found for SIP URI [$key]...")
                val fakeFriend = coreContext.core.createFriend()
                fakeFriend.name = LinphoneUtils.getDisplayName(address)
                fakeFriend.address = clone
                val model = ContactAvatarModel(fakeFriend)
                unknownContactsAvatarsMap[key] = model
                model
            }
        }

        return avatar
    }

    @WorkerThread
    fun getContactAvatarModelForFriend(friend: Friend?): ContactAvatarModel {
        if (friend == null) {
            Log.w("$TAG Friend is null, using generic avatar model")
            val fakeFriend = coreContext.core.createFriend()
            return ContactAvatarModel(fakeFriend)
        }

        val avatar = ContactAvatarModel(friend)
        return avatar
    }

    @WorkerThread
    fun getContactAvatarModelForConferenceInfo(conferenceInfo: ConferenceInfo): ContactAvatarModel {
        // Do not clean parameters!
        val key = conferenceInfo.uri?.asStringUriOnly()
        if (key == null) {
            val fakeFriend = coreContext.core.createFriend()
            fakeFriend.name = conferenceInfo.subject
            val model = ContactAvatarModel(fakeFriend)
            model.showTrust.postValue(false)
            return model
        }

        val foundInMap = conferenceAvatarMap[key] ?: conferenceAvatarMap[key]
        if (foundInMap != null) return foundInMap

        val avatar = LinphoneUtils.getAvatarModelForConferenceInfo(conferenceInfo)
        conferenceAvatarMap[key] = avatar

        return avatar
    }

    @WorkerThread
    fun isContactAvailable(friend: Friend): Boolean {
        return !friend.refKey.isNullOrEmpty() && !isContactTemporary(friend)
    }

    @WorkerThread
    fun isContactTemporary(friend: Friend, allowNullFriendList: Boolean = false): Boolean {
        val friendList = friend.friendList
        if (friendList == null && !allowNullFriendList) return true
        return friendList?.type == FriendList.Type.ApplicationCache
    }

    @WorkerThread
    fun onCoreStarted(core: Core) {
        Log.i("$TAG Core has been started")
        loadContactsOnlyFromDefaultDirectory = corePreferences.fetchContactsFromDefaultDirectory

        core.addListener(coreListener)
        // Provisioned directory lists (VCard4) whose URL is no longer misc/contacts-vcard-list (the server moved the
        // directory, or a token changed) stay in the database and would keep stale or duplicate entries: remove them.
        val directoryUri = core.config.getString("misc", "contacts-vcard-list", null)
        for (list in core.friendsLists.toList()) {
            if (list.type == FriendList.Type.VCard4 && !list.uri.isNullOrEmpty() && list.uri != directoryUri) {
                Log.i("$TAG Removing stale directory list [${withoutQuery(list.uri)}]")
                core.removeFriendList(list)
            }
        }
        for (list in core.friendsLists) {
            Log.i("$TAG Found existing friend list [${withoutQuery(list.displayName)}]")
            list.addListener(friendListListener)
        }

        val context = coreContext.context
        ShortcutUtils.removeLegacyShortcuts(context)
        // No longer create chat room shortcuts depending on most recents ones, create it when a message is sent or received instead
        /*if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_CONTACTS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("$TAG READ_CONTACTS permission was denied, creating chat rooms shortcuts now")
            ShortcutUtils.createShortcutsToChatRooms(context)
        }*/

        for (list in core.friendsLists) {
            if (list.type == FriendList.Type.CardDAV && !list.uri.isNullOrEmpty()) {
                Log.i(
                    "$TAG Found a CardDAV friend list with name [${list.displayName}] and URI [${list.uri}], synchronizing it"
                )
                list.synchronizeFriendsFromServer()
            }
        }

        // lists start with their subscriptions off (the SDK's switch is off): turn the non-directory ones on as the
        // SDK did; the directory one goes on a few at a time once its friends are known (enableDirectoryPresence...)
        applyPresenceSubscriptions(core, "Core started")
        syncDirectoryIfChanged(core)
    }

    // The SDK no longer downloads the directory on every start (CoreContext sets
    // misc/fetch_contacts_vcard_list_at_startup=0): parsing and storing 1,000 vCards held the core thread for
    // seconds. The list is fetched here off the core thread and the SDK syncs it only when it changed, when it is
    // empty, or when the check cannot tell (any answer but 200 or 204), as it did before.
    @WorkerThread
    private fun syncDirectoryIfChanged(core: Core) {
        val uri = core.config.getString("misc", "contacts-vcard-list", null)
        if (uri.isNullOrEmpty()) return
        val list = core.friendsLists.firstOrNull { it.type == FriendList.Type.VCard4 && it.uri == uri } ?: return
        val storedHash = core.config.getString("app", DIRECTORY_HASH_KEY, "").orEmpty()
        val isEmpty = list.friends.isEmpty()
        val from = core.defaultAccount?.params?.identityAddress?.asStringUriOnly()
        val userAgent = core.userAgent
        val generation = ++directoryCheckGeneration
        Thread({
            val outcome = DirectoryChangeCheck.fetch(uri, from, userAgent)
            coreContext.postOnCoreThread { c ->
                if (generation != directoryCheckGeneration || c.globalState != GlobalState.On) return@postOnCoreThread
                if (!c.friendsLists.contains(list)) return@postOnCoreThread
                val unchanged = when (outcome) {
                    is DirectoryChangeCheck.Outcome.Fetched -> !isEmpty && outcome.hash == storedHash
                    DirectoryChangeCheck.Outcome.NoContent -> !isEmpty
                    DirectoryChangeCheck.Outcome.Failed -> false
                }
                if (unchanged) {
                    Log.i("$TAG Directory [${withoutQuery(uri)}] unchanged, keeping the stored list")
                    enableDirectoryPresenceSubscriptions(list)
                    refreshPbxStatus()
                } else {
                    Log.i("$TAG Directory [${withoutQuery(uri)}] changed or not checked, synchronizing it")
                    directoryPendingHash = (outcome as? DirectoryChangeCheck.Outcome.Fetched)?.let { Pair(uri, it.hash) }
                    list.synchronizeFriendsFromServer()
                }
            }
        }, "Directory check").start()
    }

    // Directory presence (BLF) only runs while the app is in the foreground: the PBX sends a NOTIFY to every
    // watching device on each call state change, and none of it is needed while nobody looks at the list.
    // NOTIFYs are in-dialog requests, so Flexisip never turns them into push notifications.
    @Volatile
    private var directoryPresenceActive = true

    // Foreground (or less than a minute in the background) and the user's presence switch on
    private val presenceWanted: Boolean
        get() = directoryPresenceActive && corePreferences.presenceSubscriptions

    // Favourites on directory entries are kept by SIP URI in [app] directory_favourites, because every directory
    // sync clears the list and imports new Friend objects (the starred flag would be lost).
    @WorkerThread
    private fun directoryFavourites(): MutableSet<String> {
        return coreContext.core.config.getString("app", "directory_favourites", "").orEmpty()
            .split(",").filter { it.isNotBlank() }.toMutableSet()
    }

    @WorkerThread
    fun directoryFriendFor(friend: Friend): Friend? {
        if (friend.friendList?.type == FriendList.Type.VCard4) return friend
        // contact pages may hold a search result copy that has no friend list: find the directory entry by address
        for (list in coreContext.core.friendsLists) {
            if (list.type != FriendList.Type.VCard4) continue
            for (address in friend.addresses) {
                list.findFriendByAddress(address)?.let { return it }
            }
        }
        return null
    }

    // The SDK ignores edits on friends of a read-only list (the provisioned directory is one): lift the flag for the
    // edit only, so the star shows in the favourites filter until the next directory sync replaces the friends
    @WorkerThread
    private fun setStarredInDirectory(entry: Friend, starred: Boolean) {
        if (entry.starred == starred) return
        val list = entry.friendList
        val readOnly = list?.isReadOnly == true
        if (readOnly) list.isReadOnly = false
        entry.edit()
        entry.starred = starred
        entry.done()
        if (readOnly) list.isReadOnly = true
    }

    @WorkerThread
    fun isDirectoryFavourite(friend: Friend): Boolean {
        val favourites = directoryFavourites()
        return friend.addresses.any { favourites.contains(it.asStringUriOnly()) }
    }

    // Stars or unstars a directory contact; returns false when the friend is not in the directory
    @WorkerThread
    fun setDirectoryFavourite(friend: Friend, starred: Boolean): Boolean {
        val entry = directoryFriendFor(friend) ?: return false
        val list = entry.friendList ?: return false
        setStarredInDirectory(entry, starred)
        val favourites = directoryFavourites()
        for (address in entry.addresses) {
            val uri = address.asStringUriOnly()
            if (starred) favourites.add(uri) else favourites.remove(uri)
        }
        coreContext.core.config.setString("app", "directory_favourites", favourites.joinToString(","))
        enableDirectoryPresenceSubscriptions(list)
        return true
    }

    @WorkerThread
    private fun enableDirectoryPresenceSubscriptions(friendList: FriendList) {
        val homeDomain = LinphoneUtils.getDefaultAccount()?.params?.domain ?: return
        val favourites = directoryFavourites()
        if (favourites.isNotEmpty()) {
            for (friend in friendList.friends) {
                if (!friend.starred && friend.addresses.any { favourites.contains(it.asStringUriOnly()) }) {
                    setStarredInDirectory(friend, true)
                }
            }
        }
        val watchedFriends = ArrayList<Friend>()
        // favourites first, then alphabetical; starred and name read once per friend, not on every comparison
        val ordered = friendList.friends.map { Triple(it, it.starred, it.name.orEmpty().lowercase()) }
            .sortedWith(compareByDescending<Triple<Friend, Boolean, String>> { it.second }.thenBy { it.third })
            .map { it.first }
        for (friend in ordered) {
            val onHomeDomain = friend.addresses.any { it.domain == homeDomain }
            val wanted = onHomeDomain && watchedFriends.size < DIRECTORY_PRESENCE_MAX
            if (wanted) {
                // the flag is set by the presence batcher, a few friends at a time
                watchedFriends.add(friend)
                continue
            }
            if (!friend.isSubscribesEnabled) continue
            friend.edit()
            friend.isSubscribesEnabled = false
            friend.done()
        }
        if (directoryWatchedList != null && directoryWatchedList != friendList) {
            directoryPresence.release(null)
        }
        directoryWatchedList = friendList
        directoryWatched = watchedFriends
        val target = presenceTarget(friendList)
        val queued = if (presenceWanted) {
            directoryPresence.start(target, watchedFriends, restart = false)
        } else {
            directoryPresence.stop(target, watchedFriends)
        }
        Log.i(
            "$TAG Directory presence on [$homeDomain]: ${watchedFriends.size} extension(s), active=$presenceWanted, [$queued] to change a few at a time"
        )
    }

    // Directory presence starts and stops a few extensions at a time: up to 100 SUBSCRIBEs and their NOTIFYs at once
    // held the core thread for over a second on a slow phone, after every network change and every return to the app
    private val directoryPresence = PresenceBatcher<Friend>({ delay, task ->
        coreContext.postOnCoreThreadDelayed({ task() }, delay)
    })

    // core thread only: the directory list and its watched friends, favourites first
    private var directoryWatchedList: FriendList? = null
    private var directoryWatched: List<Friend> = emptyList()

    @WorkerThread
    private fun presenceTarget(list: FriendList) = object : PresenceBatcher.Target<Friend> {
        override var subscriptionsEnabled: Boolean
            get() = list.isSubscriptionsEnabled
            set(value) {
                list.isSubscriptionsEnabled = value
            }

        override fun isSubscribed(item: Friend): Boolean = item.isSubscribesEnabled

        override fun setSubscribed(item: Friend, subscribed: Boolean) {
            item.isSubscribesEnabled = subscribed
        }

        override fun update() {
            list.updateSubscriptions()
        }

        override fun isReady(): Boolean {
            // the SDK only subscribes once the account is registered: flags set before that would all go out at once
            val account = LinphoneUtils.getDefaultAccount() ?: return true
            return account.state == RegistrationState.Ok
        }
    }

    /**
     * The network was lost, or the default account is no longer registered (connection lost, server restart): the SDK
     * dropped the presence subscriptions or stopped refreshing them, and would send them all again at once when
     * registered again. Holds the directory's back until then.
     */
    @WorkerThread
    fun onConnectionLost() {
        val list = directoryWatchedList
        if (list == null) {
            directoryPresence.invalidated = true
            return
        }
        directoryPresence.suspend(presenceTarget(list), directoryWatched)
    }

    /** The default account is registered again: subscriptions held back by [onConnectionLost] go out a few at a time. */
    @WorkerThread
    fun onDefaultAccountRegistered() {
        val list = directoryWatchedList ?: return
        if (!directoryPresence.invalidated) return
        val target = presenceTarget(list)
        val queued = if (presenceWanted) {
            directoryPresence.start(target, directoryWatched, restart = true)
        } else {
            directoryPresence.stop(target, directoryWatched)
        }
        Log.i("$TAG Registered again, directory presence: [$queued] extension(s) a few at a time")
    }

    /**
     * Starts the presence subscriptions over (registered again after a lost connection, or the default account
     * changed): the server may have lost them, and the SDK refuses NOTIFYs on dialogs it no longer knows. The
     * directory list does it a few extensions at a time, other lists all at once as before.
     */
    @WorkerThread
    fun restartPresenceSubscriptions(core: Core, reason: String) {
        for (friendList in core.friendsLists) {
            if (friendList == directoryWatchedList) {
                if (!presenceWanted) continue
                val queued = directoryPresence.start(presenceTarget(friendList), directoryWatched, restart = true)
                Log.i("$TAG $reason, directory presence starts over, [$queued] extension(s) a few at a time")
                continue
            }
            if (!friendList.isSubscriptionsEnabled) continue
            Log.i("$TAG $reason, refreshing friend list [${withoutQuery(friendList.displayName)}] subscriptions")
            // friendList.updateSubscriptions() won't trigger a refresh unless a friend has changed
            friendList.isSubscriptionsEnabled = false
            friendList.isSubscriptionsEnabled = true
        }
    }

    // Directory URLs carry a device token: log them without the query string
    private fun withoutQuery(url: String?): String = url.orEmpty().substringBefore("?")

    // Directory status feed (<contacts-vcard-list URL>&view=status): FusionPBX DND and registered extensions
    private var pbxDnd: Set<String> = emptySet()
    private var pbxRegistered: Set<String>? = null
    private val pbxStatusWatchers = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<ContactAvatarModel, Boolean>()
    )

    @WorkerThread
    fun isPbxDnd(extension: String): Boolean = pbxDnd.contains(extension)

    @WorkerThread
    fun isPbxRegistered(extension: String): Boolean = pbxRegistered?.contains(extension) == true

    @AnyThread
    fun addPbxStatusWatcher(model: ContactAvatarModel) {
        synchronized(pbxStatusWatchers) { pbxStatusWatchers.add(model) }
    }

    @AnyThread
    fun removePbxStatusWatcher(model: ContactAvatarModel) {
        synchronized(pbxStatusWatchers) { pbxStatusWatchers.remove(model) }
    }

    @WorkerThread
    fun refreshPbxStatus() {
        val directoryUri = coreContext.core.config.getString("misc", "contacts-vcard-list", null) ?: return
        val directory = coreContext.core.friendsLists.firstOrNull {
            it.type == FriendList.Type.VCard4 && it.uri == directoryUri
        } ?: return
        // only our directory endpoint answers view=status
        if (!directoryUri.contains("/app/an_directory/")) return
        val url = directory.uri + (if (directory.uri!!.contains("?")) "&" else "?") + "view=status"
        if (!url.startsWith("https://")) return
        coroutineScope.launch {
            try {
                val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                val code = connection.responseCode
                if (code != 200) {
                    // never log the URL: it carries the device token
                    Log.w("$TAG Directory status fetch returned HTTP $code")
                    connection.disconnect()
                    return@launch
                }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                connection.disconnect()
                val json = org.json.JSONObject(body)
                val dnd = json.optJSONArray("dnd")
                val dndSet = (0 until (dnd?.length() ?: 0)).map { dnd!!.getString(it) }.toSet()
                val registered = json.optJSONArray("registered")
                val registeredSet = registered?.let { r -> (0 until r.length()).map { r.getString(it) }.toSet() }
                coreContext.postOnCoreThread {
                    pbxDnd = dndSet
                    pbxRegistered = registeredSet
                    Log.i(
                        "$TAG Directory status: ${dndSet.size} DND, ${registeredSet?.size ?: -1} registered"
                    )
                    val watchers = synchronized(pbxStatusWatchers) { pbxStatusWatchers.toList() }
                    for (model in watchers) model.refreshPbxStatus()
                }
            } catch (e: Exception) {
                Log.w("$TAG Directory status fetch failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * [immediate]: unsubscribe everything at once instead of a few at a time. The UI is gone, so the core thread's
     * time doesn't show, and the app may lose its network a few seconds after leaving the foreground.
     */
    @WorkerThread
    fun setDirectoryPresenceActive(active: Boolean, immediate: Boolean = false) {
        if (active) refreshPbxStatus()
        if (directoryPresenceActive == active) return
        directoryPresenceActive = active
        applyPresenceSubscriptions(
            coreContext.core,
            if (active) "back in the foreground" else "in the background",
            immediate
        )
    }

    /**
     * Before the Core starts: directory presence runs only if the UI is in the foreground. A process started for a
     * push has no UI, and its subscriptions would be left to expire on the server once Android cuts its network.
     */
    @WorkerThread
    fun initDirectoryPresenceActive(inForeground: Boolean) {
        if (directoryPresenceActive == inForeground) return
        Log.i("$TAG Core starting with the UI in the ${if (inForeground) "foreground" else "background"}")
        directoryPresenceActive = inForeground
    }

    /**
     * The connection is about to be dropped on purpose (a change of default network resets the transports, or the
     * accounts unregister before a provisioning restart): the SDK would then drop the directory subscriptions
     * without an Expires 0 (or only stop refreshing them), and the server would keep each one, sending its NOTIFYs to
     * a dialog nobody knows, until it expires. Ends them now, at once, while the connection still works. They start
     * again a few at a time when registered again.
     */
    @WorkerThread
    fun endDirectoryPresenceBeforeReset(reason: String) {
        val list = directoryWatchedList ?: return
        val sent = directoryPresence.stop(presenceTarget(list), directoryWatched, immediate = true)
        if (sent > 0) Log.i("$TAG $reason: ended [$sent] directory presence subscription(s) first")
    }

    /**
     * Turns every friend list's presence subscriptions on or off to match the foreground state and the user's
     * switch: the directory a few extensions at a time, other lists at once. The SDK's own switch
     * ([net] friendlist_subscription_enabled) stays off (see [takeOverPresenceSwitch]), so this is the only place it
     * happens.
     */
    @WorkerThread
    fun applyPresenceSubscriptions(core: Core, reason: String, immediate: Boolean = false) {
        val wanted = presenceWanted
        for (list in core.friendsLists) {
            if (list == directoryWatchedList) {
                val target = presenceTarget(list)
                val queued = if (wanted) {
                    directoryPresence.start(target, directoryWatched, restart = false)
                } else {
                    directoryPresence.stop(target, directoryWatched, immediate)
                }
                Log.i(
                    "$TAG Directory presence ${if (wanted) "on" else "off"} ($reason), [$queued] ${if (immediate && !wanted) "at once" else "a few at a time"}"
                )
                continue
            }
            // a directory list whose friends are not known yet is turned on by enableDirectoryPresenceSubscriptions
            if (wanted && list.type == FriendList.Type.VCard4) continue
            if (list.isSubscriptionsEnabled == wanted) continue
            list.isSubscriptionsEnabled = wanted
            Log.i("$TAG Friend list [${withoutQuery(list.displayName)}] presence ${if (wanted) "on" else "off"} ($reason)")
        }
    }

    /**
     * The SDK turns every friend list's subscriptions off when the app goes to the background (after 2 s) and on
     * again when it comes back, all at once, if [net] friendlist_subscription_enabled is set. That was up to 100
     * unsubscribes and 100 SUBSCRIBEs for any quick look at another app. The app keeps that switch off and does it
     * itself ([applyPresenceSubscriptions]), with the user's choice kept in [app] presence_subscriptions. Called before
     * the Core starts (friend lists take their initial state from the switch) and after provisioning, which may set
     * it again.
     */
    @WorkerThread
    fun takeOverPresenceSwitch(core: Core) {
        val config = core.config
        val sdkSwitch = config.getInt("net", "friendlist_subscription_enabled", 1)
        val taken = config.hasEntry("app", "presence_subscriptions") != 0
        if (sdkSwitch == 0 && taken) return
        // the SDK's switch on means presence on (first run, or provisioning set it); off before the app took it over
        // was the user's choice
        corePreferences.presenceSubscriptions = sdkSwitch != 0
        config.setInt("net", "friendlist_subscription_enabled", 0)
        Log.i(
            "$TAG Presence subscriptions [${if (sdkSwitch != 0) "on" else "off"}] are now turned on and off by the app, not the SDK"
        )
    }

    @WorkerThread
    fun onCoreStopped(core: Core) {
        Log.w("$TAG Core has been stopped")
        coroutineScope.cancel()

        knownContactsAvatarsMap.clear()
        unknownContactsAvatarsMap.clear()
        conferenceAvatarMap.clear()
        magicSearchMap.clear()

        core.removeListener(coreListener)

        for (list in core.friendsLists) {
            list.removeListener(friendListListener)
        }
        directoryPresence.release(null)
        directoryWatchedList = null
        directoryWatched = emptyList()
    }

    @WorkerThread
    fun getRemoteContactDirectoriesCacheFriendList(): FriendList {
        val core = coreContext.core
        val name = FRIEND_LIST_TEMPORARY_STORED_REMOTE_DIRECTORY
        val temporaryFriendList = core.getFriendListByName(name) ?: core.createFriendList()
        if (temporaryFriendList.displayName.isNullOrEmpty()) {
            temporaryFriendList.isDatabaseStorageEnabled = false
            temporaryFriendList.displayName = name
            temporaryFriendList.type = FriendList.Type.ApplicationCache
            core.addFriendList(temporaryFriendList)
            Log.i(
                "$TAG Created temporary friend list with name [$name]"
            )
        }
        return temporaryFriendList
    }

    @WorkerThread
    fun getMePerson(localAddress: Address): Person {
        val account = coreContext.core.accountList.find {
            it.params.identityAddress?.weakEqual(localAddress) == true
        }
        val name = account?.params?.identityAddress?.displayName ?: LinphoneUtils.getDisplayName(
            localAddress
        )
        val personBuilder = Person.Builder().setName(name.ifEmpty { "Unknown" })

        val photo = account?.params?.pictureUri.orEmpty()
        val bm = ImageUtils.getBitmap(coreContext.context, photo)
        personBuilder.setIcon(
            if (bm == null) {
                AvatarGenerator(coreContext.context).setInitials(AppUtils.getInitials(name)).buildIcon()
            } else {
                IconCompat.createWithAdaptiveBitmap(bm)
            }
        )

        val identity = account?.params?.identityAddress?.asStringUriOnly() ?: localAddress.asStringUriOnly()
        personBuilder.setKey(identity)
        personBuilder.setImportant(true)
        return personBuilder.build()
    }

    @WorkerThread
    fun updateContactsModelDependingOnDefaultAccountMode() {
        val showTrust = true
        Log.i(
            "$TAG Default account mode is [${if (showTrust) "end-to-end encryption mandatory" else "interoperable"}], update all contact models showTrust value"
        )
        knownContactsAvatarsMap.forEach { (_, contactAvatarModel) ->
            contactAvatarModel.showTrust.postValue(showTrust)
        }
        unknownContactsAvatarsMap.forEach { (_, contactAvatarModel) ->
            contactAvatarModel.showTrust.postValue(showTrust)
        }
        conferenceAvatarMap.forEach { (_, contactAvatarModel) ->
            contactAvatarModel.showTrust.postValue(showTrust)
        }
    }

    @WorkerThread
    private fun getAvatarModelFromCache(key: String): ContactAvatarModel? {
        return knownContactsAvatarsMap[key] ?: unknownContactsAvatarsMap[key]
    }

    interface ContactsListener {
        fun onContactsLoaded()

        fun onContactFoundInRemoteDirectory(friend: Friend)
    }
}

@WorkerThread
fun Friend.getAvatarBitmap(round: Boolean = false): Bitmap? {
    try {
        return ImageUtils.getBitmap(
            coreContext.context,
            photo ?: getNativeContactPictureUri()?.toString(),
            round
        )
    } catch (_: NumberFormatException) {
        // Expected for contacts created by Linphone
    }
    return null
}

@WorkerThread
fun Friend.getNativeContactPictureUri(): Uri? {
    val contactId = refKey
    if (contactId != null) {
        try {
            val lookupUri = ContentUris.withAppendedId(
                ContactsContract.Contacts.CONTENT_URI,
                contactId.toLong()
            )

            val pictureUri = Uri.withAppendedPath(
                lookupUri,
                ContactsContract.Contacts.Photo.DISPLAY_PHOTO
            )
            // Check that the URI points to a real file
            val contentResolver = coreContext.context.contentResolver
            try {
                val fd = contentResolver.openAssetFileDescriptor(pictureUri, "r")
                if (fd != null) {
                    fd.close()
                    return pictureUri
                }
            } catch (fnfe: FileNotFoundException) {
                Log.w("[Contacts Manager] Can't open [$pictureUri] for contact [$name]: $fnfe")
            } catch (e: Exception) {
                Log.e("[Contacts Manager] Can't open [$pictureUri] for contact [$name]: $e")
            }

            // Fallback to thumbnail
            return Uri.withAppendedPath(
                lookupUri,
                ContactsContract.Contacts.Photo.CONTENT_DIRECTORY
            )
        } catch (_: NumberFormatException) {
            // Expected for contacts created by Linphone
        }
    }
    return null
}

@WorkerThread
fun Friend.getPerson(): Person {
    val personBuilder = Person.Builder()
    val personName = if (name.orEmpty().isNotEmpty()) {
        name
    } else {
        if (!lastName.isNullOrEmpty() || !firstName.isNullOrEmpty()) {
            Log.w("[Friend] Name is null or empty, using first and last name")
            "$firstName $lastName".trim()
        } else if (!organization.isNullOrEmpty()) {
            Log.w("[Friend] Name, first name & last name are null or empty, using organization instead")
            organization
        } else if (!jobTitle.isNullOrEmpty()) {
            Log.w("[Friend] Name, first and last names & organization are null or empty, using job title instead")
            jobTitle
        } else {
            Log.e("[Friend] No identification field filled for this friend!")
            "Unknown"
        }
    }
    personBuilder.setName(personName.orEmpty().ifEmpty { "Unknown" })

    val bm: Bitmap? = getAvatarBitmap()
    personBuilder.setIcon(
        if (bm == null) {
            Log.i(
                "[Friend] Can't use friend [$name] picture path, generating avatar based on initials"
            )
            AvatarGenerator(coreContext.context).setInitials(AppUtils.getInitials(personName.orEmpty())).buildIcon()
        } else {
            IconCompat.createWithAdaptiveBitmap(bm)
        }
    )

    personBuilder.setKey(refKey)
    personBuilder.setUri(nativeUri)
    personBuilder.setImportant(true)
    Log.i("[Friend] Created Person with name [$personName], refKey [$refKey], URI [$nativeUri]")
    return personBuilder.build()
}

@WorkerThread
fun Friend.getListOfSipAddresses(): ArrayList<Address> {
    val addressesList = arrayListOf<Address>()
    if (corePreferences.suppressSipAddresses) return addressesList

    for (address in addresses) {
        if (addressesList.find { it.weakEqual(address) } == null) {
            addressesList.add(address)
        }
    }

    return addressesList
}

@WorkerThread
fun Friend.getListOfSipAddressesAndPhoneNumbers(
    listener: ContactNumberOrAddressClickListener,
    removeDefaultAccountAddress: Boolean = false
): ArrayList<ContactNumberOrAddressModel> {
    val addressesAndNumbers = arrayListOf<ContactNumberOrAddressModel>()
    val defaultAccountAddress = coreContext.core.defaultAccount?.params?.identityAddress

    // Will return an empty list if corePreferences.suppressSipAddresses == true
    for (address in getListOfSipAddresses()) {
        if (LinphoneUtils.isSipAddressLinkedToPhoneNumberByPresence(this, address)) {
            continue
        }
        if (removeDefaultAccountAddress && defaultAccountAddress != null && address.weakEqual(defaultAccountAddress)) {
            Log.i("[Contacts Manager] Removing from addresses current default account address")
            continue
        }

        val data = ContactNumberOrAddressModel(
            this,
            address,
            LinphoneUtils.getDisplayAddress(address),
            true, // SIP addresses are always enabled
            listener,
            true
        )
        addressesAndNumbers.add(data)
    }

    if (corePreferences.hidePhoneNumbers) {
        return addressesAndNumbers
    }

    for (number in phoneNumbersWithLabel) {
        val phoneNumber = number.phoneNumber
        val presenceModel = getPresenceModelForUriOrTel(phoneNumber)
        val hasPresenceInfo = !presenceModel?.contact.isNullOrEmpty()
        var presenceAddress: Address? = null

        if (presenceModel != null && hasPresenceInfo) {
            val contact = presenceModel.contact
            if (!contact.isNullOrEmpty()) {
                val address = core.interpretUrl(contact, false)
                if (address != null) {
                    address.clean() // To remove ;user=phone
                    presenceAddress = address
                } else {
                    Log.e("[Contacts Manager] Failed to parse phone number [$phoneNumber] contact address [$contact] from presence model!")
                }
            }
        }

        // phone numbers are disabled is secure mode unless linked to a SIP address
        val defaultAccount = LinphoneUtils.getDefaultAccount()
        val enablePhoneNumbers = hasPresenceInfo || !isEndToEndEncryptionMandatory()
        val address = presenceAddress ?: LinphoneUtils.interpretUrl(phoneNumber, defaultAccount)
        address ?: continue
        if (removeDefaultAccountAddress && defaultAccountAddress != null && address.weakEqual(defaultAccountAddress)) {
            Log.i("[Contacts Manager] Removing from phone number presence extracted addresses current default account address")
            continue
        }

        val label = PhoneNumberUtils.vcardParamStringToAddressBookLabel(
            coreContext.context.resources,
            number.label ?: ""
        )
        Log.d("[Contacts Manager] Parsed phone number [$phoneNumber] with label [$label] into address [${address.asStringUriOnly()}], presence address is [${presenceAddress?.asStringUriOnly()}]")
        val data = ContactNumberOrAddressModel(
            this,
            address,
            // shown as "(206) 818-0879" like everywhere else; dialing uses address
            PhoneNumberDisplayFormatter.formatForDisplay(phoneNumber),
            enablePhoneNumbers,
            listener,
            false,
            label,
            presenceAddress != null,
            if (corePreferences.showSipDetails) address.asStringUriOnly() else ""
        )
        addressesAndNumbers.add(data)
    }

    return addressesAndNumbers
}
