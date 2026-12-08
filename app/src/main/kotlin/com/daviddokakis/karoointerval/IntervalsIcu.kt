package com.daviddokakis.karoointerval

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.roundToInt

/** A planned workout as listed by intervals.icu. */
data class PlannedWorkout(
    val plan: WorkoutPlan,
    val date: LocalDate,
    /** intervals.icu training load, if set. */
    val load: Int?,
    val json: String,
)

/**
 * Minimal intervals.icu client: lists planned ride workouts and converts their `workout_doc`
 * into a [WorkoutPlan]. Auth is HTTP basic with user "API_KEY" and the athlete's personal API key
 * (intervals.icu > Settings > Developer settings).
 *
 * Requests go through the Karoo ([karooHttpGet]), which uses Wi-Fi when connected and otherwise
 * the phone connected through the Hammerhead Companion app.
 */
class IntervalsIcu(private val athleteId: String, private val apiKey: String) {

    /** intervals.icu answered with an HTTP error ([code]); PlanStore turns it into a [SyncError]. */
    class ApiException(val code: Int) : Exception("intervals.icu returned HTTP $code")

    /** Planned ride workouts from [oldest] to [newest] (inclusive). */
    suspend fun plannedWorkouts(
        oldest: LocalDate,
        newest: LocalDate,
        get: suspend (url: String, headers: Map<String, String>) -> HttpResult,
    ): List<PlannedWorkout> {
        val url = "https://intervals.icu/api/v1/athlete/${athleteId.ifBlank { "0" }}/events" +
            "?oldest=$oldest&newest=$newest&category=WORKOUT&resolve=true"
        val token = Base64.encodeToString("API_KEY:$apiKey".toByteArray(), Base64.NO_WRAP)
        val result = get(url, mapOf("Authorization" to "Basic $token", "Accept" to "application/json"))
        val code = result.statusCode
        if (code !in 200..299) throw ApiException(code)
        val events = JSONArray(result.body)
        return (0 until events.length()).mapNotNull { i -> plannedFrom(events.getJSONObject(i)) }
            .sortedBy { it.date }
    }

