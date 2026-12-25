package com.rokicinemon.monitor.rendering

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector

/**
 * Custom GLSurfaceView managing OpenGL ES 3.0 lifecycle and cinema touch gestures:
 * - 2-finger Pinch-to-Zoom (up to 4.0x) & Pan
 * - Single tap to trigger Touch AF when enabled
 * - Double tap to toggle HUD visibility
 * - Split-screen wipe drag when active
 */
class MonitorPreviewSurface @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    val renderer = MonitorGraphicsEngine(context.applicationContext)

    var onSingleTapListener: (() -> Unit)? = null
    var onTouchAfListener: ((rawX: Float, rawY: Float, normX: Float, normY: Float) -> Unit)? = null
    var touchAfEnabled: Boolean = false
    private val scaleDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector


    init {
        // Request OpenGL ES 3.0 context
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true

        val scaleListener = object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            /** Applies the current pinch gesture to the preview zoom. */
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newScale = (renderer.zoomScale * detector.scaleFactor).coerceIn(1.0f, 4.0f)
                renderer.zoomScale = newScale
                constrainPanOffset()
                requestRender()
                return true
            }
        }
        scaleDetector = ScaleGestureDetector(context, scaleListener)

        val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
            /** Handles a confirmed single-tap gesture on the preview. */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (touchAfEnabled) {
                    // Invert the same translate-then-scale transform used by the GL renderer,
                    // so touch AF still targets the visible image point when zoomed and panned.
                    val viewX = (e.x / width.toFloat()) * 2.0f - 1.0f
                    val viewY = 1.0f - (e.y / height.toFloat()) * 2.0f
                    val imageX = ((viewX - renderer.panX) / renderer.zoomScale + 1.0f) * 0.5f
                    val imageY = (1.0f - (viewY - renderer.panY) / renderer.zoomScale) * 0.5f
                    val normX = imageX.coerceIn(0.0f, 1.0f)
                    val normY = imageY.coerceIn(0.0f, 1.0f)
                    onTouchAfListener?.invoke(e.x, e.y, normX, normY)
                }
                return true
            }

            /** Handles a double-tap gesture on the preview. */
            override fun onDoubleTap(e: MotionEvent): Boolean {
                onSingleTapListener?.invoke()
                return true
            }
            /** Applies drag movement to the preview position. */
            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {

                // If split-screen wipe is active with single finger, adjust wipe divider
                if (renderer.splitWipeEnabled && e2.pointerCount == 1 && renderer.zoomScale <= 1.05f) {
                    val newWipe = (e2.x / width.toFloat()).coerceIn(0.05f, 0.95f)
                    renderer.splitWipePosition = newWipe
                    requestRender()
                    return true
                }

                // If zoomed in, pan around the frame
                if (renderer.zoomScale > 1.0f) {
                    val panDeltaX = -(distanceX / width.toFloat()) * 2.0f
                    val panDeltaY = (distanceY / height.toFloat()) * 2.0f
                    renderer.panX += panDeltaX
                    renderer.panY += panDeltaY
                    constrainPanOffset()
                    requestRender()
                    return true
                }
                return false
            }
        }
        gestureDetector = GestureDetector(context, gestureListener)
    }

    /** Clamps the preview pan offset so the image remains within the allowed movement range. */
    private fun constrainPanOffset() {
        val maxPanX = (renderer.zoomScale - 1.0f)
        val maxPanY = (renderer.zoomScale - 1.0f)
        renderer.panX = renderer.panX.coerceIn(-maxPanX, maxPanX)
        renderer.panY = renderer.panY.coerceIn(-maxPanY, maxPanY)
    }

    /** Processes preview gestures: tap/HUD, double-tap zoom reset, pinch and pan. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val scaleHandled = scaleDetector.onTouchEvent(event)
        val gestureHandled = gestureDetector.onTouchEvent(event)
        return scaleHandled || gestureHandled || super.onTouchEvent(event)
    }
}
