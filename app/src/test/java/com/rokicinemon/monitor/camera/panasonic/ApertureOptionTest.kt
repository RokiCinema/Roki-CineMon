package com.rokicinemon.monitor.camera.panasonic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApertureOptionTest {
    @Test
    fun acceptsLensReportedApertureStepsWithoutAssumingUniversalThirdStops() {
        val lensValues = intArrayOf(
            28, 32, 35, 40, 45, 50, 56, 63, 71, 80,
            90, 100, 110, 130, 140, 160, 180, 200, 220,
        )
        lensValues.forEach { value ->
            assertTrue("Expected camera-reported f/${value / 10.0} to be selectable", 
                PanasonicValueCodec.isApertureOptionSelectable(value))
        }
    }

    @Test
    fun acceptsAutoAndRejectsOutOfRangeDescriptorValues() {
        assertTrue(PanasonicValueCodec.isApertureOptionSelectable(0))
        assertFalse(PanasonicValueCodec.isApertureOptionSelectable(0xFFFF))
        assertFalse(PanasonicValueCodec.isApertureOptionSelectable(0xFFFE))
        assertFalse(PanasonicValueCodec.isApertureOptionSelectable(400))
    }
}
