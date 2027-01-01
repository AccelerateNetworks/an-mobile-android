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
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One accepted L2CAP channel (Android BluetoothSocket, or a fake in the tests). */
interface RelayChannel : Closeable {
    val input: InputStream
    val output: OutputStream

    /** Largest write the channel takes at once (the peer's receive MTU). */
    val maxWrite: Int
    val name: String
}

/** The key and the allowed tunnel servers, read from this phone's own configuration. */
data class RelayConfig(val key: ByteArray, val allowlist: RelayAllowlist)

/** One relayed channel at a time; the same computer replaces its own stale channel. */
class RelayRegistry {
    private var active: RelaySession? = null

    val busy: Boolean @Synchronized get() = active != null

    /** true = claimed (an older channel of the same computer is closed); false = another computer is relaying (status 4). */
    fun claim(session: RelaySession, deviceId: ByteArray): Boolean {
        val old: RelaySession?
        synchronized(this) {
            old = active
            if (old != null && !old.deviceId.contentEquals(deviceId)) return false
            active = session
        }
        old?.abort("replaced by a new channel of the same computer")
        return true
    }

    @Synchronized fun release(session: RelaySession) {
        if (active === session) active = null
    }
}

class RelaySession(
    private val channel: RelayChannel,
    private val config: () -> RelayConfig?,
    private val cellular: CellularOnlyProvider,
    private val registry: RelayRegistry,
    private val log: (String) -> Unit,
    private val random: SecureRandom = SecureRandom(),
    private val helloTimeoutMs: Long = HELLO_TIMEOUT_MS,
    private val cellularTimeoutMs: Long = CELLULAR_TIMEOUT_MS,
    private val connectBudgetMs: Long = CONNECT_BUDGET_MS,
    private val responseBudgetMs: Long = RESPONSE_BUDGET_MS,
    /** Called once when the stream phase starts (status 0), and once when the session ends. */
    private val onStreaming: (Boolean) -> Unit = {}
) {
    companion object {
        const val HELLO_TIMEOUT_MS = 5000L
        const val CELLULAR_TIMEOUT_MS = 5000L
        const val CONNECT_BUDGET_MS = 7000L

        // the status goes out at most this long after the hello (BLE-RELAY.md section 4)
        const val RESPONSE_BUDGET_MS = 12000L
        const val RETRY_MIN_LEFT_MS = 3000L
        const val RETRY_PAUSE_MS = 500L
        const val LINGER_MS = 1000L
        private const val BUF = 4096
    }

    var deviceId: ByteArray = ByteArray(0)
        private set

    /** The status sent, or -1 if the channel closed before one was due. */
    @Volatile var status = -1
        private set
    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()

    private val closed = AtomicBoolean(false)

    @Volatile private var tcp: Socket? = null

    @Volatile private var lease: CellularLease? = null

    @Volatile private var streaming = false

    fun abort(why: String) {
        if (closed.compareAndSet(false, true)) {
            log("${channel.name}: closing ($why)")
            closeQuietly(channel)
            closeQuietly(tcp)
        }
    }

    /** Runs the whole channel on the calling thread; returns the status sent (or -1). */
    fun run(): Int {
        var claimed = false
        try {
            claimed = handshakeAndConnect()
            if (status == RelayProtocol.STATUS_OK) {
                pump()
            } else if (status > 0) {
                lingerAfterRefusal()
            }
        } catch (e: Exception) {
            if (!closed.get()) log("${channel.name}: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            abort(if (status == RelayProtocol.STATUS_OK) "stream ended" else "handshake over")
            closeQuietly(lease)
            lease = null
            if (claimed) registry.release(this)
            if (streaming) onStreaming(false)
            log("${channel.name}: done, status $status, up ${bytesUp.get()} B, down ${bytesDown.get()} B")
        }
        return status
    }

    private fun send(s: Int) {
        status = s
        channel.output.write(byteArrayOf(s.toByte()))
        channel.output.flush()
        if (s != RelayProtocol.STATUS_OK) log("${channel.name}: status $s")
    }

    /** true if the registry slot was claimed (to be released at the end). */
    private fun handshakeAndConnect(): Boolean {
        val nonce = ByteArray(RelayProtocol.NONCE_LEN).also { random.nextBytes(it) }
        channel.output.write(RelayProtocol.m1(nonce))
        channel.output.flush()

        // M2, in any number of pieces, within the timeout (the watchdog closes the channel)
        val watchdog = Thread {
            try {
                Thread.sleep(helloTimeoutMs)
                if (status < 0) abort("no complete hello within ${helloTimeoutMs}ms")
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            start()
        }
        val buf = ByteArray(RelayProtocol.M2_FIXED_LEN + 255)
        var len = 0
        var parsed: RelayProtocol.Parse = RelayProtocol.Parse.Incomplete
        try {
            while (parsed is RelayProtocol.Parse.Incomplete) {
                if (len == buf.size) break
                val n = channel.input.read(buf, len, buf.size - len)
                if (n < 0) {
                    log("${channel.name}: closed before a complete hello")
                    return false
                }
                len += n
                parsed = RelayProtocol.parseM2(buf, len)
            }
        } finally {
            watchdog.interrupt()
        }
        val helloAt = System.currentTimeMillis()
        val hello = when (val p = parsed) {
            is RelayProtocol.Parse.Complete -> p.hello
            is RelayProtocol.Parse.Malformed -> {
                log("${channel.name}: malformed hello (${p.why})")
                send(RelayProtocol.STATUS_INTERNAL_ERROR)
                return false
            }
            else -> {
                send(RelayProtocol.STATUS_INTERNAL_ERROR)
                return false
            }
        }
        // Bytes after M2 are not allowed before status 0: the computer waits for it
        val cfg = config()
        if (cfg == null) {
            log("${channel.name}: no relay key or tunnel configuration")
            send(RelayProtocol.STATUS_INTERNAL_ERROR)
            return false
        }
        if (!RelayProtocol.verify(cfg.key, nonce, hello)) {
            send(RelayProtocol.STATUS_BAD_AUTH)
            return false
        }
        deviceId = hello.deviceId
        log("${channel.name}: computer ${hello.deviceIdText} asks for ${hello.host}:${hello.port}")
        if (!cfg.allowlist.allows(hello.host, hello.port)) {
            log("${channel.name}: ${hello.host}:${hello.port} is not one of this phone's tunnel servers (${cfg.allowlist})")
            send(RelayProtocol.STATUS_HOST_NOT_ALLOWED)
            return false
        }
        if (!registry.claim(this, hello.deviceId)) {
            send(RelayProtocol.STATUS_BUSY)
            return false
        }
        if (closed.get()) return true

        // Status within RESPONSE_BUDGET_MS of the hello. A cellular network that is being torn down when the request
        // matches it (seen after the phone sat idle: DNS fails, then Android brings up a new one) gets one retry on a
        // fresh request while at least RETRY_MIN_LEFT_MS of the budget is left.
        val deadline = helloAt + responseBudgetMs
        var attempt = 0
        var l: CellularLease
        while (true) {
            val wait = minOf(cellularTimeoutMs, deadline - System.currentTimeMillis())
            val got = if (wait > 0) cellular.acquire(wait) else null
            if (got == null) {
                log("${channel.name}: no cellular network within ${wait.coerceAtLeast(0)}ms")
                send(RelayProtocol.STATUS_NO_CELLULAR)
                return true
            }
            l = got
            lease = l
            l.onLost {
                if (streaming) abort("cellular network lost") else closeQuietly(tcp)
            }
            val started = System.currentTimeMillis()
            try {
                val addrs = l.resolve(hello.host)
                var socket: Socket? = null
                var last: Exception? = null
                for (a in addrs) {
                    val left =
                        minOf(connectBudgetMs - (System.currentTimeMillis() - started), deadline - System.currentTimeMillis())
                    if (left <= 0) break
                    try {
                        socket = l.connect(InetSocketAddress(a, hello.port), left.toInt())
                        break
                    } catch (e: Exception) {
                        last = e
                    }
                }
                if (socket == null) throw last ?: java.io.IOException("no address for ${hello.host}")
                tcp = socket
                break
            } catch (e: Exception) {
                log("${channel.name}: connect to ${hello.host}:${hello.port} over cellular failed: ${e.message}")
                val left = deadline - System.currentTimeMillis()
                if (attempt == 0 && left >= RETRY_MIN_LEFT_MS && !closed.get()) {
                    attempt++
                    closeQuietly(l)
                    lease = null
                    log("${channel.name}: trying again on a new cellular network request (${left}ms left)")
                    try {
                        Thread.sleep(RETRY_PAUSE_MS)
                    } catch (_: InterruptedException) {
                    }
                    continue
                }
                send(if (l.lost) RelayProtocol.STATUS_NO_CELLULAR else RelayProtocol.STATUS_INTERNAL_ERROR)
                return true
            }
        }
        if (l.lost || closed.get()) {
            send(RelayProtocol.STATUS_NO_CELLULAR)
            return true
        }
        streaming = true
        onStreaming(true)
        send(RelayProtocol.STATUS_OK)
        log("${channel.name}: relaying to ${hello.host}:${hello.port} over cellular (local address ${tcp?.localAddress?.hostAddress})")
        return true
    }

    // Closing right after the status byte can lose it on the way (seen with the app in the background): give the
    // computer up to a second to read it and close first
    private fun lingerAfterRefusal() {
        val timer = Thread {
            try {
                Thread.sleep(LINGER_MS)
                abort("status sent, the computer did not close")
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            while (!closed.get() && channel.input.read() >= 0) {
                // the computer sends nothing more; wait for its close
            }
        } catch (_: Exception) {
        } finally {
            timer.interrupt()
        }
    }

    private fun pump() {
        val socket = tcp ?: return
        val up = Thread({
            copy(channel.input, socket.getOutputStream(), Int.MAX_VALUE, bytesUp)
            abort("computer closed")
        }, "relay-up")
        up.isDaemon = true
        up.start()
        copy(socket.getInputStream(), channel.output, channel.maxWrite.coerceAtLeast(23), bytesDown)
        abort("server closed")
        up.join(2000)
    }

    private fun copy(from: InputStream, to: OutputStream, maxWrite: Int, counter: AtomicLong) {
        val b = ByteArray(BUF)
        try {
            while (!closed.get()) {
                val n = from.read(b)
                if (n < 0) return
                var o = 0
                while (o < n) {
                    val c = minOf(n - o, maxWrite)
                    to.write(b, o, c)
                    o += c
                }
                to.flush()
                counter.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }
}
