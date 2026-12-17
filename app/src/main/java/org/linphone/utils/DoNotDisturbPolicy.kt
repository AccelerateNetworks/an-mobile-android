/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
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
package org.linphone.utils

/**
 * Pure policy decisions for Do Not Disturb (feat/22), mirroring iOS DoNotDisturbPolicy.
 */
object DoNotDisturbPolicy {
    enum class IncomingCallAction {
        RING,
        DECLINE_BUSY
    }

    fun incomingCallAction(doNotDisturb: Boolean, isIncomingRingingState: Boolean): IncomingCallAction {
        if (!doNotDisturb || !isIncomingRingingState) return IncomingCallAction.RING
        return IncomingCallAction.DECLINE_BUSY
    }

    /** Do Not Disturb overrides auto-answer (decision 3.5). */
    fun shouldAutoAnswer(doNotDisturb: Boolean, autoAnswerEnabled: Boolean): Boolean {
        return !doNotDisturb && autoAnswerEnabled
    }

    /** Message notifications still arrive while Do Not Disturb is on, but silently (decision 3.3). */
    fun playsMessageSound(doNotDisturb: Boolean): Boolean {
        return !doNotDisturb
    }

    /** Active and held calls are unaffected when Do Not Disturb is toggled on (decision 3.4). */
    fun affectsExistingCall(): Boolean = false
}
