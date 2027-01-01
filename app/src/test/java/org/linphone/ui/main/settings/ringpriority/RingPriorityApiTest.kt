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
package org.linphone.ui.main.settings.ringpriority

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The API client against a local HTTP server that answers like the PBX, faults included. */
class RingPriorityApiTest {
    private val token = "ab".repeat(32)
    private lateinit var server: ServerSocket
    private val seen = ArrayList<String>()

    // what the next request gets: status and body
    @Volatile private var status = 200

    @Volatile private var body = ""

    @Volatile private var delayMs = 0L

    private val state = """{"ring_first":"device:22222222-2222-4222-8222-222222222222","others_after":10,
        "devices":[{"id":"11111111-1111-4111-8111-111111111111","class":"phone","name":"Pixel 8","this_device":true,"online":true},
        {"id":"22222222-2222-4222-8222-222222222222","class":"computer","name":"Sam's MacBook","this_device":false,"online":true},
        {"id":"","class":"phone","name":"broken","this_device":false,"online":true},
        {"id":"99999999-9999-4999-8999-999999999999","class":"fax","name":"Fax","this_device":false,"online":true}]}"""

    @Before
    fun start() {
        // a minimal HTTP/1.1 server (the JDK one is not on the unit test classpath): one request per connection
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread { answer(socket) }.start()
            }
        }.start()
    }

    private fun answer(socket: Socket) {
        socket.use { sock ->
            val input = sock.getInputStream().buffered()

            fun line(): String {
                val b = StringBuilder()
                while (true) {
                    val c = input.read()
                    if (c < 0 || c == '\n'.code) break
                    if (c != '\r'.code) b.append(c.toChar())
                }
                return b.toString()
            }
            val request = line().split(" ")
            val headers = HashMap<String, String>()
            while (true) {
                val h = line()
                if (h.isEmpty()) break
                headers[h.substringBefore(':').trim().lowercase()] = h.substringAfter(':').trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val sent = ByteArray(length).also { var n = 0; while (n < length) n += input.read(it, n, length - n) }
                .toString(Charsets.UTF_8)
            synchronized(seen) {
                seen.add(
                    "${request[0]} ${request[1]} auth=${headers["authorization"] == "Bearer $token"} " +
                        "accept=${headers["accept"]} type=${headers["content-type"]} body=$sent"
                )
            }
            if (delayMs > 0) Thread.sleep(delayMs)
            val out = if (status == 204) ByteArray(0) else body.toByteArray()
            val head = "HTTP/1.1 $status X\r\nContent-Length: ${out.size}\r\nContent-Type: application/json\r\n" +
                "Connection: close\r\n\r\n"
            try {
                sock.getOutputStream().apply {
                    write(head.toByteArray())
                    write(out)
                    flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun url(query: String = "") = "http://127.0.0.1:${server.localPort}/app/an_ring_priority/api.php$query"

    private fun client(query: String = "", timeoutMs: Int = 15000) =
        checkNotNull(RingPriorityApi.from(url(query), token, allowLocalHttp = true, timeoutMs = timeoutMs))

    private fun expectCode(code: Int, block: () -> Unit) {
        try {
            block()
            fail("expected an error $code")
        } catch (e: RingPriorityApi.ApiException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun offWithoutUrlOrToken() {
        assertNull(RingPriorityApi.from("", token, true))
        assertNull(RingPriorityApi.from(url(), "", true))
        assertNull(RingPriorityApi.from(url(), "xyz", true))
        assertNull(RingPriorityApi.from(null, null, true))
        // plain http only to a local mock, and only when allowed (debug builds)
        assertNull(RingPriorityApi.from(url(), token, false))
        assertNull(RingPriorityApi.from("http://pbx.example.com/app/an_ring_priority/api.php", token, true))
        assertNull(RingPriorityApi.from("ftp://pbx.example.com/x", token, true))
        assertNotNull(RingPriorityApi.from("https://pbx.example.com/app/an_ring_priority/api.php", token, false))
        assertNotNull(RingPriorityApi.from(" https://pbx.example.com/a?x=1 ", " $token ", false))
    }

    @Test
    fun getReadsStateAndSkipsUnusableDevices() {
        body = state
        val s = client().get()
        assertEquals("device:22222222-2222-4222-8222-222222222222", s.ringFirst)
        assertEquals(10, s.othersAfter)
        assertEquals(listOf("Pixel 8", "Sam's MacBook"), s.devices.map { it.name })
        assertTrue(s.devices[0].thisDevice)
        val line = seen.single()
        assertTrue(line, line.startsWith("GET /app/an_ring_priority/api.php auth=true accept=application/json"))
    }

    @Test
    fun putSendsOnlyTheTwoValues() {
        body = state.replace("\"others_after\":10", "\"others_after\":\"never\"")
        val s = client().put("device:22222222-2222-4222-8222-222222222222", RingPriority.NEVER)
        assertEquals(RingPriority.NEVER, s.othersAfter)
        val line = seen.single()
        assertTrue(line, line.startsWith("PUT /app/an_ring_priority/api.php auth=true"))
        assertTrue(line, line.contains("type=application/json"))
        val sent = JSONObject(line.substringAfter("body="))
        assertEquals(setOf("ring_first", "others_after"), sent.keys().asSequence().toSet())
        assertEquals("never", sent.get("others_after"))

        seen.clear()
        body = state
        client().put("phone", 5)
        assertEquals(5, JSONObject(seen.single().substringAfter("body=")).get("others_after"))
    }

    @Test
    fun valuesOutsideTheListAreNeverSent() {
        val c = client()
        for (bad in listOf<Pair<String, Any>>("laptop" to 5, "all" to 30, "all" to 0, "all" to "5")) {
            try {
                c.put(bad.first, bad.second)
                fail("sent $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, seen.size)
    }

    @Test
    fun errorsCarryTheStatus() {
        for (code in listOf(400, 401, 403, 429, 500, 503)) {
            status = code
            body = """{"error":"x"}"""
            expectCode(code) { client().get() }
            expectCode(code) { client().put("all", 5) }
        }
    }

    @Test
    fun answersOutsideTheListAreRefused() {
        for (bad in listOf(
            "{not json",
            """{"ring_first":"laptop","others_after":5,"devices":[]}""",
            """{"ring_first":"all","others_after":30,"devices":[]}""",
            """{"ring_first":"all","others_after":"5","devices":[]}""",
            """{"ring_first":"all","others_after":5.5,"devices":[]}""",
            """{"ring_first":"all","devices":[]}""",
            "[]"
        )) {
            body = bad
            expectCode(0) { client().get() }
        }
        // no devices list at all is fine: nothing registered
        body = """{"ring_first":"all","others_after":20}"""
        assertEquals(0, client().get().devices.size)
    }

    @Test
    fun slowServerTimesOut() {
        body = state
        delayMs = 1500
        try {
            client(timeoutMs = 300).get()
            fail("expected a timeout")
        } catch (_: SocketTimeoutException) {
        }
    }

    @Test
    fun nameGoesToTheSameUrlWithActionName() {
        status = 204
        client("?d=1").putName("ABCDEF01-2345-4678-9abc-def012345678", "  Alex's   Pixel ")
        val line = seen.single()
        assertTrue(line, line.startsWith("PUT /app/an_ring_priority/api.php?d=1&action=name auth=true"))
        val sent = JSONObject(line.substringAfter("body="))
        assertEquals("abcdef01-2345-4678-9abc-def012345678", sent.getString("id"))
        assertEquals("Alex's Pixel", sent.getString("name"))
        assertEquals(setOf("id", "name"), sent.keys().asSequence().toSet())

        seen.clear()
        client().putName("abcdef01-2345-3678-9abc-def012345678", "Desk")
        assertTrue(seen.single(), seen.single().startsWith("PUT /app/an_ring_priority/api.php?action=name "))

        status = 403
        expectCode(403) { client().putName("abcdef01-2345-4678-9abc-def012345678", "x") }
        status = 409
        expectCode(409) { client().putName("abcdef01-2345-4678-9abc-def012345678", "x") }
        try {
            client().putName("not-a-uuid", "x")
            fail("bad id sent")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun nameMarkerChangesWithIdNameOrUrl() {
        val a = client().nameMarker("abcdef01-2345-4678-9abc-def012345678", "Pixel")
        assertEquals(a, client().nameMarker("ABCDEF01-2345-4678-9ABC-DEF012345678", " Pixel "))
        assertTrue(a != client().nameMarker("abcdef01-2345-4678-9abc-def012345678", "Pixel 9"))
        assertTrue(a != client("?x=2").nameMarker("abcdef01-2345-4678-9abc-def012345678", "Pixel"))
    }
}