    companion object {
        /** A planned ride from one event, or null if it isn't a ride with a usable workout. */
        fun plannedFrom(event: JSONObject): PlannedWorkout? {
            val type = event.optString("type")
            if (type.isNotEmpty() && type != "Ride" && type != "VirtualRide") return null
            val date = event.optString("start_date_local").take(10)
                .let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
            val load = event.optDoubleOrNull("icu_training_load")?.roundToInt()
            return parseEvent(event)?.let { PlannedWorkout(it, date, load, event.toString()) }
        }

        /** Parses one event (as returned by the events endpoint with resolve=true). */
        fun parseEvent(event: JSONObject): WorkoutPlan? {
            val doc = event.optJSONObject("workout_doc") ?: return null
            val ftp = doc.optPositiveInt("ftp") ?: event.optPositiveInt("icu_ftp")
            val lthr = doc.optPositiveInt("lthr")
            val steps = mutableListOf<PlanStep>()
            addSteps(doc.optJSONArray("steps") ?: return null, ftp, lthr, steps)
            if (steps.isEmpty()) return null
            return WorkoutPlan(
                id = event.opt("id")?.toString() ?: event.optString("name"),
                name = event.optString("name", "Workout"),
                steps = steps,
                ftp = ftp,
                lthr = lthr,
            )
        }

        private fun addSteps(array: JSONArray, ftp: Int?, lthr: Int?, out: MutableList<PlanStep>) {
            for (i in 0 until array.length()) {
                val step = array.optJSONObject(i) ?: continue
                val children = step.optJSONArray("steps")
                if (children != null) {
                    // Repeat block, e.g. "3x": expand it into its individual steps.
                    repeat(step.optInt("reps", 1).coerceAtLeast(1)) { addSteps(children, ftp, lthr, out) }
                    continue
                }
                val duration = step.optInt("duration", 0)
                if (duration <= 0) continue // distance-based or empty steps aren't supported yet
                out += stepOf(step, duration, ftp, lthr)
            }
        }

        /**
         * Converts one step. A power target wins; a step with only a heart-rate target (`hr`,
         * resolved to bpm in `_hr`) becomes an HR step. Uses the resolved values when present: for
         * ramps their start/end are the ramp ends; otherwise `value` is the target and start/end
         * the range. Real example of an HR step:
         * `{"duration":240,"hr":{"value":85,"units":"%hr"},"_hr":{"value":175.0,"start":172.0,"end":178.0}}`
         */
        internal fun stepOf(step: JSONObject, duration: Int, ftp: Int?, lthr: Int?): PlanStep {
            val (cadLow, cadHigh) = cadenceOf(step)
            val hr = !step.has("power") && (step.has("_hr") || step.has("hr"))
            val written = step.optJSONObject(if (hr) "hr" else "power")
            val resolved = step.optJSONObject(if (hr) "_hr" else "_power")
            val ramp = step.optBoolean("ramp", false)
            val writtenAsRange = !ramp && written != null && written.has("start") && written.has("end") && !written.has("value")
            val convert: (Double) -> Double = when (written?.optString("units")) {
                "w", "W", "watts", "bpm" -> { v -> v }
                "%ftp", "", null -> { v -> if (!hr && ftp != null) v * ftp / 100.0 else 0.0 }
                "%lthr" -> { v -> if (lthr != null) v * lthr / 100.0 else 0.0 }
                else -> { _ -> 0.0 } // zones, %MMP, % of max HR etc. need the resolved values
            }
            fun resolvedOr(key: String): Int? =
                resolved?.optDoubleOrNull(key)?.roundToInt() ?: written?.optDoubleOrNull(key)?.let(convert)?.roundToInt()

            val low = resolvedOr("start")
            val high = resolvedOr("end")
            // A heart-rate step written in % (of max HR or of LTHR): keep the written numbers too
            val unit = written?.optString("units")?.lowercase()?.takeIf { hr && (it == "%hr" || it == "%lthr") }
            val pctValue = unit?.let { written?.optDoubleOrNull("value")?.roundToInt() }
            val pctLow = unit?.let { written?.optDoubleOrNull("start")?.roundToInt() } ?: pctValue
            val pctHigh = unit?.let { written?.optDoubleOrNull("end")?.roundToInt() } ?: pctValue
            if (ramp && low != null && high != null) {
                return PlanStep(duration, low, high, ramp = true, hr = hr, pctUnit = unit, pctLow = pctLow, pctHigh = pctHigh, cadLow = cadLow, cadHigh = cadHigh)
            }
            val target = resolvedOr("value") ?: if (low != null && high != null) (low + high) / 2 else 0
            return PlanStep(
                duration, target, target, rangeLow = low, rangeHigh = high, isRange = writtenAsRange, hr = hr,
                pctUnit = unit, pctLow = pctLow, pctHigh = pctHigh, cadLow = cadLow, cadHigh = cadHigh,
            )
        }

        /**
         * The step's cadence target in rpm, as intervals.icu writes it ("90rpm": `{"value": 90,
         * "units": "rpm"}`; "85-95rpm": `start` and `end`): (low, high), or nulls without one.
         */
        internal fun cadenceOf(step: JSONObject): Pair<Int?, Int?> {
            val c = step.optJSONObject("cadence") ?: return null to null
            if (c.optString("units", "rpm").lowercase() != "rpm") return null to null
            val v = c.optDoubleOrNull("value")?.roundToInt()
            val lo = c.optDoubleOrNull("start")?.roundToInt() ?: v
            val hi = c.optDoubleOrNull("end")?.roundToInt() ?: v
            return if (lo == null || hi == null || lo <= 0 || hi <= 0) null to null else lo to hi
        }

        /** What makes a step hold something: power, heart rate or pace, as written or resolved. */
        private val TARGET_KEYS = listOf("power", "_power", "hr", "_hr", "pace", "_pace")

        internal fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() } else null

        private fun JSONObject.optPositiveInt(key: String): Int? =
            optDoubleOrNull(key)?.roundToInt()?.takeIf { it > 0 }
    }
}
