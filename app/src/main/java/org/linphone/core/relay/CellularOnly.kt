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

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Relayed data leaves the phone over its cellular connection only, never Wi-Fi (no override, in any build).
 *
 * [NetworkSource] is the platform (ConnectivityManager on Android, fakes in the tests). A network is used only
 * when its transports say cellular and nothing else; every socket is created here, bound to that network before
 * it connects, and names are resolved on it. The request is made when a relay channel needs it and released
 * when the channel ends, so nothing keeps the cellular radio up while the phone only advertises.
 */
enum class Transport { CELLULAR, WIFI, ETHERNET, VPN, BLUETOOTH, OTHER }

interface NetHandle {
    fun bindSocket(socket: Socket)

    fun resolve(host: String): List<InetAddress>
}

interface NetworkSource {
    interface Callback {
        fun onAvailable(net: NetHandle, transports: Set<Transport>)

        fun onTransportsChanged(net: NetHandle, transports: Set<Transport>)

        fun onLost(net: NetHandle)

        fun onUnavailable()
    }

    /** Asks for a cellular network with internet; returns a token for [release]. */
    fun requestCellular(callback: Callback, timeoutMs: Long): Any

    fun release(token: Any)
}

object CellularPolicy {
    /** The only networks relayed data may use. */
    fun usable(transports: Set<Transport>): Boolean = transports == setOf(Transport.CELLULAR)
}

class CellularLease internal constructor(
    private val source: NetworkSource,
    private val token: Any,
    private val net: NetHandle,
    private val socketFactory: () -> Socket,
    private val state: CellularOnlyProvider.State
) : Closeable {
    val lost: Boolean get() = state.lost

    fun onLost(action: () -> Unit) {
        state.setOnLost(action)
    }

    fun resolve(host: String): List<InetAddress> {
        check(!state.lost) { "cellular network lost" }
        return net.resolve(host)
    }

    /** A TCP socket on the cellular network, connected to [address]. */
    fun connect(address: InetSocketAddress, timeoutMs: Int): Socket {
        check(!state.lost) { "cellular network lost" }
        val s = socketFactory()
        try {
            net.bindSocket(s)
            s.tcpNoDelay = true
            s.connect(address, timeoutMs)
        } catch (e: Exception) {
            try {
                s.close()
            } catch (_: Exception) {
            }
            throw e
        }
        return s
    }

    override fun close() {
        if (state.release()) source.release(token)
    }
}

class CellularOnlyProvider(
    private val source: NetworkSource,
    private val socketFactory: () -> Socket = { Socket() },
    private val log: (String) -> Unit = {}
) {
    class State {
        @Volatile var lost = false
        private var released = false
        private var onLost: (() -> Unit)? = null

        @Synchronized fun setOnLost(action: () -> Unit) {
            if (lost) action() else onLost = action
        }

        @Synchronized fun markLost() {
            if (lost) return
            lost = true
            onLost?.invoke()
            onLost = null
        }

        @Synchronized fun release(): Boolean {
            if (released) return false
            released = true
            return true
        }
    }

    /** Waits up to [timeoutMs] for a cellular-only network; null (and nothing held) if there is none. */
    fun acquire(timeoutMs: Long): CellularLease? {
        val ready = CountDownLatch(1)
        val state = State()
        var chosen: NetHandle? = null
        val lock = Any()
        val cb = object : NetworkSource.Callback {
            override fun onAvailable(net: NetHandle, transports: Set<Transport>) {
                synchronized(lock) {
                    if (chosen != null) return
                    if (!CellularPolicy.usable(transports)) {
                        log("network with transports $transports offered for the relay, not cellular: ignored")
                        return
                    }
                    chosen = net
                }
                ready.countDown()
            }

            override fun onTransportsChanged(net: NetHandle, transports: Set<Transport>) {
                val mine = synchronized(lock) { chosen === net }
                if (mine && !CellularPolicy.usable(transports)) {
                    log("relay network is no longer cellular only ($transports): treated as lost")
                    state.markLost()
                }
            }

            override fun onLost(net: NetHandle) {
                val mine = synchronized(lock) { chosen === net }
                if (mine) state.markLost()
            }

            override fun onUnavailable() {
                ready.countDown()
            }
        }
        val token = source.requestCellular(cb, timeoutMs)
        val ok = ready.await(timeoutMs, TimeUnit.MILLISECONDS)
        val net = synchronized(lock) { chosen }
        if (!ok || net == null || state.lost) {
            source.release(token)
            state.release()
            return null
        }
        return CellularLease(source, token, net, socketFactory, state)
    }
}
