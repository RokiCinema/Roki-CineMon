package com.rokicinemon.monitor.camera

import android.content.Context
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rokicinemon.monitor.camera.panasonic.PreviewStreamWorker
import com.rokicinemon.monitor.camera.panasonic.PreviewStreamMode
import com.rokicinemon.monitor.camera.panasonic.PanasonicCameraSession
import com.rokicinemon.monitor.camera.panasonic.CameraPropertyDescriptor
import com.rokicinemon.monitor.camera.panasonic.CameraSettingCategory
import com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec
import com.rokicinemon.monitor.camera.panasonic.PanasonicPropertyCode
import com.rokicinemon.monitor.camera.panasonic.PanasonicProtocolCatalog
import com.rokicinemon.monitor.camera.panasonic.PanasonicRecordingStatus
import com.rokicinemon.monitor.camera.panasonic.PanasonicRecordingTimeEstimator
import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics
import com.rokicinemon.monitor.camera.protocol.ProtocolResultCode
import com.rokicinemon.monitor.camera.protocol.UsbPtpChannel
import com.rokicinemon.monitor.camera.usb.CameraUsbAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** USB-only PTP connection and LiveView owner. All blocking PTP work runs on IO. */
class CameraLinkController(
    context: Context,
    private val scope: CoroutineScope,
    private val onStatus: (String) -> Unit,
    private val onFrame: (android.graphics.Bitmap) -> Unit,
) {
    val connector = CameraUsbAccess(context.applicationContext)
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var transport: UsbPtpChannel? = null
    @Volatile private var camera: PanasonicCameraSession? = null
    @Volatile private var loop: PreviewStreamWorker? = null
    private var connectJob: Job? = null
    @Volatile private var connecting = false
    @Volatile private var lastUsbDevice: UsbDevice? = null
    @Volatile private var manualDisconnect = false

    /** Called on the main thread when the camera reports recording started (true) or stopped (false). */
    @Volatile var onRecordingState: ((Boolean) -> Unit)? = null

    /** Called on the main thread when Panasonic PollEvents reports playback entered/exited. */
    @Volatile var onPlaybackState: ((Boolean) -> Unit)? = null

    /** Called when the camera reports that its recording-quality property changed externally. */
    @Volatile var onMovieQualityChanged: (() -> Unit)? = null
    @Volatile private var movieQualityRefreshJob: Job? = null
    @Volatile private var movieQualityPollJob: Job? = null
    @Volatile private var recordingStatusPollJob: Job? = null
    @Volatile private var recLastKnown = false
    @Volatile private var playbackLastKnown: Boolean? = null
    @Volatile private var lastCameraModeDialCode: Int? = null

    /** Preview modes reported by the camera; empty until a camera is connected. */
    @Volatile var liveviewModes: List<PreviewStreamMode> = emptyList()
        private set

    /** Most recent preview mode confirmed by the camera. */
    @Volatile var activeMode: PreviewStreamMode? = null
        private set

    @Volatile var lastFrameWidth: Int = 0
        private set
    @Volatile var lastFrameHeight: Int = 0
        private set

    val isConnected: Boolean get() = camera != null

    val isBusy: Boolean get() = connecting

    /** Returns the USB devices that expose a compatible PTP interface. */
    fun listConnectedCameras(): List<UsbDevice> = connector.discoverCompatibleCameras()

    /** Requests USB access, opens the PTP session, and starts the camera preview pipeline. */
    fun connectCamera(device: UsbDevice) {
        if (connecting || camera != null) return
        manualDisconnect = false
        lastUsbDevice = device
        connecting = true
        connector.requestUsbAccess(device) { granted ->
            if (!granted) {
                connecting = false
                postStatusUpdate("USB-Zugriff wurde nicht erlaubt.")
                return@requestUsbAccess
            }
            connectJob = scope.launch(Dispatchers.IO) {
                try {
                    // If the previous Activity was closed while the camera stayed plugged in,
                    // wait until its graceful PTP/LiveView shutdown releases the USB interface.
                    pendingReleaseJob?.let { previousRelease ->
                        if (previousRelease.isActive) {
                            ConnectionDiagnostics.appendDiagnosticEntry("USB-START: warte auf Freigabe der vorherigen App-Sitzung")
                            previousRelease.join()
                        }
                        if (pendingReleaseJob === previousRelease) pendingReleaseJob = null
                    }
                    postStatusUpdate("USB-Kamera wird geöffnet …")
                    ConnectionDiagnostics.appendDiagnosticEntry("USB-RECONNECT: beginne neuen Gerätezugriff (VID=0x%04X PID=0x%04X)".format(device.vendorId, device.productId))
                    val openedTransport = connector.openUsbDevice(device)
                    transport = openedTransport
                    ConnectionDiagnostics.appendDiagnosticEntry("USB-RECONNECT: USB-Interface geöffnet; starte PTP-Sitzungsaufbau")
                    postStatusUpdate("USB verbunden – PTP-Sitzung wird geöffnet …")
                    val openedCamera = PanasonicCameraSession(openedTransport)
                    camera = openedCamera
                    openedCamera.openCameraSession()
                    val identity = openedCamera.deviceInfo
                    // The model field alone is the allow-list criterion. Do not require the
                    // manufacturer string: some PTP implementations report it inconsistently.
                    val isExactDcS5 = identity?.model?.trim()?.equals("DC-S5", ignoreCase = true) == true
                    if (!isExactDcS5) {
                        val manufacturer = identity?.manufacturer?.ifBlank { "unbekannt" } ?: "nicht verfügbar"
                        val model = identity?.model?.ifBlank { "unbekannt" } ?: "nicht verfügbar"
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "GERÄTEFREIGABE ABGELEHNT: Modell='$model'; erlaubt ist ausschließlich DC-S5 (Herstellerangabe='$manufacturer')",
                        )
                        throw UnsupportedCameraException(manufacturer, model)
                    }
                    ConnectionDiagnostics.appendDiagnosticEntry("GERÄTEFREIGABE OK: Modell DC-S5 erkannt (Herstellerangabe nicht ausschlaggebend)")
                    ConnectionDiagnostics.appendDiagnosticEntry("USB-RECONNECT: Standard- und Panasonic-PTP-Sitzung geöffnet")
                    // One-time, read-only investigation of Panasonic 0x9107. The response is
                    // logged raw; no undocumented field is interpreted as storage capacity.
                    openedCamera.diagnoseFreeSpaceBlock("VERBUNDEN")
                    registerCameraCallbacks(openedCamera)
                    recLastKnown = false
                    playbackLastKnown = null
                    postStatusUpdate("${openedCamera.modelName ?: "Lumix"} verbunden – LiveView startet …")
                    postStatusUpdate("PTP verbunden – LiveView wird gestartet …")
                    openedCamera.startPreviewStream()
                    applyPreferredPreviewMode(openedCamera)
                    val live = createPreviewWorker(openedCamera)
                    loop = live
                    live.launchPreviewWorker()
                    startMovieQualityPolling(openedCamera)
                    startRecordingStatusPolling(openedCamera)
                    postStatusUpdate("USB verbunden – LiveView aktiv")
                } catch (cancelled: CancellationException) {
                    // Activity recreation/close can cancel lifecycleScope while a connection is
                    // still being established. Try to close any PTP session already opened before
                    // releasing USB; a hard close here leaves SessionAlreadyOpen on the camera.
                    try { closeOnIoThread(forceUsbReset = false) } catch (_: Throwable) {
                        try { closeOnIoThread(forceUsbReset = true) } catch (_: Throwable) { }
                    }
                    throw cancelled
                } catch (t: UnsupportedCameraException) {
                    Log.w(TAG, "Unsupported USB camera rejected: ${t.message}")
                    try { closeOnIoThread(forceUsbReset = false) } catch (_: Throwable) {
                        try { closeOnIoThread(forceUsbReset = true) } catch (_: Throwable) { }
                    }
                    postStatusUpdate("Diese Kamera wird nicht unterstützt – bitte Lumix DC-S5 verbinden")
                } catch (t: Throwable) {
                    Log.e(TAG, "USB/PTP connection failed", t)
                    postStatusUpdate("USB-Fehler: ${t.message ?: t.javaClass.simpleName}")
                    // A partially opened PTP session must be closed before dropping the USB
                    // handle, otherwise the next app launch may inherit a stale camera session.
                    try { closeOnIoThread(forceUsbReset = false) } catch (closeError: Throwable) {
                        Log.e(TAG, "Graceful USB cleanup after connectCamera failure", closeError)
                        try { closeOnIoThread(forceUsbReset = true) } catch (_: Throwable) { }
                    }
                    postStatusUpdate("USB-Verbindung fehlgeschlagen – bitte erneut verbinden")
                }
            }
        }
    }

    /**
     * Connects camera events to the controller's recording-state and property handlers.
     * The supplied session remains the event source for the lifetime of this connection.
     */
    private fun registerCameraCallbacks(activeCamera: PanasonicCameraSession) {
        activeCamera.onDevicePropChanged = { propertyCode ->
            if (propertyCode == MOVIE_QUALITY_PROPERTY) {
                // Debounce repeated camera events; the descriptor read pauses preview safely.
                movieQualityRefreshJob?.cancel()
                movieQualityRefreshJob = scope.launch {
                    kotlinx.coroutines.delay(350L)
                    if (camera === activeCamera && isConnected) {
                        main.post { onMovieQualityChanged?.invoke() }
                    }
                }
            }
            if (ConnectionDiagnostics.detailedEventCaptureEnabled) {
                logPropertyUpdate(activeCamera, propertyCode)
            }
        }
        activeCamera.onEvent = { eventCode, parameters ->
            processCameraEvent(activeCamera, eventCode, parameters)
        }
    }

    /**
     * Some Lumix bodies do not emit DEVICE_PROP_CHANGED for Movie Quality_Mode.
     * Poll the read-only property descriptor periodically while coordinating with
     * the JPEG worker so that no two PTP transactions use the USB channel at once.
     */
    private fun startMovieQualityPolling(activeCamera: PanasonicCameraSession) {
        movieQualityPollJob?.cancel()
        movieQualityPollJob = scope.launch(Dispatchers.IO) {
            var lastValue: Int? = null
            while (camera === activeCamera && isConnected) {
                kotlinx.coroutines.delay(MOVIE_QUALITY_POLL_INTERVAL_MS)
                if (camera !== activeCamera || !isConnected) break
                val activeLoop = loop
                var current: Int? = null
                activeLoop?.pauseStreamAndAwait()
                try {
                    current = activeCamera.readPropertyDescriptor(MOVIE_QUALITY_PROPERTY, 2)?.current
                } catch (t: Throwable) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "REC-QUALITY Polling: Lesen fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}",
                    )
                } finally {
                    activeLoop?.resumePreviewAcquisition()
                }
                if (current != null) {
                    val previous = lastValue
                    lastValue = current
                    if (previous != null && previous != current && camera === activeCamera) {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "REC-QUALITY extern geändert: 0x%04X -> 0x%04X".format(previous, current),
                        )
                        main.post { if (camera === activeCamera) onMovieQualityChanged?.invoke() }
                    }
                }
            }
        }
    }

    /**
     * Creates the preview worker and binds its frame, error, and shutdown callbacks.
     * The worker publishes decoded frames directly to the monitor without a second playback queue.
     */
    private fun createPreviewWorker(activeCamera: PanasonicCameraSession): PreviewStreamWorker {
        return PreviewStreamWorker(
            camera = activeCamera,
            onFrame = { bitmap, _ ->
                lastFrameWidth = bitmap.width
                lastFrameHeight = bitmap.height
                onFrame(bitmap)
            },
            onError = { error ->
                postStatusUpdate("USB-LiveView-Fehler: ${error.message}")
            },
            onStopped = {
                if (camera != null && !manualDisconnect) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            closeOnIoThread(forceUsbReset = true)
                        } catch (error: Throwable) {
                            Log.e(TAG, "USB cleanup after LiveView stopped", error)
                        } finally {
                            postStatusUpdate("USB/PTP-Verbindung unterbrochen – Kamera erneut verbinden")
                        }
                    }
                }
            },
        )
    }

    // ------------------------------------------------------------------ Preview mode

    /** Applies the saved preview mode when available. If the saved mode is unavailable, it falls back to a supported default without restarting an active stream. */
    private fun applyPreferredPreviewMode(cam: PanasonicCameraSession) {
        try {
            val modes = cam.getSupportedPreviewModes()
            liveviewModes = modes
            val before = cam.getCurrentPreviewMode()
            activeMode = before
            ConnectionDiagnostics.appendDiagnosticEntry("Aktuelle LiveView-Einstellung: ${before?.label ?: "unbekannt"} fs=${before?.frameSize}")
            val saved = prefs.getString(KEY_SAVED_MODE, null)
            val wanted = modes.firstOrNull { "${it.width}x${it.height}" == saved }
                ?: modes.firstOrNull { it.width == DEFAULT_WIDTH && it.height == DEFAULT_HEIGHT }
                ?: return
            if (before != null && before.pixels == wanted.pixels) return
            repeat(MODE_ATTEMPTS) { attempt ->
                cam.setPreviewMode(wanted)
                val actual = try { cam.getCurrentPreviewMode() } catch (t: Throwable) { null }
                if (actual != null && actual.pixels == wanted.pixels) {
                    activeMode = actual
                    ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Modus ${actual.label} bestätigt (Versuch ${attempt + 1})")
                    return
                }
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "LiveView-Modus Versuch ${attempt + 1}/$MODE_ATTEMPTS: Kamera meldet ${actual?.label ?: "keine Antwort"}",
                )
                Thread.sleep(MODE_RETRY_MS)
            }
            activeMode = try { cam.getCurrentPreviewMode() } catch (t: Throwable) { null } ?: before
        } catch (t: Throwable) {
            ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Modus nicht änderbar: ${t.message}")
        }
    }

    /** Changes the camera preview mode while coordinating the active frame worker and confirming the mode read back from the camera. */
    fun selectPreviewMode(setting: PreviewStreamMode, onResult: (String) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult("Keine Kamera verbunden") }
            return
        }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            val text = try {
                val accepted = cam.setPreviewMode(setting)
                val actual = try { cam.getCurrentPreviewMode() } catch (t: Throwable) {
                    ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Readback fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }
                if (actual != null) activeMode = actual
                ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Modus ${setting.label} gewählt: angenommen=$accepted, Kamera meldet ${actual?.label}")
                when {
                    !accepted -> "${setting.label}: von der Kamera abgelehnt"
                    actual != null && actual.pixels != setting.pixels -> "Kamera behält ${actual.label}"
                    actual == null -> "${setting.label}: SET angenommen, Readback nicht verfügbar"
                    else -> "LiveView-Modus: ${setting.label}"
                }
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("LiveView-Modus-Wechsel fehlgeschlagen: ${t.message}")
                "Moduswechsel fehlgeschlagen: ${t.message}"
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(text) }
        }
    }

    val savedModeKey: String? get() = prefs.getString(KEY_SAVED_MODE, null)

    /** Stores the current mode as the startup default and returns its name, or null if unavailable. */
    fun saveCurrentPreviewMode(): String? {
        val mode = activeMode ?: return null
        prefs.edit().putString(KEY_SAVED_MODE, "${mode.width}x${mode.height}").apply()
        ConnectionDiagnostics.appendDiagnosticEntry("Start-Modus gespeichert: ${mode.label}")
        return "${mode.width}×${mode.height}"
    }

    /** Diagnostic test: requests the target preview mode, records the camera response and observed frame dimensions, then restores the default 640x480 mode. */
    fun testPreviewMode(target: PreviewStreamMode, onResult: (String) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult("Keine Kamera verbunden") }
            return
        }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            val summary = try {
                ConnectionDiagnostics.appendDiagnosticEntry("=== TEST LiveView ${target.label} (x=${target.frameSize}, fps=${target.fps}) ===")
                ConnectionDiagnostics.appendDiagnosticEntry("Modi laut Kamera: " + liveviewModes.joinToString { "${it.label} fs=${it.frameSize} fps=${it.fps}" })
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "Unterstützte Operationen: " +
                        (cam.deviceInfo?.operationsSupported?.joinToString(" ") { "%04X".format(it) } ?: "unbekannt"),
                )
                val before = cam.getCurrentPreviewMode()
                ConnectionDiagnostics.appendDiagnosticEntry("Vorher: Kamera meldet ${before?.label} fs=${before?.frameSize}, Bild ${lastFrameWidth}x$lastFrameHeight")
                val accepted = cam.setPreviewMode(target)
                ConnectionDiagnostics.appendDiagnosticEntry("Kamera hat Befehl angenommen: $accepted")
                activeLoop?.resumePreviewAcquisition()
                var elapsed = 0L
                var last: PreviewStreamMode? = null
                var observedWidth = lastFrameWidth
                var observedHeight = lastFrameHeight
                for (checkpoint in longArrayOf(300, 1000, 2500)) {
                    Thread.sleep(checkpoint - elapsed)
                    elapsed = checkpoint
                    activeLoop?.pauseStreamAndAwait()
                    last = try { cam.getCurrentPreviewMode() } catch (t: Throwable) {
                        ConnectionDiagnostics.appendDiagnosticEntry("Readback nach ${checkpoint} ms fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
                        null
                    }
                    observedWidth = lastFrameWidth
                    observedHeight = lastFrameHeight
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "Nach ${checkpoint} ms: Kamera meldet ${last?.label} x=${last?.frameSize} fps=${last?.fps}, " +
                            "JPEG-Bild ${observedWidth}x$observedHeight",
                    )
                    activeLoop?.resumePreviewAcquisition()
                }
                val result = "Anfrage ${target.width}×${target.height}: Kamera meldet ${last?.width}×${last?.height}, JPEG ${observedWidth}×$observedHeight"
                val restore = liveviewModes.firstOrNull { it.width == DEFAULT_WIDTH && it.height == DEFAULT_HEIGHT }
                if (restore != null) {
                    activeLoop?.pauseStreamAndAwait()
                    cam.setPreviewMode(restore)
                    activeMode = try { cam.getCurrentPreviewMode() } catch (t: Throwable) { null } ?: activeMode
                    ConnectionDiagnostics.appendDiagnosticEntry("640x480-Wiederherstellung gesendet; Readback=${activeMode?.label ?: "nicht verfügbar"}")
                    activeLoop?.resumePreviewAcquisition()
                }
                ConnectionDiagnostics.appendDiagnosticEntry("=== TEST Ende: $result ===")
                result
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("TEST fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
                "Test fehlgeschlagen: ${t.message}"
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(summary) }
        }
    }

    /**
     * Reads only the physical mode dial (0x02000082). This short, read-only request is
     * scheduled by the PTP transaction queue alongside all other camera traffic.
     */
    fun readCameraModeDial(onResult: (Int?) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(null) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val mode = try {
                cam.readRawUnsignedPropertyValue(PanasonicPropertyCode.CAMERA_MODE_MODE_POS, 2, logResult = false)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("MODE-DIAL FAST-READ ERROR: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            if (mode != null && mode != lastCameraModeDialCode) {
                lastCameraModeDialCode = mode
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "MODE-DIAL erkannt (FAST): ${PanasonicProtocolCatalog.cameraModeLabel(mode)} raw=0x%04X (%d)".format(mode, mode),
                )
            }
            main.post { if (camera === cam) onResult(mode) }
        }
    }

    /** Reads the battery percentage through the standard PTP BatteryLevel property (0x5001). */
    fun readCameraSummary(onResult: (Int?, Int?, Map<CameraSettingCategory, Int>, Int?, Int?) -> Unit) {
        val cam = camera ?: return
        scope.launch(Dispatchers.IO) {
            val started = System.nanoTime()
            val values = LinkedHashMap<CameraSettingCategory, Int>()
            var exposureMode: Int? = null
            for (kind in CameraSettingCategory.values()) {
                try {
                    val descriptor = if (kind == CameraSettingCategory.SHUTTER) {
                        cam.readRawPropertyDescriptor(kind.propCode)?.let { raw ->
                            PanasonicValueCodec.updateShutterModeFromDescriptorSize(raw.size)
                            val decoded = cam.decodePropertyDescriptor(kind.propCode, kind.valueSize, raw)
                            if (PanasonicValueCodec.shutterAngleMode) decoded?.copy(allowed = intArrayOf()) else decoded
                        }
                    } else cam.readPropertyDescriptor(kind.propCode, kind.valueSize)
                    descriptor?.let { values[kind] = it.current }
                    // The descriptor contains the available range and a cached current field.
                    // Read the live scalar separately for shutter telemetry so the InfoBar
                    // follows the camera's actual exposure value (not a stale descriptor).
                    if (kind == CameraSettingCategory.SHUTTER) {
                        val liveShutter = try {
                            cam.readRawUnsignedPropertyValue(kind.propCode, kind.valueSize)
                        } catch (t: Throwable) {
                            ConnectionDiagnostics.appendDiagnosticEntry("SHUTTER-LIVE-VALUE Lesefehler: ${t.javaClass.simpleName}: ${t.message}")
                            null
                        }
                        if (liveShutter != null) {
                            values[kind] = liveShutter
                            ConnectionDiagnostics.appendDiagnosticEntry("SHUTTER-LIVE-VALUE InfoBar=0x%08X".format(liveShutter))
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            // libgphoto2's Panasonic _get_Panasonic_ExpMode uses 0x06000011
            // as a 16-bit descriptor: 0=P, 1=A, 2=S, 3=M.
            exposureMode = try {
                cam.readPropertyDescriptor(PanasonicPropertyCode.EXPOSURE_MODE, 2)?.current
                    ?.takeIf { it in 0..3 }
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("BELICHTUNGSMODUS nicht lesbar: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            if (exposureMode != null) {
                ConnectionDiagnostics.appendDiagnosticEntry("BELICHTUNGSMODUS readback=${PanasonicProtocolCatalog.exposureMode.firstOrNull { it.first == exposureMode }?.second} raw=$exposureMode")
            }
            // 0x02000082 is the live Lumix S5 mode-dial position (16-bit).
            // Values are mapped from the complete physical dial-rotation trace.
            val cameraModeDial = try {
                cam.readRawUnsignedPropertyValue(PanasonicPropertyCode.CAMERA_MODE_MODE_POS, 2, logResult = false)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("MODE-DIAL READ-ERROR: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            if (cameraModeDial != null && cameraModeDial != lastCameraModeDialCode) {
                lastCameraModeDialCode = cameraModeDial
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "MODE-DIAL erkannt: ${PanasonicProtocolCatalog.cameraModeLabel(cameraModeDial)} raw=0x%04X (%d)".format(cameraModeDial, cameraModeDial),
                )
            }
            val battery = try { cam.readBatteryPercentage() } catch (_: Throwable) { null }
            // The S5 reports the remaining recording time itself (PollEvents 0x9414, selector
            // 0x12000012, seconds). The standard PTP storage route is not usable on the S5
            // (GetStorageInfo answers InvalidStorageID 0x2008).
            val remainingSeconds = try { cam.readRemainingRecordingSeconds() } catch (_: Throwable) { null }
            val remainingMinutes: Int? = remainingSeconds?.let { PanasonicRecordingTimeEstimator.minutesFromSeconds(it) }
            val ms = (System.nanoTime() - started) / 1_000_000
            if (ms >= 120) ConnectionDiagnostics.appendDiagnosticEntry("INFO-LEISTE: Abfrage dauerte $ms ms")
            main.post { onResult(battery, remainingMinutes, values, exposureMode, cameraModeDial) }
        }
    }

    // ------------------------------------------------------------------ Camera settings

    /** Reads the current value and supported options for each requested camera setting. */
    fun readCameraConfiguration(kinds: List<CameraSettingCategory>, onResult: (Map<CameraSettingCategory, CameraPropertyDescriptor>) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(emptyMap()) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = LinkedHashMap<CameraSettingCategory, CameraPropertyDescriptor>()
            for (kind in kinds) {
                try {
                    val descriptor = if (kind == CameraSettingCategory.SHUTTER) {
                        cam.readRawPropertyDescriptor(kind.propCode)?.let { raw ->
                            PanasonicValueCodec.updateShutterModeFromDescriptorSize(raw.size)
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "SHUTTER-MODUS erkannt: ${if (PanasonicValueCodec.shutterAngleMode) "ANGLE/ISO" else "SEC/ISO"} (Descriptor ${raw.size} Bytes)",
                            )
                            val decoded = cam.decodePropertyDescriptor(kind.propCode, kind.valueSize, raw)
                            // ANGLE/ISO is deliberately not exposed as an editable shutter control.
                            // Keep the descriptor-derived mode flag; do not interpret the unverified
                            // 0x02000031 scalar as a shutter-angle value.
                            if (PanasonicValueCodec.shutterAngleMode) decoded?.copy(allowed = intArrayOf()) else decoded
                        }
                    } else cam.readPropertyDescriptor(kind.propCode, kind.valueSize)
                    descriptor?.let { result[kind] = it }
                } catch (t: Throwable) {
                    ConnectionDiagnostics.appendDiagnosticEntry("Einstellung ${kind.label} nicht lesbar: ${t.message}")
                }
            }
            main.post { onResult(result) }
        }
    }

    /** Writes the selected camera setting and reads the resulting property descriptor back for confirmation. */
    fun writeCameraSetting(kind: CameraSettingCategory, code: Int, onResult: (Boolean, CameraPropertyDescriptor?) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(false, null) }
            return
        }
        scope.launch(Dispatchers.IO) {
            if (kind == CameraSettingCategory.SHUTTER && PanasonicValueCodec.shutterAngleMode) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SHUTTER-CONTROLLER WRITE-BLOCKED: ANGLE/ISO Descriptorformat noch nicht validiert; kein PTP-Schreibbefehl gesendet",
                )
                main.post { onResult(false, null) }
                return@launch
            }
            if (kind == CameraSettingCategory.SHUTTER) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SHUTTER-CONTROLLER WRITE-BEGIN property=0x%08X width=%d value=0x%08X mode=%s".format(
                        kind.paramCode, kind.valueSize, code,
                        if (PanasonicValueCodec.shutterAngleMode) "ANGLE" else "SEC",
                    ),
                )
            }
            val ok = try {
                cam.writePropertyValue(kind.paramCode, kind.valueSize, code)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Einstellung ${kind.label} nicht schreibbar: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            val desc = try { cam.readPropertyDescriptor(kind.propCode, kind.valueSize) } catch (t: Throwable) { null }
            if (kind == CameraSettingCategory.SHUTTER) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SHUTTER-READBACK angefordert=0x%08X aktuell=%s erlaubteWerte=%d".format(
                        code, desc?.current?.let { "0x%08X".format(it) } ?: "nicht lesbar", desc?.allowed?.size ?: 0,
                    ),
                )
            }
            ConnectionDiagnostics.appendDiagnosticEntry("Einstellung ${kind.label} code=0x%08X -> ${if (ok) "PTP-OK" else "PTP-ABGELEHNT"}".format(code))
            main.post { onResult(ok, desc) }
        }
    }

    /** Reads the camera-reported Kelvin value; does not echo the last value sent by the app. */
    fun readColorTemperature(onResult: (Int?) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(null) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val value = try { cam.readColorTemperatureValue() } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Farbtemperatur-Readback nicht lesbar: ${t.message}")
                null
            }
            ConnectionDiagnostics.appendDiagnosticEntry("Farbtemperatur-Readback: ${value?.let { "${it}K" } ?: "nicht verfügbar"}")
            main.post { onResult(value) }
        }
    }

    /** Sets the color temperature in Kelvin when the camera white-balance mode supports Kelvin input. */
    fun writeColorTemperature(kelvin: Int, onResult: (Boolean) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val ok = try {
                cam.setColorTemperatureValue(kelvin)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Farbtemperatur nicht schreibbar: ${t.message}")
                false
            }
            ConnectionDiagnostics.appendDiagnosticEntry("Farbtemperatur ${kelvin}K: ${if (ok) "OK" else "abgelehnt"}")
            main.post { onResult(ok) }
        }
    }

    /**
     * Keeps the existing camera-event diagnostics and property refresh behavior.
     * Event codes are deliberately not interpreted as REC/STOP; the dedicated
     * PollEvents status read is the sole source for the REC indicator.
     */
    private fun processCameraEvent(cam: PanasonicCameraSession, code: Int, params: IntArray) {
        val first = params.firstOrNull() ?: 0
        if (ConnectionDiagnostics.shutterEventCaptureEnabled &&
            first == PanasonicPropertyCode.SHUTTER_SPEED
        ) {
            scope.launch(Dispatchers.IO) {
                ConnectionDiagnostics.appendShutterEventLine(
                    "EVENT-DECODE code=0x%04X params=[%s]".format(
                        code,
                        params.joinToString(",") { "0x%08X".format(it) },
                    ),
                )
                val descriptor = try {
                    cam.readRawPropertyDescriptor(PanasonicPropertyCode.SHUTTER_SPEED)
                } catch (_: Throwable) {
                    null
                }
                ConnectionDiagnostics.appendShutterEventLine(
                    if (descriptor != null) {
                        "PROP-DESC 0x02000030 bytes=${descriptor.size} raw=${formatBytePreview(descriptor, descriptor.size)}"
                    } else {
                        "PROP-DESC 0x02000030 NICHT LESBAR"
                    },
                )
                val value = try {
                    cam.readRawPropertyValue(PanasonicPropertyCode.SHUTTER_SPEED)
                } catch (_: Throwable) {
                    null
                }
                ConnectionDiagnostics.appendShutterEventLine(
                    if (value != null) {
                        "PROP-VALUE 0x02000030 bytes=${value.size} raw=${formatBytePreview(value, value.size)}"
                    } else {
                        "PROP-VALUE 0x02000030 NICHT LESBAR"
                    },
                )
            }
        }

        if (ConnectionDiagnostics.detailedEventCaptureEnabled &&
            first != 0 &&
            code != EVENT_DEVICE_PROP_CHANGED &&
            (first ushr 24) in 1..0x0F
        ) {
            logPropertyUpdate(cam, first)
        }
    }

    /**
     * Polls Panasonic's read-only recording-status endpoint. The camera reports the
     * authoritative state, so no event code or MovieConfig value is interpreted as REC.
     *
     * PollEvents (0x9414) is serialized with LiveView and all other PTP traffic by
     * UsbPtpChannel's transaction queue. No preview pause or camera-control command is needed.
     */
    private fun startRecordingStatusPolling(activeCamera: PanasonicCameraSession) {
        recordingStatusPollJob?.cancel()
        recordingStatusPollJob = scope.launch(Dispatchers.IO) {
            var hasReportedSupport = false
            var consecutiveReadFailures = 0

            while (camera === activeCamera && isConnected) {
                val result = try {
                    activeCamera.readPanasonicRecordingStatus()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    null
                }

                if (camera !== activeCamera || !isConnected) break

                when {
                    result == null -> {
                        consecutiveReadFailures++
                        if (consecutiveReadFailures == 1 || consecutiveReadFailures % 10 == 0) {
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "REC-STATUS: PollEvents-Lesezugriff fehlgeschlagen (${consecutiveReadFailures}x)",
                            )
                        }
                    }

                    result.responseCode == ProtocolResultCode.OPERATION_NOT_SUPPORTED ||
                        result.responseCode == ProtocolResultCode.PARAMETER_NOT_SUPPORTED -> {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "REC-STATUS: Panasonic PollEvents 0x9414 / 0x12000013 nicht unterstützt: " +
                                ProtocolResultCode.labelForCode(result.responseCode) +
                                "; Abfrage für diese Verbindung beendet",
                        )
                        break
                    }

                    result.responseCode != ProtocolResultCode.OK -> {
                        consecutiveReadFailures++
                        if (consecutiveReadFailures == 1 || consecutiveReadFailures % 10 == 0) {
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "REC-STATUS: PollEvents-Antwort ${ProtocolResultCode.labelForCode(result.responseCode)} " +
                                    "(${consecutiveReadFailures}x)",
                            )
                        }
                    }

                    result.status == null || !PanasonicRecordingStatus.isKnown(result.status) -> {
                        consecutiveReadFailures++
                        if (consecutiveReadFailures == 1 || consecutiveReadFailures % 10 == 0) {
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "REC-STATUS: ungültige Statusantwort (Wert=${result.status?.let { "0x%04X".format(it) } ?: "nicht dekodierbar"})",
                            )
                        }
                    }

                    else -> {
                        val status = result.status ?: continue
                        consecutiveReadFailures = 0
                        if (!hasReportedSupport) {
                            hasReportedSupport = true
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "REC-STATUS: Panasonic PollEvents aktiv; erster Status=0x%04X".format(status),
                            )
                        }

                        val recording = status == PanasonicRecordingStatus.RECORDING
                        if (recording != recLastKnown) {
                            recLastKnown = recording
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "REC-STATUS: 0x%04X -> %s".format(
                                    status,
                                    if (recording) "REC" else "STOP",
                                ),
                            )
                            main.post {
                                if (camera === activeCamera) onRecordingState?.invoke(recording)
                            }
                        }

                        // Panasonic/libgphoto2 status values: 0x0002 = Playing,
                        // 0x0004 = Other playing. This is the camera's own PTP state,
                        // not an inference from LiveView frame availability.
                        val playback = PanasonicRecordingStatus.isPlayback(status)
                        if (playback != playbackLastKnown) {
                            playbackLastKnown = playback
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "PLAYBACK-STATUS: 0x%04X (%s) -> %s".format(
                                    status,
                                    PanasonicRecordingStatus.label(status),
                                    if (playback) "PLAYBACK" else "REC-MODUS",
                                ),
                            )
                            main.post {
                                if (camera === activeCamera) onPlaybackState?.invoke(playback)
                            }
                        }
                    }
                }

                kotlinx.coroutines.delay(
                    if (consecutiveReadFailures > 0) REC_STATUS_RETRY_INTERVAL_MS
                    else REC_STATUS_POLL_INTERVAL_MS,
                )
            }
        }
    }

    /** Formats the leading bytes of a property payload for diagnostic output. */
    private fun formatBytePreview(bytes: ByteArray, max: Int): String =
        bytes.take(max).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    /** Reads and records the descriptor for a property reported by a camera event. */
    private fun logPropertyUpdate(cam: PanasonicCameraSession, propCode: Int) {
        scope.launch(Dispatchers.IO) {
            val raw = try { cam.readRawPropertyDescriptor(propCode) } catch (t: Throwable) { null }
            ConnectionDiagnostics.appendDiagnosticEntry(
                if (raw != null) {
                    "EVENT-PROP 0x%08X Beschreibung (%d Bytes): %s".format(propCode, raw.size, formatBytePreview(raw, 64))
                } else {
                    "EVENT-PROP 0x%08X nicht lesbar".format(propCode)
                },
            )
        }
    }

    /** Reads the camera-advertised Quality_Mode enumeration (0x06000013). */
    fun readMovieQualityModes(onResult: (Int?, List<Int>, String) -> Unit) {
        val cam = camera
        if (cam == null) { main.post { onResult(null, emptyList(), "Keine Kamera verbunden") }; return }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            var current: Int? = null
            var allowed: List<Int> = emptyList()
            var detail = ""
            try {
                val descriptor = cam.readPropertyDescriptor(0x06000013, 2)
                if (descriptor != null) {
                    current = descriptor.current
                    allowed = descriptor.allowed.distinct().filter { it in 0..0xFFFF }
                    detail = "Quality_Mode 0x06000013: aktuell %s, %d Kameramodi".format(
                        current?.let { "0x%04X".format(it) } ?: "unbekannt", allowed.size,
                    )
                    ConnectionDiagnostics.appendDiagnosticEntry("VIDEO-PTP $detail; CODES=" + allowed.joinToString(",") { "0x%04X".format(it) })
                } else {
                    detail = "Quality_Mode-Descriptor 0x06000013 konnte nicht gelesen werden"
                }
            } catch (t: Throwable) {
                detail = "Quality_Mode lesen fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}"
                ConnectionDiagnostics.appendDiagnosticEntry(detail)
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(current, allowed, detail) }
        }
    }

    /** Applies one explicitly selected Panasonic movie-quality code via 0x9409. */
    fun writeMovieQualityMode(value: Int, onResult: (Boolean, String) -> Unit) {
        val cam = camera
        if (cam == null) { main.post { onResult(false, "Keine Kamera verbunden") }; return }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            var ok = false
            var detail = ""
            try {
                ok = cam.writeMovieQualityMode(value)
                val raw = cam.readRawMovieConfigProperty(0x06000010)
                if (raw != null && raw.size >= 0x56) {
                    val a = (raw[0x12].toInt() and 0xFF) or ((raw[0x13].toInt() and 0xFF) shl 8)
                    val b = (raw[0x54].toInt() and 0xFF) or ((raw[0x55].toInt() and 0xFF) shl 8)
                    detail = "Readback MovieConfig: 0x%04X / 0x%04X (Ziel 0x%04X)".format(a, b, value)
                    ConnectionDiagnostics.appendDiagnosticEntry("VIDEO-PTP $detail")
                    ok = ok && a == value && b == value
                } else {
                    detail = "Schreibantwort erhalten; MovieConfig-Readback nicht verfügbar"
                }
            } catch (t: Throwable) {
                detail = "Videoqualität-Schreiben fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}"
                ConnectionDiagnostics.appendDiagnosticEntry(detail)
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(ok, detail) }
        }
    }

    /** Reads the P/A/S/M choices advertised by the camera's exposure-mode descriptor. */
    fun readExposureModeOptions(onResult: (Int?, List<Int>, String) -> Unit) {
        val cam = camera
        if (cam == null) { main.post { onResult(null, emptyList(), "Keine Kamera verbunden") }; return }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            var current: Int? = null
            var options: List<Int> = emptyList()
            var detail: String
            try {
                val descriptor = cam.readPropertyDescriptor(PanasonicPropertyCode.EXPOSURE_MODE, 2)
                if (descriptor == null) {
                    detail = "Belichtungsmodus-Descriptor nicht lesbar"
                } else {
                    current = descriptor.current.takeIf { it in 0..3 }
                    // libgphoto2 defines the complete Panasonic exposure-mode enum as
                    // P=0, A=1, S=2, M=3. Some S5 descriptors omit M from the advertised
                    // value list even though the camera accepts it through 0x9409.
                    // Keep the full documented set in the picker; the write is verified
                    // by reading the current value back from the camera.
                    val advertised = descriptor.allowed.distinct().filter { it in 0..3 }
                    options = listOf(0, 1, 2, 3)
                    detail = "Belichtungsmodi: aktuell=$current, Descriptor=${advertised.joinToString(",")}, Auswahl=P/A/S/M"
                    ConnectionDiagnostics.appendDiagnosticEntry("EXPOSURE-MODE OPTIONS $detail")
                }
            } catch (t: Throwable) {
                detail = "Belichtungsmodi lesen fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}"
                ConnectionDiagnostics.appendDiagnosticEntry(detail)
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(current, options, detail) }
        }
    }

    /** Writes a P/A/S/M mode with libgphoto2's Panasonic 0x9409 transaction and verifies readback. */
    fun writeExposureMode(value: Int, onResult: (Boolean, Int?, String) -> Unit) {
        val cam = camera
        if (cam == null) { main.post { onResult(false, null, "Keine Kamera verbunden") }; return }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            var ok = false
            var readback: Int? = null
            var detail = ""
            try {
                val result = cam.writeExposureMode(value)
                ok = result.first
                detail = result.second
                readback = try {
                    cam.readPropertyDescriptor(PanasonicPropertyCode.EXPOSURE_MODE, 2)?.current?.takeIf { it in 0..3 }
                } catch (_: Throwable) { null }
            } catch (t: Throwable) {
                detail = "Belichtungsmodus schreiben fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}"
                ConnectionDiagnostics.appendDiagnosticEntry(detail)
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(ok, readback, detail) }
        }
    }

    /**
     * Captures read-only shutter-related PTP descriptors and current values for comparing
     * the camera's SEC/ISO and ANGLE/ISO operating modes. The selected mode is only a label;
     * this routine never writes camera settings.
     */
    fun inspectShutterMode(modeLabel: String, onResult: (String) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult("Keine Kamera verbunden") }
            return
        }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            val started = System.currentTimeMillis()
            var found = 0
            ConnectionDiagnostics.appendDiagnosticEntry("=== SHUTTER-MODE-DIAGNOSE Start: $modeLabel (nur Lesen) ===")
            try {
                // Include shutter, ISO/gain and adjacent Panasonic exposure properties,
                // plus camera-mode properties that may expose the selected operation mode.
                val codes = (0x02000020..0x0200003F).toList() + listOf(0x02000080, 0x02000081, 0x02000082)
                for (code in codes) {
                    // Do not make VALUE reads conditional on a successful descriptor read.
                    // Panasonic may expose a live value even when its descriptor is proprietary,
                    // malformed, or deliberately unavailable in the current camera mode.
                    val descriptor = try {
                        cam.readRawPropertyDescriptor(code)
                    } catch (t: Throwable) {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "SHUTTER-MODE DESC-ERROR 0x%08X: %s: %s".format(code, t.javaClass.simpleName, t.message),
                        )
                        null
                    }
                    if (descriptor != null) {
                        found++
                        val descHex = descriptor.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "SHUTTER-MODE DESC 0x%08X (%d Bytes): %s".format(code, descriptor.size, descHex),
                        )
                    } else {
                        ConnectionDiagnostics.appendDiagnosticEntry("SHUTTER-MODE DESC 0x%08X: NICHT VERFÜGBAR".format(code))
                    }
                    try {
                        val value = cam.readRawPropertyValue(code)
                        if (value != null) {
                            val valueHex = value.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "SHUTTER-MODE VALUE 0x%08X (%d Bytes): %s".format(code, value.size, valueHex),
                            )
                        } else {
                            ConnectionDiagnostics.appendDiagnosticEntry("SHUTTER-MODE VALUE 0x%08X: NICHT VERFÜGBAR (PTP-Status siehe PROP-DIAG)".format(code))
                        }
                    } catch (t: Throwable) {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "SHUTTER-MODE VALUE-ERROR 0x%08X: %s: %s".format(code, t.javaClass.simpleName, t.message),
                        )
                    }
                }
            } finally {
                activeLoop?.resumePreviewAcquisition()
                val seconds = (System.currentTimeMillis() - started) / 1000
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "=== SHUTTER-MODE-DIAGNOSE Ende: $modeLabel; $found Descriptoren; ${seconds}s ===",
                )
            }
            main.post { onResult("$modeLabel erfasst: $found Descriptoren plus separate Wertabfragen. Im LIVE-DIAGNOSE-Fenster Text kopieren.") }
        }
    }

    /** Reads only the current ANGLE scalar and stores it in the clean measurement report. */
    fun captureShutterAngleMeasurement(onResult: (String) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult("Keine Kamera verbunden") }
            return
        }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            try {
                val value = try { cam.readAngleMeasurementValue() } catch (t: Throwable) { null }
                ConnectionDiagnostics.appendAngleMeasurement(value, if (value == null) "PTP-Antwort ungültig oder nicht verfügbar" else null)
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            main.post { onResult(ConnectionDiagnostics.buildAngleMeasurementReport()) }
        }
    }

    private var scanCounter = 0

    /** Scans the known camera property ranges and records each available descriptor. Compare idle and recording scans to identify the recording-state property. */
    fun inspectCameraProperties(onResult: (String) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult("Keine Kamera verbunden") }
            return
        }
        scope.launch(Dispatchers.IO) {
            val number = ++scanCounter
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            var found = 0
            var failures = 0
            val started = System.currentTimeMillis()
            ConnectionDiagnostics.appendDiagnosticEntry("=== PROP-SCAN #$number Start ===")
            try {
                scanColorCubeFolder@ for (base in SCAN_BASES) {
                    for (i in 0..0xFF) {
                        val code = base + i
                        val raw = try {
                            cam.readRawPropertyDescriptor(code)
                        } catch (t: Throwable) {
                            failures++
                            if (failures >= SCAN_MAX_FAILURES) {
                                ConnectionDiagnostics.appendDiagnosticEntry("PROP-SCAN abgebrochen: zu viele Fehler (${t.javaClass.simpleName}: ${t.message})")
                                break@scanColorCubeFolder
                            }
                            null
                        }
                        if (raw != null) {
                            found++
                            ConnectionDiagnostics.appendDiagnosticEntry("PROP 0x%08X (%d Bytes): %s".format(code, raw.size, formatBytePreview(raw, 48)))
                        }
                    }
                }
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            val seconds = (System.currentTimeMillis() - started) / 1000
            ConnectionDiagnostics.appendDiagnosticEntry("=== PROP-SCAN #$number Ende: $found Eigenschaften in $seconds s ===")
            main.post { onResult("Scan #$number: $found Eigenschaften") }
        }
    }

    /** Sends a touch-position AF request while the preview worker is paused to avoid overlapping PTP transactions. */
    fun triggerTouchAutofocus(normX: Float, normY: Float, onResult: (Boolean) -> Unit = {}) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val activeLoop = loop
            activeLoop?.pauseStreamAndAwait()
            val ok = try {
                cam.runTouchAutofocus(normX, normY)
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
                false
            } finally {
                activeLoop?.resumePreviewAcquisition()
            }
            ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF bei x=${"%.3f".format(normX)} y=${"%.3f".format(normY)} -> ${if (ok) "OK" else "abgelehnt"}")
            main.post { onResult(ok) }
        }
    }

    /** Triggers the camera shutter or REC operation (PTP 0x9404); the result is delivered on the main thread. */
    fun triggerCameraShutter(onResult: (Boolean) -> Unit) {
        val cam = camera
        if (cam == null) {
            main.post { onResult(false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            val ok = try {
                cam.captureStillPhoto()
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("Auslöser/REC-Fehler: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            ConnectionDiagnostics.appendDiagnosticEntry("Auslöser/REC (0x9404) -> ${if (ok) "OK" else "abgelehnt"}")
            main.post { onResult(ok) }
        }
    }

    /** Disconnects only when Android reports removal of the USB device used by this session. */
    fun handleUsbDeviceDetached(device: UsbDevice?) {
        val activeDevice = lastUsbDevice ?: return
        if (device != null && activeDevice.deviceId == device.deviceId) {
            manualDisconnect = true
            postStatusUpdate("USB getrennt – bitte Lumix DC-S5 verbinden")
            scope.launch(Dispatchers.IO) {
                closeOnIoThread(forceUsbReset = true)
                lastUsbDevice = null
            }
        }
    }

    private class UnsupportedCameraException(manufacturer: String, model: String) :
        Exception("Nicht unterstützte Kamera: $manufacturer $model")

    /** Disconnects the camera and begins an orderly shutdown of preview and PTP resources. */
    fun disconnectCamera() {
        manualDisconnect = true
        scope.launch(Dispatchers.IO) {
            closeOnIoThread(forceUsbReset = true)
            postStatusUpdate("USB getrennt – Kamera anschließen")
        }
    }


    /** Closes the preview worker, camera session, and USB transport on the IO dispatcher. */
    private suspend fun closeOnIoThread(forceUsbReset: Boolean = false) {
        movieQualityPollJob?.cancel()
        movieQualityPollJob = null
        lastCameraModeDialCode = null
        playbackLastKnown = null
        main.post { onPlaybackState?.invoke(false) }
        recordingStatusPollJob?.cancel()
        recordingStatusPollJob = null
        movieQualityRefreshJob?.cancel()
        movieQualityRefreshJob = null
        try { loop?.stopPreviewAcquisition(join = true) } catch (_: Throwable) { }
        loop = null

        if (forceUsbReset) {
            // Important: do not send stop-preview or close-session commands after a failed transaction.
            // Those PTP commands would target the endpoint that is already blocked.
            val oldTransport = transport
            transport = null
            camera = null
            try { oldTransport?.shutdownPtpChannel() } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-RECOVERY: Schließen der alten USB-Verbindung: ${t.message}")
            }
        } else {
            ConnectionDiagnostics.appendDiagnosticEntry("USB-CLEANUP: beginne geordnetes LiveView-/PTP-Schließen")
            try { camera?.stopPreviewStream() } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-CLEANUP: LiveView-Stop fehlgeschlagen: ${t.message}")
            }
            try { camera?.closeCameraSession() } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-CLEANUP: PTP-CloseSession fehlgeschlagen: ${t.message}")
            }
            camera = null
            try { transport?.shutdownPtpChannel() } catch (_: Throwable) { }
            transport = null
            ConnectionDiagnostics.appendDiagnosticEntry("USB-CLEANUP: USB/PTP-Transport geschlossen")
        }
        connecting = false
    }

    /** Posts a connection-status message to the main UI thread. */
    private fun postStatusUpdate(value: String) { main.post { onStatus(value) } }

    /** Releases controller-owned jobs, camera handles, and USB resources. */
    fun releaseControllerResources() {
        manualDisconnect = true
        connector.releaseUsbAccess()
        val inFlightConnect = connectJob
        inFlightConnect?.cancel()
        // Use an independent scope because Activity.recreate()/onDestroy cancels lifecycleScope.
        // A graceful shutdown is important here: a hard USB close can leave the camera's
        // LiveView/PTP session active when the app is reopened with the cable still attached.
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // Let a cancelled connection attempt finish its own transport cleanup first.
                inFlightConnect?.join()
                closeOnIoThread(forceUsbReset = false)
                ConnectionDiagnostics.appendDiagnosticEntry("USB/PTP- und LiveView-Sitzung beim Activity-Ende sauber geschlossen")
            } catch (t: Throwable) {
                ConnectionDiagnostics.appendDiagnosticEntry("USB-Graceful-Cleanup fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}; erzwinge USB-Freigabe")
                Log.e(TAG, "USB graceful release", t)
                try {
                    closeOnIoThread(forceUsbReset = true)
                } catch (closeError: Throwable) {
                    ConnectionDiagnostics.appendDiagnosticEntry("USB-Hard-Cleanup fehlgeschlagen: ${closeError.message}")
                }
            }
        }
        pendingReleaseJob = cleanup
    }

    companion object {
        // Shared across Activity instances in the same process so a fast relaunch cannot
        // race the previous controller while it is releasing the camera's USB interface.
        @Volatile private var pendingReleaseJob: Job? = null
        private const val TAG = "CameraLinkController"
        private const val SCAN_MAX_FAILURES = 6
        private val SCAN_BASES = intArrayOf(0x02000000, 0x03000000, 0x03010000, 0x06000000, 0x0D000000, 0x0D800000)
        private const val EVENT_DEVICE_PROP_CHANGED = 0xC102
        private const val MOVIE_QUALITY_PROPERTY = 0x06000013
        private const val MOVIE_QUALITY_POLL_INTERVAL_MS = 2500L
        private const val REC_STATUS_POLL_INTERVAL_MS = 500L
        private const val REC_STATUS_RETRY_INTERVAL_MS = 1500L
        private const val PREFS_NAME = "monitor_setup"
        private const val KEY_SAVED_MODE = "liveview_saved_mode"
        private const val DEFAULT_WIDTH = 640
        private const val DEFAULT_HEIGHT = 480
        private const val MODE_ATTEMPTS = 3
        private const val MODE_RETRY_MS = 400L
    }
}
