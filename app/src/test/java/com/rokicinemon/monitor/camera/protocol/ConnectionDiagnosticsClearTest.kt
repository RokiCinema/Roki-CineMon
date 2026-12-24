package com.rokicinemon.monitor.camera.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionDiagnosticsClearTest {

    @Test
    fun clearJournalAlsoClearsShutterAndAngleSubLogs() {
        ConnectionDiagnostics.setShutterEventCaptureEnabled(true)
        ConnectionDiagnostics.appendShutterEventLine("TEST-SHUTTER-EVENT")
        ConnectionDiagnostics.appendAngleMeasurement(0x000000B4)

        assertTrue(ConnectionDiagnostics.buildShutterEventReport().contains("TEST-SHUTTER-EVENT"))
        assertTrue(ConnectionDiagnostics.buildAngleMeasurementReport().contains("Messpunkt 01"))

        ConnectionDiagnostics.clearJournal()

        val shutterReport = ConnectionDiagnostics.buildShutterEventReport()
        val angleReport = ConnectionDiagnostics.buildAngleMeasurementReport()
        assertFalse(shutterReport.contains("TEST-SHUTTER-EVENT"))
        assertFalse(shutterReport.contains("SHUTTER-EVENT-DIAGNOSE START"))
        assertFalse(angleReport.contains("Messpunkt 01"))
        assertTrue(angleReport.contains("Noch keine Messpunkte"))

        ConnectionDiagnostics.setShutterEventCaptureEnabled(false)
    }
}
