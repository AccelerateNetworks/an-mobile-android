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
package org.linphone.utils

import kotlin.math.roundToInt

/**
 * Shared bounds, defaults, and formatting for user-adjustable call audio gains (#38).
 * Kept consistent across Android and iOS (`AudioGainConfig` in `SettingsViewModel.swift`).
 */
object AudioGainConfig {
    const val MIN_GAIN_DB: Float = -12f
    const val MAX_GAIN_DB: Float = 12f
    const val DEFAULT_MIC_GAIN_DB: Float = 6f
    const val DEFAULT_SPEAKER_GAIN_DB: Float = 0f
    const val SLIDER_MAX_PROGRESS: Int = 24
    const val SOUND_SECTION: String = "sound"
    const val MIC_GAIN_KEY: String = "mic_gain_db"

    /**
     * Seeds [DEFAULT_MIC_GAIN_DB] once for existing installs whose user config has no
     * `[sound] mic_gain_db` entry yet. Leaves any previously saved value untouched so user
     * adjustments survive cold starts (#38).
     */
    fun seedDefaultMicGainIfUnset(hasEntry: () -> Boolean, setMicGain: (Float) -> Unit): Boolean {
        if (hasEntry()) {
            return false
        }
        setMicGain(DEFAULT_MIC_GAIN_DB)
        return true
    }

    fun clampGainDb(raw: Float): Float {
        if (raw.isNaN() || raw.isInfinite()) {
            return 0f
        }
        val rounded = raw.roundToInt().toFloat()
        return rounded.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
    }

    fun formatGainDb(raw: Float): String {
        val db = clampGainDb(raw).roundToInt()
        return if (db > 0) "+$db dB" else "$db dB"
    }

    fun dbToSliderProgress(raw: Float): Int {
        val db = clampGainDb(raw).roundToInt()
        return (db - MIN_GAIN_DB.toInt()).coerceIn(0, SLIDER_MAX_PROGRESS)
    }

    fun sliderProgressToDb(progress: Int): Float {
        val clamped = progress.coerceIn(0, SLIDER_MAX_PROGRESS)
        return (clamped + MIN_GAIN_DB.toInt()).toFloat()
    }
}
