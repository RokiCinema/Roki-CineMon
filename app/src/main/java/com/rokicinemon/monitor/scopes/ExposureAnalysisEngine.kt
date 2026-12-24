package com.rokicinemon.monitor.scopes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.util.Arrays

/** Identifies the exposure-scope visualization shown in the monitor panel. */
enum class ScopeRenderMode {
    OFF,
    WAVEFORM,
    RGB_PARADE,
    VECTORSCOPE,
    HISTOGRAM
}

/** Defines the available display sizes for the exposure-scope panel. */
enum class ScopePanelSize(val label: String, val widthDp: Int, val heightDp: Int) {
    SMALL("S", 260, 150),
    MEDIUM("M", 340, 192),
    LARGE("L", 440, 248)
}

/**
 * Processing engine for waveform, RGB parade, vectorscope, and histogram data.
 *
 */
class ExposureAnalysisEngine {

    companion object {
        const val DOWNSAMPLE_WIDTH = 384
        const val DOWNSAMPLE_HEIGHT = 216

        /** Uses true 8-bit steps along the brightness axis. */
        const val LEVELS = 256
        const val PARADE_CHANNEL_WIDTH = 128
        const val VECTORSCOPE_SIZE = 256

        private const val DENSITY_LUT_SIZE = 64
    }

    private val scopeBitmap = Bitmap.createBitmap(DOWNSAMPLE_WIDTH, DOWNSAMPLE_HEIGHT, Bitmap.Config.ARGB_8888)
    private val scopeCanvas = Canvas(scopeBitmap)
    private val scopeRect = Rect(0, 0, DOWNSAMPLE_WIDTH, DOWNSAMPLE_HEIGHT)
    private val scopePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    val downsamplePixels = IntArray(DOWNSAMPLE_WIDTH * DOWNSAMPLE_HEIGHT)

    // Sample counter: column multiplied by the number of levels.
    internal val waveformBins = IntArray(DOWNSAMPLE_WIDTH * LEVELS)
    private val paradeBinsR = IntArray(PARADE_CHANNEL_WIDTH * LEVELS)
    private val paradeBinsG = IntArray(PARADE_CHANNEL_WIDTH * LEVELS)
    private val paradeBinsB = IntArray(PARADE_CHANNEL_WIDTH * LEVELS)
    internal val vectorscopeBins = IntArray(VECTORSCOPE_SIZE * VECTORSCOPE_SIZE)

    // Completed trace data; row zero represents the top edge and the brightest value.
    val waveformBitmap: Bitmap = Bitmap.createBitmap(DOWNSAMPLE_WIDTH, LEVELS, Bitmap.Config.ARGB_8888)
    val paradeBitmap: Bitmap = Bitmap.createBitmap(PARADE_CHANNEL_WIDTH * 3, LEVELS, Bitmap.Config.ARGB_8888)
    val vectorscopeBitmap: Bitmap = Bitmap.createBitmap(VECTORSCOPE_SIZE, VECTORSCOPE_SIZE, Bitmap.Config.ARGB_8888)
    private val waveformPixels = IntArray(DOWNSAMPLE_WIDTH * LEVELS)
    private val paradePixels = IntArray(PARADE_CHANNEL_WIDTH * 3 * LEVELS)
    private val vectorscopePixels = IntArray(VECTORSCOPE_SIZE * VECTORSCOPE_SIZE)

    // Histogramm
    val histR = IntArray(256)
    val histG = IntArray(256)
    val histB = IntArray(256)
    val histL = IntArray(256)
    var maxHistCount = 1

    /** Sample counter: column multiplied by the number of levels. */
    private val densityLut = IntArray(DENSITY_LUT_SIZE) { i ->
        if (i == 0) 0 else (70 + 185 * Math.sqrt(i / (DENSITY_LUT_SIZE - 1.0))).toInt().coerceIn(0, 255)
    }

    /** Maps sample density to the alpha value used by the scope renderer. */
    private fun toDensityAlpha(count: Int): Int =
        densityLut[if (count >= DENSITY_LUT_SIZE) DENSITY_LUT_SIZE - 1 else count]

