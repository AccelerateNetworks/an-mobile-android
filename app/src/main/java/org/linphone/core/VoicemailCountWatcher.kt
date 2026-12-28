/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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

import androidx.annotation.AnyThread
import androidx.annotation.WorkerThread
import java.util.concurrent.CopyOnWriteArrayList
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.core.tools.Log

/**
 * The voicemail count of the accounts, for the voicemail alert, the account list and the voicemail list.
 *
 * The PBX no longer sends a message-summary NOTIFY at each REGISTER (it caused false "new voicemail" pushes), so
 * while the UI is in the foreground the app SUBSCRIBEs to message-summary for the default account's own identity,
 * and ends that subscription when the UI goes to the background. A push wake (a text or a call with no UI) never
 * subscribes. The NOTIFYs of that subscription are in-dialog, which the push server does not push.
 *
 * The SDK's own MWI subscription (AccountParams.mwiServerAddress) is not used for this: once set it subscribes at
 * every registration, push wakes included, for a day, and clearing the address does not end it.
 *
 * NOTIFYs for the app's own subscription reach only [eventListener]: the SDK hands MWI to the account (and to
 * onMessageWaitingIndicationChanged) only for its own subscription and for out-of-dialog NOTIFYs. Both paths end in
 * [onReceived], which keeps the last count of the default account in the config so it shows at once at the next
 * start. Everything here runs on the Core thread.
 */
class VoicemailCountWatcher {
    companion object {
        private const val TAG = "[Voicemail Count]"

        private const val EVENT = "message-summary"
        private const val EXPIRES = 600
    }

    fun interface Listener {
        @WorkerThread
        fun onVoicemailCountChanged(account: Account, count: VoicemailCount)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    private val latest = HashMap<String, VoicemailCount>()

    private val registrationStates = HashMap<String, RegistrationState?>()

    // Set from the UI thread: a post to the Core thread is dropped if that thread isn't up yet (cold start), and the
    // Core On and registration callbacks read it again
    @Volatile
    private var foreground = false

    private var event: Event? = null
    private var eventAccount: Account? = null
    private var eventIdentity: String? = null

    private val eventListener = object : EventListenerStub() {
        @WorkerThread
        override fun onNotifyReceived(ev: Event, content: Content?) {
            val account = eventAccount
            if (!isCurrent(ev) || account == null) {
                Log.w("$TAG NOTIFY for a subscription that was ended, ignoring it")
                return
            }
            if (content == null) {
                Log.w("$TAG NOTIFY with no body")
                return
            }
            val mwi = Factory.instance().createMessageWaitingIndicationFromContent(content)
            if (mwi == null) {
                Log.w("$TAG NOTIFY with no message summary in it (type [${content.type}/${content.subtype}])")
                return
            }
            onReceived(ev.core, account, countOf(mwi), "NOTIFY for our SUBSCRIBE")
        }

        @WorkerThread
        override fun onSubscribeStateChanged(ev: Event, state: SubscriptionState) {
            if (!isCurrent(ev)) return
            Log.i("$TAG Subscription for [$eventIdentity] is now [$state]")
            if (state == SubscriptionState.Terminated || state == SubscriptionState.Error) {
                // Sent again at the next registration or return to the foreground
                forget()
            }
        }
    }

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onGlobalStateChanged(core: Core, state: GlobalState, message: String) {
            when (state) {
                GlobalState.On -> update(core, false, "Core is On")
                GlobalState.Shutdown -> {
                    registrationStates.clear()
                    unsubscribe("Core is shutting down")
                }
                else -> {}
            }
        }

        @WorkerThread
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState?,
            message: String
        ) {
            val previous = registrationStates.put(identityOf(account), state)
            if (account != core.defaultAccount) return
            if (state == RegistrationState.Ok && previous != RegistrationState.Ok &&
                previous != RegistrationState.Refreshing
            ) {
                // A subscription still held here was made on a connection that has since been lost
                update(core, event != null, "Account registered")
            }
        }

        @WorkerThread
        override fun onDefaultAccountChanged(core: Core, account: Account?) {
            update(core, false, "Default account changed")
        }

        @WorkerThread
        override fun onAccountRemoved(core: Core, account: Account) {
            if (identityOf(account) == eventIdentity) unsubscribe("Account removed")
            update(core, false, "Account removed")
        }

