package com.daviddokakis.karoointerval

import kotlin.math.roundToInt

/** What the trainer should do now (indoor ERG, docs/design/indoor-erg). */
sealed interface ErgCommand {
    data class Target(val watts: Int) : ErgCommand
    /** Hand the trainer back (FTMS reset): the rider pedals freely, the Karoo can take over. */
    data object Release : ErgCommand
    /** A freeride step in Resistance mode: the trainer holds [pct] % of its brake (FE-C page 48), ERG off. */
    data class Resist(val pct: Int) : ErgCommand
}

/** Everything that decides the trainer target besides the workout itself. */
data class ErgInputs(
    /** The Karoo ride profile is marked indoor. */
    val indoor: Boolean,
    /** Settings › Trainer: ERG on. */
    val enabled: Boolean,
    /** A ride is recording (running or paused). */
    val recording: Boolean,
    val state: ScreenState,
    /** Settings › When paused, % of FTP. */
    val recoveryPct: Int = ErgPlanner.RECOVERY_PCT,
    /** A workout finished earlier in this ride: the trainer stays free until the next one starts. */
    val afterFinish: Boolean = false,
    /** Settings › Trainer › Next step early: seconds (0 off). */
    val leadSec: Int = 0,
    /** Settings › Trainer › Freeride steps: 0 a flat road, else Resistance at this % of the brake. */
    val freeResistPct: Int = 0,
)

/**
 * Turns the workout's state into one trainer command a second. Holds only the soft-start memory:
 * after a pause the target climbs from the recovery watts to the interval's over [SOFT_START_SEC].
 * Big steps inside the workout go out at once (the trainer ramps its brake itself).
 *
 * Next step early ([ErgInputs.leadSec]): a trainer takes a few seconds to change its brake, so ERG
 * follows the workout that many seconds ahead and the watts have changed by the time the step does.
 * Only the trainer runs early: the screen, the beeps and the lap change on time, so the ride file
 * scores each interval as written.
 */
class ErgPlanner {
    private var resting = false
    private var soft: SoftStart? = null

    private data class SoftStart(val from: Int, val startSec: Long, val stepIndex: Int)

    fun next(input: ErgInputs, nowSec: Long): ErgCommand {
        val s = input.state
        val plan = s.plan
        if (!input.indoor || !input.enabled || !input.recording) {
            resting = false; soft = null
            return ErgCommand.Release
        }
        // Done: the ride pauses and the trainer is handed back (a cooldown is the rider's own).
        if (s.finished || (input.afterFinish && (plan == null || s.notStarted))) {
            resting = false; soft = null
            return ErgCommand.Release
        }
        // Between workouts (removed or switched mid-ride) and on a start screen while the ride
        // runs: the When paused watts, so the rider isn't suddenly riding free while picking.
        if (plan == null || s.notStarted) {
            resting = true; soft = null
            return ErgCommand.Target(recoveryWatts(s.ftp, input.recoveryPct).coerceAtMost(MAX_WATTS))
        }
        val cap = capFor(plan, s.ftp)
        val recovery = recoveryWatts(s.ftp, input.recoveryPct).coerceAtMost(cap)
        if (s.paused || s.workoutPaused) {
            resting = true; soft = null
            return ErgCommand.Target(recovery)
        }
        // A heart-rate step has no watts to hold: the rider rides it by feel.
        if (s.hrStep) { resting = false; soft = null; return ErgCommand.Release }
        // Freeride (a sprint): handed back, a flat road on FE-C trainers, ridden on the gears. With
        // Next step early the trainer goes free that much before the step, so the flat road is there
        // when the sprint starts (ERG on the original NEO takes ~6 s to let go); ERG comes back as
        // the step ends, never early, or the lead would take its last seconds.
        if (s.freeStep || (input.leadSec > 0 && freeWithin(plan, s.stepIndex, s.elapsedInStepSec, input.leadSec))) {
            resting = false; soft = null
            // Resistance mode: a fixed brake, the same for every sprint, felt from the first stroke
            return if (input.freeResistPct > 0) ErgCommand.Resist(input.freeResistPct) else ErgCommand.Release
        }
        val target = ((if (input.leadSec > 0) targetAhead(plan, s.stepIndex, s.elapsedInStepSec, input.leadSec) else null)
            ?: s.target ?: return ErgCommand.Release).coerceIn(0, cap)

        if (resting) { resting = false; soft = SoftStart(recovery, nowSec, s.stepIndex) }
        val ss = soft
        if (ss != null) {
            val t = nowSec - ss.startSec
            // A jump during the soft start lands at full target, like any jump.
            if (t >= SOFT_START_SEC || ss.stepIndex != s.stepIndex) soft = null
            else return ErgCommand.Target((ss.from + (target - ss.from) * t.toDouble() / SOFT_START_SEC).roundToInt())
        }
        return ErgCommand.Target(target)
    }

