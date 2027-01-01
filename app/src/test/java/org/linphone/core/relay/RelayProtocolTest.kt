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

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test vectors of an-tunnel docs/BLE-RELAY.md section 9 (same values as docs/ble-relay-vectors.json). */
class RelayProtocolTest {
    data class Vector(
        val key: String,
        val nonce: String,
        val host: String,
        val port: Int,
        val deviceId: String,
        val macInput: String,
        val mac: String,
        val m1: String,
        val m2: String,
        val wrongKey: String,
        val wrongKeyMac: String
    )

    private val vectors = listOf(
        Vector(
            "7d1f0c8e4a2b9d3f6e5c1a0b8f7e6d5c4b3a29181706f5e4d3c2b1a09f8e7d6c",
            "000102030405060708090a0b0c0d0e0f",
            "tunnel.example.net",
            443,
            "6f2c1c9e-8a44-4b6e-9d1f-3c2b1a0e9f87",
            "000102030405060708090a0b0c0d0e0f0174756e6e656c2e6578616d706c652e6e657401bb6f2c1c9e8a444b6e9d1f3c2b1a0e9f87",
            "cae5a2e3c740100a9561ff0a943c45fee0a069669e76ba23a7c8f5b287829ad3",
            "414e523101000102030405060708090a0b0c0d0e0f",
            "011274756e6e656c2e6578616d706c652e6e657401bb6f2c1c9e8a444b6e9d1f3c2b1a0e9f87cae5a2e3c740100a9561ff0a943c45fee0a069669e76ba23a7c8f5b287829ad3",
            "7d1f0c8e4a2b9d3f6e5c1a0b8f7e6d5c4b3a29181706f5e4d3c2b1a09f8e7d60",
            "4de7c437424701c88a81a5e17056e90c43438d88daa5813de359348ac02b5466"
        ),
        Vector(
            "lab-relay-key-0123456789abcdef!!",
            "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0",
            "10.77.1.1",
            9443,
            "00000000-0000-0000-0000-000000000000",
            "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f00131302e37372e312e3124e300000000000000000000000000000000",
            "fad6e1ab1e31d87f9a5794976617837f675d2e061fa5ff3da5c18d4db990acb8",
            "414e523101fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0",
            "010931302e37372e312e3124e300000000000000000000000000000000fad6e1ab1e31d87f9a5794976617837f675d2e061fa5ff3da5c18d4db990acb8",
            "lab-relay-key-0123456789abcdef!0",
            "e31c0e7294531b62e80777e81e84f8271eeda928aeed9874799ed04f0927b7dc"
        ),
        Vector(
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ012345",
            "a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5",
            "a",
            1,
            "ffffffff-ffff-4fff-bfff-ffffffffffff",
            "a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a501610001ffffffffffff4fffbfffffffffffffff",
            "dff3b1789e600496865c961ab131453bdba73e69cc41bc010c1c5fa3e45eac53",
            "414e523101a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5",
            "0101610001ffffffffffff4fffbfffffffffffffffdff3b1789e600496865c961ab131453bdba73e69cc41bc010c1c5fa3e45eac53",
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ012340",
            "8e5e301c749bb8b6894c30a65aa3cc2acc02b496e39ead65346ac6536d2ec765"
        )
    )

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun messagesAndMacMatchTheVectors() {
        for (v in vectors) {
            val key = RelayProtocol.keyBytes(v.key)!!
            val id = RelayProtocol.uuidBytes(UUID.fromString(v.deviceId))
            assertEquals(v.m1, hex(RelayProtocol.m1(hex(v.nonce))))
            val mac = RelayProtocol.mac(key, hex(v.nonce), 1, v.host.toByteArray(), v.port, id)
            assertEquals(v.mac, hex(mac))
            assertEquals(v.m2, hex(RelayProtocol.m2(key, hex(v.nonce), v.host, v.port, id)))
            val wrong = RelayProtocol.mac(RelayProtocol.keyBytes(v.wrongKey)!!, hex(v.nonce), 1, v.host.toByteArray(), v.port, id)
            assertEquals(v.wrongKeyMac, hex(wrong))
            // the MAC input as the document spells it
            assertEquals(v.macInput, v.nonce + "01" + hex(v.host.toByteArray()) + "%04x".format(v.port) + hex(id))
        }
    }

