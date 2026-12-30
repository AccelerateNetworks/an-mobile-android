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
package org.linphone.core.callassist

import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.annotation.AnyThread
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.linphone.R
import org.linphone.compatibility.Compatibility
import org.linphone.core.tools.Log
import org.linphone.utils.LinphoneUtils

/**
 * Rings, vibrates and posts a high priority notification for Hold For Me, so it is noticed with
 * the app in the background and the screen off. The tone goes to the voice call stream (the
 * call's own output, audible mid-call); it runs on its own thread, never the main or Core one.
 */
class CallAssistAlerter(private val context: Context) {
    companion object {
        private const val TAG = "[Call Assist Alerter]"
        private const val NOTIFICATION_ID = 0x4153 // "AS"
        private const val TONE_VOLUME = 90 // percent of the voice call stream
    }

    private val handler: Handler by lazy {
        val thread = HandlerThread("Call assist alerts")
        thread.start()
        Handler(thread.looper)
    }

    private var tone: ToneGenerator? = null

    @AnyThread
    fun alert(alert: AssistAlert) {
        handler.post {
            when (alert) {
                // A ring-like double beep, four times over ~3 s
                AssistAlert.PERSON -> playTones(ToneGenerator.TONE_PROP_BEEP2, 4, 800)
                // A falling "nack" tone, twice
                AssistAlert.STOPPED_LISTENING -> playTones(ToneGenerator.TONE_PROP_NACK, 2, 700)
            }
            vibrate(alert)
            notify(alert)
        }
    }

    @AnyThread
    fun cancel() {
        handler.post {
            handler.removeCallbacksAndMessages(TAG)
            releaseTone()
            context.getSystemService(Vibrator::class.java)?.cancel()
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }

    private fun playTones(type: Int, count: Int, intervalMs: Long) {
        handler.removeCallbacksAndMessages(TAG)
        releaseTone()
        val generator = try {
            ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME)
        } catch (e: RuntimeException) {
            Log.e("$TAG Can't create a tone generator: $e")
            return
        }
        tone = generator
        for (i in 0 until count) {
            handler.postAtTime({ generator.startTone(type, (intervalMs * 0.6).toInt()) }, TAG, uptime(i * intervalMs))
        }
        handler.postAtTime({ releaseTone() }, TAG, uptime(count * intervalMs + 200))
    }

    private fun uptime(delayMs: Long) = SystemClock.uptimeMillis() + delayMs

    private fun releaseTone() {
        tone?.let {
            it.stopTone()
            it.release()
        }
        tone = null
    }

    private fun vibrate(alert: AssistAlert) {
        val vibrator = context.getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        val pattern = when (alert) {
            AssistAlert.PERSON -> longArrayOf(0, 600, 300, 600, 300, 600, 300, 600)
            AssistAlert.STOPPED_LISTENING -> longArrayOf(0, 300, 200, 300)
        }
        val effect = VibrationEffect.createWaveform(pattern, -1)
        // Alarm usage: still vibrates with the screen off and in silent mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(
                effect,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            )
        }
    }

    private fun notify(alert: AssistAlert) {
        // Works before Android 13 too, where POST_NOTIFICATIONS doesn't exist and reads as denied
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            Log.w("$TAG Notifications are off for the app, only ringing and vibrating")
            return
        }
        val intent = LinphoneUtils.getCallActivityIntent(context).apply {
            putExtra("ActiveCall", true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            Compatibility.getPendingIntentActivityOptions(true).toBundle()
        )
        val (title, text) = when (alert) {
            AssistAlert.PERSON -> R.string.notification_call_assist_person_title to R.string.notification_call_assist_person_text
            AssistAlert.STOPPED_LISTENING -> R.string.notification_call_assist_stopped_title to R.string.notification_call_assist_stopped_text
        }
        val notification = NotificationCompat.Builder(
            context,
            context.getString(R.string.notification_channel_call_assist_id)
        )
            .setSmallIcon(R.drawable.linphone_notification)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(text))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(pendingIntent)
            // Turns the screen on and brings the call back when the phone is asleep
            .setFullScreenIntent(pendingIntent, true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.e("$TAG Can't post the alert notification: $e")
        }
    }
}
