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
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.DataInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lab tool, not a regular test: plays the computer against a phone emulator that shares its connection (two
 * emulators on one host share a virtual Bluetooth radio). Skipped unless run with
 * `-e relayLab 1 -e key <lab key> -e host <tunnel host> -e port <port> [-e expect <status>] [-e bytes <n>]`.
 * It scans for the service, reads the PSM, opens the L2CAP channel, does the handshake and, on status 0, checks
 * that <n> bytes come back from an echo server behind the phone's cellular network.
 */
@RunWith(AndroidJUnit4::class)
@SuppressLint("MissingPermission")
class RelayCentralLabTest {
    private val tag = "RelayCentralLab"

    @Test
    fun relayThroughThePhone() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("relayLab") == "1")
        val key = RelayProtocol.keyBytes(args.getString("key"))!!
        val host = args.getString("host")!!
        val port = args.getString("port")!!.toInt()
        val expect = args.getString("expect", "0").toInt()
        val bytes = args.getString("bytes", "20000").toInt()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

        val t0 = System.currentTimeMillis()
        val found = CountDownLatch(1)
        var device: BluetoothDevice? = null
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (device == null) {
                    device = result.device
                    Log.i(tag, "found ${result.device.address} rssi ${result.rssi} record ${result.scanRecord?.bytes?.size} B")
                    found.countDown()
                }
            }
        }
        adapter.bluetoothLeScanner!!.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(RelayProtocol.SERVICE_UUID)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scan
        )
        found.await(30, TimeUnit.SECONDS)
        adapter.bluetoothLeScanner!!.stopScan(scan)
        assertNotNull("no phone advertising the relay service", device)
        val tFound = System.currentTimeMillis()

        val psmRead = CountDownLatch(1)
        var psm = 0
        var gatt: BluetoothGatt? = null
        gatt = device!!.connectGatt(
            ctx,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    val c = g.getService(RelayProtocol.SERVICE_UUID)?.getCharacteristic(RelayProtocol.PSM_CHARACTERISTIC_UUID)
                    if (c == null) {
                        Log.e(tag, "no PSM characteristic")
                        return
                    }
                    g.readCharacteristic(c)
                }

                @Deprecated("old callback")
                override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                    @Suppress("DEPRECATION")
                    val v = c.value
                    if (v != null && v.size == 2) psm = (v[0].toInt() and 0xff) or ((v[1].toInt() and 0xff) shl 8)
                    psmRead.countDown()
                }
            },
            BluetoothDevice.TRANSPORT_LE
        )
        psmRead.await(20, TimeUnit.SECONDS)
        Log.i(tag, "PSM $psm")
        assertEquals(true, psm > 0)
        val tPsm = System.currentTimeMillis()

        val socket = device!!.createInsecureL2capChannel(psm)
        socket.connect()
        val tOpen = System.currentTimeMillis()
        val input = DataInputStream(socket.inputStream)
        val m1 = ByteArray(21)
        input.readFully(m1)
        assertArrayEquals("ANR1".toByteArray(), m1.copyOfRange(0, 4))
        val id = RelayProtocol.uuidBytes(UUID.fromString("6f2c1c9e-8a44-4b6e-9d1f-3c2b1a0e9f87"))
        socket.outputStream.write(RelayProtocol.m2(key, m1.copyOfRange(5, 21), host, port, id))
        val status = input.read()
        val tStatus = System.currentTimeMillis()
        Log.i(
            tag,
            "status $status: scan ${tFound - t0} ms, GATT+PSM ${tPsm - tFound} ms, L2CAP ${tOpen - tPsm} ms, handshake ${tStatus - tOpen} ms, " +
                "MTU tx ${socket.maxTransmitPacketSize} rx ${socket.maxReceivePacketSize}"
        )
        assertEquals(expect, status)
        if (status == 0 && bytes > 0) {
            val payload = ByteArray(bytes) { (it * 31 + 7).toByte() }
            val back = ByteArray(bytes)
            val reader = Thread { input.readFully(back) }
            reader.start()
            val ts = System.currentTimeMillis()
            var o = 0
            while (o < bytes) {
                val n = minOf(512, bytes - o)
                socket.outputStream.write(payload, o, n)
                o += n
            }
            reader.join(60000)
            val ms = System.currentTimeMillis() - ts
            Log.i(tag, "echo $bytes B in $ms ms (${bytes * 8 / maxOf(ms, 1)} kb/s each way)")
            assertArrayEquals(payload, back)
            // small round trips: latency through BLE + phone + echo server
            val one = ByteArray(40)
            val rtts = ArrayList<Long>()
            repeat(20) {
                val s = System.nanoTime()
                socket.outputStream.write(one)
                input.readFully(ByteArray(40))
                rtts += (System.nanoTime() - s) / 1_000_000
            }
            rtts.sort()
            Log.i(tag, "40 B round trips: min ${rtts.first()} ms, median ${rtts[10]} ms, max ${rtts.last()} ms")
        }
        socket.close()
        gatt?.close()
    }
}
