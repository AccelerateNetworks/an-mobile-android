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
package org.linphone.contacts

import android.app.ActivityManager.RunningAppProcessInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PresencePausePolicyTest {
    @Test
    fun foregroundServiceKeepsTheGrace() {
        assertEquals(60_000L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, 60_000L))
        assertEquals(60_000L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_FOREGROUND, 60_000L))
    }

    @Test
    fun aProcessAndroidMayCacheOrCutOffPausesAtOnce() {
        assertEquals(0L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_CACHED, 60_000L))
        assertEquals(0L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_SERVICE, 60_000L))
        assertEquals(0L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE, 60_000L))
        assertEquals(0L, PresencePausePolicy.delayMs(RunningAppProcessInfo.IMPORTANCE_VISIBLE, 60_000L))
    }
}
