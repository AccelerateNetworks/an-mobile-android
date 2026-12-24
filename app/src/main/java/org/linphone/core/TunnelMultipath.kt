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
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var cellular: Network? = null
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

    private fun apply(active: Boolean, mode: String, tunnelInUse: Boolean, allowRoaming: Boolean) {
        if (active) {
            handler.removeCallbacks(releaseRunnable)
            if (callback == null) start(mode, tunnelInUse, allowRoaming)
        } else if (callback != null) {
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
        setNetwork(PATH_WIFI, active.networkHandle)

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val c = connectivityManager.getNetworkCapabilities(network)
                val roaming = c != null && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
                if (roaming && !allowRoaming) {
                    Log.i("$TAG cellular network $network is roaming, not used")
                    return
                }
                cellular = network
                Log.i("$TAG cellular network $network available (handle ${network.networkHandle})")
                setNetwork(PATH_CELLULAR, network.networkHandle)
            }

            override fun onLost(network: Network) {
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
            connectivityManager.requestNetwork(request, cb, handler)
            callback = cb
            Log.i("$TAG multipath $mode: Wi-Fi $active is path 0, requesting cellular for path 1")
        } catch (e: Exception) {
            Log.e("$TAG cannot request the cellular network: $e")
            setNetwork(PATH_WIFI, 0)
        }
    }

    private fun release(why: String) {
        val cb = callback ?: return
        callback = null
        cellular = null
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w("$TAG unregister: $e")
        }
        setNetwork(PATH_CELLULAR, 0)
        setNetwork(PATH_WIFI, 0)
        Log.i("$TAG cellular network released ($why)")
    }
}
