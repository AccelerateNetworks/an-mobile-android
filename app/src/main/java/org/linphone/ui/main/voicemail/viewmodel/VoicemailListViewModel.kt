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
package org.linphone.ui.main.voicemail.viewmodel

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.R
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.MessageWaitingIndication
import org.linphone.core.tools.Log
import org.linphone.ui.GenericViewModel
import org.linphone.ui.main.voicemail.VoicemailApi
import org.linphone.ui.main.voicemail.model.VoicemailModel
import org.linphone.utils.AppUtils

class VoicemailListViewModel : GenericViewModel() {
    companion object {
        private const val TAG = "[Voicemail List ViewModel]"
    }

    val voicemails = MutableLiveData<ArrayList<VoicemailModel>>()

    val fetchInProgress = MutableLiveData<Boolean>()

    val newCount = MutableLiveData<Int>()

    val errorMessage = MutableLiveData<String>()

    private var api: VoicemailApi? = null

    private val cacheDir = File(coreContext.context.cacheDir, "voicemail")

    private var player: MediaPlayer? = null
    private var playing: VoicemailModel? = null
    private var playerPrepared = false
    private val handler = Handler(Looper.getMainLooper())
    private val progressTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val model = playing ?: return
            try {
                if (p.duration > 0) model.progress.value = (p.currentPosition * 1000L / p.duration).toInt()
            } catch (_: IllegalStateException) { }
            handler.postDelayed(this, 250)
        }
    }

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onMessageWaitingIndicationChanged(
            core: Core,
            event: org.linphone.core.Event,
            mwi: MessageWaitingIndication
        ) {
            Log.i("$TAG [MWI] changed, refreshing voicemail list")
            refresh()
        }
    }

    init {
        fetchInProgress.value = true
        coreContext.postOnCoreThread { core ->
            core.addListener(coreListener)
            api = VoicemailApi.fromConfig(core.config)
            fetch()
        }
    }

    override fun onCleared() {
        coreContext.postOnCoreThread { core -> core.removeListener(coreListener) }
        stopPlayback()
        cacheDir.listFiles()?.forEach { it.delete() }
        super.onCleared()
    }

    fun refresh() {
        coreContext.postOnCoreThread { core ->
            // provisioning may have turned the feature on or off since the screen opened
            api = VoicemailApi.fromConfig(core.config)
            fetch()
        }
    }

    @WorkerThread
    private fun fetch() {
        val client = api
        if (client == null) {
            fetchInProgress.postValue(false)
            errorMessage.postValue(AppUtils.getString(R.string.voicemail_not_configured))
            return
        }
        fetchInProgress.postValue(true)
        viewModelScope.launch {
            try {
                val mailbox = withContext(Dispatchers.IO) { client.list() }
                val current = voicemails.value.orEmpty().associateBy { it.id }
                coreContext.postOnCoreThread { core ->
                    val list = ArrayList<VoicemailModel>()
                    for (m in mailbox.messages) {
                        // keep the existing row (and its playback state) when only the read state changed,
                        // e.g. after the message waiting update caused by our own mark-as-read
                        val existing = current[m.id]
                        if (existing != null && existing.message.copy(read = m.read) == m) {
                            existing.isRead.postValue(m.read)
                            list.add(existing)
                        } else {
                            list.add(toModel(core, m))
                        }
                    }
                    voicemails.postValue(list)
                    newCount.postValue(mailbox.newCount)
                    errorMessage.postValue("")
                    fetchInProgress.postValue(false)
                }
            } catch (e: Exception) {
                Log.e("$TAG Failed to fetch voicemail list: $e")
                if ((e as? VoicemailApi.ApiException)?.code == 401) {
                    // device removed or token no longer valid: don't keep showing the messages
                    stopPlayback()
                    voicemails.value = arrayListOf()
                    errorMessage.value = errorText(e)
                } else if (voicemails.value.orEmpty().isNotEmpty()) {
                    showFormattedRedToast(errorText(e), R.drawable.warning_circle)
                } else {
                    errorMessage.value = errorText(e)
                }
                fetchInProgress.value = false
            }
        }
    }

    @WorkerThread
    private fun toModel(core: Core, m: VoicemailApi.Message): VoicemailModel {
        var name = m.callerName.trim()
        val number = m.callerNumber.trim()
        if (number.isNotEmpty()) {
            val address = core.interpretUrl(number, true)
            if (address != null) {
                val friend = coreContext.contactsManager.findContactByAddress(address)
                if (friend != null && !friend.name.isNullOrEmpty()) name = friend.name.orEmpty()
            }
        }
        if (name.isEmpty() || name == number) name = number.ifEmpty { AppUtils.getString(R.string.voicemail_unknown_caller) }
        val whenText = DateUtils.getRelativeDateTimeString(
            coreContext.context,
            m.created * 1000,
            DateUtils.MINUTE_IN_MILLIS,
            DateUtils.WEEK_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_ALL
        ).toString()
        val duration = String.format(java.util.Locale.getDefault(), "%d:%02d", m.duration / 60, m.duration % 60)
        val details = listOf(duration, whenText, if (name != number) number else "").filter {
            it.isNotEmpty()
        }.joinToString(" · ")
        val transcription = m.transcription?.trim().orEmpty().ifEmpty {
            AppUtils.getString(R.string.voicemail_no_transcription)
        }
        return VoicemailModel(m, name, details, transcription)
    }

    private fun errorText(e: Exception): String {
        return when ((e as? VoicemailApi.ApiException)?.code) {
            401 -> AppUtils.getString(R.string.voicemail_error_unauthorized)
            429 -> AppUtils.getString(R.string.voicemail_error_rate_limited)
            else -> AppUtils.getString(R.string.voicemail_error_network)
        }
    }

    @UiThread
    fun togglePlay(model: VoicemailModel) {
        if (playing == model && player != null) {
            val p = player!!
            // still preparing: the tap that started it is enough
            if (!playerPrepared) return
            if (p.isPlaying) {
                p.pause()
                model.isPlaying.value = false
            } else {
                p.start()
                model.isPlaying.value = true
            }
            return
        }
        stopPlayback()
        model.expanded.value = true
        val client = api ?: return
        if (!model.message.hasAudio) {
            showRedToast(R.string.voicemail_error_no_audio, R.drawable.warning_circle)
            return
        }
        model.isLoading.value = true
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val existing = cacheDir.listFiles()?.firstOrNull { it.name.startsWith("vm_${model.id}.") && !it.name.endsWith(".part") }
                    existing ?: client.download(model.id, cacheDir)
                }
                model.isLoading.value = false
                startPlayback(model, file)
                if (model.isRead.value != true) setRead(model, true)
            } catch (e: Exception) {
                Log.e("$TAG Failed to download voicemail audio: $e")
                model.isLoading.value = false
                showFormattedRedToast(errorText(e), R.drawable.warning_circle)
            }
        }
    }

    // prepared off the main thread: a 5 minute message held it about 100 ms with prepare()
    @UiThread
    private fun startPlayback(model: VoicemailModel, file: File) {
        val p = MediaPlayer()
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            p.setDataSource(file.absolutePath)
            p.setOnCompletionListener {
                model.isPlaying.value = false
                model.progress.value = 1000
                stopPlayback()
            }
            p.setOnPreparedListener {
                if (player !== p) return@setOnPreparedListener
                playerPrepared = true
                Log.i("$TAG Playing voicemail [${model.id}] (${p.duration} ms)")
                p.start()
                model.isPlaying.value = true
                handler.post(progressTick)
            }
            p.setOnErrorListener { _, what, extra ->
                Log.e("$TAG Failed to play voicemail: $what/$extra")
                if (player === p) {
                    stopPlayback()
                    showRedToast(R.string.voicemail_error_playback, R.drawable.warning_circle)
                }
                true
            }
            player = p
            playing = model
            p.prepareAsync()
        } catch (e: Exception) {
            Log.e("$TAG Failed to play voicemail: $e")
            if (player === p) {
                player = null
                playing = null
            }
            p.release()
            showRedToast(R.string.voicemail_error_playback, R.drawable.warning_circle)
        }
    }

    @UiThread
    fun stopPlayback() {
        handler.removeCallbacks(progressTick)
        player?.let {
            try { it.stop() } catch (_: IllegalStateException) { }
            it.release()
        }
        player = null
        playerPrepared = false
        playing?.isPlaying?.value = false
        playing = null
    }

    @UiThread
    fun setRead(model: VoicemailModel, read: Boolean) {
        val client = api ?: return
        val before = model.isRead.value == true
        model.isRead.value = read
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { client.mark(model.id, read) }
                newCount.value = result.optInt("new")
            } catch (e: Exception) {
                Log.e("$TAG Failed to mark voicemail: $e")
                model.isRead.value = before
                showFormattedRedToast(errorText(e), R.drawable.warning_circle)
            }
        }
    }

    @UiThread
    fun delete(model: VoicemailModel) {
        val client = api ?: return
        if (playing == model) stopPlayback()
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { client.delete(model.id) }
                newCount.value = result.optInt("new")
                val list = ArrayList(voicemails.value.orEmpty())
                list.remove(model)
                voicemails.value = list
                cacheDir.listFiles()?.filter { it.name.startsWith("vm_${model.id}.") }?.forEach { it.delete() }
                showGreenToast(R.string.voicemail_deleted, R.drawable.trash_simple)
            } catch (e: Exception) {
                Log.e("$TAG Failed to delete voicemail: $e")
                showFormattedRedToast(errorText(e), R.drawable.warning_circle)
            }
        }
    }

    @UiThread
    fun callBack(model: VoicemailModel) {
        val number = model.message.callerNumber.trim()
        if (number.isEmpty()) return
        stopPlayback()
        coreContext.postOnCoreThread { core ->
            val address = core.interpretUrl(number, true)
            if (address != null) {
                coreContext.startAudioCall(address)
            }
        }
    }
}
