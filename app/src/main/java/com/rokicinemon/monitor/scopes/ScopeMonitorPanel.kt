package com.rokicinemon.monitor.scopes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.os.Handler
import android.os.Looper
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Manuell verschiebbares Video-Scope (Waveform, RGB-Parade, Vectorscope, Histogramm).
 */
class ScopeMonitorPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile var scopeType: ScopeRenderMode = ScopeRenderMode.OFF
        set(value) { field = value; invalidate() }

    /** Visibility is controlled independently from the selected scope mode. */
    var scopeEnabled: Boolean = false
        set(value) { field = value; visibility = if (value) VISIBLE else INVISIBLE; if (value) { controlsVisible = true; uiHandler.removeCallbacks(autoHideControls); uiHandler.postDelayed(autoHideControls, 3000L) }; invalidate() }

    /** Called after a user finishes manually moving the floating scope panel. */
    var onPositionChanged: (() -> Unit)? = null

    @Volatile var vectorscopeZoom: Float = 1.0f
    var scopeOpacity: Float = 0.80f
        set(value) {
            field = value.coerceIn(0.20f, 0.95f)
            invalidate()
        }

    var scopeSize: ScopePanelSize = ScopePanelSize.MEDIUM
    /** Compact docked histogram mode used by the SCOPE double-tap shortcut. */
    private var scopeTypeBeforeCompact: ScopeRenderMode = ScopeRenderMode.WAVEFORM
    var compactHistogram: Boolean = false
        set(value) {
            if (field == value) return
            if (value) {
                // Remember the active normal scope before replacing it with the docked histogram.
                scopeTypeBeforeCompact = scopeType.takeUnless { it == ScopeRenderMode.OFF || it == ScopeRenderMode.HISTOGRAM }
                    ?: ScopeRenderMode.WAVEFORM
                field = true
                scopeType = ScopeRenderMode.HISTOGRAM
                controlsVisible = false
                transparencyControlVisible = false
            } else {
                field = false
                scopeType = scopeTypeBeforeCompact
                scopeEnabled = true
                controlsVisible = true
                showControls()
                onMiniHistogramDismissed?.invoke()
            }
            invalidate()
        }
    var onScopeModeChanged: ((ScopeRenderMode) -> Unit)? = null
    /** Invoked when the user double-taps anywhere inside the open Scope area. */
    var onMiniHistogramRequested: (() -> Unit)? = null
    /** Invoked after a double-tap returns from the docked histogram to the full scope. */
    var onMiniHistogramDismissed: (() -> Unit)? = null
    var onScopeSettingsChanged: (() -> Unit)? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var transparencyControlVisible = false
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var touchAction = 0
    private val autoHideControls = Runnable { controlsVisible = false; transparencyControlVisible = false; invalidate() }
    var pipeline: ExposureAnalysisEngine? = null

    private val screenDensity = resources.displayMetrics.density
    /** Converts density-independent dimensions into physical screen pixels. */
    private fun toPixelUnits(v: Float) = v * screenDensity

    private var dX = 0f
    private var dY = 0f
    private var startClickTime = 0L
    private var isDragging = false
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var doubleTapCandidate = false

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(110, 160, 170, 180)
        strokeWidth = toPixelUnits(1f)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(46, 210, 220, 230)
        strokeWidth = toPixelUnits(0.8f)
    }
    private val gridMajorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(96, 210, 220, 230)
        strokeWidth = toPixelUnits(1f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 190, 198, 206)
        textSize = toPixelUnits(8.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val skinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(210, 255, 171, 0)
        strokeWidth = toPixelUnits(1.2f)
        pathEffect = DashPathEffect(floatArrayOf(toPixelUnits(6f), toPixelUnits(4f)), 0f)
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(190, 255, 255, 255)
        strokeWidth = toPixelUnits(1f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = toPixelUnits(1.3f)
        strokeJoin = Paint.Join.ROUND
    }

    private val panelRect = RectF()
    private val plotRect = RectF()
    private val path = Path()

    init {
        // Keep the panel measured while disabled so its default position is valid when enabled.
        visibility = INVISIBLE
    }

    /** Submits newly calculated scope data to the panel for display. */
    fun submitScopeVisualization() {
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ Touch

    /** Hides the toolbar immediately for the compact histogram dock. */
    fun hideScopeControls() {
        controlsVisible = false
        transparencyControlVisible = false
        uiHandler.removeCallbacks(autoHideControls)
        invalidate()
    }

    private fun showControls() {
        controlsVisible = true
        uiHandler.removeCallbacks(autoHideControls)
        uiHandler.postDelayed(autoHideControls, 3000L)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // The docked histogram only responds to a double-tap, which restores the
        // previous full-size scope mode. A single tap remains display-only.
        if (compactHistogram) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val timeout = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
                    val slop = android.view.ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
                    val dx = event.x - lastTapX
                    val dy = event.y - lastTapY
                    doubleTapCandidate = lastTapUpTime > 0L &&
                        event.eventTime - lastTapUpTime in 1..timeout &&
                        dx * dx + dy * dy <= slop * slop
                    touchStartX = event.x
                    touchStartY = event.y
                    isDragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                    if (kotlin.math.abs(event.x - touchStartX) > slop || kotlin.math.abs(event.y - touchStartY) > slop) isDragging = true
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (doubleTapCandidate && !isDragging) {
                        doubleTapCandidate = false
                        lastTapUpTime = 0L
                        compactHistogram = false
                        scopeEnabled = true
                        onScopeModeChanged?.invoke(scopeType)
                        onScopeSettingsChanged?.invoke()
                    } else if (!isDragging) {
                        lastTapUpTime = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> { doubleTapCandidate = false; return true }
            }
            return true
        }
        val toolbarTop = toPixelUnits(5f)
        val toolbarBottom = toPixelUnits(39f)
        val iconWidth = width / 5f
        val resizeSize = toPixelUnits(24f)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x; touchStartY = event.y
                startClickTime = event.eventTime; isDragging = false
                val doubleTapTimeout = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
                val doubleTapSlop = android.view.ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
                val dx = event.x - lastTapX
                val dy = event.y - lastTapY
                doubleTapCandidate = lastTapUpTime > 0L &&
                    event.eventTime - lastTapUpTime in 1..doubleTapTimeout &&
                    dx * dx + dy * dy <= doubleTapSlop * doubleTapSlop
                touchAction = when {
                    event.x >= width - resizeSize && event.y >= height - resizeSize -> 3
                    controlsVisible && event.y in toolbarTop..toolbarBottom -> 1
                    controlsVisible && transparencyControlVisible && event.y in toPixelUnits(42f)..toPixelUnits(68f) -> 2
                    else -> 0
                }
                if (touchAction != 0) uiHandler.removeCallbacks(autoHideControls)
                dX = x - event.rawX; dY = y - event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (touchAction) {
                    2 -> {
                        scopeOpacity = (0.20f + (event.x / width.toFloat()).coerceIn(0f, 1f) * 0.75f)
                        onScopeSettingsChanged?.invoke()
                    }
                    3 -> {
                        val parentView = parent as? View
                        val newWidth = (width + event.x - touchStartX).toInt().coerceIn(toPixelUnits(180f).toInt(), toPixelUnits(620f).toInt())
                        val newHeight = (height + event.y - touchStartY).toInt().coerceIn(toPixelUnits(110f).toInt(), toPixelUnits(420f).toInt())
                        layoutParams = layoutParams.apply { width = newWidth; height = newHeight }
                        touchStartX = event.x; touchStartY = event.y
                        clampToParent()
                        isDragging = true; onPositionChanged?.invoke()
                    }
                    0 -> {
                        if (event.x - touchStartX > toPixelUnits(8f) || event.y - touchStartY > toPixelUnits(8f) || touchStartX - event.x > toPixelUnits(8f) || touchStartY - event.y > toPixelUnits(8f)) {
                            x = event.rawX + dX; y = event.rawY + dY
                            clampToParent()
                            isDragging = true
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP && doubleTapCandidate && !isDragging) {
                    // The gesture belongs to the open Scope panel itself (toolbar or plot),
                    // not to the CINEMA > SCOPE chip. Consume it before normal tap actions.
                    doubleTapCandidate = false
                    lastTapUpTime = 0L
                    touchAction = 0
                    compactHistogram = true
                    scopeType = ScopeRenderMode.HISTOGRAM
                    controlsVisible = false
                    transparencyControlVisible = false
                    uiHandler.removeCallbacks(autoHideControls)
                    invalidate()
                    onMiniHistogramRequested?.invoke()
                    performClick()
                    return true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && !isDragging) {
                    lastTapUpTime = event.eventTime
                    lastTapX = event.x
                    lastTapY = event.y
                } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    doubleTapCandidate = false
                }
                if (touchAction == 1 && !isDragging) {
                    val index = (event.x / iconWidth).toInt().coerceIn(0, 4)
                    when (index) {
                        0 -> { scopeType = ScopeRenderMode.WAVEFORM; onScopeModeChanged?.invoke(scopeType) }
                        1 -> { scopeType = ScopeRenderMode.RGB_PARADE; onScopeModeChanged?.invoke(scopeType) }
                        2 -> { scopeType = ScopeRenderMode.VECTORSCOPE; onScopeModeChanged?.invoke(scopeType) }
                        3 -> { scopeType = ScopeRenderMode.HISTOGRAM; onScopeModeChanged?.invoke(scopeType) }
                        4 -> transparencyControlVisible = !transparencyControlVisible
                    }
                    showControls()
                } else if (touchAction == 2) {
                    onScopeSettingsChanged?.invoke(); showControls()
                } else if (touchAction == 0 && !isDragging) {
                    // Tapping the scope only reveals/restarts its controls; it never changes opacity.
                    showControls()
                    performClick()
                } else if (isDragging) { onPositionChanged?.invoke(); showControls() }
                touchAction = 0
                return true
            }
        }
        return true
    }

    /** Keeps the complete floating Scope panel inside its parent/screen bounds. */
    private fun clampToParent() {
        val parentView = parent as? View ?: return
        val boundedWidth = width.coerceAtMost(parentView.width.coerceAtLeast(1))
        val boundedHeight = height.coerceAtMost(parentView.height.coerceAtLeast(1))
        if (boundedWidth != width || boundedHeight != height) {
            layoutParams = layoutParams.apply { width = boundedWidth; height = boundedHeight }
        }
        x = x.coerceIn(0f, (parentView.width - boundedWidth).coerceAtLeast(0).toFloat())
        y = y.coerceIn(0f, (parentView.height - boundedHeight).coerceAtLeast(0).toFloat())
    }

    /** Performs the accessibility click action associated with this view. */
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // ------------------------------------------------------------------ Zeichnen

    /** Draws the current view state onto the supplied canvas. */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val activePipeline = pipeline ?: return
        if (!scopeEnabled || scopeType == ScopeRenderMode.OFF) return

        val w = width.toFloat()
        val h = height.toFloat()
        panelRect.set(0f, 0f, w, h)
        panelPaint.color = Color.argb((if (compactHistogram) 205 else (scopeOpacity * 255).toInt()), 12, 14, 17)
        canvas.drawRoundRect(panelRect, toPixelUnits(5f), toPixelUnits(5f), panelPaint)
        if (compactHistogram) {
            borderPaint.color = Color.argb(150, 220, 225, 230)
            canvas.drawRoundRect(panelRect, toPixelUnits(5f), toPixelUnits(5f), borderPaint)
            synchronized(activePipeline) { drawCompactLumaHistogram(canvas, w, h, activePipeline) }
            return
        }

        if (controlsVisible) drawScopeToolbar(canvas, w, h)
        val top = toPixelUnits(if (controlsVisible && transparencyControlVisible) 72f else if (controlsVisible) 44f else 8f)
        synchronized(activePipeline) {
            when (scopeType) {
                ScopeRenderMode.WAVEFORM -> drawWaveformTrace(canvas, w, h, top, activePipeline, parade = false)
                ScopeRenderMode.RGB_PARADE -> drawWaveformTrace(canvas, w, h, top, activePipeline, parade = true)
                ScopeRenderMode.VECTORSCOPE -> drawChromaPlot(canvas, w, h, top, activePipeline)
                ScopeRenderMode.HISTOGRAM -> drawLumaHistogram(canvas, w, h, top, activePipeline)
                ScopeRenderMode.OFF -> Unit
            }
        }
    }

    private fun drawScopeToolbar(canvas: Canvas, w: Float, h: Float) {
        val left = toPixelUnits(5f); val top = toPixelUnits(4f); val gap = toPixelUnits(3f)
        val cellW = (w - left * 2 - gap * 4) / 5f
        val modes = arrayOf(ScopeRenderMode.WAVEFORM, ScopeRenderMode.RGB_PARADE, ScopeRenderMode.VECTORSCOPE, ScopeRenderMode.HISTOGRAM)
        for (i in 0..4) {
            val l = left + i * (cellW + gap); val r = l + cellW
            fillPaint.color = if (i < 4 && scopeType == modes[i] || i == 4 && transparencyControlVisible) Color.argb(210, 62, 54, 18) else Color.argb(145, 18, 21, 25)
            canvas.drawRoundRect(l, top, r, top + toPixelUnits(31f), toPixelUnits(5f), toPixelUnits(5f), fillPaint)
            val cx = (l + r) / 2f; val cy = top + toPixelUnits(15.5f); val radius = toPixelUnits(7f)
            linePaint.color = if (i < 4 && scopeType == modes[i]) Color.rgb(255, 205, 45) else Color.WHITE
            linePaint.strokeWidth = toPixelUnits(1.8f)
            when (i) {
                0 -> { val p = Path().apply { moveTo(cx-radius,cy+radius/2); lineTo(cx-radius/3,cy-radius/2); lineTo(cx,cy+radius/3); lineTo(cx+radius/2,cy-radius/2); lineTo(cx+radius,cy+radius/2) }; canvas.drawPath(p,linePaint) }
                1 -> { for (j in 0..2) { fillPaint.color = intArrayOf(Color.RED,Color.GREEN,Color.BLUE)[j]; canvas.drawRect(cx-toPixelUnits(7f)+j*toPixelUnits(7f),cy-toPixelUnits(8f),cx-toPixelUnits(3f)+j*toPixelUnits(7f),cy+toPixelUnits(8f),fillPaint) } }
                2 -> { canvas.drawCircle(cx,cy,radius,linePaint); canvas.drawLine(cx-radius-toPixelUnits(2f),cy,cx+radius+toPixelUnits(2f),cy,linePaint); canvas.drawLine(cx,cy-radius-toPixelUnits(2f),cx,cy+radius+toPixelUnits(2f),linePaint) }
                3 -> { val heights=floatArrayOf(.35f,.75f,.5f,.95f,.45f); for(j in heights.indices) canvas.drawRect(cx-toPixelUnits(9f)+j*toPixelUnits(4f),cy+toPixelUnits(8f)-toPixelUnits(16f)*heights[j],cx-toPixelUnits(6f)+j*toPixelUnits(4f),cy+toPixelUnits(8f),linePaint) }
                4 -> { canvas.drawCircle(cx,cy,radius,linePaint); fillPaint.color=Color.WHITE; canvas.drawRect(cx,cy-radius-toPixelUnits(1f),cx+radius+toPixelUnits(2f),cy+radius+toPixelUnits(1f),fillPaint) }
            }
        }
        if (transparencyControlVisible) {
            val y = toPixelUnits(43f); val x1 = toPixelUnits(14f); val x2 = w - toPixelUnits(42f)
            fillPaint.color = Color.argb(130, 20, 23, 27); canvas.drawRoundRect(toPixelUnits(5f), y, w-toPixelUnits(5f), y+toPixelUnits(25f), toPixelUnits(4f),toPixelUnits(4f),fillPaint)
            linePaint.color = Color.argb(130,255,255,255); linePaint.strokeWidth=toPixelUnits(3f); canvas.drawLine(x1,y+toPixelUnits(13f),x2,y+toPixelUnits(13f),linePaint)
            linePaint.color=Color.rgb(255,205,45); canvas.drawLine(x1,y+toPixelUnits(13f),x1+(x2-x1)*((scopeOpacity-.2f)/.75f),y+toPixelUnits(13f),linePaint)
            fillPaint.color=Color.WHITE; canvas.drawCircle(x1+(x2-x1)*((scopeOpacity-.2f)/.75f),y+toPixelUnits(13f),toPixelUnits(5f),fillPaint)
        }
        // Bottom-right resize affordance
        linePaint.color=Color.WHITE; linePaint.strokeWidth=toPixelUnits(1.4f)
        val rx=w-toPixelUnits(7f); val ry=h-toPixelUnits(7f)
        canvas.drawLine(rx-toPixelUnits(12f),ry,rx,ry-toPixelUnits(12f),linePaint)
        canvas.drawLine(rx-toPixelUnits(7f),ry,rx,ry-toPixelUnits(7f),linePaint)
    }

    /** Draws the waveform trace and its reference markings. */
    private fun drawWaveformTrace(
        canvas: Canvas, w: Float, h: Float, top: Float,
        pipe: ExposureAnalysisEngine, parade: Boolean,
    ) {
        val left = toPixelUnits(30f)
        plotRect.set(left, top, w - toPixelUnits(10f), h - toPixelUnits(10f))

        for (ire in 0..100 step 10) {
            val y = plotRect.bottom - plotRect.height() * ire / 100f
            canvas.drawLine(plotRect.left, y, plotRect.right, y, if (ire % 50 == 0) gridMajorPaint else gridPaint)
            if (ire % 20 == 0 || ire == 100) {
                val text = ire.toString()
                canvas.drawText(text, plotRect.left - toPixelUnits(5f) - labelPaint.measureText(text), y + toPixelUnits(3f), labelPaint)
            }
        }
        if (parade) {
            val third = plotRect.width() / 3f
            canvas.drawLine(plotRect.left + third, plotRect.top, plotRect.left + third, plotRect.bottom, gridPaint)
            canvas.drawLine(plotRect.left + 2 * third, plotRect.top, plotRect.left + 2 * third, plotRect.bottom, gridPaint)
        }
        canvas.drawBitmap(
            if (parade) pipe.paradeBitmap else pipe.waveformBitmap,
            null, plotRect, bitmapPaint,
        )
    }

    /** Draws the vectorscope distribution and its reference guides. */
    private fun drawChromaPlot(canvas: Canvas, w: Float, h: Float, top: Float, pipe: ExposureAnalysisEngine) {
        val side = minOf(w - toPixelUnits(16f), h - top - toPixelUnits(8f))
        val cx = w / 2f
        val cy = top + (h - top - toPixelUnits(4f)) / 2f
        val half = side / 2f
        plotRect.set(cx - half, cy - half, cx + half, cy + half)

        canvas.drawBitmap(pipe.vectorscopeBitmap, null, plotRect, bitmapPaint)

        canvas.drawCircle(cx, cy, half, gridMajorPaint)
        canvas.drawCircle(cx, cy, half * 0.5f, gridPaint)
        canvas.drawLine(cx - half, cy, cx + half, cy, gridPaint)
        canvas.drawLine(cx, cy - half, cx, cy + half, gridPaint)

        // Hauttonlinie (I-Linie), 123° gegen +Cb
        val skinAngle = Math.toRadians(123.0)
        canvas.drawLine(
            cx, cy,
            cx + (cos(skinAngle) * half).toFloat(),
            cy - (sin(skinAngle) * half).toFloat(),
            skinPaint,
        )

        val targets = arrayOf(
            Triple("R", 0.75f to 0f, 0f), Triple("G", 0f to 0.75f, 0f),
            Triple("B", 0f to 0f, 0.75f), Triple("Cy", 0f to 0.75f, 0.75f),
            Triple("Mg", 0.75f to 0f, 0.75f), Triple("Yl", 0.75f to 0.75f, 0f),
        )
        val zoom = vectorscopeZoom
        for ((label, rg, b) in targets) {
            val r = rg.first
            val g = rg.second
            val cb = -0.1146f * r - 0.3854f * g + 0.5f * b
            val cr = 0.5f * r - 0.4542f * g - 0.0458f * b
            val tx = cx + cb * side * zoom
            val ty = cy - cr * side * zoom
            if (tx < plotRect.left || tx > plotRect.right || ty < plotRect.top || ty > plotRect.bottom) continue
            val s = toPixelUnits(4.5f)
            canvas.drawRect(tx - s, ty - s, tx + s, ty + s, targetPaint)
            canvas.drawText(label, tx + s + toPixelUnits(2f), ty + toPixelUnits(3f), labelPaint)
        }
    }

    /** Minimal white luminance histogram for the small lower-left dock. */
    private fun drawCompactLumaHistogram(canvas: Canvas, w: Float, h: Float, pipe: ExposureAnalysisEngine) {
        plotRect.set(toPixelUnits(6f), toPixelUnits(5f), w - toPixelUnits(6f), h - toPixelUnits(5f))
        val maxCount = pipe.maxHistCount.coerceAtLeast(1).toFloat()
        path.reset()
        path.moveTo(plotRect.left, plotRect.bottom)
        for (i in 0 until 256) {
            val value = sqrt((pipe.histL[i] / maxCount).coerceAtMost(1f))
            path.lineTo(plotRect.left + i * (plotRect.width() / 255f), plotRect.bottom - value * plotRect.height())
        }
        path.lineTo(plotRect.right, plotRect.bottom)
        path.close()
        fillPaint.color = Color.WHITE
        fillPaint.alpha = 225
        canvas.drawPath(path, fillPaint)
        fillPaint.alpha = 255
    }

    /** Draws the luminance histogram. */
    private fun drawLumaHistogram(canvas: Canvas, w: Float, h: Float, top: Float, pipe: ExposureAnalysisEngine) {
        plotRect.set(toPixelUnits(12f), top, w - toPixelUnits(12f), h - toPixelUnits(18f))
        for (i in 0..4) {
            val x = plotRect.left + plotRect.width() * i / 4f
            canvas.drawLine(x, plotRect.top, x, plotRect.bottom, if (i == 0 || i == 4) gridMajorPaint else gridPaint)
            val text = "${i * 25}"
            canvas.drawText(text, (x - labelPaint.measureText(text) / 2f).coerceIn(2f, w - 20f), h - toPixelUnits(5f), labelPaint)
        }
        canvas.drawLine(plotRect.left, plotRect.bottom, plotRect.right, plotRect.bottom, gridMajorPaint)

        val maxCount = pipe.maxHistCount.coerceAtLeast(1).toFloat()
        drawHistogramChannel(canvas, pipe.histR, maxCount, Color.rgb(255, 82, 82), 70)
        drawHistogramChannel(canvas, pipe.histG, maxCount, Color.rgb(105, 240, 174), 70)
        drawHistogramChannel(canvas, pipe.histB, maxCount, Color.rgb(68, 138, 255), 70)
        drawHistogramChannel(canvas, pipe.histL, maxCount, Color.rgb(245, 245, 245), 0)
    }

    /** Draws one color channel of the histogram. */
    private fun drawHistogramChannel(canvas: Canvas, bins: IntArray, maxCount: Float, color: Int, fillAlpha: Int) {
        val step = plotRect.width() / 255f
        path.reset()
        path.moveTo(plotRect.left, plotRect.bottom)
        for (i in 0 until 256) {
            val v = sqrt((bins[i] / maxCount).coerceAtMost(1f))
            path.lineTo(plotRect.left + i * step, plotRect.bottom - v * plotRect.height())
        }
        if (fillAlpha > 0) {
            val line = Path(path)
            path.lineTo(plotRect.right, plotRect.bottom)
            path.close()
            fillPaint.color = color
            fillPaint.alpha = fillAlpha
            canvas.drawPath(path, fillPaint)
            linePaint.color = color
            linePaint.alpha = 210
            canvas.drawPath(line, linePaint)
        } else {
            linePaint.color = color
            linePaint.alpha = 230
            canvas.drawPath(path, linePaint)
        }
    }
}
