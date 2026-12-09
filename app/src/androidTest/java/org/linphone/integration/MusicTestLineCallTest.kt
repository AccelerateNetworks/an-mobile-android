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
package org.linphone.integration

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.linphone.core.Account
import org.linphone.core.Call
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.LogLevel
import org.linphone.core.RegistrationState
import org.linphone.core.StreamType
import org.linphone.core.TransportType

/**
 * End-to-end call to the Accelerate Networks music-on-hold test line (*9664).
 *
 * Registers a real extension, dials *9664 through the same short-code path the dialer uses,
 * waits for media, checks that inbound RTP audio is flowing, then hangs up. It talks to the
 * production PBX, so it is skipped unless credentials are passed as instrumentation arguments:
 *
 *   ./gradlew connectedReleaseAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.anSipUsername=1001 \
 *     -Pandroid.testInstrumentationRunnerArguments.anSipPassword=... \
 *     -Pandroid.testInstrumentationRunnerArguments.anSipDomain=example.acceleratenetworks.com \
 *     -Pandroid.testInstrumentationRunnerArguments.anSipProxy="sip:proxy.example.com;transport=tls"
 *
 * The test runs its own Core with file-based audio (no microphone or speaker needed, so it works
 * on an emulator) and drives iterate() itself; it never touches the app's CoreContext.
 */
@RunWith(AndroidJUnit4::class)
class MusicTestLineCallTest {
    companion object {
        const val MUSIC_TEST_LINE = "*9664"
        private const val REGISTER_TIMEOUT_MS = 20_000L
        private const val ANSWER_TIMEOUT_MS = 30_000L
        private const val LISTEN_MS = 8_000L
        private const val END_TIMEOUT_MS = 10_000L
    }

    private lateinit var core: Core
    private lateinit var account: Account
    private var domain = ""

    @Before
    fun setUp() {
        val args = InstrumentationRegistry.getArguments()
        val username = args.getString("anSipUsername").orEmpty()
        val password = args.getString("anSipPassword").orEmpty()
        domain = args.getString("anSipDomain").orEmpty()
        val proxy = args.getString("anSipProxy").orEmpty()
        assumeTrue(
            "No test extension credentials given, skipping the *9664 call test",
            username.isNotEmpty() && password.isNotEmpty() && domain.isNotEmpty()
        )

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val factory = Factory.instance()
        factory.setDebugMode(true, "MusicTestLineCallTest")
        factory.loggingService.setLogLevel(LogLevel.Message)

        core = factory.createCore(null, null, context)
        core.isAutoIterateEnabled = false
        core.setUseFiles(true) // no audio hardware needed; we send silence
        core.isVideoCaptureEnabled = false
        core.isVideoDisplayEnabled = false
        // Random ports: the app's own Core runs in the same process during instrumentation
        val transports = core.transports
        transports.udpPort = -1
        transports.tcpPort = -1
        transports.tlsPort = -1
        core.transports = transports
        core.start()

        val authInfo = factory.createAuthInfo(username, null, password, null, null, domain)
        core.addAuthInfo(authInfo)

        val params = core.createAccountParams()
        params.identityAddress = factory.createAddress("sip:$username@$domain")
        val server = factory.createAddress(proxy.ifEmpty { "sip:$domain" })
        if (proxy.isEmpty()) server?.transport = TransportType.Tls
        params.serverAddress = server
        params.isRegisterEnabled = true
        account = core.createAccount(params)
        core.addAccount(account)
        core.defaultAccount = account
    }

    @After
    fun tearDown() {
        if (!::core.isInitialized) return
        core.terminateAllCalls()
        iterateUntil(END_TIMEOUT_MS) { core.callsNb == 0 }
        core.clearAccounts()
        core.clearAllAuthInfo()
        core.stop()
    }

    @Test
    fun callMusicTestLineAndReceiveAudio() {
        assertTrue(
            "Extension did not register, state is [${account.state}]",
            iterateUntil(REGISTER_TIMEOUT_MS) { account.state == RegistrationState.Ok }
        )

        // Same path as the dialer's call button: a star code must reach the PBX untouched
        val address = core.interpretUrl(MUSIC_TEST_LINE, false)
        assertNotNull("Could not interpret $MUSIC_TEST_LINE", address)
        assertEquals(MUSIC_TEST_LINE, address!!.username)
        assertEquals(domain, address.domain)

        val callParams = core.createCallParams(null)!!
        callParams.isVideoEnabled = false
        callParams.account = account
        val call = core.inviteAddressWithParams(address, callParams)
        assertNotNull("Core refused to start the call", call)

        assertTrue(
            "Music line never answered, call state is [${call!!.state}] reason [${call.reason}]",
            iterateUntil(ANSWER_TIMEOUT_MS) {
                call.state == Call.State.StreamsRunning || call.state == Call.State.End || call.state == Call.State.Error
            } && call.state == Call.State.StreamsRunning
        )

        iterateUntil(LISTEN_MS) { false } // let the music play for a while

        val stats = call.getStats(StreamType.Audio)
        assertNotNull("No audio stats for the call", stats)
        assertTrue(
            "No inbound audio from the music line (download bandwidth ${stats!!.downloadBandwidth} kbit/s)",
            stats.downloadBandwidth > 0f
        )
        assertEquals("Call dropped while listening", Call.State.StreamsRunning, call.state)

        call.terminate()
        assertTrue(
            "Call did not end cleanly, state is [${call.state}]",
            iterateUntil(END_TIMEOUT_MS) { call.state == Call.State.Released || call.state == Call.State.End }
        )
    }

    private fun iterateUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            core.iterate()
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }
}
