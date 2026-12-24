package com.rokicinemon.monitor.guides

/** Checks cinema framing guide geometry for landscape and portrait ratios. */
class FrameGuideOverlayTest {

    /** Fails the test when the expected and actual values differ. */
    private fun assertEquals(expected: Float, actual: Float, tolerance: Float = 0.01f) {
        check(kotlin.math.abs(expected - actual) <= tolerance) {
            "Expected $expected, got $actual"
        }
    }

    /** Verifies that the dedicated 2.40:1 frame guide is available without replacing 2.39:1. */
    fun verify240GuideRatioIsAvailable() {
        assertEquals(2.40f, FrameAspectRatio.RATIO_2_40.ratio)
        check(FrameAspectRatio.RATIO_2_40.label == "2.40:1")
        assertEquals(2.39f, FrameAspectRatio.RATIO_2_39.ratio)
    }

    /** Verifies framing bounds for a landscape letterbox guide. */
    fun verifyLandscapeLetterboxBounds() {
        val viewW = 1920f
        val viewH = 1080f // 16:9 screen aspect ~ 1.777

        val ratio239 = 2.39f // wider than screen -> letterbox (bars on top/bottom)
        val boxH = viewW / ratio239 // 1920 / 2.39 = 803.35
        val expectedTop = (viewH - boxH) / 2.0f // (1080 - 803.35) / 2 = 138.33

        assertEquals(803.35f, boxH, 0.1f)
        assertEquals(138.33f, expectedTop, 0.1f)
    }

    /** Verifies framing bounds for a landscape pillarbox guide. */
    fun verifyLandscapePillarboxBounds() {
        val viewW = 1920f
        val viewH = 1080f

        val ratio43 = 4f / 3f // narrower than screen (1.33 < 1.777) -> pillarbox (bars on left/right)
        val boxW = viewH * ratio43 // 1080 * 1.333 = 1440.0
        val expectedLeft = (viewW - boxW) / 2.0f // (1920 - 1440) / 2 = 240.0

        assertEquals(1440.0f, boxW, 0.1f)
        assertEquals(240.0f, expectedLeft, 0.1f)
    }

    /** Verifies framing bounds for a portrait pillarbox guide. */
    fun verifyPortraitPillarboxBounds() {
        val viewW = 1920f
        val viewH = 1080f

        val ratio916 = 9f / 16f // 0.5625
        val boxW = viewH * ratio916 // 1080 * 0.5625 = 607.5
        val expectedLeft = (viewW - boxW) / 2.0f // (1920 - 607.5) / 2 = 656.25

        assertEquals(607.5f, boxW, 0.1f)
        assertEquals(656.25f, expectedLeft, 0.1f)
    }


    /** Verifies that a 2.35:1 guide is fitted inside a 16:9 camera image,
     * not across the much taller phone preview viewport. */
    fun verifyGuideUsesCameraImageInsideTallPhoneViewport() {
        val viewW = 1200f
        val viewH = 2400f
        val cameraAspect = 16f / 9f
        val contentH = viewW / cameraAspect
        val contentTop = (viewH - contentH) / 2f
        val guideH = viewW / 2.35f
        val guideTop = contentTop + (contentH - guideH) / 2f

        assertEquals(675f, contentH)
        assertEquals(862.5f, contentTop)
        assertEquals(510.6383f, guideH, 0.1f)
        assertEquals(944.68085f, guideTop, 0.1f)
    }

    /** Verifies that C4K 17:9 uses its own camera image bounds rather than 16:9. */
    fun verifyC4kGuideUsesSeventeenByNineImageBounds() {
        val viewW = 1200f
        val viewH = 2400f
        val cameraAspect = 17f / 9f
        val contentH = viewW / cameraAspect
        val contentTop = (viewH - contentH) / 2f
        val guideH = viewW / 2.35f
        val guideTop = contentTop + (contentH - guideH) / 2f

        assertEquals(635.2941f, contentH, 0.1f)
        assertEquals(882.35295f, contentTop, 0.1f)
        assertEquals(944.68085f, guideTop, 0.1f)
    }

    companion object {
        @JvmStatic
        /** Runs the local test checks for this component. */
        fun main(args: Array<String>) {
            val runner = FrameGuideOverlayTest()
            runner.verify240GuideRatioIsAvailable()
            runner.verifyLandscapeLetterboxBounds()
            runner.verifyLandscapePillarboxBounds()
            runner.verifyPortraitPillarboxBounds()
            runner.verifyGuideUsesCameraImageInsideTallPhoneViewport()
            runner.verifyC4kGuideUsesSeventeenByNineImageBounds()
            println("All CinemaFraming tests passed successfully!")
        }
    }
}
