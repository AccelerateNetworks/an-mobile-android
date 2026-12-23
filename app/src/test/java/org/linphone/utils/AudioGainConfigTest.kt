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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for user-adjustable call audio gain bounds, formatting, SeekBar mapping,
 * and one-time default mic gain seeding (#38).
 * Mirrors `AudioGainConfigTests.swift` on iOS.
 */
class AudioGainConfigTest {
    @Test
    fun defaultsAndBoundsAreConsistent() {
        assertEquals(6f, AudioGainConfig.DEFAULT_MIC_GAIN_DB)
        assertEquals(0f, AudioGainConfig.DEFAULT_SPEAKER_GAIN_DB)
        assertEquals(-12f, AudioGainConfig.MIN_GAIN_DB)
        assertEquals(12f, AudioGainConfig.MAX_GAIN_DB)
    }

    @Test
    fun seedDefaultMicGainIfUnsetSeedsOnceAndPreservesUserOverride() {
        var storedGain: Float? = null

        val seeded = AudioGainConfig.seedDefaultMicGainIfUnset(
            hasEntry = { storedGain != null },
            setMicGain = { storedGain = it }
        )
        assertTrue(seeded)
        assertEquals(6f, storedGain)

        // User drags mic slider to -3 dB; subsequent cold starts must preserve it
        storedGain = -3f
        val reseeded = AudioGainConfig.seedDefaultMicGainIfUnset(
            hasEntry = { storedGain != null },
            setMicGain = { storedGain = it }
        )
        assertFalse(reseeded)
        assertEquals(-3f, storedGain)
    }

    @Test
    fun clampGainDbRoundsAndBoundsIncludingNonFiniteValues() {
        assertEquals(-12f, AudioGainConfig.clampGainDb(-99f))
        assertEquals(12f, AudioGainConfig.clampGainDb(42f))
        assertEquals(6f, AudioGainConfig.clampGainDb(5.6f))
        assertEquals(-3f, AudioGainConfig.clampGainDb(-3.2f))
        assertEquals(0f, AudioGainConfig.clampGainDb(Float.NaN))
        assertEquals(0f, AudioGainConfig.clampGainDb(Float.POSITIVE_INFINITY))
        assertEquals(0f, AudioGainConfig.clampGainDb(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun formatGainDbFormatsPositiveZeroAndNegativeValues() {
        assertEquals("+6 dB", AudioGainConfig.formatGainDb(6f))
        assertEquals("+12 dB", AudioGainConfig.formatGainDb(25f))
        assertEquals("0 dB", AudioGainConfig.formatGainDb(0f))
        assertEquals("0 dB", AudioGainConfig.formatGainDb(-0.0f))
        assertEquals("-6 dB", AudioGainConfig.formatGainDb(-6f))
        assertEquals("-12 dB", AudioGainConfig.formatGainDb(-50f))
    }

    @Test
    fun sliderProgressRoundTripsAcrossFullRange() {
        for (db in -12..12) {
            val progress = AudioGainConfig.dbToSliderProgress(db.toFloat())
            assertEquals(db.toFloat(), AudioGainConfig.sliderProgressToDb(progress))
        }
        assertEquals(0, AudioGainConfig.dbToSliderProgress(-20f))
        assertEquals(24, AudioGainConfig.dbToSliderProgress(30f))
        assertEquals(-12f, AudioGainConfig.sliderProgressToDb(-5))
        assertEquals(12f, AudioGainConfig.sliderProgressToDb(99))
    }
}
