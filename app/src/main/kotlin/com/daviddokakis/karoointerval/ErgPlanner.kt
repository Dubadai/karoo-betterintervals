package com.daviddokakis.karoointerval

import kotlin.math.roundToInt

/** What the trainer should do now (indoor ERG, docs/design/indoor-erg). */
sealed interface ErgCommand {
    data class Target(val watts: Int) : ErgCommand
    /** Hand the trainer back (FTMS reset): the rider pedals freely, the Karoo can take over. */
    data object Release : ErgCommand
    /** A freeride step in Resistance mode: the trainer holds [pct] % of its brake (FE-C page 48), ERG off. */
    data class Resist(val pct: Int) : ErgCommand
    /** A step tagged `#ROAD 4#`: a road at [gradePct] % (FE-C page 51), ERG off. A flat road is [Release]. */
    data class Road(val gradePct: Float) : ErgCommand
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
    /** The trainer mode the last command holds (a tagged or freeride step), for the ERG mark; null in ERG or handed back. */
    var mode: StepMode? = null
        private set
    private var resting = false
    private var soft: SoftStart? = null

    private data class SoftStart(val from: Int, val startSec: Long, val stepIndex: Int)

    fun next(input: ErgInputs, nowSec: Long): ErgCommand {
        mode = null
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
        // A step with its own mode (a tag in its words, "#ROAD 4#", "#RES 30#") or a freeride step
        // (a sprint: Settings › Freeride steps, a flat road or a fixed brake): ERG off, the trainer
        // rides it that way. With Next step early an ERG step hands over that much before such a
        // step, so the road is there when the sprint starts (ERG on the original NEO takes ~6 s to
        // let go); ERG comes back as the step ends, never early, or the lead would take its last
        // seconds. Between two such steps the mode changes on time (no ERG to let go of).
        val here = s.currentStep
        val stepMode = here?.let { modeOf(it, input.freeResistPct) }
            ?: if (input.leadSec > 0 && here?.hr == false) modeWithin(plan, s.stepIndex, s.elapsedInStepSec, input.leadSec, input.freeResistPct) else null
        if (stepMode != null) {
            resting = false; soft = null
            mode = stepMode
            return commandOf(stepMode)
        }
        // A heart-rate step has no watts to hold: the rider rides it by feel.
        if (s.hrStep) { resting = false; soft = null; return ErgCommand.Release }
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
         * How [step] rides the trainer when not in ERG: its own tag, else for a freeride step the
         * Freeride steps setting ([freeResistPct] 0: a flat road). Null: an ERG (or heart-rate) step.
         */
        fun modeOf(step: PlanStep, freeResistPct: Int = 0): StepMode? = step.mode
            ?: if (step.free) (if (freeResistPct > 0) StepMode.Resist(freeResistPct) else StepMode.Road()) else null

        /** What goes to the trainer for [mode]: a flat road is the hand-back FE-C trainers already know. */
        fun commandOf(mode: StepMode): ErgCommand = when (mode) {
            is StepMode.Resist -> ErgCommand.Resist(mode.pct)
            is StepMode.Road -> if (mode.gradePct == 0f) ErgCommand.Release else ErgCommand.Road(mode.gradePct)
        }

        /**
         * The mode of a step that starts within [leadSec] of now (counted like the lead: 5 s left with
         * a 5 s lead is in), or null. Steps shorter than the lead don't hide one: a 5 s sprint still
         * gets its road. Never past a heart-rate step.
         */
        fun modeWithin(plan: WorkoutPlan, stepIndex: Int, elapsedSec: Int, leadSec: Int, freeResistPct: Int = 0): StepMode? {
            var until = (plan.steps.getOrNull(stepIndex)?.durationSec ?: return null) - elapsedSec
            var i = stepIndex + 1
            while (until <= leadSec) {
                val step = plan.steps.getOrNull(i) ?: return null
                modeOf(step, freeResistPct)?.let { return it }
                if (step.hr) return null
                until += step.durationSec
                i++
            }
            return null
        }

        /**
         * The workout's target [leadSec] after [elapsedSec] into step [stepIndex]: into the next steps
         * when the current one ends sooner. Never past the workout's end, and never into a heart-rate
         * step (no watts to hold: the trainer stays on this step's until it's handed back on time).
         */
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
 * that time. A change goes out at once; a release (or a resistance level or a road) is sent once.
 */
class ErgSendPacer {
    private var last: ErgCommand? = null
    private var lastAtMs = 0L

    fun due(cmd: ErgCommand, nowMs: Long): Boolean {
        val prev = last
        val send = when {
            prev == null -> true
            cmd is ErgCommand.Release -> prev !is ErgCommand.Release
            cmd is ErgCommand.Resist || cmd is ErgCommand.Road -> prev != cmd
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
