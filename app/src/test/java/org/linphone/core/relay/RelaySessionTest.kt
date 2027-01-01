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

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The phone side of a relay channel against a fake computer (a loopback socket standing in for the L2CAP channel),
 * a fake tunnel server (echo on loopback) and fake networks: proves the status codes, the cellular-only rule and
 * that no cellular request is held outside a channel.
 */
class RelaySessionTest {
    private val key = "lab-relay-key-0123456789abcdef!!"
    private val deviceA = ByteArray(16) { 0x11 }
    private val deviceB = ByteArray(16) { 0x22 }
    private lateinit var echo: ServerSocket
    private val logs = Collections.synchronizedList(ArrayList<String>())

    /** What the fake ConnectivityManager offers for a cellular request. */
    private inner class FakeSource(var offer: Set<Transport>?, val failingResolves: Int = 0) : NetworkSource {
        val requests = AtomicInteger()
        val active = AtomicInteger()
        val binds = AtomicInteger()
        var callback: NetworkSource.Callback? = null
        val net = handle()

        fun handle() = object : NetHandle {
            override fun bindSocket(socket: Socket) {
                binds.incrementAndGet()
            }

            override fun resolve(host: String): List<InetAddress> {
                if (requests.get() <= failingResolves) throw java.net.UnknownHostException("No address associated with hostname")
                return listOf(InetAddress.getLoopbackAddress())
            }
        }

        override fun requestCellular(callback: NetworkSource.Callback, timeoutMs: Long): Any {
            requests.incrementAndGet()
            active.incrementAndGet()
            this.callback = callback
            val o = offer
            if (o != null) Thread { callback.onAvailable(net, o) }.start()
            return this
        }

        override fun release(token: Any) {
            active.decrementAndGet()
        }
    }

    private class LoopChannel(val socket: Socket, override val name: String) : RelayChannel {
        override val input: InputStream = socket.getInputStream()
        override val output: OutputStream = socket.getOutputStream()
        override val maxWrite = 23 // smallest LE MTU: forces splitting

        override fun close() = socket.close()
    }

    private class Computer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output: OutputStream = socket.getOutputStream()

        fun nonce(): ByteArray {
            val m1 = ByteArray(21)
            input.readFully(m1)
            assertArrayEquals("ANR1".toByteArray(), m1.copyOfRange(0, 4))
            assertEquals(1, m1[4].toInt())
            return m1.copyOfRange(5, 21)
        }

