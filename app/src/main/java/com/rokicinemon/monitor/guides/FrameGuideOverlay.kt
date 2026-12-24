package com.rokicinemon.monitor.guides

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Describes a framing guide aspect ratio. */
enum class FrameAspectRatio(val label: String, val ratio: Float) {
    OFF("OFF", 0.0f),
    AUTO("AUTO", 0.0f),
    RATIO_2_40("2.40:1", 2.40f),
    RATIO_2_39("2.39:1", 2.39f),
    RATIO_2_35("2.35:1", 2.35f),
    RATIO_1_85("1.85:1", 1.85f),
    RATIO_16_9("16:9", 16.0f / 9.0f),
    RATIO_17_9("17:9 / C4K", 4096.0f / 2160.0f),
    RATIO_3_2("3:2", 3.0f / 2.0f),
    RATIO_9_16("9:16", 9.0f / 16.0f),
    RATIO_4_3("4:3", 4.0f / 3.0f),
    RATIO_1_1("1:1", 1.0f)
}

/**
 * Professional cinema framing guides, curtain masking, and composition grids:
 * - Aspect ratios: AUTO, 2.40:1, 2.39:1, 2.35:1, 1.85:1, 17:9, 16:9, 3:2, 9:16, 4:3, 1:1
 * - Curtain masking opacity: 0%, 50%, 75%, 100%
 * - Overlays: Rule of Thirds, Golden Ratio, Center Crosshair, 80% Title & 90% Action Safe Areas
 */
class FrameGuideOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var activeRatio: FrameAspectRatio = FrameAspectRatio.OFF
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Native camera-frame aspect ratio before desqueeze. The GL renderer fits this
     * image inside the preview surface; frame guides must use that same image rect,
     * not the phone's full (usually much taller) preview viewport.
     */
    var cameraAspectRatio: Float = 16.0f / 9.0f
        set(value) {
            field = value.takeIf { it.isFinite() && it > 0f } ?: (16.0f / 9.0f)
            invalidate()
        }

    /** Native recording aspect ratio resolved from the camera's Movie Quality enum. */
    var recordingAspectRatio: Float? = null
        set(value) {
            field = value?.takeIf { it.isFinite() && it > 0f }
            invalidate()
        }

    /** Matches the renderer's anamorphic expansion when DESQUEEZE is enabled. */
    var anamorphicRatio: Float = 1.0f
        set(value) {
            field = value.takeIf { it.isFinite() && it > 0f } ?: 1.0f
            invalidate()
        }

    var maskOpacity: Float = 0.75f // 0.0f, 0.50f, 0.75f, 1.0f
        set(value) {
            field = value.coerceIn(0.0f, 1.0f)
            invalidate()
        }

    var showRuleOfThirds: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var showGoldenRatio: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var showCrosshair: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var showSafeAreas: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    // Pre-allocated rects and paints (Zero GC)
    private val frameRect = RectF()
    private val contentRect = RectF()
    private val maskTopRect = RectF()
    private val maskBottomRect = RectF()
    private val maskLeftRect = RectF()
    private val maskRightRect = RectF()

    private val maskPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 213, 232) // Cyan framing guide; distinct from white preview and red REC borders.
        strokeWidth = 2.0f * resources.displayMetrics.density // 2 dp
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        strokeWidth = 1.0f
        style = Paint.Style.STROKE
    }
    private val goldenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 204, 0) // Amber for golden ratio
        strokeWidth = 1.0f
        style = Paint.Style.STROKE
    }
    private val safePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(100, 0, 229, 255) // Cyan for safe areas
        strokeWidth = 1.0f
        style = Paint.Style.STROKE
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        strokeWidth = 2.0f
        style = Paint.Style.STROKE
    }

    /**
     * Calculates framing box coordinates based on [aspectRatio] within [viewW] x [viewH].
     */
    /** Computes the same centered FIT rectangle used by the OpenGL preview renderer. */
    fun calculateContentBounds(aspectRatio: Float, viewW: Float, viewH: Float, outRect: RectF) {
        if (aspectRatio <= 0f || viewW <= 0f || viewH <= 0f) {
            outRect.set(0f, 0f, viewW, viewH)
            return
        }
        val viewAspect = viewW / viewH
        if (aspectRatio > viewAspect) {
            val contentH = viewW / aspectRatio
            val top = (viewH - contentH) / 2f
            outRect.set(0f, top, viewW, top + contentH)
        } else {
            val contentW = viewH * aspectRatio
            val left = (viewW - contentW) / 2f
            outRect.set(left, 0f, left + contentW, viewH)
        }
    }

    /** Fits a guide ratio inside the actual camera-image rectangle. */
    fun calculateGuideBounds(aspectRatio: Float, content: RectF, outRect: RectF) {
        if (aspectRatio <= 0f) {
            outRect.set(content)
            return
        }
        val contentAspect = content.width() / content.height()
        if (aspectRatio > contentAspect) {
            val boxH = content.width() / aspectRatio
            val top = content.centerY() - boxH / 2f
            outRect.set(content.left, top, content.right, top + boxH)
        } else {
            val boxW = content.height() * aspectRatio
            val left = content.centerX() - boxW / 2f
            outRect.set(left, content.top, left + boxW, content.bottom)
        }
    }

    fun calculateGuideBounds(aspectRatio: Float, viewW: Float, viewH: Float, outRect: RectF) {
        if (aspectRatio <= 0.0f) {
            outRect.set(0.0f, 0.0f, viewW, viewH)
            return
        }
        val viewAspect = viewW / viewH
        if (aspectRatio > viewAspect) {
            val boxH = viewW / aspectRatio
            val top = (viewH - boxH) / 2.0f
            outRect.set(0.0f, top, viewW, top + boxH)
        } else {
            val boxW = viewH * aspectRatio
            val left = (viewW - boxW) / 2.0f
            outRect.set(left, 0.0f, left + boxW, viewH)
        }
    }

    /** Draws the current view state onto the supplied canvas. */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        // Match MonitorGraphicsEngine.buildViewProjectionMatrix(): the camera image is
        // aspect-fitted inside the full phone preview. FRAME guides are relative to that
        // displayed camera image, never to the phone panel or its black side bars.
        val displayedPreviewAspect = cameraAspectRatio * anamorphicRatio
        calculateContentBounds(displayedPreviewAspect, w, h, contentRect)
        val selectedGuideAspect = when (activeRatio) {
            FrameAspectRatio.OFF -> null
            FrameAspectRatio.AUTO -> (recordingAspectRatio ?: cameraAspectRatio) * anamorphicRatio
            else -> activeRatio.ratio
        }
        if (selectedGuideAspect == null) {
            frameRect.set(contentRect)
        } else {
            calculateGuideBounds(selectedGuideAspect, contentRect, frameRect)
        }

        // 1. Draw curtain masks only INSIDE the actual camera-image rectangle.
        // The phone's own pillarbox/letterbox remains untouched.
        if (selectedGuideAspect != null && maskOpacity > 0.0f) {
            maskPaint.color = Color.argb((maskOpacity * 255).toInt(), 0, 0, 0)

            if (frameRect.top > contentRect.top) {
                maskTopRect.set(contentRect.left, contentRect.top, contentRect.right, frameRect.top)
                canvas.drawRect(maskTopRect, maskPaint)
            }
            if (frameRect.bottom < contentRect.bottom) {
                maskBottomRect.set(contentRect.left, frameRect.bottom, contentRect.right, contentRect.bottom)
                canvas.drawRect(maskBottomRect, maskPaint)
            }
            if (frameRect.left > contentRect.left) {
                maskLeftRect.set(contentRect.left, contentRect.top, frameRect.left, contentRect.bottom)
                canvas.drawRect(maskLeftRect, maskPaint)
            }
            if (frameRect.right < contentRect.right) {
                maskRightRect.set(frameRect.right, contentRect.top, contentRect.right, contentRect.bottom)
                canvas.drawRect(maskRightRect, maskPaint)
            }
        }

        // 2. Draw Active Frame Border
        if (selectedGuideAspect != null) {
            canvas.drawRect(frameRect, borderPaint)
        }

        val boxW = frameRect.width()
        val boxH = frameRect.height()

        // 3. Rule of Thirds Grid
        if (showRuleOfThirds) {
            val x1 = frameRect.left + boxW / 3.0f
            val x2 = frameRect.left + (boxW * 2.0f) / 3.0f
            val y1 = frameRect.top + boxH / 3.0f
            val y2 = frameRect.top + (boxH * 2.0f) / 3.0f

            canvas.drawLine(x1, frameRect.top, x1, frameRect.bottom, gridPaint)
            canvas.drawLine(x2, frameRect.top, x2, frameRect.bottom, gridPaint)
            canvas.drawLine(frameRect.left, y1, frameRect.right, y1, gridPaint)
            canvas.drawLine(frameRect.left, y2, frameRect.right, y2, gridPaint)
        }

        // 4. Golden Ratio Grid (phi = 1.618034, 1 - 1/phi = 0.381966)
        if (showGoldenRatio) {
            val gx1 = frameRect.left + boxW * 0.381966f
            val gx2 = frameRect.left + boxW * 0.618034f
            val gy1 = frameRect.top + boxH * 0.381966f
            val gy2 = frameRect.top + boxH * 0.618034f

            canvas.drawLine(gx1, frameRect.top, gx1, frameRect.bottom, goldenPaint)
            canvas.drawLine(gx2, frameRect.top, gx2, frameRect.bottom, goldenPaint)
            canvas.drawLine(frameRect.left, gy1, frameRect.right, gy1, goldenPaint)
            canvas.drawLine(frameRect.left, gy2, frameRect.right, gy2, goldenPaint)
        }

        // 5. Center Crosshair
        if (showCrosshair) {
            val cx = frameRect.centerX()
            val cy = frameRect.centerY()
            val arm = 24.0f
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crosshairPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crosshairPaint)
        }

        // 6. Action Safe (90%) and Title Safe (80%) Areas
        if (showSafeAreas) {
            // 90% Action Safe
            val actionInsetX = boxW * 0.05f
            val actionInsetY = boxH * 0.05f
            canvas.drawRect(
                frameRect.left + actionInsetX,
                frameRect.top + actionInsetY,
                frameRect.right - actionInsetX,
                frameRect.bottom - actionInsetY,
                safePaint
            )

            // 80% Title Safe
            val titleInsetX = boxW * 0.10f
            val titleInsetY = boxH * 0.10f
            canvas.drawRect(
                frameRect.left + titleInsetX,
                frameRect.top + titleInsetY,
                frameRect.right - titleInsetX,
                frameRect.bottom - titleInsetY,
                safePaint
            )
        }
    }
}
