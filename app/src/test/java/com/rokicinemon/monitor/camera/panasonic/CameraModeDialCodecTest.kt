package com.rokicinemon.monitor.camera.panasonic

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraModeDialCodecTest {
    @Test
    fun mapsAllLumixS5ModeDialValuesObservedInTrace() {
        val expected = mapOf(
            0x0000 to "P", 0x0001 to "A", 0x0002 to "S", 0x0003 to "M",
            0x0005 to "CV", 0x0007 to "iA", 0x0008 to "C1", 0x0009 to "C2",
            0x000A to "C3", 0x000C to "S&Q",
        )
        expected.forEach { (raw, label) ->
            assertEquals("Unexpected label for raw mode 0x%04X".format(raw), label, PanasonicProtocolCatalog.cameraModeLabel(raw))
        }
        assertEquals("--", PanasonicProtocolCatalog.cameraModeLabel(null))
        assertEquals("--", PanasonicProtocolCatalog.cameraModeLabel(0xFFFF))
    }
}
