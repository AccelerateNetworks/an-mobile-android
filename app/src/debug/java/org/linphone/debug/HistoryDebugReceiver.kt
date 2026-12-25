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
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Factory
import org.linphone.core.tools.Log

/**
 * Debug builds only, to test the history sync against a mock server from adb:
 *   adb shell am broadcast -n <package>/org.linphone.debug.HistoryDebugReceiver \
 *     [--es account sip:101@example.org] [--es url http://10.0.2.2:8790/api.php?d=..&e=..&u=..] \
 *     [--es token <64 hex>] [--ei days 30] [--ez reset_cursors true] [--ez sync true]
 *     [--es proxy sip:10.0.2.2:5099;transport=udp] [--es factory sip:conference-factory@example.org]
 * account adds a test account with registration off (never registers anywhere); url/token/days
 * are written to [app] history_api_url/history_api_token/history_sync_days; reset_cursors makes the
 * next sync fetch the last days again (to check the import skips what is already stored); sync runs a sync now.
 */
class HistoryDebugReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "[History Debug]"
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
