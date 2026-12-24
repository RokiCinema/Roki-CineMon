package com.rokicinemon.monitor.camera.panasonic

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PanasonicRecordingTimeEstimatorTest {
    @Test
    fun decodesStandardPtpStorageInfoDataset() {
        val payload = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(6) // StorageType: removable RAM (SD card)
            .putShort(2) // FilesystemType
            .putShort(0) // AccessCapability
            .putLong(64_000_000_000L)
            .putLong(32_000_000_000L)
            .putInt(1000)
            .put(0) // Empty StorageDescription
            .put(0) // Empty VolumeLabel
            .array()

        val info = PtpStorageInfoCodec.decode(0x00010001L, payload)
        assertEquals(6, info?.storageType)
        assertEquals(32_000_000_000L, info?.freeSpaceBytes)
        assertEquals(64_000_000_000L, info?.maxCapacityBytes)
        assertEquals(1000L, info?.freeSpaceImages)
    }

    @Test
    fun preservesLumixS5StorageIdsWithZeroLowWord() {
        val payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(0x00010000).putInt(0x00020000).array()

        assertEquals(
            listOf(0x00010000L, 0x00020000L),
            PtpStorageInfoCodec.decodeStorageIds(payload),
        )
    }

    @Test
    fun preservesMixedStorageIdsInCameraReportedOrder() {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(3).putInt(0x00010000).putInt(0x00020000).putInt(0x00010001).array()

        assertEquals(
            listOf(0x00010000L, 0x00020000L, 0x00010001L),
            PtpStorageInfoCodec.decodeStorageIds(payload),
        )
    }

    @Test
    fun calculatesApproximateTimeOnlyForKnownQualityModes() {
        assertEquals(14, PanasonicRecordingTimeEstimator.remainingMinutes(10_000_000_000L, 0x003D))
        assertNull(PanasonicRecordingTimeEstimator.remainingMinutes(10_000_000_000L, 0x01A6))
        assertEquals("1h 5m", PanasonicRecordingTimeEstimator.formatMinutes(65))
    }

    @Test
    fun rejectsMalformedStorageInfo() {
        assertNull(PtpStorageInfoCodec.decode(1L, byteArrayOf(1, 2, 3)))
    }

    @Test
    fun decodesRemainingRecordingSecondsFromS5Log() {
        val payload = byteArrayOf(0x12, 0, 0, 0x12, 4, 0, 0, 0, 0xC7.toByte(), 0x18, 0, 0)
        assertEquals(6343L, PanasonicRemainingTimeCodec.decode(payload))
        assertEquals(105, PanasonicRecordingTimeEstimator.minutesFromSeconds(6343L))
        assertEquals("1:45", PanasonicRecordingTimeEstimator.formatClock(105))
        assertEquals("0:07", PanasonicRecordingTimeEstimator.formatClock(7))
    }

    @Test
    fun remainingTimeUnavailableOrMalformedIsNull() {
        val unavailable = byteArrayOf(0x12, 0, 0, 0x12, 4, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertNull(PanasonicRemainingTimeCodec.decode(unavailable))
        val wrongSelector = byteArrayOf(0x13, 0, 0, 0x12, 4, 0, 0, 0, 1, 0, 0, 0)
        assertNull(PanasonicRemainingTimeCodec.decode(wrongSelector))
        assertNull(PanasonicRemainingTimeCodec.decode(byteArrayOf(1, 2, 3)))
    }
}