    /** Creates the reduced analysis image used by the exposure-scope calculations. */
    fun shrinkSourceBitmap(srcPixels: IntArray, srcWidth: Int, srcHeight: Int) {
        val xRatio = srcWidth.toFloat() / DOWNSAMPLE_WIDTH
        val yRatio = srcHeight.toFloat() / DOWNSAMPLE_HEIGHT
        var dstIdx = 0
        for (y in 0 until DOWNSAMPLE_HEIGHT) {
            val srcY = (y * yRatio).toInt().coerceIn(0, srcHeight - 1)
            val srcRowOffset = srcY * srcWidth
            for (x in 0 until DOWNSAMPLE_WIDTH) {
                val srcX = (x * xRatio).toInt().coerceIn(0, srcWidth - 1)
                downsamplePixels[dstIdx++] = srcPixels[srcRowOffset + srcX]
            }
        }
    }

    /** Analyzes a bitmap and generates the selected exposure-scope data. */
    fun analyzeSourceBitmap(bitmap: Bitmap, type: ScopeRenderMode, vectorscopeZoom: Float = 1.0f) {
        if (type == ScopeRenderMode.OFF || bitmap.isRecycled) return
        scopeCanvas.drawBitmap(bitmap, null, scopeRect, scopePaint)
        scopeBitmap.getPixels(downsamplePixels, 0, DOWNSAMPLE_WIDTH, 0, 0, DOWNSAMPLE_WIDTH, DOWNSAMPLE_HEIGHT)
        calculateScopeData(type, vectorscopeZoom)
    }

    /** Calculates the selected exposure-scope data from the source image. */
    fun calculateScopeData(type: ScopeRenderMode, vectorscopeZoom: Float = 1.0f) {
        when (type) {
            ScopeRenderMode.OFF -> return
            ScopeRenderMode.WAVEFORM -> calculateWaveformTrace()
            ScopeRenderMode.RGB_PARADE -> calculateRgbParadeTrace()
            ScopeRenderMode.VECTORSCOPE -> calculateChromaTrace(vectorscopeZoom)
            ScopeRenderMode.HISTOGRAM -> calculateLumaHistogram()
        }
    }

