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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** ConnectivityManager behind [NetworkSource]: a cellular request made per relay channel. */
class AndroidNetworkSource(context: Context) : NetworkSource {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private class Handle(val network: Network) : NetHandle {
        override fun bindSocket(socket: Socket) = network.bindSocket(socket)

        override fun resolve(host: String): List<InetAddress> = network.getAllByName(host).toList()
    }

    private fun transports(caps: NetworkCapabilities): Set<Transport> {
        val t = HashSet<Transport>()
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) t += Transport.CELLULAR
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) t += Transport.WIFI
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) t += Transport.ETHERNET
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) t += Transport.VPN
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) t += Transport.BLUETOOTH
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_LOWPAN)
        ) {
            t += Transport.OTHER
        }
        return t
    }

    override fun requestCellular(callback: NetworkSource.Callback, timeoutMs: Long): Any {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private val handles = HashMap<Network, Handle>()
            private val announced = HashSet<Network>()

            private fun handle(n: Network) = synchronized(handles) { handles.getOrPut(n) { Handle(n) } }

            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network) ?: return // onCapabilitiesChanged follows
                synchronized(announced) { if (!announced.add(network)) return }
                callback.onAvailable(handle(network), transports(caps))
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val first = synchronized(announced) { announced.add(network) }
                if (first) {
                    callback.onAvailable(handle(network), transports(caps))
                } else {
                    callback.onTransportsChanged(handle(network), transports(caps))
                }
            }

            override fun onLost(network: Network) = callback.onLost(handle(network))

            override fun onUnavailable() = callback.onUnavailable()
        }
        cm.requestNetwork(request, cb, timeoutMs.toInt().coerceAtLeast(1))
        return cb
    }

    override fun release(token: Any) {
        try {
            cm.unregisterNetworkCallback(token as ConnectivityManager.NetworkCallback)
        } catch (_: IllegalArgumentException) {
        }
    }
}

/**
 * The phone side of the relay: advertises the service UUID (nothing else), serves the L2CAP PSM over GATT and
 * accepts insecure L2CAP channels (API 29+). Callers check the Bluetooth permissions first.
 */
@RequiresApi(Build.VERSION_CODES.Q)
@SuppressLint("MissingPermission")
class BluetoothRelayServer(
    private val context: Context,
    private val config: () -> RelayConfig?,
    private val cellular: CellularOnlyProvider,
    private val onChannels: (Int, Boolean) -> Unit, // open channels, any of them relaying
    private val log: (String) -> Unit,
    private val warn: (String) -> Unit
) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val registry = RelayRegistry()
    private val open = AtomicInteger(0)
    private val relaying = AtomicInteger(0)
    private val channelSeq = AtomicInteger(0)

    @Volatile private var serverSocket: BluetoothServerSocket? = null
    private var gatt: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var psmValue = ByteArray(2)
    private val sessions = HashSet<RelaySession>()

    @Volatile var running = false
        private set

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            log("advertising the relay service")
        }

        override fun onStartFailure(errorCode: Int) {
            warn("advertising failed to start, error $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                warn("GATT service not added, status $status")
                return
            }
            startAdvertising()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("computer connected over Bluetooth LE")
                try {
                    gatt?.setPreferredPhy(
                        device,
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED
                    )
                } catch (e: Exception) {
                    log("2M PHY not requested: ${e.message}")
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val g = gatt ?: return
            if (characteristic.uuid != RelayProtocol.PSM_CHARACTERISTIC_UUID) {
                g.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                return
            }
            val v = psmValue
            if (offset > v.size) {
                g.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            g.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v.copyOfRange(offset, v.size))
        }
    }

    /** false if Bluetooth is off or the platform refused something (then everything is undone). */
    @Synchronized fun start(): Boolean {
        if (running) return true
        val adapter = manager.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth is off: not sharing")
            return false
        }
        try {
            val ss = adapter.listenUsingInsecureL2capChannel()
            serverSocket = ss
            psmValue = RelayProtocol.psmValue(ss.psm)
            log("L2CAP server on PSM ${ss.psm}")
            val g = manager.openGattServer(context, gattCallback) ?: throw IllegalStateException("no GATT server")
            gatt = g
            val service = BluetoothGattService(RelayProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(
                BluetoothGattCharacteristic(
                    RelayProtocol.PSM_CHARACTERISTIC_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ
                )
            )
            running = true
            if (!g.addService(service)) throw IllegalStateException("GATT service refused")
            Thread({ acceptLoop(ss) }, "relay-accept").apply {
                isDaemon = true
                start()
            }
            return true
        } catch (e: Exception) {
            warn("can't share: ${e.javaClass.simpleName}: ${e.message}")
            stop()
            return false
        }
    }

    private fun startAdvertising() {
        val adv = manager.adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            warn("this phone can't advertise over Bluetooth LE")
            return
        }
        advertiser = adv
        val builder = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
        // LE General Discoverable flag (the default before Android 14, explicit since): BlueZ ignores advertisers
        // without it while discovering
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) builder.setDiscoverable(true)
        val settings = builder.build()
        // the service UUID only: no name, no TX power, nothing that identifies the user
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(RelayProtocol.SERVICE_UUID))
            .build()
        adv.startAdvertising(settings, data, advertiseCallback)
    }

    @Synchronized fun stop() {
        val wasRunning = running
        running = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        advertiser = null
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        val all = synchronized(sessions) { sessions.toList() }
        all.forEach { it.abort("sharing stopped") }
        if (wasRunning) log("stopped sharing")
    }

    private fun acceptLoop(ss: BluetoothServerSocket) {
        while (running && serverSocket === ss) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (running && serverSocket === ss) warn("L2CAP accept failed: ${e.message}")
                break
            }
            val n = channelSeq.incrementAndGet()
            Thread({ serve(socket, n) }, "relay-$n").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun serve(socket: BluetoothSocket, n: Int) {
        val channel = object : RelayChannel {
            override val input: InputStream = socket.inputStream
            override val output: OutputStream = socket.outputStream
            override val maxWrite: Int = socket.maxTransmitPacketSize.let { if (it > 0) it else 512 }
            override val name = "channel $n"

            override fun close() = socket.close()
        }
        val session = RelaySession(channel, config, cellular, registry, log, onStreaming = { on ->
            onChannels(open.get(), (if (on) relaying.incrementAndGet() else relaying.decrementAndGet()) > 0)
        })
        synchronized(sessions) { sessions += session }
        onChannels(open.incrementAndGet(), relaying.get() > 0)
        log("channel $n opened (send MTU ${channel.maxWrite}, receive MTU ${socket.maxReceivePacketSize})")
        try {
            session.run()
        } finally {
            synchronized(sessions) { sessions -= session }
            onChannels(open.decrementAndGet(), relaying.get() > 0)
        }
    }
}
