package com.rokicinemon.monitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/** Straight glass focus scale with a subtle 3D finish and top/bottom fade. */
class GlassFocusWheel(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val surface = Paint(3)
    private val glassRim = Paint(3).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = 0x88DCEBFA.toInt()
    }
    private val topSheen = Paint(3)
    private val leftHighlight = Paint(3).apply {
        color = 0x55FFFFFF
        strokeWidth = 1f * density
    }
    private val rightShade = Paint(3).apply {
        color = 0x66000000
        strokeWidth = 2f * density
    }
    private val innerGlow = Paint(3).apply {
        color = 0x18FFFFFF
        strokeWidth = 1f * density
    }
    private val major = Paint(3).apply {
        color = 0xFFF0F4F7.toInt()
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val minor = Paint(3).apply {
        color = 0xFFD2DCE3.toInt()
        strokeWidth = density
        strokeCap = Paint.Cap.ROUND
    }
    private val marker = Paint(3).apply {
        color = 0xFFFFC83D.toInt()
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(3).apply {
        color = 0x33FFC83D
        strokeWidth = 12f * density
        strokeCap = Paint.Cap.ROUND
    }

    var minimum = 0
    var maximum = 15500
    var value = 500
        set(v) { field = v.coerceIn(minimum, maximum); invalidate() }
    /** Degrees of lens focus throw represented by one full-height finger swipe. */
    var focusLengthDegrees: Int = 180
        set(v) { field = v.coerceIn(90, 360); invalidate() }
    var onValueChanged: ((Int, Boolean) -> Unit)? = null
    var onDragStarted: (() -> Unit)? = null
    private var lastY = 0f
    private var dragging = false
    private var dragStarted = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Keep the complete 1dp outline inside the View. A 1px inset was too
        // small on high-density screens, where the stroke was clipped at the
        // lower edge and made the bottom curve look flattened/uneven.
        // Keep the stroke center comfortably inside the canvas so anti-aliasing
        // cannot shave off the lower arc on dense displays. A round join also
        // prevents a visually flat transition where the side meets the bottom.
        val rimInset = glassRim.strokeWidth * 0.5f + 4f * density
        val bounds = RectF(rimInset, rimInset, w - rimInset, h - rimInset)
        val radius = 18f * density

        // Straight upright glass: a beveled translucent material, with NO curved
        // geometry or perspective transform. Depth comes only from linear lighting.
        surface.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xD52B3540.toInt(), 0xB5111922.toInt(), 0xD0080D13.toInt()),
            floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(bounds, radius, radius, surface)
        surface.shader = null

        // Fine glass rim and a restrained upper reflection make the surface read as
        // glass without bending the scale or distorting any tick/number.
        canvas.drawRoundRect(bounds, radius, radius, glassRim)
        topSheen.shader = LinearGradient(
            0f, 0f, 0f, h * 0.34f,
            intArrayOf(0x38FFFFFF, 0x12FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(bounds.left + density, bounds.top + density,
            bounds.right - density, bounds.top + h * 0.34f, radius, radius, topSheen)
        topSheen.shader = null
        val edgeInset = 5f * density
        canvas.drawLine(edgeInset, radius, edgeInset, h - radius, leftHighlight)
        canvas.drawLine(edgeInset + 2f * density, radius, edgeInset + 2f * density, h - radius, innerGlow)
        canvas.drawLine(w - edgeInset, radius, w - edgeInset, h - radius, rightShade)

        // Numeric labels are intentionally omitted. Short and long white ticks
        // share one centered vertical axis, making the wheel visually balanced.
        val center = h * .5f
        val step = 17f * density
        val span = 16
        val range = max(1, maximum - minimum).toFloat()
        val valuePerTick = range * step / max(1f, h)
        val tickCoordinate = (value - minimum).coerceAtLeast(0).toFloat() / valuePerTick
        val baseTick = kotlin.math.floor(tickCoordinate).toInt()
        val fractionalTravel = tickCoordinate - baseTick
        val tickCenterX = w * .5f
        for (i in -span..span) {
            val y = center + (fractionalTravel - i) * step
            if (y < 4f * density || y > h - 4f * density) continue
            val edgeDistance = minOf(y, h - y) / max(1f, h * .5f)
            val fade = smoothFade(edgeDistance)
            val isMajor = (baseTick + i) % 3 == 0
            val halfLen = if (isMajor) 9f * density else 4.5f * density
            val paint = if (isMajor) major else minor
            paint.alpha = ((if (isMajor) 245 else 165) * fade).toInt().coerceIn(0, 255)
            canvas.drawLine(tickCenterX - halfLen, y, tickCenterX + halfLen, y, paint)
        }
        major.alpha = 255
        minor.alpha = 255

        // Stationary yellow index is centered on the same axis as the white ticks.
        canvas.drawLine(tickCenterX - 14f * density, center, tickCenterX + 14f * density, center, glow)
        canvas.drawLine(tickCenterX - 14f * density, center, tickCenterX + 14f * density, center, marker)
        canvas.drawCircle(tickCenterX, center, 3f * density, marker)
    }

    private fun smoothFade(edgeDistance: Float): Float {
        // Fully readable through the central ~58%; feathered to transparency at either end.
        val t = ((edgeDistance - 0.18f) / 0.42f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastY = event.y
                dragging = true
                dragStarted = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val dy = lastY - event.y
                val range = max(1, maximum - minimum)
                // Keep the motor endpoints unchanged; Focus Throw changes only
                // the required finger travel. 90° uses the full motor range per
                // wheel-height of finger travel, while 360° uses one quarter.
                // Therefore 360° requires four times the finger travel of 90°
                // to move between the same motor positions.
                val throwFactor = 90f / focusLengthDegrees.coerceIn(90, 360)
                val effectiveRange = range * throwFactor
                val delta = (dy / max(1f, height.toFloat()) * effectiveRange).toInt()
                if (delta != 0) {
                    if (!dragStarted) {
                        dragStarted = true
                        onDragStarted?.invoke()
                    }
                    value = (value + delta).coerceIn(minimum, maximum)
                    onValueChanged?.invoke(value, false)
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                dragStarted = false
                onValueChanged?.invoke(value, true)
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
