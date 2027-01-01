/*
 * an-tunnel multipath: keep calls up with mobile data while on Wi-Fi.
 *
 * When [tunnel] an_multipath is standby or duplicate, the tunnel is in use and the phone is on
 * Wi-Fi, a call start (incoming ringing or outgoing init) requests the cellular network next to
 * Wi-Fi and hands both network handles to the tunnel library (path 0 = Wi-Fi, path 1 =
 * cellular). A call that starts on mobile data gets the second path as soon as Wi-Fi becomes the
 * default network during the call. Nothing is requested or watched outside calls: the cellular
 * network is released 10 s after the last call. Roaming cellular is not used unless
 * [tunnel] an_multipath_roaming=1.
 */
package org.linphone.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.annotation.WorkerThread
import org.linphone.core.tools.Log

class TunnelMultipath(context: Context) {
    companion object {
        private const val TAG = "[Tunnel Multipath]"
        private const val RELEASE_DELAY_MS = 10_000L
        const val PATH_WIFI = 0
        const val PATH_CELLULAR = 1

        private val nativeLoaded: Boolean = try {
            System.loadLibrary("antmp")
            true
        } catch (t: Throwable) {
            Log.e("$TAG Cannot load the multipath shim: $t")
            false
        }

        @JvmStatic
        private external fun nativeSetNetwork(path: Int, handle: Long): Boolean

        @JvmStatic
        private external fun nativeSetMode(mode: Int): Boolean

        fun setNetwork(path: Int, handle: Long): Boolean {
            val ok = nativeLoaded && nativeSetNetwork(path, handle)
            Log.i("$TAG path $path -> network handle $handle: ${if (ok) "passed to the tunnel library" else "NOT passed (no shim or symbol)"}")
            return ok
        }

        private fun setLibraryMode(mode: Int): Boolean {
            return try {
                nativeLoaded && nativeSetMode(mode)
            } catch (e: UnsatisfiedLinkError) {
                // a shim built before nativeSetMode: the SDK applies the mode at the next call
                false
            }
        }
    }

    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var started = false // a call set multipath up; cleared by release()
    private var callActive = false
    private var lastDecision: TunnelMultipathPolicy.Decision? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private var cellular: Network? = null
    private var wifi: Network? = null
    private val releaseRunnable = Runnable { release("10 s after the last call") }

    /* Settings changed [tunnel] an_multipath: hand the mode to the tunnel library at once, so the
     * tunnel session is already a multipath one when the next call starts (otherwise the SDK sets
     * the mode at that call start and the tunnel reconnects its first path right then). */
    @WorkerThread
    fun onModeChanged(core: Core) {
        // The value Settings stored, also while a provisioning fetch holds the key out of the config
        val value = TunnelModeChoice.multipath(TunnelModeChoiceStore(core.config)) ?: "off"
        val mode = TunnelMultipathPolicy.parseMode(value)
        val applied = setLibraryMode(mode)
        Log.i("$TAG [tunnel] an_multipath is now [$value]: ${if (applied) "applied to the tunnel library" else "applied by the SDK at the next call"}")
    }

    // Reads the core on the core thread, then works on the main thread only.
    @WorkerThread
    fun onCallStateChanged(core: Core) {
        val active = core.calls.any {
            it.state != Call.State.End && it.state != Call.State.Released && it.state != Call.State.Error
        }
        // The user's value, also while a provisioning fetch holds the key
        val value = TunnelModeChoice.multipath(TunnelModeChoiceStore(core.config)) ?: "off"
        val mode = TunnelMultipathPolicy.parseMode(value)
        val tunnelInUse = core.tunnel?.activated == true
        val allowRoaming = core.config.getInt("tunnel", "an_multipath_roaming", 0) != 0
        handler.post { apply(active, value, mode, tunnelInUse, allowRoaming) }
    }

    // Core teardown: drop the network requests and the handles at once.
    fun destroy() {
        handler.post {
            handler.removeCallbacks(releaseRunnable)
            callActive = false
            release("core stopped")
        }
    }

    private fun apply(active: Boolean, value: String, mode: Int, tunnelInUse: Boolean, allowRoaming: Boolean) {
        callActive = active
        if (active) {
            handler.removeCallbacks(releaseRunnable)
            if (!started) evaluate(value, mode, tunnelInUse, allowRoaming)
        } else {
            lastDecision = null
            stopWatchingDefault()
            if (started) {
                handler.removeCallbacks(releaseRunnable)
                handler.postDelayed(releaseRunnable, RELEASE_DELAY_MS)
            }
        }
    }

