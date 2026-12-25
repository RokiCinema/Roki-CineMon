
package com.rokicinemon.monitor

import android.content.Context
import android.content.ClipData
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.widget.ImageView
import android.widget.Switch
import android.widget.SeekBar
import android.graphics.drawable.GradientDrawable
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import android.widget.TextView
import android.widget.PopupWindow
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.rokicinemon.monitor.guides.FrameAspectRatio
import com.rokicinemon.monitor.guides.FrameGuideOverlay
import com.rokicinemon.monitor.rendering.ColorCubeDecoder
import com.rokicinemon.monitor.pdmovie.PdmovieBleController
import com.rokicinemon.monitor.rendering.MonitorPreviewSurface
import com.rokicinemon.monitor.scopes.ExposureAnalysisEngine
import com.rokicinemon.monitor.scopes.ScopeMonitorPanel
import com.rokicinemon.monitor.scopes.ScopePanelSize
import com.rokicinemon.monitor.scopes.ScopeRenderMode
import com.rokicinemon.monitor.ui.RecordingFrameIndicator
import com.rokicinemon.monitor.ui.MonitorActionChip
import com.rokicinemon.monitor.ui.MonitorVisualStyle
import com.rokicinemon.monitor.ui.GlassFocusWheel
import com.rokicinemon.monitor.camera.CameraLinkController
import com.rokicinemon.monitor.camera.panasonic.PanasonicProtocolCatalog
import com.rokicinemon.monitor.camera.panasonic.PanasonicRecordingTimeEstimator
import com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec
import com.rokicinemon.monitor.camera.panasonic.CameraPropertyDescriptor
import com.rokicinemon.monitor.camera.panasonic.CameraSettingCategory
import com.rokicinemon.monitor.camera.protocol.ConnectionDiagnostics
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Coordinates the monitor screen, camera controls, status overlays, and preview presentation. */
class MonitorActivity : AppCompatActivity() {

    private lateinit var glSurfaceView: MonitorPreviewSurface
    private lateinit var statusText: TextView
    private var deviceGateOverlay: LinearLayout? = null
    private var deviceGateStatus: TextView? = null
    private var deviceGateBody: TextView? = null
    private lateinit var ireLegendBar: LinearLayout
    private lateinit var hudContainer: LinearLayout
    private enum class FalseColorLegendPosition { TOP, BOTTOM, LEFT, RIGHT }

    // Legend items for IRE vs V-FalseColor
    private lateinit var leg1: TextView
    private lateinit var leg2: TextView
    private lateinit var leg3: TextView
    private lateinit var leg4: TextView
    private lateinit var leg5: TextView
    private lateinit var leg6: TextView
    private lateinit var leg7: TextView
    private lateinit var leg8: TextView
    private lateinit var leg9: TextView

    // Top Cinema Telemetry Bar & Audio Meter
    private lateinit var topTelemetryBar: LinearLayout
    private lateinit var txtTelemetryRec: TextView
    private lateinit var txtTelemetryAperture: TextView
    private lateinit var txtTelemetryShutter: TextView
    private lateinit var txtTelemetryIso: TextView
    private lateinit var txtTelemetryBattery: TextView
    private lateinit var btnCamRec: TextView
    private var camRecActive = false
    private var remainingRecordingMinutes: Int? = null
    private var pdmovieEnabled = false
    private companion object {
        // Untere Fokusgrenze des PDMOVIE-Motors.
        // Feste manuelle Untergrenze: verhindert, dass das Focus Wheel versehentlich LIDAR AF auslöst.
        const val PDMOVIE_MIN_LIMIT = 500

        // Fester oberer Positionswert für das Focus Wheel.
        const val PDMOVIE_MAX_LIMIT = 15500

    }
    private var pdmovieMinPosition = PDMOVIE_MIN_LIMIT
    private var pdmovieMaxPosition = PDMOVIE_MAX_LIMIT
    private var pdmovieFocusPanel: LinearLayout? = null
    private var pdmovieFocusSeek: SeekBar? = null
    private var pdmovieFocusValue: TextView? = null
    private var pdmovieGlassWheel: GlassFocusWheel? = null
    private var pdmovieFocusLengthChip: MonitorActionChip? = null
    private var pdmovieManualOverride = false
    private var pdmovieLidarActive = false
    private var pdmovieLidarButton: TextView? = null
    private var pdmovieAbMoveJob: Job? = null
    private var pdmovieBle: PdmovieBleController? = null
    private var pdmovieStatusLabel: TextView? = null
    private var pdmovieAutoConnectAttempted = false


    // Assist Views
    private lateinit var tallyBorderView: RecordingFrameIndicator
    private lateinit var scopeDockView: ScopeMonitorPanel
    private lateinit var framingOverlayView: FrameGuideOverlay
    // Reposition the compact histogram whenever any preview overlay/menu changes visibility.
    private var miniHistogramLayoutObserverAttached = false

