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
package org.linphone.ui.main.history.model

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.annotation.UiThread
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.findViewTreeLifecycleOwner
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.R
import org.linphone.core.history.HistoryApi
import org.linphone.core.history.HistoryRecordings
import org.linphone.core.tools.Log
import org.linphone.utils.AppUtils
import org.linphone.utils.DialogUtils

/**
 * Plays a call recording kept on the PBX (or only shows the transcript when this extension may read it
 * but has no recording), streamed (MediaPlayer sends Range requests) with the
 * device's history token, and shows its transcript when there is one.
 */
class CallRecordingDialogModel(private val recording: HistoryRecordings.Recording, val title: String) {
    companion object {
        private const val TAG = "[Call Recording]"

        @UiThread
        fun show(view: View, recording: HistoryRecordings.Recording, title: String) {
            val model = CallRecordingDialogModel(recording, title)
            val dialog = DialogUtils.getCallRecordingDialog(view.context, view.findViewTreeLifecycleOwner(), model)
            model.onDismiss = { dialog.dismiss() }
            dialog.setOnDismissListener { model.release() }
            dialog.show()
            model.start(view.context.applicationContext)
        }
    }

    // ring group and queue members get the transcript of calls they did not take, without the recording
    val hasRecording = recording.hasRecording

    val isPlaying = MutableLiveData(false)

    val isLoading = MutableLiveData(recording.hasRecording)

    // 0..1000 of the recording length
    val progress = MutableLiveData(0)

    val transcript = MutableLiveData(
        AppUtils.getString(if (recording.hasTranscript) R.string.history_recording_transcript_loading else R.string.voicemail_no_transcription)
    )

    val error = MutableLiveData("")

    var onDismiss: (() -> Unit)? = null

    private var player: MediaPlayer? = null
    private var prepared = false
    private var released = false
    private val handler = Handler(Looper.getMainLooper())
    private val progressTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            try {
                if (prepared && p.duration > 0) progress.value = (p.currentPosition * 1000L / p.duration).toInt()
            } catch (_: IllegalStateException) { }
            handler.postDelayed(this, 250)
        }
    }

    @UiThread
    private fun start(context: Context) {
        coreContext.postOnCoreThread { core ->
            val api = HistoryApi.fromConfig(core.config)
            coreContext.postOnMainThread {
                if (released) return@postOnMainThread
                if (api == null) {
                    failed()
                    return@postOnMainThread
                }
                if (recording.hasRecording) prepare(context, api)
                if (recording.hasTranscript) fetchTranscript(api)
            }
        }
    }

    @UiThread
    private fun prepare(context: Context, api: HistoryApi) {
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            // Range from the first request on, so the server answers 206 and later seeks resume by offset
            p.setDataSource(context, Uri.parse(api.recordingUrl(recording.id)), api.authHeaders + ("Range" to "bytes=0-"))
            p.setOnPreparedListener {
                prepared = true
                isLoading.value = false
                Log.i("$TAG Playing recording of call [${recording.id}] (${it.duration} ms)")
                it.start()
                isPlaying.value = true
                handler.post(progressTick)
            }
            p.setOnCompletionListener {
                isPlaying.value = false
                progress.value = 1000
                handler.removeCallbacks(progressTick)
            }
            p.setOnErrorListener { _, what, extra ->
                Log.e("$TAG Playback of call [${recording.id}] failed ($what/$extra)")
                failed()
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            Log.e("$TAG Failed to open recording of call [${recording.id}]: ${e.javaClass.simpleName}")
            failed()
        }
    }

    private fun fetchTranscript(api: HistoryApi) {
        Thread({
            val text = try {
                api.transcript(recording.id)?.trim().orEmpty().ifEmpty {
                    AppUtils.getString(R.string.voicemail_no_transcription)
                }
            } catch (e: Exception) {
                Log.e("$TAG Failed to fetch transcript of call [${recording.id}]: ${e.javaClass.simpleName}")
                AppUtils.getString(R.string.history_recording_error)
            }
            transcript.postValue(text)
        }, "Call transcript").start()
    }

    @UiThread
    private fun failed() {
        isLoading.value = false
        isPlaying.value = false
        error.value = AppUtils.getString(R.string.history_recording_error)
        releasePlayer()
    }

    @UiThread
    fun togglePlay() {
        val p = player ?: return
        if (!prepared) return
        if (p.isPlaying) {
            p.pause()
            isPlaying.value = false
        } else {
            p.start()
            isPlaying.value = true
            handler.post(progressTick)
        }
    }

    @UiThread
    fun dismiss() {
        onDismiss?.invoke()
    }

    @UiThread
    fun release() {
        released = true
        releasePlayer()
    }

    private fun releasePlayer() {
        handler.removeCallbacks(progressTick)
        player?.let {
            try { it.stop() } catch (_: IllegalStateException) { }
            it.release()
        }
        player = null
        prepared = false
    }
}
