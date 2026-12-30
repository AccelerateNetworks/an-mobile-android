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

import android.content.Context
import android.os.SystemClock
import androidx.annotation.WorkerThread
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Call
import org.linphone.core.Factory
import org.linphone.core.InfoMessage
import org.linphone.core.tools.Log
import org.linphone.utils.LinphoneUtils

/**
 * Owns call assist for every call, on the Core's thread, so it keeps working (and alerting)
 * when the call screen is gone: app in the background, screen off.
 * The call screen only mirrors [stateFor] and forwards the user's taps.
 */
class CallAssistManager(context: Context) {
    companion object {
        private const val TAG = "[Call Assist]"
        private const val TICK_MS = 1_000L
    }

    private val alerter = CallAssistAlerter(context)

    private inner class Session(val call: Call) {
        val model = CallAssistModel()
        val state = MutableLiveData(CallAssistState())
        var tickPending = false
        var ended = false
        var alerted = false
    }

    private val sessions = HashMap<Long, Session>()

    // Fixed for the call's whole life (an outgoing call has no Call-ID yet at OutgoingInit)
    @WorkerThread
    private fun keyOf(call: Call): Long = call.nativePointer

    @WorkerThread
    private fun sessionFor(call: Call): Session {
        val key = keyOf(call)
        return sessions.getOrPut(key) { Session(call) }
    }

    /** The assist state of this call, for the call screen. */
    @WorkerThread
    fun stateFor(call: Call): LiveData<CallAssistState> {
        if (LinphoneUtils.isCallEnding(call.state, true)) return MutableLiveData(CallAssistState())
        return sessionFor(call).state
    }

    @WorkerThread
    fun start(call: Call) {
        if (LinphoneUtils.isCallEnding(call.state, true)) return
        val session = sessionFor(call)
        Log.i("$TAG Starting for call [${call.remoteAddress.asStringUriOnly()}]")
        apply(session, session.model.start(now()))
    }

    @WorkerThread
    fun stop(call: Call) {
        val session = sessions[keyOf(call)] ?: return
        Log.i("$TAG Stopped by the user")
        if (session.alerted) alerter.cancel()
        apply(session, session.model.stop())
    }

    @WorkerThread
    fun setHoldForMe(call: Call, on: Boolean) {
        val session = sessions[keyOf(call)] ?: return
        Log.i("$TAG Hold For Me turned [${if (on) "on" else "off"}] by the user")
        if (session.alerted) alerter.cancel()
        apply(session, session.model.setHoldForMe(on, now()))
    }

    /** A menu button: an RFC 2833 key press, like the keypad (the server clears the buttons when it hears it). */
    @WorkerThread
    fun pressMenuOption(call: Call, digit: Char) {
        if (LinphoneUtils.isCallEnding(call.state)) return
        Log.i("$TAG Menu button pressed, sending DTMF [$digit]")
        call.sendDtmf(digit)
    }

    @WorkerThread
    fun onInfoReceived(call: Call, message: InfoMessage) {
        val content = message.content ?: return
        if (!CallAssistProtocol.isAssistContent(content.type, content.subtype)) return
        val session = sessions[keyOf(call)]
        if (session == null) {
            Log.w("$TAG Assist INFO for a call without a session, ignoring it")
            return
        }
        val event = CallAssistProtocol.parse(content.utf8Text)
        if (event == null) {
            Log.w("$TAG Could not read assist INFO [${content.utf8Text?.take(200)}]")
            return
        }
        if (event !is AssistEvent.Caption) Log.i("$TAG Event [$event]")
        val wasStoppedListening = session.model.state.stoppedListening
        val step = session.model.onEvent(event, now())
        if (wasStoppedListening && !session.model.state.stoppedListening && step.alerts.isEmpty()) {
            // Hold For Me is listening again: take the "stopped listening" alert back
            Log.i("$TAG Hold For Me works again, removing the alert")
            alerter.cancel()
        }
        apply(session, step)
    }

    @WorkerThread
    fun onCallStateChanged(call: Call, state: Call.State) {
        if (!LinphoneUtils.isCallEnding(state, true)) return
        val session = sessions.remove(keyOf(call)) ?: return
        if (session.ended) return
        session.ended = true
        if (session.model.state.holdForMe) Log.i("$TAG Call ended, Hold For Me off")
        session.model.callEnded()
        session.state.postValue(session.model.state)
        // Only calls that rang or vibrated have something to take back (most calls never use call assist)
        if (session.alerted) alerter.cancel()
    }

    @WorkerThread
    private fun apply(session: Session, step: CallAssistModel.Step) {
        for (body in step.send) send(session.call, body)
        for (alert in step.alerts) {
            Log.w("$TAG Alerting the user [$alert]")
            session.alerted = true
            alerter.alert(alert)
        }
        session.state.postValue(session.model.state)
        scheduleTick(session)
    }

    @WorkerThread
    private fun scheduleTick(session: Session) {
        if (session.tickPending || session.ended || !session.model.needsTicks) return
        session.tickPending = true
        coreContext.postOnCoreThreadDelayed({
            session.tickPending = false
            if (!session.ended) apply(session, session.model.onTick(now()))
        }, TICK_MS)
    }

    @WorkerThread
    private fun send(call: Call, body: String) {
        if (LinphoneUtils.isCallEnding(call.state)) return
        val info = call.core.createInfoMessage()
        val content = Factory.instance().createContent()
        content.type = CallAssistProtocol.CONTENT_TYPE
        content.subtype = CallAssistProtocol.CONTENT_SUBTYPE
        content.utf8Text = body
        info.content = content
        val result = call.sendInfoMessage(info)
        if (result != 0) Log.e("$TAG Failed to send INFO [$body]: $result")
    }

    private fun now(): Long = SystemClock.elapsedRealtime()
}
