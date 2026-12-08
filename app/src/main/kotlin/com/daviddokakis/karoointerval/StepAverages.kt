package com.daviddokakis.karoointerval

import kotlin.math.roundToInt

/**
 * Each interval as ridden: its average power, heart rate and cadence while the workout ran in it
 * (the plan sheet's summary of the intervals done). An interval ridden again (a jump back, a
 * restart) starts afresh, so it shows its latest pass.
 */
class StepAverages {
    /** One interval's averages; [seconds] counts its power samples (about one a second). */
    data class Avg(val watts: Int?, val hr: Int?, val cadence: Int?, val seconds: Int)

    private class Acc {
        var watts = 0.0; var wattsN = 0
        var hr = 0L; var hrN = 0
        var cad = 0L; var cadN = 0
        fun avg() = Avg(
            watts = if (wattsN > 0) (watts / wattsN).roundToInt() else null,
            hr = if (hrN > 0) (hr.toDouble() / hrN).roundToInt() else null,
            cadence = if (cadN > 0) (cad.toDouble() / cadN).roundToInt() else null,
            seconds = wattsN,
        )
    }

    private val accs = HashMap<Int, Acc>()
    private var current = -1

    private fun acc(step: Int): Acc {
        if (step != current) {
            current = step
            accs[step] = Acc() // entered (again): this pass only
        }
        return accs.getValue(step)
    }

    @Synchronized fun power(step: Int, watts: Double) = acc(step).run { this.watts += watts; wattsN++ }

    @Synchronized fun heartRate(step: Int, bpm: Int) = acc(step).run { hr += bpm; hrN++ }

    @Synchronized fun cadence(step: Int, rpm: Int) = acc(step).run { cad += rpm; cadN++ }

    @Synchronized fun reset() {
        accs.clear()
        current = -1
    }

    @Synchronized fun of(step: Int): Avg? = accs[step]?.avg()

    @Synchronized fun all(): Map<Int, Avg> = accs.mapValues { it.value.avg() }

    companion object {
        /**
         * A set's summary from its intervals' averages: power over the [work] intervals (the
         * hardest of a round), weighted by their seconds, and heart rate over all of them.
         */
        fun ofSet(avgs: List<Avg>, work: List<Avg>): Avg? {
            if (avgs.isEmpty()) return null
            val ws = work.filter { it.watts != null && it.seconds > 0 }
            val watts = ws.sumOf { it.watts!! * it.seconds }.takeIf { ws.isNotEmpty() }?.let { (it.toDouble() / ws.sumOf { w -> w.seconds }).roundToInt() }
            val hs = avgs.filter { it.hr != null && it.seconds > 0 }
            val hr = hs.sumOf { it.hr!! * it.seconds }.takeIf { hs.isNotEmpty() }?.let { (it.toDouble() / hs.sumOf { h -> h.seconds }).roundToInt() }
            return Avg(watts, hr, null, avgs.sumOf { it.seconds })
        }
    }
}
