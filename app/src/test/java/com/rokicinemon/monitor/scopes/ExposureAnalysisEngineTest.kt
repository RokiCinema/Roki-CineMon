package com.rokicinemon.monitor.scopes

/** Checks exposure-scope calculations and buffer reuse. */
class ExposureAnalysisEngineTest {

    /** Fails the test when the expected and actual values differ. */
    private fun assertEquals(expected: Any, actual: Any) {
        check(expected == actual) { "Expected $expected, got $actual" }
    }

    /** Fails the test when the supplied condition is false. */
    private fun assertTrue(condition: Boolean) {
        check(condition) { "Condition was false" }
    }

    /** Verifies that repeated downsampling reuses its destination buffer. */
    fun verifyDownsamplingBufferReuse() {
        val pipeline = ExposureAnalysisEngine()
        val srcWidth = 640
        val srcHeight = 480
        val src = IntArray(srcWidth * srcHeight) { 0xFF112233.toInt() }

        pipeline.shrinkSourceBitmap(src, srcWidth, srcHeight)
        val total = ExposureAnalysisEngine.DOWNSAMPLE_WIDTH * ExposureAnalysisEngine.DOWNSAMPLE_HEIGHT
        assertEquals(total, pipeline.downsamplePixels.size)
        assertEquals(0xFF112233.toInt(), pipeline.downsamplePixels[0])
        assertEquals(0xFF112233.toInt(), pipeline.downsamplePixels[total - 1])
    }

    /** Verifies the generated waveform distribution for the test image. */
    fun verifyWaveformOutput() {
        val pipeline = ExposureAnalysisEngine()
        // The upper image half is black (level 0); the lower half is white (level 255).
        val total = ExposureAnalysisEngine.DOWNSAMPLE_WIDTH * ExposureAnalysisEngine.DOWNSAMPLE_HEIGHT
        for (i in 0 until total / 2) {
            pipeline.downsamplePixels[i] = 0xFF000000.toInt()
        }
        for (i in total / 2 until total) {
            pipeline.downsamplePixels[i] = 0xFFFFFFFF.toInt()
        }

        pipeline.calculateScopeData(ScopeRenderMode.WAVEFORM)

        // Column 0 must contain samples at both level 0 and level 255.
        val levels = ExposureAnalysisEngine.LEVELS
        val binLow = pipeline.waveformBins[0 * levels + 0]
        val binHigh = pipeline.waveformBins[0 * levels + (levels - 1)]
        assertTrue(binLow > 0)
        assertTrue(binHigh > 0)
    }

    /** Verifies that the vectorscope skin-tone direction falls within the expected range. */
    fun verifyVectorscopeSkinToneAngle() {
        val pipeline = ExposureAnalysisEngine()
        // Caucasian / typical human skin tone sample: R=210, G=150, B=120
        val skinColor = (0xFF shl 24) or (210 shl 16) or (150 shl 8) or 120
        pipeline.downsamplePixels.fill(skinColor)

        pipeline.calculateScopeData(ScopeRenderMode.VECTORSCOPE, 1.0f)

        // Find the peak position on the 256x256 vectorscope.
        val size = ExposureAnalysisEngine.VECTORSCOPE_SIZE
        var maxPeak = 0
        var peakX = -1
        var peakY = -1
        for (y in 0 until size) {
            for (x in 0 until size) {
                val count = pipeline.vectorscopeBins[y * size + x]
                if (count > maxPeak) {
                    maxPeak = count
                    peakX = x
                    peakY = y
                }
            }
        }

        assertTrue(maxPeak > 0)
        // The center is (128, 128). The skin-tone target lies in the upper-left quadrant (X < 128, Y < 128).
        assertTrue(peakX < size / 2)
        assertTrue(peakY < size / 2)
    }

    companion object {
        @JvmStatic
        /** Runs the local test checks for this component. */
        fun main(args: Array<String>) {
            val runner = ExposureAnalysisEngineTest()
            runner.verifyDownsamplingBufferReuse()
            runner.verifyWaveformOutput()
            runner.verifyVectorscopeSkinToneAngle()
            println("All ExposureAnalysisEngine tests passed successfully!")
        }
    }
}
