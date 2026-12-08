package com.daviddokakis.karoointerval

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.dsi.ant.plugins.antplus.pcc.AntPlusFitnessEquipmentPcc
import com.dsi.ant.plugins.antplus.pcc.defines.RequestAccessResult
import com.dsi.ant.plugins.antplus.pccbase.PccReleaseHandle
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.internal.Emitter
import io.hammerhead.karooext.models.ConnectionStatus
import io.hammerhead.karooext.models.DataPoint
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.Device
import io.hammerhead.karooext.models.DeviceEvent
import io.hammerhead.karooext.models.ManufacturerInfo
import io.hammerhead.karooext.models.OnConnectionStatus
import io.hammerhead.karooext.models.OnDataPoint
import io.hammerhead.karooext.models.OnManufacturerInfo
import io.hammerhead.karooext.models.ReleaseAnt
import io.hammerhead.karooext.models.RequestAnt
import timber.log.Timber

/**
 * The trainer as a sensor in the Karoo's list (Sensors › Add sensor › the trainer BetterIntervals
 * lists): power, cadence and speed from the app's own ANT+ connection ([AntFecTrainer]). The
 * Karoo can't share a trainer's ANT+ connection with the app, so with Settings › Trainer ›
 * Connection › ANT+ the Karoo records the trainer through this sensor instead of its own ANT+
 * pairing, and sees the same connection the app controls.
 *
 * Offered only with Connection › ANT+; Bluetooth riders don't see it.
 */
class TrainerSensor(
    private val context: Context,
    private val extension: String,
    private val link: AntFecTrainer,
    private val store: PlanStore,
    private val karoo: KarooSystemService,
    /** The ANT+ trainers paired on the Karoo: device number and name. */
    private val knownTrainers: () -> List<Pair<Int, String>>,
) {
    private val main = Handler(Looper.getMainLooper())

    fun device(number: Int, name: String) = Device(
        extension, uid(number),
        listOf(DataType.Source.POWER, DataType.Source.CADENCE, DataType.Source.SPEED, DISTANCE_STEP),
        context.getString(R.string.sensor_name, name),
    )

    /**
     * Karoo Sensors › Add sensor: the ANT+ trainers the Karoo knows, and the first one heard
     * nearby (a trainer the Karoo itself is connected to can't be heard, see [AntFecTrainer]).
     */
    fun scan(emitter: Emitter<Device>) {
        if (store.ergConnection.value != ErgConnection.ANT) return
        val offered = java.util.Collections.synchronizedSet(HashSet<Int>())
        fun offer(n: Int, name: String) {
            if (!offered.add(n)) return
            Timber.i("Sensor scan: offering trainer %d (%s)", n, name)
            emitter.onNext(device(n, name))
        }
        // Not inside the Karoo's startScan call: it only listens once that returns (its sample waits too).
        val known = Runnable { knownTrainers().forEach { (n, name) -> offer(n, name) } }
        main.postDelayed(known, 1_000)
        var handle: PccReleaseHandle<AntPlusFitnessEquipmentPcc>? = null
        main.postDelayed({
            handle = runCatching {
                AntPlusFitnessEquipmentPcc.requestNewOpenAccess(
                    context.applicationContext, 0, 0,
                    { result, code, _ ->
                        if (code == RequestAccessResult.SUCCESS && result != null) {
                            val n = result.antDeviceNumber
                            Timber.i("Sensor scan: heard ANT+ trainer %d", n)
                            result.releaseAccess()
                            offer(n, context.getString(R.string.sensor_trainer_number, n))
                        }
                    },
                    { },
                    { _, _, _, _ -> },
                )
            }.onFailure { Timber.w(it, "Sensor scan") }.getOrNull()
        }, 1_000)
        emitter.setCancellable { main.removeCallbacks(known); main.post { runCatching { handle?.close() } } }
    }

    /** The Karoo connects to the sensor (whenever the profile has it on, riding or not). */
    fun connect(uid: String, emitter: Emitter<DeviceEvent>) {
        val n = numberOf(uid)
        if (n == null) { emitter.onNext(OnConnectionStatus(ConnectionStatus.DISCONNECTED)); return }
        val l = object : AntFecTrainer.Listener {
            @Volatile var last: AntFecTrainer.Reading? = null
            var makerSent = false
            override fun onLink(link: ErgLink) {
                emitter.onNext(
                    OnConnectionStatus(
                        when (link) {
                            ErgLink.READY -> ConnectionStatus.CONNECTED
                            ErgLink.CONNECTING, ErgLink.LOST -> ConnectionStatus.SEARCHING
                            ErgLink.OFF -> ConnectionStatus.DISCONNECTED
                        },
                    ),
                )
            }
            override fun onReading(r: AntFecTrainer.Reading) { last = r }
            override fun onMaker(manufacturerId: Int, model: Int) {
                if (makerSent) return
                makerSent = true
                emitter.onNext(OnManufacturerInfo(ManufacturerInfo(makerName(manufacturerId), n.toString(), model.toString())))
            }
        }
        // The Karoo wants a reading every second, even if unchanged; nothing when the trainer is
        // quiet. The ride's distance goes on a steady half-second beat of its own thread, from the
        // newest speed, so neither a busy main thread nor a pause in the trainer's pages loses any
        // (8 Dec: one second in five went uncounted, 26.9 km against 32.7 km by speed).
        val steps = DistanceSteps()
        val beatThread = HandlerThread("trainer-sensor").apply { start() }
        val beat = Handler(beatThread.looper)
        val startedAt = SystemClock.uptimeMillis()
        var beats = 0L
        var minuteMetres = 0.0
        val tick = object : Runnable {
            override fun run() {
                beats++
                val r = l.last
                val now = System.currentTimeMillis()
                val fresh = r != null && now - r.atMs < STALE_MS
                if (fresh && beats % 2 == 0L) {
                    r!!.watts?.let { emitter.onNext(point(DataType.Source.POWER, DataType.Field.POWER, it.toDouble(), uid)) }
                    r.cadence?.let { emitter.onNext(point(DataType.Source.CADENCE, DataType.Field.CADENCE, it.toDouble(), uid)) }
                    r.speedMps?.let { emitter.onNext(point(DataType.Source.SPEED, DataType.Field.SPEED, it, uid)) }
                }
                // Speed alone doesn't add up the ride's distance: the Karoo wants the metres since the last step.
                val metres = steps.next(r?.speedMps, r?.atMs, now)
                if (metres > 0) emitter.onNext(point(DISTANCE_STEP, DataType.Field.DISTANCE, metres, uid))
                minuteMetres += metres
                if (beats % (60_000 / DistanceSteps.BEAT_MS) == 0L) {
                    Timber.i("Sensor: %.0f m in the last minute (%s)", minuteMetres, steps.drain())
                    minuteMetres = 0.0
                }
                beat.postAtTime(this, startedAt + (beats + 1) * DistanceSteps.BEAT_MS)
            }
        }
        Timber.i("Sensor: Karoo connects to trainer %d", n)
        karoo.dispatch(RequestAnt(RADIO_ID))
        link.attachSensor(n, l)
        beat.postAtTime(tick, startedAt + DistanceSteps.BEAT_MS)
        emitter.setCancellable {
            Timber.i("Sensor: Karoo lets go of trainer %d", n)
            beat.removeCallbacks(tick)
            beatThread.quitSafely()
            link.detachSensor(l)
            karoo.dispatch(ReleaseAnt(RADIO_ID))
        }
    }

    private fun point(type: String, field: String, v: Double, uid: String) =
        OnDataPoint(DataPoint(type, values = mapOf(field to v), sourceId = uid))

    companion object {
        private const val PREFIX = "fec-"
        private const val STALE_MS = 3_000L
        private const val RADIO_ID = "trainer-sensor"

        /**
         * The metres a speed sensor covered since its last reading: what the Karoo adds up as the
         * ride's distance (it isn't in karoo-ext's [DataType.Source]; karoo-wattspeed uses it too).
         */
        const val DISTANCE_STEP = "TYPE_SPD_DISTANCE_DIFF_ID"

        fun uid(number: Int) = "$PREFIX$number"

        /** The ANT+ number from the sensor's uid, or from its id in the Karoo's list ("intervalscreen::fec-22877"). */
        fun numberOf(id: String): Int? {
            val uid = id.substringAfterLast("::")
            return if (uid.startsWith(PREFIX)) uid.removePrefix(PREFIX).toIntOrNull() else null
        }

        /** ANT+ manufacturer ids of the usual trainer makers. */
        fun makerName(id: Int): String? = when (id) {
            1 -> "Garmin"
            32 -> "Wahoo"
            86 -> "Elite"
            89 -> "Tacx"
            else -> null
        }
    }
}

