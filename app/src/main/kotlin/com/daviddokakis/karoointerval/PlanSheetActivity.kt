package com.daviddokakis.karoointerval

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs

/**
 * The whole workout over the ride: a tap on NEXT UP (FIRST UP before START) slides this sheet
 * up from the bottom, like the Karoo's own lap summary, with every interval: its name, time and
 * target, the trainer's mode on a tagged step ("ERG off · resistance 30 %"). Intervals done are
 * greyed out; the current one is marked and counts down. A repeat set folds under one row
 * ("Main set × 8"), open while the workout is in it. Holding an interval chooses it (see
 * [attachHold]). It follows the workout as it runs and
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
    /** The jump chosen in the sheet, waiting for a tap: what it is, ✕ and "Confirm move". */
    private lateinit var confirmBar: LinearLayout
    private lateinit var confirmLabel: TextView
    private var stepNames: List<String> = emptyList()
    private lateinit var list: LinearLayout
    private var rows: List<Row> = emptyList()
    private var setViews: List<SetView> = emptyList()
    /** Sets the rider opened or folded with a tap, by their first step. */
    private val userOpen = HashMap<Int, Boolean>()
    private var lastState: ScreenState? = null
    /** The row being held down (its fill runs over [HOLD_MS]); [show] leaves its background alone. */
    private var holding: View? = null
    private var holdAnim: ValueAnimator? = null
    /** Until when the header's second line shows the "hold to jump" hint instead of where the workout is. */
    private var hintUntil = 0L
    private var planId: String? = null
    private var shownStep = -1
    /** The chosen jump the list last scrolled to, so a new choice is brought into view once. */
    private var shownChosen: Int? = null
    private var closing = false

    /** One interval's row: the views that change as the workout runs. */
    private class Row(val view: View, val time: TextView, val durationText: String, val detail: TextView, val detailText: String)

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
        /** The round's hardest intervals across the set: its summary's power. */
        val work: List<Int>,
        val workName: String,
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
            addView(confirmBar(), MATCH_PARENT, WRAP_CONTENT)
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
                    .map { Triple(it.plan, it.stepIndex, it.elapsedInStepSec) to listOf(it.notStarted, it.finished, it.selectTarget, it.selectRestart) }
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
        stepNames = described.map { it.first }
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
            lateinit var detailView: TextView
            val duration = formatClock(st.durationSec)
            val time = text(duration, 14f, R.color.settings_help).apply { gravity = Gravity.END }
            val view = row(
                strip(colorsOf[i]),
                text("${i + 1}", 13f, R.color.settings_help).apply { gravity = Gravity.END },
                // A long name wraps to a second line rather than losing its end next to a wide target
                line(text(name, 15f, R.color.settings_title, medium = true), text(watts, 15f, R.color.settings_title, bold = true), lines = 2),
                line(text(detail, 12f, R.color.settings_help).also { detailView = it }, time),
            )
            attachHold(view, i, onTap = null)
            Row(view, time, duration, detailView, detail)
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
            val work = (set.first..set.last).filter { plan.steps[it].avgWatts == plan.steps[hardest].avgWatts }
            val sv = SetView(set, header, chevron, body, detail, pattern, time, total, work, described[hardest].first)
            // A tap opens or folds the set; holding it chooses its first interval
            attachHold(header, set.first) {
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
        val chosen = s.selectTarget?.takeIf { running }
        val averages = IntervalExtension.session?.stepAverages?.all()
        rows.forEachIndexed { i, row ->
            val now = i == current && running
            // Done: how it went (average power against its target, heart rate) in place of % FTP · zone
            val ridden = if (i < current && i != chosen) averages?.get(i)?.let { summary(plan.steps[i], it) } else null
            row.detail.text = ridden ?: row.detailText
            // Greyed once done, less so with its summary to read
            row.view.alpha = if (i < current && i != chosen) (if (ridden != null) SUMMARY_ALPHA else DONE_ALPHA) else 1f
            if (row.view !== holding) row.view.background = when {
                i == chosen -> chosenMark()
                now -> marked()
                else -> null
            }
            if (now) {
                row.time.text = getString(R.string.plan_left, formatClock(s.intervalRemainingSec ?: 0))
                emphasize(row.time, true)
            } else if (row.time.text != row.durationText) {
                row.time.text = row.durationText
                emphasize(row.time, false)
            }
        }
        showSets(s, averages)
        showConfirm(s, chosen)
        where.text = when {
            System.currentTimeMillis() < hintUntil -> getString(if (s.notStarted) R.string.plan_hold_hint_start else R.string.plan_hold_hint)
            s.finished -> getString(R.string.workout_complete)
            s.notStarted -> getString(R.string.plan_where_ready, rows.size, formatClock(plan.totalSec))
            else -> getString(R.string.plan_where, current + 1, rows.size, formatClock(s.workoutRemainingSec ?: 0))
        }
        // A new choice: bring it into view above the confirm bar
        if (chosen != shownChosen && shownStep >= 0) {
            shownChosen = chosen
            // …and when it goes (✕, or left alone), back to where the workout is
            val target = chosen ?: (current - 1).coerceAtLeast(0)
            scroll.post { anchorOf(target)?.let { scroll.smoothScrollTo(0, (yInList(it) - if (chosen != null) dp(8) else 0).coerceAtLeast(0)) } }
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
    private fun showSets(s: ScreenState, averages: Map<Int, StepAverages.Avg>? = IntervalExtension.session?.stepAverages?.all()) {
        val current = if (s.finished) rows.size else s.stepIndex
        val running = !s.notStarted && !s.finished
        for (sv in setViews) {
            val inSet = current in sv.set
            val chosenHere = running && s.selectTarget?.let { it in sv.set } == true
            val open = userOpen[sv.set.first] ?: (inSet || chosenHere)
            sv.body.visibility = if (open) View.VISIBLE else View.GONE
            sv.chevron.text = if (open) OPEN else CLOSED
            val round = if (inSet && running) getString(R.string.plan_set_round, sv.set.roundOf(current), sv.set.reps) else null
            // Done: the set's work power against its target and its heart rate, in place of its pattern
            val done = current > sv.set.last
            val setAvg = if (done && averages != null) StepAverages.ofSet((sv.set.first..sv.set.last).mapNotNull { averages[it] }, sv.work.mapNotNull { averages[it] }) else null
            val plan = s.plan
            sv.detail.text = if (setAvg != null && plan != null) summary(plan.steps[sv.work.first()], setAvg, sv.workName) else listOfNotNull(sv.pattern, round).joinToString(" · ")
            sv.header.alpha = if (done) (if (setAvg != null) SUMMARY_ALPHA else DONE_ALPHA) else 1f
            val here = inSet && running && !open
            if (sv.header !== holding) sv.header.background = setCard(folded = !open, current = here, chosen = chosenHere && !open)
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

    /**
     * Choosing an interval from the sheet, safe from stray touches: hold a row for [HOLD_MS] (it fills
     * up as you hold; moving the finger, as when scrolling, lets go), and on the ride screen the
     * choice still waits for "Confirm move". A short tap does [onTap] (a set's header opens or
     * folds), or shows how it works.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachHold(view: View, step: Int, onTap: (() -> Unit)?) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var chosen = false
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; chosen = false
                    startHold(v) { chosen = true; choose(step) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) endHold()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val tap = holding === v && !chosen
                    endHold()
                    if (tap) if (onTap != null) onTap() else showHint()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { endHold(); true }
                else -> false
            }
        }
    }

    private fun startHold(v: View, done: () -> Unit) {
        endHold()
        holding = v
        val fill = ClipDrawable(rounded(fillColor(), dp(8).toFloat()), Gravity.START, ClipDrawable.HORIZONTAL)
        v.background = android.graphics.drawable.LayerDrawable(arrayOf(v.background ?: ColorDrawable(Color.TRANSPARENT), fill))
        holdAnim = ValueAnimator.ofInt(0, 10_000).apply {
            duration = HOLD_MS
            addUpdateListener { fill.level = it.animatedValue as Int }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) done() }
            })
            start()
        }
    }

    /** Let go: the fill goes, the row gets its own background back. */
    private fun endHold() {
        holdAnim?.cancel()
        holdAnim = null
        if (holding == null) return
        holding = null
        lastState?.let { show(it) }
    }

    /**
     * Held long enough: the workout takes the choice and the sheet asks for "Confirm move" at its
     * foot (the ride screen asks too). Nothing moves until it is tapped; left alone, the choice
     * cancels itself after 10 s. Before START the held interval simply becomes the start.
     */
    private fun choose(step: Int) {
        holdAnim = null
        holding = null
        IntervalExtension.session?.chooseStep(step)
        lastState?.let { show(it) }
    }

    /** The foot of the sheet while a jump is chosen: where it goes, ✕, and "Confirm move". */
    private fun confirmBar(): View {
        confirmLabel = text("", 13f, R.color.settings_help).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val cancel = FrameLayout(this).apply {
            background = getDrawable(R.drawable.bg_tile_tonal)
            contentDescription = getString(R.string.cd_cancel_jump)
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_x); setColorFilter(getColor(R.color.text)) }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            setOnClickListener { IntervalExtension.session?.cancelSelection() }
        }
        val confirm = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = getDrawable(R.drawable.bg_confirm_karoo)
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_check); setColorFilter(getColor(R.color.karoo_yellow_fg)) }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(8) })
            addView(text(getString(R.string.confirm_move).uppercase(), 16f, R.color.karoo_yellow_fg, bold = true))
            // The countdown runs on the ride screen, as for a jump chosen there
            setOnClickListener { IntervalExtension.session?.confirmSelection(); close() }
        }
        confirmBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            setPadding(dp(10), dp(6), dp(10), dp(10))
            addView(View(context).apply { setBackgroundColor(getColor(R.color.settings_divider)) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { bottomMargin = dp(6) })
            addView(confirmLabel, MATCH_PARENT, WRAP_CONTENT)
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(cancel, LinearLayout.LayoutParams(dp(56), dp(52)).apply { marginEnd = dp(8) })
                    addView(confirm, LinearLayout.LayoutParams(0, dp(52), 1f))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
            )
        }
        return confirmBar
    }

    private fun showConfirm(s: ScreenState, chosen: Int?) {
        if (chosen == null) { confirmBar.visibility = View.GONE; return }
        val distance = chosen - s.stepIndex
        val move = when {
            s.selectRestart -> getString(R.string.restarting_interval)
            distance > 0 -> resources.getQuantityString(R.plurals.jumping_ahead, distance, distance)
            else -> resources.getQuantityString(R.plurals.jumping_back, -distance, -distance)
        }
        confirmLabel.text = "$move · ${chosen + 1} ${stepNames.getOrNull(chosen).orEmpty()}".trim()
        confirmBar.visibility = View.VISIBLE
    }

    /**
     * How a done interval (or set, after [name]) went: "344 W · ♥ 163", the power coloured against
     * its target like the ride screen's number (on a heart-rate step, the heart rate is).
     */
    private fun summary(st: PlanStep, a: StepAverages.Avg, name: String? = null): CharSequence {
        val sb = SpannableStringBuilder()
        if (name != null) sb.append(name).append("  ")
        val target = st.rangeAt(st.durationSec / 2)
        fun part(text: String, value: Int?, judged: Boolean) {
            if (sb.isNotEmpty() && !sb.endsWith("  ")) sb.append(" · ")
            val start = sb.length
            sb.append(text)
            if (judged && target != null && value != null) {
                val c = when {
                    value < target.first -> R.color.watts_under
                    value > target.last -> R.color.watts_over
                    else -> R.color.watts_in_range
                }
                sb.setSpan(ForegroundColorSpan(getColor(c)), start, sb.length, 0)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, 0)
            }
        }
        val watts = a.watts?.let { getString(R.string.plan_avg_watts, it) }
        val hr = a.hr?.let { getString(R.string.plan_avg_hr, it) }
        if (st.hr) {
            hr?.let { part(it, a.hr, true) }
            watts?.let { part(it, a.watts, false) }
        } else {
            watts?.let { part(it, a.watts, true) }
            hr?.let { part(it, a.hr, false) }
        }
        return sb
    }

    /** The interval chosen to jump to: Karoo yellow, like "Confirm move". */
    private fun chosenMark() = rounded(getColor(R.color.segment_track), dp(8).toFloat()).apply { setStroke(dp(3), getColor(R.color.karoo_yellow)) }

    /** A short tap on an interval: say how to choose one. */
    private fun showHint() {
        hintUntil = System.currentTimeMillis() + HINT_MS
        lastState?.let { show(it) }
        handler.postDelayed({ lastState?.let { show(it) } }, HINT_MS + 50)
    }

    private fun fillColor(): Int = getColor(R.color.settings_ring).let { Color.argb(0x73, Color.red(it), Color.green(it), Color.blue(it)) }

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
    private fun setCard(folded: Boolean, current: Boolean, chosen: Boolean = false): Drawable {
        val r = dp(8).toFloat()
        val front = rounded(getColor(R.color.segment_track), r).apply {
            when {
                chosen -> setStroke(dp(3), getColor(R.color.karoo_yellow))
                current -> setStroke(dp(2), getColor(R.color.settings_ring))
                else -> setStroke(dp(1), getColor(R.color.settings_divider))
            }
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
        private const val SUMMARY_ALPHA = 0.8f
        private const val CLOSED = "▸"
        /** How long to hold an interval to choose it. */
        private const val HOLD_MS = 800L
        private const val HINT_MS = 2_500L
        /** How far the card behind a folded set peeks out. */
        private const val STACK_DP = 5
        private const val OPEN = "▾"
        /** Back to the ride by itself after this long without a touch. */
        private const val IDLE_MS = 30_000L
    }
}
