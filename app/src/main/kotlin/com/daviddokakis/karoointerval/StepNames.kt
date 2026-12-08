package com.daviddokakis.karoointerval

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** The workout's steps as the plan has them (intervals.icu `workout_doc`): repeats written out, steps without a time left out. */
fun leafSteps(steps: JSONArray): List<JSONObject> = buildList {
    for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: continue
        val children = step.optJSONArray("steps")
        if (children != null) repeat(step.optInt("reps", 1).coerceAtLeast(1)) { addAll(leafSteps(children)) }
        else if (step.optInt("duration", 0) > 0) add(step)
    }
}

/** The event's steps, one per plan step, or null when they don't line up with the plan. */
fun leafStepsOf(event: JSONObject?, plan: WorkoutPlan): List<JSONObject>? =
    event?.optJSONObject("workout_doc")?.optJSONArray("steps")?.let { leafSteps(it) }?.takeIf { it.size == plan.steps.size }

/**
 * A repeat block as the plan runs it: [reps] rounds of [perRep] steps, from plan step [first].
 * [name] is the block's words ("Main set" from "Main set 8x"), if it has any.
 */
data class StepSet(val first: Int, val perRep: Int, val reps: Int, val name: String?) {
    val size: Int get() = perRep * reps
    val last: Int get() = first + size - 1
    operator fun contains(step: Int) = step in first..last
    /** The round (from 1) a plan step is in. */
    fun roundOf(step: Int) = (step - first) / perRep + 1
}

/**
 * The workout's repeat blocks (`workout_doc` steps with `reps` and `steps`) that hold two or more
 * steps in all, at the top level (a block inside a block counts as part of its parent). Empty when
 * the blocks don't line up with the plan's [planSize] steps.
 */
fun stepSets(steps: JSONArray, planSize: Int): List<StepSet> {
    val out = mutableListOf<StepSet>()
    var at = 0
    for (k in 0 until steps.length()) {
        val step = steps.optJSONObject(k) ?: continue
        val children = step.optJSONArray("steps")
        if (children != null) {
            val perRep = leafSteps(children).size
            val reps = step.optInt("reps", 1).coerceAtLeast(1)
            if (perRep * reps >= 2) {
                val name = step.optString("text").replace(Regex("""\s*\d+\s*[xX]$"""), "").trim().takeIf { it.isNotBlank() }
                out += StepSet(at, perRep, reps, name)
            }
            at += perRep * reps
        } else if (step.optInt("duration", 0) > 0) {
            at++
        }
    }
    return if (at == planSize) out else emptyList()
}

/** An interval's name: the coach's words, Warm-up / Cool-down, else its zone's name (Heart rate for a heart-rate step). */
fun Context.stepName(json: JSONObject?, st: PlanStep, ftp: Int?): String {
    val za = if (st.hr) null else Zones.zoneOf(st.startWatts, ftp)
    val zb = if (st.hr) null else Zones.zoneOf(st.endWatts, ftp)
    return when {
        json != null && json.optString("text").isNotBlank() -> json.optString("text").trim()
        json?.optBoolean("warmup") == true -> getString(R.string.warm_up)
        json?.optBoolean("cooldown") == true -> getString(R.string.cool_down)
        za != null -> getString(WorkoutDetailsActivity.ZONE_NAMES[maxOf(za, zb ?: za) - 1])
        else -> getString(R.string.heart_rate)
    }
}
