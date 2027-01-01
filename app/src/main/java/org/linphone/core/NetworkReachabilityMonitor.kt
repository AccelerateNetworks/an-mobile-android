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
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import androidx.annotation.WorkerThread
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.tools.Log

/**
 * Tells the Core when the network is usable, instead of the SDK's own monitor.
 *
 * The SDK decides from the deprecated NetworkInfo API. After Doze (and on Android 17) getNetworkInfo()
 * can return null or "not connected" while the network works, so the SDK sets the network unreachable,
 * which closes the SIP connection of a call that is ringing: the answer then bypasses Flexisip's media
 * relay and the call has no audio. The SDK also never rechecks when Android lifts the Doze block.
 *
 * Here the default network counts as usable when Android says it has internet and the app isn't blocked
 * from using it. Losing the network only takes effect after a short wait, and not at all while a call is
 * ringing or in progress unless the network itself is gone. A change of default network resets the
 * transports (unreachable then reachable) like the SDK does, except right after a hang-up while the old
 * network is still up: the reset waits for the BYE (see [HangUpNetworkHold]).
 */
class NetworkReachabilityMonitor(
    private val context: Context,
    private val core: Core,
    private val handler: Handler
) {
    companion object {
        private const val TAG = "[Network Reachability Monitor]"

        // How long the network has to stay unusable before the Core is told
        private const val DOWN_DELAY_MS = 3000L

        // A high priority push lets the app use the network for a while even in Doze
        private const val PUSH_GRACE_MS = 30000L
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var network: Network? = null
    private var capabilities: NetworkCapabilities? = null
    private var blocked = false
    private var dnsServers: List<String> = emptyList()

    // What the Core was last told, and on which network
    private var reportedReachable: Boolean? = null
    private var reportedNetwork: Network? = null

    private var registered = false
    private var pushGraceUntil = 0L
    private val applyDown = Runnable { apply(force = true) }
    private val graceEnded = Runnable { apply() }
    private val hangUpHold = HangUpNetworkHold()
    private val hangUpHoldEnded = Runnable { apply() }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i("$TAG Default network [$network] is available")
            this@NetworkReachabilityMonitor.network = network
            capabilities = connectivityManager.getNetworkCapabilities(network)
            updateDns(connectivityManager.getLinkProperties(network))
            apply()
        }

        override fun onLost(network: Network) {
            Log.w("$TAG Default network [$network] has been lost")
            if (this@NetworkReachabilityMonitor.network == network) {
                this@NetworkReachabilityMonitor.network = null
                capabilities = null
                blocked = false
            }
            apply(lost = network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (this@NetworkReachabilityMonitor.network != network) return
            val hadInternet = hasInternet(capabilities)
            capabilities = networkCapabilities
            if (hadInternet != hasInternet(networkCapabilities)) {
                Log.i("$TAG Default network [$network] internet capability is now [${hasInternet(networkCapabilities)}]")
                apply()
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (this@NetworkReachabilityMonitor.network != network) return
            updateDns(linkProperties)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (this@NetworkReachabilityMonitor.network != network) return
            if (this@NetworkReachabilityMonitor.blocked != blocked) {
                Log.i("$TAG App access to default network [$network] is now [${if (blocked) "blocked" else "allowed"}]")
                this@NetworkReachabilityMonitor.blocked = blocked
                apply()
            }
        }
    }

    @WorkerThread
    fun start() {
        if (registered) return
        Log.i("$TAG Starting, the SDK's automatic network state monitoring is disabled")
        try {
            connectivityManager.registerDefaultNetworkCallback(callback, handler)
        } catch (e: RuntimeException) {
            // e.g. a SecurityException on some Android 11 builds, or too many callbacks. The SDK's own
            // monitor is off (auto_net_state_mon=0), so without this the Core would never be told the
            // network works: assume it does and let the SIP stack find out.
            Log.e("$TAG Can't watch the default network, telling the Core it's reachable: $e")
            reportedReachable = true
            core.isNetworkReachable = true
            return
        }
        registered = true
        // The callback reports the current default network right away; until then the Core waits
        // for it like after any network change
    }

    @WorkerThread
    fun stop() {
        if (!registered) return
        handler.removeCallbacks(applyDown)
        handler.removeCallbacks(graceEnded)
        handler.removeCallbacks(hangUpHoldEnded)
        hangUpHold.clear()
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            Log.w("$TAG Callback wasn't registered: $e")
        }
        registered = false
    }

    // A push arrived: Android lets the app use the network now, even if the blocked status hasn't caught up
    @WorkerThread
    fun onPushReceived() {
        pushGraceUntil = android.os.SystemClock.elapsedRealtime() + PUSH_GRACE_MS
        if (network == null) {
            Log.w("$TAG Push received but no default network is known, leaving the Core as it is")
            return
        }
        Log.i("$TAG Push received, the app may use the network for the next ${PUSH_GRACE_MS}ms")
        handler.removeCallbacks(graceEnded)
        handler.postDelayed(graceEnded, PUSH_GRACE_MS + 100)
        apply()
    }

    // The Core is starting (GlobalState Startup or Configuring), e.g. restarted to fetch remote provisioning: the
    // restarted Core has no DNS servers of its own and the fetch starts before it is On, so give it ours now
    @WorkerThread
    fun onCoreStarting() {
        if (dnsServers.isEmpty()) {
            // not known yet (the Core starts before our callback's first report): ask for the default network's
            val servers = try {
                connectivityManager.getLinkProperties(connectivityManager.activeNetwork)?.dnsServers?.mapNotNull { it.hostAddress }
            } catch (e: RuntimeException) {
                Log.w("$TAG Can't read the default network's DNS servers: $e")
                null
            }
            if (!servers.isNullOrEmpty()) dnsServers = servers
        }
        if (dnsServers.isEmpty()) return
        Log.i("$TAG Core is starting, DNS servers $dnsServers")
        applyDns()
    }

    // The Core was (re)started, e.g. by remote provisioning: tell it again
    @WorkerThread
    fun onCoreOn() {
        if (!registered) return
        Log.i("$TAG Core is on, telling it the network state again")
        applyDns()
        reportedReachable = null
        reportedNetwork = null
        // a restart ends every call
        hangUpHold.clear()
        apply(force = true)
    }

    // A call reached End or Error: the SDK no longer counts it, but its BYE may still be on the way
    @WorkerThread
    fun onCallEnding(callId: String) {
        hangUpHold.onCallEnding(callId, android.os.SystemClock.elapsedRealtime())
    }

    // A call reached Released: its BYE transaction is over, a reset waiting for it can happen now
    @WorkerThread
    fun onCallReleased(callId: String) {
        if (hangUpHold.onCallReleased(callId) && registered) apply()
    }

    // The last call ended: a state kept only because a call was in progress is applied now
    @WorkerThread
    fun onLastCallEnded() {
        if (!registered) return
        apply()
    }

    // Call after a setting that changes the answer (WiFi only)
    @WorkerThread
    fun refresh() {
        apply()
    }

    private fun hasInternet(caps: NetworkCapabilities?): Boolean {
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun isWifiOrEthernet(caps: NetworkCapabilities?): Boolean {
        return caps != null && (
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
    }

    private fun usable(): Boolean {
        val inPushGrace = android.os.SystemClock.elapsedRealtime() < pushGraceUntil
        if (network == null || (blocked && !inPushGrace) || !hasInternet(capabilities)) return false
        if (core.isWifiOnlyEnabled && !isWifiOrEthernet(capabilities)) return false
        return true
    }

    private fun updateDns(linkProperties: LinkProperties?) {
        val servers = linkProperties?.dnsServers?.mapNotNull { it.hostAddress } ?: return
        if (servers.isEmpty() || servers == dnsServers) return
        dnsServers = servers
        Log.i("$TAG DNS servers are now $servers")
        applyDns()
    }

    // Set as the app's own list: with a plain setDnsServers the SDK puts back the list its platform helper read
    // at Core start every time the network is reported reachable (auto_net_state_mon=0 never refreshes that
    // copy), so after a network change every lookup kept going to the first network's servers
    private fun applyDns() {
        if (dnsServers.isEmpty()) return
        core.setDnsServersApp(dnsServers.toTypedArray())
    }

    // While a call is hanging up on the network the Core still uses, a reset or "down" waits for its BYE
    @WorkerThread
    private fun holdForHangUp(what: String, lost: Network?): Boolean {
        val old = reportedNetwork ?: return false
        if (reportedReachable != true) return false
        val now = android.os.SystemClock.elapsedRealtime()
        val oldNetworkUp = old != lost && connectivityManager.getNetworkCapabilities(old) != null
        val until = hangUpHold.holdUntil(now, core.callsNb, oldNetworkUp)
        if (until <= now) return false
        Log.w("$TAG $what, but a call is hanging up on [$old] which is still up: waiting up to ${until - now}ms for its BYE")
        handler.postDelayed(hangUpHoldEnded, until - now)
        return true
    }

    @WorkerThread
    private fun apply(force: Boolean = false, lost: Network? = null) {
        handler.removeCallbacks(applyDown)
        handler.removeCallbacks(hangUpHoldEnded)
        val networkGone = lost != null
        val reachable = usable()

        if (reachable) {
            if (reportedReachable == true && reportedNetwork != null && reportedNetwork != network) {
                // keeps reportedNetwork, so the reset happens when the hold ends
                if (holdForHangUp("Default network changed from [$reportedNetwork] to [$network]", lost)) return
                Log.i("$TAG Default network changed from [$reportedNetwork] to [$network], resetting transports")
                // the reset makes the SDK drop the presence dialogs without an Expires 0: end them first, while the
                // old connection may still carry it
                coreContext.contactsManager.endDirectoryPresenceBeforeReset("Default network changed")
                tell(false)
            }
            if (reportedReachable != true) tell(true)
            reportedNetwork = network
            return
        }

        if (reportedReachable == false) return

        val callInProgress = core.callsNb > 0
        if (callInProgress && !networkGone && network != null) {
            // e.g. a "blocked" or capability glitch while ringing: dropping SIP now kills the call's media
            Log.w("$TAG Network looks unusable but a call is in progress on [$network], keeping it")
            return
        }
        if (holdForHangUp("Network looks unusable", lost)) return
        if (!force && reportedReachable != null) {
            Log.w("$TAG Network looks unusable, telling the Core in ${DOWN_DELAY_MS}ms unless it recovers")
            handler.postDelayed(applyDown, DOWN_DELAY_MS)
            return
        }
        tell(false)
        reportedNetwork = null
    }

    private fun tell(reachable: Boolean) {
        Log.i(
            "$TAG Network reachable [$reachable] (network [$network], blocked [$blocked], internet [${hasInternet(capabilities)}], WiFi only [${core.isWifiOnlyEnabled}])"
        )
        reportedReachable = reachable
        core.isNetworkReachable = reachable
        // the SDK drops every presence subscription when told the network is gone, without sending anything
        if (!reachable) coreContext.contactsManager.onConnectionLost()
    }
}
