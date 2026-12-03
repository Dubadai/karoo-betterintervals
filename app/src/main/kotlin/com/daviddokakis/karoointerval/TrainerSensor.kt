package com.daviddokakis.karoointerval

import android.content.Context
import android.os.Handler
import android.os.Looper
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
        // The Karoo wants a reading every second, even if unchanged; nothing when the trainer is quiet.
        val steps = DistanceSteps()
        val tick = object : Runnable {
            override fun run() {
                val r = l.last
                val now = System.currentTimeMillis()
                if (r != null && now - r.atMs < STALE_MS) {
                    r.watts?.let { emitter.onNext(point(DataType.Source.POWER, DataType.Field.POWER, it.toDouble(), uid)) }
                    r.cadence?.let { emitter.onNext(point(DataType.Source.CADENCE, DataType.Field.CADENCE, it.toDouble(), uid)) }
                    r.speedMps?.let { emitter.onNext(point(DataType.Source.SPEED, DataType.Field.SPEED, it, uid)) }
                    // Speed alone doesn't add up the ride's distance: the Karoo wants the metres since the last reading.
                    val metres = steps.next(r.distanceM, r.speedMps, now)
                    if (metres > 0) emitter.onNext(point(DISTANCE_STEP, DataType.Field.DISTANCE, metres, uid))
                } else {
                    steps.reset()
                }
                main.postDelayed(this, 1_000)
            }
        }
        Timber.i("Sensor: Karoo connects to trainer %d", n)
        karoo.dispatch(RequestAnt(RADIO_ID))
        link.attachSensor(n, l)
        main.post(tick)
        emitter.setCancellable {
            Timber.i("Sensor: Karoo lets go of trainer %d", n)
            main.removeCallbacks(tick)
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
 * The ride distance the sensor hands the Karoo, a step per reading: the trainer's own distance
 * count when it keeps one (FE-C trainers do), else speed × time. No step for the first reading,
 * after a gap or when the count goes back (the trainer or the connection restarted), so a dropout
 * never adds a jump.
 *
 * The count moves in jumps, not every reading (the original Tacx NEO's about every 10 s, ~100 m at
 * 35 km/h), so a jump is judged against the time since the count last moved, not since the last
 * reading: judged per reading, most were taken for glitches and a 45 min ride came out 3.6 km.
 */
class DistanceSteps {
    /** The trainer's count when it last moved, and when that was. */
    private var lastM: Long? = null
    private var movedAtMs: Long? = null
    private var lastAtMs: Long? = null

    /** Metres since the previous reading. */
    fun next(distanceM: Long?, speedMps: Double?, nowMs: Long): Double {
        val prevAtMs = lastAtMs
        lastAtMs = nowMs
        val sec = if (prevAtMs == null) 0.0 else (nowMs - prevAtMs) / 1000.0
        if (prevAtMs == null || sec <= 0 || sec > MAX_GAP_S) {
            // First reading, or after a gap: start again from here
            lastM = distanceM; movedAtMs = nowMs
            return 0.0
        }
        if (distanceM == null) {
            lastM = null
            return (speedMps ?: 0.0).coerceIn(0.0, MAX_MPS) * sec
        }
        val prevM = lastM
        if (prevM == null) { lastM = distanceM; movedAtMs = nowMs; return 0.0 }
        if (distanceM == prevM) return 0.0
        val since = (nowMs - (movedAtMs ?: prevAtMs)) / 1000.0
        val metres = (distanceM - prevM).toDouble()
        lastM = distanceM; movedAtMs = nowMs
        return if (metres > 0 && metres <= MAX_MPS * since) metres else 0.0
    }

    fun reset() {
        lastM = null
        movedAtMs = null
        lastAtMs = null
    }

    companion object {
        private const val MAX_GAP_S = 3.0
        /** 108 km/h: anything faster between two readings is a glitch. */
        private const val MAX_MPS = 30.0
    }
}