    @Test
    fun parsedHelloVerifiesOnlyWithTheRightKey() {
        for (v in vectors) {
            val m2 = hex(v.m2)
            val p = RelayProtocol.parseM2(m2, m2.size) as RelayProtocol.Parse.Complete
            assertEquals(m2.size, p.consumed)
            assertEquals(v.host, p.hello.host)
            assertEquals(v.port, p.hello.port)
            assertEquals(v.deviceId, p.hello.deviceIdText)
            assertTrue(RelayProtocol.verify(RelayProtocol.keyBytes(v.key)!!, hex(v.nonce), p.hello))
            assertFalse(RelayProtocol.verify(RelayProtocol.keyBytes(v.wrongKey)!!, hex(v.nonce), p.hello))
            val otherNonce = hex(v.nonce).also { it[0] = (it[0] + 1).toByte() }
            assertFalse(RelayProtocol.verify(RelayProtocol.keyBytes(v.key)!!, otherNonce, p.hello))
        }
    }

    @Test
    fun helloInPiecesParsesLikeInOne() {
        val m2 = hex(vectors[0].m2)
        val buf = ByteArray(m2.size + 10)
        var len = 0
        for (piece in listOf(1, 7, m2.size - 8)) { // SDUs of 1, 7 and the remaining 62 bytes
            System.arraycopy(m2, len, buf, len, piece)
            len += piece
            val p = RelayProtocol.parseM2(buf, len)
            if (len < m2.size) {
                assertEquals(RelayProtocol.Parse.Incomplete, p)
            } else {
                assertTrue(p is RelayProtocol.Parse.Complete)
            }
        }
        // each byte alone
        for (i in 1 until m2.size) assertEquals(RelayProtocol.Parse.Incomplete, RelayProtocol.parseM2(m2, i))
    }

    @Test
    fun malformedHellos() {
        assertTrue(RelayProtocol.parseM2(byteArrayOf(1, 0), 2) is RelayProtocol.Parse.Malformed) // host_len 0
        assertTrue(RelayProtocol.parseM2(byteArrayOf(2, 5), 2) is RelayProtocol.Parse.Malformed) // version 2
        val m2 = hex(vectors[0].m2)
        m2[3] = ' '.code.toByte()
        assertTrue(RelayProtocol.parseM2(m2, m2.size) is RelayProtocol.Parse.Malformed)
    }

    @Test
    fun keyIsTrimmedAndMustBeLongEnough() {
        assertArrayEquals("0123456789abcdef".toByteArray(), RelayProtocol.keyBytes("  0123456789abcdef\n"))
        assertNull(RelayProtocol.keyBytes("0123456789abcde"))
        assertNull(RelayProtocol.keyBytes(null))
        assertNull(RelayProtocol.keyBytes("   "))
    }

    @Test
    fun psmIsTwoBytesLittleEndian() {
        assertArrayEquals(byteArrayOf(0x85.toByte(), 0x00), RelayProtocol.psmValue(0x85))
        assertArrayEquals(byteArrayOf(0x34, 0x12), RelayProtocol.psmValue(0x1234))
    }

    @Test
    fun allowlist() {
        val a =
            RelayAllowlist(listOf(RelayTarget("Tunnel.Example.net", 443), RelayTarget("", 443), RelayTarget("x", 0)))
        assertTrue(a.allows("tunnel.example.net", 443))
        assertTrue(a.allows("TUNNEL.EXAMPLE.NET", 443))
        assertTrue(a.allows("tunnel.example.net.", 443))
        assertFalse(a.allows("tunnel.example.net", 444))
        assertFalse(a.allows("tunnel.example.net.evil", 443))
        assertFalse(a.allows("10.0.0.1", 443))
        assertFalse(a.allows("x", 0))
        assertTrue(RelayAllowlist(emptyList()).isEmpty)
    }

    @Test
    fun cellularPolicyAcceptsCellularOnly() {
        assertTrue(CellularPolicy.usable(setOf(Transport.CELLULAR)))
        assertFalse(CellularPolicy.usable(setOf(Transport.WIFI)))
        assertFalse(CellularPolicy.usable(setOf(Transport.CELLULAR, Transport.WIFI)))
        assertFalse(CellularPolicy.usable(setOf(Transport.CELLULAR, Transport.VPN)))
        assertFalse(CellularPolicy.usable(emptySet()))
    }
}
