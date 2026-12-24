package com.rokicinemon.monitor.pdmovie

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/** Converts the 1..15 UI speed scale into the inter-command interval used by A/B ramps. */
internal fun pdmoviePositionIntervalMs(level: Int): Long =
    (130L - (level.coerceIn(1, 15) - 1) * 9L).coerceAtLeast(4L)

/** Shared REMOTE AIR BLE connection used by the Setup submenu and the LiveView focus wheel.
 * All mutable BLE/session/queue state is confined to the main thread. Android BLE callbacks
 * are explicitly marshalled there before touching that state or notifying the UI.
 */
class PdmovieBleController(
    context: Context,
    private val onState: (String) -> Unit,
    private val onDevice: (BluetoothDevice, String, Int) -> Unit
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = manager.adapter

    // The following fields are main-thread confined unless explicitly marked volatile.
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var scanTimeout: Runnable? = null
    private var gatt: BluetoothGatt? = null
    private var positionChar: BluetoothGattCharacteristic? = null
    @Volatile private var ready = false
    @Volatile private var positionIntervalMs = 45L
    private var busy = false
    private val queue = ArrayDeque<() -> Unit>()
    private var pendingPosition: Int? = null
    private var positionPosted = false
    private var positionWriteQueued = false
    private var nextDelayMs = 0L
    private var writeCompletion: ((Boolean) -> Unit)? = null
    private var minPosition = 0
    private var maxPosition = 15500
    private var positionRunnable: Runnable? = null
    // Invalidates not-yet-sent steps when the user starts another movement.
    private var positionRampGeneration = 0
    private var autoCalibrationSent = false
    private var scanFoundRemoteAir = false

    @Volatile
    var connectedName: String? = null
        private set

    val isConnected: Boolean get() = ready

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    fun setPositionRange(minimum: Int, maximum: Int) = onMain {
        val safeMin = minimum.coerceIn(0, 16000)
        minPosition = safeMin
        maxPosition = maximum.coerceIn(safeMin + 1, 16000)
    }

    fun setPositionUpdateSpeed(level: Int) {
        positionIntervalMs = pdmoviePositionIntervalMs(level)
    }

    @SuppressLint("MissingPermission")
    fun startScan() = onMain {
        val a = adapter
        if (a == null || !a.isEnabled) {
            onState("Bluetooth ist ausgeschaltet oder nicht verfügbar")
            return@onMain
        }
        stopScanInternal()
        scanFoundRemoteAir = false
        val activeScanner = try { a.bluetoothLeScanner } catch (e: SecurityException) {
            onState("Bluetooth-Berechtigung fehlt: ${e.message}")
            return@onMain
        }
        if (activeScanner == null) {
            onState("Bluetooth-Suche ist nicht verfügbar")
            return@onMain
        }
        scanner = activeScanner
        lateinit var cb: ScanCallback
        cb = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                    ?: try { result.device.name } catch (_: SecurityException) { null }
                    ?: "Unbekanntes Gerät"
                main.post {
                    if (scanCallback !== cb) return@post
                    onDevice(result.device, name, result.rssi)
                    if (name.contains("REMOTE AIR", true)) {
                        scanFoundRemoteAir = true
                        onState("REMOTE AIR gefunden")
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (scanCallback !== cb) return@post
                    cancelScanTimeout()
                    scanCallback = null
                    onState("Bluetooth-Suche fehlgeschlagen ($errorCode)")
                }
            }
        }
        scanCallback = cb
        try {
            activeScanner.startScan(cb)
            onState("Suche nach REMOTE AIR …")
            val timeout = Runnable {
                // Identity check prevents an old timeout from stopping a newer scan.
                if (scanCallback === cb) {
                    val found = scanFoundRemoteAir
                    stopScanInternal()
                    if (!found) onState("REMOTE AIR nicht gefunden") else onState("REMOTE AIR gefunden – Verbindung wird aufgebaut …")
                }
            }
            scanTimeout = timeout
            main.postDelayed(timeout, SCAN_TIMEOUT_MS)
        } catch (e: SecurityException) {
            stopScanInternal()
            onState("Bluetooth-Berechtigung fehlt: ${e.message}")
        } catch (e: Exception) {
            stopScanInternal()
            onState("Bluetooth-Suche: ${e.message ?: "unbekannter Fehler"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() = onMain { stopScanInternal() }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        cancelScanTimeout()
        val callback = scanCallback
        scanCallback = null
        try {
            if (callback != null) scanner?.stopScan(callback)
        } catch (_: SecurityException) {
            // Permission may have been revoked while scanning.
        } catch (_: Exception) {
            // Scanner may already have stopped or Bluetooth may have been disabled.
        }
        scanner = null
    }

    private fun cancelScanTimeout() {
        scanTimeout?.let { main.removeCallbacks(it) }
        scanTimeout = null
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice, name: String) = onMain {
        stopScanInternal()
        disconnectInternal(notify = false)
        connectedName = name
        autoCalibrationSent = false
        onState("Verbinde mit $name …")
        try {
            val newGatt = if (Build.VERSION.SDK_INT >= 23) {
                device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(app, false, callback)
            }
            if (newGatt == null) {
                connectedName = null
                onState("Bluetooth-Verbindung konnte nicht gestartet werden")
            } else {
                gatt = newGatt
            }
        } catch (e: SecurityException) {
            gatt = null
            connectedName = null
            ready = false
            onState("Bluetooth-Berechtigung zum Verbinden fehlt. Bitte Bluetooth-Zugriff erlauben.")
        } catch (e: Exception) {
            gatt = null
            connectedName = null
            ready = false
            onState("Verbindung fehlgeschlagen: ${e.message ?: "unbekannter Fehler"}")
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (gatt !== g) { safeClose(g); return@post }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onState("Verbindungsfehler ($status)")
                    closeGattInternal(g)
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    onState("Verbunden – REMOTE AIR wird initialisiert …")
                    try {
                        if (!g.discoverServices()) {
                            onState("GATT-Dienstsuche konnte nicht gestartet werden")
                            closeGattInternal(g)
                        }
                    } catch (e: SecurityException) {
                        onState("Bluetooth-Berechtigung zum Lesen der Gerätedienste fehlt")
                        closeGattInternal(g)
                    } catch (e: Exception) {
                        onState("GATT-Initialisierung fehlgeschlagen: ${e.message}")
                        closeGattInternal(g)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    // A remote-initiated disconnect must release the native GATT client too.
                    // Clearing only the queue leaves a stale BluetoothGatt and device name behind.
                    closeGattInternal(g)
                    onState("REMOTE AIR getrennt")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onState("GATT-Dienste konnten nicht gelesen werden (Status=$status)")
                    closeGattInternal(g)
                    return@post
                }
                positionChar = g.getService(REMOTE_AIR_SERVICE_UUID)
                    ?.getCharacteristic(REMOTE_AIR_POSITION_UUID)
                if (positionChar == null) {
                    onState("REMOTE AIR: Steuerkanal FFF2 fehlt")
                    closeGattInternal(g)
                    return@post
                }
                ready = false
                queue.clear()
                busy = false
                PdmovieFrameEncoder.handshakePackets().forEach { packet ->
                    repeat(3) { queue.add { write(g, packet, 50) } }
                }
                queue.add {
                    ready = true
                    busy = false
                    onState("REMOTE AIR verbunden – Motorkalibrierung startet …")
                    // Calibrate exactly once after the GATT handshake has completed.
                    // Never send this during app startup or before REMOTE AIR is ready.
                    if (!autoCalibrationSent) {
                        autoCalibrationSent = true
                        queue.add { write(g, PdmovieFrameEncoder.calibrationCommand()) }
                    }
                    runNext(g)
                }
                runNext(g)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            main.post {
                if (gatt !== g) return@post
                val success = status == BluetoothGatt.GATT_SUCCESS
                if (!success) onState("Motor-Befehl abgelehnt ($status)")
                val delay = nextDelayMs
                nextDelayMs = 0L
                val completion = writeCompletion
                writeCompletion = null
                if (completion != null) {
                    // Keep the queue locked through the speed interval. Otherwise a new
                    // request could start while this ramp's delayed continuation is pending.
                    val continueRamp = {
                        if (gatt === g) {
                            busy = false
                            completion(success)
                        }
                    }
                    if (delay > 0) main.postDelayed({ continueRamp() }, delay)
                    else continueRamp()
                } else {
                    busy = false
                    val continueQueue = { if (gatt === g) runNext(g) }
                    if (delay > 0) main.postDelayed({ continueQueue() }, delay)
                    else continueQueue()
                }
            }
        }
    }

    @SuppressLint("MissingPermission", "DEPRECATION")
    private fun write(
        g: BluetoothGatt,
        bytes: ByteArray,
        delayAfter: Long = 0,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (gatt !== g) {
            nextDelayMs = 0L
            busy = false
            onComplete?.invoke(false)
            return
        }
        nextDelayMs = delayAfter
        writeCompletion = onComplete
        val c = positionChar
        if (c == null) {
            writeCompletion = null
            nextDelayMs = 0L
            busy = false
            onComplete?.invoke(false)
            return
        }
        val started = try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = bytes
                g.writeCharacteristic(c)
            }
        } catch (e: SecurityException) {
            onState("Bluetooth-Berechtigung zum Senden fehlt")
            false
        } catch (_: Exception) {
            false
        }
        if (!started) {
            writeCompletion = null
            nextDelayMs = 0L
            busy = false
            onState("Motor-Befehl konnte nicht gesendet werden")
            if (onComplete != null) onComplete(false)
            else main.post { if (gatt === g) runNext(g) }
        }
    }

    private fun runNext(g: BluetoothGatt) {
        if (gatt !== g || busy || queue.isEmpty()) return
        busy = true
        queue.removeFirst().invoke()
    }

    fun sendPosition(position: Int) = onMain { queuePosition(position, false) }

    /** Flush the final thumb position after the user releases the wheel. */
    fun sendPositionFinal(position: Int) = onMain { queuePosition(position, true) }

    /**
     * Move to an A/B target using a sequence of acknowledged absolute position frames.
     * The selected speed controls the pause between frames; every frame waits for the
     * preceding GATT write callback, so BLE queue coalescing cannot discard intermediate
     * positions. A newer manual-wheel/A-B command invalidates the remaining ramp steps.
     */
    fun sendPositionRamp(
        startPosition: Int,
        targetPosition: Int,
        onPositionConfirmed: ((Int) -> Unit)? = null
    ) = onMain {
        val g = gatt ?: return@onMain
        if (!ready) return@onMain

        positionRampGeneration++
        val generation = positionRampGeneration

        // Cancel only a not-yet-dispatched wheel update. The in-flight GATT write
        // completes normally; its stale ramp callback is invalidated by generation.
        positionRunnable?.let { main.removeCallbacks(it) }
        positionRunnable = null
        positionPosted = false
        pendingPosition = null

        val start = startPosition.coerceIn(0, maxPosition)
        val target = targetPosition.coerceIn(minPosition, maxPosition)
        val positions = PdmovieFrameEncoder.buildPositionRamp(start, target, minPosition = minPosition)
        if (positions.isEmpty()) {
            onPositionConfirmed?.invoke(target)
            return@onMain
        }

        // Queue exactly one ramp task. Each next step is sent only after the prior
        // GATT write callback, so there is never a backlog of obsolete coordinates.
        queue.add {
            sendNextRampStep(g, generation, positions, 0, onPositionConfirmed)
        }
        runNext(g)
    }

    private fun sendNextRampStep(
        g: BluetoothGatt,
        generation: Int,
        positions: List<Int>,
        index: Int,
        onPositionConfirmed: ((Int) -> Unit)?
    ) {
        if (gatt !== g || generation != positionRampGeneration || !ready) {
            busy = false
            runNext(g)
            return
        }
        if (index >= positions.size) {
            busy = false
            runNext(g)
            return
        }

        busy = true
        val position = positions[index]
        write(
            g,
            PdmovieFrameEncoder.buildPositionCommand(position, maxPosition),
            positionIntervalMs
        ) { success ->
            if (!success) {
                // Stop this move on the first failed write; do not continue sending
                // stale intermediate targets after a BLE error.
                if (generation == positionRampGeneration) positionRampGeneration++
                busy = false
                runNext(g)
            } else if (generation == positionRampGeneration) {
                // Only publish positions belonging to the currently selected move.
                // An older in-flight write may finish after a newer A/B/wheel request.
                onPositionConfirmed?.invoke(position)
                sendNextRampStep(g, generation, positions, index + 1, onPositionConfirmed)
            } else {
                busy = false
                runNext(g)
            }
        }
    }

    private fun queuePosition(position: Int, immediate: Boolean) {
        // Any direct wheel command supersedes an in-progress A/B ramp.
        positionRampGeneration++
        val g = gatt ?: return
        if (!ready) return
        pendingPosition = position.coerceIn(minPosition, maxPosition)
        if (immediate) {
            positionRunnable?.let { main.removeCallbacks(it) }
            positionRunnable = null
            positionPosted = false
        } else if (positionPosted) {
            return
        }
        if (positionWriteQueued) return
        positionPosted = true
        val task = Runnable {
            positionPosted = false
            positionRunnable = null
            if (gatt !== g || positionWriteQueued) return@Runnable
            positionWriteQueued = true
            queue.add {
                // Keep exactly one queued position slot; newest pending value wins.
                val p = pendingPosition
                pendingPosition = null
                positionWriteQueued = false
                if (p == null) {
                    busy = false
                    runNext(g)
                } else {
                    write(g, PdmovieFrameEncoder.buildPositionCommand(p, maxPosition))
                }
            }
            runNext(g)
        }
        positionRunnable = task
        main.postDelayed(task, if (immediate) 0L else positionIntervalMs)
    }

    fun calibrate() = onMain {
        val currentGatt = gatt
        if (currentGatt == null || !ready) {
            onState("Bitte zuerst REMOTE AIR verbinden")
            return@onMain
        }
        queue.add { write(currentGatt, PdmovieFrameEncoder.calibrationCommand()) }
        runNext(currentGatt)
        onState("Kalibrierung gestartet – Motorbereich freihalten")
    }

    @SuppressLint("MissingPermission")
    fun disconnect() = onMain { disconnectInternal(notify = true) }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal(notify: Boolean) {
        stopScanInternal()
        ready = false
        connectedName = null
        positionRampGeneration++
        autoCalibrationSent = false
        positionChar = null
        positionRunnable?.let { main.removeCallbacks(it) }
        positionRunnable = null
        positionPosted = false
        positionWriteQueued = false
        pendingPosition = null
        queue.clear()
        busy = false
        nextDelayMs = 0L
        writeCompletion = null
        val old = gatt
        gatt = null
        try { old?.disconnect() } catch (_: SecurityException) { }
        safeClose(old)
        if (notify) onState("Nicht verbunden")
    }

    @SuppressLint("MissingPermission")
    private fun closeGattInternal(g: BluetoothGatt) {
        if (gatt === g) {
            gatt = null
            ready = false
            connectedName = null
            positionRampGeneration++
            positionChar = null
            queue.clear()
            busy = false
            positionWriteQueued = false
            pendingPosition = null
            positionRunnable?.let { main.removeCallbacks(it) }
            positionRunnable = null
            positionPosted = false
            nextDelayMs = 0L
            writeCompletion = null
            autoCalibrationSent = false
        }
        safeClose(g)
    }

    @SuppressLint("MissingPermission")
    private fun safeClose(g: BluetoothGatt?) {
        try { g?.close() } catch (_: SecurityException) { } catch (_: Exception) { }
    }

    private companion object {
        const val SCAN_TIMEOUT_MS = 10_000L
        val REMOTE_AIR_SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        val REMOTE_AIR_POSITION_UUID: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    }
}
