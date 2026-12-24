package com.rokicinemon.monitor.camera.panasonic

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PanasonicRecordingStatusCodecTest {
    @Test
    fun decodesSixteenBitStatusLikeLibgphoto2() {
        val payload = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(2)
            .putShort(PanasonicRecordingStatus.RECORDING.toShort())
            .array()

        assertEquals(PanasonicRecordingStatus.RECORDING, PanasonicRecordingStatusCodec.decode(payload))
    }

    @Test
    fun decodesThirtyTwoBitStatus() {
        val expected = PanasonicRecordingStatus.STREAMING
        val payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(4)
            .putInt(expected)
            .array()

        assertEquals(expected, PanasonicRecordingStatusCodec.decode(payload))
    }

    @Test
    fun rejectsUnsupportedWidthsAndTruncatedPayloads() {
        val unsupportedWidth = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(3)
            .putShort(1)
            .array()
        val truncated = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(2)
            .put(1)
            .array()

        assertNull(PanasonicRecordingStatusCodec.decode(ByteArray(7)))
        assertNull(PanasonicRecordingStatusCodec.decode(unsupportedWidth))
        assertNull(PanasonicRecordingStatusCodec.decode(truncated))
    }


    @Test
    fun identifiesBothDocumentedPlaybackStates() {
        assertEquals(true, PanasonicRecordingStatus.isPlayback(PanasonicRecordingStatus.PLAYING))
        assertEquals(true, PanasonicRecordingStatus.isPlayback(PanasonicRecordingStatus.OTHER_PLAYING))
        assertEquals(false, PanasonicRecordingStatus.isPlayback(PanasonicRecordingStatus.STANDBY))
        assertEquals(false, PanasonicRecordingStatus.isPlayback(PanasonicRecordingStatus.RECORDING))
        assertEquals(false, PanasonicRecordingStatus.isPlayback(PanasonicRecordingStatus.DISPLAYING_MENU))
    }

    @Test
    fun recognizesOnlyDocumentedStatusValues() {
        for (value in 0x0000..0x0007) {
            org.junit.Assert.assertTrue(PanasonicRecordingStatus.isKnown(value))
        }
        org.junit.Assert.assertFalse(PanasonicRecordingStatus.isKnown(0x0008))
    }
}
