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
package org.linphone.core.relay

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.tools.Log

/**
 * "Share my connection with my computer": the computer's backup connection through this phone's cellular data
 * over Bluetooth LE (an-tunnel docs/BLE-RELAY.md). Shown only when the device has a relay key ([app] an_relay_key,
 * from provisioning or a hand-written lab config) on Android 10+. Off by default ([app] an_relay_share).
 */
class RelayController(private val context: Context) {
    companion object {
        private const val TAG = "[Relay]"
        const val SECTION = "app"
        const val KEY = "an_relay_key"
        const val SHARE = "an_relay_share"

        // Lab only: keep the foreground service while sharing is on, not only while a channel is open
        const val KEEP_ALIVE = "an_relay_keep_alive"

        fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        fun available(config: Config): Boolean = supported() && RelayProtocol.keyBytes(config.getString(SECTION, KEY, null)) != null

        fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyArray() // BLUETOOTH and BLUETOOTH_ADMIN are granted at install
        }

        fun hasPermissions(context: Context): Boolean = permissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    @Volatile private var config: RelayConfig? = null
    private var server: BluetoothRelayServer? = null
    private var receiverRegistered = false
    private var keepAlive = false

    @Volatile private var channelsOpen = 0
    private var serviceShown: Boolean? = null // null = not shown, else sharing

    private val cellular = CellularOnlyProvider(
        AndroidNetworkSource(context),
        log = { Log.w("$TAG $it") }
    )

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
            if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                Log.i("$TAG Bluetooth is now ${if (state == BluetoothAdapter.STATE_ON) "on" else "off"}")
                coreContext.postOnCoreThread { core -> update(core, "Bluetooth state") }
            }
        }
    }

    /** Reads the setting, the key and the tunnel servers, and starts or stops sharing to match. */
    @WorkerThread
    fun update(core: Core, reason: String) {
        val cfg = core.config
        val key = RelayProtocol.keyBytes(cfg.getString(SECTION, KEY, null))
        val targets = ArrayList<RelayTarget>()
        core.tunnel?.servers?.forEach { t ->
            t.host?.let { targets += RelayTarget(it, t.port) }
            t.host2?.let { targets += RelayTarget(it, t.port2) }
        }
        val allow = RelayAllowlist(targets)
        config = key?.let { RelayConfig(it, allow) }
        keepAlive = cfg.getInt(SECTION, KEEP_ALIVE, 0) == 1
        val on = cfg.getBool(SECTION, SHARE, false)
        val wanted = supported() && key != null && on && hasPermissions(context)
        if (wanted && !receiverRegistered) {
            ContextCompat.registerReceiver(
                context,
                bluetoothReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        if (!wanted) {
            if (server != null || serviceShown != null) {
                Log.i("$TAG Not sharing ($reason): supported ${supported()}, key ${key != null}, setting $on, permissions ${hasPermissions(context)}")
            }
            server?.stop()
            server = null
            updateService()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val s = server ?: BluetoothRelayServer(
            context,
            { config },
            cellular,
            { open, _ -> onChannels(open) },
            { Log.i("$TAG $it") },
            { Log.w("$TAG $it") }
        ).also { server = it }
        if (!s.running) {
            Log.i("$TAG Sharing on ($reason), tunnel servers allowed: $allow${if (keepAlive) ", keep-alive service (lab)" else ""}")
            s.start()
        }
        updateService()
    }

    @WorkerThread
    fun stop() {
        server?.stop()
        server = null
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(bluetoothReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
        channelsOpen = 0
        updateService()
    }

    // From the relay's own threads
    private fun onChannels(open: Int) {
        channelsOpen = open
        coreContext.postOnCoreThread { _ -> updateService() }
    }

    @WorkerThread
    private fun updateService() {
        val running = server?.running == true
        val want: Boolean? = when {
            running && channelsOpen > 0 -> true
            running && keepAlive -> false
            else -> null
        }
        if (want == serviceShown) return
        if (want == null) {
            RelayService.hide(context)
            serviceShown = null
        } else if (RelayService.show(context, want)) {
            serviceShown = want
        }
    }
}
