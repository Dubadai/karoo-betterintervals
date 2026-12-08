package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Test

class DistanceStepsTest {
    private val eps = 1e-9
    private val beat = DistanceSteps.BEAT_MS

    @Test fun eachBeatIsTheNewestSpeedTimesTheBeat() {
        val s = DistanceSteps()
        assertEquals(4.75, s.next(9.5, 1_000, 1_000), eps)
        assertEquals(4.75, s.next(9.5, 1_000, 1_500), eps) // the same reading, half a second on
        assertEquals(4.5, s.next(9.0, 1_900, 2_000), eps)
    }

    @Test fun noSpeedNoDistance() {
        val s = DistanceSteps()
        assertEquals(0.0, s.next(null, null, 1_000), eps)
        assertEquals(0.0, s.next(0.0, 1_500, 1_500), eps)
        assertEquals(4.0, s.next(8.0, 2_000, 2_000), eps)
    }

    @Test fun aPauseInTheTrainersPagesCostsNothing() {
        val s = DistanceSteps()
        s.next(9.0, 0, 0)
        // 8 s without a new reading: the last speed carries on
        for (t in 500L..8_000L step beat) assertEquals(4.5, s.next(9.0, 0, t), eps)
        assertEquals("17 beats, 13 on a held speed, 0 without", s.drain())
    }

    @Test fun aTrainerGoneLongerThanTheHoldAddsNothing() {
        val s = DistanceSteps()
        s.next(9.0, 0, 0)
        assertEquals(4.5, s.next(null, null, DistanceSteps.HOLD_MS), eps)
        assertEquals(0.0, s.next(null, null, DistanceSteps.HOLD_MS + beat), eps)
        assertEquals(4.0, s.next(8.0, 20_000, 20_000), eps) // back
    }

    @Test fun anOlderReadingNeverReplacesANewerSpeed() {
        val s = DistanceSteps()
        s.next(10.0, 2_000, 2_000)
        assertEquals(5.0, s.next(4.0, 1_000, 2_500), eps)
    }

    @Test fun aGlitchInTheSpeedIsCapped() {
        val s = DistanceSteps()
        assertEquals(15.0, s.next(400.0, 0, 0), eps)
        assertEquals(0.0, s.next(-5.0, 500, 500), eps)
    }

    @Test fun aRideAddsUpToItsAverageSpeed() {
        // 8 Dec: 63 min at ~31 km/h by speed came out 26.9 km against 32.7 km
        val s = DistanceSteps()
        var total = 0.0
        val beats = 3_800 * 1_000 / beat
        for (i in 0 until beats) {
            val t = i * beat
            // a reading about every 0.5–1 s, now and then nothing new for 3 s
            val readingAt = if (i % 40 in 34..39) t - (i % 40 - 33) * beat else t - (i % 2) * 250
            total += s.next(8.61, readingAt, t)
        }
        assertEquals(8.61 * 3_800, total, 1.0)
    }
}