        @WorkerThread
        override fun onMessageWaitingIndicationChanged(core: Core, ev: Event, mwi: MessageWaitingIndication) {
            // An out-of-dialog NOTIFY, or the SDK's own subscription when an MWI server is set on the account
            val address = mwi.accountAddress
            val account = core.accountList.find {
                val identity = it.params.identityAddress
                identity != null && address?.weakEqual(identity) == true
            } ?: return
            onReceived(core, account, countOf(mwi), "message waiting indication from the SDK")
        }
    }

    @WorkerThread
    fun attach(core: Core) {
        core.addListener(coreListener)
    }

    @WorkerThread
    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    @WorkerThread
    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** The count to show for [account]: the last one received, else the one kept from the previous run. */
    @WorkerThread
    fun countFor(account: Account): VoicemailCount? {
        val identity = identityOf(account)
        latest[identity]?.let { return it }
        account.latestReceivedMessageWaitingIndication?.let { return countOf(it) }
        val cached = VoicemailCount.decode(corePreferences.voicemailCountCache) ?: return null
        return if (cached.first == identity) cached.second else null
    }

    /** Called by the app's foreground and background hooks, then [onForegroundChanged] on the Core thread. */
    @AnyThread
    fun setForeground(inForeground: Boolean) {
        foreground = inForeground
    }

    @WorkerThread
    fun onForegroundChanged(core: Core) {
        update(core, false, if (foreground) "UI in the foreground" else "UI in the background")
    }

    @WorkerThread
    private fun update(core: Core, reconnected: Boolean, reason: String) {
        val account = core.defaultAccount
        val identity = account?.let { identityOf(it) }
        val state = account?.state
        val action = VoicemailCountPolicy.decide(
            foreground = foreground,
            coreOn = core.globalState == GlobalState.On,
            accountIdentity = identity,
            accountRegistered = state == RegistrationState.Ok || state == RegistrationState.Refreshing,
            sdkMwiConfigured = account?.params?.mwiServerAddress != null,
            subscribedIdentity = eventIdentity,
            reconnected = reconnected
        )
        when (action) {
            VoicemailCountPolicy.Action.NONE -> {}
            VoicemailCountPolicy.Action.UNSUBSCRIBE -> unsubscribe(reason)
            VoicemailCountPolicy.Action.SUBSCRIBE -> subscribe(core, account!!, reason)
            VoicemailCountPolicy.Action.RESUBSCRIBE -> {
                unsubscribe(reason)
                subscribe(core, account!!, reason)
            }
        }
    }

    @WorkerThread
    private fun subscribe(core: Core, account: Account, reason: String) {
        val address = account.params.identityAddress?.clone() ?: return
        val identity = identityOf(account)
        val ev = core.createSubscribe(address, EVENT, EXPIRES)
        ev.addCustomHeader("Accept", "application/simple-message-summary")
        ev.addListener(eventListener)
        event = ev
        eventAccount = account
        eventIdentity = identity
        Log.i("$TAG SUBSCRIBE to message-summary for [$identity] ($reason)")
        if (ev.sendSubscribe(null) != 0) {
            Log.e("$TAG Failed to send the SUBSCRIBE for [$identity]")
            forget()
        }
    }

    @WorkerThread
    private fun unsubscribe(reason: String) {
        val ev = event ?: return
        Log.i("$TAG Ending the message-summary subscription for [$eventIdentity] ($reason)")
        forget()
        // Sends the SUBSCRIBE with Expires 0 if the subscription is up
        ev.terminate()
    }

    @WorkerThread
    private fun forget() {
        event?.removeListener(eventListener)
        event = null
        eventAccount = null
        eventIdentity = null
    }

    @WorkerThread
    private fun onReceived(core: Core, account: Account, count: VoicemailCount, source: String) {
        val identity = identityOf(account)
        Log.i(
            "$TAG [$identity] from $source: waiting [${count.waiting}] new [${count.newCount}] old [${count.oldCount}]"
        )
        latest[identity] = count
        if (account == core.defaultAccount) {
            corePreferences.voicemailCountCache = count.encode(identity)
        }
        for (listener in listeners) {
            listener.onVoicemailCountChanged(account, count)
        }
    }

    private fun isCurrent(ev: Event): Boolean {
        val current = event ?: return false
        return current == ev || current.nativePointer == ev.nativePointer
    }

    private fun identityOf(account: Account): String {
        return account.params.identityAddress?.asStringUriOnly().orEmpty()
    }

    private fun countOf(mwi: MessageWaitingIndication): VoicemailCount {
        // The first summary, as the alert has always shown
        val summary = mwi.summaries.firstOrNull()
        return VoicemailCount(mwi.hasMessageWaiting(), summary?.nbNew, summary?.nbOld)
    }
}
