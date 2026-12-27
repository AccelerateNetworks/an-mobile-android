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
package org.linphone.ui.main.viewmodel

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.AnyThread
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.lifecycle.MutableLiveData
import java.text.Collator
import java.util.Locale
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.R
import org.linphone.contacts.ContactsManager
import org.linphone.contacts.getListOfSipAddressesAndPhoneNumbers
import org.linphone.core.Account
import org.linphone.core.Address
import org.linphone.core.ChatRoom
import org.linphone.core.Friend
import org.linphone.core.MagicSearch
import org.linphone.core.MagicSearchListenerStub
import org.linphone.core.SearchResult
import org.linphone.mediastream.Log
import org.linphone.ui.main.contacts.model.ContactAvatarModel
import org.linphone.ui.main.contacts.model.ContactNumberOrAddressClickListener
import org.linphone.ui.main.contacts.model.ContactNumberOrAddressModel
import org.linphone.ui.main.model.ConversationContactOrSuggestionModel
import org.linphone.ui.main.model.SelectedAddressModel
import org.linphone.utils.AppUtils
import org.linphone.utils.Event
import org.linphone.utils.LinphoneUtils
import org.linphone.utils.PbxNumberForm
import org.linphone.utils.PhoneEntry
import kotlin.collections.find
import kotlin.collections.orEmpty

