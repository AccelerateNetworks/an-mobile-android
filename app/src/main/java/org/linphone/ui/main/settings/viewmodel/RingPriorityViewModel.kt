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
package org.linphone.ui.main.settings.viewmodel

import androidx.annotation.UiThread
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.tools.Log
import org.linphone.ui.main.settings.ringpriority.RingPriority
import org.linphone.ui.main.settings.ringpriority.RingPriorityApi
import org.linphone.ui.main.settings.ringpriority.RingPriorityDevice

/**
 * "Ring first on" page. Every request runs on Dispatchers.IO; the UI only observes LiveData. A pick saves at once;
 * the pickers are disabled while a save runs, so answers can't arrive out of order. A failed save puts the previous
 * choice back and says why in one line.
 */
@UiThread
class RingPriorityViewModel : ViewModel() {
    companion object {
        private const val TAG = "[Ring Priority ViewModel]"
    }

    /** What the page shows. [ringFirst]/[othersAfter] are the pending pick while a save runs. */
    data class Ui(
        val rows: List<RingPriority.Row>,
        val ringFirst: String,
        val othersAfter: Any,
        val delayEnabled: Boolean,
        val explanation: String
    )

    val configured = MutableLiveData<Boolean>()
    val loading = MutableLiveData<Boolean>()
    val loadError = MutableLiveData<String?>()
    val saving = MutableLiveData<Boolean>()
    val saveError = MutableLiveData<String?>()
    val ui = MutableLiveData<Ui>()
    val moreExpanded = MutableLiveData<Boolean>()

    private var api: RingPriorityApi? = null
    private var state: RingPriority.State? = null

    init {
        loading.value = true
        saving.value = false
        moreExpanded.value = false
        coreContext.postOnCoreThread { core ->
            val client = RingPriorityDevice.api(core.config)
            // the start-up send may have failed: this page is the other chance
            RingPriorityDevice.sendNameIfNeeded(core, coreContext.context, force = true)
            coreContext.postOnMainThread {
                api = client
                configured.value = client != null
                if (client != null) load() else loading.value = false
            }
        }
    }

    @UiThread
    fun load() {
        val client = api ?: return
        loading.value = true
        loadError.value = null
        viewModelScope.launch {
            try {
                val s = withContext(Dispatchers.IO) { client.get() }
                state = s
                moreExpanded.value = RingPriority.moreExpanded(s.ringFirst)
                show(s.ringFirst, s.othersAfter)
            } catch (e: Exception) {
                Log.w("$TAG Load failed: ${e.javaClass.simpleName} ${(e as? RingPriorityApi.ApiException)?.code ?: 0}")
                loadError.value = RingPriority.LOAD_ERROR
            } finally {
                loading.value = false
            }
        }
    }

    private fun show(ringFirst: String, othersAfter: Any) {
        val s = state ?: return
        ui.value = Ui(
            rows = RingPriority.rows(ringFirst, s.devices),
            ringFirst = ringFirst,
            othersAfter = othersAfter,
            delayEnabled = RingPriority.delayEnabled(ringFirst),
            explanation = RingPriority.explain(ringFirst, othersAfter, s.devices)
        )
    }

    @UiThread
    fun toggleMore() {
        moreExpanded.value = moreExpanded.value != true
    }

    @UiThread
    fun pickRingFirst(value: String) {
        val s = state ?: return
        if (value == s.ringFirst || saving.value == true) return
        save(value, s.othersAfter)
    }

    @UiThread
    fun pickOthersAfter(value: Any) {
        val s = state ?: return
        if (value == s.othersAfter || saving.value == true) return
        save(s.ringFirst, value)
    }

    private fun save(ringFirst: String, othersAfter: Any) {
        val client = api ?: return
        if (!RingPriority.isValidRingFirst(ringFirst) || !RingPriority.isValidOthersAfter(othersAfter)) return
        saving.value = true
        saveError.value = null
        show(ringFirst, othersAfter)
        viewModelScope.launch {
            try {
                val answer = withContext(Dispatchers.IO) { client.put(ringFirst, othersAfter) }
                state = answer
                show(answer.ringFirst, answer.othersAfter)
                Log.i("$TAG Saved [${answer.ringFirst}] / [${answer.othersAfter}]")
            } catch (e: Exception) {
                val code = if (e is RingPriorityApi.ApiException) e.code else null
                Log.w("$TAG Save failed: ${e.javaClass.simpleName} ${code ?: "-"}, previous choice restored")
                val previous = state
                if (previous != null) show(previous.ringFirst, previous.othersAfter)
                saveError.value = RingPriority.saveErrorText(code)
            } finally {
                saving.value = false
            }
        }
    }
}
