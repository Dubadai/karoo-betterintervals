package com.daviddokakis.karoointerval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErgPlannerTest {

    private val plan = WorkoutPlan(
        "erg", "erg",
        listOf(
            PlanStep(600, 150, 150),
            PlanStep(300, 300, 300),
            PlanStep(300, 120, 240, ramp = true),
            PlanStep(300, 150, 150, hr = true),
        ),
        ftp = 280,
    )
    private val running = ScreenState(plan = plan, stepIndex = 1, elapsedInStepSec = 30, notStarted = false)
    private fun on(s: ScreenState = running, indoor: Boolean = true, enabled: Boolean = true, recording: Boolean = true) =
        ErgInputs(indoor, enabled, recording, s)
    private fun target(w: Int) = ErgCommand.Target(w)

    @Test fun `holds the interval's target`() {
        assertEquals(target(300), ErgPlanner().next(on(), 0))
    }

    @Test fun `a ramp follows its target second by second`() {
        val p = ErgPlanner()
        assertEquals(target(120), p.next(on(running.copy(stepIndex = 2, elapsedInStepSec = 0)), 0))
        assertEquals(target(180), p.next(on(running.copy(stepIndex = 2, elapsedInStepSec = 150)), 150))
    }

    @Test fun `hands the trainer back unless indoors, on and recording`() {
        val p = ErgPlanner()
        assertEquals(ErgCommand.Release, p.next(on(indoor = false), 0))
        assertEquals(ErgCommand.Release, p.next(on(enabled = false), 0))
        assertEquals(ErgCommand.Release, p.next(on(recording = false), 0))
        assertEquals(ErgCommand.Release, p.next(on(running.copy(notStarted = true), recording = false), 0))
    }

    @Test fun `between workouts and before START mid-ride it holds the When paused watts`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(on(running.copy(notStarted = true)), 0))       // a new workout's start screen
        assertEquals(target(100), p.next(on(ScreenState()), 0))                          // removed, no FTP known
        assertEquals(target(165), p.next(on(ScreenState(profileFtp = 330)), 0))         // removed, the Karoo's FTP
    }

    @Test fun `a finished workout hands the trainer back until the next one starts`() {
        val p = ErgPlanner()
        fun after(s: ScreenState) = p.next(ErgInputs(true, true, true, s, afterFinish = true), 0)
        assertEquals(ErgCommand.Release, p.next(on(running.copy(finished = true)), 0))
        assertEquals(ErgCommand.Release, after(ScreenState()))                            // closed with DONE
        assertEquals(ErgCommand.Release, after(running.copy(notStarted = true)))          // the next one loaded
        assertEquals(target(300), after(running))                                         // and started
    }

    @Test fun `paused spins easy at half FTP`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(on(running.copy(workoutPaused = true)), 0))
        assertEquals(target(140), p.next(on(running.copy(paused = true)), 0))
    }

    @Test fun `recovery has a floor and a fallback`() {
        assertEquals(80, ErgPlanner.recoveryWatts(120))
        assertEquals(100, ErgPlanner.recoveryWatts(null))
    }

    @Test fun `resume climbs from recovery to the target over 10 s`() {
        val p = ErgPlanner()
        p.next(on(running.copy(workoutPaused = true)), 0)
        assertEquals(target(140), p.next(on(), 100))
        assertEquals(target(220), p.next(on(), 105))
        assertEquals(target(300), p.next(on(), 110))
        assertEquals(target(300), p.next(on(), 111))
    }

    @Test fun `a jump during the soft start lands at full target`() {
        val p = ErgPlanner()
        p.next(on(running.copy(workoutPaused = true)), 0)
        p.next(on(), 100)
        assertEquals(target(150), p.next(on(running.copy(stepIndex = 0)), 103))
    }

    @Test fun `a heart-rate step leaves the trainer free`() {
        assertEquals(ErgCommand.Release, ErgPlanner().next(on(running.copy(stepIndex = 3)), 0))
    }

    @Test fun `targets are capped`() {
        assertEquals(315, ErgPlanner.capFor(plan, 280))            // plan top 300 + 5 %
        assertEquals(400, ErgPlanner.capFor(plan.copy(steps = listOf(PlanStep(60, 900, 900))), 200)) // 2 × FTP
        assertEquals(1500, ErgPlanner.capFor(plan.copy(steps = listOf(PlanStep(60, 2000, 2000))), null))
    }

    @Test fun `resends every 2 s, changes at once, a release once`() {
        val pacer = ErgSendPacer()
        assertTrue(pacer.due(target(200), 0))
        assertFalse(pacer.due(target(200), 1_500))
        assertTrue(pacer.due(target(200), 2_000))
        assertTrue(pacer.due(target(210), 3_000))
        assertFalse(pacer.due(target(220), 3_500))        // under a second after the last write
        assertTrue(pacer.due(ErgCommand.Release, 3_600))
        assertFalse(pacer.due(ErgCommand.Release, 9_000))
        assertTrue(pacer.due(target(150), 9_100))
    }

    @Test fun `ERG off for the ride and back on picks the target up again`() {
        val p = ErgPlanner()
        val pacer = ErgSendPacer()
        var now = 0L
        fun step(enabled: Boolean): Pair<ErgCommand, Boolean> {
            val cmd = p.next(on(enabled = enabled), now / 1000)
            val sent = pacer.due(cmd, now)
            now += 1_000
            return cmd to sent
        }
        assertEquals(target(300) to true, step(enabled = true))          // holding
        assertEquals(ErgCommand.Release to true, step(enabled = false))  // off: handed back at once
        assertEquals(ErgCommand.Release to false, step(enabled = false)) // and only once
        assertEquals(target(300) to true, step(enabled = true))          // back on: the target at once
        assertEquals(target(300) to false, step(enabled = true))
        now += 1_000
        assertEquals(target(300) to true, step(enabled = true))          // then the 2 s keep-alive
    }

    // ---- Next step early (lead time) ----------------------------------------------------------

    private fun lead(s: ScreenState, sec: Int = 5) = ErgInputs(true, true, true, s, leadSec = sec)

    @Test fun `off, the trainer changes with the step`() {
        val p = ErgPlanner()
        assertEquals(target(150), p.next(lead(running.copy(stepIndex = 0, elapsedInStepSec = 599), sec = 0), 0))
        assertEquals(target(300), p.next(lead(running.copy(stepIndex = 1, elapsedInStepSec = 0), sec = 0), 1))
    }

    @Test fun `the next step's watts go out the lead time before it`() {
        val p = ErgPlanner()
        assertEquals(target(150), p.next(lead(running.copy(stepIndex = 0, elapsedInStepSec = 594)), 0)) // 6 s left
        assertEquals(target(300), p.next(lead(running.copy(stepIndex = 0, elapsedInStepSec = 595)), 1)) // 5 s left
        assertEquals(target(300), p.next(lead(running.copy(stepIndex = 1, elapsedInStepSec = 0)), 6))   // the step itself
        assertEquals(target(300), p.next(lead(running.copy(stepIndex = 1, elapsedInStepSec = 294)), 7))
    }

    @Test fun `a ramp runs the lead time ahead, and a ramp next starts on time`() {
        val p = ErgPlanner()
        // 300 → ramp 120..240 over 300 s: 5 s before it, the ramp's first watts; inside it, 5 s ahead
        assertEquals(target(120), p.next(lead(running.copy(stepIndex = 1, elapsedInStepSec = 295)), 0))
        assertEquals(target(122), p.next(lead(running.copy(stepIndex = 1, elapsedInStepSec = 299)), 1))
        assertEquals(target(122), p.next(lead(running.copy(stepIndex = 2, elapsedInStepSec = 0)), 2))
        assertEquals(target(182), p.next(lead(running.copy(stepIndex = 2, elapsedInStepSec = 150)), 3))
    }

    @Test fun `no watts early into a heart-rate step, the trainer is handed back on time`() {
        val p = ErgPlanner()
        // The ramp ends at 240 W; the heart-rate step after it has no watts
        assertEquals(target(240), p.next(lead(running.copy(stepIndex = 2, elapsedInStepSec = 298)), 0))
        assertEquals(ErgCommand.Release, p.next(lead(running.copy(stepIndex = 3, elapsedInStepSec = 0)), 1))
    }

    @Test fun `the last step holds to the end`() {
        val p = ErgPlanner()
        val last = plan.copy(steps = listOf(PlanStep(300, 300, 300), PlanStep(120, 100, 160, ramp = true)))
        assertEquals(target(100), p.next(lead(running.copy(plan = last, stepIndex = 0, elapsedInStepSec = 295)), 0))
        assertEquals(target(160), p.next(lead(running.copy(plan = last, stepIndex = 1, elapsedInStepSec = 118)), 1)) // not past its end
        assertEquals(ErgCommand.Release, p.next(lead(running.copy(plan = last, stepIndex = 1, elapsedInStepSec = 120, finished = true)), 2))
    }

    @Test fun `a step shorter than the lead time is passed over`() {
        val short = plan.copy(steps = listOf(PlanStep(60, 150, 150), PlanStep(3, 400, 400), PlanStep(60, 200, 200)))
        assertEquals(200, ErgPlanner.targetAhead(short, 0, 58, 5))   // 2 s of step 1, 3 s of step 2, into step 3
        assertEquals(400, ErgPlanner.targetAhead(short, 0, 56, 5))
        assertEquals(150, ErgPlanner.targetAhead(short, 0, 54, 5))
    }

    // ---- Freeride (sprints) ---------------------------------------------------------------------

    /** 2 min easy, a 12 s freeride sprint, 3 min easy, a 4 s freeride kick, 1 min easy. */
    private val sprints = plan.copy(steps = listOf(
        PlanStep(120, 140, 140), PlanStep(12, 0, 0, free = true), PlanStep(180, 140, 140),
        PlanStep(4, 0, 0, free = true), PlanStep(60, 140, 140),
    ))
    private fun sprint(step: Int, sec: Int) = running.copy(plan = sprints, stepIndex = step, elapsedInStepSec = sec)

    @Test fun `a freeride step hands the trainer back, never ERG 0 W`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(on(sprint(0, 119)), 0))
        assertEquals(ErgCommand.Release, p.next(on(sprint(1, 0)), 1))
        assertEquals(ErgCommand.Release, p.next(on(sprint(1, 11)), 2))
        assertEquals(target(140), p.next(on(sprint(2, 0)), 3)) // back at once: no soft start after a sprint
    }

    @Test fun `with Next step early the road is there before the sprint, and ERG comes back on time`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(lead(sprint(0, 114)), 0)) // 6 s before the sprint
        assertEquals(ErgCommand.Release, p.next(lead(sprint(0, 115)), 1)) // 5 s before
        // Inside the sprint the lead doesn't look ahead: the last 5 s stay free
        assertEquals(ErgCommand.Release, p.next(lead(sprint(1, 7)), 2))
        assertEquals(ErgCommand.Release, p.next(lead(sprint(1, 11)), 3))
        assertEquals(target(140), p.next(lead(sprint(2, 0)), 4))
    }

    @Test fun `a sprint shorter than the lead still gets its road`() {
        val p = ErgPlanner()
        assertEquals(StepMode.Road(), ErgPlanner.modeWithin(sprints, 2, 176, 5)) // the 4 s kick starts in 4 s
        assertNull(ErgPlanner.modeWithin(sprints, 2, 170, 5))                    // in 10 s: not yet
        assertEquals(ErgCommand.Release, p.next(lead(sprint(2, 176)), 0))
        assertEquals(ErgCommand.Release, p.next(lead(sprint(3, 3)), 1))
        assertEquals(target(140), p.next(lead(sprint(4, 0)), 2))
    }

    @Test fun `Resistance mode holds the chosen level on a freeride step, early by the lead too`() {
        val p = ErgPlanner()
        val res = { st: ScreenState, lead: Int -> ErgInputs(true, true, true, st, leadSec = lead, freeResistPct = 30) }
        assertEquals(target(140), p.next(res(sprint(0, 110), 0), 0))
        assertEquals(ErgCommand.Resist(30), p.next(res(sprint(1, 0), 0), 1))
        assertEquals(ErgCommand.Resist(30), p.next(res(sprint(0, 115), 5), 2)) // 5 s before, with a 5 s lead
        assertEquals(target(140), p.next(res(sprint(2, 0), 5), 3)) // ERG back as the sprint ends
    }

    @Test fun `a resistance level is sent once, again when it changes`() {
        val pacer = ErgSendPacer()
        assertTrue(pacer.due(ErgCommand.Resist(30), 0))
        assertFalse(pacer.due(ErgCommand.Resist(30), 5_000))
        assertTrue(pacer.due(ErgCommand.Resist(40), 6_000))
        assertTrue(pacer.due(ErgCommand.Release, 7_000))
        assertTrue(pacer.due(ErgCommand.Resist(40), 8_000))
    }

    // ---- Each step its own mode (tags in the step's words) ---------------------------------------

    /**
     * 2 min ERG, a sprint tagged #RES 30#, 2 min ERG, a sprint tagged #ROAD#, a climb tagged #ROAD 4#
     * at 250 W (a guide), an untagged sprint, 1 min ERG.
     */
    private val mixed = plan.copy(steps = listOf(
        PlanStep(120, 140, 140), PlanStep(12, 0, 0, free = true, mode = StepMode.Resist(30)),
        PlanStep(120, 140, 140), PlanStep(12, 0, 0, free = true, mode = StepMode.Road()),
        PlanStep(300, 250, 250, mode = StepMode.Road(4f)), PlanStep(10, 0, 0, free = true), PlanStep(60, 140, 140),
    ))
    private fun mixed(step: Int, sec: Int, lead: Int = 0, freeResist: Int = 0) =
        ErgInputs(true, true, true, running.copy(plan = mixed, stepIndex = step, elapsedInStepSec = sec), leadSec = lead, freeResistPct = freeResist)

    @Test fun `each step switches the trainer to its own mode, no hands needed`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(mixed(0, 60), 0)); assertNull(p.mode)
        assertEquals(ErgCommand.Resist(30), p.next(mixed(1, 0), 1)); assertEquals(StepMode.Resist(30), p.mode)
        assertEquals(target(140), p.next(mixed(2, 0), 2))
        assertEquals(ErgCommand.Release, p.next(mixed(3, 0), 3)); assertEquals(StepMode.Road(), p.mode) // #ROAD#: the flat road
        // A tag on a power step: the trainer rides the slope, the 250 W are only a guide
        assertEquals(ErgCommand.Road(4f), p.next(mixed(4, 100), 4)); assertEquals("ROAD 4%", p.mode?.mark)
        assertEquals(ErgCommand.Release, p.next(mixed(5, 0), 5))                       // untagged: the setting, Road
        assertEquals(ErgCommand.Resist(40), p.next(mixed(5, 0, freeResist = 40), 6))   // untagged: the setting, 40 %
        assertEquals(target(140), p.next(mixed(6, 0), 7)); assertNull(p.mode)
    }

    @Test fun `a tag beats the Freeride steps setting`() {
        assertEquals(ErgCommand.Release, ErgPlanner().next(mixed(3, 5, freeResist = 30), 0))
        assertEquals(ErgCommand.Road(4f), ErgPlanner().next(mixed(4, 5, freeResist = 30), 0))
    }

    @Test fun `with Next step early ERG hands over to the next mode early, a mode changes to the next on time`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(mixed(0, 114, lead = 5), 0))
        assertEquals(ErgCommand.Resist(30), p.next(mixed(0, 115, lead = 5), 1)) // 5 s before the sprint
        // The #ROAD# sprint, then the #ROAD 4# climb: no ERG between, so the slope comes on time
        assertEquals(ErgCommand.Release, p.next(mixed(3, 9, lead = 5), 2))
        assertEquals(ErgCommand.Road(4f), p.next(mixed(4, 0, lead = 5), 3))
        // The climb, then an untagged sprint: still the climb to its end
        assertEquals(ErgCommand.Road(4f), p.next(mixed(4, 298, lead = 5), 4))
        // The sprint, then ERG: ERG comes back on time, never early
        assertEquals(ErgCommand.Release, p.next(mixed(5, 8, lead = 5), 5))
        assertEquals(target(140), p.next(mixed(6, 0, lead = 5), 6))
    }

    @Test fun `a tag on a heart-rate step rides that mode, without one the trainer is handed back`() {
        val hrPlan = plan.copy(steps = listOf(PlanStep(300, 150, 150, hr = true, mode = StepMode.Road(2f)), PlanStep(300, 150, 150, hr = true)))
        val p = ErgPlanner()
        assertEquals(ErgCommand.Road(2f), p.next(on(running.copy(plan = hrPlan, stepIndex = 0)), 0))
        assertEquals(ErgCommand.Release, p.next(on(running.copy(plan = hrPlan, stepIndex = 1)), 1))
        assertNull(p.mode)
    }

    @Test fun `a slope is sent once, again when it changes`() {
        val pacer = ErgSendPacer()
        assertTrue(pacer.due(ErgCommand.Road(4f), 0))
        assertFalse(pacer.due(ErgCommand.Road(4f), 5_000))
        assertTrue(pacer.due(ErgCommand.Road(6f), 6_000))
        assertTrue(pacer.due(ErgCommand.Resist(30), 6_500))
    }

    @Test fun `paused and before START there is no lead, the When paused watts`() {
        val p = ErgPlanner()
        assertEquals(target(140), p.next(lead(running.copy(stepIndex = 0, elapsedInStepSec = 598, workoutPaused = true)), 0))
        assertEquals(target(140), p.next(lead(running.copy(notStarted = true)), 1))
    }
}