    private lateinit var toolStripRow: LinearLayout
    private lateinit var categoryTabBar: LinearLayout
    private lateinit var cameraIconRail: LinearLayout
    private var cinemaSidePanel: LinearLayout? = null
    private var cinemaSideContent: LinearLayout? = null
    private var cinemaSideScroll: android.widget.ScrollView? = null
    private var cinemaSubmenuTitle: TextView? = null
    private var cinemaSubmenuKind: String? = null
    // Unified fixed-position exposure slider for ISO, aperture and shutter speed.
    private var exposureSliderPanel: LinearLayout? = null
    private var exposureSliderValue: TextView? = null
    private var exposureSlider: SeekBar? = null
    private val exposureWriteHandler = Handler(Looper.getMainLooper())
    // Auto-hide transient control panels after inactivity; the persistent Focus Wheel is deliberately excluded.
    private val controlPanelHandler = Handler(Looper.getMainLooper())
    private val controlPanelTimeoutMs = 60_000L
    private var controlPanelTouchActive = false
    private val controlPanelAutoClose = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (controlPanelTouchActive) return@Runnable
        cinemaSidePanel?.visibility = View.GONE
        autofocusSliderPanel?.visibility = View.GONE
        exposureSliderPanel?.visibility = View.GONE
        if (cinemaSubmenuKind != null && cinemaSubmenuKind != "FOCUS_WHEEL") cinemaSubmenuKind = null
    }
    private fun armControlPanelAutoClose(panel: View) {
        controlPanelHandler.removeCallbacks(controlPanelAutoClose)
        panel.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    controlPanelHandler.removeCallbacks(controlPanelAutoClose)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    controlPanelHandler.removeCallbacks(controlPanelAutoClose)
                    controlPanelHandler.postDelayed(controlPanelAutoClose, controlPanelTimeoutMs)
                }
            }
            false
        }
        controlPanelHandler.postDelayed(controlPanelAutoClose, controlPanelTimeoutMs)
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        fun isInsideVisibleControlPanel(rawX: Float, rawY: Float): Boolean {
            val candidates = listOfNotNull(cinemaSidePanel, autofocusSliderPanel, exposureSliderPanel)
            return candidates.any { panel ->
                if (panel.visibility != View.VISIBLE || panel.width <= 0 || panel.height <= 0) false
                else {
                    val location = IntArray(2)
                    panel.getLocationOnScreen(location)
                    rawX >= location[0] && rawX <= location[0] + panel.width &&
                        rawY >= location[1] && rawY <= location[1] + panel.height
                }
            }
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                controlPanelTouchActive = isInsideVisibleControlPanel(event.rawX, event.rawY)
                if (controlPanelTouchActive) controlPanelHandler.removeCallbacks(controlPanelAutoClose)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> {
                if (controlPanelTouchActive) controlPanelHandler.removeCallbacks(controlPanelAutoClose)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (controlPanelTouchActive) {
                    controlPanelTouchActive = false
                    controlPanelHandler.removeCallbacks(controlPanelAutoClose)
                    controlPanelHandler.postDelayed(controlPanelAutoClose, controlPanelTimeoutMs)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private var pendingExposureWrite: Runnable? = null
    private var exposureSliderKind: CameraSettingCategory? = null
    private var exposureSliderOptions: List<Pair<Int, String>> = emptyList()
    // AUTOFOCUS reuses the same fixed bottom slider visual language as ISO/IRIS/SHUTTER.
    private var autofocusSliderPanel: LinearLayout? = null
    private var autofocusSliderValue: TextView? = null
    private var autofocusSlider: SeekBar? = null
    private var autofocusSliderKind: String? = null
    private val hudTabTexts = ArrayList<TextView>()
    private val hudTabLines = ArrayList<View>()
    private val hudCategories = ArrayList<List<MonitorActionChip>>()
    private var activeHudCategory = -1

    private lateinit var chipRecButton: MonitorActionChip
    private lateinit var chipRecFrame: MonitorActionChip
    private lateinit var chipKelvin: MonitorActionChip
    private lateinit var chipMovieQuality: MonitorActionChip
    private lateinit var chipGlSharpness: MonitorActionChip
    private lateinit var chipLutMenu: MonitorActionChip
    private lateinit var chipScope: MonitorActionChip
    private lateinit var chipPeak: MonitorActionChip
    private lateinit var chipZebraMenu: MonitorActionChip
    private lateinit var chipVFalseColorMenu: MonitorActionChip
    private var lastDisplayedKelvinChipValue: String = "-"
    private val setupChips = ArrayList<MonitorActionChip>()
    private val autofocusChips = ArrayList<MonitorActionChip>()
    private var pdmovieSpeedChip: MonitorActionChip? = null
    private lateinit var chipLanguage: MonitorActionChip
    private val setupPrefs by lazy { getSharedPreferences("monitor_setup", Context.MODE_PRIVATE) }

    // Top camera status bar.
    private lateinit var infoBar: LinearLayout
    private lateinit var infoBattery: TextView
    private lateinit var infoCameraMode: TextView
    private var lastCameraDialCode: Int? = null
    @Volatile private var currentCameraModeDialCode: Int? = null
    private var modeDialPollInFlight = false
    private var photoModeOverlay: View? = null
    private var photoModeRoot: FrameLayout? = null
    private val photoModeOriginalVisibility = LinkedHashMap<View, Int>()
    private var photoModeScreenVisible = false
    @Volatile private var playbackModeActive = false
    private lateinit var infoIso: TextView
    private lateinit var infoIris: TextView
    private lateinit var infoShutter: TextView
    private lateinit var infoWb: TextView
    private lateinit var infoKelvin: TextView
    private lateinit var infoProfile: TextView
    private lateinit var infoMovieQuality: TextView
    private var selectedMovieQualityCode: Int? = null
    @Volatile private var currentExposureModeCode: Int? = null
    /** Last confirmed electronic-aperture availability, independent of exposure-mode automation. */
    private var cameraApertureAvailable: Boolean = false
    /** Last real lens aperture readback; AUTO modes display the camera-controlled state instead. */
    private var cameraApertureValueText: String = "--"
    // Temporary browsing preference only. The actual active type is always re-derived
    // from the camera's current Movie Quality enum whenever the submenu is opened.
    private var movieQualityBrowseAllIntra: Boolean? = null
    private var movieQualityFormatFilter: String = "ALL"
    // Preserve the currently browsed bit-depth view when live-view crop detection refreshes labels.
    private var movieQualityShow8Bit: Boolean? = null
    private lateinit var infoRec: TextView
    @Volatile private var infoPollEnabled = true
    private var hudControlsVisible = true
    @Volatile private var liveviewActive = false
    private val cameraChips = LinkedHashMap<CameraSettingCategory, MonitorActionChip>()
    private val cameraDescs = HashMap<CameraSettingCategory, CameraPropertyDescriptor>()

    private lateinit var usbController: CameraLinkController
    private var lastUsbPresentedAtMs = 0L
    @Volatile private var lastFrameGuideCameraAspect = -1f
    // CinemaScope is detected from the live camera image itself, independently of
    // the framing overlay/menu. The S5 normal 5.9K/C4K previews are well below this
    // threshold; the unlocked wide crop is above it.
    @Volatile private var liveViewCinemaScopeDetected: Boolean? = null
    @Volatile private var cinemaScopeDetectedThisSession = false
    // One-time calibration probes the two shared quality codes and persists their
    // actual LiveView crop classification. During a probe, decoded frames are sampled
    // even when the visible framing overlay is disabled.
    @Volatile private var cinemaScopeScanInProgress = false
    @Volatile private var cinemaScopeScanAwaitingFrame = false
    @Volatile private var cinemaScopeScanObservedAspect: Float? = null
    // Camera mode descriptors are fetched once after USB connect (and refreshed only
    // when the camera reports a Movie Quality change), not on every submenu opening.
    @Volatile private var cachedMovieQualityCurrent: Int? = null
    @Volatile private var cachedMovieQualityCodes: List<Int> = emptyList()
    @Volatile private var movieQualityModesLoaded = false

    // Scopes pipeline & state
    private val scopePipeline = ExposureAnalysisEngine()
    private val isComputingScope = AtomicBoolean(false)
    private val statusHandler = Handler(Looper.getMainLooper())
    private val hideStatusRunnable = Runnable {
        if (!isFinishing && !isDestroyed) statusText.visibility = View.GONE
    }
    // A dedicated background worker writes queued entries in batches so storage delays do not stall live preview.
    @Volatile private var lastUsbScopeComputeMs = 0L
    private var peakingColorIndex = -1
    private var scopeTypeIndex = 0
    private var scopeSizeIndex = 0

    // Stream & Frame State

    // Select the LUT folder once. Persist the Storage Access Framework grant so
    // Android does not ask for folder access again on every browser opening.
    private val debugLogExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            try {
                val report = ConnectionDiagnostics.buildExportReport()
                val output = contentResolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("Datei konnte nicht geöffnet werden")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
                showInfoMessage(resolveLocalizedText("Log exported", "Log exportiert"))
            } catch (e: Exception) {
                Log.e("LUMIX", "DEBUG-Log konnte nicht exportiert werden: ${e.message}", e)
                showInfoMessage(resolveLocalizedText("Log export failed", "Log-Export fehlgeschlagen"))
            }
        }
    }

    private val lutFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            try {
                val readWriteFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                try {
                    contentResolver.takePersistableUriPermission(treeUri, readWriteFlags)
                } catch (_: SecurityException) {
                    // Some document providers grant read-only access.
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                getSharedPreferences("lut_preferences", Context.MODE_PRIVATE)
                    .edit()
                    .putString("lut_folder_tree_uri", treeUri.toString())
                    .apply()
                showAvailableColorCubes(treeUri)
            } catch (e: Exception) {
                Log.e("LUMIX", "Cannot persist/access LUT folder: ${e.message}", e)
                showInfoMessage("Ordnerzugriff konnte nicht gespeichert werden. Bitte Ordner erneut freigeben.")
            }
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /** Initializes the monitor screen, restores its state, and creates the required UI components. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)
        initializeDeviceGateScreen()
        initializePhotoModeScreen()
        ConnectionDiagnostics.initializeJournal(java.io.File(filesDir, "usb-diagnose.log"))
        ConnectionDiagnostics.appendDiagnosticEntry("Diagnose gestartet; App-Modus: direkte USB/PTP-Verbindung")
        statusText = findViewById(R.id.statusText)

        glSurfaceView = findViewById(R.id.glSurfaceView)
        glSurfaceView.touchAfEnabled = setupPrefs.getBoolean("touch_af_enabled", false)
        glSurfaceView.onTouchAfListener = { rawX, rawY, normX, normY ->
            showTouchAfMarker(rawX, rawY)
            usbController.triggerTouchAutofocus(normX, normY) { ok ->
                if (!ok) ConnectionDiagnostics.appendDiagnosticEntry("Touch-AF: Kamera hat den Fokusauftrag nicht bestätigt")
            }
        }
        // The False-Color legend is anchored to the real preview bounds, not the full screen.
        glSurfaceView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                glSurfaceView.post {
                    if (::ireLegendBar.isInitialized) updateIreLegend()
                }
            }
        }
        ireLegendBar = findViewById(R.id.ireLegendBar)
        hudContainer = findViewById(R.id.hudContainer)
        // Recompute all screen-relative overlays whenever the usable landscape viewport changes.
        // This covers different phone sizes, split-window/inset changes and display reconfiguration.
        (hudContainer.parent as? FrameLayout)?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                hudContainer.post {
                    applyToolRibbonViewport()
                    applyPreviewViewport()
                    if (::scopeDockView.isInitialized && scopeDockView.compactHistogram) {
                        scopeDockView.post { positionMiniHistogramInsidePreview() }
                    }
                    if (::scopeDockView.isInitialized && !scopeDockView.compactHistogram) {
                        applyScopeDimensions(scopeDockView.scopeSize)
                        clampScopeToPreview()
                    }
                    positionFocusPanelAboveRec()
                }
            }
        }
        (ireLegendBar.parent as? FrameLayout)?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                updateIreLegend()
            }
        }
        leg1 = findViewById(R.id.leg1)
        leg2 = findViewById(R.id.leg2)
        leg3 = findViewById(R.id.leg3)
        leg4 = findViewById(R.id.leg4)
        leg5 = findViewById(R.id.leg5)
        leg6 = findViewById(R.id.leg6)
        leg7 = findViewById(R.id.leg7)
        leg8 = findViewById(R.id.leg8)
        leg9 = findViewById(R.id.leg9)

        topTelemetryBar = findViewById(R.id.topTelemetryBar)
        topTelemetryBar.visibility = View.GONE
        txtTelemetryRec = findViewById(R.id.txtTelemetryRec)
        txtTelemetryAperture = findViewById(R.id.txtTelemetryAperture)
        txtTelemetryShutter = findViewById(R.id.txtTelemetryShutter)
        txtTelemetryIso = findViewById(R.id.txtTelemetryIso)
        txtTelemetryBattery = findViewById(R.id.txtTelemetryBattery)

        tallyBorderView = findViewById(R.id.tallyBorderView)
        scopeDockView = findViewById(R.id.scopeDockView)
        scopeDockView.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (l != oldL || t != oldT || r != oldR || b != oldB) {
                ireLegendBar.post { if (::ireLegendBar.isInitialized) updateIreLegend() }
            }
        }
        scopeDockView.pipeline = scopePipeline
        scopeDockView.onPositionChanged = {
            // The Scope's legal work area is the actual LiveView rectangle, not
            // the full activity/root. Clamp size first, then position in root coordinates.
            val parent = scopeDockView.parent as? View
            if (parent != null && glSurfaceView.width > 0 && glSurfaceView.height > 0) {
                val maxWidth = glSurfaceView.width.coerceAtLeast(1)
                val maxHeight = glSurfaceView.height.coerceAtLeast(1)
                val boundedWidth = scopeDockView.width.coerceAtMost(maxWidth)
                val boundedHeight = scopeDockView.height.coerceAtMost(maxHeight)
                if (boundedWidth != scopeDockView.width || boundedHeight != scopeDockView.height) {
                    scopeDockView.layoutParams = scopeDockView.layoutParams.apply {
                        width = boundedWidth
                        height = boundedHeight
                    }
                }
                val minX = glSurfaceView.x
                val minY = glSurfaceView.y
                val maxX = (minX + glSurfaceView.width - boundedWidth).coerceAtLeast(minX)
                val maxY = (minY + glSurfaceView.height - boundedHeight).coerceAtLeast(minY)
                scopeDockView.x = scopeDockView.x.coerceIn(minX, maxX)
                scopeDockView.y = scopeDockView.y.coerceIn(minY, maxY)
            }
            saveAssistSettings()
        }
        framingOverlayView = findViewById(R.id.framingOverlayView)
        framingOverlayView.anamorphicRatio = glSurfaceView.renderer.anamorphicRatio
        toolStripRow = findViewById(R.id.toolStripRow)
        categoryTabBar = findViewById(R.id.categoryTabBar)
        categoryTabBar.visibility = View.GONE
        findViewById<View>(R.id.activeToolStripFrame).visibility = View.VISIBLE
        hudContainer.visibility = View.VISIBLE
        cameraIconRail = findViewById(R.id.cameraIconRail)
        cameraIconRail.translationY = toPixelUnits(16).toFloat()
        buildCameraIconRail()
        cameraIconRail.elevation = toPixelUnits(48).toFloat()
        cameraIconRail.bringToFront()
        // Consume taps on empty navigation-bar space so they never fall through to LiveView.
        hudContainer.isClickable = true
        hudContainer.isFocusable = true
        hudContainer.setOnClickListener { /* consume unused HUD background; never hide the HUD */ }
        categoryTabBar.isClickable = true
        categoryTabBar.isFocusable = true
        categoryTabBar.setOnClickListener { /* intentional no-op: only actual tabs navigate */ }
        configureToolRibbonCarousel()

        usbController = CameraLinkController(
            context = this,
            scope = lifecycleScope,
            onStatus = {
                updateConnectionLabelImmediately(it)
                updateDeviceGateForConnectionStatus(it)
                if ((it.contains("USB getrennt") || it.contains("USB-Zugriff wurde nicht erlaubt")) && ::infoCameraMode.isInitialized) {
                    infoCameraMode.text = "--"
                }
                if (it.contains("USB verbunden – LiveView aktiv")) {
                    // A fresh USB session starts a fresh crop-detection/list-cache cycle.
                    liveViewCinemaScopeDetected = null
                    cinemaScopeDetectedThisSession = false
                    cinemaScopeScanInProgress = false
                    cinemaScopeScanAwaitingFrame = false
                    cinemaScopeScanObservedAspect = null
                    lastFrameGuideCameraAspect = -1f
                    cachedMovieQualityCurrent = null
                    cachedMovieQualityCodes = emptyList()
                    movieQualityModesLoaded = false
                    // Read the camera's actual WB mode immediately after the USB/PTP
                    // session is ready. This initializes Kelvin availability and the
                    // reported Kelvin value without requiring the user to change WB.
                    window.decorView.postDelayed({
                        reloadCameraControls()
                        refreshVideoQualityOnConnect()
                        if (glSurfaceView.renderer.vFalseColorEnabled) selectCameraVLogProfile()
                    }, 350L)
                }
            },
            onFrame = { bitmap -> displayDecodedPreview(bitmap) },
        )
        usbController.onRecordingState = { recording -> handleCameraRecordingUpdate(recording) }
        usbController.onPlaybackState = { playback -> handleCameraPlaybackUpdate(playback) }
        usbController.onMovieQualityChanged = { refreshVideoQualityOnConnect() }

        btnCamRec = findViewById(R.id.btnCamRec)
        btnCamRec.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (l != oldL || t != oldT || r != oldR || b != oldB) {
                ireLegendBar.post { if (::ireLegendBar.isInitialized) updateIreLegend() }
            }
        }
        applyRecButtonAppearance(recording = false)
        btnCamRec.setOnClickListener { handleRecordButton() }
        // Manual mode always uses the fixed safety boundary. LIDAR AF temporarily overrides it to zero.
        pdmovieMinPosition = PDMOVIE_MIN_LIMIT
        // Remove preferences belonging to the retired experimental image-AF/ROI system.
        setupPrefs.edit()
            .remove("pdmovie_tracking_enabled")
            .remove("pdmovie_tracking_interval_ms")
            .remove("pdmovie_af_settle_ms")
            .putInt("pdmovie_min_position", PDMOVIE_MIN_LIMIT)
            .apply()
        pdmovieMaxPosition = PDMOVIE_MAX_LIMIT
        setupPrefs.edit().putInt("pdmovie_max_position", PDMOVIE_MAX_LIMIT).apply()
        pdmovieEnabled = setupPrefs.getBoolean("pdmovie_enabled", false)
        pdmovieBle = PdmovieBleController(this, { message -> runOnUiThread {
            pdmovieStatusLabel?.text = message
            // Connection callbacks also arrive for intermediate GATT states. Refresh the
            // floating wheel after every state update so it appears immediately on READY.
            updatePdmovieFocusPanel()
            when {
                message == "REMOTE AIR nicht gefunden" -> {
                    pdmovieEnabled = false
                    setupPrefs.edit().putBoolean("pdmovie_enabled", false).apply()
                    pdmovieAutoConnectAttempted = false
                    pdmovieBle?.disconnect()
                    updatePdmovieFocusPanel()
                    showInfoMessage("REMOTE AIR nicht gefunden")
                }
                message.startsWith("Verbindungsfehler") ||
                    message.startsWith("Verbindung fehlgeschlagen") ||
                    message == "Bluetooth-Verbindung konnte nicht gestartet werden" ||
                    message.startsWith("GATT-") -> {
                    pdmovieEnabled = false
                    setupPrefs.edit().putBoolean("pdmovie_enabled", false).apply()
                    pdmovieAutoConnectAttempted = false
                    updatePdmovieFocusPanel()
                }
            }
            if (activeHudCategory == 4) rebuildAutofocusControls()
            if (cinemaSubmenuKind == "PDMOVIE") showCinemaSubmenu("PDMOVIE")
        } }, { device, name, rssi ->
            runOnUiThread {
                if (name.contains("REMOTE AIR", true) && !pdmovieAutoConnectAttempted && pdmovieBle?.isConnected != true) {
                    // Prefer automatic connection to the named motor; manual selection remains available.
                    pdmovieAutoConnectAttempted = true
                    pdmovieBle?.connect(device, name)
                }
            }
        })
        pdmovieBle?.setPositionUpdateSpeed(setupPrefs.getInt("pdmovie_focus_speed", 5).coerceIn(1, 15))
        updatePdmoviePositionRange()
        buildPdmovieFocusPanel()
        if (pdmovieEnabled) {
            window.decorView.postDelayed({
                if (!isFinishing && pdmovieEnabled && pdmovieBle?.isConnected != true) {
                    requestPdmoviePermissionsAndScan(autoOnly = true)
                }
            }, 700L)
        }

        applyImmersiveDisplay()
        bindTouchGestures()
        composeMonitorInterface()
        restoreSavedColorCube()
        restoreScopePlacement()
        composeCameraStatusBar()
        infoPollEnabled = true
        infoBar.visibility = View.VISIBLE
        startCameraStatusUpdates()
        statusText.setOnClickListener { beginUsbCameraSearch() }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            usbAttachReceiver,
            android.content.IntentFilter().apply {
                addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        deviceGateOverlay?.bringToFront()
        window.decorView.postDelayed({
            if (::usbController.isInitialized && !isFinishing) beginUsbCameraSearch()
        }, 1_200L)
    }

    /** Restores foreground resources and resumes camera discovery when the screen becomes active. */
    override fun onResume() {
        super.onResume()
        glSurfaceView.onResume()
        if (::usbController.isInitialized && !usbController.isBusy && !usbController.isConnected) {
            window.decorView.postDelayed({
                if (::usbController.isInitialized && !isFinishing &&
                    !usbController.isBusy && !usbController.isConnected) beginUsbCameraSearch()
            }, 1_500L)
        }
    }

    /** Handles a new Android intent delivered to the existing monitor activity. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        beginUsbCameraSearch()
    }

    /** Pauses foreground work and prepares the screen for background operation. */
    override fun onPause() {
        if (::scopeDockView.isInitialized) saveAssistSettings()
        super.onPause()
        glSurfaceView.onPause()
    }

    /** Updates immersive system-bar visibility when window focus changes. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveDisplay()
    }

    /** Releases activity-owned callbacks, workers, and view resources. */
    override fun onDestroy() {
        controlPanelHandler.removeCallbacks(controlPanelAutoClose)
        super.onDestroy()

        try { pdmovieBle?.disconnect() } catch (_: Exception) {}
        try { usbController.releaseControllerResources() } catch (_: Exception) {}
        try { unregisterReceiver(usbAttachReceiver) } catch (_: Exception) {}

    }

    // -------------------------------------------------------------------------
    // UI & Touch Gestures
    // -------------------------------------------------------------------------

    /** Applies the monitor screen immersive layout and hides system bars. */
    private fun applyImmersiveDisplay() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveToWindow(window)
    }

    /** Applies immersive mode to an individual window, including dialog windows. */
    private fun applyImmersiveToWindow(targetWindow: Window) {
        WindowCompat.setDecorFitsSystemWindows(targetWindow, false)
        targetWindow.decorView.setOnApplyWindowInsetsListener { view, insets ->
            // Do not let a dialog re-introduce system-bar fitting after it is shown.
            view.setPadding(0, 0, 0, 0)
            insets
        }
        WindowInsetsControllerCompat(targetWindow, targetWindow.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        targetWindow.decorView.requestApplyInsets()
    }

    /** Shows a brief, purely visual indication of the selected LiveView touch point. */
    private fun showTouchAfMarker(rawX: Float, rawY: Float) {
        val root = glSurfaceView.parent as? FrameLayout ?: return
        val markerSize = toPixelUnits(42)
        val marker = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(toPixelUnits(2), 0xFFFFC857.toInt())
            }
            elevation = toPixelUnits(12).toFloat()
            isClickable = false
        }
        val left = glSurfaceView.left + rawX.toInt() - markerSize / 2
        val top = glSurfaceView.top + rawY.toInt() - markerSize / 2
        root.addView(marker, FrameLayout.LayoutParams(markerSize, markerSize).apply {
            this.leftMargin = left
            this.topMargin = top
        })
        marker.postDelayed({ (marker.parent as? FrameLayout)?.removeView(marker) }, 650L)
    }

    /** Connects the supported touch gestures to the monitor interface. */
    private fun bindTouchGestures() {
        // Single tap toggles the lower controls and the upper camera info bar together.
        glSurfaceView.onSingleTapListener = {
                autofocusSliderPanel?.visibility = View.GONE
                autofocusSliderKind = null
                hudControlsVisible = !hudControlsVisible
                // A tap on the preview closes any open submenu. Only the panel position is persistent.
                if (!hudControlsVisible) {
                    cinemaSubmenuKind = null
                    cinemaSideContent?.removeAllViews()
                    cinemaSidePanel?.visibility = View.GONE
                    exposureSliderPanel?.visibility = View.GONE
                }
                val visibility = if (hudControlsVisible) View.VISIBLE else View.GONE
                hudContainer.visibility = visibility
                // The icon-only camera rail belongs to the menu layer and follows
                // the same LiveView single-tap toggle. The top INFO row is independent.
                if (::cameraIconRail.isInitialized) {
                    cameraIconRail.visibility = visibility
                }
                infoBar.visibility = View.VISIBLE
                topTelemetryBar.visibility = View.GONE
                // Reflow the floating controls for the selected display mode. In LiveView,
                // the histogram and REC move to the bottom corners and the PDMOVIE wheel
                // uses the newly freed vertical space. Returning restores the menu-row layout.
                glSurfaceView.post {
                    // Changing HUD visibility must never change the normal Scope's
                    // layer: it belongs above the camera preview and below HUD controls.
                    applyLiveViewControlLayout()
                    applyPreviewViewport()
                }
                // V-FalseColor legend remains visible while its analysis is active, even with HUD hidden.
                ireLegendBar.visibility = if (glSurfaceView.renderer.vFalseColorEnabled) View.VISIBLE else View.GONE
            }
        }



    /** Handles a user request to start or stop camera recording. */
    private fun handleRecordButton() {
        if (!usbController.isConnected) {
            showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            return
        }
        btnCamRec.isEnabled = false
        val target = !camRecActive
        usbController.setVideoRecording(target) { ok ->
            btnCamRec.isEnabled = true
            if (ok) {
                renderRecordingIndicators(target)
            } else {
                showInfoMessage("Kamera hat den Video-REC-Befehl nicht angenommen")
            }
        }
    }


    // -------------------------------------------------------------------------
    // Category Tabs (Clean cinema-monitor toolset Navigation)
    // -------------------------------------------------------------------------

    /** Recursively collect only .cube files from the folder selected with the system folder picker. */
    private fun showAvailableColorCubes(treeUri: Uri) {
        val files = mutableListOf<Pair<String, Uri>>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)

        /** Scans the selected folder for supported 3D color-cube files. */
        fun scanColorCubeFolder(parentDocumentId: String, prefix: String, visited: MutableSet<String>) {
            if (!visited.add(parentDocumentId)) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(idColumn)
                    val name = cursor.getString(nameColumn) ?: continue
                    val mime = cursor.getString(mimeColumn)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        scanColorCubeFolder(documentId, "$prefix$name/", visited)
                    } else if (name.endsWith(".cube", ignoreCase = true)) {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                        files.add("$prefix$name" to fileUri)
                    }
                }
            }
        }

        try {
            scanColorCubeFolder(rootId, "", mutableSetOf())
            if (files.isEmpty()) {
                showInfoMessage("Keine .cube-Dateien in diesem Ordner gefunden")
                return
            }
            val labels = files.map { it.first }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(".cube-LUT auswählen")
                .setItems(labels) { _, which -> loadExternalColorCube(files[which].second) }
                .setNegativeButton(resolveLocalizedText("CANCEL", "ABBRECHEN"), null)
                .show()
        } catch (e: Exception) {
            Log.e("LUMIX", "Error listing LUT files: ${e.message}", e)
            showInfoMessage("Fehler beim Lesen des Ordners")
        }
    }

    /** Reapplies the last user-selected LUT when its persisted document permission is still valid. */
    private fun restoreSavedColorCube() {
        val uriString = getSharedPreferences("lut_preferences", Context.MODE_PRIVATE)
            .getString("last_custom_lut_uri", null) ?: return
        try {
            val shouldEnable = setupPrefs.getBoolean("cinema_lut_enabled", true)
            loadExternalColorCube(Uri.parse(uriString), showToast = false)
            glSurfaceView.renderer.lutEnabled = shouldEnable
            saveCinemaSettings()
            updateRenderModeForZebras()
        } catch (t: Throwable) {
            Log.w("LUMIX", "Could not restore the previously selected LUT", t)
        }
    }

    /** Loads a user-selected 3D color cube and applies it to the preview renderer. */
    private fun loadExternalColorCube(uri: Uri, showToast: Boolean = true) {
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                val customLut = ColorCubeDecoder.decodeInput(stream)
                glSurfaceView.renderer.setActiveColorCube(customLut)
                // Keep the exact selected document URI across toggles and app restarts.
                getSharedPreferences("lut_preferences", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_custom_lut_uri", uri.toString())
                    .apply()
                glSurfaceView.renderer.lutEnabled = true
                saveCinemaSettings()
                updateRenderModeForZebras()
                glSurfaceView.requestRender()
                if (cinemaSubmenuKind == "LUT" && activeHudCategory == 0) showCinemaSubmenu("LUT")
                if (showToast) showInfoMessage("Eigene LUT aktiviert")
            } ?: throw IllegalStateException("Datei konnte nicht geöffnet werden")
        } catch (e: Exception) {
            Log.e("LUMIX", "Error reading LUT: ${e.message}", e)
            showInfoMessage("LUT konnte nicht geladen werden: ${e.message}")
        }
    }

    /** Opens the system folder picker for custom 3D color-cube files. */
    private fun openColorCubeBrowser() {
        val prefs = getSharedPreferences("lut_preferences", Context.MODE_PRIVATE)
        val folderString = prefs.getString("lut_folder_tree_uri", null)
        if (folderString.isNullOrBlank()) {
            lutFolderPicker.launch(null)
            return
        }
        val treeUri = Uri.parse(folderString)
        try {
            // A saved SAF tree grant should make this work without another permission prompt.
            contentResolver.query(
                DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                ),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            )?.use { }
            showAvailableColorCubes(treeUri)
        } catch (e: Exception) {
            Log.w("LUMIX", "Saved LUT folder permission expired; requesting it again", e)
            prefs.edit().remove("lut_folder_tree_uri").apply()
            lutFolderPicker.launch(null)
        }
    }

    // -------------------------------------------------------------------------
    // HUD Tool Controls
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // HUD tool ribbon and category tabs.
    // -------------------------------------------------------------------------

    /** Converts density-independent dimensions into physical screen pixels. */
    private fun toPixelUnits(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** Returns the localized text for the active application language. */
    private fun resolveLocalizedText(en: String, de: String): String =
        if (setupPrefs.getString("language", "en") == "de") de else en

    /** Creates a monitor control chip with the requested label and initial state. */
    private fun createControlChip(caption: String, value: String = "OFF"): MonitorActionChip =
        MonitorActionChip(this).apply {
            val german = setupPrefs.getString("language", "en") == "de"
            val translated = if (!german) caption else when (caption) {
                "PEAKING" -> "PEAKING"
                "GL-SHARPNESS" -> "GL-SCHÄRFE"
                "REC-QUALITY" -> "AUFNAHMEQUALITÄT"
                "FRAME" -> "RAHMEN"
                "GRID" -> "RASTER"
                "FLIP" -> "SPIEGELN"
                "KELVIN" -> "KELVIN"
                "SCOPE" -> "SCOPE"
                "LUT" -> "LUT"
                "DESQUEEZE" -> "ENTZERRUNG"
                "REC BUTTON" -> "REC-TASTE"
                "REC FRAME" -> "REC-RAHMEN"
                "LANGUAGE" -> "SPRACHE"
                "SAVE ASSIST" -> "SPEICHERN"
                "START MODE" -> "STARTMODUS"
                "LIVEVIEW" -> "LIVEVIEW"
                "FRAMING" -> "BILDAUFBAU"
                "CAMERA" -> "KAMERA"
                "DEBUG" -> "DIAGNOSE"
                else -> caption
            }
            updateCaption(translated)
            updateDisplayedValue(value, false)
        }

    /** Builds the monitor HUD, category navigation, and preview controls. */
    private fun composeMonitorInterface() {
        val renderer = glSurfaceView.renderer

        // ---------------------------------------------------------------- CINEMA
        // Restore Cinema image-tool state before building its menu.
        renderer.lutEnabled = setupPrefs.getBoolean("cinema_lut_enabled", renderer.lutEnabled)
        renderer.splitWipeEnabled = setupPrefs.getBoolean("cinema_split_enabled", renderer.splitWipeEnabled)
        // Migrate the previous V-FalseColor selection to the dedicated setting.
        renderer.vFalseColorEnabled = setupPrefs.getInt("cinema_false_color_profile", 0) == 5 ||
            setupPrefs.getBoolean("cinema_v_false_color_enabled", false)
        renderer.zebra1Enabled = setupPrefs.getBoolean("cinema_zebra_enabled", false)
        renderer.zebra1Threshold = setupPrefs.getFloat("cinema_zebra_threshold", 95f).coerceIn(70f, 100f)
        renderer.glSharpnessEnabled = setupPrefs.getBoolean("cinema_gl_sharpness_enabled", true)
        renderer.unsharpMaskAmount = setupPrefs.getInt("cinema_gl_unsharp_amount", 70).coerceIn(0, 100) / 100f
        renderer.adaptiveSharpnessAmount = setupPrefs.getInt("cinema_gl_adaptive_amount", 60).coerceIn(0, 100) / 100f

        val peakingColors = arrayOf(
            floatArrayOf(0.0f, 1.0f, 0.0f), // Green
            floatArrayOf(1.0f, 0.0f, 0.0f), // Red
            floatArrayOf(0.0f, 0.5f, 1.0f), // Blue
            floatArrayOf(1.0f, 1.0f, 1.0f), // White
        )
        // Migrate legacy palette indices (red, green, blue, yellow, white) to the new four-color order.
        val savedPeakingColor = setupPrefs.getInt("assist_peaking_color", -1)
        peakingColorIndex = if (setupPrefs.getBoolean("assist_peaking_palette_v2", false)) {
            savedPeakingColor.coerceIn(-1, 3)
        } else {
            when (savedPeakingColor) { 0 -> 1; 1 -> 0; 2 -> 2; 3, 4 -> 3; else -> -1 }
        }
        renderer.peakingEnabled = setupPrefs.getBoolean("assist_peaking_enabled", peakingColorIndex >= 0)
        if (peakingColorIndex >= 0) renderer.peakingColor = peakingColors[peakingColorIndex]
        setupPrefs.edit().putBoolean("assist_peaking_palette_v2", true).putInt("assist_peaking_color", peakingColorIndex).apply()
        chipPeak = createControlChip("PEAKING", if (renderer.peakingEnabled) "ON" else "OFF")
        chipPeak.updateDisplayedValue(if (renderer.peakingEnabled) "ON" else "OFF", renderer.peakingEnabled)
        chipPeak.setOnClickListener { showCinemaSubmenu("PEAKING") }

        renderer.peakingStrength = setupPrefs.getInt("assist_peaking_strength", 70).coerceIn(0, 100) / 100f

        val scopeTypes = arrayOf(ScopeRenderMode.OFF, ScopeRenderMode.WAVEFORM, ScopeRenderMode.RGB_PARADE, ScopeRenderMode.VECTORSCOPE, ScopeRenderMode.HISTOGRAM)
        scopeTypeIndex = setupPrefs.getInt("assist_scope_type", 0).coerceIn(0, scopeTypes.lastIndex)
        if (scopeTypeIndex == 0) scopeTypeIndex = 1
        scopeDockView.scopeType = scopeTypes[scopeTypeIndex]
        scopeDockView.scopeOpacity = setupPrefs.getFloat("assist_scope_opacity", 0.80f)
        scopeDockView.scopeEnabled = setupPrefs.getBoolean("assist_scope_enabled", false)
        scopeDockView.compactHistogram = setupPrefs.getBoolean("assist_scope_mini_histogram", false)
        if (scopeDockView.compactHistogram) {
            scopeDockView.scopeType = ScopeRenderMode.HISTOGRAM
            scopeDockView.scopeEnabled = true
            scopeDockView.hideScopeControls()
        }
        scopeDockView.onScopeModeChanged = { mode ->
            scopeTypeIndex = when (mode) { ScopeRenderMode.WAVEFORM -> 1; ScopeRenderMode.RGB_PARADE -> 2; ScopeRenderMode.VECTORSCOPE -> 3; ScopeRenderMode.HISTOGRAM -> 4; else -> scopeTypeIndex }
            saveAssistSettings()
        }
        scopeDockView.onScopeSettingsChanged = { saveAssistSettings() }

        fun activateNormalScope() {
            scopeDockView.compactHistogram = false
            scopeDockView.scopeEnabled = !scopeDockView.scopeEnabled
            scopeDockView.visibility = if (scopeDockView.scopeEnabled) View.VISIBLE else View.GONE
            if (scopeDockView.scopeEnabled && scopeDockView.scopeType == ScopeRenderMode.OFF) {
                scopeDockView.scopeType = ScopeRenderMode.WAVEFORM
                scopeTypeIndex = 1
            }
            if (scopeDockView.scopeEnabled) applyScopeDimensions(ScopePanelSize.values().getOrElse(scopeSizeIndex) { ScopePanelSize.MEDIUM })
            updateCinemaChipStates()
            // Recalculate both ribbon side reserves immediately; the menu stays visible.
            applyToolRibbonViewport()
            saveAssistSettings()
        }

        fun activateMiniHistogram() {
            // compactHistogram captures the current mode before switching its renderer to HISTOGRAM.
            scopeDockView.scopeEnabled = true
            scopeDockView.compactHistogram = true
            scopeDockView.hideScopeControls()
            scopeDockView.visibility = View.VISIBLE
            setupPrefs.edit().putBoolean("assist_scope_mini_histogram", true).apply()
            dockMiniHistogram()
            updateIreLegend()
            updateCinemaChipStates()
            // The compact histogram releases the left lane immediately, without
            // requiring the user to hide/show the menu.
            applyToolRibbonViewport()
            saveAssistSettings()
        }

        // The open Scope panel owns the double-tap gesture, irrespective of its current mode.
        scopeDockView.onMiniHistogramRequested = { activateMiniHistogram() }
        scopeDockView.onMiniHistogramDismissed = {
            updateIreLegend()
            // Restore the normal Scope layer after the mini histogram was brought
            // to the front. Never use a negative Z value: that can put it behind
            // the GLSurfaceView itself and make the Scope disappear completely.
            restoreNormalScopeLayer()

            scopeTypeIndex = when (scopeDockView.scopeType) {
                ScopeRenderMode.WAVEFORM -> 1
                ScopeRenderMode.RGB_PARADE -> 2
                ScopeRenderMode.VECTORSCOPE -> 3
                ScopeRenderMode.HISTOGRAM -> 4
                else -> scopeTypeIndex
            }
            applyScopeDimensions(ScopePanelSize.values().getOrElse(scopeSizeIndex) { ScopePanelSize.MEDIUM })
            // Return the full Scope to the upper-left, immediately below the camera info bar.
            scopeDockView.post {
                val root = scopeDockView.parent as? ViewGroup
                val info = findViewById<View>(R.id.infoBar)
                if (root != null && info != null) {
                    val rootLoc = IntArray(2)
                    val infoLoc = IntArray(2)
                    root.getLocationOnScreen(rootLoc)
                    info.getLocationOnScreen(infoLoc)
                    val margin = toPixelUnits(10)
                    scopeDockView.x = margin.toFloat()
                    scopeDockView.y = (infoLoc[1] - rootLoc[1] + info.height + margin).toFloat()
                        .coerceAtMost((root.height - scopeDockView.height).coerceAtLeast(0).toFloat())
                } else {
                    scopeDockView.x = toPixelUnits(10).toFloat()
                    scopeDockView.y = toPixelUnits(40).toFloat()
                }
                // Restore the full Scope and reclaim the left menu lane immediately.
                clampScopeToPreview()
                applyToolRibbonViewport()
                saveAssistSettings()
            }
            applyToolRibbonViewport()
            saveAssistSettings()
            updateCinemaChipStates()
        }

        chipScope = createControlChip("SCOPE", if (scopeDockView.scopeEnabled) "ON" else "OFF")
        chipScope.updateDisplayedValue(if (scopeDockView.scopeEnabled) "ON" else "OFF", scopeDockView.scopeEnabled)
        // The CINEMA > SCOPE chip is single-tap only. Double-tap-to-mini is
        // deliberately handled by ScopeMonitorPanel when the full Scope is open.
        var scopeChipDownX = 0f
        var scopeChipDownY = 0f
        var scopeChipMoved = false
        chipScope.isClickable = true
        chipScope.isFocusable = true
        chipScope.setOnClickListener { activateNormalScope() }
        chipScope.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scopeChipDownX = event.x
                    scopeChipDownY = event.y
                    scopeChipMoved = false
                    touchedView.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = android.view.ViewConfiguration.get(touchedView.context).scaledTouchSlop
                    if (kotlin.math.abs(event.x - scopeChipDownX) > slop || kotlin.math.abs(event.y - scopeChipDownY) > slop) {
                        scopeChipMoved = true
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    touchedView.isPressed = false
                    if (!scopeChipMoved) {
                        touchedView.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchedView.isPressed = false
                    scopeChipMoved = false
                    true
                }
                else -> true
            }
        }
        chipLutMenu = createControlChip("LUT", if (renderer.lutEnabled) "ON" else "OFF")
        chipLutMenu.setOnClickListener { showCinemaSubmenu("LUT") }
        chipVFalseColorMenu = createControlChip("V-FALSECOLOR", if (renderer.vFalseColorEnabled) "ON" else "OFF")
        chipVFalseColorMenu.setOnClickListener { showCinemaSubmenu("V-FALSECOLOR") }
        chipZebraMenu = createControlChip("ZEBRAS", if (renderer.zebra1Enabled) "ON" else "OFF")
        chipZebraMenu.setOnClickListener { showCinemaSubmenu("ZEBRAS") }

        chipGlSharpness = createControlChip("GL-SHARPNESS", if (renderer.glSharpnessEnabled) "ON" else "OFF")
        chipGlSharpness.updateDisplayedValue(
            if (setupPrefs.getString("language", "en") == "de") {
                if (renderer.glSharpnessEnabled) "AN" else "AUS"
            } else if (renderer.glSharpnessEnabled) "ON" else "OFF",
            renderer.glSharpnessEnabled
        )
        // A normal tap opens the GL-Sharpness submenu. The switch inside
        // that submenu is the only place where the effect is enabled/disabled.
        chipGlSharpness.setOnClickListener {
            showCinemaSubmenu("GL-SHARPNESS")
        }

        // ---------------------------------------------------------------- FRAMING
        val ratios = FrameAspectRatio.values()
        var ratioIdx = 0
        val chipFrame = createControlChip("FRAME")
        chipFrame.setOnClickListener {
            showFramingSubmenu("FRAME", ratios.map { if (it == ratios[0]) "OFF" else it.label }, ratioIdx) { selected ->
                ratioIdx = selected; framingOverlayView.activeRatio = ratios[ratioIdx]
                chipFrame.updateDisplayedValue(if (ratioIdx == 0) "OFF" else ratios[ratioIdx].label, ratioIdx > 0)
            }
        }
        val maskOpacities = floatArrayOf(0.0f, 0.50f, 0.75f, 1.0f)
        var maskIdx = 2
        chipFrame.setOnLongClickListener {
            maskIdx = (maskIdx + 1) % maskOpacities.size
            framingOverlayView.maskOpacity = maskOpacities[maskIdx]
            true
        }

        val gridNames = arrayOf("OFF", "3RDS", "GOLD", "CROSS", "SAFE", "ALL")
        var gridMode = 0
        val chipGrid = createControlChip("GRID")
        chipGrid.setOnClickListener {
            showFramingSubmenu("GRID / RASTER", gridNames.toList(), gridMode) { selected ->
                gridMode = selected
                framingOverlayView.showRuleOfThirds = gridMode == 1 || gridMode == 5
                framingOverlayView.showGoldenRatio = gridMode == 2 || gridMode == 5
                framingOverlayView.showCrosshair = gridMode == 3 || gridMode == 5
                framingOverlayView.showSafeAreas = gridMode == 4 || gridMode == 5
                chipGrid.updateDisplayedValue(gridNames[gridMode], gridMode > 0)
            }
        }

        val desqueezeRatios = floatArrayOf(1.0f, 1.25f, 1.33f, 1.5f, 1.8f, 2.0f)
        val desqueezeNames = arrayOf("OFF", "1.25×", "1.33×", "1.5×", "1.8×", "2.0×")
        var desqueezeIdx = 0
        val chipDesqueeze = createControlChip("DESQUEEZE")
        chipDesqueeze.setOnClickListener {
            showFramingSubmenu("DESQUEEZE", desqueezeNames.toList(), desqueezeIdx) { selected ->
                desqueezeIdx = selected
                renderer.anamorphicRatio = desqueezeRatios[desqueezeIdx]
                framingOverlayView.anamorphicRatio = desqueezeRatios[desqueezeIdx]
                chipDesqueeze.updateDisplayedValue(desqueezeNames[desqueezeIdx], desqueezeIdx > 0)
                glSurfaceView.requestRender()
            }
        }

        val flipNames = arrayOf("OFF", "H-MIRROR", "V-FLIP", "180°")
        var flipMode = 0
        val chipFlip = createControlChip("FLIP")
        chipFlip.setOnClickListener {
            showFramingSubmenu("FLIP", flipNames.toList(), flipMode) { selected ->
                flipMode = selected; renderer.flipH = flipMode == 1
                renderer.flipV = flipMode == 2; renderer.rotate180 = flipMode == 3
                chipFlip.updateDisplayedValue(flipNames[flipMode], flipMode > 0)
                glSurfaceView.requestRender()
            }
        }

        // ---------------------------------------------------------------- CAMERA
        val cameraList = ArrayList<MonitorActionChip>()
        // Keep the camera controls in the requested visual order.
        val cameraOrderBeforeKelvin = listOf(
            CameraSettingCategory.ISO,
            CameraSettingCategory.APERTURE,
            CameraSettingCategory.SHUTTER,
            CameraSettingCategory.WHITE_BALANCE,
        )
        for (kind in cameraOrderBeforeKelvin) {
            val chip = createControlChip(kind.label, "-")
            chip.setOnClickListener { showCameraSettingSubmenu(kind) }
            cameraChips[kind] = chip
            cameraList.add(chip)
        }
        chipKelvin = createControlChip("KELVIN", "-")
        lastDisplayedKelvinChipValue = "-"
        chipKelvin.setOnClickListener { showCinemaSubmenu("KELVIN") }
        chipKelvin.setControlAvailability(false)
        cameraList.add(chipKelvin)

        val profileKind = CameraSettingCategory.PHOTO_STYLE
        val profileChip = createControlChip(profileKind.label, resolveLocalizedText("SELECT", "AUSWAHL"))
        profileChip.setOnClickListener { showCameraSettingSubmenu(profileKind) }
        cameraChips[profileKind] = profileChip
        cameraList.add(profileChip)

        chipMovieQuality = createControlChip("REC-QUALITY", if (setupPrefs.getString("language", "en") == "de") "AUSWAHL" else "SELECT")
        chipMovieQuality.setOnClickListener { showMovieQualitySubmenu(chipMovieQuality) }
        cameraList.add(chipMovieQuality)

        // ---------------------------------------------------------------- SETUP
        val recVisible = setupPrefs.getBoolean("rec_button_visible", true)
        btnCamRec.visibility = if (recVisible) View.VISIBLE else View.GONE
        val english = setupPrefs.getString("language", "en") != "de"
        chipRecButton = createControlChip(if (english) "REC BUTTON" else "REC-TASTE", if (recVisible) (if (english) "VISIBLE" else "SICHTBAR") else "OFF")
        chipRecButton.updateDisplayedValue(if (recVisible) (if (english) "VISIBLE" else "SICHTBAR") else "OFF", recVisible)
        chipRecButton.setOnClickListener {
            val show = btnCamRec.visibility != View.VISIBLE
            btnCamRec.visibility = if (show) View.VISIBLE else View.GONE
            setupPrefs.edit().putBoolean("rec_button_visible", show).apply()
            updateIreLegend()
            applyToolRibbonViewport()
            positionFocusPanelAboveRec()
            val en = setupPrefs.getString("language", "en") != "de"
            chipRecButton.updateDisplayedValue(if (show) (if (en) "VISIBLE" else "SICHTBAR") else "OFF", show)
        }
        infoPollEnabled = true
        chipRecFrame = createControlChip(if (english) "REC FRAME" else "REC-RAHMEN")
        val recFrameEnabled = setupPrefs.getBoolean("rec_frame_enabled", true)
        chipRecFrame.updateDisplayedValue(if (recFrameEnabled) (if (english) "ON" else "AN") else (if (english) "OFF" else "AUS"), recFrameEnabled)
        chipRecFrame.setOnClickListener {
            val enabled = !setupPrefs.getBoolean("rec_frame_enabled", true)
            setupPrefs.edit().putBoolean("rec_frame_enabled", enabled).apply()
            chipRecFrame.updateDisplayedValue(if (enabled) (if (english) "ON" else "AN") else (if (english) "OFF" else "AUS"), enabled)
            tallyBorderView.visibility = if (enabled && camRecActive) View.VISIBLE else View.GONE
        }
        chipLanguage = createControlChip("LANGUAGE", if (english) "ENGLISH" else "DEUTSCH")
        chipLanguage.setOnClickListener {
            val choices = arrayOf("English", "Deutsch")
            AlertDialog.Builder(this, R.style.CineDialog)
                .setTitle(if (english) "Language" else "Sprache")
                .setSingleChoiceItems(choices, if (setupPrefs.getString("language", "en") == "de") 1 else 0) { dialog, which ->
                    setupPrefs.edit().putString("language", if (which == 1) "de" else "en").apply()
                    dialog.dismiss()
                    recreate()
                }
                .setNegativeButton(if (english) "CANCEL" else "ABBRECHEN", null)
                .show()
        }
        rebuildSetupControls()

        hudCategories.add(emptyList())
        hudCategories.add(cameraList)
        hudCategories.add(listOf(chipFrame, chipGrid, chipDesqueeze, chipFlip))
        hudCategories.add(setupChips)
        hudCategories.add(autofocusChips)
        buildCinemaSidePanel()

        val tabCategoryOrder = intArrayOf(HUD_TAB_CAMERA, 0, 2, 4, HUD_TAB_SETUP)
        val titles = if (setupPrefs.getString("language", "en") != "de")
            arrayOf("CAMERA", "CINEMA", "FRAMING", "PDMOVIE-FOCUS", "SETUP")
            else arrayOf("KAMERA", "CINEMA", "BILDAUFBAU", "PDMOVIE-FOCUS", "SETUP")
        for ((displayIndex, tabTitle) in titles.withIndex()) {
            val categoryIndex = tabCategoryOrder[displayIndex]
            val label = TextView(this)
            label.text = tabTitle
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.3f)
            label.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            label.letterSpacing = 0.12f
            label.gravity = Gravity.CENTER
            val line = View(this)
            val tab = FrameLayout(this)
            tab.isClickable = true
            tab.setOnClickListener { selectToolGroup(categoryIndex) }
            tab.addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            tab.addView(line, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, toPixelUnits(2), Gravity.TOP))
            hudTabTexts.add(label)
            hudTabLines.add(line)
            categoryTabBar.addView(tab, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        // Narrow the visual tab bar by 10% inside its full-width clickable XML shield.
        // The shield consumes taps in the transparent side margins instead of LiveView.
        categoryTabBar.pivotX = categoryTabBar.width / 2f
        categoryTabBar.scaleX = 1f
        selectToolGroup(2) // Start with BILDAUFBAU populated; CINEMA is intentionally empty.
        updateIreLegend()
        updateRenderModeForZebras()
    }

    /** Configures a five-chip horizontal carousel with fixed histogram / focus-control lanes. */
    private fun configureToolRibbonCarousel() {
        val frame = findViewById<FrameLayout>(R.id.activeToolStripFrame)
        val scroll = findViewById<HorizontalScrollView>(R.id.activeToolStrip)
        if (frame.tag == "carousel-ready") return
        frame.tag = "carousel-ready"
        val density = resources.displayMetrics.density
        val arrowWidth = (26f * density).toInt()
        scroll.setPadding(arrowWidth, scroll.paddingTop, arrowWidth, scroll.paddingBottom)
        scroll.clipToPadding = false
        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = View.OVER_SCROLL_NEVER

        fun makeArrow(glyph: String, atStart: Boolean): TextView = TextView(this).apply {
            text = glyph
            gravity = Gravity.CENTER
            setTextColor(0xFFE8EDF5.toInt())
            textSize = 23f
            setBackgroundColor(0xCC171B21.toInt())
            isClickable = true
            isFocusable = true
            elevation = toPixelUnits(4).toFloat()
            setOnClickListener {
                val step = (scroll.width - arrowWidth * 2).coerceAtLeast(toPixelUnits(120))
                scroll.smoothScrollBy(if (atStart) -step else step, 0)
            }
        }
        val previous = makeArrow("‹", true)
        val next = makeArrow("›", false)
        frame.addView(previous, FrameLayout.LayoutParams(arrowWidth, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.CENTER_VERTICAL))
        frame.addView(next, FrameLayout.LayoutParams(arrowWidth, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL))
        fun updateArrowState() {
            previous.alpha = if (scroll.scrollX > 0) 1f else 0.28f
            val child = scroll.getChildAt(0)
            val canMoveRight = child != null && child.width > scroll.width + scroll.scrollX
            next.alpha = if (canMoveRight) 1f else 0.28f
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> updateArrowState() }
        scroll.post { updateArrowState(); applyToolRibbonViewport() }
    }

    /** Reserves the left mini-histogram and right PDMOVIE/REC lane; the menu itself never scales. */
    private fun applyToolRibbonViewport() {
        if (!::hudContainer.isInitialized) return
        val frame = findViewById<View>(R.id.activeToolStripFrame)
        val scroll = findViewById<HorizontalScrollView>(R.id.activeToolStrip)
        val density = resources.displayMetrics.density
        val hasMiniHistogram = ::scopeDockView.isInitialized && scopeDockView.visibility == View.VISIBLE && scopeDockView.compactHistogram
        // Reserve the right-hand lane only while the PDMOVIE wheel is actually visible.
        // A BLE connection by itself must not keep the carousel artificially narrow
        // when the wheel panel has been hidden.
        val focusWheelVisible = pdmovieFocusPanel?.let { it.visibility == View.VISIBLE && it.isShown } == true
        val recVisible = ::btnCamRec.isInitialized && btnCamRec.visibility == View.VISIBLE
        val leftReserve = if (hudControlsVisible) (62f * density).toInt() else (8f * density).toInt()
        val rightReserve = when {
            focusWheelVisible -> (150f * density).toInt()
            recVisible -> (110f * density).toInt()
            else -> (8f * density).toInt()
        }
        // With either right-side control present, keep the compact five-chip window.
        // If BOTH the PDMOVIE wheel and REC button are deliberately hidden, release
        // the complete right lane and let the ribbon expand into all remaining width.
        val fiveChipWindow = (590f * density).toInt()
        val available = (hudContainer.width - leftReserve - rightReserve).coerceAtLeast(toPixelUnits(1))
        // Five-chip sizing is a ceiling, never a minimum: narrow displays use the
        // actual remaining width instead of forcing the ribbon underneath overlays.
        val viewportWidth = if (!focusWheelVisible && !recVisible) available else minOf(available, fiveChipWindow)
        val lp = frame.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(viewportWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.width = viewportWidth
        lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
        lp.leftMargin = leftReserve
        lp.rightMargin = rightReserve
        frame.layoutParams = lp
        // Five compact controls fit in the viewport; additional controls remain in the same
        // horizontal ribbon and are reached by swipe or the two edge arrows.
        scroll.requestLayout()
        frame.post { alignHistogramAndRecToRibbon(frame) }
    }

    /** Anchors the mini histogram to the preview; REC keeps its independent fixed bottom anchor. */
    private fun alignHistogramAndRecToRibbon(frame: View? = null) {
        if (!::hudContainer.isInitialized || !::btnCamRec.isInitialized) return
        val ribbon = frame ?: findViewById<View>(R.id.activeToolStripFrame)
        val root = hudContainer.parent as? FrameLayout ?: return
        if (ribbon.height <= 0 || root.height <= 0) return

        val rootLocation = IntArray(2)
        val ribbonLocation = IntArray(2)
        root.getLocationOnScreen(rootLocation)
        ribbon.getLocationOnScreen(ribbonLocation)
        val ribbonCenterY = ribbonLocation[1] - rootLocation[1] + ribbon.height / 2
        val density = resources.displayMetrics.density

        // REC is anchored to the physical bottom edge of the monitor canvas.
        // Its position must never depend on the menu/ribbon visibility or height.
        val recLp = btnCamRec.layoutParams as? FrameLayout.LayoutParams
        if (recLp != null) {
            val fixedBottom = toPixelUnits(18)
            // The existing 49dp inset already reserves the right-side 30dp legend rail.
            val desiredEndMargin = toPixelUnits(30)
            val changed = recLp.gravity != (Gravity.END or Gravity.BOTTOM) ||
                recLp.width != toPixelUnits(92) || recLp.height != toPixelUnits(31) ||
                recLp.marginEnd != desiredEndMargin || recLp.bottomMargin != fixedBottom
            if (changed) {
                recLp.gravity = Gravity.END or Gravity.BOTTOM
                recLp.width = toPixelUnits(92)
                recLp.height = toPixelUnits(31)
                // Keep the button centered on the PDMOVIE wheel horizontally.
                recLp.marginEnd = desiredEndMargin
                recLp.topMargin = 0
                recLp.bottomMargin = fixedBottom
                btnCamRec.layoutParams = recLp
                btnCamRec.post { positionFocusPanelAboveRec() }
            }
        }

        // The mini histogram is anchored to the actual LiveView frame, never to
        // the menu ribbon or REC. The preview frame itself moves when the menu toggles.
        positionMiniHistogramInsidePreview()
    }

    /** Pins the compact histogram 1 mm inside the current LiveView's lower-left corner. */
    private fun positionMiniHistogramInsidePreview() {
        if (!::scopeDockView.isInitialized || !scopeDockView.compactHistogram ||
            scopeDockView.visibility != View.VISIBLE || !::glSurfaceView.isInitialized) return
        val root = scopeDockView.parent as? ViewGroup ?: return
        if (glSurfaceView.width <= 0 || glSurfaceView.height <= 0 ||
            scopeDockView.width <= 0 || scopeDockView.height <= 0) return
        val inset = (resources.displayMetrics.density * 3.78f).roundToInt() // 1 mm
        // All coordinates are converted into the histogram parent's coordinate space.
        // The preview can move when the bottom tool menu is shown, while the menu itself
        // overlays the lower part of the preview. In that state the histogram must sit
        // immediately ABOVE the menu, not underneath/on top of its chips.
        val rootLocation = IntArray(2)
        val previewLocation = IntArray(2)
        root.getLocationOnScreen(rootLocation)
        glSurfaceView.getLocationOnScreen(previewLocation)
        val previewLeft = (previewLocation[0] - rootLocation[0]).toFloat()
        val previewTop = (previewLocation[1] - rootLocation[1]).toFloat()
        val previewRight = previewLeft + glSurfaceView.width
        val previewBottom = previewTop + glSurfaceView.height
        val legendPosition = setupPrefs.getInt("v_false_color_legend_position", 1)
        val reserveLeftLegend = glSurfaceView.renderer.vFalseColorEnabled &&
            legendPosition == FalseColorLegendPosition.LEFT.ordinal
        val requestedX = previewLeft + inset + if (reserveLeftLegend) toPixelUnits(30) + inset else 0
        val maxX = (previewRight - scopeDockView.width - inset).coerceAtLeast(previewLeft + inset)
        val targetX = requestedX.coerceAtMost(maxX)

        val ribbon = findViewById<View>(R.id.activeToolStripFrame)
        val menuVisible = ribbon != null && ribbon.isShown && ribbon.height > 0
        val targetBottom = if (menuVisible) {
            val ribbonLocation = IntArray(2)
            ribbon!!.getLocationOnScreen(ribbonLocation)
            (ribbonLocation[1] - rootLocation[1] - inset).toFloat()
        } else {
            previewBottom - inset
        }
        val minY = previewTop + inset + scopeDockView.height
        val maxY = previewBottom - inset
        val targetY = (targetBottom - scopeDockView.height).coerceIn(minY - scopeDockView.height, maxY - scopeDockView.height)
        if (kotlin.math.abs(scopeDockView.x - targetX) > 1f || kotlin.math.abs(scopeDockView.y - targetY) > 1f) {
            scopeDockView.x = targetX
            scopeDockView.y = targetY
            scopeDockView.requestLayout()
        }
    }

    /**
     * Resizes only the preview/visual overlays to the available monitor canvas.
     * USB/PTP, decoded frames, renderer state and PDMOVIE transport are not touched.
     */
    private fun applyPreviewViewport() {
        if (!::glSurfaceView.isInitialized || !::hudContainer.isInitialized) return
        val root = glSurfaceView.parent as? FrameLayout ?: return
        // Reserve the right-side control lane only while the PDMOVIE panel is visible.
        // The preview, GL surface and frame overlays share this exact viewport so the
        // camera image is aspect-fitted inside the remaining area rather than covered
        // by the Focus Wheel. With PDMOVIE disconnected, the preview uses full width.
        val focusPanelVisible = pdmovieFocusPanel?.let {
            it.visibility == View.VISIBLE && it.isShown
        } == true
        val left = if (hudControlsVisible) toPixelUnits(62) else toPixelUnits(12)
        val right = if (focusPanelVisible) toPixelUnits(148) else toPixelUnits(12)
        val top = toPixelUnits(44)
        val bottom = toPixelUnits(12)
        val alignedViews = listOfNotNull(
            glSurfaceView,
            if (::framingOverlayView.isInitialized) framingOverlayView else null,
            if (::tallyBorderView.isInitialized) tallyBorderView else null,
            root.findViewById<View>(R.id.previewFrameIdle),
        )
        alignedViews.forEach { view ->
            val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return@forEach
            val changed = lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.height != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.leftMargin != left || lp.rightMargin != right ||
                lp.topMargin != top || lp.bottomMargin != bottom
            if (changed) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.TOP or Gravity.START
                lp.leftMargin = left
                lp.rightMargin = right
                lp.topMargin = top
                lp.bottomMargin = bottom
                view.layoutParams = lp
            }
        }
        // Keep the compact INFO row and tool ribbon above the preview surface.
        if (::infoBar.isInitialized) {
            infoBar.bringToFront()
            infoBar.post {
                val infoLp = infoBar.layoutParams as? FrameLayout.LayoutParams
                if (infoLp != null && root.width > 0 && infoBar.width > 0) {
                    infoLp.gravity = Gravity.TOP or Gravity.START
                    infoLp.width = FrameLayout.LayoutParams.MATCH_PARENT
                    infoLp.leftMargin = toPixelUnits(8)
                    infoLp.rightMargin = toPixelUnits(8)
                    infoLp.topMargin = toPixelUnits(9)
                    infoBar.layoutParams = infoLp
                }
            }
        }
        hudContainer.bringToFront()
        if (pdmovieFocusPanel?.let { it.visibility == View.VISIBLE && it.isShown } == true) pdmovieFocusPanel?.bringToFront()
        if (::btnCamRec.isInitialized) btnCamRec.bringToFront()
        root.requestLayout()
        root.post {
            if (::scopeDockView.isInitialized && scopeDockView.compactHistogram) positionMiniHistogramInsidePreview()
            clampScopeToPreview()
        }
    }

    /** Switches the floating controls between menu-row alignment and full-height LiveView. */
    private fun applyLiveViewControlLayout() {
        if (!::hudContainer.isInitialized || !::btnCamRec.isInitialized) return
        val root = hudContainer.parent as? FrameLayout ?: return
        if (hudControlsVisible) {
            // Restore the menu composition and its symmetric histogram/REC alignment.
            applyToolRibbonViewport()
            findViewById<View>(R.id.activeToolStripFrame).post {
                alignHistogramAndRecToRibbon()
            }
            positionFocusPanelAboveRec()
        } else {
            // Hiding the HUD must not move REC to the bottom when PDMovie is OFF.
            // Keep REC on the same horizontal control centerline as the visible-menu layout.
            // Hiding the HUD never relocates REC. Keep its fixed ribbon anchor;
            // only the PDMOVIE panel is allowed to recalculate its lower edge.
            btnCamRec.post {
                alignHistogramAndRecToRibbon()
                positionFocusPanelAboveRec()
            }
            if (::scopeDockView.isInitialized && scopeDockView.compactHistogram) {
                root.post { positionMiniHistogramInsidePreview() }
                btnCamRec.bringToFront()
            }
            // Keep LIDAR and A/B anchored; only the wheel's lower edge follows
            // the REC button so the wheel grows downward without being covered.
            positionFocusPanelAboveRec()
        }
        root.requestLayout()
        root.post {
            // Re-evaluate only the compact histogram after either menu state/layout
            // transition. The large scope is deliberately not repositioned here.
            if (::scopeDockView.isInitialized && scopeDockView.compactHistogram) {
                positionMiniHistogramInsidePreview()
            }
            clampScopeToPreview()
        }
    }

    /** Keeps the PDMOVIE wheel at a stable size; only a visible REC button reserves space. */
    private fun positionFocusPanelAboveRec() {
        val panel = pdmovieFocusPanel ?: return
        if (!::btnCamRec.isInitialized) return
        val root = hudContainer.parent as? FrameLayout ?: return
        panel.post {
            if (root.height <= 0 || panel.parent !== root) return@post
            val top = toPixelUnits(38)
            val gap = toPixelUnits(8)
            val bottom = toPixelUnits(12)
            val recVisible = btnCamRec.visibility == View.VISIBLE
            val recReserve = if (recVisible) {
                val recLp = btnCamRec.layoutParams as? FrameLayout.LayoutParams
                (recLp?.height ?: toPixelUnits(31)) + toPixelUnits(20) + gap
            } else 0
            // This height is derived only from the root and the REC setting/state.
            // Toggling LiveView/HUD cannot make the wheel grow or shrink.
            val panelHeight = (root.height - top - bottom - recReserve)
                .coerceAtLeast(toPixelUnits(64))
            val panelWidth = minOf(toPixelUnits(136), (root.width - toPixelUnits(12)).coerceAtLeast(toPixelUnits(64)))
            val lp = panel.layoutParams as? FrameLayout.LayoutParams ?: return@post
            val changed = lp.gravity != (Gravity.END or Gravity.TOP) || lp.width != panelWidth ||
                lp.height != panelHeight || lp.topMargin != top || lp.bottomMargin != 0 || lp.marginEnd != toPixelUnits(6)
            if (changed) {
                lp.gravity = Gravity.END or Gravity.TOP
                lp.width = panelWidth
                lp.height = panelHeight
                lp.topMargin = top
                lp.bottomMargin = 0
                lp.marginEnd = toPixelUnits(6)
                panel.layoutParams = lp
            }
        }
    }

    /** Populates the tool ribbon with controls for the currently selected HUD category. */
    /** Builds the permanent icon-only camera rail; all actions delegate to existing controls. */
    private fun buildCameraIconRail() {
        if (!::cameraIconRail.isInitialized) return
        cameraIconRail.removeAllViews()
        val entries: List<Triple<Int, String, () -> Unit>> = listOf(
            Triple(R.drawable.ic_tool_lut, "LUT", { showCinemaSubmenu("LUT", fromToolRail = true) }),
            Triple(R.drawable.ic_tool_scope, "SCOPE", { chipScope.performClick() }),
            Triple(R.drawable.ic_tool_peaking, "PEAKING", { showCinemaSubmenu("PEAKING", fromToolRail = true) }),
            Triple(R.drawable.ic_tool_zebra, "ZEBRA", { showCinemaSubmenu("ZEBRAS", fromToolRail = true) }),
            Triple(R.drawable.ic_tool_falsecolor, "V-FALSECOLOR", { showCinemaSubmenu("V-FALSECOLOR", fromToolRail = true) }),
            Triple(R.drawable.ic_tool_framing, "FRAMING", { selectToolGroup(2, toggleIfSelected = false) })
        )
        entries.forEach { (iconRes, description, action) ->
            val button = FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    setColor(0xFF191C22.toInt())
                    setStroke(toPixelUnits(1), 0xFF515966.toInt())
                    cornerRadius = toPixelUnits(7).toFloat()
                }
                contentDescription = description
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    // The tool controls are now permanent rail icons; hide the old
                    // cinema ribbon so the same functions are never shown twice.
                    val strip = toolStripRow.parent as View
                    (strip.parent as? View)?.visibility = View.GONE
                    action()
                }
            }
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
            }
            button.addView(icon, FrameLayout.LayoutParams(toPixelUnits(23), toPixelUnits(23), Gravity.CENTER))
            cameraIconRail.addView(button, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(34)
            ).apply { bottomMargin = toPixelUnits(4) })
        }
        val setupButton = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF20242B.toInt())
                setStroke(toPixelUnits(1), 0xFF69717D.toInt())
                cornerRadius = toPixelUnits(7).toFloat()
            }
            contentDescription = "SETUP"
            isClickable = true
            isFocusable = true
            setOnClickListener { showToolGroupPicker() }
            val icon = ImageView(this@MonitorActivity).apply {
                setImageResource(R.drawable.ic_tool_setup)
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
            }
            addView(icon, FrameLayout.LayoutParams(toPixelUnits(23), toPixelUnits(23), Gravity.CENTER))
        }
        cameraIconRail.addView(setupButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(36)
        ))
    }

    private fun showToolGroupPicker() {
        val german = setupPrefs.getString("language", "en") == "de"
        // Framing has its own permanent left-rail button; the gear menu only
        // contains the remaining utility groups.
        val order = intArrayOf(HUD_TAB_SETUP, 4)
        val titles = if (german)
            arrayOf("SETUP", "PDMOVIE-FOCUS")
        else
            arrayOf("SETUP", "PDMOVIE-FOCUS")
        val subtitles = if (german)
            arrayOf("Monitor- und Anzeigeoptionen", "Fokusmotor und Autofokus")
        else
            arrayOf("Monitor and display options", "Focus motor and autofocus")
        val icons = intArrayOf(R.drawable.ic_tool_setup, R.drawable.ic_tool_peaking)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(toPixelUnits(18), toPixelUnits(18), toPixelUnits(18), toPixelUnits(12))
            background = GradientDrawable().apply {
                setColor(0xF0182029.toInt())
                cornerRadius = toPixelUnits(20).toFloat()
                setStroke(toPixelUnits(1), 0x553D5368)
            }
        }
        TextView(this).also { heading ->
            heading.text = if (german) "WERKZEUGE" else "TOOLS"
            heading.setTextColor(0xFFF2F6FA.toInt())
            heading.textSize = 13f
            heading.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            heading.letterSpacing = 0.12f
            heading.setPadding(toPixelUnits(3), 0, 0, toPixelUnits(12))
            content.addView(heading)
        }

        val dialog = AlertDialog.Builder(this).setView(content).create()
        titles.indices.forEach { index ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(toPixelUnits(12), toPixelUnits(11), toPixelUnits(10), toPixelUnits(11))
                background = GradientDrawable().apply {
                    setColor(0xFF222D38.toInt())
                    cornerRadius = toPixelUnits(13).toFloat()
                    setStroke(toPixelUnits(1), 0x334F6478)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    if (!hudControlsVisible) {
                        hudControlsVisible = true
                        hudContainer.visibility = View.VISIBLE
                        cameraIconRail.visibility = View.VISIBLE
                    }
                    // A picker selection is an explicit OPEN command, not a toggle.
                    // The category may already be selected internally while its ribbon is hidden.
                    selectToolGroup(order[index], toggleIfSelected = false)
                    window.decorView.post { applyImmersiveDisplay() }
                }
            }
            val icon = ImageView(this).apply {
                setImageResource(icons[index])
                imageTintList = android.content.res.ColorStateList.valueOf(0xFFE5EDF5.toInt())
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            item.addView(icon, LinearLayout.LayoutParams(toPixelUnits(26), toPixelUnits(26)).apply {
                marginEnd = toPixelUnits(13)
            })
            val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            TextView(this).apply {
                text = titles[index]
                setTextColor(0xFFF5F7FA.toInt())
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.035f
            }.also { textColumn.addView(it) }
            TextView(this).apply {
                text = subtitles[index]
                setTextColor(0xFF9EADB9.toInt())
                textSize = 11f
                setPadding(0, toPixelUnits(3), 0, 0)
            }.also { textColumn.addView(it) }
            item.addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            TextView(this).apply {
                text = "›"
                setTextColor(0xFF8FA4B8.toInt())
                textSize = 25f
            }.also { item.addView(it) }
            content.addView(item, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = toPixelUnits(8)
            })
        }
        dialog.setOnDismissListener { window.decorView.post { applyImmersiveDisplay() } }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.48f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout((resources.displayMetrics.widthPixels * 0.84f).toInt().coerceAtMost(toPixelUnits(360)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            // AlertDialog owns a separate Window: hiding bars on the Activity alone
            // does not hide them while this tool picker is displayed.
            decorView.post { applyImmersiveToWindow(this) }
        }
    }

    private fun populateToolRibbon(index: Int) {
        toolStripRow.removeAllViews()
        for (chip in hudCategories[index]) {
            (chip.parent as? ViewGroup)?.removeView(chip)
            toolStripRow.addView(
                chip,
                LinearLayout.LayoutParams(toPixelUnits(82), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply {
                        marginEnd = toPixelUnits(4)
                        chip.setPadding(toPixelUnits(4), chip.paddingTop, toPixelUnits(4), chip.paddingBottom)
                    },
            )
        }
    }

    /** Selects the active HUD category. CINEMA uses a compact left-side settings panel. */
    private fun selectToolGroup(index: Int, toggleIfSelected: Boolean = true) {
        val strip = toolStripRow.parent as View // HorizontalScrollView
        val stripFrame = strip.parent as? View ?: strip // outer two-edge fade mask
        if (toggleIfSelected && index == activeHudCategory) {
            activeHudCategory = -1
            stripFrame.visibility = View.GONE
            cinemaSidePanel?.visibility = View.GONE
            autofocusSliderPanel?.visibility = View.GONE
        } else {
            activeHudCategory = index
            if (index == HUD_TAB_SETUP) rebuildSetupControls()
            if (index == 4) rebuildAutofocusControls()
            if (index == 0) {
                populateToolRibbon(index)
                stripFrame.visibility = View.VISIBLE
                strip.visibility = View.VISIBLE
                strip.scrollTo(0, 0)
                cinemaSidePanel?.visibility = View.GONE
                cinemaSubmenuKind = null
            } else {
                cinemaSidePanel?.visibility = View.GONE
                cinemaSubmenuKind = null
                populateToolRibbon(index)
                stripFrame.visibility = View.VISIBLE
                strip.visibility = View.VISIBLE
                strip.scrollTo(0, 0)
            }
            if (index == HUD_TAB_CAMERA) reloadCameraControls()
        }
        val tabCategoryOrder = intArrayOf(HUD_TAB_CAMERA, 0, 2, 4, HUD_TAB_SETUP)
        stripFrame.post {
            applyToolRibbonViewport()
            alignHistogramAndRecToRibbon(stripFrame)
        }
        for (i in hudTabTexts.indices) {
            val selected = tabCategoryOrder[i] == activeHudCategory
            hudTabTexts[i].setTextColor(if (selected) 0xFFFFFFFF.toInt() else MonitorVisualStyle.TAB_IDLE)
            // Match the blue PDMOVIE active-state accent rather than the former white line.
            hudTabLines[i].setBackgroundColor(if (selected) 0xFF2388FF.toInt() else 0x00000000)
        }
    }

    /** Creates a compact left-side settings drawer. Cinema category buttons remain in the normal ribbon. */
    private fun buildCinemaSidePanel() {
        val root = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as? FrameLayout ?: return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(toPixelUnits(10), toPixelUnits(8), toPixelUnits(10), toPixelUnits(8))
            setBackgroundColor(0xF0181818.toInt())
            elevation = toPixelUnits(18).toFloat()
            visibility = View.GONE
        }
        // FrameLayout keeps the title geometrically centered across the full panel;
        // the close control overlays the right edge without shifting the title.
        val header = FrameLayout(this)
        val title = TextView(this).apply {
            text = "EINSTELLUNGEN"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.10f
            gravity = Gravity.CENTER
        }
        header.addView(title, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, toPixelUnits(34)))
        val close = TextView(this).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(toPixelUnits(10), 0, toPixelUnits(4), 0)
            setOnClickListener { panel.visibility = View.GONE; cinemaSubmenuKind = null }
        }
        header.addView(close, FrameLayout.LayoutParams(toPixelUnits(34), toPixelUnits(34), Gravity.END or Gravity.CENTER_VERTICAL))
        panel.addView(header)
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, toPixelUnits(237), Gravity.TOP or Gravity.START)
        panel.minimumWidth = minOf(toPixelUnits(178), (root.width - toPixelUnits(16)).coerceAtLeast(toPixelUnits(1)))
        root.addView(panel, lp)
        cinemaSubmenuKind = null
        panel.visibility = View.GONE
        panel.post {
            // Keep the complete drawer inside the usable content area, including on short displays.
            val maxPanelWidth = (root.width - toPixelUnits(16)).coerceAtLeast(toPixelUnits(1))
            val safeWidth = minOf(panel.width.coerceAtLeast(toPixelUnits(1)), maxPanelWidth)
            val safeHeight = minOf(panel.height.coerceAtLeast(1), root.height.coerceAtLeast(1))
            if (panel.width > safeWidth || panel.height > safeHeight) {
                panel.layoutParams = panel.layoutParams.apply {
                    width = safeWidth
                    height = safeHeight
                }
            }
            val maxX = (root.width - panel.width).coerceAtLeast(0)
            val maxY = (root.height - panel.height).coerceAtLeast(0)
            // Use versioned position keys: older builds could persist an off-screen location.
            // On first launch after this fix, place the panel visibly at the left center.
            val hasSavedPosition = setupPrefs.contains("cinema_panel_x_v3") && setupPrefs.contains("cinema_panel_y_v3")
            val savedX = setupPrefs.getFloat("cinema_panel_x_v3", 0.5f)
            val savedY = setupPrefs.getFloat("cinema_panel_y_v3", 0.5f)
            val validSavedPosition = hasSavedPosition && savedX.isFinite() && savedY.isFinite() &&
                savedX in 0f..1f && savedY in 0f..1f
            if (validSavedPosition) {
                panel.x = (savedX * maxX).coerceIn(0f, maxX.toFloat())
                panel.y = (savedY * maxY).coerceIn(0f, maxY.toFloat())
            } else {
                panel.x = (maxX / 2f)
                val topBarBottom = root.findViewById<View>(R.id.topTelemetryBar)?.bottom ?: 0
                val bottomHudTop = root.findViewById<View>(R.id.hudContainer)?.top ?: root.height
                val usableTop = (topBarBottom + toPixelUnits(8)).coerceAtMost(root.height)
                val usableBottom = (bottomHudTop - toPixelUnits(8)).coerceAtLeast(usableTop)
                val centeredY = usableTop + ((usableBottom - usableTop - panel.height).coerceAtLeast(0) / 2f)
                panel.y = centeredY.coerceIn(0f, maxY.toFloat())
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            panel.post {
                val maxX = (root.width - panel.width).coerceAtLeast(0).toFloat()
                val maxY = (root.height - panel.height).coerceAtLeast(0).toFloat()
                panel.x = panel.x.coerceIn(0f, maxX)
                panel.y = panel.y.coerceIn(0f, maxY)
                saveCinemaPanelPosition()
            }
        }
        var dragStartX = 0f
        var dragStartY = 0f
        var panelStartX = 0f
        var panelStartY = 0f
        title.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX; dragStartY = event.rawY
                    panelStartX = panel.x; panelStartY = panel.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (root.width - panel.width).coerceAtLeast(0).toFloat()
                    val maxY = (root.height - panel.height).coerceAtLeast(0).toFloat()
                    panel.x = (panelStartX + event.rawX - dragStartX).coerceIn(0f, maxX)
                    panel.y = (panelStartY + event.rawY - dragStartY).coerceIn(0f, maxY)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    saveCinemaPanelPosition()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        title.isClickable = true
        title.isLongClickable = true
        cinemaSidePanel = panel
        cinemaSideContent = content
        cinemaSideScroll = scroll
        cinemaSubmenuTitle = title
    }

    private fun saveCinemaPanelPosition() {
        val panel = cinemaSidePanel ?: return
        val root = panel.parent as? View ?: return
        val maxX = (root.width - panel.width).coerceAtLeast(1)
        val maxY = (root.height - panel.height).coerceAtLeast(1)
        setupPrefs.edit()
            .putFloat("cinema_panel_x_v3", (panel.x / maxX.toFloat()).coerceIn(0f, 1f))
            .putFloat("cinema_panel_y_v3", (panel.y / maxY.toFloat()).coerceIn(0f, 1f))
            .apply()
    }

    private fun addCinemaSectionLabel(text: String) {
        val content = cinemaSideContent ?: return
        val label = TextView(this).apply {
            this.text = text
            setTextColor(MonitorVisualStyle.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.10f
            setPadding(toPixelUnits(2), toPixelUnits(10), toPixelUnits(2), toPixelUnits(5))
        }
        content.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun addCinemaOption(label: String, selected: Boolean, onClick: () -> Unit) {
        val content = cinemaSideContent ?: return
        val button = TextView(this).apply {
            text = label + if (selected) "  ✓" else ""
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(toPixelUnits(10), toPixelUnits(9), toPixelUnits(8), toPixelUnits(9))
            setBackgroundColor(
                if (selected && cinemaSubmenuKind == "CAMERA_VIDEO_QUALITY") 0xFF174A7E.toInt()
                else if (selected) 0xFF414141.toInt()
                else 0xFF292929.toInt()
            )
            isClickable = true
            setOnClickListener { onClick() }
        }
        content.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = toPixelUnits(5)
        })
    }

    private fun addCinemaSwitch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
        val content = cinemaSideContent ?: return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(toPixelUnits(8), toPixelUnits(4), toPixelUnits(4), toPixelUnits(4))
            setBackgroundColor(0xFF292929.toInt())
        }
        val text = TextView(this).apply {
            this.text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        row.addView(text, LinearLayout.LayoutParams(0, toPixelUnits(42), 1f))
        val toggle = Switch(this).apply {
            isChecked = checked
            if (label.contains("PDMOVIE", true)) {
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                trackTintList = android.content.res.ColorStateList.valueOf(if (checked) 0xFF35C76F.toInt() else 0xFF666666.toInt())
            }
            setOnCheckedChangeListener { _, value ->
                if (label.contains("PDMOVIE", true)) trackTintList = android.content.res.ColorStateList.valueOf(if (value) 0xFF35C76F.toInt() else 0xFF666666.toInt())
                onChanged(value)
            }
        }
        row.addView(toggle)
        content.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = toPixelUnits(5)
        })
    }

    private fun addCinemaColorButtons(selectedIndex: Int, onSelected: (Int) -> Unit) {
        val content = cinemaSideContent ?: return
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val colors = intArrayOf(0xFF00D060.toInt(), 0xFFFF3030.toInt(), 0xFF168CFF.toInt(), 0xFFFFFFFF.toInt())
        val names = arrayOf("GRÜN", "ROT", "BLAU", "WEISS")
        for (i in colors.indices) {
            val dot = TextView(this).apply {
                contentDescription = names[i]
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colors[i])
                    setStroke(toPixelUnits(if (i == selectedIndex) 3 else 1), if (i == selectedIndex) 0xFFFFFFFF.toInt() else 0xFF777777.toInt())
                }
                setOnClickListener { onSelected(i) }
            }
            row.addView(dot, LinearLayout.LayoutParams(toPixelUnits(32), toPixelUnits(32)).apply {
                marginStart = toPixelUnits(8); marginEnd = toPixelUnits(8)
            })
        }
        content.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(44)))
    }

    /** Updates CINEMA ribbon indicators using the single authoritative chip order:
     * LUT, SCOPE, PEAKING, ZEBRAS, V-FALSECOLOR, GL-SHARPNESS.
     */
    private fun updateCinemaChipStates() {
        val chips = hudCategories.getOrNull(0) ?: return
        fun update(index: Int, enabled: Boolean) {
            chips.getOrNull(index)?.updateDisplayedValue(if (enabled) "ON" else "OFF", enabled)
        }
        update(0, glSurfaceView.renderer.lutEnabled)
        chips.getOrNull(1)?.updateDisplayedValue(if (scopeDockView.scopeEnabled) "ON" else "OFF", scopeDockView.scopeEnabled)
        update(2, glSurfaceView.renderer.peakingEnabled)
        update(3, glSurfaceView.renderer.zebra1Enabled)
        update(4, glSurfaceView.renderer.vFalseColorEnabled)
        val german = setupPrefs.getString("language", "en") == "de"
        chips.getOrNull(5)?.updateDisplayedValue(
            if (glSurfaceView.renderer.glSharpnessEnabled) (if (german) "AN" else "ON") else (if (german) "AUS" else "OFF"),
            glSurfaceView.renderer.glSharpnessEnabled
        )
    }

    private fun updateGlSharpnessSetupChip() {
        if (!::chipGlSharpness.isInitialized) return
        val german = setupPrefs.getString("language", "en") == "de"
        val enabled = glSurfaceView.renderer.glSharpnessEnabled
        chipGlSharpness.updateDisplayedValue(
            if (german) (if (enabled) "AN" else "AUS") else (if (enabled) "ON" else "OFF"),
            enabled
        )
    }

    private fun saveCinemaSettings() {
        setupPrefs.edit()
            .putBoolean("cinema_lut_enabled", glSurfaceView.renderer.lutEnabled)
            .putBoolean("cinema_split_enabled", glSurfaceView.renderer.splitWipeEnabled)
            .putInt("cinema_false_color_profile", if (glSurfaceView.renderer.vFalseColorEnabled) 5 else 0)
            .putBoolean("cinema_v_false_color_enabled", glSurfaceView.renderer.vFalseColorEnabled)
            .putBoolean("cinema_zebra_enabled", glSurfaceView.renderer.zebra1Enabled)
            .putFloat("cinema_zebra_threshold", glSurfaceView.renderer.zebra1Threshold)
            .putBoolean("cinema_gl_sharpness_enabled", glSurfaceView.renderer.glSharpnessEnabled)
            .putInt("cinema_gl_unsharp_amount", (glSurfaceView.renderer.unsharpMaskAmount * 100f).toInt().coerceIn(0, 100))
            .putInt("cinema_gl_adaptive_amount", (glSurfaceView.renderer.adaptiveSharpnessAmount * 100f).toInt().coerceIn(0, 100))
            .putBoolean("assist_peaking_enabled", glSurfaceView.renderer.peakingEnabled)
            .putBoolean("assist_peaking_palette_v2", true)
            .putInt("assist_peaking_color", peakingColorIndex)
            .putInt("assist_peaking_strength", (glSurfaceView.renderer.peakingStrength * 100f).toInt().coerceIn(0, 100))
            .apply()
        updateCinemaChipStates()
    }

    private fun showCinemaSubmenu(kind: String, fromToolRail: Boolean = false) {
        closeExposureSlider()
        if (kind == "AF_SPEED" || kind == "FOCUS_LENGTH") {
            showAutofocusFixedSlider(kind)
            return
        }
        autofocusSliderPanel?.visibility = View.GONE
        // The shared side panel is also used for camera Kelvin choices, even while
        // the KAMERA ribbon (rather than CINEMA) is the active category.
        // Permanent left-rail tools are independent of the currently selected
        // ribbon group. The gear picker changes activeHudCategory, but must not
        // disable LUT/Peaking/Zebra/False-Color on the rail.
        if (!fromToolRail && activeHudCategory != 0 && !(kind == "KELVIN") &&
            !(kind == "PDMOVIE" && activeHudCategory == HUD_TAB_SETUP) &&
            !(kind == "GL-SHARPNESS" && activeHudCategory == HUD_TAB_SETUP) &&
            !(kind == "AF_SPEED" && activeHudCategory == 4) &&
            !(kind == "FOCUS_LENGTH" && activeHudCategory == 4)) return
        val panel = cinemaSidePanel ?: return
        val content = cinemaSideContent ?: return
        restoreCinemaPanelDefaultBounds(panel)
        // GL sharpness needs a little more room for its long German title and toggle label.
        // Keep this width local to this submenu; all other shared-panel menus stay compact.
        if (kind == "GL-SHARPNESS") {
            val root = panel.parent as? ViewGroup
            val availableWidth = ((root?.width ?: resources.displayMetrics.widthPixels) - toPixelUnits(16))
                .coerceAtLeast(toPixelUnits(1))
            panel.layoutParams = panel.layoutParams.apply {
                width = minOf(toPixelUnits(310), availableWidth)
                height = toPixelUnits(330)
            }
            panel.requestLayout()
        }

        if (kind == "PEAKING") {
            panel.layoutParams = panel.layoutParams.apply {
                height = toPixelUnits(340)
            }
            panel.requestLayout()
        }

        if (kind == "V-FALSECOLOR") {
            panel.layoutParams = panel.layoutParams.apply {
                height = toPixelUnits(330)
            }
            panel.requestLayout()
        }

        if (kind == "LUT") {
            panel.layoutParams = panel.layoutParams.apply {
                height = toPixelUnits(260)
            }
            panel.requestLayout()
        }

        panel.elevation = toPixelUnits(44).toFloat()
        cinemaSubmenuKind = kind
        val previousScrollY = cinemaSideScroll?.scrollY ?: 0
        content.removeAllViews()
        val german = setupPrefs.getString("language", "en") == "de"
        cinemaSubmenuTitle?.text = kind
        when (kind) {
            "PDMOVIE" -> {
                cinemaSubmenuTitle?.text = "PDMOVIE"
                addCinemaSwitch(if (german) "PDMOVIE EIN/AUS" else "PDMOVIE ON/OFF", pdmovieEnabled) { enabled ->
                    pdmovieEnabled = enabled
                    setupPrefs.edit().putBoolean("pdmovie_enabled", enabled).apply()
                    if (!enabled) {
                        pdmovieBle?.disconnect(); pdmovieAutoConnectAttempted = false
                        pdmovieManualOverride = false; pdmovieLidarActive = false
                        updatePdmoviePositionRange()
                    }
                    updatePdmovieFocusPanel(); rebuildSetupControls(); showCinemaSubmenu("PDMOVIE")
                }
                val calibrate = TextView(this).apply {
                    text = if (german) "KALIBRIEREN" else "CALIBRATE"
                    setTextColor(0xFFFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER_VERTICAL; setPadding(toPixelUnits(10), toPixelUnits(11), toPixelUnits(8), toPixelUnits(11))
                    setBackgroundColor(0xFF292929.toInt())
                    isEnabled = pdmovieEnabled
                    alpha = if (isEnabled) 1f else 0.35f
                    setOnClickListener { if (pdmovieBle?.isConnected == true) pdmovieBle?.calibrate() else showInfoMessage("REMOTE AIR ist noch nicht verbunden") }
                }
                content.addView(calibrate, LinearLayout.LayoutParams(-1, -2).apply { topMargin = toPixelUnits(4); bottomMargin = toPixelUnits(12) })
                val status = TextView(this).apply {
                    text = if (pdmovieBle?.isConnected == true) "REMOTE AIR verbunden" else if (pdmovieEnabled) "Suche automatisch nach REMOTE AIR …" else "PDMOVIE ausgeschaltet"
                    setTextColor(0xFFBFE8D0.toInt()); textSize = 12f
                    setPadding(toPixelUnits(4), toPixelUnits(5), toPixelUnits(4), toPixelUnits(7))
                }
                pdmovieStatusLabel = status
                content.addView(status)
                addCinemaSectionLabel(if (german) "A/B-FAHRGESCHWINDIGKEIT" else "A/B MOVE SPEED")
                val speedLabel = TextView(this).apply {
                    text = setupPrefs.getInt("pdmovie_focus_speed", 5).toString()
                    setTextColor(0xFFFFFFFF.toInt()); textSize = 12f
                }
                content.addView(speedLabel)
                val speed = SeekBar(this).apply {
                    minHeight = toPixelUnits(42)
                    setPadding(paddingLeft, toPixelUnits(10), paddingRight, toPixelUnits(10))
                    max = 14; progress = (setupPrefs.getInt("pdmovie_focus_speed", 5).coerceIn(1, 15) - 1).coerceIn(0, 14)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                            val v = value + 1; speedLabel.text = v.toString()
                            if (fromUser) { setupPrefs.edit().putInt("pdmovie_focus_speed", v).apply(); pdmovieBle?.setPositionUpdateSpeed(v); refreshPdmovieSpeedChip(v) }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) { refreshPdmovieSpeedChip((bar?.progress ?: 4) + 1) }
                    })
                }
                content.addView(speed, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = toPixelUnits(10) })
                // Focus-wheel limits are fixed internally; LIDAR AF can still use zero.
                if (pdmovieEnabled) requestPdmoviePermissionsAndScan(autoOnly = true)
            }
            "KELVIN" -> {
                if (!isKelvinControlAvailable()) {
                    refreshWhiteBalanceControl()
                    return
                }
                addCinemaSectionLabel(if (german) "MANUELLE FARBtemperatur" else "MANUAL COLOR TEMPERATURE")
                val values = (2500..10000 step 100).toList()
                values.forEach { kelvin ->
                    val label = "$kelvin K"
                    addCinemaOption(label, lastDisplayedKelvinChipValue == label) {
                        usbController.writeColorTemperature(kelvin) { ok ->
                            if (ok) {
                                usbController.readColorTemperature { actualKelvin ->
                                    if (actualKelvin != null) {
                                        val actualLabel = "$actualKelvin K"
                                        if (lastDisplayedKelvinChipValue != actualLabel) {
                                            chipKelvin.updateDisplayedValue(actualLabel, false)
                                            lastDisplayedKelvinChipValue = actualLabel
                                        }
                                        val wb = cameraDescs[CameraSettingCategory.WHITE_BALANCE]?.current
                                        if (wb != null && wb in PanasonicProtocolCatalog.whiteBalanceKelvinCodes) {
                                            infoWb.text = actualLabel
                                        }
                                        showCinemaSubmenu("KELVIN")
                                    } else {
                                        showInfoMessage(resolveLocalizedText("Camera did not return a Kelvin value", "Kamera hat keinen Kelvin-Wert zurückgemeldet"))
                                    }
                                }
                            } else {
                                showInfoMessage(resolveLocalizedText("Camera rejected the color temperature", "Kamera hat die Farbtemperatur abgelehnt"))
                            }
                        }
                    }
                }
            }
            "PEAKING" -> {
                addCinemaSectionLabel(if (german) "GL FOCUS PRECISION · SEHR PRÄZISE" else "GL FOCUS PRECISION · VERY PRECISE")
                addCinemaSectionLabel(if (german) "FUNKTIONEN" else "FUNCTIONS")
                addCinemaSwitch(if (german) "PEAKING" else "PEAKING", glSurfaceView.renderer.peakingEnabled) { enabled ->
                    glSurfaceView.renderer.peakingEnabled = enabled
                    if (enabled && peakingColorIndex < 0) peakingColorIndex = 0
                    if (peakingColorIndex >= 0) glSurfaceView.renderer.peakingColor = arrayOf(floatArrayOf(0f,1f,0f), floatArrayOf(1f,0f,0f), floatArrayOf(0f,0.5f,1f), floatArrayOf(1f,1f,1f))[peakingColorIndex]
                    saveAssistSettings(); glSurfaceView.requestRender(); showCinemaSubmenu("PEAKING")
                }
                addCinemaSectionLabel(if (german) "FARBEN" else "COLORS")
                addCinemaColorButtons(peakingColorIndex) { i ->
                    peakingColorIndex = i
                    glSurfaceView.renderer.peakingColor = arrayOf(floatArrayOf(0f,1f,0f), floatArrayOf(1f,0f,0f), floatArrayOf(0f,0.5f,1f), floatArrayOf(1f,1f,1f))[i]
                    glSurfaceView.renderer.peakingEnabled = true
                    saveAssistSettings(); glSurfaceView.requestRender(); showCinemaSubmenu("PEAKING")
                }
                addCinemaSectionLabel(if (german) "MARKIERUNGSSTÄRKE" else "PEAKING INTENSITY")
                val initialStrength = (glSurfaceView.renderer.peakingStrength * 100f).toInt().coerceIn(0, 100)
                val strengthLabel = TextView(this).apply {
                    text = "$initialStrength %"
                    setTextColor(0xFFFFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                }
                content.addView(strengthLabel, LinearLayout.LayoutParams(-1, toPixelUnits(26)))
                val strengthSlider = SeekBar(this).apply {
                    max = 100
                    progress = initialStrength
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                            strengthLabel.text = "$progress %"
                            glSurfaceView.renderer.peakingStrength = progress / 100f
                            if (fromUser) {
                                saveAssistSettings()
                                glSurfaceView.requestRender()
                            }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                        override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                    })
                }
                content.addView(strengthSlider, LinearLayout.LayoutParams(-1, toPixelUnits(44)))
            }
            "GL-SHARPNESS" -> {
                cinemaSubmenuTitle?.text = if (german) "GL-SCHÄRFEOPTIMIERUNG" else "GL-SHARPNESS"
                addCinemaSectionLabel(if (german) "FUNKTION" else "FUNCTION")
                addCinemaSwitch(if (german) "GL-SCHÄRFEOPTIMIERUNG EIN/AUS" else "GL SHARPNESS ON/OFF", glSurfaceView.renderer.glSharpnessEnabled) { enabled ->
                    glSurfaceView.renderer.glSharpnessEnabled = enabled
                    saveCinemaSettings()
                    updateGlSharpnessSetupChip()
                    glSurfaceView.requestRender()
                    showCinemaSubmenu("GL-SHARPNESS")
                }

                fun addSharpnessSlider(label: String, initial: Int, update: (Int) -> Unit) {
                    addCinemaSectionLabel(label)
                    val valueLabel = TextView(this).apply {
                        text = "$initial %"
                        setTextColor(0xFFFFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        gravity = Gravity.CENTER
                    }
                    content.addView(valueLabel, LinearLayout.LayoutParams(-1, toPixelUnits(26)))
                    val seek = SeekBar(this).apply {
                        max = 100
                        progress = initial
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                                valueLabel.text = "$progress %"
                                update(progress)
                                if (fromUser) {
                                    saveCinemaSettings()
                                    glSurfaceView.requestRender()
                                }
                            }
                            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                        })
                    }
                    content.addView(seek, LinearLayout.LayoutParams(-1, toPixelUnits(42)))
                }

                addSharpnessSlider(
                    if (german) "GPU-UNSHARP-MASK" else "GPU UNSHARP MASK",
                    (glSurfaceView.renderer.unsharpMaskAmount * 100f).toInt()
                ) { glSurfaceView.renderer.unsharpMaskAmount = it / 100f }
                addSharpnessSlider(
                    if (german) "ADAPTIVE SCHÄRFUNG" else "ADAPTIVE SHARPENING",
                    (glSurfaceView.renderer.adaptiveSharpnessAmount * 100f).toInt()
                ) { glSurfaceView.renderer.adaptiveSharpnessAmount = it / 100f }

            }
            "SCOPE" -> { /* SCOPE is a direct ON/OFF chip; no submenu. */ }
            "LUT" -> {
                addCinemaSectionLabel("LUT")
                addCinemaSwitch(if (german) "LUT EIN/AUS" else "LUT ON/OFF", glSurfaceView.renderer.lutEnabled) { enabled ->
                    glSurfaceView.renderer.lutEnabled = enabled
                    saveCinemaSettings(); updateRenderModeForZebras(); glSurfaceView.requestRender(); showCinemaSubmenu("LUT")
                }
                addCinemaOption(if (german) "LUT LADEN" else "LOAD LUT", false) { openColorCubeBrowser() }
                addCinemaSectionLabel(if (german) "VERGLEICH" else "COMPARISON")
                addCinemaSwitch(if (german) "TEILBILD" else "SPLIT VIEW", glSurfaceView.renderer.splitWipeEnabled) { enabled ->
                    glSurfaceView.renderer.splitWipeEnabled = enabled
                    saveCinemaSettings(); updateRenderModeForZebras(); glSurfaceView.requestRender(); showCinemaSubmenu("LUT")
                }
            }
            "V-FALSECOLOR" -> {
                addCinemaSectionLabel("V-FALSECOLOR")
                addCinemaSwitch(if (german) "V-FALSECOLOR EIN/AUS" else "V-FALSECOLOR ON/OFF", glSurfaceView.renderer.vFalseColorEnabled) { enabled ->
                    glSurfaceView.renderer.vFalseColorEnabled = enabled
                    if (enabled) selectCameraVLogProfile()
                    saveCinemaSettings(); updateIreLegend(); updateRenderModeForZebras(); glSurfaceView.requestRender(); showCinemaSubmenu("V-FALSECOLOR")
                }
                addCinemaSectionLabel(if (german) "FARB-SKALA POSITION" else "COLOR SCALE POSITION")
                val positionNames = if (german) arrayOf("OBEN", "UNTEN", "LINKS · VERTIKAL", "RECHTS · VERTIKAL")
                    else arrayOf("TOP", "BOTTOM", "LEFT · VERTICAL", "RIGHT · VERTICAL")
                val positions = FalseColorLegendPosition.values()
                val selectedPosition = setupPrefs.getInt("v_false_color_legend_position", 1).coerceIn(0, positions.lastIndex)
                for (i in positions.indices) addCinemaOption(positionNames[i], selectedPosition == i) {
                    setupPrefs.edit().putInt("v_false_color_legend_position", i).apply()
                    updateIreLegend()
                    // Tool-rail submenus are independent of the active HUD ribbon.
                    // Keep that context while rebuilding so the selection checkmark updates immediately.
                    showCinemaSubmenu("V-FALSECOLOR", fromToolRail = true)
                }
            }
            "ZEBRAS" -> {
                addCinemaSectionLabel("ZEBRAS")
                addCinemaSwitch(if (german) "ZEBRAS EIN/AUS" else "ZEBRAS ON/OFF", glSurfaceView.renderer.zebra1Enabled) { enabled ->
                    glSurfaceView.renderer.zebra1Enabled = enabled
                    saveCinemaSettings(); updateRenderModeForZebras(); glSurfaceView.requestRender(); showCinemaSubmenu("ZEBRAS")
                }
                addCinemaSectionLabel(if (german) "SCHWELLWERT" else "THRESHOLD")
                val valueLabel = TextView(this).apply {
                    text = "${glSurfaceView.renderer.zebra1Threshold.toInt()} %"
                    setTextColor(0xFFFFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                }
                content.addView(valueLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(28)))
                val seek = SeekBar(this).apply {
                    max = 30
                    progress = (glSurfaceView.renderer.zebra1Threshold.toInt() - 70).coerceIn(0, 30)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                            val threshold = (70 + progress).toFloat()
                            glSurfaceView.renderer.zebra1Threshold = threshold
                            valueLabel.text = "${threshold.toInt()} %"
                            if (fromUser) { saveCinemaSettings(); glSurfaceView.requestRender() }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) {}
                    })
                }
                content.addView(seek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(42)))
            }
        }
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        armControlPanelAutoClose(panel)
        if (!setupPrefs.contains("cinema_panel_x_v3") || !setupPrefs.contains("cinema_panel_y_v3")) {
            panel.post {
                val root = panel.parent as? View ?: return@post
                val maxX = (root.width - panel.width).coerceAtLeast(0)
                val maxY = (root.height - panel.height).coerceAtLeast(0)
                val topBarBottom = root.findViewById<View>(R.id.topTelemetryBar)?.bottom ?: 0
                val bottomHudTop = root.findViewById<View>(R.id.hudContainer)?.top ?: root.height
                val usableTop = (topBarBottom + toPixelUnits(8)).coerceAtMost(root.height)
                val usableBottom = (bottomHudTop - toPixelUnits(8)).coerceAtLeast(usableTop)
                panel.x = maxX / 2f
                panel.y = (usableTop + ((usableBottom - usableTop - panel.height).coerceAtLeast(0) / 2f)).coerceIn(0f, maxY.toFloat())
            }
        }
        cinemaSideScroll?.post {
            val scroll = cinemaSideScroll ?: return@post
            val maxScroll = (content.height - scroll.height).coerceAtLeast(0)
            scroll.scrollTo(0, previousScrollY.coerceIn(0, maxScroll))
        }
    }


    /** A/B motor speed uses the same compact fixed-bottom slider as camera controls. */
    private fun showAutofocusFixedSlider(kind: String) {
        val isFocusLength = kind == "FOCUS_LENGTH"
        if ((kind != "AF_SPEED" && !isFocusLength) || activeHudCategory != 4 || !pdmovieEnabled) return
        if (autofocusSliderKind == kind && autofocusSliderPanel?.visibility == View.VISIBLE) {
            autofocusSliderPanel?.visibility = View.GONE
            autofocusSliderKind = null
            cinemaSubmenuKind = null
            return
        }
        cinemaSubmenuKind = kind
        cinemaSidePanel?.visibility = View.GONE
        val root = findViewById<FrameLayout>(android.R.id.content)
        var panel = autofocusSliderPanel
        if (panel == null) {
            panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(toPixelUnits(18), 0, toPixelUnits(18), 0); isClickable = false
                elevation = toPixelUnits(10).toFloat()
            }
            val value = TextView(this).apply {
                setTextColor(android.graphics.Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD); gravity = Gravity.CENTER
                setShadowLayer(toPixelUnits(3).toFloat(), 0f, 0f, 0xCC000000.toInt()); includeFontPadding = false
            }
            val seek = SeekBar(this).apply { minHeight = toPixelUnits(48) }
            panel.addView(value, LinearLayout.LayoutParams(-1, toPixelUnits(34)))
            panel.addView(seek, LinearLayout.LayoutParams(toPixelUnits(355), toPixelUnits(58)))
            root.addView(panel, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            autofocusSliderPanel = panel; autofocusSliderValue = value; autofocusSlider = seek
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionAutofocusSlider() }
        }
        autofocusSliderKind = kind
        val current = when {
            isFocusLength -> setupPrefs.getInt("pdmovie_focus_length", 180).coerceIn(90, 360)
            else -> setupPrefs.getInt("pdmovie_focus_speed", 5).coerceIn(1, 15)
        }
        autofocusSliderValue?.text = if (isFocusLength) "${current}°" else current.toString()
        autofocusSlider?.apply {
            // This SeekBar instance is reused for BOTH controls. Detach the previous
            // listener before restoring the newly opened control's value; otherwise
            // assigning progress can invoke the old listener and overwrite the other
            // control's stored value/readout when the slider is reopened.
            setOnSeekBarChangeListener(null)
            min = 0
            max = if (isFocusLength) 270 else 14
            progress = if (isFocusLength) current - 90 else current - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    val selected = if (isFocusLength) value + 90 else value + 1
                    autofocusSliderValue?.text = if (isFocusLength) "${selected}°" else selected.toString()
                    if (fromUser && isFocusLength) {
                        setupPrefs.edit().putInt("pdmovie_focus_length", selected).apply()
                        pdmovieGlassWheel?.focusLengthDegrees = selected
                        pdmovieFocusLengthChip?.updateDisplayedValue("${selected}°", pdmovieEnabled, 0xFF2388FF.toInt())
                    } else if (fromUser && !isFocusLength) {
                        setupPrefs.edit().putInt("pdmovie_focus_speed", selected).apply()
                        pdmovieBle?.setPositionUpdateSpeed(selected)
                        refreshPdmovieSpeedChip(selected)
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (!isFocusLength) {
                        refreshPdmovieSpeedChip((bar?.progress ?: 4) + 1)
                    }
                }
            })
        }
        panel.visibility = View.VISIBLE; panel.bringToFront(); positionAutofocusSlider(); armControlPanelAutoClose(panel)
    }

    private fun positionAutofocusSlider() {
        val panel = autofocusSliderPanel ?: return
        val params = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        val bottomHud = if (::hudContainer.isInitialized && hudContainer.visibility == View.VISIBLE) hudContainer.height else 0
        val desired = bottomHud + toPixelUnits(2)
        if (params.bottomMargin != desired) { params.bottomMargin = desired; panel.layoutParams = params }
    }

    private fun updateIreLegend() {
        if (!::ireLegendBar.isInitialized || !::glSurfaceView.isInitialized) return

        val enabled = glSurfaceView.renderer.vFalseColorEnabled
        ireLegendBar.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) return

        // Keep the labels and colors in lockstep with the V-Log exposure bands in the GL shader.
        val labels = arrayOf("≤−4", "−3", "−2", "−1", "−½", "0", "+½", "+1", "+2", "+3", "≥+4")
        val colors = intArrayOf(
            0xFF09061F.toInt(), 0xFF14297A.toInt(), 0xFF0D7AB8.toInt(),
            0xFF11AD8F.toInt(), 0xFF52C753.toInt(), 0xFFD1D1B8.toInt(),
            0xFFF5C735.toInt(), 0xFFF56E1F.toInt(), 0xFFD12A2A.toInt(),
            0xFFD12A79.toInt(), 0xFFD900B8.toInt()
        )
        val mode = FalseColorLegendPosition.values()[setupPrefs
            .getInt("v_false_color_legend_position", 1)
            .coerceIn(0, FalseColorLegendPosition.values().lastIndex)]
        val vertical = mode == FalseColorLegendPosition.LEFT || mode == FalseColorLegendPosition.RIGHT
        val orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        if (ireLegendBar.childCount != labels.size || ireLegendBar.orientation != orientation) {
            ireLegendBar.removeAllViews()
            ireLegendBar.orientation = orientation
            labels.forEachIndexed { index, label ->
                val cell = TextView(this).apply {
                    text = label
                    setTextColor(if (index == 5) 0xFF151515.toInt() else 0xFFFFFFFF.toInt())
                    setBackgroundColor((colors[index] and 0x00FFFFFF) or 0xD8000000.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (vertical) 7f else 8f)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setPadding(toPixelUnits(1), toPixelUnits(1), toPixelUnits(1), toPixelUnits(1))
                }
                val childParams = if (vertical) {
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                } else {
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                }
                ireLegendBar.addView(cell, childParams)
            }
        }

        val root = ireLegendBar.parent as? FrameLayout ?: return
        if (root.width <= 0 || root.height <= 0 || glSurfaceView.width <= 0 || glSurfaceView.height <= 0) {
            glSurfaceView.post { updateIreLegend() }
            return
        }

        // Calculate all coordinates relative to the preview's real on-screen rectangle.
        val rootScreen = IntArray(2)
        val previewScreen = IntArray(2)
        root.getLocationOnScreen(rootScreen)
        glSurfaceView.getLocationOnScreen(previewScreen)
        val previewLeft = previewScreen[0] - rootScreen[0]
        val previewTop = previewScreen[1] - rootScreen[1]
        val previewRight = previewLeft + glSurfaceView.width
        val previewBottom = previewTop + glSurfaceView.height
        val gap = (resources.displayMetrics.density * 3.78f).roundToInt() // 1 mm
        val barWidth = if (vertical) toPixelUnits(30) else (previewRight - previewLeft - 2 * gap).coerceAtLeast(1)
        val barHeight = if (vertical) (previewBottom - previewTop - 2 * gap).coerceAtLeast(1) else toPixelUnits(22)

        var x = when (mode) {
            FalseColorLegendPosition.RIGHT -> previewRight - gap - barWidth
            else -> previewLeft + gap
        }
        var y = when (mode) {
            FalseColorLegendPosition.TOP -> previewTop + gap
            FalseColorLegendPosition.BOTTOM -> previewBottom - gap - barHeight
            else -> previewTop + gap
        }

        if (mode == FalseColorLegendPosition.BOTTOM) {
            // The horizontal scale must sit above any visible bottom-corner control.
            val obstacles = buildList {
                if (::scopeDockView.isInitialized && scopeDockView.compactHistogram && scopeDockView.isShown) add(scopeDockView)
                if (::btnCamRec.isInitialized && btnCamRec.isShown) add(btnCamRec)
            }
            val obstacleTop = obstacles.mapNotNull { view ->
                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                val left = loc[0] - rootScreen[0]
                val right = left + view.width
                val top = loc[1] - rootScreen[1]
                val bottom = top + view.height
                val lowerControlBand = previewBottom - maxOf(view.height, toPixelUnits(72))
                if (right > previewLeft && left < previewRight && bottom >= lowerControlBand) top else null
            }.minOrNull()
            if (obstacleTop != null) y = minOf(y, obstacleTop - gap - barHeight)
        }

        // A visible obstacle never moves the scale outside the LiveView white frame.
        x = x.coerceIn(previewLeft + gap, (previewRight - gap - barWidth).coerceAtLeast(previewLeft + gap))
        y = y.coerceIn(previewTop + gap, (previewBottom - gap - barHeight).coerceAtLeast(previewTop + gap))

        if (::btnCamRec.isInitialized) {
            val recLp = btnCamRec.layoutParams as? FrameLayout.LayoutParams
            if (recLp != null) {
                // REC belongs to the PDMOVIE wheel's fixed horizontal axis whenever
                // the optional focus panel is visible. A right-side False Color legend
                // must never push REC away from that axis or make the wheel appear shifted.
                // Without PDMOVIE, keep the legacy behavior of reserving room for the
                // right-side legend. Always restore the normal 49dp anchor in every
                // other mode so a previous legend position cannot leave a stale offset.
                val focusPanelVisible = pdmovieFocusPanel?.let {
                    it.visibility == View.VISIBLE && it.isShown
                } == true
                val defaultRecEndMargin = toPixelUnits(30)
                val desiredEndMargin = if (
                    vertical && mode == FalseColorLegendPosition.RIGHT && !focusPanelVisible
                ) {
                    val reservedRight = previewRight - gap - barWidth - gap
                    (root.width - reservedRight).coerceAtLeast(0)
                } else {
                    defaultRecEndMargin
                }
                if (recLp.marginEnd != desiredEndMargin) {
                    recLp.marginEnd = desiredEndMargin
                    btnCamRec.layoutParams = recLp
                }
            }
        }

        val lp = ireLegendBar.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(barWidth, barHeight)
        val changed = lp.width != barWidth || lp.height != barHeight ||
            lp.leftMargin != x || lp.topMargin != y || lp.gravity != (Gravity.TOP or Gravity.START)
        if (changed) {
            lp.width = barWidth
            lp.height = barHeight
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = x
            lp.topMargin = y
            lp.rightMargin = 0
            lp.bottomMargin = 0
            ireLegendBar.layoutParams = lp
        }
        ireLegendBar.setBackgroundColor(0x66000000)
        ireLegendBar.elevation = 0f
        ireLegendBar.translationZ = 0f
    }

    private fun updateRenderModeForZebras() {
        glSurfaceView.renderMode = if (glSurfaceView.renderer.zebra1Enabled || glSurfaceView.renderer.vFalseColorEnabled || glSurfaceView.renderer.lutEnabled)
            GLSurfaceView.RENDERMODE_CONTINUOUSLY else GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    /** Saves the current Cinema assist configuration for the next app launch. */
    private fun saveAssistSettings() {
        // Keep the ribbon status indicators aligned with the current CINEMA chip order.
        updateCinemaChipStates()
        val parentView = scopeDockView.parent as? View
        val normalizedX = if (parentView != null && parentView.width > scopeDockView.width)
            (scopeDockView.x / (parentView.width - scopeDockView.width).toFloat()).coerceIn(0f, 1f) else 0.5f
        val normalizedY = if (parentView != null && parentView.height > scopeDockView.height)
            (scopeDockView.y / (parentView.height - scopeDockView.height).toFloat()).coerceIn(0f, 1f) else 0.5f
        setupPrefs.edit()
            .putBoolean("assist_peaking_enabled", glSurfaceView.renderer.peakingEnabled)
            .putBoolean("assist_peaking_palette_v2", true)
            .putInt("assist_peaking_color", peakingColorIndex)
            .putInt("assist_peaking_strength", (glSurfaceView.renderer.peakingStrength * 100f).toInt().coerceIn(0, 100))
            .putInt("assist_scope_type", scopeTypeIndex)
            .putInt("assist_scope_size", scopeSizeIndex)
            .putBoolean("assist_scope_enabled", scopeDockView.scopeEnabled)
            .putBoolean("assist_scope_mini_histogram", scopeDockView.compactHistogram)
            .putFloat("assist_scope_opacity", scopeDockView.scopeOpacity)
            .putInt("assist_scope_width_px", scopeDockView.width)
            .putInt("assist_scope_height_px", scopeDockView.height)
            .putFloat("assist_scope_x", normalizedX)
            .putFloat("assist_scope_y", normalizedY)
            .apply()
    }

    /** Keeps every Scope mode and resize operation strictly inside the visible LiveView frame. */
    private fun clampScopeToPreview() {
        if (!::scopeDockView.isInitialized || !::glSurfaceView.isInitialized) return
        val root = scopeDockView.parent as? View ?: return
        if (root.width <= 0 || root.height <= 0 || glSurfaceView.width <= 0 || glSurfaceView.height <= 0) return
        val left = glSurfaceView.x.coerceIn(0f, root.width.toFloat())
        val top = glSurfaceView.y.coerceIn(0f, root.height.toFloat())
        val right = (glSurfaceView.x + glSurfaceView.width).coerceAtMost(root.width.toFloat())
        val bottom = (glSurfaceView.y + glSurfaceView.height).coerceAtMost(root.height.toFloat())
        val maxWidth = (right - left).toInt().coerceAtLeast(1)
        val maxHeight = (bottom - top).toInt().coerceAtLeast(1)
        val width = scopeDockView.width.takeIf { it > 0 }
            ?: scopeDockView.layoutParams.width.takeIf { it > 0 } ?: maxWidth
        val height = scopeDockView.height.takeIf { it > 0 }
            ?: scopeDockView.layoutParams.height.takeIf { it > 0 } ?: maxHeight
        val safeWidth = width.coerceAtLeast(1).coerceAtMost(maxWidth)
        val safeHeight = height.coerceAtLeast(1).coerceAtMost(maxHeight)
        if (safeWidth != scopeDockView.layoutParams.width || safeHeight != scopeDockView.layoutParams.height) {
            scopeDockView.layoutParams = scopeDockView.layoutParams.apply { this.width = safeWidth; this.height = safeHeight }
        }
        val minX = left
        val minY = top
        val maxX = (right - safeWidth).coerceAtLeast(minX)
        val maxY = (bottom - safeHeight).coerceAtLeast(minY)
        scopeDockView.x = scopeDockView.x.coerceIn(minX, maxX)
        scopeDockView.y = scopeDockView.y.coerceIn(minY, maxY)
    }

    /** Restores the user's saved free-form scope position; no automatic docking or snapping. */
    private fun restoreScopePlacement() {
        scopeDockView.post {
            val parentView = scopeDockView.parent as? View ?: return@post
            if (scopeDockView.compactHistogram) {
                dockMiniHistogram()
                return@post
            }

            val maxPreviewWidth = glSurfaceView.width.coerceAtLeast(1)
            val maxPreviewHeight = glSurfaceView.height.coerceAtLeast(1)
            val savedWidth = setupPrefs.getInt("assist_scope_width_px", 0).coerceAtMost(maxPreviewWidth)
            val savedHeight = setupPrefs.getInt("assist_scope_height_px", 0).coerceAtMost(maxPreviewHeight)
            if (savedWidth > 0 && savedHeight > 0) {
                scopeDockView.layoutParams = scopeDockView.layoutParams.apply { width = savedWidth; height = savedHeight }
            }
            if (parentView.width <= scopeDockView.width || parentView.height <= scopeDockView.height) return@post
            val hasSavedPosition = setupPrefs.contains("assist_scope_x") && setupPrefs.contains("assist_scope_y")
            val xFraction = if (hasSavedPosition) setupPrefs.getFloat("assist_scope_x", 0.5f).coerceIn(0f, 1f) else 0.5f
            val yFraction = if (hasSavedPosition) setupPrefs.getFloat("assist_scope_y", 0.5f).coerceIn(0f, 1f) else 0.5f
            val previewLeft = glSurfaceView.x.coerceIn(0f, parentView.width.toFloat())
            val previewTop = glSurfaceView.y.coerceIn(0f, parentView.height.toFloat())
            val previewRight = (glSurfaceView.x + glSurfaceView.width).coerceAtMost(parentView.width.toFloat())
            val previewBottom = (glSurfaceView.y + glSurfaceView.height).coerceAtMost(parentView.height.toFloat())
            val minX = previewLeft
            val minY = previewTop
            val maxX = (previewRight - scopeDockView.width).coerceAtLeast(minX)
            val maxY = (previewBottom - scopeDockView.height).coerceAtLeast(minY)
            scopeDockView.x = (minX + xFraction * (maxX - minX)).coerceIn(minX, maxX)
            scopeDockView.y = (minY + yFraction * (maxY - minY)).coerceIn(minY, maxY)
            clampScopeToPreview()
        }
    }

    /**
     * Restores the full-size Scope to its dedicated layer between the camera
     * preview overlays and the regular HUD. The compact histogram stays at a low
     * elevation and never changes sibling order, so no bringToFront reversal is needed.
     */
    private fun restoreNormalScopeLayer() {
        if (!::scopeDockView.isInitialized) return
        val root = scopeDockView.parent as? FrameLayout ?: return

        // Keep the normal Scope above the GLSurfaceView, but below later HUD siblings.
        scopeDockView.elevation = 0f
        scopeDockView.translationZ = 0f
        val firstHudSibling = root.findViewById<View>(R.id.statusText)
        val targetIndex = firstHudSibling?.let { root.indexOfChild(it) } ?: -1
        if (targetIndex >= 0 && root.indexOfChild(scopeDockView) != targetIndex - 1) {
            root.removeView(scopeDockView)
            root.addView(scopeDockView, targetIndex.coerceAtMost(root.childCount))
        }
        scopeDockView.invalidate()
    }

    /** Places the mini histogram inside the LiveView frame with a constant 1 mm inset. */
    private fun dockMiniHistogram() {
        if (!::scopeDockView.isInitialized) return
        val root = scopeDockView.parent as? FrameLayout ?: return
        // Left-side tools (Zebras, LUT, V-False-Color, etc.) can hide the bottom
        // ribbon without going through applyLiveViewControlLayout(). Observe the
        // complete preview container so the mini histogram follows the *current*
        // visible bottom edge for every overlay transition, not just menu toggles.
        if (!miniHistogramLayoutObserverAttached) {
            root.viewTreeObserver.addOnGlobalLayoutListener {
                if (::scopeDockView.isInitialized && scopeDockView.compactHistogram &&
                    scopeDockView.visibility == View.VISIBLE) {
                    positionMiniHistogramInsidePreview()
                }
            }
            miniHistogramLayoutObserverAttached = true
        }
        val density = resources.displayMetrics.density
        val widthPx = (135f * density).toInt()
        val heightPx = (61f * density).toInt()
        scopeDockView.layoutParams = scopeDockView.layoutParams.apply { width = widthPx; height = heightPx }
        scopeDockView.visibility = View.VISIBLE
        // Above the GL preview only; the permanent icon rail (48dp) and drawers (18/44dp)
        // must always stay visually in front of this compact histogram.
        scopeDockView.elevation = toPixelUnits(2).toFloat()
        scopeDockView.translationZ = 0f
        root.post {
            positionMiniHistogramInsidePreview()
            scopeDockView.invalidate()
            saveAssistSettings()
        }
    }

    /** Applies the selected display dimensions to the floating scope panel. */
    private fun applyScopeDimensions(size: ScopePanelSize) {
        scopeDockView.scopeSize = size
        val screenDensity = resources.displayMetrics.density
        val previewWidth = glSurfaceView.width.takeIf { it > 0 } ?: (scopeDockView.parent as? View)?.width ?: 0
        val previewHeight = glSurfaceView.height.takeIf { it > 0 } ?: (scopeDockView.parent as? View)?.height ?: 0
        val requestedWidth = (size.widthDp * screenDensity).toInt()
        val requestedHeight = (size.heightDp * screenDensity).toInt()
        val safeWidth = (previewWidth - toPixelUnits(8)).coerceAtLeast(toPixelUnits(1))
        val safeHeight = (previewHeight - toPixelUnits(8)).coerceAtLeast(toPixelUnits(1))
        val scale = minOf(1f, safeWidth.toFloat() / requestedWidth.coerceAtLeast(1), safeHeight.toFloat() / requestedHeight.coerceAtLeast(1))
        val lp = scopeDockView.layoutParams
        lp.width = (requestedWidth * scale).toInt().coerceAtLeast(1)
        lp.height = (requestedHeight * scale).toInt().coerceAtLeast(1)
        scopeDockView.layoutParams = lp
        scopeDockView.post { clampScopeToPreview() }
    }

    /** Selects the Panasonic V-Log photo style when V-FalseColor is enabled. */
    private fun selectCameraVLogProfile() {
        // If the camera is not connected yet, the USB-connected callback applies V-Log automatically.
        if (!usbController.isConnected) return
        val current = cameraDescs[CameraSettingCategory.PHOTO_STYLE]?.current
        if (current == 40) return
        usbController.writeCameraSetting(CameraSettingCategory.PHOTO_STYLE, 40) { ok, newDesc ->
            if (newDesc != null) cameraDescs[CameraSettingCategory.PHOTO_STYLE] = newDesc
            val selected = newDesc?.current ?: if (ok) 40 else current
            if (selected != null) {
                updateCameraChipValue(CameraSettingCategory.PHOTO_STYLE, CameraSettingCategory.PHOTO_STYLE.describeCameraSetting(selected))
                setStatusFieldValue(CameraSettingCategory.PHOTO_STYLE, selected)
            }
            if (!ok) showInfoMessage("V-Log konnte an der Kamera nicht automatisch aktiviert werden.")
        }
    }

    // ---------------------------------------------------------------- Camera settings

    /** Keeps the selected photo profile in the top INFO bar, not inside its menu button. */
    private fun updateCameraChipValue(kind: CameraSettingCategory, value: String) {
        val displayed = if (kind == CameraSettingCategory.PHOTO_STYLE) {
            resolveLocalizedText("SELECT", "AUSWAHL")
        } else {
            value
        }
        cameraChips[kind]?.updateDisplayedValue(displayed, false)
    }

    /** Loads a setting descriptor on first access, then opens its existing submenu. */
    private val pendingCameraSettingReads = HashSet<CameraSettingCategory>()

    private fun loadCameraSettingBeforeOpening(kind: CameraSettingCategory) {
        if (!usbController.isConnected) {
            showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            return
        }
        if (!pendingCameraSettingReads.add(kind)) return
        usbController.readCameraConfiguration(listOf(kind)) { result ->
            pendingCameraSettingReads.remove(kind)
            cameraDescs.putAll(result)
            val descriptor = result[kind]
            if (descriptor != null && descriptor.allowed.isNotEmpty()) {
                updateCameraChipValue(kind, kind.describeCameraSetting(descriptor.current))
                setStatusFieldValue(kind, descriptor.current)
                showCameraSettingSubmenu(kind, descriptorFresh = true)
            } else {
                showInfoMessage("${kind.label}: keine gültigen Werte von der Kamera (Moduswahl prüfen)")
            }
        }
    }

    /** Reloads the editable camera settings after a connection or property update. */
    private fun reloadCameraControls() {
        if (!usbController.isConnected) return
        usbController.readCameraConfiguration(CameraSettingCategory.values().toList()) { result ->
            cameraDescs.putAll(result)
            for ((kind, chip) in cameraChips) {
                val desc = cameraDescs[kind]
                updateCameraChipValue(kind, if (desc != null) kind.describeCameraSetting(desc.current) else "-")
                if (desc != null) setStatusFieldValue(kind, desc.current)
            }
            refreshWhiteBalanceControl()
        }
    }

    /** Builds the consistent in-app option list for BILDAUFBAU controls. */
    private fun showFramingSubmenu(title: String, options: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
        val panel = cinemaSidePanel ?: return
        val content = cinemaSideContent ?: return
        restoreCinemaPanelDefaultBounds(panel)
        cinemaSubmenuKind = "FRAMING_$title"
        cinemaSubmenuTitle?.text = title
        cinemaSubmenuTitle?.gravity = Gravity.CENTER_VERTICAL
        content.removeAllViews()
        addCinemaSectionLabel("BILDAUFBAU · AUSWAHL")
        options.forEachIndexed { index, label ->
            addCinemaOption(label, index == selectedIndex) {
                onSelect(index)
                showFramingSubmenu(title, options, index, onSelect)
            }
        }
        panel.visibility = View.VISIBLE
        panel.bringToFront()
    }

    /** Builds the CAMERA quality submenu from the enumeration advertised by the camera. */
    private fun showMovieQualitySubmenu(
        chip: MonitorActionChip,
        show8Bit: Boolean? = null,
        browseAllIntra: Boolean? = null,
        formatFilter: String = "ALL"
    ) {
        closeExposureSlider()
        if (!usbController.isConnected) {
            showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            return
        }
        val panel = cinemaSidePanel ?: return
        val content = cinemaSideContent ?: return
        cinemaSubmenuKind = "CAMERA_VIDEO_QUALITY"
        cinemaSubmenuTitle?.text = resolveLocalizedText("REC-QUALITY", "AUFNAHMEQUALITÄT")
        cinemaSubmenuTitle?.gravity = Gravity.CENTER
        content.removeAllViews()
        configureMovieQualityPanel(panel)
        addCinemaSectionLabel(resolveLocalizedText("Reading camera modes …", "Lese Kameramodi …"))
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        // Recording-quality lists can be long and are commonly browsed by scrolling.
        // Do not auto-hide this submenu while the user is reading the available formats.
        controlPanelHandler.removeCallbacks(controlPanelAutoClose)

        val renderQualityModes: (Int?, List<Int>, String) -> Unit = renderQualityModes@ { current, codes, detail ->
            selectedMovieQualityCode = current
            if (browseAllIntra != null) movieQualityBrowseAllIntra = browseAllIntra
            else if (movieQualityBrowseAllIntra == null || formatFilter == "ALL") {
                // On a fresh menu opening, the camera's current enum is authoritative.
                movieQualityBrowseAllIntra = null
            }
            movieQualityFormatFilter = formatFilter
            content.removeAllViews()
            val qualityColumns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setBackgroundColor(0x00000000)
            }
            val leftColumnContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(toPixelUnits(2), 0, toPixelUnits(6), 0) }
            val rightColumnContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(toPixelUnits(6), 0, toPixelUnits(2), 0) }
            fun makeQualityColumn(inner: LinearLayout): android.widget.ScrollView = android.widget.ScrollView(this).apply {
                isFillViewport = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalScrollBarEnabled = true
                setBackgroundColor(0x00000000)
                addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            val leftColumnScroll = makeQualityColumn(leftColumnContent)
            val rightColumnScroll = makeQualityColumn(rightColumnContent)
            qualityColumns.addView(leftColumnScroll, LinearLayout.LayoutParams(0, toPixelUnits(280), 0.42f))
            val columnDivider = View(this).apply { setBackgroundColor(0xFF454545.toInt()) }
            qualityColumns.addView(columnDivider, LinearLayout.LayoutParams(toPixelUnits(1), toPixelUnits(280)))
            qualityColumns.addView(rightColumnScroll, LinearLayout.LayoutParams(0, toPixelUnits(280), 0.58f))
            content.addView(qualityColumns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(280)))
            cinemaSideContent = leftColumnContent
            // Camera-confirmed mappings supplied by the user for NTSC and PAL.
            // Keep confirmed labels for the four normal mode families. Optional S5
            // formats are gated independently below by their own live enum values.
            val labels = mutableMapOf(
                    // Pixel/Pixel NTSC - 8-Bit and 10-Bit modes
                    0x0095 to Triple("4K · 4:2:0 · 8-Bit · 30p", "4K 420 8Bit 30p", 40),
                    0x0097 to Triple("4K · 4:2:0 · 8-Bit · 24p", "4K 420 8Bit 24p", 41),
                    0x0099 to Triple("FHD · 4:2:0 · 8-Bit · 60p", "FHD 420 8Bit 60p", 50),
                    0x009C to Triple("FHD · 4:2:0 · 8-Bit · 30p", "FHD 420 8Bit 30p", 51),
                    0x00A2 to Triple("FHD · 4:2:0 · 8-Bit · 24p", "FHD 420 8Bit 24p", 52),
                    0x0143 to Triple("C4K · 4:2:2 · 10-Bit · 24p", "C4K 422 10Bit 24p", 10),
                    0x0144 to Triple("C4K · 4:2:0 · 8-Bit · 24p", "C4K 420 8Bit 24p", 13),
                    0x0148 to Triple("4K · 4:2:0 · 8-Bit · 60p", "4K 420 8Bit 60p", 42),
                    0x0149 to Triple("4K · 4:2:2 · 10-Bit · 30p", "4K 422 10Bit 30p", 20),
                    0x014B to Triple("4K · 4:2:2 · 10-Bit · 24p", "4K 422 10Bit 24p", 21),
                    0x015B to Triple("FHD · 4:2:2 · 10-Bit · 60p", "FHD 422 10Bit 60p", 32),
                    0x015D to Triple("FHD · 4:2:2 · 10-Bit · 30p", "FHD 422 10Bit 30p", 30),
                    0x015F to Triple("FHD · 4:2:2 · 10-Bit · 24p", "FHD 422 10Bit 24p", 31),
                    0x017F to Triple("C4K · 4:2:0 · 8-Bit · 60p", "C4K 420 8Bit 60p", 15),
                    0x0180 to Triple("C4K · 4:2:0 · 8-Bit · 30p", "C4K 420 8Bit 30p", 14),
                    0x0181 to Triple("C4K · 4:2:2 · 10-Bit · 30p", "C4K 422 10Bit 30p", 11),
                    0x01B4 to Triple("4K · 4:2:0 · 10-Bit · 60p", "4K 420 10Bit 60p", 22),
                    // Camera-unlocked S5 modes (normal recording family; confirmed/reported by user).
                    0x0192 to Triple("3K Open Gate 3:2 · 10-Bit · 60p", "3K OG 3:2 10Bit 60p", 2),
                    0x0194 to Triple("3K Open Gate 3:2 · 10-Bit · 24p", "3K OG 3:2 10Bit 24p", 2),
                    0x0198 to Triple("3K Open Gate 3:2 · 10-Bit · 48p", "3K OG 3:2 10Bit 48p", 2),
                    0x01A6 to Triple("6K Open Gate 3:2 · 10-Bit · 24p", "6K OG 3:2 10Bit 24p", 1),
                    0x01AD to Triple("5.9K · 10-Bit · 30p", "5.9K 10Bit 30p", 2),
                    // Base labels are replaced below from the live-view crop detector.
                    0x01AA to Triple("5.9K CinemaScope · 10-Bit · 24p", "5.9K CinemaScope 10Bit 24p", 3),
                    0x0195 to Triple("C4K · 10-Bit · 48p", "C4K 10Bit 48p", 4),
                    0x01AC to Triple("5.9K · 10-Bit · 25p", "5.9K 10Bit 25p", 1),
                    // NTSC - 10-Bit
                    0x00DE to Triple("C4K · 4:2:2 · 10-Bit · 24p", "C4K 422 10Bit 24p", 10),
                    0x017D to Triple("C4K · 4:2:2 · 10-Bit · 30p", "C4K 422 10Bit 30p", 11),
                    0x00E4 to Triple("4K · 4:2:2 · 10-Bit · 30p", "4K 422 10Bit 30p", 20),
                    0x00E6 to Triple("4K · 4:2:2 · 10-Bit · 24p", "4K 422 10Bit 24p", 21),
                    // 4K-A Anamorphic Long-GOP mode confirmed by the user.
                    0x00F3 to Triple("4K-A Anamorphic 4:3 · 4:2:2 · 10-Bit · 24p", "4K-A 422 10Bit 24p", 63),
                    // NTSC ALL-Intra modes (10-bit 4:2:2).
                    0x017A to Triple("C4K · 4:2:2 · 10-Bit · 30p · ALL-I", "C4K ALL-I 30p", 11),
                    0x00E0 to Triple("C4K · 4:2:2 · 10-Bit · 23.98p · ALL-I", "C4K ALL-I 23.98p", 12),
                    0x00E2 to Triple("C4K · 4:2:2 · 10-Bit · True 24p · ALL-I", "C4K ALL-I True 24p", 13),
                    0x00E5 to Triple("4K · 4:2:2 · 10-Bit · 30p · ALL-I", "4K ALL-I 30p", 23),
                    0x00E7 to Triple("4K · 4:2:2 · 10-Bit · 23.98p · ALL-I", "4K ALL-I 23.98p", 24),
                    0x00E9 to Triple("4K · 4:2:2 · 10-Bit · True 24p · ALL-I", "4K ALL-I True 24p", 25),
                    0x00F5 to Triple("FHD · 4:2:2 · 10-Bit · 60p · ALL-I", "FHD ALL-I 60p", 33),
                    0x00F7 to Triple("FHD · 4:2:2 · 10-Bit · 30p · ALL-I", "FHD ALL-I 30p", 34),
                    0x00F9 to Triple("FHD · 4:2:2 · 10-Bit · 23.98p · ALL-I", "FHD ALL-I 23.98p", 35),
                    0x00FB to Triple("FHD · 4:2:2 · 10-Bit · True 24p · ALL-I", "FHD ALL-I True 24p", 36),
                    0x00EE to Triple("4K Anamorphic 4:3 · 4:2:2 · 10-Bit · 30p · ALL-I", "4K-A ALL-I 30p", 60),
                    0x00F1 to Triple("4K Anamorphic 4:3 · 4:2:2 · 10-Bit · 23.98p · ALL-I", "4K-A ALL-I 23.98p", 61),
                    0x00F4 to Triple("4K Anamorphic 4:3 · 4:2:2 · 10-Bit · True 24p · ALL-I", "4K-A ALL-I True 24p", 62),
                    0x0196 to Triple("4K · 4:2:0 · 10-Bit · 60p", "4K 420 10Bit 60p", 22),
                    0x00F8 to Triple("FHD · 4:2:2 · 10-Bit · 30p", "FHD 422 10Bit 30p", 30),
                    0x00FA to Triple("FHD · 4:2:2 · 10-Bit · 24p", "FHD 422 10Bit 24p", 31),
                    0x00F6 to Triple("FHD · 4:2:2 · 10-Bit · 60p", "FHD 422 10Bit 60p", 32),
                    // Pixel/Pixel PAL - 8-Bit and 10-Bit modes
                    0x018E to Triple("4K · 4:2:0 · 8-Bit · 50p", "4K 420 8Bit 50p", 43),
                    0x018F to Triple("4K · 4:2:2 · 10-Bit · 25p", "4K 422 10Bit 25p", 23),
                    0x0190 to Triple("FHD · 4:2:2 · 10-Bit · 50p", "FHD 422 10Bit 50p", 33),
                    0x0191 to Triple("FHD · 4:2:2 · 10-Bit · 25p", "FHD 422 10Bit 25p", 34),
                    0x01B5 to Triple("4K · 4:2:0 · 10-Bit · 50p", "4K 420 10Bit 50p", 24),
                    0x01D1 to Triple("4K · 4:2:0 · 8-Bit · 25p", "4K 420 8Bit 25p", 44),
                    0x01D2 to Triple("FHD · 4:2:0 · 8-Bit · 50p", "FHD 420 8Bit 50p", 53),
                    0x01D3 to Triple("FHD · 4:2:0 · 8-Bit · 25p", "FHD 420 8Bit 25p", 54),
                    0x0290 to Triple("C4K · 4:2:2 · 10-Bit · 25p", "C4K 422 10Bit 25p", 12),
                    0x0291 to Triple("C4K · 4:2:0 · 8-Bit · 25p", "C4K 420 8Bit 25p", 16),
                    0x0292 to Triple("C4K · 4:2:0 · 8-Bit · 50p", "C4K 420 8Bit 50p", 17),
                    // PAL - 10-Bit
                    0x018B to Triple("4K · 4:2:2 · 10-Bit · 25p", "4K 422 10Bit 25p", 23),
                    0x018C to Triple("FHD · 4:2:2 · 10-Bit · 50p", "FHD 422 10Bit 50p", 33),
                    0x018D to Triple("FHD · 4:2:2 · 10-Bit · 25p", "FHD 422 10Bit 25p", 34),
                    0x0197 to Triple("4K · 4:2:0 · 10-Bit · 50p", "4K 420 10Bit 50p", 24),
                    0x01D7 to Triple("C4K · 4:2:2 · 10-Bit · 25p", "C4K 422 10Bit 25p", 12),
                    // NTSC - 8-Bit
                    0x003D to Triple("4K · 4:2:0 · 8-Bit · 30p", "4K 420 8Bit 30p", 40),
                    0x003F to Triple("4K · 4:2:0 · 8-Bit · 24p", "4K 420 8Bit 24p", 41),
                    0x00E3 to Triple("4K · 4:2:0 · 8-Bit · 60p", "4K 420 8Bit 60p", 42),
                    0x0041 to Triple("FHD · 4:2:0 · 8-Bit · 60p", "FHD 420 8Bit 60p", 50),
                    0x0044 to Triple("FHD · 4:2:0 · 8-Bit · 30p", "FHD 420 8Bit 30p", 51),
                    0x004A to Triple("FHD · 4:2:0 · 8-Bit · 24p", "FHD 420 8Bit 24p", 52),
                    0x00DF to Triple("C4K · 4:2:0 · 8-Bit · 24p", "C4K 420 8Bit 24p", 13),
                    0x017C to Triple("C4K · 4:2:0 · 8-Bit · 30p", "C4K 420 8Bit 30p", 14),
                    0x017B to Triple("C4K · 4:2:0 · 8-Bit · 60p", "C4K 420 8Bit 60p", 15),
                    // PAL - 8-Bit
                    0x018A to Triple("4K · 4:2:0 · 8-Bit · 50p", "4K 420 8Bit 50p", 43),
                    0x01CE to Triple("4K · 4:2:0 · 8-Bit · 25p", "4K 420 8Bit 25p", 44),
                    0x01CF to Triple("FHD · 4:2:0 · 8-Bit · 50p", "FHD 420 8Bit 50p", 53),
                    0x01D0 to Triple("FHD · 4:2:0 · 8-Bit · 25p", "FHD 420 8Bit 25p", 54),
                    0x01D8 to Triple("C4K · 4:2:0 · 8-Bit · 25p", "C4K 420 8Bit 25p", 16),
                    // Standard PAL mode (not Pixel/Pixel): C4K 4:2:0 8-Bit 50p
                    0x01D9 to Triple("C4K · 4:2:0 · 8-Bit · 50p", "C4K 420 8Bit 50p", 18),
                )
                // These two modes keep their normal base names unless the actual live-view
                // image reports the wide CinemaScope crop. This is deliberately unrelated
                // to descriptor presence (e.g. 0x01AD) and to the framing menu state.
                labels[0x01AA] = if (isCinemaScopeDetected(0x01AA))
                    Triple("CinemaScope · 10-Bit · 24p", "CinemaScope · 10-Bit · 24p", 3)
                else Triple("5.9K · 10-Bit · 24p", "5.9K · 10-Bit · 24p", 3)
                labels[0x0195] = if (isCinemaScopeDetected(0x0195))
                    Triple("CinemaScope · 10-Bit · 48p", "CinemaScope · 10-Bit · 48p", 4)
                else Triple("C4K · 10-Bit · 48p", "C4K · 10-Bit · 48p", 4)
                // S&Q has a dedicated, user-confirmed recording-quality enum. These codes
                // describe resolution and base playback frame rate only; bit depth is not
                // a selectable/meaningful filter in this camera mode and is intentionally hidden.
                if (currentCameraModeDialCode == 0x000C) {
                    val sqLabels = linkedMapOf(
                        0x00B4 to "FHD · 24p", 0x0014 to "FHD · 30p", 0x0012 to "FHD · 60p",
                        0x00B3 to "4K · 24p", 0x00B1 to "4K · 30p",
                        0x0015 to "FHD · 25p", 0x0013 to "FHD · 50p", 0x00B2 to "4K · 25p"
                    )
                    val availableSqCodes = (codes + listOfNotNull(current)).toSet()
                    // S&Q has only a short list. Use the complete panel width instead of
                    // leaving the normal picker's empty left column visible.
                    qualityColumns.removeAllViews()
                    qualityColumns.addView(
                        rightColumnScroll,
                        LinearLayout.LayoutParams(0, toPixelUnits(280), 1f)
                    )
                    rightColumnContent.setPadding(toPixelUnits(8), 0, toPixelUnits(8), 0)
                    cinemaSideContent = rightColumnContent
                    addCinemaSectionLabel(resolveLocalizedText("S&Q RECORDING QUALITY", "S&Q-AUFNAHMEQUALITÄT"))
                    val orderedSqCodes = sqLabels.keys.filter { it in availableSqCodes }
                    if (orderedSqCodes.isEmpty()) {
                        addCinemaSectionLabel(resolveLocalizedText(
                            "No S&Q quality modes advertised by camera", "Keine S&Q-Aufnahmequalitäten von der Kamera gemeldet"
                        ))
                    }
                    orderedSqCodes.forEach { code ->
                        val label = sqLabels.getValue(code)
                        addCinemaOption(label, current == code) {
                            chip.setControlAvailability(false)
                            chip.updateDisplayedValue(resolveLocalizedText("SETTING…", "SETZE …"), true)
                            usbController.writeMovieQualityMode(code) { ok, writeDetail ->
                                chip.setControlAvailability(true)
                                chip.updateDisplayedValue(if (ok) label else resolveLocalizedText("SELECT", "AUSWAHL"), ok)
                                if (ok) {
                                    selectedMovieQualityCode = code
                                    cachedMovieQualityCurrent = code
                                    movieQualityModesLoaded = true
                                    infoMovieQuality.text = label
                                    showInfoMessage(resolveLocalizedText(
                                        "S&Q recording quality confirmed: $label", "S&Q-Aufnahmequalität bestätigt: $label"
                                    ))
                                } else {
                                    showInfoMessage(resolveLocalizedText(
                                        "S&Q recording quality not confirmed: $writeDetail", "S&Q-Aufnahmequalität nicht bestätigt: $writeDetail"
                                    ))
                                }
                                showMovieQualitySubmenu(chip)
                            }
                        }
                    }
                    cinemaSideContent = content
                    panel.visibility = View.VISIBLE
                    panel.bringToFront()
                    return@renderQualityModes
                }

                // Determine the active camera standard from the CURRENT mode's frame rate.
                // In the supplied Panasonic mode map, 25p/50p are PAL and 24p/30p/60p are NTSC.
                // This avoids guessing from the number of values in the descriptor.
                val currentFrameRate = labels[current]?.first
                    ?.substringAfterLast('·')
                    ?.trim()
                    ?.removeSuffix("p")
                    ?.toIntOrNull()
                // Keep the four camera mode families separate. Normal and Pixel/Pixel
                // descriptors can contain different enum values for identical labels.
                // Never merge them and never deduplicate across families.
                val normalPalCodes = setOf(
                    0x018A, 0x018B, 0x018C, 0x018D, 0x0197, 0x01CE, 0x01CF,
                    0x01D0, 0x01D7, 0x01D8, 0x01D9,
                    // S5 unlocked normal PAL mode; not necessarily listed in the descriptor.
                    0x01AC
                )
                val pixelPalCodes = setOf(
                    0x018E, 0x018F, 0x0190, 0x0191, 0x01B5, 0x01D1, 0x01D2,
                    0x01D3, 0x0290, 0x0291, 0x0292
                )
                val normalNtscCodes = setOf(
                    0x003D, 0x003F, 0x0041, 0x0044, 0x004A, 0x00DE, 0x00DF,
                    0x00E3, 0x00E4, 0x00E6, 0x00E0, 0x00E2, 0x00E5, 0x00E7, 0x00E9,
                    0x00F5, 0x00F7, 0x00F9, 0x00FB, 0x00EE, 0x00F1, 0x00F3, 0x00F4,
                    0x00F6, 0x00F8, 0x00FA, 0x017A, 0x017B,
                    0x017C, 0x017D, 0x0196,
                    // S5 unlocked normal NTSC modes; not necessarily listed in the descriptor.
                    0x0192, 0x0194, 0x0195, 0x0198, 0x01A6, 0x01AD, 0x01AA
                )
                val allIntraNtscCodes = setOf(
                    0x017A, 0x00E0, 0x00E2, 0x00E5, 0x00E7, 0x00E9,
                    0x00F5, 0x00F7, 0x00F9, 0x00FB, 0x00EE, 0x00F1, 0x00F4
                )
                val pixelNtscCodes = setOf(
                    0x0095, 0x0097, 0x0099, 0x009C, 0x00A2, 0x0143, 0x0144,
                    0x0148, 0x0149, 0x014B, 0x015B, 0x015D, 0x015F, 0x017F,
                    0x0180, 0x0181, 0x01B4
                )
                val palCodes = normalPalCodes + pixelPalCodes
                val ntscCodes = normalNtscCodes + pixelNtscCodes
                val activeIsPal = when (currentFrameRate) {
                    25, 50 -> true
                    24, 30, 60 -> false
                    else -> when {
                        current != null && current in palCodes -> true
                        current != null && current in ntscCodes -> false
                        else -> null
                    }
                }
                val standardNormalCodes = when (activeIsPal) {
                    true -> normalPalCodes
                    false -> normalNtscCodes
                    null -> emptySet()
                }
                val standardPixelCodes = when (activeIsPal) {
                    true -> pixelPalCodes
                    false -> pixelNtscCodes
                    null -> emptySet()
                }
                // The currently selected enum is the strongest mode-family signal.
                // If it is unavailable, use the descriptor's allowed values only when
                // they identify exactly one family. Ambiguous data means no write options.
                val activeIsPixelPixel: Boolean? = when {
                    current != null && current in (normalPalCodes + normalNtscCodes) -> false
                    current != null && current in (pixelPalCodes + pixelNtscCodes) -> true
                    else -> {
                        val normalHits = codes.count { it in standardNormalCodes }
                        val pixelHits = codes.count { it in standardPixelCodes }
                        when {
                            normalHits > 0 && pixelHits == 0 -> false
                            pixelHits > 0 && normalHits == 0 -> true
                            else -> null
                        }
                    }
                }
                val selectedFamilyCodes = when (activeIsPixelPixel) {
                    false -> standardNormalCodes
                    true -> standardPixelCodes
                    null -> emptySet()
                }
                // Detect each optional S5 feature independently from live camera data.
                // Do not infer 5.9K or ALL-Intra availability just because Open Gate (or
                // another unlocked enum) is present. Include the current enum because
                // some firmware descriptors expose only a subset of currently selectable
                // values; no availability is persisted between camera reads.
                val liveQualityCodes = codes + listOfNotNull(current)
                // 3K Open Gate 24p/48p/60p and 6K Open Gate 24p are 3:2 modes.
                // Keep availability live-detected; do not infer it from a generic unlock state.
                val openGateQualityCodes = setOf(0x0192, 0x0194, 0x0198, 0x01A6)
                val fiveNineKQualityCodes = setOf(0x01AD, 0x01AA, 0x01AC)
                val openGateCurrentlyDetected = liveQualityCodes.any { it in openGateQualityCodes }
                val fiveNineKCurrentlyDetected = liveQualityCodes.any { it in fiveNineKQualityCodes }
                val fiveNineK30pAdvertised = 0x01AD in codes || current == 0x01AD
                // Do not combine static mappings and camera-advertised codes across
                // mode families. Include only known codes from the detected family.
                val usableCodes = if (activeIsPixelPixel == null || activeIsPal == null) emptyList()
                    else selectedFamilyCodes.filter { code ->
                        code in labels &&
                            // Show each optional Open Gate mode only when that exact enum
                            // is currently selected or advertised by the connected camera.
                            // A generic Open Gate hit must not expose both 48p and 60p variants.
                            (code !in openGateQualityCodes || code in liveQualityCodes) &&
                            (code !in fiveNineKQualityCodes || fiveNineKCurrentlyDetected) &&
                            (code != 0x01AD || fiveNineK30pAdvertised)
                    }
                val allIntraAvailable = liveQualityCodes.any { it in allIntraNtscCodes }
                val cameraCurrentlyAllIntra = current != null && current in allIntraNtscCodes
                val activeAllIntra = if (browseAllIntra != null) browseAllIntra
                    else movieQualityBrowseAllIntra ?: cameraCurrentlyAllIntra
                // The selected type is derived from the camera on every fresh opening.
                // A temporary browse override is used only while the user is choosing a mode.
                if (current != null && (browseAllIntra == null) && movieQualityBrowseAllIntra == null) {
                    movieQualityBrowseAllIntra = cameraCurrentlyAllIntra
                }
                if (allIntraAvailable) {
                    addCinemaSectionLabel("AUFNAHMETYP")
                    addCinemaOption("Long-GOP", !activeAllIntra) {
                        movieQualityBrowseAllIntra = false
                        showMovieQualitySubmenu(chip, null, false, formatFilter)
                    }
                    addCinemaOption("ALL-Intra", activeAllIntra) {
                        movieQualityBrowseAllIntra = true
                        showMovieQualitySubmenu(chip, null, true, formatFilter)
                    }
                }
                val selectedFormatFilter = formatFilter
                val filteredCodes = usableCodes.filter { code ->
                    val isAllI = code in allIntraNtscCodes
                    isAllI == activeAllIntra && matchesMovieQualityFormat(labels[code]?.first.orEmpty(), selectedFormatFilter)
                }
                val effectiveShow8Bit = if (activeAllIntra) false else (show8Bit ?: run {
                    val currentLabel = labels[current]?.first.orEmpty()
                    currentLabel.contains("8-Bit")
                })
                movieQualityShow8Bit = effectiveShow8Bit
                // Format filters are independent of Long-GOP / ALL-Intra.
                val formatFilters = listOf(
                    "ALL" to "Alle", "OPEN_GATE" to "Open Gate", "5_9K" to "5.9K",
                    "C4K" to "C4K", "4K" to "4K", "FHD" to "Full HD", "ANAMORPHIC" to "Anamorphic"
                )
                addCinemaSectionLabel("FORMAT-FILTER")
                formatFilters.forEach { (key, title) ->
                    val hasMatchingMode = usableCodes.any { code ->
                        (code in allIntraNtscCodes) == activeAllIntra &&
                            matchesMovieQualityFormat(labels[code]?.first.orEmpty(), key)
                    }
                    if (hasMatchingMode) {
                        addCinemaOption(title, selectedFormatFilter == key) {
                            showMovieQualitySubmenu(chip, effectiveShow8Bit, activeAllIntra, key)
                        }
                    }
                }
                if (!activeAllIntra) {
                    addCinemaSectionLabel(resolveLocalizedText("BIT DEPTH", "BIT-TIEFE"))
                    addCinemaOption("10-Bit", !effectiveShow8Bit) {
                        if (effectiveShow8Bit) showMovieQualitySubmenu(chip, false, activeAllIntra, formatFilter)
                    }
                    addCinemaOption("8-Bit", effectiveShow8Bit) {
                        if (!effectiveShow8Bit) showMovieQualitySubmenu(chip, true, activeAllIntra, formatFilter)
                    }
                }
                addCinemaOption(
                    resolveLocalizedText("Update REC list", "REC-Liste aktualisieren"),
                    false
                ) {
                    if (currentCameraModeDialCode != 0x0005) {
                        showInfoMessage(resolveLocalizedText(
                            "REC list calibration is available in Creative Video only",
                            "REC-Listen-Erkennung ist nur in Creative Video verfügbar"
                        ))
                    } else if (camRecActive) {
                        showInfoMessage(resolveLocalizedText(
                            "Stop recording before updating the REC list",
                            "Bitte Aufnahme vor dem Aktualisieren stoppen"
                        ))
                    } else {
                        showInfoMessage(resolveLocalizedText(
                            "Checking CinemaScope modes …",
                            "CinemaScope-Modi werden geprüft …"
                        ))
                        usbController.readMovieQualityModes { scanCurrent, scanCodes, detail ->
                            if (scanCurrent == null) {
                                showInfoMessage(detail)
                            } else {
                                runCinemaScopeCalibration(scanCurrent, scanCodes, force = true)
                            }
                        }
                    }
                }
                cinemaSideContent = rightColumnContent
                addCinemaSectionLabel(if (activeAllIntra) "ALL-INTRA AUFNAHMEQUALITÄT" else if (effectiveShow8Bit) resolveLocalizedText("8-BIT REC-QUALITY", "8-BIT AUFNAHMEQUALITÄT") else resolveLocalizedText("10-BIT REC-QUALITY", "10-BIT AUFNAHMEQUALITÄT"))
                val ordered = filteredCodes.filter { code ->
                    val label = labels[code]?.first.orEmpty()
                    // S5 unlocked formats are explicitly 10-Bit and therefore belong
                    // exclusively in the 10-Bit view, never in the 8-Bit list.
                    val bitDepthKnown = label.contains("8-Bit") || label.contains("10-Bit")
                    val isTenBit = label.contains("10-Bit")
                    !bitDepthKnown || isTenBit != effectiveShow8Bit
                }.sortedWith(compareBy<Int> { labels[it]?.third ?: 1000 }.thenBy { it })
                    // Dedupe only inside the already identified mode family.
                    .distinctBy { code -> labels[code]?.first ?: "UNKNOWN_0x%04X".format(code) }
                ordered.forEach { code ->
                    val known = labels[code]
                    val label = known?.first ?: "Unbekannter Kameramodus · 0x%04X".format(code)
                    val shortLabel = known?.second ?: "0x%04X".format(code)
                    addCinemaOption(label, current == code) {
                        chip.setControlAvailability(false)
                        chip.updateDisplayedValue("SETZE …", true)
                        usbController.writeMovieQualityMode(code) { ok, writeDetail ->
                            chip.setControlAvailability(true)
                            chip.updateDisplayedValue(if (ok) shortLabel else resolveLocalizedText("SELECT", "AUSWAHL"), ok)
                            if (ok) {
                                selectedMovieQualityCode = code
                                cachedMovieQualityCurrent = code
                                movieQualityModesLoaded = true
                                movieQualityBrowseAllIntra = null
                                infoMovieQuality.text = shortLabel
                                showInfoMessage(resolveLocalizedText("Recording quality confirmed: $label", "Aufnahmequalität bestätigt: $label"))
                            } else {
                                showInfoMessage(resolveLocalizedText("Recording quality not confirmed: $writeDetail", "Aufnahmequalität nicht bestätigt: $writeDetail"))
                            }
                            showMovieQualitySubmenu(chip)
                        }
                    }
                }
                // Keep the filter column fixed while the modes column scrolls independently.
                // On every refresh, reveal the camera's currently selected mode automatically.
                cinemaSideContent = content
                rightColumnScroll.post {
                    val selectedView = (0 until rightColumnContent.childCount)
                        .map { rightColumnContent.getChildAt(it) }
                        .firstOrNull { child -> child is TextView && child.text.toString().endsWith("✓") }
                    if (selectedView != null) rightColumnScroll.smoothScrollTo(0, selectedView.top)
                    else rightColumnScroll.scrollTo(0, 0)
                }
                panel.visibility = View.VISIBLE
                panel.bringToFront()
            }
        // Always read Quality_Mode again when the menu opens. A cached value can belong
        // to the previous camera mode/session (for example after changing quality in-camera
        // or reconnecting after an app update), which leaves the selected marker stale.
        usbController.readMovieQualityModes { current, codes, detail ->
            cachedMovieQualityCurrent = current
            cachedMovieQualityCodes = codes.toList()
            movieQualityModesLoaded = true
            selectedMovieQualityCode = current
            if (current != null) maybeRunInitialCinemaScopeCalibration(current, codes)
            renderQualityModes(current, codes, detail)
        }
    }

    /** Restores a strictly compact width for every submenu except recording quality.
     *  Do not use WRAP_CONTENT here: the two-column recording-quality view can leave
     *  a wide measured child/layout behind, causing LUT, Peaking, Zebra, False Color,
     *  WB and Profile drawers to inherit the recording-quality width.
     */
    private fun restoreCinemaPanelDefaultBounds(panel: LinearLayout) {
        val root = panel.parent as? ViewGroup
        val availableWidth = ((root?.width ?: resources.displayMetrics.widthPixels) - toPixelUnits(16))
            .coerceAtLeast(toPixelUnits(1))
        val compactWidth = minOf(toPixelUnits(220), availableWidth)
        panel.minimumWidth = minOf(toPixelUnits(178), availableWidth)
        panel.layoutParams = panel.layoutParams.apply {
            width = compactWidth
            height = toPixelUnits(237)
        }
        panel.requestLayout()
    }

    /** Gives the recording-quality picker a wider two-column layout without changing other drawers. */
    private fun configureMovieQualityPanel(panel: LinearLayout) {
        val root = panel.parent as? ViewGroup ?: return
        val availableWidth = (root.width - toPixelUnits(16)).coerceAtLeast(toPixelUnits(1))
        val availableHeight = (root.height - toPixelUnits(16)).coerceAtLeast(toPixelUnits(1))
        val targetWidth = minOf(toPixelUnits(620), availableWidth)
        val targetHeight = minOf(toPixelUnits(340), availableHeight)
        panel.layoutParams = panel.layoutParams.apply {
            width = targetWidth
            height = targetHeight
        }
        panel.post {
            val maxX = (root.width - panel.width).coerceAtLeast(0)
            val maxY = (root.height - panel.height).coerceAtLeast(0)
            // Center the wider picker on open; the user's saved drawer position remains untouched.
            panel.x = (maxX / 2f).coerceIn(0f, maxX.toFloat())
            panel.y = (maxY / 2f).coerceIn(0f, maxY.toFloat())
        }
    }

    /** Matches the independent resolution/format filter for a camera quality label. */
    private fun matchesMovieQualityFormat(label: String, filter: String): Boolean {
        val normalized = label.lowercase()
        return when (filter) {
            "OPEN_GATE" -> normalized.contains("open gate") || normalized.contains("3:2")
            "5_9K" -> normalized.contains("5.9k")
            "C4K" -> normalized.startsWith("c4k")
            "4K" -> normalized.startsWith("4k") && !normalized.contains("anamorphic")
            "FHD" -> normalized.startsWith("fhd") || normalized.contains("full hd")
            "ANAMORPHIC" -> normalized.contains("anamorphic") || normalized.contains("4k-a")
            else -> true
        }
    }

    /** Opens the shared discrete slider for ISO, aperture and shutter speed. */
    private fun showCameraSettingSubmenu(kind: CameraSettingCategory, descriptorFresh: Boolean = false) {
        if (kind == CameraSettingCategory.SHUTTER && !isShutterEditableInExposureMode()) {
            closeExposureSlider()
            return
        }
        if (kind == CameraSettingCategory.SHUTTER && !descriptorFresh) {
            // Re-read the camera's live option descriptor on every S/M slider open.
            // The valid shutter range differs by exposure mode and must not be cached.
            loadCameraSettingBeforeOpening(kind)
            return
        }
        if (kind == CameraSettingCategory.SHUTTER && com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec.shutterAngleMode) {
            closeExposureSlider()
            showInfoMessage(if (setupPrefs.getString("language", "en") == "de")
                "Verschlusszeit gesperrt: ANGLE/ISO ist derzeit nicht unterstützt."
                else "Shutter locked: ANGLE/ISO is not supported yet.")
            return
        }
        if (cinemaSubmenuKind == "SLIDER_${kind.name}" && exposureSliderPanel?.visibility == View.VISIBLE) {
            closeExposureSlider()
            return
        }
        if (kind !in listOf(CameraSettingCategory.ISO, CameraSettingCategory.APERTURE, CameraSettingCategory.SHUTTER)) {
            showLegacyCameraSettingSubmenu(kind)
            return
        }
        if (!usbController.isConnected) {
            showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            return
        }
        val desc = cameraDescs[kind]
        if (desc == null || desc.allowed.isEmpty()) {
            loadCameraSettingBeforeOpening(kind)
            return
        }
        // Aperture is ordered from wide open (small f-number) on the left to
        // stopped down (large f-number) on the right, independent of PTP order.
        val options = kind.getSelectableOptions(desc.allowed).let { values ->
            if (kind == CameraSettingCategory.APERTURE) {
                // Numeric apertures ascend left-to-right; AUTO is deliberately the final stop.
                values.filter { it.first != 0 }.sortedBy { it.first } + values.filter { it.first == 0 }
            } else values
        }
        if (options.isEmpty()) {
            showInfoMessage("${kind.label}: keine gültigen Werte von der Kamera")
            return
        }
        autofocusSliderPanel?.visibility = View.GONE
        val panel = ensureExposureSlider()
        cinemaSubmenuKind = "SLIDER_${kind.name}"
        cinemaSidePanel?.visibility = View.GONE
        exposureSliderKind = kind
        exposureSliderOptions = options
        val currentIndex = options.indexOfFirst { it.first == desc.current }.takeIf { it >= 0 }
            ?: options.indices.minByOrNull { index -> kotlin.math.abs(options[index].first - desc.current) } ?: 0
        exposureSliderValue?.text = options[currentIndex].second
        exposureSlider?.let { seek ->
            seek.max = (options.size - 1).coerceAtLeast(0)
            seek.progress = currentIndex
            seek.isEnabled = options.size > 1
        }
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        positionExposureSlider()
        armControlPanelAutoClose(panel)
    }

    /** Keeps WB and profile on their existing option-list interface. */
    private fun showLegacyCameraSettingSubmenu(kind: CameraSettingCategory) {
        closeExposureSlider()
        if (!usbController.isConnected) {
            showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            return
        }
        val desc = cameraDescs[kind]
        if (desc == null || desc.allowed.isEmpty()) {
            loadCameraSettingBeforeOpening(kind)
            return
        }
        val panel = cinemaSidePanel ?: return
        val content = cinemaSideContent ?: return
        restoreCinemaPanelDefaultBounds(panel)
        cinemaSubmenuKind = "CAMERA_${kind.name}"
        cinemaSubmenuTitle?.text = kind.label
        cinemaSubmenuTitle?.gravity = Gravity.CENTER_VERTICAL
        content.removeAllViews()
        addCinemaSectionLabel(resolveLocalizedText("KAMERA-EINSTELLUNG", "KAMERA-EINSTELLUNG"))
        val options = kind.getSelectableOptions(desc.allowed)
        for ((code, label) in options) {
            addCinemaOption(label, code == desc.current) {
                usbController.writeCameraSetting(kind, code) { ok, newDesc ->
                    if (newDesc != null) cameraDescs[kind] = newDesc
                    val actual = newDesc?.current ?: code
                    updateCameraChipValue(kind, kind.describeCameraSetting(actual))
                    setStatusFieldValue(kind, actual)
                    refreshWhiteBalanceControl()
                    if (!ok) showInfoMessage("Kamera hat ${kind.label} abgelehnt")
                    if (kind == CameraSettingCategory.PHOTO_STYLE && ok) {
                        // Profile changes can alter the camera's valid ISO range. Read the camera again;
                        // only V-Log requires the 640 floor, and higher ISO values are left untouched.
                        window.decorView.postDelayed({
                            usbController.readCameraConfiguration(
                                listOf(CameraSettingCategory.PHOTO_STYLE, CameraSettingCategory.ISO)
                            ) { fresh ->
                                cameraDescs.putAll(fresh)
                                fresh[CameraSettingCategory.PHOTO_STYLE]?.let { profile ->
                                    updateCameraChipValue(CameraSettingCategory.PHOTO_STYLE, CameraSettingCategory.PHOTO_STYLE.describeCameraSetting(profile.current))
                                    setStatusFieldValue(CameraSettingCategory.PHOTO_STYLE, profile.current)
                                    val iso = fresh[CameraSettingCategory.ISO]
                                    if (profile.current == 40 && iso != null && iso.current < 640 && iso.allowed.contains(640)) {
                                        usbController.writeCameraSetting(CameraSettingCategory.ISO, 640) { isoOk, isoDesc ->
                                            if (isoDesc != null) cameraDescs[CameraSettingCategory.ISO] = isoDesc
                                            val isoActual = isoDesc?.current ?: if (isoOk) 640 else iso.current
                                            cameraChips[CameraSettingCategory.ISO]?.updateDisplayedValue(
                                                CameraSettingCategory.ISO.describeCameraSetting(isoActual), false
                                            )
                                            setStatusFieldValue(CameraSettingCategory.ISO, isoActual)
                                            if (!isoOk) showInfoMessage("V-Log: ISO 640 konnte nicht automatisch gesetzt werden")
                                        }
                                    } else {
                                        iso?.let {
                                            cameraChips[CameraSettingCategory.ISO]?.updateDisplayedValue(
                                                CameraSettingCategory.ISO.describeCameraSetting(it.current), false
                                            )
                                            setStatusFieldValue(CameraSettingCategory.ISO, it.current)
                                        }
                                    }
                                }
                            }
                        }, 350L)
                    }
                    showLegacyCameraSettingSubmenu(kind)
                }
            }
        }
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        armControlPanelAutoClose(panel)
    }

    /** Creates one transparent, centered slider that is reused by all three exposure controls. */
    private fun ensureExposureSlider(): LinearLayout {
        exposureSliderPanel?.let { return it }
        val root = findViewById<FrameLayout>(android.R.id.content)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(toPixelUnits(18), 0, toPixelUnits(18), 0)
            isClickable = false
            elevation = toPixelUnits(10).toFloat()
        }
        val value = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            gravity = Gravity.CENTER
            setShadowLayer(toPixelUnits(3).toFloat(), 0f, 0f, 0xCC000000.toInt())
            includeFontPadding = false
        }
        val seek = SeekBar(this).apply {
            max = 1
            isEnabled = false
            minHeight = toPixelUnits(48)
            // Match the dark button fill and light outline used by the camera menu chips.
            progressTintList = null
            progressBackgroundTintList = null
            thumbTintList = null
            progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
                // Dark graphite track with the same subtle light outline as the menu buttons.
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(MonitorVisualStyle.PANEL)
                    setSize(-1, toPixelUnits(8))
                    cornerRadius = toPixelUnits(5).toFloat()
                    setStroke(toPixelUnits(1), MonitorVisualStyle.STROKE)
                },
                // Keep the complete track uniformly graphite; moving the thumb does not
                // turn the left-hand portion gold.
                android.graphics.drawable.ClipDrawable(
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(MonitorVisualStyle.PANEL)
                        setSize(-1, toPixelUnits(4))
                        cornerRadius = toPixelUnits(3).toFloat()
                    }, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL
                ),
                // Slightly stronger light outline around the complete track.
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.TRANSPARENT)
                    cornerRadius = toPixelUnits(5).toFloat()
                    setStroke(toPixelUnits(2), MonitorVisualStyle.STROKE)
                }
            )).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
                setId(2, android.R.id.secondaryProgress)
                setLayerInset(1, toPixelUnits(2), toPixelUnits(2), toPixelUnits(2), toPixelUnits(2))
            }
            thumb = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(MonitorVisualStyle.PANEL)
                setSize(toPixelUnits(30), toPixelUnits(30))
                setStroke(toPixelUnits(2), 0x99FFFFFF.toInt())
            }
            contentDescription = "ISO, Blende oder Verschlusszeit einstellen"
        }
        panel.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toPixelUnits(34)))
        // Approximately 2 mm extra reach on each side; thicker track and a larger, opaque thumb.
        panel.addView(seek, LinearLayout.LayoutParams(toPixelUnits(355), toPixelUnits(58)))
        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                exposureSliderOptions.getOrNull(progress)?.let { selected ->
                    value.text = selected.second
                    if (fromUser) {
                        val kind = exposureSliderKind ?: return
                        if (kind == CameraSettingCategory.SHUTTER) {
                            ConnectionDiagnostics.appendDiagnosticEntry(
                                "SHUTTER-UI CHANGE progress=$progress raw=0x%08X label=%s mode=%s".format(
                                    selected.first, selected.second,
                                    if (com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec.shutterAngleMode) "ANGLE" else "SEC",
                                ),
                            )
                        }
                        pendingExposureWrite?.let { exposureWriteHandler.removeCallbacks(it) }
                        val task = Runnable { sendExposureSliderValue(kind, selected.first, false) }
                        pendingExposureWrite = task
                        exposureWriteHandler.postDelayed(task, 150L)
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                pendingExposureWrite?.let { exposureWriteHandler.removeCallbacks(it) }
                pendingExposureWrite = null
                val kind = exposureSliderKind ?: return
                val selected = exposureSliderOptions.getOrNull(seekBar?.progress ?: return) ?: return
                if (kind == CameraSettingCategory.SHUTTER) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "SHUTTER-UI RELEASE progress=${seekBar.progress} raw=0x%08X label=%s".format(selected.first, selected.second),
                    )
                }
                sendExposureSliderValue(kind, selected.first, true)
            }
        })
        exposureSliderPanel = panel
        exposureSliderValue = value
        exposureSlider = seek
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionExposureSlider() }
        return panel
    }

    /** Hides the shared exposure slider whenever another submenu takes over. */
    private fun sendExposureSliderValue(kind: CameraSettingCategory, selectedCode: Int, finalValue: Boolean) {
        if (kind == CameraSettingCategory.SHUTTER && !isShutterEditableInExposureMode()) {
            closeExposureSlider()
            return
        }
        if (kind == CameraSettingCategory.SHUTTER && com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec.shutterAngleMode) {
            closeExposureSlider()
            if (finalValue) showInfoMessage("Verschlusszeit gesperrt: aktuell wird nur SEC/ISO unterstützt.")
            return
        }
        if (kind == CameraSettingCategory.SHUTTER) {
            ConnectionDiagnostics.appendDiagnosticEntry(
                "SHUTTER-UI SEND raw=0x%08X final=%s mode=%s".format(
                    selectedCode, finalValue,
                    if (com.rokicinemon.monitor.camera.panasonic.PanasonicValueCodec.shutterAngleMode) "ANGLE" else "SEC",
                ),
            )
        }
        usbController.writeCameraSetting(kind, selectedCode) { ok, newDesc ->
            if (kind == CameraSettingCategory.SHUTTER) {
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "SHUTTER-UI RESULT ok=$ok requested=0x%08X readback=%s".format(
                        selectedCode, newDesc?.current?.let { "0x%08X".format(it) } ?: "unavailable",
                    ),
                )
            }
            if (newDesc != null) cameraDescs[kind] = newDesc
            val actual = newDesc?.current ?: selectedCode
            updateCameraChipValue(kind, kind.describeCameraSetting(actual))
            setStatusFieldValue(kind, actual)
            if (finalValue) exposureSliderValue?.text = kind.describeCameraSetting(actual)
            if (!ok && finalValue) showInfoMessage("Kamera hat ${kind.label} abgelehnt")
        }
    }

    private fun closeExposureSlider() {
        pendingExposureWrite?.let { exposureWriteHandler.removeCallbacks(it) }
        pendingExposureWrite = null
        exposureSliderPanel?.visibility = View.GONE
        if (cinemaSubmenuKind?.startsWith("SLIDER_") == true) cinemaSubmenuKind = null
        exposureSliderKind = null
    }

    /** Centers camera-setting sliders over the LiveView, independent of the bottom ribbon. */
    private fun positionExposureSlider() {
        val panel = exposureSliderPanel ?: return
        val params = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        val changed = params.gravity != Gravity.CENTER || params.bottomMargin != 0 ||
            params.topMargin != 0 || params.leftMargin != 0 || params.rightMargin != 0
        if (changed) {
            params.gravity = Gravity.CENTER
            params.bottomMargin = 0
            params.topMargin = 0
            params.leftMargin = 0
            params.rightMargin = 0
            panel.layoutParams = params
        }
    }

    // ---------------------------------------------------------------- Setup

    // ---------------------------------------------------------------- Status bar

    /** Creates the camera telemetry bar and its status fields. */
    private fun composeCameraStatusBar() {
        infoBar = findViewById(R.id.infoBar)
        infoIso = addStatusField(R.drawable.ic_info_iso, null)
        infoIris = addStatusField(R.drawable.ic_info_iris, null)
        infoShutter = addStatusField(R.drawable.ic_info_shutter, null)
        infoWb = addStatusField(R.drawable.ic_info_wb, null)
        infoKelvin = addStatusField(R.drawable.ic_info_kelvin, null)
        infoProfile = addStatusField(R.drawable.ic_info_profile, null)
        infoProfile.isSingleLine = true
        infoProfile.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
        infoProfile.marqueeRepeatLimit = -1
        infoProfile.isSelected = true
        infoMovieQuality = addStatusField(R.drawable.ic_info_quality, null)
        infoMovieQuality.isSingleLine = true
        infoMovieQuality.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
        infoMovieQuality.marqueeRepeatLimit = -1
        infoMovieQuality.isSelected = true
        infoBattery = addStatusField(R.drawable.ic_info_battery, null, weight = 0.55f)
        infoCameraMode = addStatusField(null, null, weight = 0.40f)
        infoCameraMode.text = "--"
        infoCameraMode.textSize = 10.5f
        infoCameraMode.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        infoCameraMode.contentDescription = "Erkannter Kameramodus am Moduswahlrad"
        infoMovieQuality.text = "-"
        infoKelvin.text = "-"
        // Make the complete INFO cell (icon AND value) one reliable touch target.
        // The TextView-only target was too narrow on the compact top bar.
        fun bindInfoCell(value: TextView, action: () -> Unit) {
            value.setOnClickListener { action() }
            (value.parent as? View)?.apply {
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
        }
        bindInfoCell(infoIso) { cameraChips[CameraSettingCategory.ISO]?.performClick() }
        bindInfoCell(infoIris) {
            if (infoIris.isEnabled) cameraChips[CameraSettingCategory.APERTURE]?.performClick()
        }
        bindInfoCell(infoShutter) {
            if (!isShutterEditableInExposureMode()) showExposureModePicker()
            else cameraChips[CameraSettingCategory.SHUTTER]?.performClick()
        }
        infoShutter.setOnLongClickListener {
            showExposureModePicker()
            true
        }
        (infoShutter.parent as? View)?.setOnLongClickListener {
            showExposureModePicker()
            true
        }
        bindInfoCell(infoWb) { cameraChips[CameraSettingCategory.WHITE_BALANCE]?.performClick() }
        bindInfoCell(infoKelvin) { if (isKelvinControlAvailable()) chipKelvin?.performClick() }
        bindInfoCell(infoProfile) { cameraChips[CameraSettingCategory.PHOTO_STYLE]?.performClick() }
        bindInfoCell(infoMovieQuality) { chipMovieQuality?.performClick() }
        listOf(infoIso, infoIris, infoShutter, infoWb, infoKelvin, infoProfile, infoMovieQuality).forEach {
            it.isClickable = true
            it.isFocusable = true
            it.contentDescription = "Kamerawert ändern"
        }
        // Until the first valid camera readback arrives, IRIS is deliberately unavailable.
        setInfoIrisAvailability(false)
        // Kelvin is only an editable control in Panasonic WB Manual 1–4.
        refreshWhiteBalanceControl()
        infoRec = TextView(this)
        infoRec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        infoRec.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        infoRec.letterSpacing = 0.1f
        // Initial state: the camera is considered stopped until the first REC command is received.
        setRecordingStatusField(false)
    }

    /**
     * Enables the IRIS status-bar touch target only while the camera reports a plausible
     * electronic aperture value. Manual lenses commonly report an unsigned sentinel such
     * as 0xFFFE; that must never be displayed or treated as an editable f-number.
     */
    private fun setInfoIrisAvailability(available: Boolean) {
        cameraApertureAvailable = available
        updateApertureControlAvailability()
    }

    /** P and S are automatic-aperture modes; only A and M allow manual IRIS control. */
    private fun isApertureEditableInExposureMode(): Boolean = currentExposureModeCode == null || currentExposureModeCode in listOf(1, 3)

    /** Keeps the InfoBar and lower IRIS chip in sync with both lens capability and exposure mode. */
    private fun updateApertureControlAvailability() {
        if (!::infoIris.isInitialized) return
        val available = cameraApertureAvailable
        val editable = available && isApertureEditableInExposureMode()
        infoIris.isEnabled = editable
        infoIris.isClickable = editable
        infoIris.isFocusable = editable
        infoIris.alpha = if (editable) 1.0f else if (available) 0.42f else 0.65f
        val apertureAutomatic = currentExposureModeCode in listOf(0, 2)
        infoIris.text = when {
            apertureAutomatic -> "AUTO"
            available -> cameraApertureValueText
            else -> "--"
        }
        infoIris.contentDescription = when {
            apertureAutomatic -> "Blende wird von der Kamera automatisch gesteuert"
            !available -> "Keine elektronische Blendensteuerung"
            else -> "Blende anzeigen und ändern"
        }
        (infoIris.parent as? View)?.apply {
            isEnabled = editable
            isClickable = editable
            isFocusable = editable
            alpha = if (editable) 1.0f else if (available) 0.42f else 0.65f
        }
        cameraChips[CameraSettingCategory.APERTURE]?.setControlAvailability(editable)
    }

    /** Adds one labeled telemetry field to the camera status bar. */
    private fun addStatusField(iconRes: Int?, label: String?, weight: Float = 1f): TextView {
        val group = LinearLayout(this)
        group.orientation = LinearLayout.HORIZONTAL
        group.gravity = Gravity.CENTER_VERTICAL
        if (iconRes != null) {
            val icon = ImageView(this)
            icon.setImageResource(iconRes)
            group.addView(icon, LinearLayout.LayoutParams(toPixelUnits(13), toPixelUnits(13)))
        }
        if (label != null) {
            val caption = TextView(this)
            caption.text = label
            caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            caption.setTextColor(0xFF9A9A9A.toInt())
            caption.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            caption.letterSpacing = 0.08f
            group.addView(caption, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val value = TextView(this)
        value.text = "-"
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        value.setTextColor(0xFFE8E8E8.toInt())
        value.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        value.maxLines = 1
        group.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = toPixelUnits(2) })
        if (infoBar.childCount > 0) {
            val separator = TextView(this).apply {
                text = "|"
                setTextColor(0xFF626873.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
            infoBar.addView(separator, LinearLayout.LayoutParams(toPixelUnits(7), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        infoBar.addView(group, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
            // Allocate genuinely less of the InfoBar's weighted width to the battery
            // cell; margins alone only inset its contents and do not narrow the cell.
            marginEnd = toPixelUnits(2)
            gravity = Gravity.CENTER_VERTICAL
        })
        group.gravity = Gravity.CENTER
        return value
    }

    /** Updates the displayed value for the requested camera-status field. */
    private fun setStatusFieldValue(kind: CameraSettingCategory, code: Int) {
        val text = kind.describeCameraSetting(code)
        when (kind) {
            CameraSettingCategory.ISO -> infoIso.text = text
            CameraSettingCategory.APERTURE -> {
                val available = PanasonicValueCodec.isApertureOptionSelectable(code)
                cameraApertureValueText = if (available) text else "--"
                setInfoIrisAvailability(available)
            }
            CameraSettingCategory.SHUTTER -> infoShutter.text = automaticShutterModeLabel() ?: text
            CameraSettingCategory.WHITE_BALANCE -> {
                if (code in PanasonicProtocolCatalog.whiteBalanceKelvinCodes) {
                    // Both the top telemetry field and the lower KELVIN chip show the
                    // camera-reported value, never merely the last value sent by the app.
                    usbController.readColorTemperature { kelvin ->
                        // On the first status poll the descriptor cache may not yet be
                        // populated. Use this freshly-read code as the startup fallback.
                        val currentWb = cameraDescs[CameraSettingCategory.WHITE_BALANCE]?.current ?: code
                        if (currentWb == code && currentWb in PanasonicProtocolCatalog.whiteBalanceKelvinCodes) {
                            val displayed = kelvin?.let { "$it K" }
                            if (infoWb.text?.toString() != text) infoWb.text = text
                            infoKelvin.text = displayed ?: "-"
                            val lowerValue = displayed ?: "-"
                            if (lastDisplayedKelvinChipValue != lowerValue) {
                                chipKelvin.updateDisplayedValue(lowerValue, false)
                                lastDisplayedKelvinChipValue = lowerValue
                            }
                        }
                    }
                } else {
                    if (infoWb.text?.toString() != text) infoWb.text = text
                    infoKelvin.text = "-"
                    if (lastDisplayedKelvinChipValue != "-") {
                        chipKelvin.updateDisplayedValue("-", false)
                        lastDisplayedKelvinChipValue = "-"
                    }
                }
            }
            CameraSettingCategory.PHOTO_STYLE -> infoProfile.text = text
        }
    }

    /** Refreshes the values shown in the camera telemetry bar. */
    /** P/A let the camera choose shutter speed; show the selected mode instead of a raw value. */
    private fun automaticShutterModeLabel(): String? = when (currentExposureModeCode) {
        0 -> "P"
        1 -> "A"
        else -> null
    }

    /** P/A let the camera choose shutter speed; S/M keep the manual shutter control. */
    private fun isShutterEditableInExposureMode(): Boolean = automaticShutterModeLabel() == null

    private fun updateShutterInfoBarAvailability() {
        if (!::infoShutter.isInitialized) return
        val automatic = automaticShutterModeLabel() != null
        // The field remains fully active in P/A because a tap opens the mode picker;
        // M/S keep the normal short-tap shutter control and long-press mode picker.
        infoShutter.isEnabled = true
        infoShutter.isClickable = true
        infoShutter.isFocusable = true
        infoShutter.alpha = 1.0f
        (infoShutter.parent as? View)?.apply {
            isEnabled = true
            isClickable = true
            isFocusable = true
            alpha = 1.0f
        }
        infoShutter.contentDescription = if (automatic)
            "Belichtungsmodus ${automaticShutterModeLabel()}; antippen zum Moduswechsel, länger drücken für P A S M"
        else "Verschlusszeit ändern; länger drücken für Belichtungsmodus P A S M"
    }

    /** Opens the compact P/A/S/M picker directly below the shutter field. */
    private fun showExposureModePicker() {
        // Switching from the shutter slider to the exposure-mode picker must never
        // leave the previous slider visible underneath the mode buttons.
        closeExposureSlider()
        if (!usbController.isConnected) {
            showInfoMessage("Keine Kamera verbunden")
            return
        }
        usbController.readExposureModeOptions { current, options, detail ->
            if (options.isEmpty()) {
                showInfoMessage(detail.ifBlank { "Belichtungsmodi nicht verfügbar" })
                return@readExposureModeOptions
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(toPixelUnits(6), toPixelUnits(5), toPixelUnits(6), toPixelUnits(5))
                background = GradientDrawable().apply {
                    setColor(0xF0182029.toInt())
                    cornerRadius = toPixelUnits(12).toFloat()
                    setStroke(toPixelUnits(1), 0x77566B80)
                }
            }
            val popup = PopupWindow(content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
                // A focusable PopupWindow can temporarily take window focus away from
                // the immersive Activity. On some devices this reveals Android's
                // status/navigation bars over the camera InfoBar. The picker contains
                // only direct touch targets, so it does not need window focus.
                isFocusable = false
                isTouchable = true
                elevation = toPixelUnits(10).toFloat()
                setBackgroundDrawable(GradientDrawable().apply {
                    setColor(0x00182029)
                    cornerRadius = toPixelUnits(12).toFloat()
                })
                isOutsideTouchable = true
                setOnDismissListener {
                    // Re-assert immersive mode after the transient popup window closes.
                    window.decorView.post { if (!isFinishing) applyImmersiveDisplay() }
                }
            }
            options.sorted().forEach { mode ->
                val label = PanasonicProtocolCatalog.exposureMode.firstOrNull { it.first == mode }?.second ?: return@forEach
                val item = TextView(this).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(if (mode == current) 0xFFFFFFFF.toInt() else 0xFFD8E1EA.toInt())
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    minWidth = toPixelUnits(42)
                    setPadding(toPixelUnits(10), toPixelUnits(9), toPixelUnits(10), toPixelUnits(9))
                    background = GradientDrawable().apply {
                        setColor(if (mode == current) 0xFF36546C.toInt() else 0xFF263440.toInt())
                        cornerRadius = toPixelUnits(8).toFloat()
                        if (mode == current) setStroke(toPixelUnits(1), 0xFF82B7D9.toInt())
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        popup.dismiss()
                        if (mode == current) return@setOnClickListener
                        content.alpha = 0.6f
                        usbController.writeExposureMode(mode) { ok, readback, message ->
                            if (ok && readback != null) {
                                currentExposureModeCode = readback
                                updateShutterInfoBarAvailability()
                                updateApertureControlAvailability()
                                if (readback == 0 || readback == 1) {
                                    infoShutter.text = PanasonicProtocolCatalog.exposureMode.first { it.first == readback }.second
                                } else {
                                    usbController.readCameraSummary { battery, minutes, values, exposure, cameraMode ->
                                        refreshCameraStatusBar(battery, minutes, values, exposure, cameraMode)
                                    }
                                }
                            } else {
                                showInfoMessage(message)
                            }
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                if (content.childCount > 0) lp.marginStart = toPixelUnits(4)
                content.addView(item, lp)
            }
            val anchor = (infoShutter.parent as? View) ?: infoShutter
            popup.showAsDropDown(anchor, 0, toPixelUnits(4), Gravity.CENTER_HORIZONTAL)
        }
    }

    /** Shows a neutral, full-screen device gate until a verified Lumix DC-S5 is ready. */
    private fun initializeDeviceGateScreen() {
        val root = findViewById<View>(R.id.glSurfaceView).parent as? FrameLayout ?: return
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(toPixelUnits(30), toPixelUnits(28), toPixelUnits(30), toPixelUnits(28))
            setBackgroundColor(android.graphics.Color.rgb(5, 7, 10))
            elevation = toPixelUnits(200).toFloat()
            isClickable = true
            isFocusable = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(toPixelUnits(560), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val brandLogo = ImageView(this).apply {
            setImageResource(R.drawable.roki_cinema_s5_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = resolveLocalizedText(
                "Roki Cinema Monitor S5 logo",
                "Roki Cinema Monitor S5 Logo"
            )
        }
        content.addView(
            brandLogo,
            LinearLayout.LayoutParams(toPixelUnits(145), toPixelUnits(145)).apply {
                gravity = Gravity.CENTER
                bottomMargin = toPixelUnits(8)
            }
        )
        val title = TextView(this).apply {
            text = resolveLocalizedText("Connect Lumix S5", "Lumix S5 verbinden")
            setTextColor(android.graphics.Color.WHITE)
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, toPixelUnits(12), 0, toPixelUnits(12))
        }
        content.addView(title, centeredParams())
        val body = TextView(this).apply {
            text = resolveLocalizedText(
                "Connect your Panasonic Lumix S5 via USB.",
                "Schließe deine Panasonic Lumix S5 per USB an."
            )
            setTextColor(android.graphics.Color.rgb(157, 167, 181))
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(toPixelUnits(4).toFloat(), 1f)
        }
        content.addView(body, centeredParams())
        val status = TextView(this).apply {
            text = resolveLocalizedText("WAITING FOR CAMERA", "WARTE AUF KAMERA")
            setTextColor(android.graphics.Color.rgb(126, 151, 181))
            textSize = 11f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.16f
            gravity = Gravity.CENTER
            setPadding(0, toPixelUnits(18), 0, 0)
        }
        content.addView(status, centeredParams())

//        // The device gate intentionally hides the normal monitor UI, so diagnostic
//        // export must be available here as well (especially when model detection fails).
//        val exportLog = TextView(this).apply {
//            text = resolveLocalizedText("EXPORT DIAGNOSTIC LOG", "DIAGNOSE-LOG EXPORTIEREN")
//            setTextColor(android.graphics.Color.WHITE)
//            textSize = 12f
//            typeface = Typeface.create("sans-serif", Typeface.BOLD)
//            letterSpacing = 0.08f
//            gravity = Gravity.CENTER
//            setPadding(toPixelUnits(22), toPixelUnits(15), toPixelUnits(22), toPixelUnits(15))
//            background = GradientDrawable().apply {
//                setColor(android.graphics.Color.rgb(27, 35, 46))
//                setStroke(toPixelUnits(1), android.graphics.Color.rgb(75, 91, 112))
//                cornerRadius = toPixelUnits(8).toFloat()
//            }
//            isClickable = true
//            isFocusable = true
//            contentDescription = resolveLocalizedText("Export USB/PTP diagnostic log", "USB/PTP-Diagnoseprotokoll exportieren")
//            setOnClickListener {
//                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
//                debugLogExporter.launch("RokiCineMon_DEBUG_$stamp.log")
//            }
//        }
//        val exportParams = centeredParams().apply { topMargin = toPixelUnits(26) }
//        content.addView(exportLog, exportParams)

        overlay.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        deviceGateOverlay = overlay
        deviceGateStatus = status
        deviceGateBody = body
        overlay.visibility = View.VISIBLE
    }

    /** Keeps the gate visible through USB/PTP setup and opens the monitor only after LiveView starts. */
    private fun updateDeviceGateForConnectionStatus(status: String) {
        val overlay = deviceGateOverlay ?: return
        when {
            status.contains("USB verbunden – LiveView aktiv") -> overlay.visibility = View.GONE
            status.contains("Diese Kamera wird nicht unterstützt") -> {
                deviceGateBody?.text = resolveLocalizedText(
                    "This camera is not supported. Please connect a Panasonic Lumix DC-S5.",
                    "Diese Kamera wird nicht unterstützt. Bitte verbinde eine Panasonic Lumix DC-S5."
                )
                deviceGateStatus?.text = resolveLocalizedText("UNSUPPORTED CAMERA", "KAMERA NICHT UNTERSTÜTZT")
                overlay.visibility = View.VISIBLE
                overlay.bringToFront()
            }
            status.contains("USB getrennt") || status.contains("Verbindung fehlgeschlagen") ||
                status.contains("USB/PTP-Verbindung unterbrochen") -> {
                deviceGateBody?.text = resolveLocalizedText(
                    "Connect your Panasonic Lumix DC-S5 via USB to start CineMon. Only the DC-S5 is supported.",
                    "Verbinde deine Panasonic Lumix DC-S5 über USB, um CineMon zu starten. Unterstützt wird ausschließlich die DC-S5."
                )
                deviceGateStatus?.text = resolveLocalizedText("WAITING FOR CAMERA", "WARTE AUF KAMERA")
                overlay.visibility = View.VISIBLE
                overlay.bringToFront()
            }
            status.contains("wird geöffnet") || status.contains("PTP-Sitzung") || status.contains("wird gestartet") -> {
                deviceGateStatus?.text = resolveLocalizedText("CHECKING CAMERA…", "KAMERA WIRD GEPRÜFT…")
                overlay.visibility = View.VISIBLE
            }
        }
    }

    /** Adds the dedicated full-screen notice shown whenever the physical dial selects a still-photo mode. */
    private fun initializePhotoModeScreen() {
        val root = findViewById<View>(R.id.glSurfaceView).parent as? FrameLayout ?: return
        photoModeRoot = root
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(toPixelUnits(28), toPixelUnits(24), toPixelUnits(28), toPixelUnits(24))
            setBackgroundColor(android.graphics.Color.rgb(5, 7, 10))
            visibility = View.GONE
            elevation = toPixelUnits(100).toFloat()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val maxWidth = toPixelUnits(560)
            layoutParams = LinearLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val brand = TextView(this).apply {
            text = "◉  ROKI CINEMON"
            setTextColor(android.graphics.Color.rgb(205, 215, 228))
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.16f
            gravity = Gravity.CENTER
        }
        content.addView(brand, centeredParams())
        val eyebrow = TextView(this).apply {
            tag = "camera_mode_eyebrow"
            text = resolveLocalizedText("CAMERA MODE NOT SUPPORTED", "KAMERAMODUS NICHT UNTERSTÜTZT")
            setTextColor(android.graphics.Color.rgb(126, 151, 181))
            textSize = 10f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
        }
        val eyebrowLp = centeredParams().apply { topMargin = toPixelUnits(34) }
        content.addView(eyebrow, eyebrowLp)
        val title = TextView(this).apply {
            tag = "camera_mode_title"
            text = resolveLocalizedText("Please switch to video mode", "Bitte in den Videomodus wechseln")
            setTextColor(android.graphics.Color.WHITE)
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, toPixelUnits(12), 0, toPixelUnits(12))
        }
        content.addView(title, centeredParams())
        val body = TextView(this).apply {
            tag = "camera_mode_body"
            text = resolveLocalizedText(
                "RokiCineMon is only available in Creative Video (CV).",
                "RokiCineMon funktioniert ausschließlich in Creative Video (CV)."
            )
            setTextColor(android.graphics.Color.rgb(157, 167, 181))
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(toPixelUnits(4).toFloat(), 1f)
        }
        content.addView(body, centeredParams())
        val cards = LinearLayout(this).apply {
            tag = "photo_mode_cards"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun modeCard(code: String, name: String, detail: String): View {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(toPixelUnits(22), toPixelUnits(14), toPixelUnits(22), toPixelUnits(14))
                background = GradientDrawable().apply {
                    setColor(android.graphics.Color.rgb(19, 26, 36))
                    cornerRadius = toPixelUnits(12).toFloat()
                    setStroke(toPixelUnits(1), android.graphics.Color.rgb(48, 65, 85))
                }
            }
            card.addView(TextView(this).apply {
                text = code; setTextColor(android.graphics.Color.rgb(232, 239, 248)); textSize = 22f
                typeface = Typeface.create("sans-serif", Typeface.BOLD); gravity = Gravity.CENTER
            })
            card.addView(TextView(this).apply {
                text = name; setTextColor(android.graphics.Color.rgb(220, 227, 237)); textSize = 12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD); gravity = Gravity.CENTER
            })
            card.addView(TextView(this).apply {
                text = detail; setTextColor(android.graphics.Color.rgb(130, 145, 164)); textSize = 10f; gravity = Gravity.CENTER
            })
            return card
        }
        cards.addView(modeCard("CV", "Creative Video", resolveLocalizedText("Supported mode", "Unterstützter Modus")),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(cards, centeredParams().apply { topMargin = toPixelUnits(26) })
        val currentMode = TextView(this).apply {
            tag = "photo_mode_current"
            text = ""
            setTextColor(android.graphics.Color.rgb(205, 214, 226))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(toPixelUnits(14), toPixelUnits(9), toPixelUnits(14), toPixelUnits(9))
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.rgb(25, 29, 36)); cornerRadius = toPixelUnits(20).toFloat()
                setStroke(toPixelUnits(1), android.graphics.Color.rgb(52, 59, 70))
            }
        }
        content.addView(currentMode, centeredParams().apply { topMargin = toPixelUnits(22) })
        val footer = TextView(this).apply {
            tag = "camera_mode_footer"
            text = resolveLocalizedText(
                "The monitor view will return automatically when Creative Video (CV) is selected.",
                "Die Monitoransicht wird automatisch wiederhergestellt, sobald Creative Video (CV) gewählt wird."
            )
            setTextColor(android.graphics.Color.rgb(130, 140, 154))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, toPixelUnits(28), 0, 0)
        }
        content.addView(footer, centeredParams())
        overlay.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        photoModeOverlay = overlay
    }

    private fun centeredParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /**
     * Shows one shared full-screen notice for every dial mode except Creative Video (CV), or camera playback.
     * S&Q is intentionally unsupported until its USB/PTP controls can be implemented reliably.
     * Playback comes from Panasonic PollEvents (0x9414 / 0x12000013), not LiveView availability.
     */
    private fun updatePhotoModeScreen(modeCode: Int?, playbackMode: Boolean = playbackModeActive) {
        if (modeCode != null) { lastCameraDialCode = modeCode; currentCameraModeDialCode = modeCode }
        val knownMode = modeCode ?: lastCameraDialCode
        val supportedVideoMode = knownMode == 0x0005
        val unsupportedDialMode = knownMode != null && !supportedVideoMode
        val showNotice = playbackMode || unsupportedDialMode
        val overlay = photoModeOverlay ?: return
        val root = photoModeRoot ?: return
        val german = setupPrefs.getString("language", "en") == "de"

        val eyebrow = overlay.findViewWithTag<TextView>("camera_mode_eyebrow")
        val title = overlay.findViewWithTag<TextView>("camera_mode_title")
        val body = overlay.findViewWithTag<TextView>("camera_mode_body")
        val cards = overlay.findViewWithTag<View>("photo_mode_cards")
        val current = overlay.findViewWithTag<TextView>("photo_mode_current")
        val footer = overlay.findViewWithTag<TextView>("camera_mode_footer")

        if (playbackMode) {
            eyebrow?.text = resolveLocalizedText("CAMERA PLAYBACK ACTIVE", "KAMERA IN WIEDERGABE")
            title?.text = resolveLocalizedText("Return to recording mode", "Zurück in den Aufnahmemodus")
            body?.text = resolveLocalizedText(
                "RokiCineMon is unavailable while the camera is in playback mode. Press the camera's playback button again to return to recording.",
                "RokiCineMon ist im Wiedergabemodus nicht verfügbar. Drücke die Wiedergabetaste an der Kamera erneut, um zum Aufnahmebetrieb zurückzukehren."
            )
            cards?.visibility = View.GONE
            current?.text = resolveLocalizedText("Camera state: PLAYBACK", "Kamerastatus: WIEDERGABE")
            footer?.text = resolveLocalizedText(
                "The monitor view returns automatically when the camera leaves playback mode.",
                "Die Monitoransicht wird automatisch wiederhergestellt, sobald die Kamera den Wiedergabemodus verlässt."
            )
        } else if (unsupportedDialMode) {
            val label = PanasonicProtocolCatalog.cameraModeLabel(knownMode)
            val kind = if (knownMode == 0x000C) {
                if (german) "Nicht unterstützt" else "Not supported"
            } else {
                if (german) "Foto" else "Photo"
            }
            eyebrow?.text = resolveLocalizedText("CAMERA MODE NOT SUPPORTED", "KAMERAMODUS NICHT UNTERSTÜTZT")
            title?.text = resolveLocalizedText("Please switch to video mode", "Bitte in den Videomodus wechseln")
            body?.text = resolveLocalizedText(
                "RokiCineMon is only available in Creative Video (CV). S&Q is currently not supported.",
                "RokiCineMon funktioniert ausschließlich in Creative Video (CV). S&Q wird derzeit nicht unterstützt."
            )
            cards?.visibility = View.VISIBLE
            current?.text = if (german) "Aktueller Modus: $label – $kind" else "Current mode: $label – $kind"
            footer?.text = resolveLocalizedText(
                "The monitor view will return automatically when Creative Video (CV) is selected.",
                "Die Monitoransicht wird automatisch wiederhergestellt, sobald Creative Video (CV) gewählt wird."
            )
        }

        if (showNotice) {
            if (!photoModeScreenVisible) {
                photoModeOriginalVisibility.clear()
                for (i in 0 until root.childCount) {
                    val child = root.getChildAt(i)
                    if (child !== overlay) {
                        photoModeOriginalVisibility[child] = child.visibility
                        child.visibility = View.GONE
                    }
                }
                photoModeScreenVisible = true
            }
            overlay.visibility = View.VISIBLE
            overlay.bringToFront()
        } else if (photoModeScreenVisible) {
            overlay.visibility = View.GONE
            photoModeOriginalVisibility.forEach { (view, visibility) ->
                if (view.parent === root) view.visibility = visibility
            }
            photoModeOriginalVisibility.clear()
            photoModeScreenVisible = false
        }
    }

    /** Applies the PTP playback-state transition received from the camera. */
    private fun handleCameraPlaybackUpdate(playback: Boolean) {
        runOnUiThread {
            playbackModeActive = playback
            updatePhotoModeScreen(lastCameraDialCode, playback)
        }
    }

    /** Applies a mode-dial read from either the fast poll or the full status summary. */
    private fun applyCameraModeDialUpdate(modeCode: Int) {
        val previousMode = currentCameraModeDialCode
        currentCameraModeDialCode = modeCode
        infoCameraMode.text = PanasonicProtocolCatalog.cameraModeLabel(modeCode)
        updatePhotoModeScreen(modeCode)
        // Quality_Mode uses a separate enum in S&Q. Re-read it after a physical
        // CV <-> S&Q dial change so the InfoBar never depends on opening the menu.
        if (previousMode != modeCode &&
            (previousMode == 0x0005 || previousMode == 0x000C ||
             modeCode == 0x0005 || modeCode == 0x000C)) {
            window.decorView.postDelayed({
                if (currentCameraModeDialCode == modeCode && usbController.isConnected) {
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "REC-QUALITY: Modusradwechsel 0x%04X -> 0x%04X; InfoBar-Readback".format(previousMode, modeCode)
                    )
                    refreshVideoQualityOnConnect()
                }
            }, 500L)
        }
    }

    private fun refreshCameraStatusBar(battery: Int?, remainingMinutes: Int?, values: Map<CameraSettingCategory, Int>, exposureModeCode: Int?, cameraModeDialCode: Int?) {
        if (exposureModeCode != null) {
            currentExposureModeCode = exposureModeCode
            updateShutterInfoBarAvailability()
            updateApertureControlAvailability()
        }
        if (battery != null) infoBattery.text = "$battery%"
        // Mode-dial UI is updated by the dedicated fast poll. Avoid applying this
        // older value from the long summary callback after a newer fast read arrived.
        this.remainingRecordingMinutes = remainingMinutes
        applyRecButtonAppearance(camRecActive)
        if (CameraSettingCategory.APERTURE !in values) {
            setInfoIrisAvailability(false)
            infoIris.text = "--"
        }
        for ((kind, code) in values) {
            // Update the confirmed mode before any asynchronous WB-temperature readback starts.
            val previous = cameraDescs[kind]
            if (previous != null && previous.current != code) {
                cameraDescs[kind] = previous.copy(current = code)
            }
            setStatusFieldValue(kind, code)
            updateCameraChipValue(kind, kind.describeCameraSetting(code))
        }
    }

    /** Updates the REC control, status text, and tally border from one recording state. */
    private fun applyRecButtonAppearance(recording: Boolean) {
        if (!::btnCamRec.isInitialized) return
        // Distinct symbols make the state recognizable at a glance, even without reading the label.
        val timeLabel = remainingRecordingMinutes?.let { PanasonicRecordingTimeEstimator.formatClock(it) } ?: "--"
        btnCamRec.text = if (recording) "■ STOP $timeLabel" else "● REC $timeLabel"
        btnCamRec.gravity = Gravity.CENTER
        btnCamRec.setTextColor(0xFFFFFFFF.toInt())
        btnCamRec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        btnCamRec.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btnCamRec.letterSpacing = 0.08f
        btnCamRec.includeFontPadding = false
        btnCamRec.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (recording) intArrayOf(0xFFF0443F.toInt(), 0xFFD20D19.toInt(), 0xFF65060D.toInt())
            else intArrayOf(0xFFFF6B64.toInt(), 0xFFE51D2A.toInt(), 0xFF8B0710.toInt())
        ).apply {
            cornerRadius = toPixelUnits(22).toFloat()
            setStroke(toPixelUnits(1), if (recording) 0xFFFFB0AA.toInt() else 0xFFFFAAA4.toInt())
        }
        btnCamRec.elevation = toPixelUnits(1).toFloat()
        btnCamRec.translationZ = toPixelUnits(1).toFloat()
        btnCamRec.setShadowLayer(0f, 0f, 0f, 0x00000000)
        btnCamRec.contentDescription = if (recording) "Aufnahme stoppen, Restzeit $timeLabel" else "Aufnahme starten, Restzeit $timeLabel"
    }

    private fun renderRecordingIndicators(recording: Boolean) {
        camRecActive = recording
        setRecordingStatusField(recording)
        applyRecButtonAppearance(recording)
        val recFrameEnabled = setupPrefs.getBoolean("rec_frame_enabled", true)
        tallyBorderView.visibility = if (recording && recFrameEnabled) View.VISIBLE else View.GONE
    }

    /** Entry point for camera REC-state detection; safe to call from any thread. */
    @Suppress("unused")
    /** Applies a recording-state notification received from the camera. */
    fun handleCameraRecordingUpdate(recording: Boolean) {
        runOnUiThread { if (camRecActive != recording) renderRecordingIndicators(recording) }
    }

    /** Updates the recording-status field in the camera telemetry bar. */
    private fun setRecordingStatusField(recording: Boolean) {
        infoRec.text = if (recording) "● REC" else "STOP"
        infoRec.setTextColor(if (recording) 0xFFFF3B30.toInt() else 0xFFFFFFFF.toInt())
    }

    /** Starts periodic camera-status refresh while the preview is active. */
    private fun startCameraStatusUpdates() {
        // The dial is a single scalar PTP read. Poll it independently so a mode-lock
        // transition does not have to wait for the much longer full telemetry sweep.
        lifecycleScope.launch {
            delay(150)
            while (isActive) {
                if (infoPollEnabled && liveviewActive && usbController.isConnected && !modeDialPollInFlight) {
                    modeDialPollInFlight = true
                    usbController.readCameraModeDial { modeCode ->
                        modeDialPollInFlight = false
                        if (modeCode != null && liveviewActive && usbController.isConnected) {
                            applyCameraModeDialUpdate(modeCode)
                        }
                    }
                }
                delay(MODE_DIAL_POLL_INTERVAL_MS)
            }
        }
        lifecycleScope.launch {
            delay(500)
            while (isActive) {
                if (infoPollEnabled && liveviewActive && usbController.isConnected) {
                    usbController.readCameraSummary { battery, remainingMinutes, values, exposureMode, cameraMode ->
                        refreshCameraStatusBar(battery, remainingMinutes, values, exposureMode, cameraMode)
                    }
                }
                delay(INFO_POLL_INTERVAL_MS)
            }
        }
    }

    private fun requestPdmoviePermissionsAndScan(autoOnly: Boolean = false) {
        val needed = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = needed.filter { androidx.core.content.ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 7412)
            pdmovieStatusLabel?.text = "Bluetooth-Berechtigung erforderlich"
            return
        }
        if (autoOnly && pdmovieBle?.isConnected == true) return
        pdmovieAutoConnectAttempted = false
        pdmovieBle?.startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7412 && grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) requestPdmoviePermissionsAndScan()
    }

    /** Rebuilds the setup controls from the current camera capabilities and saved preferences. */
    /** Apply the saved manual lower limit, except while LIDAR AF is active. */
    private fun updatePdmoviePositionRange() {
        val effectiveMinimum = if (pdmovieLidarActive) 0 else pdmovieMinPosition
        pdmovieBle?.setPositionRange(effectiveMinimum, pdmovieMaxPosition)
    }

    /** Keeps the LIDAR button appearance and wheel range synchronized with AF state. */
    private fun refreshPdmovieLidarButton() {
        pdmovieLidarButton?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (pdmovieLidarActive) intArrayOf(0xD92B83D8.toInt(), 0xC91B5FA8.toInt())
            else intArrayOf(0xB82B343D.toInt(), 0xA51A222A.toInt())
        ).apply {
            cornerRadius = toPixelUnits(11).toFloat()
            setStroke(toPixelUnits(1), if (pdmovieLidarActive) 0xB82388FF.toInt() else 0x665F7180.toInt())
        }
        pdmovieLidarButton?.setTextColor(0xFFF4F8FC.toInt())
        pdmovieGlassWheel?.minimum = if (pdmovieLidarActive) 0 else pdmovieMinPosition
        pdmovieGlassWheel?.maximum = pdmovieMaxPosition
    }

    /** Manual wheel input always exits LIDAR AF before sending a focus position. */
    private fun deactivateLidarForManualWheel() {
        if (!pdmovieLidarActive) return
        pdmovieLidarActive = false
        pdmovieManualOverride = true
        updatePdmoviePositionRange()
        refreshPdmovieLidarButton()
        val safeHomePosition = PDMOVIE_MIN_LIMIT
        pdmovieFocusSeek?.progress = safeHomePosition
        pdmovieGlassWheel?.minimum = safeHomePosition
        pdmovieGlassWheel?.maximum = pdmovieMaxPosition
        pdmovieGlassWheel?.value = safeHomePosition
        pdmovieFocusValue?.text = "$safeHomePosition / $pdmovieMaxPosition"
        setupPrefs.edit().putInt("pdmovie_focus_ui_position", safeHomePosition).apply()
        // This is a real motor command, not just a UI reset: leaving LIDAR must
        // move the REMOTE AIR away from the sub-500 LIDAR trigger zone.
        pdmovieBle?.sendPositionFinal(safeHomePosition)
    }

    /** Transparent right-edge focus UI, connected directly to the shared REMOTE AIR controller. */
    private fun buildPdmovieFocusPanel() {
        val root = findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as? FrameLayout ?: return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(0, toPixelUnits(6), 0, toPixelUnits(6))
            // The focus controls float transparently over the live image: no outer frame.
            background = null
            alpha = 1f
            elevation = toPixelUnits(1).toFloat(); visibility = View.GONE
        }
        // Original LIDAR AF remains an independent function: it overrides the lower
        // focus limit to zero and sends the motor to zero. It does not select an AF ROI.
        val lidar = TextView(this).apply {
            text = "LIDAR AF"
            gravity = Gravity.CENTER
            textSize = 10f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setTextColor(0xFFF4F8FC.toInt())
            isAllCaps = false
            setPadding(toPixelUnits(8), 0, toPixelUnits(8), 0)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                if (pdmovieLidarActive) intArrayOf(0xD92B83D8.toInt(), 0xC91B5FA8.toInt())
                else intArrayOf(0xB82B343D.toInt(), 0xA51A222A.toInt())
            ).apply {
                cornerRadius = toPixelUnits(11).toFloat()
                setStroke(toPixelUnits(1), if (pdmovieLidarActive) 0xB82388FF.toInt() else 0x665F7180.toInt())
            }
            elevation = toPixelUnits(3).toFloat()
            setOnClickListener {
                if (pdmovieBle?.isConnected != true) {
                    showInfoMessage("REMOTE AIR ist nicht verbunden")
                    return@setOnClickListener
                }
                pdmovieAbMoveJob?.cancel()
                pdmovieAbMoveJob = null
                if (!pdmovieLidarActive) {
                    pdmovieManualOverride = false
                    pdmovieLidarActive = true
                    updatePdmoviePositionRange()
                    pdmovieFocusSeek?.progress = 0
                    pdmovieGlassWheel?.minimum = 0
                    pdmovieGlassWheel?.value = 0
                    pdmovieFocusValue?.text = "0 / $pdmovieMaxPosition"
                    setupPrefs.edit().putInt("pdmovie_focus_ui_position", 0).apply()
                    pdmovieBle?.sendPositionFinal(0)
                } else {
                    pdmovieLidarActive = false
                    pdmovieManualOverride = true
                    updatePdmoviePositionRange()
                    val restored = PDMOVIE_MIN_LIMIT
                    pdmovieFocusSeek?.progress = restored
                    pdmovieGlassWheel?.minimum = restored
                    pdmovieGlassWheel?.maximum = pdmovieMaxPosition
                    pdmovieGlassWheel?.value = restored
                    pdmovieFocusValue?.text = "$restored / $pdmovieMaxPosition"
                    setupPrefs.edit().putInt("pdmovie_focus_ui_position", restored).apply()
                    pdmovieBle?.sendPositionFinal(restored)
                }
                refreshPdmovieLidarButton()
            }
        }
        pdmovieLidarButton = lidar
        // Top stack: LIDAR AF, then the live position/range readout.
        val topControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        // A/B row sits immediately above LIDAR AF, with a 4dp (~1mm) gap.


        // A/B markers are placed in a compact horizontal row between LIDAR AF and
        // the numeric range readout, directly above the unchanged vertical wheel.
        fun applyFocusMarkStyle(button: TextView, active: Boolean) {
            // A/B use the same translucent glass language as the focus rail:
            // blue-tinted upper highlight, deep transparent lower glass and a fine rim.
            button.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                if (active) intArrayOf(0xE85AAFFF.toInt(), 0xD91B69B8.toInt(), 0xC80B315F.toInt())
                else intArrayOf(0xB83B4148.toInt(), 0xA5283038.toInt(), 0x99202730.toInt())
            ).apply {
                cornerRadius = toPixelUnits(8).toFloat()
                setStroke(toPixelUnits(1), if (active) 0xFF9BD7FF.toInt() else 0x887D8994.toInt())
            }
            button.setShadowLayer(toPixelUnits(2).toFloat(), 0f, toPixelUnits(1).toFloat(), 0x99000000.toInt())
            button.elevation = toPixelUnits(3).toFloat()
        }
        val markColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }
        fun focusMark(mark: String) {
            val key = "pdmovie_focus_mark_$mark"
            val button = TextView(this).apply {
                text = mark; gravity = Gravity.CENTER; textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                applyFocusMarkStyle(this, setupPrefs.getInt(key, -1) >= 0)
                setOnClickListener {
                    val savedPosition = setupPrefs.getInt(key, -1)
                    if (savedPosition >= 0 && pdmovieBle?.isConnected == true) {
                        pdmovieAbMoveJob?.cancel()
                        pdmovieAbMoveJob = null

                        // Capture the actual last UI position BEFORE leaving LIDAR mode.
                        // In LIDAR mode this is normally zero; do not insert the ordinary
                        // LIDAR-off home position before the saved A/B target.
                        val currentPosition = setupPrefs.getInt(
                            "pdmovie_focus_ui_position",
                            if (pdmovieLidarActive) 0 else pdmovieMinPosition
                        ).coerceIn(0, pdmovieMaxPosition)

                        pdmovieManualOverride = true
                        pdmovieLidarActive = false
                        updatePdmoviePositionRange()
                        refreshPdmovieLidarButton()

                        val targetPosition = savedPosition.coerceIn(pdmovieMinPosition, pdmovieMaxPosition)

                        // Do not jump the wheel/readout to the destination. The BLE
                        // controller reports each acknowledged ramp step and the UI
                        // follows those confirmed positions until it reaches A or B.
                        pdmovieBle?.sendPositionRamp(currentPosition, targetPosition) { confirmedPosition ->
                            pdmovieFocusSeek?.progress = confirmedPosition
                            pdmovieGlassWheel?.value = confirmedPosition
                            pdmovieFocusValue?.text = "$confirmedPosition / $pdmovieMaxPosition"
                            setupPrefs.edit()
                                .putInt("pdmovie_focus_ui_position", confirmedPosition)
                                .apply()
                        }
                    } else {
                        showInfoMessage("Markierung $mark noch nicht gespeichert – lange drücken")
                    }
                }
                setOnLongClickListener { view ->
                    val old = setupPrefs.getInt(key, -1)
                    if (old >= 0) {
                        setupPrefs.edit().remove(key).apply()
                        applyFocusMarkStyle(view as TextView, false)
                        showInfoMessage("Markierung $mark gelöscht")
                    } else {
                        val pos = pdmovieFocusSeek?.progress ?: 0
                        setupPrefs.edit().putInt(key, pos).apply()
                        applyFocusMarkStyle(view as TextView, true)
                        showInfoMessage("Markierung $mark gespeichert: $pos")
                    }
                    true
                }
            }
            markColumn.addView(button, LinearLayout.LayoutParams(toPixelUnits(30), toPixelUnits(22)).apply {
                if (mark == "B") marginStart = toPixelUnits(6)
            })
        }
        val value = TextView(this).apply {
            text = "$pdmovieMinPosition / $pdmovieMaxPosition"
            setTextColor(0xFFE5E9EC.toInt()); textSize = 9f; gravity = Gravity.CENTER; maxLines = 1
            // Fine alignment correction requested for the range readout: 1 mm left.
            translationX = -toPixelUnits(4).toFloat()
        }
        pdmovieFocusValue = value
        markColumn.orientation = LinearLayout.HORIZONTAL
        markColumn.gravity = Gravity.CENTER
        markColumn.removeAllViews()
        focusMark("A")
        focusMark("B")
        topControls.addView(lidar, LinearLayout.LayoutParams(toPixelUnits(68), toPixelUnits(24)))
        topControls.addView(value, LinearLayout.LayoutParams(-1, toPixelUnits(14)))
        value.textSize = 8f
        value.translationX = 0f
        // A/B markers sit BETWEEN the range readout and the wheel, centered
        // on the wheel axis with a small (~1 mm) clearance above the wheel.
        topControls.addView(markColumn, LinearLayout.LayoutParams(-1, toPixelUnits(22)).apply {
            topMargin = toPixelUnits(4)
        })
        // Hidden SeekBar remains the shared motor-position adapter for A/B and LIDAR.
        val seek = SeekBar(this).apply {
            max = pdmovieMaxPosition
            progress = setupPrefs.getInt("pdmovie_focus_ui_position", pdmovieMinPosition)
                .coerceIn(pdmovieMinPosition, pdmovieMaxPosition)
            visibility = View.GONE
        }
        pdmovieFocusSeek = seek

        // The motor position remains the single source of truth; the glass wheel is its touch surface.
        val wheelTrack = FrameLayout(this).apply {
            val wheel = GlassFocusWheel(this@MonitorActivity).apply {
                focusLengthDegrees = setupPrefs.getInt("pdmovie_focus_length", 180).coerceIn(90, 360)
                minimum = pdmovieMinPosition
                maximum = pdmovieMaxPosition
                this.value = seek.progress
                onDragStarted = {
                    pdmovieAbMoveJob?.cancel(); pdmovieAbMoveJob = null
                    deactivateLidarForManualWheel()
                    pdmovieManualOverride = true
                }
                onValueChanged = { position, finished ->
                    seek.progress = position
                    value.text = "$position / $pdmovieMaxPosition"
                    setupPrefs.edit().putInt("pdmovie_focus_ui_position", position).apply()
                    if (finished) pdmovieBle?.sendPositionFinal(position)
                    else pdmovieBle?.sendPosition(position)
                }
            }
            pdmovieGlassWheel = wheel
            pdmovieBle?.setPositionRange(if (pdmovieLidarActive) 0 else pdmovieMinPosition, pdmovieMaxPosition)
            addView(wheel, FrameLayout.LayoutParams(toPixelUnits(76), -1, Gravity.CENTER))
        }
        // Keep SeekBar as the existing motor-state adapter, not as a visible slider.
        seek.visibility = View.GONE
        wheelTrack.addView(seek, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        // The wheel rail is centered on the same vertical axis as LIDAR AF and REC.
        // A/B sit immediately to its left without shifting that centerline.
        val wheelAndMarks = FrameLayout(this)
        wheelTrack.translationY = toPixelUnits(4).toFloat()
        wheelAndMarks.addView(
            wheelTrack,
            FrameLayout.LayoutParams(toPixelUnits(76), -1, Gravity.CENTER)
        )
        panel.addView(topControls, LinearLayout.LayoutParams(-1, toPixelUnits(64)))
        panel.addView(wheelAndMarks, LinearLayout.LayoutParams(-1, 0, 1f))
        val lp = FrameLayout.LayoutParams(toPixelUnits(136), toPixelUnits(300), Gravity.END or Gravity.TOP).apply {
            // Fixed top anchor; the lower edge is calculated from the REC position.
            marginEnd = toPixelUnits(6); topMargin = toPixelUnits(24); bottomMargin = 0
        }
        // Keep the wheel visible above the camera preview, but below normal controls/menus.
        // Place it immediately after the camera GLSurfaceView instead of at child index 0,
        // where SurfaceView composition could cover it completely.
        panel.elevation = toPixelUnits(2).toFloat()
        panel.translationZ = 0f
        val cameraIndex = root.indexOfChild(glSurfaceView)
        val wheelIndex = if (cameraIndex >= 0) cameraIndex + 1 else root.childCount
        root.addView(panel, wheelIndex.coerceIn(0, root.childCount), lp)
        pdmovieFocusPanel = panel
        updatePdmovieFocusPanel()
        applyToolRibbonViewport()
    }

    private fun updatePdmovieFocusPanel() {
        val connected = pdmovieEnabled && pdmovieBle?.isConnected == true
        pdmovieFocusPanel?.alpha = 1f
        pdmovieFocusPanel?.visibility = if (connected) View.VISIBLE else View.GONE
        if (::hudContainer.isInitialized) {
            applyPreviewViewport()
            val params = hudContainer.layoutParams as? FrameLayout.LayoutParams
            if (params != null) {
                // Center on the PHYSICAL display, not in the remaining width beside
                // the REMOTE AIR wheel. BLE connect/disconnect never shifts the HUD.
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.leftMargin = toPixelUnits(24)
                params.rightMargin = toPixelUnits(24)
                params.marginStart = toPixelUnits(24)
                params.marginEnd = toPixelUnits(24)
                hudContainer.layoutParams = params
            }
            // Keep the original menu proportions. Only the ribbon viewport is narrowed
            // to leave fixed lanes for the mini histogram and the PDMOVIE/REC controls.
            hudContainer.pivotX = hudContainer.width / 2f
            hudContainer.pivotY = hudContainer.height.toFloat()
            hudContainer.scaleX = 1f
            hudContainer.scaleY = 1f
            applyToolRibbonViewport()
            positionFocusPanelAboveRec()
        }
        // REC placement is intentionally not changed here. Its fixed position is
        // owned exclusively by alignHistogramAndRecToRibbon(), never by wheel state.
    }

    /** Shows the in-memory diagnostic journal and refreshes it while the dialog is open. */
    private fun showLiveDebugDialog() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val logView = TextView(this).apply {
            text = ConnectionDiagnostics.buildRealtimeReport()
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(logView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(350), 1f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun actionButton(label: String, onClick: () -> Unit) = android.widget.Button(this).apply {
            text = label
            textSize = 11f
            setOnClickListener { onClick() }
        }
        val clearButton = actionButton(resolveLocalizedText("CLEAR LOG", "LOG LEEREN")) {
            ConnectionDiagnostics.clearJournal()
            logView.text = ConnectionDiagnostics.buildRealtimeReport()
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            showInfoMessage(resolveLocalizedText("Debug log cleared", "Debug-Log geleert"))
        }
        val exportButton = actionButton(resolveLocalizedText("EXPORT LOG", "LOG EXPORT")) {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            debugLogExporter.launch("RokiCineMon_DEBUG_$stamp.log")
        }
        val copyButton = actionButton(resolveLocalizedText("COPY", "KOPIEREN")) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RokiCineMon DEBUG", ConnectionDiagnostics.buildExportReport()))
            showInfoMessage(resolveLocalizedText("Debug log copied", "Debug-Log kopiert"))
        }
        val closeButton = actionButton(resolveLocalizedText("CLOSE", "SCHLIESSEN")) { }
        listOf(clearButton, exportButton, copyButton, closeButton).forEach { button ->
            actions.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val dialog = AlertDialog.Builder(this, R.style.CineDialog)
            .setTitle(resolveLocalizedText("LIVE DEBUG", "LIVE-DEBUG"))
            .setView(root)
            .create()
        closeButton.setOnClickListener { dialog.dismiss() }

        val refreshHandler = Handler(Looper.getMainLooper())
        val refreshTask = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val updated = ConnectionDiagnostics.buildRealtimeReport()
                if (logView.text.toString() != updated) {
                    val wasAtBottom = scroll.getChildAt(0)?.let { child ->
                        scroll.scrollY + scroll.height >= child.height - dp(24)
                    } ?: true
                    logView.text = updated
                    if (wasAtBottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                }
                refreshHandler.postDelayed(this, 500L)
            }
        }
        dialog.setOnShowListener {
            refreshHandler.post(refreshTask)
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        dialog.setOnDismissListener { refreshHandler.removeCallbacks(refreshTask) }
        dialog.show()
    }

    private fun rebuildSetupControls() {
        setupChips.clear()
        val english = setupPrefs.getString("language", "en") != "de"
        val modes = usbController.liveviewModes
        val current = usbController.activeMode
        if (modes.isEmpty()) {
            val placeholder = createControlChip("LIVEVIEW", "-")
            placeholder.setOnClickListener {
                showInfoMessage(resolveLocalizedText("No camera connected via USB", "Keine Kamera per USB verbunden"))
            }
            setupChips.add(placeholder)
        } else {
            val orderedModes = modes.sortedBy { it.width.toLong() * it.height.toLong() }
            for ((index, mode) in orderedModes.withIndex()) {
                val active = current != null && current.width == mode.width && current.height == mode.height
                val qualityLabel = when (index) {
                    0 -> "LOW"
                    orderedModes.lastIndex -> "FINE"
                    else -> "STD"
                }
                val chip = createControlChip("LIVEVIEW", qualityLabel)
                chip.updateDisplayedValue(qualityLabel, active)
                chip.setOnClickListener {
                    usbController.selectPreviewMode(mode) { text ->
                        showInfoMessage(text)
                        rebuildSetupControls()
                    }
                }
                setupChips.add(chip)
            }
        }
        // Keep GL sharpness directly beside the LiveView quality choices (STD/FINE).
        setupChips.add(chipGlSharpness)

        // One save action commits both the selected start mode and all Cinema settings.
        val saveChip = createControlChip(if (english) "SAVE" else "SPEICHERN", if (english) "SAVE" else "SPEICHERN")
        saveChip.setOnClickListener {
            val savedMode = if (modes.isNotEmpty()) usbController.saveCurrentPreviewMode() else null
            if (savedMode != null) setupPrefs.edit().putBoolean("start_mode_user_saved", true).apply()
            saveAssistSettings()
            saveCinemaPanelPosition()
            saveChip.updateDisplayedValue(if (english) "SAVED" else "GESPEICHERT", true)
            val message = when {
                savedMode != null -> if (english) "Settings and start mode saved: $savedMode" else "Einstellungen und Startmodus gespeichert: $savedMode"
                modes.isEmpty() -> if (english) "Cinema settings saved (no active camera mode)" else "Cinema-Einstellungen gespeichert (kein Kameramodus aktiv)"
                else -> if (english) "Settings saved" else "Einstellungen gespeichert"
            }
            updateConnectionLabelImmediately(message)
        }
        setupChips.add(chipRecButton)
        setupChips.add(chipRecFrame)
        setupChips.add(chipLanguage)
        // Touch AF is opt-in and remains directly before the final Save button.
        val touchAfEnabled = setupPrefs.getBoolean("touch_af_enabled", false)
        val touchAfChip = createControlChip(if (english) "TOUCH AF" else "TOUCH AF", if (touchAfEnabled) "ON" else "OFF")
        touchAfChip.updateDisplayedValue(if (touchAfEnabled) "ON" else "OFF", touchAfEnabled)
        touchAfChip.setOnClickListener {
            val enabled = !setupPrefs.getBoolean("touch_af_enabled", false)
            setupPrefs.edit().putBoolean("touch_af_enabled", enabled).apply()
            glSurfaceView.touchAfEnabled = enabled
            touchAfChip.updateDisplayedValue(if (enabled) "ON" else "OFF", enabled)
        }
        setupChips.add(touchAfChip)

        // DEBUG stays before SAVE; SAVE remains the final Setup button.
        val debugChip = createControlChip("DEBUG", if (english) "LIVE LOG" else "LIVE-LOG")
        debugChip.setOnClickListener { showLiveDebugDialog() }
        setupChips.add(debugChip)
        // Save is deliberately the final item in the Setup ribbon.
        setupChips.add(saveChip)

        if (activeHudCategory == HUD_TAB_SETUP) populateToolRibbon(HUD_TAB_SETUP)
    }

    /** Builds the dedicated AUTOFOCUS ribbon; PDMOVIE is controlled here, not in SETUP. */
    private fun rebuildAutofocusControls() {
        autofocusChips.clear()
        val german = setupPrefs.getString("language", "en") == "de"
        val connected = pdmovieBle?.isConnected == true
        val power = createControlChip(if (german) "PDMOVIE EIN/AUS" else "PDMOVIE ON/OFF", if (pdmovieEnabled) "ON" else "OFF")
        power.updateDisplayedValue(if (connected) "ON" else if (pdmovieEnabled) "SUCHE" else "OFF", connected, 0xFF2388FF.toInt())
        power.setOnClickListener {
            val enabled = !pdmovieEnabled
            pdmovieEnabled = enabled
            setupPrefs.edit().putBoolean("pdmovie_enabled", enabled).apply()
            if (enabled) {
                pdmovieAutoConnectAttempted = false
                requestPdmoviePermissionsAndScan(autoOnly = false)
            } else {
                pdmovieBle?.disconnect()
                pdmovieAutoConnectAttempted = false
                pdmovieLidarActive = false
                updatePdmoviePositionRange()
            }
            power.updateDisplayedValue(if (pdmovieBle?.isConnected == true) "ON" else if (enabled) "SUCHE" else "OFF", pdmovieBle?.isConnected == true, 0xFF2388FF.toInt())
            updatePdmovieFocusPanel()
            rebuildAutofocusControls()
        }
        autofocusChips.add(power)

        // Calibration sits immediately to the right of the PDMOVIE power switch.
        val calibrate = createControlChip(
            if (german) "MOTOR KALIBRIEREN" else "CALIBRATE MOTOR",
            if (german) "START" else "START"
        )
        calibrate.setControlAvailability(pdmovieEnabled && connected)
        calibrate.setOnClickListener {
            if (!pdmovieEnabled) return@setOnClickListener
            if (pdmovieBle?.isConnected == true) pdmovieBle?.calibrate()
            else showInfoMessage(if (german) "REMOTE AIR ist noch nicht verbunden" else "REMOTE AIR is not connected yet")
        }
        autofocusChips.add(calibrate)

        val speed = createControlChip(if (german) "A/B GESCHW." else "A/B SPEED",
            setupPrefs.getInt("pdmovie_focus_speed", 5).coerceIn(1, 15).toString())
        pdmovieSpeedChip = speed
        speed.setControlAvailability(pdmovieEnabled && connected)
        speed.setOnClickListener { if (pdmovieEnabled && connected) showCinemaSubmenu("AF_SPEED") }
        autofocusChips.add(speed)

        val focusLength = setupPrefs.getInt("pdmovie_focus_length", 180).coerceIn(90, 360)
        val focusLengthChip = createControlChip(
            if (german) "FOCUS-LÄNGE" else "FOCUS THROW",
            "${focusLength}°"
        )
        pdmovieFocusLengthChip = focusLengthChip
        focusLengthChip.setControlAvailability(pdmovieEnabled && connected)
        focusLengthChip.setOnClickListener { if (pdmovieEnabled && connected) showCinemaSubmenu("FOCUS_LENGTH") }
        autofocusChips.add(focusLengthChip)

        if (activeHudCategory == 4) populateToolRibbon(4)
    }

    /** Keeps the A/B speed chip synchronized with both speed sliders immediately. */
    private fun refreshPdmovieSpeedChip(value: Int = setupPrefs.getInt("pdmovie_focus_speed", 5)) {
        val safeValue = value.coerceIn(1, 15)
        pdmovieSpeedChip?.updateDisplayedValue(safeValue.toString(), true, 0xFF2388FF.toInt())
    }

    /** True only for WB Manual 1–4 (the camera modes that expose a Kelvin adjustment). */
    private fun isKelvinControlAvailable(): Boolean {
        val wb = cameraDescs[CameraSettingCategory.WHITE_BALANCE]?.current ?: return false
        return wb in PanasonicProtocolCatalog.whiteBalanceKelvinCodes
    }

    /** Keeps both Kelvin entry points in the INFO bar and lower control ribbon in sync. */
    private fun refreshWhiteBalanceControl() {
        val available = isKelvinControlAvailable()
        if (::chipKelvin.isInitialized) chipKelvin.setControlAvailability(available)
        if (::infoKelvin.isInitialized) {
            infoKelvin.isEnabled = available
            infoKelvin.isClickable = available
            infoKelvin.isFocusable = available
            infoKelvin.alpha = if (available) 1.0f else 0.42f
            infoKelvin.contentDescription = if (available) "Kelvin ändern" else "Kelvin nur bei WB Manuell 1–4 verfügbar"
            (infoKelvin.parent as? View)?.apply {
                isEnabled = available
                isClickable = available
                isFocusable = available
                alpha = if (available) 1.0f else 0.42f
            }
        }
    }


    /** Shows every short app notification in the same compact banner below the top bar. */
    private fun showInfoMessage(message: CharSequence, durationMs: Long = 3_500L) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusHandler.removeCallbacks(hideStatusRunnable)
            statusText.text = message
            statusText.visibility = View.VISIBLE
            statusHandler.postDelayed(hideStatusRunnable, durationMs)
        } else {
            runOnUiThread { showInfoMessage(message, durationMs) }
        }
    }

    /**
     * Returns the persisted calibration result for a quality code. Before the first
     * successful calibration, fall back to the current LiveView measurement.
     */
    private fun isCinemaScopeDetected(code: Int? = selectedMovieQualityCode): Boolean {
        if (code == null) return false
        val key = when (code) {
            0x01AA -> "01aa"
            0x0195 -> "0195"
            else -> return false
        }
        if (setupPrefs.getBoolean("cinema_scope_${key}_tested", false)) {
            return setupPrefs.getBoolean("cinema_scope_$key", false)
        }
        return liveViewCinemaScopeDetected == true || cinemaScopeDetectedThisSession
    }

    /**
     * Resolves the selected S5 recording format using the live-view crop detector.
     * This state is maintained from incoming camera frames and does not depend on
     * whether the framing overlay is enabled or set to AUTO.
     */
    private fun updateFramingRecordingAspect(current: Int?, advertisedCodes: List<Int>) {
        if (!::framingOverlayView.isInitialized) return
        val c4kCodes = setOf(
            0x00DE, 0x00DF, 0x00E0, 0x00E2, 0x0143, 0x0144, 0x017A, 0x017B, 0x017C, 0x017D,
            0x017F, 0x0180, 0x0181, 0x0195, 0x01D7, 0x01D8, 0x01D9, 0x0290, 0x0291, 0x0292,
        )
        val fhdCodes = setOf(
            0x0041, 0x0044, 0x004A, 0x0099, 0x009C, 0x00A2, 0x00F5, 0x00F6,
            0x00F7, 0x00F8, 0x00F9, 0x00FA, 0x00FB, 0x015B, 0x015D, 0x015F,
            0x018C, 0x018D, 0x0190, 0x0191, 0x01CF, 0x01D0, 0x01D2, 0x01D3,
        )
        val uhd4kCodes = setOf(
            0x003D, 0x003F, 0x0095, 0x0097, 0x00E3, 0x00E4, 0x00E5, 0x00E6, 0x00E7,
            0x00E9, 0x0148, 0x0149, 0x014B, 0x018A, 0x018B, 0x018E, 0x018F,
            0x0196, 0x0197, 0x01B4, 0x01B5, 0x01CE, 0x01D1,
        )
        val anamorphic4kCodes = setOf(0x00EE, 0x00F1, 0x00F3, 0x00F4)
        val aspect = when {
            current == null -> null
            current == 0x01A6 || current == 0x0192 || current == 0x0194 || current == 0x0198 -> 3.0f / 2.0f // Open Gate 3:2 (6K/3K).
            current == 0x01AD || current == 0x01AC -> 16.0f / 9.0f // User-confirmed 5.9K 16:9.
            current == 0x01AA -> if (isCinemaScopeDetected(0x01AA)) 2.40f else 16.0f / 9.0f
            current == 0x0195 -> if (isCinemaScopeDetected(0x0195)) 2.39f else 4096.0f / 2160.0f
            current != null && current in c4kCodes -> 4096.0f / 2160.0f
            current != null && (current in fhdCodes || current in uhd4kCodes) -> 16.0f / 9.0f
            current != null && current in anamorphic4kCodes -> 4.0f / 3.0f
            else -> null
        }
        framingOverlayView.recordingAspectRatio = aspect
    }

    private fun maybeRunInitialCinemaScopeCalibration(current: Int, codes: List<Int>) {
        if (currentCameraModeDialCode != 0x0005 || camRecActive || !usbController.isConnected) return
        val needs01aa = (current == 0x01AA || 0x01AA in codes) &&
            !setupPrefs.getBoolean("cinema_scope_01aa_tested", false)
        val needs0195 = (current == 0x0195 || 0x0195 in codes) &&
            !setupPrefs.getBoolean("cinema_scope_0195_tested", false)
        if (needs01aa || needs0195) {
            showInfoMessage(resolveLocalizedText(
                "One-time CinemaScope format check …",
                "Einmalige CinemaScope-Formatprüfung läuft …"
            ))
            runCinemaScopeCalibration(current, codes, force = false)
        }
    }

    /**
     * Temporarily tests only the camera-advertised shared codes 0x01AA and 0x0195.
     * Each test is classified from an incoming LiveView frame (not overlay visibility),
     * then the exact originally selected Quality_Mode is restored and read back.
     */
    private fun runCinemaScopeCalibration(current: Int, codes: List<Int>, force: Boolean) {
        if (cinemaScopeScanInProgress || !usbController.isConnected) return
        if (currentCameraModeDialCode != 0x0005 || camRecActive) {
            if (force) showInfoMessage(resolveLocalizedText(
                "Calibration requires idle Creative Video mode",
                "Erkennung benötigt Creative Video im Standby"
            ))
            return
        }
        val candidates = listOf(0x01AA, 0x0195).filter { code ->
            (code == current || code in codes) &&
                (force || !setupPrefs.getBoolean(
                    if (code == 0x01AA) "cinema_scope_01aa_tested" else "cinema_scope_0195_tested",
                    false
                ))
        }
        if (candidates.isEmpty()) {
            if (force) {
                showInfoMessage(resolveLocalizedText(
                    "Neither untested CinemaScope candidate is advertised by the camera",
                    "Die Kamera meldet keinen noch ungeprüften CinemaScope-Kandidaten"
                ))
                showMovieQualitySubmenu(
                    chipMovieQuality, movieQualityShow8Bit, movieQualityBrowseAllIntra, movieQualityFormatFilter
                )
            }
            return
        }

        cinemaScopeScanInProgress = true
        val detected = mutableMapOf(0x01AA to false, 0x0195 to false)
        val testedCandidates = mutableSetOf<Int>()
        val original = current
        ConnectionDiagnostics.appendDiagnosticEntry(
            "CinemaScope-Kalibrierung START: original=0x%04X candidates=%s".format(
                original, candidates.joinToString { "0x%04X".format(it) }
            )
        )

        fun finishAfterRestore() {
            if (!usbController.isConnected) {
                cinemaScopeScanInProgress = false
                cinemaScopeScanAwaitingFrame = false
                showInfoMessage(resolveLocalizedText(
                    "Camera disconnected; REC list was not changed",
                    "Kamera getrennt; REC-Liste wurde nicht übernommen"
                ))
                return
            }
            usbController.writeMovieQualityMode(original) { writeOk, writeDetail ->
                usbController.readMovieQualityModes { restored, _, readDetail ->
                    val restoreConfirmed = restored == original
                    cinemaScopeScanInProgress = false
                    cinemaScopeScanAwaitingFrame = false
                    if (restoreConfirmed) {
                        val resultPrefs = setupPrefs.edit()
                        testedCandidates.forEach { testedCode ->
                            val suffix = if (testedCode == 0x01AA) "01aa" else "0195"
                            resultPrefs
                                .putBoolean("cinema_scope_$suffix", detected[testedCode] == true)
                                .putBoolean("cinema_scope_${suffix}_tested", true)
                        }
                        resultPrefs.apply()
                        cinemaScopeDetectedThisSession = detected.values.any { it }
                        liveViewCinemaScopeDetected = null
                        lastFrameGuideCameraAspect = -1f
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "CinemaScope-Kalibrierung OK: 01AA=%s 0195=%s; Original 0x%04X wiederhergestellt".format(
                                detected[0x01AA], detected[0x0195], original
                            )
                        )
                        showInfoMessage(if (testedCandidates.isNotEmpty()) {
                            resolveLocalizedText(
                                "REC list updated; original camera quality restored",
                                "REC-Liste aktualisiert; ursprüngliche Kameraqualität wiederhergestellt"
                            )
                        } else {
                            resolveLocalizedText(
                                "No test frame was confirmed; original camera quality restored",
                                "Kein gültiger Test-Frame bestätigt; ursprüngliche Aufnahmequalität wiederhergestellt"
                            )
                        })
                        refreshVideoQualityOnConnect()
                        if (force && ::chipMovieQuality.isInitialized) {
                            showMovieQualitySubmenu(
                                chipMovieQuality, movieQualityShow8Bit, movieQualityBrowseAllIntra, movieQualityFormatFilter
                            )
                        }
                    } else {
                        ConnectionDiagnostics.appendDiagnosticEntry(
                            "CinemaScope-Kalibrierung FEHLER: Wiederherstellung nicht bestätigt (write=$writeOk $writeDetail; read=$readDetail; current=$restored expected=$original)"
                        )
                        showInfoMessage(resolveLocalizedText(
                            "Could not verify the original recording quality. Please check the camera.",
                            "Ursprüngliche Aufnahmequalität konnte nicht bestätigt werden. Bitte Kamera prüfen."
                        ))
                    }
                }
            }
        }

        fun testCandidate(index: Int) {
            if (index >= candidates.size || !usbController.isConnected ||
                currentCameraModeDialCode != 0x0005 || camRecActive) {
                finishAfterRestore()
                return
            }
            val code = candidates[index]
            cinemaScopeScanAwaitingFrame = false
            cinemaScopeScanObservedAspect = null
            ConnectionDiagnostics.appendDiagnosticEntry(
                "CinemaScope-Kalibrierung: teste 0x%04X".format(code)
            )
            usbController.writeMovieQualityMode(code) { writeOk, detail ->
                ConnectionDiagnostics.appendDiagnosticEntry(
                    "CinemaScope-Kalibrierung: write 0x%04X %s; %s".format(
                        code, if (writeOk) "bestätigt" else "nicht bestätigt", detail
                    )
                )
                if (!writeOk) {
                    // Do not classify a mode whose PTP write/readback was not confirmed.
                    // It remains untested and can be retried after a later REC-list refresh.
                    testCandidate(index + 1)
                    return@writeMovieQualityMode
                }
                // Start sampling only after the PTP write has completed and the preview
                // acquisition has resumed, so a queued pre-switch frame cannot decide.
                cinemaScopeScanObservedAspect = null
                lastFrameGuideCameraAspect = -1f
                cinemaScopeScanAwaitingFrame = true
                // The camera may need several preview frames after a format change.
                // Keep the frame sampler active during this settling interval.
                window.decorView.postDelayed({
                    cinemaScopeScanAwaitingFrame = false
                    val aspect = cinemaScopeScanObservedAspect
                    if (aspect != null) {
                        detected[code] = aspect >= 2.20f
                        testedCandidates.add(code)
                    }
                    ConnectionDiagnostics.appendDiagnosticEntry(
                        "CinemaScope-Kalibrierung: 0x%04X LiveViewAspect=%s erkannt=%s".format(
                            code,
                            aspect?.let { "%.3f".format(java.util.Locale.US, it) } ?: "kein Frame",
                            detected[code]
                        )
                    )
                    testCandidate(index + 1)
                }, 1800L)
            }
        }

        testCandidate(0)
    }

    /** Applies a connection-status label update immediately on the UI thread. */
    private fun refreshVideoQualityOnConnect() {
        if (!usbController.isConnected) return
        usbController.readMovieQualityModes { current, codes, _ ->
            cachedMovieQualityCurrent = current
            cachedMovieQualityCodes = codes.toList()
            movieQualityModesLoaded = true
            selectedMovieQualityCode = current
            updateFramingRecordingAspect(current, codes)
            // Calibrate each advertised shared quality code once. Persisted per-code
            // results survive reconnects; newly advertised codes can be added later.
            if (current != null) maybeRunInitialCinemaScopeCalibration(current, codes)
            if (current != null) {
                val short = mapOf(
                    0x003D to "4K 420 8Bit 30p", 0x003F to "4K 420 8Bit 24p",
                    0x0041 to "FHD 420 8Bit 60p", 0x0044 to "FHD 420 8Bit 30p",
                    0x004A to "FHD 420 8Bit 24p", 0x00DE to "C4K 422 10Bit 24p",
                    0x00DF to "C4K 420 8Bit 24p", 0x00E3 to "4K 420 8Bit 60p",
                    0x00E4 to "4K 422 10Bit 30p", 0x00E6 to "4K 422 10Bit 24p",
                    0x017A to "C4K ALL-I 30p", 0x00E0 to "C4K ALL-I 23.98p",
                    0x00E2 to "C4K ALL-I True 24p", 0x00E5 to "4K ALL-I 30p",
                    0x00E7 to "4K ALL-I 23.98p", 0x00E9 to "4K ALL-I True 24p",
                    0x00F5 to "FHD ALL-I 60p", 0x00F7 to "FHD ALL-I 30p",
                    0x00F9 to "FHD ALL-I 23.98p", 0x00FB to "FHD ALL-I True 24p",
                    0x00EE to "4K-A ALL-I 30p", 0x00F1 to "4K-A ALL-I 23.98p",
                    0x00F4 to "4K-A ALL-I True 24p", 0x00F3 to "4K-A 422 10Bit 24p",
                    0x00F6 to "FHD 422 10Bit 60p", 0x00F8 to "FHD 422 10Bit 30p",
                    0x00FA to "FHD 422 10Bit 24p", 0x017B to "C4K 420 8Bit 60p",
                    0x017C to "C4K 420 8Bit 30p", 0x017D to "C4K 422 10Bit 30p",
                    // Pixel/Pixel NTSC short labels for the main Aufnahmequalität chip/status.
                    0x0095 to "4K 420 8Bit 30p", 0x0097 to "4K 420 8Bit 24p",
                    0x0099 to "FHD 420 8Bit 60p", 0x009C to "FHD 420 8Bit 30p",
                    0x00A2 to "FHD 420 8Bit 24p", 0x0143 to "C4K 422 10Bit 24p",
                    0x0144 to "C4K 420 8Bit 24p", 0x0148 to "4K 420 8Bit 60p",
                    0x0149 to "4K 422 10Bit 30p", 0x014B to "4K 422 10Bit 24p",
                    0x015B to "FHD 422 10Bit 60p", 0x015D to "FHD 422 10Bit 30p",
                    0x015F to "FHD 422 10Bit 24p", 0x017F to "C4K 420 8Bit 60p",
                    0x0180 to "C4K 420 8Bit 30p", 0x0181 to "C4K 422 10Bit 30p",
                    0x01B4 to "4K 420 10Bit 60p",
                    0x018A to "4K 420 8Bit 50p", 0x018B to "4K 422 10Bit 25p",
                    0x018C to "FHD 422 10Bit 50p", 0x018D to "FHD 422 10Bit 25p",
                    0x018E to "4K 420 8Bit 50p", 0x018F to "4K 422 10Bit 25p",
                    0x0190 to "FHD 422 10Bit 50p", 0x0191 to "FHD 422 10Bit 25p",
                    0x01B5 to "4K 420 10Bit 50p", 0x01D1 to "4K 420 8Bit 25p",
                    0x01D2 to "FHD 420 8Bit 50p", 0x01D3 to "FHD 420 8Bit 25p",
                    0x0290 to "C4K 422 10Bit 25p", 0x0291 to "C4K 420 8Bit 25p",
                    0x0292 to "C4K 420 8Bit 50p",
                    0x0196 to "4K 420 10Bit 60p", 0x0197 to "4K 420 10Bit 50p",
                    0x01CE to "4K 420 8Bit 25p", 0x01CF to "FHD 420 8Bit 50p",
                    0x01D0 to "FHD 420 8Bit 25p", 0x01D7 to "C4K 422 10Bit 25p",
                    0x01D8 to "C4K 420 8Bit 25p", 0x01D9 to "C4K 420 8Bit 50p",
                    // S5 unlocked normal recording modes confirmed/reported by the user.
                    0x0192 to "3K Open Gate 3:2 10Bit 60p",
                    0x0194 to "3K Open Gate 3:2 10Bit 24p",
                    0x0198 to "3K Open Gate 3:2 10Bit 48p",
                    0x0195 to if (isCinemaScopeDetected(0x0195)) "CinemaScope · 10-Bit · 48p" else "C4K 10-Bit · 48p",
                    0x01A6 to "6K Open Gate 3:2 10Bit 24p",
                    0x01AD to "5.9K 10Bit 30p",
                    0x01AA to if (isCinemaScopeDetected(0x01AA)) "CinemaScope · 10-Bit · 24p" else "5.9K · 10-Bit · 24p",
                    0x01AC to "5.9K 10Bit 25p"
                )
                val sqStatusLabels = mapOf(
                    0x00B4 to "FHD 24p", 0x0014 to "FHD 30p", 0x0012 to "FHD 60p",
                    0x00B3 to "4K 24p", 0x00B1 to "4K 30p",
                    0x0015 to "FHD 25p", 0x0013 to "FHD 50p", 0x00B2 to "4K 25p"
                )
                val label = if (currentCameraModeDialCode == 0x000C) {
                    sqStatusLabels[current] ?: "S&Q"
                } else {
                    short[current] ?: "0x%04X".format(current)
                }
                infoMovieQuality.text = label
                if (!::chipMovieQuality.isInitialized) return@readMovieQualityModes
                chipMovieQuality.updateDisplayedValue(resolveLocalizedText("SELECT", "AUSWAHL"), false)
            } else {
                selectedMovieQualityCode = null
                infoMovieQuality.text = "-"
                chipMovieQuality.updateDisplayedValue(resolveLocalizedText("SELECT", "AUSWAHL"), false)
            }
        }
    }

    private fun updateConnectionLabelImmediately(message: String) = showInfoMessage(message)

    // -------------------------------------------------------------------------
    // USB-only PTP connection
    // -------------------------------------------------------------------------

    /** Searches for an attached compatible camera and requests USB access when needed. */
    private fun beginUsbCameraSearch() {
        if (usbController.isBusy) return
        val listConnectedCameras = usbController.listConnectedCameras()
        when (listConnectedCameras.size) {
            0 -> updateConnectionLabelImmediately(resolveLocalizedText("Connect Lumix via USB-C … (tap to search again)", "Lumix per USB-C anschließen … (Tippen zum erneuten Suchen)"))
            1 -> usbController.connectCamera(listConnectedCameras.first())
            else -> {
                val labels = listConnectedCameras.map { "${it.productName ?: "USB-Kamera"} (VID ${it.vendorId}, PID ${it.productId})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(resolveLocalizedText("Select USB camera", "USB-Kamera auswählen"))
                    .setItems(labels) { _, which -> usbController.connectCamera(listConnectedCameras[which]) }
                    .setNegativeButton(resolveLocalizedText("CANCEL", "ABBRECHEN"), null)
                    .show()
            }
        }
    }

    private val usbAttachReceiver = object : android.content.BroadcastReceiver() {
        /** Handles a system broadcast related to USB device access. */
        override fun onReceive(context: Context?, intent: Intent?) {
            val receivedIntent = intent ?: return
            when (receivedIntent.action) {
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    window.decorView.postDelayed({ beginUsbCameraSearch() }, 600L)
                }
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detached = if (Build.VERSION.SDK_INT >= 33) {
                        receivedIntent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        receivedIntent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
                    }
                    if (::usbController.isInitialized) usbController.handleUsbDeviceDetached(detached)
                }
            }
        }
    }

    /**
     * Called directly by the USB JPEG decode thread. Keep the frame path off the
     * main thread: only the GL request and View invalidations are thread-safe here.
     */
    /** Passes a decoded camera image to the preview renderer and scope-analysis pipeline. */
    private fun displayDecodedPreview(bitmap: Bitmap) {
        if (isFinishing || isDestroyed || bitmap.isRecycled) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (lastUsbPresentedAtMs != 0L) {
            val gapMs = nowMs - lastUsbPresentedAtMs
            if (gapMs >= 500L) ConnectionDiagnostics.appendDiagnosticEntry("APP-FRAME-LÜCKE: ${gapMs} ms zwischen fertigen Bitmaps am Anzeige-Eingang")
        }
        lastUsbPresentedAtMs = nowMs
        val glSubmitStarted = android.os.SystemClock.elapsedRealtime()
        glSurfaceView.renderer.submitCameraFrame(bitmap)
        // FrameGuideOverlay uses the same source aspect as the GL renderer. This is
        // important because 4K UHD (16:9) and C4K (17:9) leave different side bars
        // on a tall phone display even though the GLSurfaceView itself is unchanged.
        val cameraAspect = bitmap.width.toFloat() / bitmap.height.toFloat()
        if (cinemaScopeScanInProgress && cinemaScopeScanAwaitingFrame) {
            cinemaScopeScanObservedAspect = cameraAspect
        }
        if (kotlin.math.abs(cameraAspect - lastFrameGuideCameraAspect) > 0.001f) {
            lastFrameGuideCameraAspect = cameraAspect
            // Wide CinemaScope live-view frames are approximately 2.4:1; normal
            // 5.9K (16:9) and C4K (17:9) frames are substantially narrower.
            // Keep this detector active regardless of framing overlay visibility/mode.
            val detected = cameraAspect >= 2.20f
            val previous = liveViewCinemaScopeDetected
            // Keep the current crop for AUTO framing, but separately latch the fact
            // that CinemaScope is available for this USB session. The quality labels
            // must not revert when the user switches to a normal recording mode.
            liveViewCinemaScopeDetected = detected
            if (detected) cinemaScopeDetectedThisSession = true
            ConnectionDiagnostics.appendDiagnosticEntry(
                "CinemaScope-Erkennung: LiveView=${bitmap.width}x${bitmap.height}, Seitenverhältnis=${"%.3f".format(java.util.Locale.US, cameraAspect)}, erkannt=$detected"
            )
            if (::framingOverlayView.isInitialized) {
                framingOverlayView.post {
                    if (!isFinishing && !isDestroyed && ::framingOverlayView.isInitialized) {
                        framingOverlayView.cameraAspectRatio = cameraAspect
                    }
                }
            }
            if (previous != detected) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateFramingRecordingAspect(selectedMovieQualityCode, emptyList())
                        selectedMovieQualityCode?.let { code ->
                            if (currentCameraModeDialCode == 0x000C) {
                                infoMovieQuality.text = when (code) {
                                    0x00B4 -> "FHD 24p"; 0x0014 -> "FHD 30p"; 0x0012 -> "FHD 60p"
                                    0x00B3 -> "4K 24p"; 0x00B1 -> "4K 30p"
                                    0x0015 -> "FHD 25p"; 0x0013 -> "FHD 50p"; 0x00B2 -> "4K 25p"
                                    else -> "0x%04X".format(code)
                                }
                            } else {
                                when (code) {
                                    0x01AA -> infoMovieQuality.text = if (isCinemaScopeDetected(0x01AA)) "CinemaScope · 10-Bit · 24p" else "5.9K · 10-Bit · 24p"
                                    0x0195 -> infoMovieQuality.text = if (isCinemaScopeDetected(0x0195)) "CinemaScope · 10-Bit · 48p" else "C4K · 10-Bit · 48p"
                                }
                            }
                        }
                        // The quality menu may have been rendered before the first wide
                        // LiveView frame arrived. Rebuild it as soon as the detector changes,
                        // preserving the user's current filter and bit-depth tab.
                        if (detected && movieQualityModesLoaded &&
                            cinemaSubmenuKind == "CAMERA_VIDEO_QUALITY" &&
                            ::chipMovieQuality.isInitialized && usbController.isConnected) {
                            showMovieQualitySubmenu(
                                chipMovieQuality,
                                movieQualityShow8Bit,
                                movieQualityBrowseAllIntra,
                                movieQualityFormatFilter,
                            )
                        }
                    }
                }
            }
        }
        glSurfaceView.requestRender()
        val glSubmitMs = android.os.SystemClock.elapsedRealtime() - glSubmitStarted
        if (glSubmitMs >= 40L) ConnectionDiagnostics.appendDiagnosticEntry("OPENGL-ÜBERGABE: ${glSubmitMs} ms für submitCameraFrame/requestRender")

        liveviewActive = true

        val activeScope = scopeDockView.scopeType
        val scopeNowMs = android.os.SystemClock.elapsedRealtime()
        if (scopeDockView.scopeEnabled && activeScope != ScopeRenderMode.OFF &&
            scopeNowMs - lastUsbScopeComputeMs >= USB_SCOPE_INTERVAL_MS &&
            isComputingScope.compareAndSet(false, true)) {
            lastUsbScopeComputeMs = scopeNowMs
            val zoom = scopeDockView.vectorscopeZoom
            lifecycleScope.launch(Dispatchers.Default) {
                try {
                    synchronized(scopePipeline) {
                        scopePipeline.analyzeSourceBitmap(bitmap, activeScope, zoom)
                    }
                    scopeDockView.submitScopeVisualization()
                } finally {
                    isComputingScope.set(false)
                }
            }
        }
    }


}

private const val USB_SCOPE_INTERVAL_MS = 40L
private const val INFO_POLL_INTERVAL_MS = 2000L
private const val MODE_DIAL_POLL_INTERVAL_MS = 500L
private const val HUD_TAB_CAMERA = 1
private const val HUD_TAB_SETUP = 3
