package com.daviddokakis.karoointerval

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.util.UUID

/** How the link to the trainer is doing, for the ERG pill. */
enum class ErgLink { OFF, CONNECTING, READY, LOST }

/**
 * The smart trainer over Bluetooth: find it, connect, take control, set target power, hand it
 * back. The Karoo itself only controls trainers over ANT+, so the trainer's Bluetooth side is free
 * (docs/design/indoor-erg). Two ways to talk to it: FTMS (Fitness Machine Service, the standard;
 * Wahoo, newer Tacx) and, for trainers without it, ANT+ FE-C tunnelled over Bluetooth (Tacx,
 * [FecBle]). FTMS wins when a trainer has both.
 *
 * The trainer is the one paired on the Karoo: a Bluetooth trainer by its address, an ANT+ one by
 * its device number, which trainers also put in their Bluetooth name ("KICKR CORE 6F14" is
 * ANT+ 28436, [FecBle.nameMatches]). Never a trainer we can't match: in a gym that could be
 * someone else's.
 *
 * GATT operations run one at a time on the main thread. Reconnects by itself while [want] is set.
 */
@SuppressLint("MissingPermission")
class ErgTrainer(context: Context) : TrainerLink {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val _link = MutableStateFlow(ErgLink.OFF)
    override val link: StateFlow<ErgLink> = _link
    /** The trainer's own watts (FTMS Indoor Bike Data) and when they came, for Match PM. */
    @Volatile override var watts: Int? = null
        private set
    @Volatile override var wattsAtMs = 0L
        private set

    /** Why the link is [ErgLink.LOST], for the log and Settings. */
    @Volatile override var problem: String? = null
        private set

    private var want: Match? = null
    private var gatt: BluetoothGatt? = null
    private var scanCb: ScanCallback? = null
    private val queue = ArrayDeque<(BluetoothGatt) -> Boolean>()
    private var busy = false
    private var controlled = false
    /** Connected and subscribed: control can be asked for. */
    private var ready = false
    private var retryMs = RETRY_MIN_MS
    private var pending: Int? = null
    /** How we talk to the connected trainer: FE-C over Bluetooth instead of FTMS. */
    private var fec = false
    /** Holding a Resistance level or a slope (a freeride or tagged step over FE-C): released like ERG. */
    private var resisting = false

    /**
     * The trainer to look for: a Bluetooth address, or an ANT+ device number. [overAnt]: drive it
     * over ANT+ FE-C ourselves ([AntFecTrainer]), because the Karoo has it paired but switched off
     * on this profile, so its ANT+ channel is free ([ErgController.trainerIn]). Otherwise an ANT+
     * number is found on the trainer's Bluetooth side by name.
     */
    data class Match(val address: String? = null, val antNumber: Int? = null, val overAnt: Boolean = false)

    override fun start(match: Match) {
        main.post {
            if (want == match && _link.value != ErgLink.OFF) return@post
            stopNow()
            want = match
            connectOrScan()
        }
    }

    /** Sends [watts] as soon as the trainer is ready (only the newest counts). */
    override fun setTarget(watts: Int) {
        main.post {
            pending = watts
            resisting = false
            if (controlled) flush() else if (ready) requestControl()
        }
    }

    /** Hands the trainer back (FTMS reset; FE-C: a flat road) but stays connected. */
    override fun release() {
        main.post {
            pending = null
            if (controlled || resisting) { Timber.i("ERG: handed the trainer back"); writeCmd(handBack()); controlled = false; resisting = false }
        }
    }

    private fun handBack(): ByteArray = if (fec) FecBle.flatRoad() else byteArrayOf(OP_RESET)

    /** FE-C: page 48 at [pct] %; FTMS trainers get the hand-back (their resistance levels differ). */
    override fun resistance(pct: Int) {
        if (!fec) return release()
        main.post {
            pending = null
            controlled = false
            resisting = true
            Timber.i("ERG: resistance %d %% (FE-C)", pct)
            writeCmd(FecBle.basicResistance(pct))
        }
    }

    /** FE-C: page 51 at [gradePct] %; FTMS trainers get the hand-back (no simulation over FTMS yet). */
    override fun road(gradePct: Float) {
        if (!fec) return release()
        main.post {
            pending = null
            controlled = false
            resisting = true
            Timber.i("ERG: road %.1f %% (FE-C)", gradePct)
            writeCmd(FecBle.road(gradePct))
        }
    }

    /** FTMS asks for control and waits for the answer; FE-C has no such step. */
    private fun requestControl() {
        if (!fec) return writeCp(byteArrayOf(OP_REQUEST_CONTROL))
        Timber.i("ERG: controlling the trainer over FE-C")
        controlled = true
        flush()
    }

    /** Hands back and disconnects. */
    override fun stop() { main.post { stopNow() } }

