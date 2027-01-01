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

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Bluetooth LE relay, protocol v1 (an-tunnel docs/BLE-RELAY.md): the computer's tunnel client reaches the
 * tunnel server through this phone's cellular data. Pure Kotlin, no Android types, so the unit tests run
 * the document's vectors.
 */
object RelayProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("9f1fb921-c2ef-47d9-9445-909068b34e9c")
    val PSM_CHARACTERISTIC_UUID: UUID = UUID.fromString("abdd3056-28fa-441d-a470-55a75a52553a")

    const val VERSION = 1
    val MAGIC = byteArrayOf(0x41, 0x4e, 0x52, 0x31) // "ANR1"
    const val NONCE_LEN = 16
    const val DEVICE_ID_LEN = 16
    const val MAC_LEN = 32
    const val M2_FIXED_LEN = 52 // version, host_len, port (2), device id (16), mac (32)
    const val MIN_KEY_LEN = 16

    const val STATUS_OK = 0
    const val STATUS_BAD_AUTH = 1
    const val STATUS_HOST_NOT_ALLOWED = 2
    const val STATUS_NO_CELLULAR = 3
    const val STATUS_BUSY = 4
    const val STATUS_INTERNAL_ERROR = 5

    /** The key as used for the MAC: [app] an_relay_key trimmed of ASCII whitespace, its UTF-8 bytes; null if too short. */
    fun keyBytes(configValue: String?): ByteArray? {
        val v = configValue?.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '\u000B' || it == '\u000C' }
            ?: return null
        if (v.length < MIN_KEY_LEN) return null
        return v.toByteArray(Charsets.UTF_8)
    }

    fun m1(nonce: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN)
        return MAGIC + byteArrayOf(VERSION.toByte()) + nonce
    }

    fun psmValue(psm: Int): ByteArray = byteArrayOf((psm and 0xff).toByte(), ((psm shr 8) and 0xff).toByte())

    fun uuidBytes(u: UUID): ByteArray {
        val b = ByteArray(16)
        for (i in 0 until 8) b[i] = (u.mostSignificantBits ushr (56 - 8 * i)).toByte()
        for (i in 0 until 8) b[8 + i] = (u.leastSignificantBits ushr (56 - 8 * i)).toByte()
        return b
    }

    fun mac(key: ByteArray, nonce: ByteArray, version: Int, host: ByteArray, port: Int, deviceId: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        m.update(nonce)
        m.update(version.toByte())
        m.update(host)
        m.update(byteArrayOf((port shr 8).toByte(), port.toByte()))
        m.update(deviceId)
        return m.doFinal()
    }

    /** What the computer sends (M2); used by the tests and lab tools. */
    fun m2(key: ByteArray, nonce: ByteArray, host: String, port: Int, deviceId: ByteArray): ByteArray {
        val h = host.toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(VERSION)
        out.write(h.size)
        out.write(h)
        out.write(port shr 8)
        out.write(port and 0xff)
        out.write(deviceId)
        out.write(mac(key, nonce, VERSION, h, port, deviceId))
        return out.toByteArray()
    }

    data class Hello(
        val version: Int,
        val hostBytes: ByteArray,
        val port: Int,
        val deviceId: ByteArray,
        val mac: ByteArray
    ) {
        val host: String get() = String(hostBytes, Charsets.US_ASCII)
        val deviceIdText: String
            get() = deviceId.joinToString("") { String.format(Locale.ROOT, "%02x", it) }
                .let {
                    "${it.substring(0, 8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.substring(20)}"
                }

        override fun equals(other: Any?) = other is Hello && version == other.version &&
            hostBytes.contentEquals(other.hostBytes) && port == other.port &&
            deviceId.contentEquals(other.deviceId) && mac.contentEquals(other.mac)

        override fun hashCode() = hostBytes.contentHashCode() * 31 + port
    }

    sealed class Parse {
        /** More bytes needed. */
        object Incomplete : Parse()

        /** Answer status 5 and close. */
        data class Malformed(val why: String) : Parse()

        data class Complete(val hello: Hello, val consumed: Int) : Parse()
    }

    /** Parses M2 from the bytes received so far (they may arrive in any number of pieces). */
    fun parseM2(buf: ByteArray, len: Int): Parse {
        if (len < 2) return Parse.Incomplete
        val version = buf[0].toInt() and 0xff
        if (version != VERSION) return Parse.Malformed("unsupported version $version")
        val hostLen = buf[1].toInt() and 0xff
        if (hostLen == 0 || hostLen > 253) return Parse.Malformed("host length $hostLen")
        val total = M2_FIXED_LEN + hostLen
        if (len < total) return Parse.Incomplete
        val host = buf.copyOfRange(2, 2 + hostLen)
        for (b in host) {
            val c = b.toInt() and 0xff
            if (c <= 0x20 || c >= 0x7f) return Parse.Malformed("host is not printable ASCII")
        }
        var o = 2 + hostLen
        val port = ((buf[o].toInt() and 0xff) shl 8) or (buf[o + 1].toInt() and 0xff)
        o += 2
        if (port == 0) return Parse.Malformed("port 0")
        val deviceId = buf.copyOfRange(o, o + DEVICE_ID_LEN)
        o += DEVICE_ID_LEN
        val mac = buf.copyOfRange(o, o + MAC_LEN)
        return Parse.Complete(Hello(version, host, port, deviceId, mac), total)
    }

    /** Constant-time check of M2's MAC against our key and the nonce we sent. */
    fun verify(key: ByteArray, nonce: ByteArray, hello: Hello): Boolean {
        val expected = mac(key, nonce, hello.version, hello.hostBytes, hello.port, hello.deviceId)
        return MessageDigest.isEqual(expected, hello.mac)
    }
}

/** A tunnel server this phone's own configuration uses: the only places the relay connects to. */
data class RelayTarget(val host: String, val port: Int)

/** Host compared case-insensitively (ASCII), port exactly. */
class RelayAllowlist(targets: Collection<RelayTarget>) {
    private val entries = targets.filter { it.host.isNotBlank() && it.port in 1..65535 }
        .map { RelayTarget(it.host.trim().trimEnd('.').lowercase(Locale.ROOT), it.port) }.toSet()

    val isEmpty: Boolean get() = entries.isEmpty()

    fun allows(host: String, port: Int): Boolean =
        RelayTarget(host.trimEnd('.').lowercase(Locale.ROOT), port) in entries

    override fun toString() = entries.joinToString(", ") { "${it.host}:${it.port}" }
}