    companion object {
        const val SOFT_START_SEC = 10
        const val MAX_WATTS = 1500
        const val RECOVERY_PCT = 50
        const val RECOVERY_MIN = 80
        /** Without an FTP: an easy spin. */
        const val RECOVERY_NO_FTP = 100

        /** Never above the plan's own top (+5 %), twice FTP, or [MAX_WATTS]. */
        fun capFor(plan: WorkoutPlan, ftp: Int?): Int {
            var cap = MAX_WATTS
            if (plan.maxWatts > 0) cap = minOf(cap, (plan.maxWatts * 1.05).roundToInt())
            if (ftp != null && ftp > 0) cap = minOf(cap, ftp * 2)
            return cap
        }

        fun recoveryWatts(ftp: Int?, pct: Int = RECOVERY_PCT): Int =
            if (ftp != null && ftp > 0) maxOf(RECOVERY_MIN, ftp * pct / 100) else RECOVERY_NO_FTP

        /** Settings › Trainer › Next step early: off by default, so nothing changes until a rider picks it. */
        const val LEAD_SEC = 0

        /**
         * The workout's target [leadSec] after [elapsedSec] into step [stepIndex]: into the next steps
         * when the current one ends sooner. Never past the workout's end, and never into a heart-rate
         * step (no watts to hold: the trainer stays on this step's until it's handed back on time).
         */
        /**
         * A freeride step starts within [leadSec] of now (counted like the lead: 5 s left with a 5 s
         * lead is in). Steps shorter than the lead don't hide one: a 5 s sprint still gets its road.
         */
        fun freeWithin(plan: WorkoutPlan, stepIndex: Int, elapsedSec: Int, leadSec: Int): Boolean {
            var until = (plan.steps.getOrNull(stepIndex)?.durationSec ?: return false) - elapsedSec
            var i = stepIndex + 1
            while (until <= leadSec) {
                val step = plan.steps.getOrNull(i) ?: return false
                if (step.free) return true
                if (step.hr) return false
                until += step.durationSec
                i++
            }
            return false
        }

        fun targetAhead(plan: WorkoutPlan, stepIndex: Int, elapsedSec: Int, leadSec: Int): Int? {
            var i = stepIndex
            var t = elapsedSec + leadSec
            while (true) {
                val step = plan.steps.getOrNull(i) ?: return null
                if (t < step.durationSec) return step.targetAt(t)
                val next = plan.steps.getOrNull(i + 1)
                if (next == null || next.hr) return step.targetAt(step.durationSec)
                t -= step.durationSec
                i++
            }
        }
    }
}

/**
 * When to write to the trainer. The Karoo's own trainer card sends one command per tap and never
 * repeats it (desk test 2026-11-11), so a target resent every [KEEP_ALIVE_MS] wins back within
 * that time. A change goes out at once; a release (or a resistance level) is sent once.
 */
class ErgSendPacer {
    private var last: ErgCommand? = null
    private var lastAtMs = 0L

    fun due(cmd: ErgCommand, nowMs: Long): Boolean {
        val prev = last
        val send = when {
            prev == null -> true
            cmd is ErgCommand.Release -> prev !is ErgCommand.Release
            cmd is ErgCommand.Resist -> prev != cmd
            prev != cmd -> nowMs - lastAtMs >= MIN_GAP_MS
            else -> nowMs - lastAtMs >= KEEP_ALIVE_MS
        }
        if (send) { last = cmd; lastAtMs = nowMs }
        return send
    }

    companion object {
        const val KEEP_ALIVE_MS = 2_000L
        /** Trainers take about one command a second. */
        const val MIN_GAP_MS = 900L
    }
}
