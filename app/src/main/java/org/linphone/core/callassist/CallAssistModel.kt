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

enum class AssistStatus {
    OFF,
    STARTING,
    ACTIVE,
    UNAVAILABLE
}

/** What the user must be told even with the screen off. */
enum class AssistAlert {
    PERSON,
    STOPPED_LISTENING
}

data class CaptionLine(val text: String, val partial: Boolean)

data class CallAssistState(
    val status: AssistStatus = AssistStatus.OFF,
    val captions: List<CaptionLine> = emptyList(),
    val menu: List<MenuOption> = emptyList(),
    val holdForMe: Boolean = false,
    // Last Hold For Me state the server told us; null until it answers
    val holdState: HoldState? = null,
    // Why the server turned Hold For Me off by itself ("you_spoke"), shown until it is turned on again
    val holdOffReason: String? = null,
    // Set when Hold For Me failed or went quiet; cleared when it works again or the user turns it off
    val stoppedListening: Boolean = false
) {
    val panelVisible: Boolean
        get() = status != AssistStatus.OFF
}

/**
 * Pure state machine for one call's assist session (no Android, no SDK: unit tested).
 * Every method returns what must be sent to the server and what must be alerted.
 */
class CallAssistModel {
    companion object {
        const val START_TIMEOUT_MS = 6_000L
        const val HEARTBEAT_TIMEOUT_MS = 25_000L
        const val MAX_CAPTION_LINES = 3
    }

    data class Step(val send: List<String> = emptyList(), val alerts: List<AssistAlert> = emptyList())

    var state = CallAssistState()
        private set

    private var startRequestedAt = 0L
    private var lastHoldEventAt = 0L

    /** True while a timer is needed: waiting for "started" or watching Hold For Me's heartbeat. */
    val needsTicks: Boolean
        get() = state.status == AssistStatus.STARTING || (state.status == AssistStatus.ACTIVE && state.holdForMe)

    fun start(now: Long): Step {
        if (state.status == AssistStatus.STARTING || state.status == AssistStatus.ACTIVE) return Step()
        startRequestedAt = now
        state = CallAssistState(status = AssistStatus.STARTING)
        return Step(send = listOf(CallAssistProtocol.ASSIST_START))
    }

    fun stop(): Step {
        // Also after "unavailable": a server that answers late must not keep listening (the server ignores unknown stops)
        val wasOn = state.status != AssistStatus.OFF
        state = CallAssistState()
        return if (wasOn) Step(send = listOf(CallAssistProtocol.ASSIST_STOP)) else Step()
    }

    fun setHoldForMe(on: Boolean, now: Long): Step {
        if (state.status != AssistStatus.ACTIVE || on == state.holdForMe) return Step()
        lastHoldEventAt = now
        state = state.copy(holdForMe = on, holdState = null, stoppedListening = false, holdOffReason = null)
        return Step(send = listOf(if (on) CallAssistProtocol.HOLD_FOR_ME_ON else CallAssistProtocol.HOLD_FOR_ME_OFF))
    }

    /** The call is over: nothing to send (the dialog is gone), just forget everything. */
    fun callEnded() {
        state = CallAssistState()
    }

    fun onEvent(event: AssistEvent, now: Long): Step {
        if (state.status == AssistStatus.OFF) return Step() // late event after the user closed the panel
        return when (event) {
            is AssistEvent.Started -> {
                state = state.copy(status = AssistStatus.ACTIVE)
                Step()
            }
            is AssistEvent.Stopped -> {
                val alerts = if (state.holdForMe) listOf(AssistAlert.STOPPED_LISTENING) else emptyList()
                state = CallAssistState(status = AssistStatus.UNAVAILABLE, captions = state.captions)
                Step(alerts = alerts)
            }
            is AssistEvent.Caption -> {
                if (state.status == AssistStatus.STARTING) state = state.copy(status = AssistStatus.ACTIVE)
                state = state.copy(captions = addCaption(state.captions, event))
                Step()
            }
            is AssistEvent.Menu -> {
                if (state.status == AssistStatus.STARTING) state = state.copy(status = AssistStatus.ACTIVE)
                state = state.copy(menu = event.options.distinctBy { it.digit })
                Step()
            }
            is AssistEvent.Hold -> onHold(event, now)
        }
    }

    private fun onHold(event: AssistEvent.Hold, now: Long): Step {
        lastHoldEventAt = now
        if (state.status == AssistStatus.STARTING) state = state.copy(status = AssistStatus.ACTIVE)
        return when (event.state) {
            null -> Step()
            HoldState.PERSON -> {
                // The server turns Hold For Me off itself: no more heartbeats from here
                val wasWaiting = state.holdForMe
                state = state.copy(holdForMe = false, holdState = HoldState.PERSON, stoppedListening = false)
                Step(alerts = if (wasWaiting) listOf(AssistAlert.PERSON) else emptyList())
            }
            HoldState.OFF -> {
                val reason = if (state.holdForMe) event.reason else null
                state = state.copy(holdForMe = false, holdState = null, stoppedListening = false, holdOffReason = reason)
                Step()
            }
            HoldState.FAILED -> {
                if (!state.holdForMe) return Step()
                // Repeats on every heartbeat while broken: alert on the way in only
                val alert = !state.stoppedListening
                state = state.copy(holdState = HoldState.FAILED, stoppedListening = true)
                Step(alerts = if (alert) listOf(AssistAlert.STOPPED_LISTENING) else emptyList())
            }
            else -> {
                if (!state.holdForMe) return Step()
                state = state.copy(holdState = event.state, stoppedListening = false)
                Step()
            }
        }
    }

    fun onTick(now: Long): Step {
        if (state.status == AssistStatus.STARTING && now - startRequestedAt >= START_TIMEOUT_MS) {
            state = state.copy(status = AssistStatus.UNAVAILABLE)
            return Step()
        }
        if (state.status == AssistStatus.ACTIVE && state.holdForMe && !state.stoppedListening &&
            now - lastHoldEventAt >= HEARTBEAT_TIMEOUT_MS
        ) {
            // We can't trust it any more: say so and switch it off on both ends
            state = state.copy(holdForMe = false, holdState = HoldState.FAILED, stoppedListening = true)
            return Step(send = listOf(CallAssistProtocol.HOLD_FOR_ME_OFF), alerts = listOf(AssistAlert.STOPPED_LISTENING))
        }
        return Step()
    }

    private fun addCaption(lines: List<CaptionLine>, caption: AssistEvent.Caption): List<CaptionLine> {
        val kept = if (lines.lastOrNull()?.partial == true) lines.dropLast(1) else lines
        if (caption.text.isEmpty()) return kept
        return (kept + CaptionLine(caption.text, caption.partial)).takeLast(MAX_CAPTION_LINES)
    }
}
