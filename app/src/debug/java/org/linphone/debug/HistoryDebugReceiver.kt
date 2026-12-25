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
package org.linphone.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Factory
import org.linphone.core.tools.Log

/**
 * Debug builds only, to test the history sync against a mock server from adb:
 *   adb shell am broadcast -n <package>/org.linphone.debug.HistoryDebugReceiver \
 *     [--es account sip:101@example.org] [--es url http://10.0.2.2:8790/api.php?d=..&e=..&u=..] \
 *     [--es token <64 hex>] [--ei days 30] [--ez reset_cursors true] [--ez sync true]
 *     [--es proxy sip:10.0.2.2:5099;transport=udp] [--es factory sip:conference-factory@example.org]
 *     [--ei probe <seconds>] [--es set section/key=value]
 * account adds a test account with registration off (never registers anywhere); url/token/days
 * are written to [app] history_api_url/history_api_token/history_sync_days; reset_cursors makes the
 * next sync fetch the last days again (to check the import skips what is already stored); sync runs a sync now;
 * probe measures for that many seconds how long work posted to the core thread and to the main thread waits
 * (every 100 ms) and logs the longest wait and how many waited over 250 ms ("[History Debug] Core thread probe",
 * "Main thread probe"); set writes one config
 * value (e.g. misc/contacts-vcard-list=http://10.0.2.2:8790/app/an_directory/x.php to point the directory at a mock;
 * the Core reads it on its next start).
 */
class HistoryDebugReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "[History Debug]"
    }

    private fun probeCoreThread(seconds: Int) {
        probe("Main thread probe", seconds) { coreContext.postOnMainThread(it) }
        probe("Core thread probe", seconds) { r -> coreContext.postOnCoreThread { r() } }
    }

    private fun probe(name: String, seconds: Int, post: (() -> Unit) -> Unit) {
        Thread({
            val end = SystemClock.elapsedRealtime() + seconds * 1000L
            var max = 0L
            var over = 0
            var samples = 0
            while (SystemClock.elapsedRealtime() < end) {
                val posted = SystemClock.elapsedRealtime()
                val latch = CountDownLatch(1)
                var waited = 0L
                post {
                    waited = SystemClock.elapsedRealtime() - posted
                    latch.countDown()
                }
                if (!latch.await(120, TimeUnit.SECONDS)) waited = SystemClock.elapsedRealtime() - posted
                samples++
                if (waited > max) max = waited
                if (waited > 250) {
                    over++
                    Log.w("$TAG $name: waited [$waited] ms")
                }
                Thread.sleep(100)
            }
            Log.i("$TAG $name: [$samples] samples, longest wait [$max] ms, [$over] over 250 ms")
        }, name).start()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val account = intent.getStringExtra("account")
        val url = intent.getStringExtra("url")
        val token = intent.getStringExtra("token")
        val days = intent.getIntExtra("days", 0)
        val sync = intent.getBooleanExtra("sync", false)
        val resetCursors = intent.getBooleanExtra("reset_cursors", false)
        val proxy = intent.getStringExtra("proxy")
        val factory = intent.getStringExtra("factory")
        val probe = intent.getIntExtra("probe", 0)
        if (probe > 0) probeCoreThread(probe)
        coreContext.postOnCoreThread { core ->
            if (!account.isNullOrEmpty() && core.accountList.none { it.params.identityAddress?.asStringUriOnly() == account }) {
                val identity = Factory.instance().createAddress(account)
                if (identity != null) {
                    val params = core.createAccountParams()
                    params.identityAddress = identity
                    params.serverAddress = Factory.instance().createAddress(proxy ?: "sip:${identity.domain};transport=tls")
                    if (proxy != null) params.isOutboundProxyEnabled = true
                    if (factory != null) params.conferenceFactoryAddress = Factory.instance().createAddress(factory)
                    params.isRegisterEnabled = false
                    params.internationalPrefix = "1"
                    params.internationalPrefixIsoCountryCode = "US"
                    params.useInternationalPrefixForCallsAndChats = true
                    val created = core.createAccount(params)
                    core.addAccount(created)
                    core.defaultAccount = created
                    Log.i("$TAG Test account [$account] added, registration off")
                }
            }
            if (factory != null) {
                // also for an account added earlier
                core.defaultAccount?.let { acc ->
                    val params = acc.params.clone()
                    params.conferenceFactoryAddress = Factory.instance().createAddress(factory)
                    acc.params = params
                    Log.i("$TAG Conference factory set on [${params.identityAddress?.asStringUriOnly()}]")
                }
            }
            val config = core.config
            intent.getStringExtra("set")?.let { set ->
                val key = set.substringBefore("=")
                if (key.contains("/")) {
                    config.setString(key.substringBefore("/"), key.substringAfter("/"), set.substringAfter("=", ""))
                    Log.i("$TAG Set [$key]")
                }
            }
            if (url != null) config.setString("app", "history_api_url", url)
            if (token != null) config.setString("app", "history_api_token", token)
            if (days > 0) config.setInt("app", "history_sync_days", days)
            if (resetCursors) {
                config.setString("app", "history_calls_cursor", "")
                config.setString("app", "history_texts_cursor", "")
            }
            config.sync()
            if (sync) {
                coreContext.historySync.syncNow { result -> Log.i("$TAG Sync result: $result") }
            }
        }
    }
}
