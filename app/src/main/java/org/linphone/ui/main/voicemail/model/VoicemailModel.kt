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
package org.linphone.ui.main.voicemail.model

import androidx.lifecycle.MutableLiveData
import org.linphone.ui.main.voicemail.VoicemailApi

class VoicemailModel(
    val message: VoicemailApi.Message,
    val displayName: String,
    val details: String,
    val transcription: String
) {
    val id: String = message.id

    val isRead = MutableLiveData<Boolean>()

    val isPlaying = MutableLiveData<Boolean>()

    val isLoading = MutableLiveData<Boolean>()

    val expanded = MutableLiveData<Boolean>()

    // 0..1000 of the message length
    val progress = MutableLiveData<Int>()

    init {
        isRead.postValue(message.read)
        isPlaying.postValue(false)
        isLoading.postValue(false)
        expanded.postValue(false)
        progress.postValue(0)
    }
}