        fun status(): Int = input.read()
    }

    private var sockets = AtomicInteger()
    private val registry = RelayRegistry()

    @Before fun setUp() {
        echo = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        Thread {
            while (!echo.isClosed) {
                val s = try {
                    echo.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    try {
                        val b = ByteArray(1024)
                        while (true) {
                            val n = s.getInputStream().read(b)
                            if (n < 0) break
                            s.getOutputStream().write(b, 0, n)
                        }
                    } catch (_: Exception) {
                    }
                    s.close()
                }.start()
            }
        }.start()
    }

    @After fun tearDown() {
        echo.close()
    }

    private class Run(val session: RelaySession, val thread: Thread, val computer: Computer) {
        @Volatile var result = -2
    }

    private fun start(
        source: FakeSource,
        allow: List<RelayTarget> = listOf(RelayTarget("tunnel.example.net", echo.localPort)),
        cellularTimeoutMs: Long = 500,
        helloTimeoutMs: Long = 2000
    ): Run {
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val computerSide = Socket(InetAddress.getLoopbackAddress(), listener.localPort)
        val phoneSide = listener.accept()
        listener.close()
        val provider = CellularOnlyProvider(source, socketFactory = {
            sockets.incrementAndGet()
            Socket()
        }, log = { logs += it })
        val cfg = RelayConfig(RelayProtocol.keyBytes(key)!!, RelayAllowlist(allow))
        val session = RelaySession(
            LoopChannel(phoneSide, "test"),
            { cfg },
            provider,
            registry,
            { logs += it },
            helloTimeoutMs = helloTimeoutMs,
            cellularTimeoutMs = cellularTimeoutMs
        )
        lateinit var run: Run
        val t = Thread { run.result = session.run() }
        run = Run(session, t, Computer(computerSide))
        t.start()
        return run
    }

    private fun hello(c: Computer, host: String = "tunnel.example.net", port: Int = echo.localPort, k: String = key, device: ByteArray = deviceA) {
        val nonce = c.nonce()
        c.output.write(RelayProtocol.m2(RelayProtocol.keyBytes(k)!!, nonce, host, port, device))
        c.output.flush()
    }

    @Test
    fun cellularRelaysBothWays() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        hello(r.computer)
        assertEquals(0, r.computer.status())
        val payload = ByteArray(3000) { (it * 7).toByte() }
        r.computer.output.write(payload)
        r.computer.output.flush()
        val back = ByteArray(payload.size)
        r.computer.input.readFully(back)
        assertArrayEquals(payload, back)
        assertEquals(1, sockets.get())
        assertEquals(1, src.binds.get()) // bound to the cellular network before connecting
        r.computer.socket.close()
        r.thread.join(3000)
        assertEquals(0, r.result)
        assertEquals("cellular request released", 0, src.active.get())
        assertFalse(registry.busy)
    }

    @Test
    fun wifiOnlyAnswersNoCellularAndNeverOpensASocket() {
        val src = FakeSource(setOf(Transport.WIFI))
        val r = start(src)
        hello(r.computer)
        assertEquals(3, r.computer.status())
        assertEquals(-1, r.computer.input.read()) // closed
        r.thread.join(3000)
        assertEquals(0, sockets.get())
        assertEquals(0, src.binds.get())
        assertEquals(0, src.active.get())
        assertTrue(logs.any { it.contains("not cellular") })
    }

    @Test
    fun cellularPlusWifiTransportsAreRefusedToo() {
        val src = FakeSource(setOf(Transport.CELLULAR, Transport.WIFI))
        val r = start(src)
        hello(r.computer)
        assertEquals(3, r.computer.status())
        r.thread.join(3000)
        assertEquals(0, sockets.get())
    }

    @Test
    fun noNetworkAtAllAnswersNoCellular() {
        val src = FakeSource(null)
        val r = start(src)
        hello(r.computer)
        assertEquals(3, r.computer.status())
        r.thread.join(3000)
        assertEquals(0, src.active.get())
        assertEquals(0, sockets.get())
    }

    @Test
    fun badAuthMakesNoNetworkRequest() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        hello(r.computer, k = "lab-relay-key-0123456789abcdef!0")
        assertEquals(1, r.computer.status())
        r.thread.join(3000)
        assertEquals(0, src.requests.get())
    }

    @Test
    fun hostNotAllowed() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        hello(r.computer, host = "tunnel.example.net.evil")
        assertEquals(2, r.computer.status())
        r.thread.join(3000)
        val r2 = start(src)
        hello(r2.computer, port = echo.localPort + 1)
        assertEquals(2, r2.computer.status())
        r2.thread.join(3000)
        assertEquals(0, src.requests.get())
    }

    @Test
    fun malformedHelloAnswersInternalError() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        r.computer.nonce()
        r.computer.output.write(byteArrayOf(1, 0))
        r.computer.output.flush()
        assertEquals(5, r.computer.status())
        r.thread.join(3000)
    }

    @Test
    fun incompleteHelloTimesOutWithoutStatus() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src, helloTimeoutMs = 300)
        r.computer.nonce()
        r.computer.output.write(byteArrayOf(1, 18, 't'.code.toByte()))
        r.computer.output.flush()
        assertEquals(-1, r.computer.status()) // closed, nothing sent
        r.thread.join(3000)
        assertEquals(-1, r.result)
    }

    @Test
    fun anotherComputerIsBusyTheSameOneReplacesItsOldChannel() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val first = start(src)
        hello(first.computer, device = deviceA)
        assertEquals(0, first.computer.status())
        val other = start(src)
        hello(other.computer, device = deviceB)
        assertEquals(4, other.computer.status())
        other.thread.join(3000)
        val again = start(src)
        hello(again.computer, device = deviceA)
        assertEquals(0, again.computer.status())
        assertEquals(-1, first.computer.input.read()) // the stale channel was closed
        first.thread.join(3000)
        again.computer.socket.close()
        again.thread.join(3000)
        assertEquals(0, src.active.get())
        assertFalse(registry.busy)
    }

    @Test
    fun cellularLostMidStreamClosesTheChannel() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        hello(r.computer)
        assertEquals(0, r.computer.status())
        src.callback!!.onLost(src.net)
        assertEquals(-1, r.computer.input.read())
        r.thread.join(3000)
        assertEquals(0, src.active.get())
    }

    @Test
    fun networkThatStopsBeingCellularOnlyCountsAsLost() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        val r = start(src)
        hello(r.computer)
        assertEquals(0, r.computer.status())
        src.callback!!.onTransportsChanged(src.net, setOf(Transport.WIFI))
        assertEquals(-1, r.computer.input.read())
        r.thread.join(3000)
    }

    @Test
    fun aDyingCellularNetworkGetsOneRetryOnAFreshRequest() {
        val src = FakeSource(setOf(Transport.CELLULAR), failingResolves = 1)
        val r = start(src)
        hello(r.computer)
        assertEquals(0, r.computer.status())
        assertEquals(2, src.requests.get())
        r.computer.socket.close()
        r.thread.join(3000)
        assertEquals(0, src.active.get())
        assertTrue(logs.any { it.contains("trying again") })
    }

    @Test
    fun onlyOneRetry() {
        val src = FakeSource(setOf(Transport.CELLULAR), failingResolves = 5)
        val r = start(src)
        hello(r.computer)
        assertEquals(5, r.computer.status())
        r.thread.join(3000)
        assertEquals(2, src.requests.get())
        assertEquals(0, src.active.get())
        assertEquals(0, sockets.get())
    }

    @Test
    fun noRequestIsHeldWhileIdle() {
        val src = FakeSource(setOf(Transport.CELLULAR))
        CellularOnlyProvider(src)
        assertEquals(0, src.requests.get())
    }
}