/**
 * The ride distance the sensor hands the Karoo: a step every [BEAT_MS], the trainer's newest speed
 * × the beat. The speed holds for [HOLD_MS] while the trainer's pages pause (a busy ANT+ link), so
 * a pause costs nothing; longer than that, the trainer has gone and no distance adds up.
 *
 * Not the trainer's own distance count: through the ANT+ plugin the original Tacx NEO's count
 * stalls for 10–15 s at a time and never makes it up, the more the faster the rider (5 Dec, 75 min
 * at 34 km/h: 25.3 km counted against 41.9 km by speed; 3 Dec at 21 km/h: 92 %). Nor the time
 * since the last step, measured: on 8 Dec that lost one second in five, while a probe sensor's
 * steady beats (0.25–1 s, fixed metres) were counted in full.
 */
class DistanceSteps {
    private var speed: Double? = null
    private var speedAtMs = 0L
    private var beats = 0
    private var held = 0
    private var without = 0

    /** Metres for one beat at [nowMs], with the trainer's newest [speedMps] read at [atMs]. */
    fun next(speedMps: Double?, atMs: Long?, nowMs: Long): Double {
        if (speedMps != null && atMs != null && atMs >= speedAtMs) { speed = speedMps; speedAtMs = atMs }
        beats++
        val s = speed?.takeIf { nowMs - speedAtMs <= HOLD_MS }
        when {
            s == null -> without++
            nowMs - speedAtMs > FRESH_MS -> held++
        }
        return (s ?: 0.0).coerceIn(0.0, MAX_MPS) * BEAT_MS / 1000.0
    }

    /** "120 beats, 3 on a held speed, 0 without": since the last call, for the log. */
    fun drain(): String = "$beats beats, $held on a held speed, $without without".also { beats = 0; held = 0; without = 0 }

    companion object {
        const val BEAT_MS = 500L
        /** A reading this old is the trainer's latest as it comes. */
        private const val FRESH_MS = 1_500L
        /** How long a speed carries on while the trainer's pages pause. */
        const val HOLD_MS = 10_000L
        /** 108 km/h: anything faster is a glitch. */
        private const val MAX_MPS = 30.0
    }
}
