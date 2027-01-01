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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.linphone.R
import org.linphone.core.tools.Log
import org.linphone.ui.main.MainActivity

/**
 * Foreground service (type connectedDevice) while the computer has a relay channel open: keeps the app running
 * with the screen off and shows "Sharing cellular data with your computer". With the lab-only
 * [app] an_relay_keep_alive=1 it also runs while sharing is on and no channel is open ("ready to share").
 */
class RelayService : Service() {
    companion object {
        private const val TAG = "[Relay Service]"
        private const val CHANNEL_ID = "an_relay"
        private const val NOTIFICATION_ID = 7301
        private const val EXTRA_SHARING = "sharing"

        /** sharing = a channel is open; false = ready (keep-alive only). */
        fun show(context: Context, sharing: Boolean): Boolean {
            val intent = Intent(context, RelayService::class.java).putExtra(EXTRA_SHARING, sharing)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                // Android 12+: not allowed to start from the background (ForegroundServiceStartNotAllowedException)
                Log.e("$TAG Can't start the foreground service: $e")
                false
            }
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, RelayService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sharing = intent?.getBooleanExtra(EXTRA_SHARING, true) ?: true
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.relay_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.linphone_notification)
            .setContentTitle(
                getString(if (sharing) R.string.relay_notification_sharing else R.string.relay_notification_ready)
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.i("$TAG Foreground, ${if (sharing) "sharing" else "ready to share"}")
        } catch (e: Exception) {
            Log.e("$TAG startForeground failed: $e")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i("$TAG Stopped")
        super.onDestroy()
    }
}
