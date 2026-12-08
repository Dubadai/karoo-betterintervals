package com.daviddokakis.karoointerval

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
 * The whole workout over the ride: a tap on the interval line ("INTERVAL 3 / 16") slides this sheet
 * up from the bottom, like the Karoo's own lap summary, with every interval: its name, time and
 * target, the trainer's mode on a tagged step ("ERG off · resistance 30 %"). Intervals done are
 * greyed out; the current one is marked and counts down. It follows the workout as it runs and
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
    private var rows: List<Row> = emptyList()
    private var planId: String? = null
    private var shownStep = -1
    private var closing = false

    /** One interval's row: the views that change as the workout runs. */
    private class Row(val view: View, val time: TextView, val durationText: String)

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
                    addView(text(plan.name, 17f, R.color.settings_title, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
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
        val list = LinearLayout(this).apply {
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

    /** Every interval as a row, in the order the workout runs them (repeats written out). */
    private fun build(list: LinearLayout, plan: WorkoutPlan) {
        planId = plan.id
        list.removeAllViews()
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val palette = store.zonePalette.value
        val docSteps = store.selectedJson?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { leafStepsOf(it, plan) }
        rows = plan.steps.mapIndexed { i, st ->
            val (name, watts, detail) = describeStep(docSteps?.getOrNull(i), st, plan)
            val za = if (st.hr) null else Zones.zoneOf(st.startWatts, plan.ftp)
            val zb = if (st.hr) null else Zones.zoneOf(st.endWatts, plan.ftp)
            val colors = when {
                st.hr -> listOf(getColor(Zones.hrBarColor(st.avgWatts, store.hrZones, plan.lthr)))
                else -> listOf(za ?: 1, zb ?: za ?: 1).map { ZonePalette.boosted(palette.fill(it, night), night) }
            }
            val strip = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, (if (colors.size == 1) colors + colors else colors).toIntArray()).apply { cornerRadius = dp(3).toFloat() }
            }
            val duration = formatClock(st.durationSec)
            val time = text(duration, 14f, R.color.settings_help).apply { gravity = Gravity.END }
            // Two lines, each with its own right end: name and target, then % FTP · zone (or the
            // trainer's mode) and time, so the second line keeps the width the time leaves it
            fun line(left: TextView, right: TextView, lines: Int = 1) = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(left.apply { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(right, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
            }
            val view = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(6), dp(6), dp(8), dp(6))
                addView(strip, LinearLayout.LayoutParams(dp(5), MATCH_PARENT).apply { marginEnd = dp(8) })
                addView(text("${i + 1}", 13f, R.color.settings_help).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dp(20), WRAP_CONTENT).apply { marginEnd = dp(8) })
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        // A long name wraps to a second line rather than losing its end next to a wide target
                        addView(line(text(name, 15f, R.color.settings_title, medium = true), text(watts, 15f, R.color.settings_title, bold = true), lines = 2))
                        addView(line(text(detail, 12f, R.color.settings_help), time))
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
            }
            list.addView(view, MATCH_PARENT, WRAP_CONTENT)
            Row(view, time, duration)
        }
        shownStep = -1
    }

    /** Where the workout is: done rows greyed, the current one marked with its time left, the header's count. */
    private fun show(s: ScreenState) {
        val plan = s.plan ?: return close()
        if (plan.id != planId || plan.steps.size != rows.size) {
            build(scroll.getChildAt(0) as LinearLayout, plan)
        }
        val current = if (s.finished) rows.size else s.stepIndex
        val running = !s.notStarted && !s.finished
        rows.forEachIndexed { i, row ->
            val now = i == current && running
            row.view.alpha = if (i < current) DONE_ALPHA else 1f
            row.view.background = if (now) rounded(getColor(R.color.segment_track), dp(8).toFloat()).apply { setStroke(dp(2), getColor(R.color.settings_ring)) } else null
            if (now) {
                row.time.text = getString(R.string.plan_left, formatClock(s.intervalRemainingSec ?: 0))
                row.time.setTextColor(getColor(R.color.settings_title))
                row.time.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            } else if (row.time.text != row.durationText) {
                row.time.text = row.durationText
                row.time.setTextColor(getColor(R.color.settings_help))
                row.time.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL))
            }
        }
        where.text = when {
            s.finished -> getString(R.string.workout_complete)
            s.notStarted -> getString(R.string.plan_where_ready, rows.size, formatClock(plan.totalSec))
            else -> getString(R.string.plan_where, current + 1, rows.size, formatClock(s.workoutRemainingSec ?: 0))
        }
        // A new interval: bring it to the top, with the one before it just above
        if (current != shownStep) {
            val first = shownStep < 0
            shownStep = current
            scroll.post {
                val target = rows.getOrNull((current - 1).coerceAtLeast(0))?.view?.top ?: 0
                if (first) scroll.scrollTo(0, target) else scroll.smoothScrollTo(0, target)
            }
        }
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
        /** Back to the ride by itself after this long without a touch. */
        private const val IDLE_MS = 30_000L
    }
}