    private fun stopNow() {
        main.removeCallbacksAndMessages(null)
        want = null
        pending = null
        stopScan()
        gatt?.let { g ->
            if (controlled || resisting) {
                // Best effort: the reset goes out before the disconnect when the link is up.
                commandChar(g)?.let { c ->
                    c.writeType = writeTypeOf(c)
                    c.value = handBack()
                    g.writeCharacteristic(c)
                }
            }
            main.postDelayed({ g.disconnect(); g.close() }, 300)
        }
        gatt = null
        controlled = false; resisting = false; ready = false
        queue.clear(); busy = false
        _link.value = ErgLink.OFF
    }

    // ---- find ----------------------------------------------------------------------------------

    private fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                app.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)

    private fun adapter() = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private fun connectOrScan() {
        val m = want ?: return
        if (!hasPermission()) return lost("no Bluetooth permission")
        val adapter = adapter() ?: return lost("no Bluetooth")
        if (!adapter.isEnabled) return lost("Bluetooth off")
        _link.value = ErgLink.CONNECTING
        val address = m.address ?: knownAddress
        if (address != null) connect(address) else scan()
    }

    private fun scan() {
        val scanner = adapter()?.bluetoothLeScanner ?: return lost("no Bluetooth scanner")
        val number = want?.antNumber ?: return lost("trainer has no number")
        val seen = mutableSetOf<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (!FecBle.nameMatches(name, number)) { if (seen.add(name)) Timber.i("ERG: saw %s, not trainer %d", name, number); return }
                Timber.i("ERG: found %s (%s)", name, r.device.address)
                main.post { stopScan(); knownAddress = r.device.address; connect(r.device.address) }
            }
            override fun onScanFailed(code: Int) { main.post { lost("scan failed $code") } }
        }
        scanCb = cb
        val filters = listOf(FTMS, FecBle.SERVICE).map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        scanner.startScan(filters,ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        main.postDelayed({ if (scanCb === cb) { stopScan(); lost("trainer not found") } }, SCAN_MS)
    }

    private fun stopScan() {
        scanCb?.let { cb -> runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) } }
        scanCb = null
    }

    // ---- connect -------------------------------------------------------------------------------

    private fun connect(address: String) {
        val device = runCatching { adapter()?.getRemoteDevice(address) }.getOrNull() ?: return lost("bad address")
        gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) { g.discoverServices(); return@post }
                g.close(); gatt = null; controlled = false; resisting = false; ready = false
                queue.clear(); busy = false
                lost("disconnected ($status)")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val ftms = g.getService(FTMS)?.takeIf { it.getCharacteristic(CONTROL_POINT) != null }
                val fecSvc = g.getService(FecBle.SERVICE)?.takeIf { it.getCharacteristic(FecBle.TX) != null }
                val svc = ftms ?: fecSvc ?: return@post lost("no FTMS or FE-C on this trainer")
                fec = ftms == null
                val subs = if (fec) listOf(FecBle.RX) else listOf(CONTROL_POINT, STATUS, INDOOR_BIKE_DATA)
                for (u in subs) {
                    val c = svc.getCharacteristic(u) ?: continue
                    enqueue { gg ->
                        gg.setCharacteristicNotification(c, true)
                        val d = c.getDescriptor(CCCD) ?: return@enqueue false
                        d.value = if (u == CONTROL_POINT) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        gg.writeDescriptor(d)
                    }
                }
                Timber.i(
                    "ERG: connected to the trainer over %s (power data: %s)", if (fec) "FE-C" else "FTMS",
                    svc.getCharacteristic(if (fec) FecBle.RX else INDOOR_BIKE_DATA) != null,
                )
                ready = true
                retryMs = RETRY_MIN_MS
                problem = null
                _link.value = ErgLink.READY
                // Control only once there's a target: before START the trainer stays free.
                if (pending != null) requestControl()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { main.post { next() } }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { main.post { next() } }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            main.post {
                when (c.uuid) {
                    INDOOR_BIKE_DATA -> parsePower(v)?.let { watts = it; wattsAtMs = System.currentTimeMillis() }
                    FecBle.RX -> FecBle.parsePower(v)?.let { watts = it; wattsAtMs = System.currentTimeMillis() }
                    CONTROL_POINT -> onResponse(v.getOrNull(1)?.toInt() ?: -1, v.getOrNull(2)?.toInt() ?: -1)
                    STATUS -> if ((v.getOrNull(0)?.toInt() ?: 0) and 0xFF == 0xFF) {
                        Timber.w("ERG: trainer says control was lost")
                        controlled = false
                        if (pending != null) requestControlLater()
                    }
                }
            }
        }
    }

    private fun onResponse(op: Int, result: Int) {
        if (result != RESULT_SUCCESS) Timber.w("ERG: op 0x%02x answered %d", op, result)
        when (op) {
            OP_REQUEST_CONTROL.toInt() -> if (result == RESULT_SUCCESS) {
                Timber.i("ERG: trainer gave control")
                controlled = true
                writeCp(byteArrayOf(OP_START))
                flush()
            } else {
                lost("trainer refused control")
            }
        }
    }

    private fun requestControlLater() {
        main.postDelayed({ if (ready && !controlled && want != null) writeCp(byteArrayOf(OP_REQUEST_CONTROL)) }, 2_000)
    }

    private fun flush() {
        val w = pending ?: return
        val clamped = w.coerceIn(0, ErgPlanner.MAX_WATTS)
        if (fec) writeCmd(FecBle.targetPower(clamped))
        else writeCp(byteArrayOf(OP_TARGET_POWER, (clamped and 0xFF).toByte(), (clamped shr 8 and 0xFF).toByte()))
    }

    private fun lost(why: String) {
        Timber.w("ERG: %s", why)
        problem = why
        stopScan()
        gatt?.close(); gatt = null; controlled = false; resisting = false; ready = false
        queue.clear(); busy = false
        if (want == null) { _link.value = ErgLink.OFF; return }
        _link.value = ErgLink.LOST
        // An address found by scanning that no longer answers: scan again next time.
        if (want?.address == null) knownAddress = null
        val delay = retryMs
        retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
        main.postDelayed({ if (want != null) connectOrScan() }, delay)
    }

    // ---- queue ---------------------------------------------------------------------------------

    /** An FTMS control point op (only on an FTMS trainer). */
    private fun writeCp(bytes: ByteArray) { if (!fec) writeCmd(bytes) }

    /** The FTMS control point, or FE-C's write characteristic. */
    private fun commandChar(g: BluetoothGatt): BluetoothGattCharacteristic? =
        if (fec) g.getService(FecBle.SERVICE)?.getCharacteristic(FecBle.TX)
        else g.getService(FTMS)?.getCharacteristic(CONTROL_POINT)

    /** With a response where the trainer offers it (some FE-C trainers only take writes without). */
    private fun writeTypeOf(c: BluetoothGattCharacteristic): Int =
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

    private fun writeCmd(bytes: ByteArray) {
        val c = gatt?.let { commandChar(it) } ?: return
        enqueue { g ->
            c.writeType = writeTypeOf(c)
            c.value = bytes
            g.writeCharacteristic(c)
        }
    }

    private fun enqueue(op: (BluetoothGatt) -> Boolean) { queue.addLast(op); if (!busy) next() }

    private fun next() {
        busy = false
        val g = gatt ?: return
        while (queue.isNotEmpty()) {
            if (queue.removeFirst()(g)) { busy = true; return }
        }
    }

    companion object {
        fun uuid16(v: Int): UUID = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v))
        val FTMS = uuid16(0x1826)
        val CONTROL_POINT = uuid16(0x2AD9)
        val STATUS = uuid16(0x2ADA)
        val INDOOR_BIKE_DATA = uuid16(0x2AD2)
        val CCCD = uuid16(0x2902)
        const val OP_REQUEST_CONTROL: Byte = 0x00
        const val OP_RESET: Byte = 0x01
        const val OP_TARGET_POWER: Byte = 0x05
        const val OP_START: Byte = 0x07
        const val RESULT_SUCCESS = 1
        const val SCAN_MS = 20_000L
        const val RETRY_MIN_MS = 3_000L
        const val RETRY_MAX_MS = 30_000L

        /**
         * Instantaneous power from an FTMS Indoor Bike Data notification: flags (uint16), then the
         * fields the flags announce in order, power (sint16) after speed, average speed, cadence,
         * average cadence, distance and resistance.
         */
        fun parsePower(v: ByteArray): Int? {
            if (v.size < 2) return null
            val flags = (v[0].toInt() and 0xFF) or ((v[1].toInt() and 0xFF) shl 8)
            if (flags and (1 shl 6) == 0) return null
            var i = 2
            if (flags and 1 == 0) i += 2          // instantaneous speed ("more data" bit clear)
            if (flags and (1 shl 1) != 0) i += 2  // average speed
            if (flags and (1 shl 2) != 0) i += 2  // instantaneous cadence
            if (flags and (1 shl 3) != 0) i += 2  // average cadence
            if (flags and (1 shl 4) != 0) i += 3  // total distance
            if (flags and (1 shl 5) != 0) i += 2  // resistance level
            if (v.size < i + 2) return null
            return ((v[i].toInt() and 0xFF) or (v[i + 1].toInt() shl 8)).toShort().toInt()
        }

        /** The address found for an ANT+ trainer, so a reconnect skips the scan. */
        @Volatile var knownAddress: String? = null
    }
}
