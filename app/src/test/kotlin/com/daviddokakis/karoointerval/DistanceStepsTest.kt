package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Test

class DistanceStepsTest {
    private val eps = 1e-9

    @Test fun speedTimesTheTimeSinceTheLastReading() {
        val s = DistanceSteps()
        assertEquals(0.0, s.next(9.5, 1_000), eps) // first reading: nothing yet
        assertEquals(9.5, s.next(9.5, 2_000), eps)
        assertEquals(4.5, s.next(9.0, 2_500), eps)
        assertEquals(10.0, s.next(10.0, 3_500), eps)
    }

    @Test fun noSpeedNoDistance() {
        val s = DistanceSteps()
        s.next(null, 1_000)
        assertEquals(0.0, s.next(null, 2_000), eps)
        assertEquals(0.0, s.next(0.0, 3_000), eps)
        assertEquals(8.0, s.next(8.0, 4_000), eps)
    }

    @Test fun nothingAfterAGapThenOnAsBefore() {
        val s = DistanceSteps()
        s.next(9.0, 1_000)
        assertEquals(0.0, s.next(9.0, 10_000), eps) // 9 s without readings
        assertEquals(9.0, s.next(9.0, 11_000), eps)
        s.reset()
        assertEquals(0.0, s.next(9.0, 12_000), eps)
        assertEquals(9.0, s.next(9.0, 13_000), eps)
    }

    @Test fun aGlitchInTheSpeedIsCapped() {
        val s = DistanceSteps()
        s.next(9.0, 0)
        assertEquals(30.0, s.next(400.0, 1_000), eps)
        assertEquals(0.0, s.next(-5.0, 2_000), eps)
    }

    @Test fun aRideAddsUpToItsAverageSpeed() {
        // 5 Dec: 75 min at ~34 km/h came out 25.3 km from the trainer's count; by speed it is ~42 km
        val s = DistanceSteps()
        var total = 0.0
        for (i in 0..4_500) total += s.next(9.32, i * 1_000L + (i % 3) * 40L)
        assertEquals(9.32 * 4_500, total, 1.0)
    }
}
