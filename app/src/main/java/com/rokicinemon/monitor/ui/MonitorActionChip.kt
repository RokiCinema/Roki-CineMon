package com.rokicinemon.monitor.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Renders a compact monitor control with a caption, value, and availability state. */
class MonitorActionChip(context: Context) : LinearLayout(context) {

    private val captionView = TextView(context)
    private val valueView = TextView(context)
    private val underline = View(context)
    private val chipShape = GradientDrawable()

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        isFocusable = true
        minimumWidth = toPixelUnits(71)
        // Compact vertical geometry: preserve readable text while reducing empty space.
        setPadding(toPixelUnits(5), toPixelUnits(3), toPixelUnits(5), toPixelUnits(3))

        chipShape.cornerRadius = toPixelUnits(7).toFloat()
        chipShape.setColor(MonitorVisualStyle.PANEL)
        chipShape.setStroke(toPixelUnits(1), MonitorVisualStyle.STROKE)
        setBackground(RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), chipShape, null))

        captionView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.6f)
            setTextColor(MonitorVisualStyle.CAPTION)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.12f
            maxLines = 1
            gravity = Gravity.CENTER
        }
        valueView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f)
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            gravity = Gravity.CENTER
        }
        addView(captionView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(valueView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = toPixelUnits(0) })
        addView(underline, LayoutParams(LayoutParams.MATCH_PARENT, toPixelUnits(2)).apply { topMargin = toPixelUnits(1) })
        underline.setBackgroundColor(Color.TRANSPARENT)
    }

    /** Updates the control caption displayed by the chip. */
    fun updateCaption(text: String) {
        captionView.text = text.uppercase()
    }

    /** Updates the value text displayed by the control chip. */
    fun updateDisplayedValue(text: String, active: Boolean = false, accent: Int = MonitorVisualStyle.ACCENT) {
        // Avoid reassigning an unchanged value during periodic camera polling; this keeps
        // the chip visually stable and prevents subtle text flicker.
        if (valueView.text?.toString() != text) valueView.text = text
        valueView.setTextColor(if (active) accent else Color.WHITE)
        underline.setBackgroundColor(if (active) accent else Color.TRANSPARENT)
        chipShape.setStroke(toPixelUnits(1), if (active) applyAlphaToColor(accent, 0x80) else MonitorVisualStyle.STROKE)
    }

    /** Enables or disables the control according to the current camera state. */
    fun setControlAvailability(available: Boolean) {
        isEnabled = available
        alpha = if (available) 1f else 0.35f
    }

    /** Converts density-independent dimensions into physical screen pixels. */
    private fun toPixelUnits(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** Returns the supplied color with the requested alpha component. */
    private fun applyAlphaToColor(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
