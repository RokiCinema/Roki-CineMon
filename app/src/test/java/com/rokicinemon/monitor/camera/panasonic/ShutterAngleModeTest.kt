package com.rokicinemon.monitor.camera.panasonic

import org.junit.Assert.assertEquals
import org.junit.Test

class ShutterAngleModeTest {
    @Test
    fun descriptorShapeSelectsAngleDisplay() {
        PanasonicValueCodec.updateShutterModeFromDescriptorSize(430)
        assertEquals("1/50", PanasonicValueCodec.formatShutterValue(50_000))

        PanasonicValueCodec.updateShutterModeFromDescriptorSize(270)
        assertEquals("180°", PanasonicValueCodec.formatShutterValue(180))
        assertEquals("90°", PanasonicValueCodec.formatShutterValue(90))
        // Live telemetry 0xC350 is still a shutter-time scalar (50,000 -> 1/50),
        // even when the descriptor used for editable angle options is in ANGLE mode.
        assertEquals("1/50", PanasonicValueCodec.formatShutterValue(0x0000C350))
    }

    @Test
    fun unknownDescriptorSizeDoesNotGuessMode() {
        PanasonicValueCodec.updateShutterModeFromDescriptorSize(430)
        PanasonicValueCodec.updateShutterModeFromDescriptorSize(301)
        assertEquals("1/50", PanasonicValueCodec.formatShutterValue(50_000))
    }

    @Test
    fun angleOptionsAreFilteredAsDegrees() {
        PanasonicValueCodec.updateShutterModeFromDescriptorSize(270)
        val options = CameraSettingCategory.SHUTTER.getSelectableOptions(
            intArrayOf(0, 45, 90, 180, 360, 500, 50_000)
        )
        assertEquals(listOf("45°", "90°", "180°", "360°"), options.map { it.second })
        PanasonicValueCodec.updateShutterModeFromDescriptorSize(430)
    }
}