abstract class AddressSelectionViewModel
    @UiThread
    constructor() : DefaultAccountChangedViewModel() {
    companion object {
        private const val TAG = "[Address Selection ViewModel]"

        private const val SEARCH_DEBOUNCE_MS = 150L
        private const val TYPING_WINDOW_MS = 500L
        private const val SEARCH_STUCK_MS = 5000L
    }

    val multipleSelectionMode = MutableLiveData<Boolean>()

    val selection = MutableLiveData<ArrayList<SelectedAddressModel>>()

    val selectionCount = MutableLiveData<String>()

    val searchFilter = MutableLiveData<String>()

    val searchInProgress = MutableLiveData<Boolean>()

    val modelsList = MutableLiveData<ArrayList<ConversationContactOrSuggestionModel>>()

    val isEmpty = MutableLiveData<Boolean>()

    val showResultsLimitReached = MutableLiveData<Boolean>()

    /** Why the typed text can't be texted ("Add the area code"...), empty when there is nothing to say. */
    val numberEntryHint = MutableLiveData<String>()

    val showNumberOrAddressPickerDialogEvent: MutableLiveData<Event<List<ContactNumberOrAddressModel>>> by lazy {
        MutableLiveData()
    }

    val dismissNumberOrAddressPickerDialogEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    protected var magicSearchSourceFlags = MagicSearch.Source.All.toInt()

    protected var skipConversation: Boolean = true

    private var currentFilter = ""

    // core thread only: what the typed text reads as (PhoneEntry), and the text given to the search for it
    private var currentEntry: PhoneEntry.Result = PhoneEntry.Result.NotANumber
    private var searchedFilter = ""

    /**
     * Texting pickers hide a number that can't be texted (7 digits, another country) and say why; the new call
     * screen keeps calling what was typed, as before.
     */
    protected open val textingRules = true

    /** Pickers that can make a group offer one row for several numbers typed or pasted at once. */
    protected open val offersGroupRow = false

    // core thread only: suggestion avatars by SIP URI, see getContactAvatarModelForAddress
    private val suggestionAvatars = HashMap<String, ContactAvatarModel>()
    private var previousFilter = "NotSet"

    private lateinit var magicSearch: MagicSearch

    private lateinit var favouritesMagicSearch: MagicSearch

    protected val numberOrAddressClickListener = object : ContactNumberOrAddressClickListener {
        @UiThread
        override fun onClicked(model: ContactNumberOrAddressModel) {
            val address = model.address
            coreContext.postOnCoreThread {
                if (address != null) {
                    Log.i(
                        "$TAG Selected address [${model.address.asStringUriOnly()}] from friend [${model.friend.name}]"
                    )
                    onAddressSelected(model.address, model.friend)
                }
            }

            dismissNumberOrAddressPickerDialogEvent.postValue(Event(true))
        }

        @UiThread
        override fun onLongPress(model: ContactNumberOrAddressModel) {
        }
    }

    private val magicSearchListener = object : MagicSearchListenerStub() {
        @WorkerThread
        override fun onSearchResultsReceived(magicSearch: MagicSearch) {
            searchRunningSince = 0L
            val next = queuedSearch
            if (next != null) {
                // typed on while it ran: these results are for an older filter, only the latest is searched
                queuedSearch = null
                Log.i("$TAG Magic search contacts available but the filter changed meanwhile, searching [${next.first}]")
                applyFilter(next.first, next.second)
                return
            }
            Log.i("$TAG Magic search contacts available")
            processMagicSearchResults(magicSearch.lastSearch)
        }

        @WorkerThread
        override fun onResultsLimitReached(magicSearch: MagicSearch, sourcesFlag: Int) {
            Log.w("$TAG Results limit reached (configured limit is [${magicSearch.searchLimit}]) for source(s) [$sourcesFlag], user should refine it's search")
            if (searchFilter.value.orEmpty().isNotEmpty()) {
                showResultsLimitReached.postValue(true)
            }
        }
    }

    private val contactsListener = object : ContactsManager.ContactsListener {
        @WorkerThread
        override fun onContactsLoaded() {
            Log.i("$TAG Contacts have been (re)loaded, updating list")
            magicSearch.resetSearchCache()
            favouritesMagicSearch.resetSearchCache()

            // A filter waiting for the running search is newer than the current one. At a cold start the contacts
            // finish loading while the first, empty search runs, and searching the current filter again here
            // replaced a search filled in by a share before it ran, so the list stayed unfiltered.
            applyFilter(
                queuedSearch?.first ?: currentFilter,
                magicSearchSourceFlags
            )
        }

        @WorkerThread
        override fun onContactFoundInRemoteDirectory(friend: Friend) { }
    }

    @WorkerThread
    abstract fun onSingleAddressSelected(address: Address, friend: Friend?)

    init {
        multipleSelectionMode.value = false
        isEmpty.value = true

        coreContext.postOnCoreThread { core ->
            coreContext.contactsManager.addListener(contactsListener)
            magicSearch = core.createMagicSearch()
            // Not limited by the SDK: it sorts by name, history numbers before contacts, and cuts there, so a few
            // contacts were lost behind hundreds of numbers. The rows are cut in processMagicSearchResults instead.
            magicSearch.limitedSearch = false
            magicSearch.addListener(magicSearchListener)

            favouritesMagicSearch = core.createMagicSearch()
            favouritesMagicSearch.limitedSearch = false
        }

        applyFilter(currentFilter)
    }

    @UiThread
    override fun onCleared() {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        pendingSearch = null
        coreContext.postOnCoreThread {
            magicSearch.removeListener(magicSearchListener)
            coreContext.contactsManager.removeListener(contactsListener)
            suggestionAvatars.values.forEach(ContactAvatarModel::destroy)
            suggestionAvatars.clear()
        }
        super.onCleared()
    }

    @UiThread
    fun clearFilter() {
        if (searchFilter.value.orEmpty().isNotEmpty()) {
            searchFilter.value = ""
        }
    }

    /** An sms: link to several numbers: the new group screen opens with them selected (PBX form or extensions). */
    @UiThread
    fun selectRecipientsForGroup(recipients: List<String>) {
        Log.i("$TAG Selecting [${recipients.size}] recipients for a new group")
        if (multipleSelectionMode.value != true) switchToMultipleSelectionMode()
        coreContext.postOnCoreThread { core ->
            val account = core.defaultAccount
            selectForGroup(
                recipients.mapNotNull {
                    LinphoneUtils.interpretUrl(it, account)?.let { a -> LinphoneUtils.getPbxNumberAddress(a, account) }
                }
            )
        }
    }

    @WorkerThread
    private fun selectForGroup(addresses: List<Address>) {
        // one update for all: addAddressModelToSelection reads a selection that postValue hasn't changed yet
        val list = arrayListOf<SelectedAddressModel>()
        list.addAll(selection.value.orEmpty())
        for (address in addresses) {
            if (list.any { it.address.weakEqual(address) }) continue
            val avatarModel = coreContext.contactsManager.getContactAvatarModelForAddress(address)
            list.add(0, SelectedAddressModel(address, avatarModel) { removeAddressModelFromSelection(it) })
            modelsList.value.orEmpty().find { it.address.weakEqual(address) }?.selected?.postValue(true)
        }
        Log.i("$TAG [${list.size}] addresses selected for a group")
        selectionCount.postValue(
            AppUtils.getStringWithPlural(
                R.plurals.selection_count_label,
                list.size,
                list.size.toString()
            )
        )
        selection.postValue(list)
    }

    @UiThread
    fun switchToMultipleSelectionMode() {
        Log.i("$TAG Multiple selection mode ON")
        multipleSelectionMode.value = true

        selectionCount.postValue(
            AppUtils.getStringWithPlural(
                R.plurals.selection_count_label,
                0,
                "0"
            )
        )
    }

    @WorkerThread
    fun updateSelectedParticipants(selectedAddresses: List<Address>) {
        for (address in selectedAddresses) {
            val found = modelsList.value.orEmpty().find {
                it.address.weakEqual(address)
            }
            found?.selected?.postValue(true)
        }
    }

    @WorkerThread
    fun addAddressModelToSelection(model: SelectedAddressModel) {
        val actual = selection.value.orEmpty()
        if (actual.find {
            it.address.weakEqual(model.address)
        } == null
        ) {
            Log.i("$TAG Adding [${model.address.asStringUriOnly()}] address to selection")

            val list = arrayListOf<SelectedAddressModel>()
            list.add(model)
            list.addAll(actual)

            val found = modelsList.value.orEmpty().find {
                it.address.weakEqual(model.address) || it.friend == model.avatarModel?.friend
            }
            found?.selected?.postValue(true)

            selectionCount.postValue(
                AppUtils.getStringWithPlural(
                    R.plurals.selection_count_label,
                    list.size,
                    list.size.toString()
                )
            )
            selection.postValue(list)
        } else {
            Log.w("$TAG Address is already in selection, doing nothing")
        }
    }

    @WorkerThread
    fun removeAddressModelFromSelection(model: SelectedAddressModel) {
        val actual = selection.value.orEmpty()
        if (actual.find {
            it.address.weakEqual(model.address)
        } != null
        ) {
            Log.i("$TAG Removing [${model.address.asStringUriOnly()}] address from selection")

            val list = arrayListOf<SelectedAddressModel>()
            list.addAll(actual)
            model.avatarModel?.destroy()
            list.remove(model)

            val found = modelsList.value.orEmpty().find {
                it.address.weakEqual(model.address) || it.friend == model.avatarModel?.friend
            }
            found?.selected?.postValue(false)

            selectionCount.postValue(
                AppUtils.getStringWithPlural(
                    R.plurals.selection_count_label,
                    list.size,
                    list.size.toString()
                )
            )
            selection.postValue(list)
        } else {
            Log.w("$TAG Address isn't in selection, doing nothing")
        }
    }

    private val searchHandler = Handler(Looper.getMainLooper())
    private var lastSearchAskedAt = 0L
    private var pendingSearch: Runnable? = null

    /**
     * Each search holds the core thread (about 300 ms with 100 call logs, seconds with thousands), and typing a
     * number on the keypad asked for one per digit. The first digit after a pause ([TYPING_WINDOW_MS]) is searched
     * at once; digits typed in a row are searched [SEARCH_DEBOUNCE_MS] after the last one, and a search asked while
     * one still runs waits for it, then only the latest filter is searched.
     */
    @UiThread
    fun applyFilter(filter: String) {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        pendingSearch = null
        val now = SystemClock.uptimeMillis()
        val typing = now - lastSearchAskedAt < TYPING_WINDOW_MS
        lastSearchAskedAt = now
        val search = Runnable {
            pendingSearch = null
            coreContext.postOnCoreThread {
                applyFilter(
                    filter,
                    magicSearchSourceFlags
                )
            }
        }
        if (typing && filter.isNotEmpty()) {
            pendingSearch = search
            searchHandler.postDelayed(search, SEARCH_DEBOUNCE_MS)
        } else {
            search.run()
        }
    }

    /** The most contact and suggestion rows shown for [filter]; each one is turned into a list item on the core thread. */
    @WorkerThread
    protected open fun searchLimitFor(filter: String): Int = corePreferences.magicSearchResultsLimit

    // core thread only: when the running search started (0 = none), and the filter asked for while it runs
    private var searchRunningSince = 0L
    private var rowLimit = 0
    private var queuedSearch: Pair<String, Int>? = null

    @WorkerThread
    private fun applyFilter(
        filter: String,
        sources: Int
    ) {
        val now = SystemClock.uptimeMillis()
        if (searchRunningSince != 0L && now - searchRunningSince < SEARCH_STUCK_MS) {
            queuedSearch = Pair(filter, sources)
            return
        }
        queuedSearch = null
        searchRunningSince = now
        // "call me at (206) 555-1234": the search is given the number's 10 digits, which history and contacts match
        val entry = PhoneEntry.parse(filter)
        val searched = (entry as? PhoneEntry.Result.Numbers)?.numbers?.firstOrNull()?.substring(1) ?: filter
        rowLimit = searchLimitFor(searched)
        if (previousFilter.isNotEmpty() && (
            previousFilter.length > searched.length ||
                (previousFilter.length == searched.length && previousFilter != searched)
            )
        ) {
            magicSearch.resetSearchCache()
        }
        currentFilter = filter
        currentEntry = entry
        searchedFilter = searched
        previousFilter = searched
        val reason = (entry as? PhoneEntry.Result.Reject)?.reason
        numberEntryHint.postValue(if (textingRules && reason != null) hintFor(reason) else "")

        val domain = corePreferences.contactsFilter
        Log.i(
            "$TAG Asking Magic search for contacts matching filter [$searched], domain [$domain] and in sources [$sources]"
        )
        searchInProgress.postValue(filter.isNotEmpty())
        showResultsLimitReached.postValue(false)
        magicSearch.getContactsListAsync(
            searched,
            domain,
            sources,
            MagicSearch.Aggregation.Friend
        )
    }

    @WorkerThread
    private fun processMagicSearchResults(results: Array<SearchResult>) {
        Log.i("$TAG Processing [${results.size}] results")
        val t0 = SystemClock.uptimeMillis()

        val conversationsList = if (!skipConversation) {
            getConversationsList(searchedFilter)
        } else {
            arrayListOf()
        }

        val t1 = SystemClock.uptimeMillis()
        val defaultAccountAddress = coreContext.core.defaultAccount?.params?.identityAddress

        val favoritesList = arrayListOf<ConversationContactOrSuggestionModel>()
        val domain = corePreferences.contactsFilter
        // Make a quick synchronous search for favorites (in case of total results exceed magic search limit to prevent missing ones)
        // TODO FIXME: to improve like it's done in ContactsListViewModel but will require UI changes
        val favorites = favouritesMagicSearch.getContactsList(searchedFilter, domain, MagicSearch.Source.FavoriteFriends.toInt(), MagicSearch.Aggregation.Friend)
        for (result in favorites) {
            val address = result.address
            val friend = result.friend ?: continue

            val found = favoritesList.find { it.friend == friend }
            if (found != null) continue

            val singleAddress = LinphoneUtils.getSingleAvailableAddressForFriend(friend)
            if (defaultAccountAddress != null && singleAddress != null && singleAddress.weakEqual(defaultAccountAddress)) {
                Log.i("$TAG Removing from favorite contacts [${friend.name}] that only contains current default account address")
                continue
            }

            val mainAddress = address ?: LinphoneUtils.getFirstAvailableAddressForFriend(friend)
            if (mainAddress != null) {
                val model = ConversationContactOrSuggestionModel(mainAddress, friend = friend)
                val avatarModel = coreContext.contactsManager.getContactAvatarModelForFriend(
                    friend
                )
                model.avatarModel.postValue(avatarModel)
                favoritesList.add(model)
            } else {
                Log.w("$TAG Found favorite friend [${friend.name}] in search results but no Address could be found, skipping it")
            }
        }

        val t2 = SystemClock.uptimeMillis()
        val contactsList = arrayListOf<ConversationContactOrSuggestionModel>()
        val suggestionsList = arrayListOf<ConversationContactOrSuggestionModel>()
        val requestList = arrayListOf<ConversationContactOrSuggestionModel>()
        // One row per number: a number logged once as +1 and once as 1 came twice, and a number of a contact
        // listed above came again as a suggestion titled by the number
        val account = LinphoneUtils.getDefaultAccount()
        val countryCode = account?.params?.internationalPrefix
        val suggestedKeys = HashSet<String>()
        var contactKeys: Set<String>? = null
        // Results come sorted by name, contacts and plain addresses mixed: take the keys from every contact found,
        // not only from those already listed when the first plain address comes
        // Each result's friend is read once: with a large directory there are thousands of results
        val request = results.lastOrNull()?.takeIf { it.sourceFlags == MagicSearch.Source.Request.toInt() }
        val withFriend = ArrayList<Pair<SearchResult, Friend?>>()
        val withoutFriend = ArrayList<Pair<SearchResult, Friend?>>()
        for (result in results) {
            if (result === request) continue
            val friend = result.friend
            if (friend != null) withFriend.add(Pair(result, friend)) else withoutFriend.add(Pair(result, null))
        }
        val keysOfContacts = {
            contactKeys ?: contactKeysOf(
                withFriend.mapNotNull { it.second } + favoritesList.mapNotNull { it.friend },
                countryCode
            ).also { contactKeys = it }
        }

        // Contacts first, then the history numbers, up to rowLimit rows; the typed number's own row (the SDK adds
        // it last) is always kept
        var cut = false
        for ((result, friend) in withFriend + withoutFriend + listOfNotNull(request?.let { Pair(it, null) })) {
            if (result !== request && contactsList.size + suggestionsList.size >= rowLimit) {
                cut = true
                continue
            }
            val address = result.address
            if (friend != null) {
                // Starred friends are processed separately to prevent missing some due to magic search limit
                if (friend.starred) continue

                val found = contactsList.find { it.friend == friend }
                if (found != null) continue

                val singleAddress = LinphoneUtils.getSingleAvailableAddressForFriend(friend)
                if (defaultAccountAddress != null && singleAddress != null && singleAddress.weakEqual(defaultAccountAddress)) {
                    Log.i("$TAG Removing from contacts [${friend.name}] that only contains current default account address")
                    continue
                }

                val mainAddress = address ?: LinphoneUtils.getFirstAvailableAddressForFriend(friend)
                if (mainAddress != null) {
                    val model =
                        ConversationContactOrSuggestionModel(mainAddress, friend = friend)
                    val avatarModel =
                        coreContext.contactsManager.getContactAvatarModelForFriend(friend)
                    model.avatarModel.postValue(avatarModel)
                    contactsList.add(model)
                } else {
                    Log.w("$TAG Found friend [${friend.name}] in search results but no Address could be found, skipping it")
                }
            } else if (address != null) {
                if (defaultAccountAddress != null && address.weakEqual(defaultAccountAddress)) {
                    Log.i("$TAG Removing from suggestions current default account address")
                    continue
                }

                if (result.sourceFlags == MagicSearch.Source.Request.toInt()) {
                    for (requestAddress in typedAddresses(address, account)) {
                        val model = ConversationContactOrSuggestionModel(requestAddress) {
                            coreContext.startAudioCall(requestAddress)
                        }
                        val avatarModel = getContactAvatarModelForAddress(requestAddress)
                        model.avatarModel.postValue(avatarModel)
                        requestList.add(model)
                    }
                    groupRow(account)?.let { requestList.add(0, it) }
                    continue
                }

                val suggestion = LinphoneUtils.getPbxNumberAddress(address, account)
                val username = suggestion.username.orEmpty()
                val key = PbxNumberForm.key(username, suggestion.domain, countryCode)
                if (key in suggestedKeys) continue
                val keys = keysOfContacts()
                val number = PbxNumberForm.nanpUsername(username, countryCode)
                if ((number != null && "p|$number" in keys) || "a|$username@${suggestion.domain.orEmpty().lowercase()}" in keys) {
                    continue
                }
                suggestedKeys.add(key)
                val model = ConversationContactOrSuggestionModel(suggestion) {
                    coreContext.startAudioCall(suggestion)
                }
                val avatarModel = getContactAvatarModelForAddress(suggestion)
                model.avatarModel.postValue(avatarModel)
                suggestionsList.add(model)
            }
        }
        // The typed text's own row only when no suggestion or listed contact already stands for that number
        requestList.removeAll {
            if (it.groupAddresses != null) return@removeAll false
            val username = it.address.username.orEmpty()
            if (PbxNumberForm.key(username, it.address.domain, countryCode) in suggestedKeys) return@removeAll true
            val number = PbxNumberForm.nanpUsername(username, countryCode) ?: return@removeAll false
            val keys = keysOfContacts()
            "p|$number" in keys
        }

        val collator = Collator.getInstance(Locale.getDefault())
        favoritesList.sortWith { model1, model2 ->
            collator.compare(model1.name, model2.name)
        }
        contactsList.sortWith { model1, model2 ->
            collator.compare(model1.name, model2.name)
        }
        suggestionsList.sortWith { model1, model2 ->
            collator.compare(model1.name, model2.name)
        }

        val list = arrayListOf<ConversationContactOrSuggestionModel>()
        list.addAll(conversationsList)
        list.addAll(favoritesList)
        list.addAll(contactsList)
        list.addAll(suggestionsList)
        list.addAll(requestList)

        if (cut) {
            Log.w("$TAG More than [$rowLimit] contacts and suggestions, user should refine the search")
            if (currentFilter.isNotEmpty()) showResultsLimitReached.postValue(true)
        }
        searchInProgress.postValue(false)
        modelsList.postValue(list)
        isEmpty.postValue(list.isEmpty())
        Log.i(
            "$TAG Processed [${results.size}] results: [${conversationsList.size}] conversations, [${favoritesList.size}] favorites, [${contactsList.size}] contacts and [${suggestionsList.size}] suggestions in [${SystemClock.uptimeMillis() - t0}] ms (conversations [${t1 - t0}] ms, favorites [${t2 - t1}] ms)"
        )
    }

    /** Keys of the numbers ("p|1NXXNXXXXXX") and SIP addresses ("a|user@domain") of [friends]. */
    @WorkerThread
    private fun contactKeysOf(friends: List<Friend>, countryCode: String?): Set<String> {
        val keys = HashSet<String>()
        for (friend in friends.distinct()) {
            for (phone in friend.phoneNumbers) {
                PbxNumberForm.nanpUsername(phone, countryCode)?.let { keys.add("p|$it") }
            }
            for (address in friend.addresses) {
                val username = address.username.orEmpty()
                PbxNumberForm.nanpUsername(username, countryCode)?.let { keys.add("p|$it") }
                keys.add("a|$username@${address.domain.orEmpty().lowercase()}")
            }
        }
        return keys
    }

    @WorkerThread
    private fun getConversationsList(filter: String): ArrayList<ConversationContactOrSuggestionModel> {
        val conversationsList = arrayListOf<ConversationContactOrSuggestionModel>()
        val chatRooms = LinphoneUtils.getDefaultAccount()?.chatRooms.orEmpty().toList()
        val hiddenLegacyRooms = LinphoneUtils.getHiddenLegacyOneToOneRooms(chatRooms)
        val abandoned = LinphoneUtils.getAbandonedChatRoomKeys()
        for (chatRoom in chatRooms) {
            // An old 1-1 conversation on the group chat server whose number has a conversation, or one the app gave up on
            if (chatRoom in hiddenLegacyRooms || LinphoneUtils.isAbandoned(chatRoom, abandoned)) continue
            // Do not list conversations in which we can't send a message
            val isBasic = chatRoom.hasCapability(ChatRoom.Capabilities.Basic.toInt())
            if (chatRoom.isReadOnly || (!isBasic && chatRoom.participants.isEmpty())) continue

            val isOneToOne = chatRoom.hasCapability(ChatRoom.Capabilities.OneToOne.toInt())
            val conversationId = LinphoneUtils.getConversationId(chatRoom)
            val remoteAddress = chatRoom.peerAddress
            val matchesFilter: Any? = if (filter.isEmpty()) {
                null
            } else {
                if (isBasic) {
                    // Search in address but also in contact name if exists
                    val model =
                        coreContext.contactsManager.getContactAvatarModelForAddress(remoteAddress)
                    if (model.contactName?.contains(filter, ignoreCase = true) == true ||
                        remoteAddress.asStringUriOnly().contains(
                                filter,
                                ignoreCase = true
                            )
                    ) {
                        model
                    } else {
                        null
                    }
                } else {
                    if (chatRoom.subjectUtf8.orEmpty().contains(filter, ignoreCase = true)) {
                        chatRoom
                    } else {
                        chatRoom.participants.find {
                            // Search in address but also in contact name if exists
                            val model =
                                coreContext.contactsManager.getContactAvatarModelForAddress(
                                    it.address
                                )
                            model.contactName?.contains(
                                filter,
                                ignoreCase = true
                            ) == true || it.address.asStringUriOnly().contains(
                                filter,
                                ignoreCase = true
                            )
                        }
                    }
                }
            }
            if (filter.isEmpty() || matchesFilter != null) {
                val friend = if (isBasic) {
                    coreContext.contactsManager.findContactByAddress(remoteAddress)
                } else {
                    val participantAddress = chatRoom.participants.firstOrNull()?.address
                    if (participantAddress != null) {
                        val friendFound = coreContext.contactsManager.findContactByAddress(
                            participantAddress
                        )
                        if (friendFound == null) {
                            val fakeFriend = coreContext.core.createFriend()
                            fakeFriend.name = LinphoneUtils.getDisplayName(participantAddress)
                            fakeFriend
                        } else {
                            friendFound
                        }
                    } else {
                        null
                    }
                }
                val subject = if (isOneToOne) {
                    friend?.name
                } else {
                    chatRoom.subjectUtf8
                }
                val model = ConversationContactOrSuggestionModel(
                    remoteAddress,
                    conversationId,
                    subject,
                    friend
                )

                val avatarModel = if (!isOneToOne) {
                    val fakeFriend = coreContext.core.createFriend()
                    fakeFriend.name = chatRoom.subjectUtf8
                    val avatarModel = ContactAvatarModel(fakeFriend)
                    avatarModel.defaultToConversationIcon.postValue(true)
                    avatarModel
                } else {
                    coreContext.contactsManager.getContactAvatarModelForFriend(friend)
                }
                model.avatarModel.postValue(avatarModel)
                conversationsList.add(model)
            }
        }
        return conversationsList
    }

    @UiThread
    fun handleClickOnContactModel(model: ConversationContactOrSuggestionModel) {
        val groupAddresses = model.groupAddresses
        if (groupAddresses != null) {
            // Several numbers typed or pasted at once: all of them go in the selection of a new group
            Log.i("$TAG Group row clicked, selecting its [${groupAddresses.size}] numbers")
            if (multipleSelectionMode.value != true) switchToMultipleSelectionMode()
            coreContext.postOnCoreThread {
                selectForGroup(groupAddresses)
                coreContext.postOnMainThread { clearFilter() }
            }
            return
        }
        if (model.selected.value == true) {
            Log.i(
                "$TAG User clicked on already selected item [${model.name}], removing it from selection"
            )
            val found = selection.value.orEmpty().find {
                it.address.weakEqual(model.address) || it.avatarModel?.friend == model.friend
            }
            if (found != null) {
                coreContext.postOnCoreThread {
                    removeAddressModelFromSelection(found)
                }
                return
            } else {
                Log.e("$TAG Failed to find already selected entry matching the one clicked")
            }
        }

        coreContext.postOnCoreThread { core ->
            val friend = model.friend
            if (friend == null) {
                Log.i("$TAG Friend is null, using address [${model.address.asStringUriOnly()}]")
                val fakeFriend = core.createFriend()
                fakeFriend.addAddress(model.address)
                onAddressSelected(model.address, fakeFriend)
                return@postOnCoreThread
            }

            val singleAvailableAddress = LinphoneUtils.getSingleAvailableAddressForFriend(friend)
            if (singleAvailableAddress != null) {
                Log.i(
                    "$TAG Only 1 SIP address or phone number found for contact [${friend.name}], using it"
                )
                onAddressSelected(singleAvailableAddress, friend)
            } else {
                val list = friend.getListOfSipAddressesAndPhoneNumbers(
                    numberOrAddressClickListener,
                    removeDefaultAccountAddress = true
                )
                Log.i(
                    "$TAG [${list.size}] numbers or addresses found for contact [${friend.name}], showing selection dialog"
                )

                showNumberOrAddressPickerDialogEvent.postValue(Event(list))
            }
        }
    }

    @WorkerThread
    private fun onAddressSelected(selected: Address, friend: Friend) {
        // Typed numbers and contact numbers come as +1NXXNXXXXXX: calls, conversations and groups use the PBX form
        val address = LinphoneUtils.getPbxNumberAddress(selected)
        if (!address.equal(selected)) {
            Log.i("$TAG Using [${address.asStringUriOnly()}] for selected [${selected.asStringUriOnly()}]")
        }
        if (multipleSelectionMode.value == true) {
            val avatarModel = coreContext.contactsManager.getContactAvatarModelForAddress(address)
            val model = SelectedAddressModel(address, avatarModel) {
                removeAddressModelFromSelection(it)
            }
            addAddressModelToSelection(model)
        } else {
            onSingleAddressSelected(address, friend)
        }

        // Clear filter after it was used
        coreContext.postOnMainThread {
            clearFilter()
        }
    }

    /**
     * The addresses the typed text stands for: each number found in it (PhoneEntry) in PBX form, nothing when it is a
     * number that can't be texted (texting pickers), or the text as typed for an extension, short code or username.
     */
    @WorkerThread
    private fun typedAddresses(sdkAddress: Address, account: Account?): List<Address> {
        return when (val entry = currentEntry) {
            is PhoneEntry.Result.Numbers -> entry.numbers.mapNotNull { number ->
                LinphoneUtils.interpretUrl(number, account)?.let { LinphoneUtils.getPbxNumberAddress(it, account) }
            }
            is PhoneEntry.Result.Reject -> if (textingRules) {
                emptyList()
            } else {
                listOf(LinphoneUtils.getPbxNumberAddress(LinphoneUtils.interpretUrl(currentFilter) ?: sdkAddress, account))
            }
            PhoneEntry.Result.NotANumber -> listOf(
                LinphoneUtils.getPbxNumberAddress(LinphoneUtils.interpretUrl(currentFilter) ?: sdkAddress, account)
            )
        }
    }

    /** One row standing for all the numbers typed or pasted at once, where a group can be made of them. */
    @WorkerThread
    private fun groupRow(account: Account?): ConversationContactOrSuggestionModel? {
        val numbers = (currentEntry as? PhoneEntry.Result.Numbers)?.numbers ?: return null
        if (!offersGroupRow || numbers.size < 2) return null
        val addresses = numbers.mapNotNull { number ->
            LinphoneUtils.interpretUrl(number, account)?.let { LinphoneUtils.getPbxNumberAddress(it, account) }
        }
        if (addresses.size < 2) return null
        val title = AppUtils.getString(R.string.phone_entry_group_row).format(
            numbers.joinToString(", ") { PhoneEntry.display(it) ?: it }
        )
        val model = ConversationContactOrSuggestionModel(
            addresses.first(),
            conversationSubject = title,
            groupAddresses = addresses
        )
        val fakeFriend = coreContext.core.createFriend()
        fakeFriend.name = title
        val avatarModel = ContactAvatarModel(fakeFriend)
        avatarModel.defaultToConversationIcon.postValue(true)
        model.avatarModel.postValue(avatarModel)
        return model
    }

    @AnyThread
    private fun hintFor(reason: PhoneEntry.Reason): String = AppUtils.getString(
        when (reason) {
            PhoneEntry.Reason.AREA_CODE -> R.string.phone_entry_add_area_code
            PhoneEntry.Reason.US_CANADA_ONLY -> R.string.phone_entry_us_canada_only
            PhoneEntry.Reason.INVALID -> R.string.phone_entry_invalid
        }
    )

    @WorkerThread
    private fun getContactAvatarModelForAddress(address: Address): ContactAvatarModel {
        // Every key typed searches again and mostly finds the same addresses: building a model costs ~5 ms on a slow
        // phone (a dozen SDK calls), up to 300 of them per search, so they are kept for this screen
        val key = address.asStringUriOnly()
        suggestionAvatars[key]?.let { return it }
        val fakeFriend = coreContext.core.createFriend()
        fakeFriend.name = LinphoneUtils.getDisplayName(address)
        fakeFriend.address = address
        return ContactAvatarModel(fakeFriend).also { suggestionAvatars[key] = it }
    }
}
