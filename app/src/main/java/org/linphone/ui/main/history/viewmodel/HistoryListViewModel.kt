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
package org.linphone.ui.main.history.viewmodel

import android.os.SystemClock
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.lifecycle.MutableLiveData
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.contacts.ContactsManager
import org.linphone.core.Address
import org.linphone.core.CallLog
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Friend
import org.linphone.core.GlobalState
import org.linphone.core.MagicSearch
import org.linphone.core.MagicSearchListenerStub
import org.linphone.core.SearchResult
import org.linphone.core.history.HistorySync
import org.linphone.core.tools.Log
import org.linphone.ui.main.contacts.model.ContactAvatarModel
import org.linphone.ui.main.history.model.CallLogModel
import org.linphone.ui.main.history.model.CallLogModelWrapper
import org.linphone.ui.main.model.ConversationContactOrSuggestionModel
import org.linphone.ui.main.viewmodel.AbstractMainViewModel
import org.linphone.utils.CoreThreadBatches
import org.linphone.utils.Event
import org.linphone.utils.LinphoneUtils
import java.text.Collator
import java.util.Locale

class HistoryListViewModel
    @UiThread
    constructor() : AbstractMainViewModel() {
    companion object {
        private const val TAG = "[History List ViewModel]"

        private const val FIRST_PAGE = 10
    }

    val callLogs = MutableLiveData<ArrayList<CallLogModelWrapper>>()

    val fetchInProgress = MutableLiveData<Boolean>()

    val missedCallsFilterSelected = MutableLiveData<Boolean>()

    // "My calls" (default when the PBX history sync is on): hides imported ring group and queue calls this
    // extension did not take part in. Missed applies it too.
    val myCallsFilterSelected = MutableLiveData<Boolean>()

    val showMyCallsFilter = MutableLiveData<Boolean>()

    var keepCallsFilterOnViewRecreation = false

    var scrollToTopOnNextUpdate = false

    val historyInsertedEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val historyDeletedEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    private val tempCallLogsList = ArrayList<CallLogModelWrapper>()

    @Volatile
    private var missedCallsOnly = false

    @Volatile
    private var myCallsOnly = true

    private var waitingForMagicSearchResults = false

    // bumped by every list update, so a build still running for an older one stops
    @Volatile
    private var buildGeneration = 0

    @Volatile
    private var myCallsFilterShown: Boolean? = null

    // core thread only: the last complete list posted for the call filters with no search text, kept so that one new
    // or changed call log is put in place instead of reading and building all of them again (5,000 logs held the core
    // thread for 120 ms at every call start and end); null while a build runs or a search is shown
    private var shownList: ArrayList<CallLogModelWrapper>? = null

    // Created on the core thread: on the main thread the call waits for whatever the core thread is doing (the
    // whole Core start, ~3 s with a 1,000-entry directory), as the SDK's Java wrapper locks the Core object
    private lateinit var magicSearch: MagicSearch

    private val magicSearchListener = object : MagicSearchListenerStub() {
        @WorkerThread
        override fun onSearchResultsReceived(magicSearch: MagicSearch) {
            if (!waitingForMagicSearchResults) {
                Log.w("$TAG Magic search results received but no longer expected, ignoring them")
                return
            }
            Log.i("$TAG Magic search contacts available")
            val results = magicSearch.lastSearch
            processMagicSearchResults(results)
            fetchInProgress.postValue(false)
        }
    }

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onGlobalStateChanged(core: Core, state: GlobalState?, message: String) {
            if (state == GlobalState.On) {
                Log.i("$TAG Core just started, fetching history")
                computeCallLogsList(currentFilter)
            }
        }

        @WorkerThread
        override fun onCallLogUpdated(core: Core, callLog: CallLog) {
            if (updateOneCallLog(core, callLog)) {
                Log.i("$TAG A call log was created or updated, updated it in the list")
            } else {
                Log.i("$TAG A call log was created or updated, updating list")
                computeCallLogsList(currentFilter)
            }
            historyInsertedEvent.postValue(Event(true))
        }
    }

    private val historyImportListener = object : HistorySync.Listener {
        @WorkerThread
        override fun onHistoryImported(calls: Int, texts: Int) {
            if (calls > 0) {
                Log.i("$TAG Call logs were imported from the PBX, updating list")
                scrollToTopOnNextUpdate = true
                computeCallLogsList(currentFilter)
            }
        }

        @WorkerThread
        override fun onHistoryFlagsUpdated() {
            computeCallLogsList(currentFilter)
        }
    }

    private val contactsListener = object : ContactsManager.ContactsListener {
        @WorkerThread
        override fun onContactsLoaded() {
            Log.i("$TAG Contacts have been (re)loaded, updating list")
            computeCallLogsList(currentFilter)
        }

        @WorkerThread
        override fun onContactFoundInRemoteDirectory(friend: Friend) { }
    }

    init {
        fetchInProgress.value = true
        missedCallsFilterSelected.value = false
        myCallsFilterSelected.value = false
        showMyCallsFilter.value = false

        coreContext.postOnCoreThread { core ->
            coreContext.contactsManager.addListener(contactsListener)
            core.addListener(coreListener)
            coreContext.historySync.addListener(historyImportListener)
            magicSearch = core.createMagicSearch()
            magicSearch.addListener(magicSearchListener)

            computeCallLogsList(currentFilter)
        }
    }

    @UiThread
    override fun onCleared() {
        super.onCleared()

        coreContext.postOnCoreThread { core ->
            buildGeneration++
            coreContext.contactsManager.removeListener(contactsListener)
            core.removeListener(coreListener)
            coreContext.historySync.removeListener(historyImportListener)
            magicSearch.removeListener(magicSearchListener)
        }
    }

    @UiThread
    fun removeAllCallLogs() {
        coreContext.postOnCoreThread { core ->
            // TODO FIXME: remove workaround later
            if (coreContext.core.accountList.size > 1) {
                val account = LinphoneUtils.getDefaultAccount()
                if (account != null) {
                    account.clearCallLogs()
                } else {
                    core.clearCallLogs()
                }
            } else {
                core.clearCallLogs()
            }

            historyDeletedEvent.postValue(Event(true))
            computeCallLogsList(currentFilter)
        }
    }

    @UiThread
    fun showMyCalls() {
        setCallsFilter(missedOnly = false, mineOnly = true)
    }

    @UiThread
    fun showAllCalls() {
        setCallsFilter(missedOnly = false, mineOnly = false)
    }

    @UiThread
    fun showMissedCalls() {
        setCallsFilter(missedOnly = true, mineOnly = true)
    }

    @UiThread
    private fun setCallsFilter(missedOnly: Boolean, mineOnly: Boolean) {
        if (missedCallsOnly == missedOnly && myCallsOnly == mineOnly) return

        Log.i("$TAG Calls filter changed, missed calls only is now [$missedOnly], my calls only [$mineOnly]")
        missedCallsOnly = missedOnly
        myCallsOnly = mineOnly
        missedCallsFilterSelected.value = missedOnly
        myCallsFilterSelected.value = showMyCallsFilter.value == true && mineOnly && !missedOnly
        scrollToTopOnNextUpdate = true
        filter()
    }

    @UiThread
    override fun filter() {
        coreContext.postOnCoreThread {
            computeCallLogsList(currentFilter)
        }
    }

    @WorkerThread
    private fun computeCallLogsList(filter: String) {
        if (coreContext.core.globalState != GlobalState.On) {
            Log.e("$TAG Core isn't ON yet, do not attempt to get calls history")
            return
        }

        if (callLogs.value.orEmpty().isEmpty()) {
            fetchInProgress.postValue(true)
        }
        shownList = null
        updateMyCallsFilterVisibility()

        val missedOnly = missedCallsOnly
        val mineOnly = myCallsOnly
        val recordings = coreContext.historySync.recordings
        val isFilterEmpty = filter.isEmpty()
        val searchContacts = !isFilterEmpty && !missedOnly
        waitingForMagicSearchResults = searchContacts
        if (searchContacts) {
            magicSearch.getContactsListAsync(
                filter,
                corePreferences.contactsFilter,
                MagicSearch.Source.All.toInt(),
                MagicSearch.Aggregation.Friend
            )
        }

        val started = SystemClock.elapsedRealtime()
        val account = LinphoneUtils.getDefaultAccount()
        // Fetch all call logs if only one account to workaround no history issue
        // TODO FIXME: remove workaround later
        val logs = if (coreContext.core.accountList.size > 1) {
            account?.callLogs ?: coreContext.core.callLogs
        } else {
            coreContext.core.callLogs
        }
        val fetchedMs = SystemClock.elapsedRealtime() - started

        val generation = ++buildGeneration
        val build = { callLog: CallLog ->
            if ((missedOnly && !LinphoneUtils.isCallLogMissed(callLog)) ||
                (mineOnly && recordings.isNotMine(callLog))
            ) {
                null
            } else {
                val model = CallLogModel(callLog)
                if (isCallLogMatchingFilter(model, filter)) CallLogModelWrapper(model) else null
            }
        }

        if (searchContacts) {
            // a search waits for the contacts search results anyway: built in one go as before
            val list = arrayListOf<CallLogModelWrapper>()
            for (callLog in logs) build(callLog)?.let { list.add(it) }
            Log.i("$TAG Fetched [${list.size}] call log(s) of [${logs.size}] for a search")
            fetchInProgress.postValue(true)
            tempCallLogsList.clear()
            tempCallLogsList.addAll(list)
            return
        }

        // Each call log model looks up its contact and avatar (about 5 ms each on a slow phone, the first lookup
        // also builds the phone number index): built in short core-thread steps after this one, which read the
        // call logs, the first page shown at once when the list is empty.
        val items = logs.toList()
        coreContext.postOnCoreThread { buildCallLogsList(items, generation, fetchedMs, filter, build) }
    }

    /**
     * Puts one new or changed call log in the list shown, without reading and building every call log again.
     * Returns false when that can't be done safely (no complete list yet, a search or several accounts shown, or a
     * new log that would not go first), and the caller rebuilds the list as before.
     */
    @WorkerThread
    private fun updateOneCallLog(core: Core, callLog: CallLog): Boolean {
        val list = shownList ?: return false
        if (currentFilter.isNotEmpty() || core.accountList.size > 1) return false
        val id = callLog.callId ?: callLog.refKey
        val index = list.indexOfFirst { it.callLogModel?.id == id }
        val shown = !(
            (missedCallsOnly && !LinphoneUtils.isCallLogMissed(callLog)) ||
                (myCallsOnly && coreContext.historySync.recordings.isNotMine(callLog))
            )
        if (index >= 0) {
            if (shown) {
                list[index] = CallLogModelWrapper(CallLogModel(callLog))
            } else {
                list.removeAt(index)
            }
        } else {
            if (!shown) return true
            val newest = list.firstOrNull()?.callLogModel?.timestamp
            if (newest != null && callLog.startDate < newest) return false
            list.add(0, CallLogModelWrapper(CallLogModel(callLog)))
        }
        callLogs.postValue(ArrayList(list))
        return true
    }

    @WorkerThread
    private fun buildCallLogsList(
        logs: List<CallLog>,
        generation: Int,
        fetchedMs: Long,
        filterAtBuild: String,
        build: (CallLog) -> CallLogModelWrapper?
    ) {
        CoreThreadBatches.run(
            logs,
            FIRST_PAGE,
            isCurrent = { generation == buildGeneration },
            build = build,
            onFirstPage = if (callLogs.value.orEmpty().isEmpty()) { page -> callLogs.postValue(ArrayList(page)) } else null,
            onDone = { list, stats ->
                Log.i(
                    "$TAG Fetched [${list.size}] call log(s) of [${logs.size}] in [${stats.elapsedMs + fetchedMs}] ms, [${stats.steps}] step(s) ([$fetchedMs] ms reading them)"
                )
                shownList = if (filterAtBuild.isEmpty()) ArrayList(list) else null
                callLogs.postValue(ArrayList(list))
            },
            onCancelled = { }
        )
    }

    // The PBX history settings can arrive after this screen was created (provisioning, first sign-in): every
    // list update checks them again, so the "My calls" filter shows up without recreating the screen.
    @WorkerThread
    private fun updateMyCallsFilterVisibility() {
        val syncOn = coreContext.historySync.isConfigured(coreContext.core)
        if (syncOn == myCallsFilterShown) return
        myCallsFilterShown = syncOn
        Log.i("$TAG PBX history sync is now [${if (syncOn) "on" else "off"}], updating the calls filters")
        showMyCallsFilter.postValue(syncOn)
        myCallsFilterSelected.postValue(syncOn && myCallsOnly && !missedCallsOnly)
    }

    @WorkerThread
    private fun isCallLogMatchingFilter(model: CallLogModel, filter: String): Boolean {
        if (filter.isEmpty()) return true

        val friendName = model.avatarModel.friend.name ?: LinphoneUtils.getDisplayName(model.address)
        return friendName.contains(filter, ignoreCase = true) || model.address.asStringUriOnly().contains(filter, ignoreCase = true)
    }

    @WorkerThread
    private fun processMagicSearchResults(results: Array<SearchResult>) {
        Log.i("$TAG Processing [${results.size}] results")

        val contactsList = arrayListOf<CallLogModelWrapper>()
        val suggestionsList = arrayListOf<CallLogModelWrapper>()
        val requestList = arrayListOf<CallLogModelWrapper>()

        for (result in results) {
            val address = result.address
            val friend = result.friend
            if (friend != null) {
                val found = contactsList.find { it.contactModel?.friend == friend }
                if (found != null) continue

                val mainAddress = address ?: LinphoneUtils.getFirstAvailableAddressForFriend(friend)
                if (mainAddress != null) {
                    val model = ConversationContactOrSuggestionModel(mainAddress, friend = friend)
                    val avatarModel = coreContext.contactsManager.getContactAvatarModelForFriend(
                        friend
                    )
                    model.avatarModel.postValue(avatarModel)
                    contactsList.add(CallLogModelWrapper(null, model))
                } else {
                    Log.w("$TAG Found friend [${friend.name}] in search results but no Address could be found, skipping it")
                }
            } else if (address != null) {
                if (result.sourceFlags == MagicSearch.Source.Request.toInt()) {
                    // A typed number is called in the PBX form (1NXXNXXXXXX), as from the new call screen
                    val requestAddress = LinphoneUtils.getPbxNumberAddress(
                        LinphoneUtils.interpretUrl(currentFilter) ?: address
                    )
                    val model = ConversationContactOrSuggestionModel(requestAddress) {
                        coreContext.startAudioCall(requestAddress)
                    }
                    val avatarModel = getContactAvatarModelForAddress(requestAddress)
                    model.avatarModel.postValue(avatarModel)
                    requestList.add(CallLogModelWrapper(null, model))
                    continue
                }

                val defaultAccountAddress = coreContext.core.defaultAccount?.params?.identityAddress
                if (defaultAccountAddress != null && address.weakEqual(defaultAccountAddress)) {
                    Log.i("$TAG Removing from suggestions current default account address")
                    continue
                }

                val model = ConversationContactOrSuggestionModel(address) {
                    coreContext.startAudioCall(address)
                }
                val avatarModel = getContactAvatarModelForAddress(address)
                model.avatarModel.postValue(avatarModel)
                suggestionsList.add(CallLogModelWrapper(null, model))
            }
        }

        val collator = Collator.getInstance(Locale.getDefault())
        contactsList.sortWith { model1, model2 ->
            collator.compare(model1.contactModel?.name, model2.contactModel?.name)
        }
        suggestionsList.sortWith { model1, model2 ->
            collator.compare(model1.contactModel?.name, model2.contactModel?.name)
        }

        val list = arrayListOf<CallLogModelWrapper>()
        list.addAll(tempCallLogsList)
        list.addAll(contactsList)
        list.addAll(suggestionsList)
        list.addAll(requestList)
        callLogs.postValue(list)
        Log.i(
            "$TAG Processed [${results.size}] results: [${contactsList.size}] contacts and [${suggestionsList.size}] suggestions"
        )
    }

    @WorkerThread
    private fun getContactAvatarModelForAddress(address: Address): ContactAvatarModel {
        val fakeFriend = coreContext.core.createFriend()
        fakeFriend.name = LinphoneUtils.getDisplayName(address)
        fakeFriend.address = address
        return ContactAvatarModel(fakeFriend)
    }
}
