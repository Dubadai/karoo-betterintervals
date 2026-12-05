package com.daviddokakis.karoointerval

import com.dubadai.karoo.common.*
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.SavedDevices
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.LinearLayout

/**
 * Settings, built from the shared settings kit (SettingsKit.kt) in its order: the look (Appearance,
 * Tiles), what the screen shows (Heart rate or cadence, Top row), smoothing, the intervals.icu
 * account (opens the Account page), then the rows every app ends with (update notices, Show
 * introduction, version).
 */
class SettingsActivity : AppearanceActivity() {

    private lateinit var store: PlanStore
    private lateinit var form: LinearLayout
    private lateinit var example: ExampleCard
    private lateinit var karoo: KarooSystemService
    /** The Karoo's saved sensors, for the Trainer section; null: not heard yet. */
    private var devices: SavedDevices? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PlanStore.get(this)
        form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(24))
        }
        example = ExampleCard(this)
        setContentView(
            SettingsLayout(
                this,
                back = settingsBack(getString(R.string.back)) { finish() },
                barTitle = getString(R.string.settings),
                title = settingsTitle(getString(R.string.app_title)),
                card = example,
                form = form,
                pageColor = getColor(R.color.settings_bg),
                textColor = getColor(R.color.settings_title),
            ),
        )
        render()
        // The trainer paired on the Karoo, for the Trainer section.
        karoo = KarooSystemService(this)
        karoo.connect { connected ->
            if (!connected) return@connect
            karoo.addConsumer<SavedDevices> { e ->
                if (e != devices) { devices = e; runOnUiThread { render() } }
            }
        }
    }

    override fun onDestroy() {
        karoo.disconnect()
        super.onDestroy()
    }

    private fun checkText(st: ErgSetup.Step): String {
        val n = st.name.orEmpty()
        val warn = st.state == ErgSetup.State.WARN
        return when (st.kind) {
            ErgSetup.Kind.TRAINER_ON -> if (warn) getString(R.string.erg_check_trainer_on_warn) else getString(R.string.erg_check_trainer_on, n)
            ErgSetup.Kind.PERMISSION -> getString(if (warn) R.string.erg_check_permission_warn else R.string.erg_check_permission)
            ErgSetup.Kind.BLUETOOTH_FREE -> if (warn) getString(R.string.erg_check_bluetooth_free_warn, n) else getString(R.string.erg_check_bluetooth_free)
            ErgSetup.Kind.OUR_SENSOR_OFF -> getString(R.string.erg_check_our_sensor_warn, n)
            ErgSetup.Kind.READ_ONLY -> getString(R.string.erg_check_read_only)
            ErgSetup.Kind.TRAINER_KNOWN -> if (warn) getString(R.string.erg_check_trainer_known_warn) else getString(R.string.erg_check_trainer_known, n)
            ErgSetup.Kind.KAROO_ANT_OFF -> if (warn) getString(R.string.erg_check_karoo_ant_warn, n) else getString(R.string.erg_check_karoo_ant)
            ErgSetup.Kind.POWER_RECORDED -> when (st.state) {
                ErgSetup.State.OK -> getString(R.string.erg_check_power, n)
                ErgSetup.State.INFO -> getString(R.string.erg_check_power_other, n)
                ErgSetup.State.WARN -> getString(R.string.erg_check_power_warn)
            }
        }
    }

    /** The Karoo's sensor list, where the checklist's fixes are made. */
    private fun openKarooSensors() {
        runCatching {
            startActivity(
                android.content.Intent().setComponent(android.content.ComponentName("io.hammerhead.settingsapp", "io.hammerhead.settingsapp.sensorList.SensorListActivity"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { timber.log.Timber.w(it, "Couldn't open Karoo Sensors") }
    }

    private fun hasBluetoothPermission() = Build.VERSION.SDK_INT < 31 ||
        BLUETOOTH_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    override fun onResume() {
        super.onResume()
        render() // the account row shows whether a key is set
    }

    /** The workout screen with a made-up workout, drawn full size and shown small (127 dp tall). */
    private fun showExample() {
        val s = store.exampleState()
        val full = ExampleScreen.draw(this, s, ExampleScreen.FULL_W, ExampleScreen.FULL_H)
        val h = dp(127)
        val small = Bitmap.createScaledBitmap(full, h * ExampleScreen.FULL_W / ExampleScreen.FULL_H, h, true)
        example.show(small, getString(R.string.example_description))
    }

    private fun render() {
        showExample()
        form.removeAllViews()

        // Appearance: Dark / Light / Auto. The page itself switches right away.
        form.addView(settingsHeading(R.drawable.ic_settings_appearance, getString(R.string.appearance)))
        form.addView(settingsIntro(getString(R.string.appearance_help)))
        form.addView(
            settingsSegmented(appearanceOptions(), store.appearance.value) { picked ->
                store.setAppearance(picked)
                recreate()
            },
        )
        form.addView(settingsDivider())

        // Tiles: Tonal / Outline (the Lap avg, Target and HR tiles on the workout screen)
        form.addView(settingsHeading(R.drawable.ic_settings_tiles, getString(R.string.tiles)))
        form.addView(settingsIntro(getString(R.string.tiles_help)))
        form.addView(
            settingsSegmented(named(R.string.tiles_tonal to false, R.string.tiles_outline to true), store.tileOutline.value) { on ->
                store.setTileOutline(on)
                render()
            },
        )
        form.addView(settingsDivider())


        // Workout screen: what each spot shows, one row per spot opening its own page
        // (docs/design/more-control). The row's second line says what's picked now.
        form.addView(settingsHeading(R.drawable.ic_settings_layout, getString(R.string.workout_screen)))
        form.addView(settingsIntro(getString(R.string.workout_screen_help)))
        val top = store.topRow.value ?: TopRow.HEART_RATE
        val topNames = if (store.topRowNone.value) getString(R.string.none) else listOfNotNull(top, store.topRowRight.value?.takeIf { it != top }).joinToString(", ") { topName(it) }
        val tileNames = { items: List<TileItem> -> items.joinToString(", ") { getString(SpotSettingsActivity.tileRow(it).second) }.ifEmpty { getString(R.string.none) } }
        listOf(
            Triple(R.drawable.ic_settings_top_row, SpotSettingsActivity.Spot.TOP_ROW, topNames),
            Triple(R.drawable.ic_settings_under, SpotSettingsActivity.Spot.UNDER_WATTS, store.underWatts.value?.let { topName(it) } ?: getString(R.string.none)),
            Triple(R.drawable.ic_settings_left_tile, SpotSettingsActivity.Spot.LEFT_TILE, tileNames(store.leftItems.value)),
            Triple(R.drawable.ic_settings_right_tile, SpotSettingsActivity.Spot.RIGHT_TILE, tileNames(store.rightItems.value)),
        ).forEach { (icon, spot, status) ->
            form.addView(settingsNavRow(icon, getString(spot.title), status) { SpotSettingsActivity.open(this, spot) })
        }
        form.addView(settingsDivider())

        // Zone colours: the chart's power zones as the Karoo, Zwift or intervals.icu colour them
        form.addView(settingsHeading(R.drawable.ic_settings_colours, getString(R.string.zone_colours)))
        form.addView(settingsIntro(getString(R.string.zone_colours_help)))
        val palettes = listOf(ZonePalette.KAROO to R.string.zone_karoo, ZonePalette.ZWIFT to R.string.zone_zwift, ZonePalette.INTERVALS to R.string.zone_intervals)
        // Each card shows its seven zones under its name (the kit's below slot, 1.9.0)
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val cards = settingsChoiceCards(
            palettes.map { (p, n) -> Triple(getString(n), null, p) }, store.zonePalette.value,
            below = { p -> zoneStrip(p, night) },
        ) { picked ->
            store.setZonePalette(picked)
            render()
        }
        form.addView(cards)
        form.addView(settingsDivider())

        // Power: how the big watts are smoothed; cadence's own smoothing when cadence is shown
        form.addView(settingsHeading(R.drawable.ic_settings_power, getString(R.string.power_smoothing)))
        form.addView(settingsIntro(getString(R.string.power_smoothing_help)))
        form.addView(
            settingsSegmented(Smoothing.entries.map { getString(it.label) to it }, store.powerSmoothing.value) { picked ->
                store.setPowerSmoothing(picked)
                render()
            },
        )
        form.addView(settingsDivider())
        // Cadence smoothing: always (cadence is on the right tile by default)
        form.addView(settingsHeading(R.drawable.ic_settings_cadence, getString(R.string.cadence_smoothing)))
        form.addView(settingsIntro(getString(R.string.cadence_smoothing_help)))
        form.addView(
            settingsSegmented(Smoothing.entries.map { getString(it.label) to it }, store.cadenceSmoothing.value) { picked ->
                store.setCadenceSmoothing(picked)
                render()
            },
        )
        form.addView(settingsDivider())

        // Trainer (indoors): ERG on an indoor ride profile (docs/design/indoor-erg)
        form.addView(settingsHeading(R.drawable.ic_settings_target, getString(R.string.erg_heading)))
        form.addView(settingsIntro(getString(R.string.erg_help)))
        form.addView(
            settingsSwitchRow(R.drawable.ic_settings_power, getString(R.string.erg_on), store.ergOn.value) { on ->
                store.setErgOn(on)
                if (on && !hasBluetoothPermission() && Build.VERSION.SDK_INT >= 31) requestPermissions(BLUETOOTH_PERMISSIONS, 1)
                render()
            },
        )
        if (store.ergOn.value) {
            // Connection: Bluetooth (the trainer the Karoo uses) or the app's own ANT+ connection.
            val conn = store.ergConnection.value
            form.addView(settingsSubLabel(getString(R.string.erg_connection)))
            form.addView(
                settingsSegmented(
                    listOf(getString(R.string.erg_connection_bluetooth) to ErgConnection.BLUETOOTH, getString(R.string.erg_connection_ant) to ErgConnection.ANT),
                    conn,
                ) { c ->
                    store.setErgConnection(c)
                    if (c == ErgConnection.BLUETOOTH && !hasBluetoothPermission() && Build.VERSION.SDK_INT >= 31) requestPermissions(BLUETOOTH_PERMISSIONS, 1)
                    render()
                },
            )
            form.addView(settingsIntro(getString(if (conn == ErgConnection.ANT) R.string.erg_connection_ant_help else R.string.erg_connection_bluetooth_help)))
            // The setup checklist (ErgSetup): every step for this connection, from the Karoo's sensors.
            val steps = devices?.let { ErgSetup.check(it, conn, hasBluetoothPermission()) }.orEmpty()
            for (st in steps) {
                val tone = when (st.state) { ErgSetup.State.OK -> SettingsTone.OK; ErgSetup.State.WARN -> SettingsTone.WARN; ErgSetup.State.INFO -> SettingsTone.NEUTRAL }
                val row = settingsInfoRow(R.drawable.ic_settings_info, checkText(st), tone)
                if (st.kind == ErgSetup.Kind.PERMISSION && st.state == ErgSetup.State.WARN && Build.VERSION.SDK_INT >= 31) {
                    row.setOnClickListener { requestPermissions(BLUETOOTH_PERMISSIONS, 1) }
                }
                form.addView(row)
            }
            if (steps.any { it.state == ErgSetup.State.WARN && it.kind != ErgSetup.Kind.PERMISSION }) {
                form.addView(settingsButton(SettingsButton.ADD, getString(R.string.erg_open_sensors)) { openKarooSensors() })
            }
            form.addView(settingsSubLabel(getString(R.string.erg_when_paused)))
            form.addView(
                settingsSegmented(RECOVERY_CHOICES.map { getString(R.string.erg_pct_ftp, it) to it }, store.ergRecoveryPct.value) { pct ->
                    store.setErgRecoveryPct(pct)
                    render()
                },
            )
            // Next step early: the trainer gets each step's watts this long before the step
            form.addView(settingsSubLabel(getString(R.string.erg_lead)))
            form.addView(settingsIntro(getString(R.string.erg_lead_help)))
            form.addView(
                settingsSegmented(LEAD_CHOICES.map { (if (it == 0) getString(R.string.off) else getString(R.string.erg_lead_sec, it)) to it }, store.ergLeadSec.value) { sec ->
                    store.setErgLeadSec(sec)
                    render()
                },
            )
            // Freeride steps (sprints, ERG off): a flat road, or a fixed brake the same for every sprint
            form.addView(settingsSubLabel(getString(R.string.erg_free)))
            form.addView(settingsIntro(getString(R.string.erg_free_help)))
            form.addView(
                settingsSegmented(FREE_CHOICES.map { (if (it == 0) getString(R.string.erg_free_road) else getString(R.string.erg_free_pct, it)) to it }, store.freeResistPct.value) { pct ->
                    store.setFreeResistPct(pct)
                    render()
                },
            )
            // Match PM (docs/design/indoor-erg/powermatch)
            val match = store.matchPm.value
            form.addView(
                settingsSwitchRow(R.drawable.ic_settings_power, getString(R.string.match_pm), match) { on ->
                    store.setMatchPm(on)
                    render()
                }.apply {
                    // Air between the When paused buttons and this row, as in the mock.
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
                },
            )
            form.addView(settingsIntro(getString(R.string.match_pm_help)))
            if (match) {
                val last = store.pmLastRide.value
                val sum = last?.summary
                when {
                    last == null || (!last.fromTrainer && sum == null) ->
                        form.addView(settingsInfoRow(R.drawable.ic_settings_info, getString(R.string.match_pm_new)))
                    last.fromTrainer ->
                        form.addView(settingsInfoRow(R.drawable.ic_settings_info, getString(R.string.match_pm_from_trainer), SettingsTone.WARN))
                    else -> form.addView(settingsInfoRow(R.drawable.ic_settings_info, matchSummary(last.pmName, sum!!), SettingsTone.OK))
                }
            }
        }
        form.addView(settingsDivider())

        // intervals.icu: one row, opens the Account page
        form.addView(
            settingsNavRow(
                R.drawable.ic_settings_person,
                getString(R.string.intervals_account),
                status = getString(if (store.hasCredentials) R.string.connected else R.string.not_connected),
                statusColor = if (store.hasCredentials) R.color.settings_ok else R.color.settings_help,
            ) { startActivity(Intent(this, AccountActivity::class.java)) },
        )

        // The first-run introduction, again (e.g. to see how to add the field to a profile)
        val intro = settingsNavRow(R.drawable.ic_settings_intro, getString(R.string.intro_again)) {
            startActivity(Intent(this, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_AGAIN, true))
        }
        settingsAppRows(
            form,
            repo = "karoo-betterintervals",
            extra = listOf(intro),
            updateHelp = getString(R.string.update_notices_help),
        ) { render() }
    }

    /** A palette's seven zones as small rounded blocks, for its choice card. */
    private fun zoneStrip(p: ZonePalette, night: Boolean) = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.HORIZONTAL
        setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, (2 * resources.displayMetrics.density).toInt())
        val d = resources.displayMetrics.density
        for (z in 1..7) {
            addView(
                android.view.View(context).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 3 * d
                        // As the graph draws them (+15 % contrast)
                        setColor(ZonePalette.boosted(p.fill(z, night), night))
                        p.edge(z, night)?.let { setStroke((1.5f * d).toInt().coerceAtLeast(1), ZonePalette.boosted(it, night)) }
                    }
                },
                android.widget.LinearLayout.LayoutParams((21 * d).toInt(), (15 * d).toInt()).apply { marginEnd = (4 * d).toInt() },
            )
        }
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** "Last ride with Power 12027, trainer vs PM: 150 W +5 %, 250 W +3 %. Cold start +7 %, warm after 12 min." */
    private fun matchSummary(pm: String?, s: PmSummary): String {
        val bands = s.bands.joinToString(", ") { (w, p) -> "$w W ${if (p >= 0) "+" else "\u2212"}${kotlin.math.abs(p)} %" }
        val head = if (pm != null) getString(R.string.match_pm_last_named, pm, bands) else getString(R.string.match_pm_last, bands)
        val cold = s.coldPct; val warm = s.warmMin
        return if (cold != null && warm != null) head + " " + getString(R.string.match_pm_cold, if (cold >= 0) "+$cold" else "\u2212${-cold}", warm) else head
    }

    companion object {
        internal val BLUETOOTH_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        internal val RECOVERY_CHOICES = listOf(40, 50, 60)
        /** Next step early, seconds: the original Tacx NEO takes about 6 to reach a step's watts, faster trainers less. */
        internal val LEAD_CHOICES = listOf(0, 2, 3, 4, 5, 6)
        /** Freeride steps: 0 = a flat road, else Resistance %. */
        internal val FREE_CHOICES = listOf(0, 10, 20, 30, 40, 50)
    }

    private fun topName(t: TopRow) = getString(
        when (t) {
            TopRow.HEART_RATE -> R.string.heart_rate
            TopRow.CADENCE -> R.string.cadence
            TopRow.TARGET -> R.string.target
            TopRow.CALORIES -> R.string.calories
            TopRow.SPEED -> R.string.speed
        },
    )

    private fun <T> named(vararg options: Pair<Int, T>) = options.map { (name, value) -> getString(name) to value }
}

/** Dark / Light / Auto, for Settings and the introduction. */
fun Context.appearanceOptions() = listOf(
    getString(R.string.appearance_dark) to Appearance.DARK,
    getString(R.string.appearance_light) to Appearance.LIGHT,
    getString(R.string.appearance_auto) to Appearance.AUTO,
)
