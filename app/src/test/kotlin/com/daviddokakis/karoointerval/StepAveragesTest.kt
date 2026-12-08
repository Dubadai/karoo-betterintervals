package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepAveragesTest {
    @Test fun `each interval averages its own samples`() {
        val a = StepAverages()
        a.power(0, 340.0); a.power(0, 350.0); a.heartRate(0, 160); a.heartRate(0, 164)
        a.power(1, 150.0); a.heartRate(1, 165); a.cadence(1, 90)
        assertEquals(StepAverages.Avg(345, 162, null, 2), a.of(0))
        assertEquals(StepAverages.Avg(150, 165, 90, 1), a.of(1))
        assertNull(a.of(2))
    }

    @Test fun `an interval ridden again shows its latest pass`() {
        val a = StepAverages()
        a.power(4, 100.0)
        a.power(5, 300.0)
        a.power(4, 200.0) // jumped back
        assertEquals(200, a.of(4)?.watts)
        assertEquals(300, a.of(5)?.watts) // still there until ridden again
        a.power(5, 320.0)
        assertEquals(320, a.of(5)?.watts)
    }

    @Test fun `samples on one interval in a row add up, whatever the order`() {
        val a = StepAverages()
        a.heartRate(3, 150); a.power(3, 200.0); a.heartRate(3, 152); a.power(3, 210.0)
        assertEquals(StepAverages.Avg(205, 151, null, 2), a.of(3))
    }

    @Test fun `reset forgets every interval`() {
        val a = StepAverages()
        a.power(0, 100.0)
        a.reset()
        assertNull(a.of(0))
        assertEquals(emptyMap<Int, StepAverages.Avg>(), a.all())
    }

    @Test fun `a set's power is its work intervals', weighted by time, and its heart rate all of them`() {
        val on1 = StepAverages.Avg(340, 160, null, 30)
        val off1 = StepAverages.Avg(170, 162, null, 15)
        val on2 = StepAverages.Avg(350, 166, null, 30)
        val off2 = StepAverages.Avg(160, 168, null, 15)
        val set = StepAverages.ofSet(listOf(on1, off1, on2, off2), listOf(on1, on2))!!
        assertEquals(345, set.watts)
        assertEquals(164, set.hr) // (160·30 + 162·15 + 166·30 + 168·15) / 90 = 163.7
        assertEquals(90, set.seconds)
        assertNull(StepAverages.ofSet(emptyList(), emptyList()))
    }
}
