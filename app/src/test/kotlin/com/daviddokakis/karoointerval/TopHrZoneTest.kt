package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Settings › Top row › Heart rate in its zone colour: which colour sits behind the top row's heart rate. */
class TopHrZoneTest {
    private val zones = listOf(0..119, 120..137, 138..151, 152..164, 165..220)
    private val s = ScreenState(heartRate = 132, hrZones = zones)

    @Test fun `each zone gets the Karoo's colour for five zones`() {
        val picks = listOf(R.color.karoo_hr_c1, R.color.karoo_hr_c2, R.color.karoo_hr_c3, R.color.karoo_hr_c4, R.color.karoo_hr_c6)
        listOf(100, 132, 145, 160, 180).forEachIndexed { i, bpm ->
            assertEquals(picks[i], s.copy(heartRate = bpm).topHrZoneColor)
        }
    }

    @Test fun `above the top zone stays in it`() {
        assertEquals(R.color.karoo_hr_c6, s.copy(heartRate = 230).topHrZoneColor)
    }

    @Test fun `off, no zones or no reading, plain`() {
        assertNull(s.copy(hrZoneTop = false).topHrZoneColor)
        assertNull(s.copy(hrZones = emptyList()).topHrZoneColor)
        assertNull(s.copy(heartRate = null).topHrZoneColor)
    }

    @Test fun `on by default, centred tiles off by default`() {
        assertEquals(true, ScreenState().hrZoneTop)
        assertEquals(false, ScreenState().tilesCentred)
    }

    @Test fun `a heart-rate step puts power at the top, plain`() {
        val hrPlan = WorkoutPlan(id = "hr", name = "HR", steps = listOf(PlanStep(240, 164, 164, hr = true)), ftp = 280)
        assertNull(s.copy(plan = hrPlan, stepIndex = 0).topHrZoneColor)
    }
}