    private fun defaultIsWifi(): Network? {
        val active = connectivityManager.activeNetwork ?: return null
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return null
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) active else null
    }

    private fun evaluate(value: String, mode: Int, tunnelInUse: Boolean, allowRoaming: Boolean) {
        val wifiDefault = defaultIsWifi()
        val decision = TunnelMultipathPolicy.decide(mode, tunnelInUse, wifiDefault != null)
        // One line per call and decision: the reason multipath did or did not engage
        if (decision != lastDecision) {
            lastDecision = decision
            Log.i(
                "$TAG call: [tunnel] an_multipath=[$value], tunnel in use [$tunnelInUse], default network Wi-Fi [${wifiDefault != null}] -> $decision"
            )
        }
        when (decision) {
            TunnelMultipathPolicy.Decision.START -> start(value, wifiDefault!!, allowRoaming)
            TunnelMultipathPolicy.Decision.WAIT_FOR_WIFI -> watchDefault(value, mode, allowRoaming)
            else -> {}
        }
    }

    /* The call started on mobile data (or without a validated Wi-Fi): watch the default network
     * for the rest of the call and set the second path up once Wi-Fi is the default. */
    private fun watchDefault(value: String, mode: Int, allowRoaming: Boolean) {
        if (defaultCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (defaultCallback !== this || started || !callActive) return
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
                Log.i("$TAG Wi-Fi network $network is now the default network during the call")
                stopWatchingDefault()
                start(value, network, allowRoaming)
            }
        }
        try {
            defaultCallback = cb
            connectivityManager.registerDefaultNetworkCallback(cb, handler)
        } catch (e: Exception) {
            defaultCallback = null
            Log.w("$TAG cannot watch the default network ($mode): $e")
        }
    }

    private fun stopWatchingDefault() {
        val cb = defaultCallback ?: return
        defaultCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w("$TAG unregister: $e")
        }
    }

    private fun start(value: String, wifiNetwork: Network, allowRoaming: Boolean) {
        stopWatchingDefault()
        started = true
        wifi = wifiNetwork
        setNetwork(PATH_WIFI, wifiNetwork.networkHandle)
        watchWifi()
        requestCellular(value, allowRoaming)
        Log.i("$TAG multipath $value: Wi-Fi $wifiNetwork is path 0, requesting cellular for path 1")
    }

    private fun requestCellular(value: String, allowRoaming: Boolean) {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            // The decision is made only here, never in onAvailable (getNetworkCapabilities() is racy
            // there): Android calls this right after onAvailable and whenever the capabilities
            // change (a network can start roaming during the call).
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                usable(network, caps)
            }

            private fun usable(network: Network, caps: NetworkCapabilities) {
                if (cellularCallback !== this) return
                val roaming = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
                if (roaming && !allowRoaming) {
                    Log.i("$TAG cellular network $network is roaming, not used: request released")
                    if (network == cellular) {
                        cellular = null
                        setNetwork(PATH_CELLULAR, 0)
                    }
                    dropCellularRequest()
                    return
                }
                if (network == cellular) return
                cellular = network
                Log.i("$TAG cellular network $network available (handle ${network.networkHandle})")
                setNetwork(PATH_CELLULAR, network.networkHandle)
            }

            override fun onLost(network: Network) {
                // A late call on a released request must not drop the cellular path a newer request owns
                if (cellularCallback !== this) return
                if (network == cellular) {
                    Log.i("$TAG cellular network $network lost")
                    cellular = null
                    setNetwork(PATH_CELLULAR, 0)
                }
            }

            override fun onUnavailable() {
                Log.w("$TAG cellular network unavailable")
            }
        }
        try {
            cellularCallback = cb
            connectivityManager.requestNetwork(request, cb, handler)
        } catch (e: Exception) {
            cellularCallback = null
            Log.e("$TAG cannot request the cellular network ($value): $e")
        }
    }

    private fun dropCellularRequest() {
        val cb = cellularCallback ?: return
        cellularCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w("$TAG unregister: $e")
        }
    }

    /* A Wi-Fi network that comes (back) during the call becomes path 0 again: the library
     * attaches it and makes it primary once it is healthy. A lost Wi-Fi network is unpinned
     * (handle 0) so path 0 is not kept bound to a network that is gone; the library carries the
     * call on path 1 meanwhile. */
    private fun watchWifi() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (wifiCallback !== this || network == wifi) return
                Log.i("$TAG Wi-Fi network $network available (handle ${network.networkHandle}), path 0")
                wifi = network
                setNetwork(PATH_WIFI, network.networkHandle)
            }

            override fun onLost(network: Network) {
                if (wifiCallback !== this || network != wifi) return
                Log.i("$TAG Wi-Fi network $network lost: path 0 unpinned")
                wifi = null
                setNetwork(PATH_WIFI, 0)
            }
        }
        try {
            wifiCallback = cb
            connectivityManager.registerNetworkCallback(request, cb, handler)
        } catch (e: Exception) {
            wifiCallback = null
            Log.w("$TAG cannot watch Wi-Fi networks: $e")
        }
    }

    private fun release(why: String) {
        stopWatchingDefault()
        if (!started) return
        started = false
        dropCellularRequest()
        wifiCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                Log.w("$TAG unregister: $e")
            }
        }
        wifiCallback = null
        cellular = null
        wifi = null
        setNetwork(PATH_CELLULAR, 0)
        setNetwork(PATH_WIFI, 0)
        Log.i("$TAG cellular network released ($why)")
    }
}
