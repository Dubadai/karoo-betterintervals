package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Test

class DistanceStepsTest {
    private val eps = 1e-9

    @Test fun trainerCountGivesTheMetresBetweenReadings() {
        val s = DistanceSteps()
        assertEquals(0.0, s.next(120, 9.5, 1_000), eps) // first reading: the baseline
        assertEquals(10.0, s.next(130, 9.5, 2_000), eps)
        assertEquals(9.0, s.next(139, 9.5, 3_000), eps)
        assertEquals(0.0, s.next(139, 0.0, 4_000), eps) // standing still
    }

    @Test fun withoutACountSpeedTimesTime() {
        val s = DistanceSteps()
        assertEquals(0.0, s.next(null, 8.0, 1_000), eps)
        assertEquals(8.0, s.next(null, 8.0, 2_000), eps)
        assertEquals(4.5, s.next(null, 9.0, 2_500), eps)
        assertEquals(0.0, s.next(null, null, 3_500), eps)
    }

    @Test fun noJumpAfterAGapOrReset() {
        val s = DistanceSteps()
        s.next(100, 9.0, 1_000)
        assertEquals(0.0, s.next(200, 9.0, 10_000), eps) // 9 s without readings
        assertEquals(9.0, s.next(209, 9.0, 11_000), eps)
        s.reset()
        assertEquals(0.0, s.next(250, 9.0, 12_000), eps)
        assertEquals(10.0, s.next(260, 9.0, 13_000), eps)
    }

    @Test fun countGoingBackOrGlitchAddsNothing() {
        val s = DistanceSteps()
        s.next(500, 9.0, 1_000)
        assertEquals(0.0, s.next(3, 9.0, 2_000), eps) // trainer restarted its count
        assertEquals(10.0, s.next(13, 9.0, 3_000), eps)
        assertEquals(0.0, s.next(5_000, 9.0, 4_000), eps) // 5 km in a second
        assertEquals(9.0, s.next(5_009, 9.0, 5_000), eps)
    }

    @Test fun aCountThatMovesInJumpsIsCountedWhole() {
        // The original Tacx NEO: readings every second, the count moving ~96 m every 10 s (34.6 km/h)
        val s = DistanceSteps()
        var total = 0.0
        var count = 1_000L
        s.next(count, 9.6, 0)
        for (sec in 1..60) {
            if (sec % 10 == 0) count += 96
            total += s.next(count, 9.6, sec * 1_000L)
        }
        assertEquals(576.0, total, eps) // 6 jumps of 96 m
    }

    @Test fun aJumpTooFastForTheTimeSinceTheLastMoveIsAGlitch() {
        val s = DistanceSteps()
        s.next(1_000, 9.0, 0)
        assertEquals(0.0, s.next(1_000, 9.0, 1_000), eps)
        assertEquals(0.0, s.next(1_400, 9.0, 2_000), eps) // 400 m in 2 s
        assertEquals(10.0, s.next(1_410, 9.0, 3_000), eps)
    }
}
