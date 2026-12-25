/*
 * an-tunnel multipath: keep calls up with mobile data while on Wi-Fi.
 *
 * When [tunnel] an_multipath is standby or duplicate, the tunnel is in use and the phone is on
 * Wi-Fi, a call start (incoming ringing or outgoing init) requests the cellular network next to
 * Wi-Fi and hands both network handles to the tunnel library (path 0 = Wi-Fi, path 1 =
 * cellular). The cellular network is released 10 s after the last call. Roaming cellular is not
 * used unless [tunnel] an_multipath_roaming=1.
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

        fun setNetwork(path: Int, handle: Long): Boolean {
            val ok = nativeLoaded && nativeSetNetwork(path, handle)
            Log.i("$TAG path $path -> network handle $handle: ${if (ok) "passed to the tunnel library" else "NOT passed (no shim or symbol)"}")
            return ok
        }
    }

    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var started = false // a call set multipath up; cleared by release()
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var cellular: Network? = null
    private var wifi: Network? = null
    private val releaseRunnable = Runnable { release("10 s after the last call") }

    // Reads the core on the core thread, then works on the main thread only.
    @WorkerThread
    fun onCallStateChanged(core: Core) {
        val active = core.calls.any {
            it.state != Call.State.End && it.state != Call.State.Released && it.state != Call.State.Error
        }
        val mode = core.config.getString("tunnel", "an_multipath", "off") ?: "off"
        val tunnelInUse = core.tunnel?.activated == true
        val allowRoaming = core.config.getInt("tunnel", "an_multipath_roaming", 0) != 0
        handler.post { apply(active, mode, tunnelInUse, allowRoaming) }
    }

    // Core teardown: drop the network requests and the handles at once.
    fun destroy() {
        handler.post {
            handler.removeCallbacks(releaseRunnable)
            release("core stopped")
        }
    }

    private fun apply(active: Boolean, mode: String, tunnelInUse: Boolean, allowRoaming: Boolean) {
        if (active) {
            handler.removeCallbacks(releaseRunnable)
            if (!started) start(mode, tunnelInUse, allowRoaming)
        } else if (started) {
            handler.removeCallbacks(releaseRunnable)
            handler.postDelayed(releaseRunnable, RELEASE_DELAY_MS)
        }
    }

    private fun start(mode: String, tunnelInUse: Boolean, allowRoaming: Boolean) {
        if (mode != "standby" && mode != "duplicate" && mode != "1" && mode != "2") return
        if (!tunnelInUse) {
            Log.i("$TAG multipath is $mode but the tunnel is not in use, no second path")
            return
        }
        val active = connectivityManager.activeNetwork
        val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
        if (active == null || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            Log.i("$TAG multipath is $mode but the phone is not on Wi-Fi, no second path")
            return
        }
        started = true
        wifi = active
        setNetwork(PATH_WIFI, active.networkHandle)
        watchWifi()
        requestCellular(mode, allowRoaming)
        Log.i("$TAG multipath $mode: Wi-Fi $active is path 0, requesting cellular for path 1")
    }

    private fun requestCellular(mode: String, allowRoaming: Boolean) {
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
            Log.e("$TAG cannot request the cellular network ($mode): $e")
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
