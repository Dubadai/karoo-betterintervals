package com.daviddokakis.karoointerval

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StepSetsTest {
    private fun steps(json: String) = JSONArray(json)

    private val warmup = """{"duration":600,"warmup":true,"power":{"value":55,"units":"%ftp"}}"""
    private val cooldown = """{"duration":300,"cooldown":true,"power":{"value":50,"units":"%ftp"}}"""
    private val pair = """[{"duration":30,"text":"ON hard","power":{"value":120,"units":"%ftp"}},{"duration":15,"text":"Breathe","power":{"value":50,"units":"%ftp"}}]"""

    @Test fun aRepeatBlockIsOneSet() {
        val sets = stepSets(steps("""[$warmup,{"text":"Main set 8x","reps":8,"steps":$pair},$cooldown]"""), 18)
        assertEquals(listOf(StepSet(first = 1, perRep = 2, reps = 8, name = "Main set")), sets)
        assertEquals(16, sets[0].last)
    }

    @Test fun setsFollowEachOther() {
        val sets = stepSets(steps("""[$warmup,{"reps":3,"steps":$pair},{"duration":180,"power":{"value":55,"units":"%ftp"}},{"text":"Set 2 3x","reps":3,"steps":$pair},$cooldown]"""), 15)
        assertEquals(listOf(StepSet(1, 2, 3, null), StepSet(8, 2, 3, "Set 2")), sets)
    }

    @Test fun aOneStepBlockIsNotASet() {
        assertEquals(emptyList<StepSet>(), stepSets(steps("""[$warmup,{"reps":1,"steps":[{"duration":60,"power":{"value":90,"units":"%ftp"}}]}]"""), 2))
    }

    @Test fun noSetsWhenTheyDoNotLineUpWithThePlan() {
        assertEquals(emptyList<StepSet>(), stepSets(steps("""[$warmup,{"reps":8,"steps":$pair}]"""), 99))
    }

    @Test fun roundsAndMembership() {
        val set = StepSet(first = 1, perRep = 2, reps = 8, name = null)
        assertEquals(1, set.roundOf(1))
        assertEquals(1, set.roundOf(2))
        assertEquals(3, set.roundOf(5))
        assertEquals(8, set.roundOf(16))
        assertTrue(16 in set)
        assertFalse(17 in set)
        assertFalse(0 in set)
    }
}
