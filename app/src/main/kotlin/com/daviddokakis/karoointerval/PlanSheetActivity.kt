package com.daviddokakis.karoointerval

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The whole workout over the ride: a tap on NEXT UP (FIRST UP before START) slides this sheet
 * up from the bottom, like the Karoo's own lap summary, with every interval: its name, time and
 * target, the trainer's mode on a tagged step ("ERG off · resistance 30 %"). Intervals done are
 * greyed out; the current one is marked and counts down. A repeat set folds under one row
 * ("Main set × 8"), open while the workout is in it. It follows the workout as it runs and
 * scrolls to the current interval. A tap above it, the ✕, Back, or [IDLE_MS] without a touch closes
 * it. The ride keeps recording underneath; the top of the ride screen stays in view.
 */
class PlanSheetActivity : AppearanceActivity() {

    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())
    private val idleClose = Runnable { close() }
    private lateinit var store: PlanStore
    private lateinit var root: FrameLayout
    private lateinit var sheet: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var where: TextView
    private lateinit var list: LinearLayout
    private var rows: List<Row> = emptyList()
    private var setViews: List<SetView> = emptyList()
    /** Sets the rider opened or folded with a tap, by their first step. */
    private val userOpen = HashMap<Int, Boolean>()
    private var lastState: ScreenState? = null
    private var planId: String? = null
    private var shownStep = -1
    private var closing = false

    /** One interval's row: the views that change as the workout runs. */
    private class Row(val view: View, val time: TextView, val durationText: String)

    /** A repeat set's header and the rows it folds away. */
    private class SetView(
        val set: StepSet,
        val header: View,
        val chevron: TextView,
        val body: LinearLayout,
        val detail: TextView,
        val pattern: String,
        val time: TextView,
        val total: String,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        store = PlanStore.get(this)
        val state = IntervalExtension.session?.state?.value
        val plan = state?.plan ?: store.plan.value
        if (plan == null) { finish(); return }

        where = text("", 13f, R.color.settings_help).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(4), dp(6))
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    // The workout's full name: two lines before it is cut ("SI1 - 30/15 intervals 3x8 …")
                    addView(text(plan.name, 17f, R.color.settings_title, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                    addView(where)
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
            )
            addView(
                text("✕", 20f, R.color.settings_title).apply {
                    gravity = Gravity.CENTER
                    contentDescription = getString(R.string.plan_close)
                    setOnClickListener { close() }
                },
                LinearLayout.LayoutParams(dp(44), dp(44)),
            )
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), dp(16))
        }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list, MATCH_PARENT, WRAP_CONTENT)
        }
        // The grab handle, as on the Karoo's own sheets; a tap on it closes too
        val handle = FrameLayout(this).apply {
            setOnClickListener { close() }
            addView(
                View(context).apply { background = rounded(getColor(R.color.settings_divider), dp(2).toFloat()) },
                FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER),
            )
        }
        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the sheet don't reach the scrim behind it
            background = GradientDrawable().apply {
                setColor(getColor(R.color.plan_sheet_bg))
                val r = dp(16).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            elevation = dp(12).toFloat()
            addView(handle, MATCH_PARENT, dp(22))
            addView(header, MATCH_PARENT, WRAP_CONTENT)
            addView(View(context).apply { setBackgroundColor(getColor(R.color.settings_divider)) }, MATCH_PARENT, dp(1))
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        root = FrameLayout(this).apply {
            setOnClickListener { close() } // the dimmed ride above the sheet
            addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * SHEET_SHARE).toInt(), Gravity.BOTTOM))
        }
        setContentView(root)

        build(list, plan)
        show(state ?: ScreenState(plan = plan))
        // Slide up and dim the ride behind, like the Karoo's lap summary
        sheet.visibility = View.INVISIBLE
        sheet.post {
            sheet.translationY = sheet.height.toFloat()
            sheet.visibility = View.VISIBLE
            sheet.animate().translationY(0f).setDuration(SLIDE_MS).setInterpolator(DecelerateInterpolator()).start()
            dim(0f, DIM)
        }
        IntervalExtension.session?.let { session ->
            scope.launch {
                session.state
                    .map { Triple(it.plan, it.stepIndex, it.elapsedInStepSec) to (it.notStarted to it.finished) }
                    .distinctUntilChanged()
                    .collect { _ -> show(session.state.value) }
            }
        }
        armIdle()
    }

    /**
     * Every interval as a row, in the order the workout runs them (repeats written out). The rows
     * of a repeat set ("Main set 8x") sit under one header row that folds them away: closed by
     * default, open while the workout is in it, and a tap on the header opens or closes it.
     */
    private fun build(list: LinearLayout, plan: WorkoutPlan) {
        planId = plan.id
        list.removeAllViews()
        userOpen.clear()
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val palette = store.zonePalette.value
        val doc = store.selectedJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val docSteps = doc?.let { leafStepsOf(it, plan) }
        val sets = doc?.optJSONObject("workout_doc")?.optJSONArray("steps")?.let { stepSets(it, plan.steps.size) }.orEmpty()
        val described = plan.steps.mapIndexed { i, st -> describeStep(docSteps?.getOrNull(i), st, plan) }
        val colorsOf = plan.steps.map { st ->
            val za = if (st.hr) null else Zones.zoneOf(st.startWatts, plan.ftp)
            val zb = if (st.hr) null else Zones.zoneOf(st.endWatts, plan.ftp)
            when {
                st.hr -> listOf(getColor(Zones.hrBarColor(st.avgWatts, store.hrZones, plan.lthr)))
                else -> listOf(za ?: 1, zb ?: za ?: 1).map { ZonePalette.boosted(palette.fill(it, night), night) }
            }
        }
        rows = plan.steps.mapIndexed { i, st ->
            val (name, watts, detail) = described[i]
            val duration = formatClock(st.durationSec)
            val time = text(duration, 14f, R.color.settings_help).apply { gravity = Gravity.END }
            val view = row(
                strip(colorsOf[i]),
                text("${i + 1}", 13f, R.color.settings_help).apply { gravity = Gravity.END },
                // A long name wraps to a second line rather than losing its end next to a wide target
                line(text(name, 15f, R.color.settings_title, medium = true), text(watts, 15f, R.color.settings_title, bold = true), lines = 2),
                line(text(detail, 12f, R.color.settings_help), time),
            )
            Row(view, time, duration)
        }
        val built = mutableListOf<SetView>()
        var i = 0
        while (i < rows.size) {
            val set = sets.firstOrNull { it.first == i }
            if (set == null) {
                list.addView(rows[i].view, MATCH_PARENT, WRAP_CONTENT)
                i++
                continue
            }
            // The set's rows, indented under its header
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                for (j in set.first..set.last) addView(rows[j].view, MATCH_PARENT, WRAP_CONTENT)
            }
            // Header: the block's words (else the names of one round), × rounds, one round's times and the set's total
            val round = set.first until set.first + set.perRep
            val names = round.map { described[it].first }.distinct()
            val name = set.name ?: if (names.size <= 3) names.joinToString(" + ") else names.take(2).joinToString(" + ") + " …"
            val pattern = getString(R.string.plan_set_count, set.size) + " · " + round.joinToString(" + ") { formatClock(plan.steps[it].durationSec) }
            val total = formatClock((set.first..set.last).sumOf { plan.steps[it].durationSec })
            val hardest = round.maxBy { plan.steps[it].avgWatts }
            val easiest = round.minBy { plan.steps[it].avgWatts }
            val chevron = text(CLOSED, 18f, R.color.settings_title, bold = true).apply { gravity = Gravity.END }
            val detail = text(pattern, 12f, R.color.settings_help)
            val time = text(total, 14f, R.color.settings_help).apply { gravity = Gravity.END }
            val header = row(
                strip(listOf(colorsOf[easiest].first(), colorsOf[hardest].last())),
                chevron,
                line(text(name, 15f, R.color.settings_title, medium = true), text(getString(R.string.plan_set_reps, set.reps), 15f, R.color.settings_title, bold = true), lines = 2),
                line(detail, time),
            ).apply { contentDescription = getString(R.string.plan_set_toggle) }
            val sv = SetView(set, header, chevron, body, detail, pattern, time, total)
            header.setOnClickListener {
                userOpen[set.first] = body.visibility != View.VISIBLE
                lastState?.let { showSets(it) }
            }
            list.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(2) })
            list.addView(body, MATCH_PARENT, WRAP_CONTENT)
            built += sv
            i = set.last + 1
        }
        setViews = built
        shownStep = -1
    }

    /** One row: the zone strip, the number (or a set's ▸), and two lines of words. */
    private fun row(strip: View, number: TextView, top: View, bottom: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(6), dp(6), dp(8), dp(6))
        addView(strip, LinearLayout.LayoutParams(dp(5), MATCH_PARENT).apply { marginEnd = dp(8) })
        addView(number, LinearLayout.LayoutParams(dp(20), WRAP_CONTENT).apply { marginEnd = dp(8) })
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(top)
                addView(bottom)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
    }

    private fun strip(colors: List<Int>) = View(this).apply {
        background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, (if (colors.size == 1) colors + colors else colors).toIntArray()).apply { cornerRadius = dp(3).toFloat() }
    }

    /**
     * Two words on one line, each with its own end: name and target, then % FTP · zone (or the
     * trainer's mode) and time, so the second line keeps the width the time leaves it.
     */
    private fun line(left: TextView, right: TextView, lines: Int = 1) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(left.apply { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(right, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
    }

    /** Where the workout is: done rows greyed, the current one marked with its time left, the header's count. */
    private fun show(s: ScreenState) {
        val plan = s.plan ?: return close()
        if (plan.id != planId || plan.steps.size != rows.size) {
            build(list, plan)
        }
        lastState = s
        val current = if (s.finished) rows.size else s.stepIndex
        val running = !s.notStarted && !s.finished
        rows.forEachIndexed { i, row ->
            val now = i == current && running
            row.view.alpha = if (i < current) DONE_ALPHA else 1f
            row.view.background = if (now) marked() else null
            if (now) {
                row.time.text = getString(R.string.plan_left, formatClock(s.intervalRemainingSec ?: 0))
                emphasize(row.time, true)
            } else if (row.time.text != row.durationText) {
                row.time.text = row.durationText
                emphasize(row.time, false)
            }
        }
        showSets(s)
        where.text = when {
            s.finished -> getString(R.string.workout_complete)
            s.notStarted -> getString(R.string.plan_where_ready, rows.size, formatClock(plan.totalSec))
            else -> getString(R.string.plan_where, current + 1, rows.size, formatClock(s.workoutRemainingSec ?: 0))
        }
        // A new interval: bring it to the top, with the one before it just above (or its set's
        // header when the set is folded)
        if (current != shownStep) {
            val first = shownStep < 0
            shownStep = current
            scroll.post {
                val target = anchorOf((current - 1).coerceAtLeast(0))?.let { yInList(it) } ?: 0
                if (first) scroll.scrollTo(0, target) else scroll.smoothScrollTo(0, target)
            }
        }
    }

    /**
     * Each set open or folded (the rider's tap wins; else open while the workout is in it), its
     * round while the workout is in it, and, folded, the time left in the whole set.
     */
    private fun showSets(s: ScreenState) {
        val current = if (s.finished) rows.size else s.stepIndex
        val running = !s.notStarted && !s.finished
        for (sv in setViews) {
            val inSet = current in sv.set
            val open = userOpen[sv.set.first] ?: inSet
            sv.body.visibility = if (open) View.VISIBLE else View.GONE
            sv.chevron.text = if (open) OPEN else CLOSED
            sv.header.alpha = if (current > sv.set.last) DONE_ALPHA else 1f
            val round = if (inSet && running) getString(R.string.plan_set_round, sv.set.roundOf(current), sv.set.reps) else null
            sv.detail.text = listOfNotNull(sv.pattern, round).joinToString(" · ")
            val here = inSet && running && !open
            sv.header.background = setCard(folded = !open, current = here)
            // Room under the words for the card stacked behind a folded set
            sv.header.setPadding(dp(6), dp(6), dp(8), dp(if (open) 6 else 6 + STACK_DP))
            if (here) {
                val left = (s.intervalRemainingSec ?: 0) + (current + 1..sv.set.last).sumOf { s.plan?.steps?.getOrNull(it)?.durationSec ?: 0 }
                sv.time.text = getString(R.string.plan_left, formatClock(left))
                emphasize(sv.time, true)
            } else {
                sv.time.text = sv.total
                emphasize(sv.time, false)
            }
        }
    }

    /** The row to scroll to for a plan step: its own, or its set's header when the set is folded. */
    private fun anchorOf(step: Int): View? {
        val sv = setViews.firstOrNull { step in it.set }
        return if (sv != null && sv.body.visibility != View.VISIBLE) sv.header else rows.getOrNull(step)?.view
    }

    /** A view's top within the list, through a set's body. */
    private fun yInList(v: View): Int {
        var y = 0
        var x: View? = v
        while (x != null && x !== list) {
            y += x.top
            x = x.parent as? View
        }
        return y
    }

    /**
     * A set's header as a card: filled, so it stands out from the plain interval rows; folded, with
     * a second card peeking out under it, like a stack of the intervals it holds. Outlined while the
     * workout is in a folded set.
     */
    private fun setCard(folded: Boolean, current: Boolean): Drawable {
        val r = dp(8).toFloat()
        val front = rounded(getColor(R.color.segment_track), r).apply {
            if (current) setStroke(dp(2), getColor(R.color.settings_ring)) else setStroke(dp(1), getColor(R.color.settings_divider))
        }
        if (!folded) return front
        val back = rounded(getColor(R.color.segment_track), r).apply { setStroke(dp(1), getColor(R.color.settings_divider)) }
        return LayerDrawable(arrayOf(back, front)).apply {
            setLayerInset(0, dp(8), dp(STACK_DP), dp(8), 0)
            setLayerInset(1, 0, 0, 0, dp(STACK_DP))
        }
    }

    private fun marked() = rounded(getColor(R.color.segment_track), dp(8).toFloat()).apply { setStroke(dp(2), getColor(R.color.settings_ring)) }

    private fun emphasize(time: TextView, on: Boolean) {
        time.setTextColor(getColor(if (on) R.color.settings_title else R.color.settings_help))
        time.setTypeface(Typeface.create(if (on) "sans-serif-medium" else "sans-serif", Typeface.NORMAL))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        armIdle()
        return super.dispatchTouchEvent(ev)
    }

    private fun armIdle() {
        handler.removeCallbacks(idleClose)
        handler.postDelayed(idleClose, IDLE_MS)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = close()

    /** Slide down, then back to the ride. */
    private fun close() {
        if (closing) return
        closing = true
        handler.removeCallbacks(idleClose)
        if (!::sheet.isInitialized || sheet.height == 0) { finishQuietly(); return }
        dim(DIM, 0f)
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(SLIDE_MS * 4 / 5).setInterpolator(AccelerateInterpolator())
            .withEndAction { finishQuietly() }.start()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun dim(from: Float, to: Float) {
        ValueAnimator.ofFloat(from, to).apply {
            duration = SLIDE_MS
            addUpdateListener { root.setBackgroundColor(Color.argb((it.animatedValue as Float * 255).toInt(), 0, 0, 0)) }
        }.start()
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleClose)
        scope.cancel()
        super.onDestroy()
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

    private fun text(value: String, sp: Float, color: Int, bold: Boolean = false, medium: Boolean = false) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(getColor(color))
        typeface = when {
            bold -> Typeface.create("sans-serif", Typeface.BOLD)
            medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }

    companion object {
        /** How much of the screen the sheet takes: the ride's top row and watts stay in view above it. */
        private const val SHEET_SHARE = 0.74f
        private const val SLIDE_MS = 250L
        private const val DIM = 0.35f
        private const val DONE_ALPHA = 0.45f
        private const val CLOSED = "▸"
        /** How far the card behind a folded set peeks out. */
        private const val STACK_DP = 5
        private const val OPEN = "▾"
        /** Back to the ride by itself after this long without a touch. */
        private const val IDLE_MS = 30_000L
    }
}