    /** Builds the waveform density map from the source image. */
    private fun calculateWaveformTrace() {
        Arrays.fill(waveformBins, 0)
        for (y in 0 until DOWNSAMPLE_HEIGHT) {
            val rowOffset = y * DOWNSAMPLE_WIDTH
            for (x in 0 until DOWNSAMPLE_WIDTH) {
                val pixel = downsamplePixels[rowOffset + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                // Rec.709 luminance calculation using integer arithmetic (weights are normalized by 256).
                val luma = (54 * r + 183 * g + 19 * b) shr 8
                waveformBins[x * LEVELS + luma]++
            }
        }
        // Converts the trace into pixels; density controls the green-channel opacity.
        for (x in 0 until DOWNSAMPLE_WIDTH) {
            val base = x * LEVELS
            for (level in 0 until LEVELS) {
                val a = toDensityAlpha(waveformBins[base + level])
                waveformPixels[(LEVELS - 1 - level) * DOWNSAMPLE_WIDTH + x] =
                    if (a == 0) 0 else (a shl 24) or WAVEFORM_RGB
            }
        }
        waveformBitmap.setPixels(waveformPixels, 0, DOWNSAMPLE_WIDTH, 0, 0, DOWNSAMPLE_WIDTH, LEVELS)
    }

    /** Builds separate red, green, and blue exposure traces. */
    private fun calculateRgbParadeTrace() {
        Arrays.fill(paradeBinsR, 0)
        Arrays.fill(paradeBinsG, 0)
        Arrays.fill(paradeBinsB, 0)
        for (y in 0 until DOWNSAMPLE_HEIGHT) {
            val rowOffset = y * DOWNSAMPLE_WIDTH
            for (x in 0 until DOWNSAMPLE_WIDTH) {
                val pixel = downsamplePixels[rowOffset + x]
                val px = x * PARADE_CHANNEL_WIDTH / DOWNSAMPLE_WIDTH
                paradeBinsR[px * LEVELS + ((pixel shr 16) and 0xFF)]++
                paradeBinsG[px * LEVELS + ((pixel shr 8) and 0xFF)]++
                paradeBinsB[px * LEVELS + (pixel and 0xFF)]++
            }
        }
        val totalWidth = PARADE_CHANNEL_WIDTH * 3
        for (px in 0 until PARADE_CHANNEL_WIDTH) {
            val base = px * LEVELS
            for (level in 0 until LEVELS) {
                val row = (LEVELS - 1 - level) * totalWidth
                // Sample counter: column multiplied by the number of levels.
                val ar = toDensityAlpha(paradeBinsR[base + level] shr 1)
                val ag = toDensityAlpha(paradeBinsG[base + level] shr 1)
                val ab = toDensityAlpha(paradeBinsB[base + level] shr 1)
                paradePixels[row + px] = if (ar == 0) 0 else (ar shl 24) or PARADE_R_RGB
                paradePixels[row + PARADE_CHANNEL_WIDTH + px] = if (ag == 0) 0 else (ag shl 24) or PARADE_G_RGB
                paradePixels[row + 2 * PARADE_CHANNEL_WIDTH + px] = if (ab == 0) 0 else (ab shl 24) or PARADE_B_RGB
            }
        }
        paradeBitmap.setPixels(paradePixels, 0, totalWidth, 0, 0, totalWidth, LEVELS)
    }

    /** Builds the vectorscope distribution from the image chroma values. */
    private fun calculateChromaTrace(zoom: Float) {
        Arrays.fill(vectorscopeBins, 0)
        val center = VECTORSCOPE_SIZE / 2.0f
        val scale = VECTORSCOPE_SIZE * zoom
        val total = DOWNSAMPLE_WIDTH * DOWNSAMPLE_HEIGHT
        for (i in 0 until total) {
            val pixel = downsamplePixels[i]
            val r = ((pixel shr 16) and 0xFF) / 255.0f
            val g = ((pixel shr 8) and 0xFF) / 255.0f
            val b = (pixel and 0xFF) / 255.0f
            // Rec.709 Cb/Cr (je -0.5 .. +0.5)
            val cb = -0.1146f * r - 0.3854f * g + 0.5f * b
            val cr = 0.5f * r - 0.4542f * g - 0.0458f * b
            val vx = (center + cb * scale).toInt()
            val vy = (center - cr * scale).toInt()
            if (vx in 0 until VECTORSCOPE_SIZE && vy in 0 until VECTORSCOPE_SIZE) {
                vectorscopeBins[vy * VECTORSCOPE_SIZE + vx]++
            }
        }
        for (i in 0 until VECTORSCOPE_SIZE * VECTORSCOPE_SIZE) {
            val a = toDensityAlpha(vectorscopeBins[i])
            vectorscopePixels[i] = if (a == 0) 0 else (a shl 24) or VECTOR_RGB
        }
        vectorscopeBitmap.setPixels(vectorscopePixels, 0, VECTORSCOPE_SIZE, 0, 0, VECTORSCOPE_SIZE, VECTORSCOPE_SIZE)
    }

    /** Builds the luminance histogram for the source image. */
    private fun calculateLumaHistogram() {
        Arrays.fill(histR, 0)
        Arrays.fill(histG, 0)
        Arrays.fill(histB, 0)
        Arrays.fill(histL, 0)
        maxHistCount = 1
        val total = DOWNSAMPLE_WIDTH * DOWNSAMPLE_HEIGHT
        for (i in 0 until total) {
            val pixel = downsamplePixels[i]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            histR[r]++
            histG[g]++
            histB[b]++
            histL[(54 * r + 183 * g + 19 * b) shr 8]++
        }
        // The outermost bins (black and white clipping) do not determine the scale.
        for (i in 1 until 255) {
            val m = maxOf(histR[i], histG[i], histB[i], histL[i])
            if (m > maxHistCount) maxHistCount = m
        }
    }
}

private const val WAVEFORM_RGB = 0x00E676
private const val PARADE_R_RGB = 0xFF5252
private const val PARADE_G_RGB = 0x69F0AE
private const val PARADE_B_RGB = 0x448AFF
private const val VECTOR_RGB = 0x40FFD0
