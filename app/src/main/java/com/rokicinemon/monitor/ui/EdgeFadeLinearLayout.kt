package com.rokicinemon.monitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.AttributeSet
import android.widget.LinearLayout

/** Fades both ends of the fixed bottom navigation into the live preview. */
class EdgeFadeLinearLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {
    private val density = resources.displayMetrics.density
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    init {
        setWillNotDraw(false)
        clipChildren = true
        clipToPadding = true
    }

    override fun draw(canvas: Canvas) {
        if (width <= 0 || height <= 0) {
            super.draw(canvas)
            return
        }
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.draw(canvas)
        // A longer 12% fade at each edge gives the menu a soft floating finish.
        val fadeWidth = (width * 0.12f).coerceAtMost(72f * density)
        val fadeEnd = fadeWidth / width.toFloat()
        maskPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            intArrayOf(0x00000000, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0x00000000),
            floatArrayOf(0f, fadeEnd, 1f - fadeEnd, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
        maskPaint.shader = null
        canvas.restoreToCount(layer)
    }
}
